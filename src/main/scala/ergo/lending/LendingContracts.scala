package ergo.lending

import org.ergoplatform.ErgoAddressEncoder
import sigma.Extensions.ArrayOps
import sigma.VersionContext
import sigma.ast.ErgoTree
import sigma.ast.syntax._
import sigma.compiler.SigmaCompiler
import sigma.compiler.ir.CompiletimeIRContext
import sigma.data.CAnyValue
import sigma.serialization.ErgoTreeSerializer
import sigmastate.interpreter.Interpreter.ScriptEnv

/**
  * Permissionless Over-Collateralized Lending, Partial Liquidation & Zero-Collateral Atomic Flash Loans
  * on Ergo Sigma v6 (`treeVersion = 3`).
  *
  * Two composable DeFi contracts:
  *   1. `CollateralLoanVaultScript`:
  *        ERG-collateralized debt-token loan reading an authenticated `CONTEXT.dataInputs(0)` oracle price box.
  *        Supports healthy repayment (principal + exact linear per-block interest) and permissionless partial
  *        liquidation when `CR < liquidationRatioBps`, capping liquidator seizure at `debtValue * (1 + bonusBps)`
  *        and forcing 100% of remaining excess ERG collateral directly back to the borrower!
  *   2. `AtomicFlashLoanPoolScript`:
  *        Singleton zero-collateral flash-loan vault (`poolNftId`) lending both ERG and native tokens inside a
  *        single Ergo transaction as long as `OUTPUTS(0)` recreates the exact vault with 100% of token liquidity
  *        plus `>= max(minFeeErg, SELF.value * feeBps / 10000)` ERG fee—composable atomically with `CollateralLoanVault`!
  */
object LendingContracts {

  val BlocksPerYear: Long = 262_800L // ~2-min Ergo blocks * 365 days

  def compileV6(source: String, env: ScriptEnv = Map.empty): (ErgoTree, Array[Byte]) =
    this.synchronized {
      VersionContext.withVersions(VersionContext.V6SoftForkVersion, VersionContext.V6SoftForkVersion) {
        implicit val IR: CompiletimeIRContext = new CompiletimeIRContext
        val compiler = SigmaCompiler(ErgoAddressEncoder.MainnetNetworkPrefix)
        val compiled = compiler.compile(env, source)
        val prop     = compiled.buildTree.asSigmaProp
        val header   = ErgoTree.headerWithVersion(ErgoTree.ConstantSegregationHeader, VersionContext.V6SoftForkVersion)
        val tree     = ErgoTree.fromProposition(header, prop)
        val bytes    = ErgoTreeSerializer.DefaultSerializer.serializeErgoTree(tree)
        (tree, bytes)
      }
    }

  def p2sAddress(tree: ErgoTree, mainnet: Boolean): String = {
    val prefix = if (mainnet) ErgoAddressEncoder.MainnetNetworkPrefix else ErgoAddressEncoder.TestnetNetworkPrefix
    ErgoAddressEncoder(prefix).fromProposition(tree).get.toString
  }

  // =================================================================================================
  // 1. COLLATERAL LOAN VAULT (Over-Collateralized Loan + Oracle Partial Liquidation w/ Excess Return)
  // =================================================================================================
  val CollateralLoanVaultScript: String =
    """{
      |  // SELF.value: Borrower's locked ERG collateral
      |  // R4: Coll(principalDebtTokens, borrowHeight, annualRateBps, liquidationRatioBps, liqBonusBps, minBoxErg)
      |  // R5: Coll(lenderPayHash, borrowerPayHash) (32B blake2b256(ErgoTree) each)
      |  val terms     = SELF.R4[Coll[Long]].getOrElse(Coll[Long]())
      |  val payHashes = SELF.R5[Coll[Coll[Byte]]].getOrElse(Coll[Coll[Byte]]())
      |
      |  val shapeOk   =
      |    terms.size == 6 &&
      |    payHashes.size == 2 &&
      |    payHashes(0).size == 32 &&
      |    payHashes(1).size == 32 &&
      |    OUTPUTS.size >= 1
      |  val principal = if (shapeOk) terms(0) else 0L
      |  val borrowH   = if (shapeOk) terms(1) else -1L
      |  val rateBps   = if (shapeOk) terms(2) else -1L
      |  val liqRatio  = if (shapeOk) terms(3) else 0L
      |  val liqBonus  = if (shapeOk) terms(4) else -1L
      |  val minBox    = if (shapeOk) terms(5) else 0L
      |  val lenderH   = if (shapeOk) payHashes(0) else Coll[Byte]()
      |  val borrowerH = if (shapeOk) payHashes(1) else Coll[Byte]()
      |
      |  val stateOk   =
      |    shapeOk &&
      |    blocksPerYear > 0L &&
      |    principal > 0L &&
      |    borrowH >= 0L &&
      |    rateBps >= 0L && rateBps <= 100000L &&
      |    liqRatio >= 10000L && liqRatio <= 100000L &&
      |    liqBonus >= 0L && liqBonus <= 5000L &&
      |    minBox >= 1000000L && minBox <= 100000000L
      |
      |  val elapsed      = if (stateOk && HEIGHT.toLong > borrowH) HEIGHT.toLong - borrowH else 0L
      |  val interestBig  =
      |    if (stateOk) (principal.toBigInt * rateBps.toBigInt * elapsed.toBigInt) / (10000.toBigInt * blocksPerYear.toBigInt)
      |    else 0.toBigInt
      |  val totalDebtBig = principal.toBigInt + interestBig
      |
      |  // Anti-double-satisfaction receipt check: lender receives >= totalDebt of `debtTokenId` bound via R4 == SELF.id!
      |  val lenderPaid = OUTPUTS.exists({ (o: Box) =>
      |    val dt = o.tokens.filter({ (t: (Coll[Byte], Long)) => t._1 == debtTokenId })
      |    blake2b256(o.propositionBytes) == lenderH &&
      |    o.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id &&
      |    dt.size == 1 &&
      |    dt(0)._2.toBigInt >= totalDebtBig
      |  })
      |
      |  // Branch 0: Healthy Repayment — lender gets full debt+interest, borrower gets 100% of ERG collateral back!
      |  val borrowerFullReturn = OUTPUTS.exists({ (o: Box) =>
      |    blake2b256(o.propositionBytes) == borrowerH &&
      |    o.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id &&
      |    o.value >= SELF.value
      |  })
      |  val isHealthyRepay = stateOk && OUTPUTS.size >= 2 && lenderPaid && borrowerFullReturn
      |
      |  // Branch 1: Permissionless Oracle-Driven Partial Liquidation (CR < liquidationRatioBps)
      |  // Reads authenticated fresh oracle box `CONTEXT.dataInputs(0)` -> R4[Long] = nanoErgPerDebtToken!
      |  val isLiquidation = if (!isHealthyRepay && stateOk && lenderPaid && CONTEXT.dataInputs.size > 0) {
      |    val oracle = CONTEXT.dataInputs(0)
      |    val oracleAuth =
      |      oracle.tokens.size > 0 &&
      |      oracle.tokens(0)._1 == oracleNftId &&
      |      oracle.tokens(0)._2 == 1L &&
      |      oracle.R4[Long].isDefined
      |    val oracleH = oracle.creationInfo._1.toLong
      |    val oracleFresh = oracleH >= borrowH && oracleH <= HEIGHT.toLong && (HEIGHT.toLong - oracleH) <= 60L
      |    if (oracleAuth && oracleFresh) {
      |      val nanoPerTok = oracle.R4[Long].get
      |      if (nanoPerTok > 0L && nanoPerTok <= 100000000000000000L) {
      |        val debtValBig = totalDebtBig * nanoPerTok.toBigInt
      |        val isUnderCol = (SELF.value.toBigInt * 10000.toBigInt) < (debtValBig * liqRatio.toBigInt)
      |        val maxSeizeB  = (debtValBig * (10000L + liqBonus).toBigInt) / 10000.toBigInt
      |        val maxSeize   = if (maxSeizeB >= SELF.value.toBigInt) SELF.value else maxSeizeB.toLong
      |        val excessErg  = SELF.value - maxSeize
      |        val excessOk   =
      |          if (excessErg >= minBox) {
      |            OUTPUTS.exists({ (o: Box) =>
      |              blake2b256(o.propositionBytes) == borrowerH &&
      |              o.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id &&
      |              o.value >= excessErg
      |            })
      |          } else true
      |
      |        isUnderCol && excessOk
      |      } else false
      |    } else false
      |  } else false
      |
      |  sigmaProp(isHealthyRepay || isLiquidation)
      |}""".stripMargin

  // =================================================================================================
  // 2. ATOMIC FLASH LOAN POOL (Zero-Collateral Single-Transaction ERG + Token Flash Loans!)
  // =================================================================================================
  val AtomicFlashLoanPoolScript: String =
    """{
      |  // tokens(0): (poolNftId, 1L)
      |  // tokens(1..n-1) (optional): (liquidityTokenId, tokenQty) — ALL flash-loanable atomically & 100% conserved!
      |  // R4: Coll(feeBps, minFeeErg, flashLoanCount)
      |  val hasNft     = SELF.tokens.size >= 1 && SELF.tokens(0)._1 == poolNftId && SELF.tokens(0)._2 == 1L
      |  val meta       = SELF.R4[Coll[Long]].getOrElse(Coll[Long]())
      |  val uniquePool = INPUTS.filter({ (b: Box) => b.tokens.size > 0 && b.tokens(0)._1 == poolNftId }).size == 1
      |  val shapeOk    = hasNft && uniquePool && meta.size == 3 && OUTPUTS.size >= 1
      |
      |  val feeBps     = if (shapeOk) meta(0) else -1L
      |  val minFeeErg  = if (shapeOk) meta(1) else -1L
      |  val flashCnt   = if (shapeOk) meta(2) else -1L
      |  val stateOk    =
      |    shapeOk &&
      |    feeBps >= 0L && feeBps <= 10000L &&
      |    minFeeErg >= 0L &&
      |    (feeBps > 0L || minFeeErg > 0L) &&
      |    flashCnt >= 0L && flashCnt < 9223372036854775807L
      |
      |  val succ       = OUTPUTS(0)
      |  val pctFeeBig  = if (stateOk) (SELF.value.toBigInt * feeBps.toBigInt) / 10000.toBigInt else 0.toBigInt
      |  val reqFeeBig  = if (pctFeeBig >= minFeeErg.toBigInt) pctFeeBig else minFeeErg.toBigInt
      |
      |  // Enforce 100% token liquidity preservation across ALL pool tokens (0 = NFT, 1..n-1 = flash-loaned tokens!)
      |  val tokensReturned =
      |    stateOk &&
      |    succ.tokens.size == SELF.tokens.size &&
      |    succ.tokens(0) == SELF.tokens(0) &&
      |    SELF.tokens.zip(succ.tokens).forall({ (p: ((Coll[Byte], Long), (Coll[Byte], Long))) =>
      |      p._2._1 == p._1._1 && p._2._2 >= p._1._2
      |    })
      |
      |  // Permissionless Zero-Collateral Atomic Flash Loan: repay 100% principal + fee in OUTPUTS(0) of the SAME tx!
      |  val isFlashRepaid =
      |    stateOk &&
      |    succ.propositionBytes == SELF.propositionBytes &&
      |    tokensReturned &&
      |    succ.value.toBigInt >= SELF.value.toBigInt + reqFeeBig &&
      |    succ.R4[Coll[Long]].getOrElse(Coll[Long]()) == Coll(feeBps, minFeeErg, flashCnt + 1L) &&
      |    // Application-level storage-rent freshness guard (prevents stale creationHeight griefing)
      |    succ.creationInfo._1 >= HEIGHT - 5 &&
      |    succ.creationInfo._1 <= HEIGHT
      |
      |  sigmaProp(isFlashRepaid)
      |}""".stripMargin

  def loanEnv(debtTokenId: Array[Byte], oracleNftId: Array[Byte], blocksPerYear: Long = BlocksPerYear): ScriptEnv =
    Map(
      "debtTokenId"   -> CAnyValue(debtTokenId.toColl),
      "oracleNftId"   -> CAnyValue(oracleNftId.toColl),
      "blocksPerYear" -> CAnyValue(blocksPerYear)
    )

  def flashEnv(poolNftId: Array[Byte]): ScriptEnv =
    Map("poolNftId" -> CAnyValue(poolNftId.toColl))
}
