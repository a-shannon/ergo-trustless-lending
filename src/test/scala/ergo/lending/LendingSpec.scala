package ergo.lending

import org.ergoplatform.ErgoBox.{R4, R5, TokenId}
import org.ergoplatform._
import org.ergoplatform.validation.ValidationRules
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scorex.crypto.hash.Blake2b256
import scorex.util.{ModifierId, bytesToId}
import sigma.Extensions.ArrayOps
import sigma.{Colls, Header, VersionContext}
import sigma.ast._
import sigma.crypto.CryptoConstants
import sigma.data.{AvlTreeData, CGroupElement, Digest32Coll}
import sigma.interpreter.{ContextExtension, ProverResult}
import sigmastate.crypto.DLogProtocol.DLogProverInput
import sigmastate.eval.CPreHeader

import java.nio.{ByteBuffer, ByteOrder}
import scala.util.{Failure, Success, Try}

class LendingSpec extends AnyFlatSpec with Matchers {

  private val CostLimit: Long        = 1_000_000L
  private val OneErg: Long           = 1_000_000_000L
  private val MinBoxErg: Long        = 1_000_000L
  private val DebtToken: Array[Byte] = Blake2b256.hash("SIGUSD_DEBT_TOKEN".getBytes("UTF-8"))
  private val OracleNft: Array[Byte] = Blake2b256.hash("ERG_USD_ORACLE_NFT".getBytes("UTF-8"))
  private val PoolNft: Array[Byte]   = Blake2b256.hash("FLASH_POOL_NFT".getBytes("UTF-8"))

  private def tok(id: Array[Byte], qty: Long = 1L): (TokenId, Long) = (Digest32Coll @@ id.toColl, qty)
  private def txId(tag: String): ModifierId                         = bytesToId(Blake2b256.hash(tag.getBytes("UTF-8")))
  private def be64(v: Long): Array[Byte]                            = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array()

  private def bytesColl(arrs: Array[Byte]*): Constant[SCollection[SCollection[SByte.type]]] =
    CollectionConstant[SCollection[SByte.type]](Colls.fromArray(arrs.map(_.toColl).toArray), SCollection(SByte))

  private def preHeader(h: Int): CPreHeader =
    CPreHeader(
      version = 3.toByte,
      parentId = Blake2b256.hash(be64(h.toLong)).toColl,
      timestamp = 1764500000000L + h.toLong * 120_000L,
      nBits = 19857408L,
      height = h,
      minerPk = CGroupElement(CryptoConstants.dlogGroup.generator),
      votes = Array[Byte](0, 0, 0).toColl
    )

  private def p2pkTree(): ErgoTree =
    ErgoTree.fromProposition(ErgoTree.defaultHeaderWithVersion(VersionContext.V6SoftForkVersion), DLogProverInput.random().publicImage)

  private def verifyTx(
      inputs: IndexedSeq[ErgoBox],
      outputs: IndexedSeq[ErgoBoxCandidate],
      height: Int,
      dataInputs: IndexedSeq[ErgoBox] = IndexedSeq.empty
  ): Try[(Boolean, Long)] = Try {
    VersionContext.withVersions(VersionContext.V6SoftForkVersion, VersionContext.V6SoftForkVersion) {
      val utx = new UnsignedErgoLikeTransaction(
        inputs.map(b => new UnsignedInput(b.id, ContextExtension.empty)),
        dataInputs.map(b => DataInput(b.id)),
        outputs
      )
      def ctxFor(tx: ErgoLikeTransactionTemplate[_ <: UnsignedInput], idx: Int) =
        new ErgoLikeContext(
          AvlTreeData.dummy, Colls.emptyColl[Header], preHeader(height), dataInputs,
          inputs, tx, idx.toShort, ContextExtension.empty, ValidationRules.currentSettings, CostLimit, 0L, VersionContext.V6SoftForkVersion
        )
      val prover   = new SigmaPropProver(Seq.empty)
      val verifier = new SigmaPropVerifier() { override type CTX = ErgoLikeContext }
      val prs = inputs.indices.map { i =>
        val pres = prover.prove(inputs(i).ergoTree, ctxFor(utx, i), utx.messageToSign).get
        ProverResult(pres.proof, ContextExtension.empty)
      }
      val stx = utx.toSigned(prs)
      var totalCost = 0L
      var allOk     = true
      inputs.indices.foreach { i =>
        val (ok, cost) = verifier.verify(inputs(i).ergoTree, ctxFor(stx, i), prs(i), stx.messageToSign).get
        if (!ok) allOk = false
        totalCost += cost
      }
      (allOk, totalCost)
    }
  }

  private def assertRejected(res: Try[(Boolean, Long)], label: String): Unit = res match {
    case Success((true, cost)) => fail(s"SECURITY FAILURE [$label]: unexpectedly verified true (cost=$cost)")
    case Success((false, _))   => ()
    case Failure(_)            => ()
  }

  // =================================================================================================
  // SUITE 1: CollateralLoanVault + AtomicFlashLoanPool — Live Single-Tx Atomic Flash-Loan Liquidation!
  // =================================================================================================
  "CollateralLoanVault + AtomicFlashLoanPool (Over-Collateralized Loans & Atomic Flash Loans)" should
    "verify healthy repay, reject healthy liquidation & fake oracles, and execute a LIVE zero-capital Atomic Flash-Loan Liquidation in ONE Ergo transaction" in {
      println("\n=== ERGO TRUSTLESS LENDING: OVER-COLLATERALIZED LOANS + ATOMIC FLASH-LOAN LIQUIDATION ===")
      val (loanTree, loanBytes)   = LendingContracts.compileV6(LendingContracts.CollateralLoanVaultScript, LendingContracts.loanEnv(DebtToken, OracleNft))
      val (flashTree, flashBytes) = LendingContracts.compileV6(LendingContracts.AtomicFlashLoanPoolScript, LendingContracts.flashEnv(PoolNft))
      loanBytes.length should be < 4096
      flashBytes.length should be < 4096

      val lenderTree     = p2pkTree()
      val borrowerTree   = p2pkTree()
      val liquidatorTree = p2pkTree()
      val lenderH        = Blake2b256.hash(lenderTree.bytes)
      val borrowerH      = Blake2b256.hash(borrowerTree.bytes)

      val h0        = 3_500_000
      val principal = 1000L // 1,000 debt tokens borrowed
      val rateBps   = 1000L // 10% APR
      val liqRatio  = 13000L // 130% min CR
      val liqBonus  = 500L   // +5% liquidator bonus

      // Borrower locks 100 ERG collateral at h0
      val loanBox = new ErgoBox(
        100L * OneErg,
        loanTree,
        Colls.emptyColl,
        Map(
          R4 -> LongArrayConstant(Array(principal, h0.toLong, rateBps, liqRatio, liqBonus, MinBoxErg)),
          R5 -> bytesColl(lenderH, borrowerH)
        ),
        txId("LOAN_1"),
        0.toShort,
        h0
      )

      // 1) HEALTHY REPAYMENT after 6 months (`131,400` blocks -> +5% = 50 interest tokens -> totalDebt = 1,050 tokens!)
      val hHalfYr = h0 + 131_400
      val lenderRepay = new ErgoBoxCandidate(MinBoxErg, lenderTree, hHalfYr, Colls.fromItems(tok(DebtToken, 1050L)), Map(R4 -> ByteArrayConstant(loanBox.id)))
      val borrowerBack = new ErgoBoxCandidate(100L * OneErg, borrowerTree, hHalfYr, Colls.emptyColl, Map(R4 -> ByteArrayConstant(loanBox.id)))
      val (okRepay, costRepay) = verifyTx(IndexedSeq(loanBox), IndexedSeq(lenderRepay, borrowerBack), hHalfYr).get
      okRepay shouldBe true
      println(f"[Loan Healthy Repay (10%% APR)]      ErgoTree=${loanBytes.length}%3d B | BlockCost=$costRepay%4d (${costRepay / 10000.0}%.2f%%)")

      // NEGATIVE 1: Healthy loan (oracle price = 0.05 ERG/tok -> debt = 52.5 ERG -> CR = 190% >= 130%) CANNOT be liquidated!
      val healthyOracle = new ErgoBox(MinBoxErg, p2pkTree(), Colls.fromItems(tok(OracleNft)), Map(R4 -> LongConstant(50_000_000L)), txId("ORC_OK"), 0.toShort, hHalfYr)
      val liqAttemptOut = IndexedSeq(
        lenderRepay,
        new ErgoBoxCandidate(44_875_000_000L, borrowerTree, hHalfYr, Colls.emptyColl, Map(R4 -> ByteArrayConstant(loanBox.id))),
        new ErgoBoxCandidate(55_125_000_000L, liquidatorTree, hHalfYr)
      )
      assertRejected(verifyTx(IndexedSeq(loanBox), liqAttemptOut, hHalfYr, IndexedSeq(healthyOracle)), "Liquidation of healthy 190% CR loan")

      // 2) LIVE SINGLE-TX ATOMIC FLASH-LOAN LIQUIDATION!!
      // ERG price drops so 1 debt token = 0.08 ERG -> debtValue = 1,050 * 0.08 = 84.000 ERG -> CR = 100/84 = 119.0% < 130%!
      // Liquidator seizes at most 84.000 * 1.05 = 88.200 ERG, MUST return 11.800 ERG excess collateral back to Borrower!
      // Liquidator borrows from AtomicFlashLoanPool (1,000 ERG, 0.09% fee = 0.900 ERG) in the EXACT SAME TX,
      // swaps/sources 1,050 debt tokens (costing 84.000 ERG) to pay Lender, repays Flash Pool 1,000.900 ERG,
      // and pockets 4.200 - 0.900 = +3.300 ERG pure zero-capital atomic profit!
      val crashOracle = new ErgoBox(MinBoxErg, p2pkTree(), Colls.fromItems(tok(OracleNft)), Map(R4 -> LongConstant(80_000_000L)), txId("ORC_CRASH"), 0.toShort, hHalfYr)
      val flashPool = new ErgoBox(
        1000L * OneErg,
        flashTree,
        Colls.fromItems(tok(PoolNft), tok(DebtToken, 50_000L)),
        Map(R4 -> LongArrayConstant(Array(9L, MinBoxErg, 0L))), // 0.09% flash fee
        txId("FLASH_POOL_0"),
        0.toShort,
        h0
      )
      val flashFeeErg = 900_000_000L // 0.900 ERG (0.09% of 1,000 ERG)
      val succFlashPool = new ErgoBoxCandidate(
        1000L * OneErg + flashFeeErg,
        flashTree,
        hHalfYr,
        Colls.fromItems(tok(PoolNft), tok(DebtToken, 50_000L)),
        Map(R4 -> LongArrayConstant(Array(9L, MinBoxErg, 1L)))
      )
      val borrowerExcess = new ErgoBoxCandidate(11_800_000_000L, borrowerTree, hHalfYr, Colls.emptyColl, Map(R4 -> ByteArrayConstant(loanBox.id)))
      val liqProfitOut   = new ErgoBoxCandidate(3_300_000_000L, liquidatorTree, hHalfYr)
      val ammSwapSink    = new ErgoBoxCandidate(84_000_000_000L, p2pkTree(), hHalfYr) // represents 84 ERG paid to DEX/LP for 1,050 debt tokens

      val flashLiqIns  = IndexedSeq(flashPool, loanBox)
      val flashLiqOuts = IndexedSeq(succFlashPool, lenderRepay, borrowerExcess, liqProfitOut, ammSwapSink)

      val (okFlashLiq, costFlashLiq) = verifyTx(flashLiqIns, flashLiqOuts, hHalfYr, IndexedSeq(crashOracle)).get
      okFlashLiq shouldBe true
      println(f"[ATOMIC FLASH-LOAN LIQUIDATION!!]   FlashTree=${flashBytes.length}%3d B | TotalCost=$costFlashLiq%4d (${costFlashLiq / 10000.0}%.2f%% | +3.30 ERG zero-capital profit, Borrower kept 11.80 ERG excess!)")

      // NEGATIVE 2: Flash-loan fee skim (-1 nanoERG below 0.09% fee) -> AtomicFlashLoanPool REJECTS entire tx!
      val skimFlashSucc = new ErgoBoxCandidate(1000L * OneErg + flashFeeErg - 1L, flashTree, hHalfYr, Colls.fromItems(tok(PoolNft), tok(DebtToken, 50_000L)), Map(R4 -> LongArrayConstant(Array(9L, MinBoxErg, 1L))))
      assertRejected(verifyTx(flashLiqIns, flashLiqOuts.updated(0, skimFlashSucc), hHalfYr, IndexedSeq(crashOracle)), "Flash loan 1-nanoERG fee skim")

      // NEGATIVE 3: Greedy liquidator steals 1 nanoERG of Borrower's 11.80 ERG excess collateral -> REJECTED!
      val greedyBorrow = new ErgoBoxCandidate(11_800_000_000L - 1L, borrowerTree, hHalfYr, Colls.emptyColl, Map(R4 -> ByteArrayConstant(loanBox.id)))
      assertRejected(verifyTx(flashLiqIns, flashLiqOuts.updated(2, greedyBorrow), hHalfYr, IndexedSeq(crashOracle)), "Liquidator steals borrower excess collateral")

      // NEGATIVE 4: Spoofed crash oracle without `oracleNftId` -> REJECTED!
      val fakeOracle = new ErgoBox(MinBoxErg, p2pkTree(), Colls.emptyColl, Map(R4 -> LongConstant(80_000_000L)), txId("FAKE_ORC"), 0.toShort, hHalfYr)
      assertRejected(verifyTx(flashLiqIns, flashLiqOuts, hHalfYr, IndexedSeq(fakeOracle)), "Unauthenticated spoofed oracle")
    }
}
