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

class EightGateHardeningSpec extends AnyFlatSpec with Matchers {

  private val CostLimit: Long        = 1_000_000L
  private val OneErg: Long           = 1_000_000_000L
  private val MinBoxErg: Long        = 1_000_000L
  private val DebtToken: Array[Byte] = Blake2b256.hash("SIGUSD_DEBT_TOKEN".getBytes("UTF-8"))
  private val ExtraTok: Array[Byte]  = Blake2b256.hash("RSBTC_POOL_TOKEN".getBytes("UTF-8"))
  private val DustTok: Array[Byte]   = Blake2b256.hash("ATTACKER_DUST_TOKEN".getBytes("UTF-8"))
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
  // SUITE 1: CollateralLoanVault — Stale/Future Oracle, Negative APR, Abusive minBox & Bounds
  // =================================================================================================
  "CollateralLoanVault (8-Gate Hardening)" should
    "reject stale/future/over-max oracle, negative APR, abusive minBox collateral theft, and invalid ratio/bonus bounds" in {
      val (loanTree, _) = LendingContracts.compileV6(LendingContracts.CollateralLoanVaultScript, LendingContracts.loanEnv(DebtToken, OracleNft))
      val lenderTree     = p2pkTree()
      val borrowerTree   = p2pkTree()
      val liquidatorTree = p2pkTree()
      val lenderH        = Blake2b256.hash(lenderTree.bytes)
      val borrowerH      = Blake2b256.hash(borrowerTree.bytes)

      val h0      = 3_500_000
      val hHalfYr = h0 + 131_400

      val loanBox = new ErgoBox(
        100L * OneErg, loanTree, Colls.emptyColl,
        Map(
          R4 -> LongArrayConstant(Array(1000L, h0.toLong, 1000L, 13000L, 500L, MinBoxErg)),
          R5 -> bytesColl(lenderH, borrowerH)
        ),
        txId("LOAN_8G"), 0.toShort, h0
      )
      val lenderRepay    = new ErgoBoxCandidate(MinBoxErg, lenderTree, hHalfYr, Colls.fromItems(tok(DebtToken, 1050L)), Map(R4 -> ByteArrayConstant(loanBox.id)))
      val borrowerExcess = new ErgoBoxCandidate(11_800_000_000L, borrowerTree, hHalfYr, Colls.emptyColl, Map(R4 -> ByteArrayConstant(loanBox.id)))
      val liqOuts        = IndexedSeq(lenderRepay, borrowerExcess, new ErgoBoxCandidate(88_199_000_000L, liquidatorTree, hHalfYr))

      // 1) Gate 4 CRITICAL: Stale crash oracle (created 200 blocks ago > 60 maxOracleAge!) MUST BE REJECTED!
      val staleOracle = new ErgoBox(MinBoxErg, p2pkTree(), Colls.fromItems(tok(OracleNft)), Map(R4 -> LongConstant(80_000_000L)), txId("STALE_ORC"), 0.toShort, hHalfYr - 200)
      assertRejected(verifyTx(IndexedSeq(loanBox), liqOuts, hHalfYr, IndexedSeq(staleOracle)), "stale oracle (200 blocks old)")

      // 2) Gate 4: Future-dated oracle (creationHeight > HEIGHT) MUST BE REJECTED!
      val futureOracle = new ErgoBox(MinBoxErg, p2pkTree(), Colls.fromItems(tok(OracleNft)), Map(R4 -> LongConstant(80_000_000L)), txId("FUT_ORC"), 0.toShort, hHalfYr + 50)
      assertRejected(verifyTx(IndexedSeq(loanBox), liqOuts, hHalfYr, IndexedSeq(futureOracle)), "future oracle creationHeight > HEIGHT")

      // 3) Gate 4: Absurd oracle price > total ERG supply (10^17 nanoERG/tok) MUST BE REJECTED!
      val absurdOracle = new ErgoBox(MinBoxErg, p2pkTree(), Colls.fromItems(tok(OracleNft)), Map(R4 -> LongConstant(200_000_000_000_000_000L)), txId("ABS_ORC"), 0.toShort, hHalfYr)
      assertRejected(verifyTx(IndexedSeq(loanBox), IndexedSeq(lenderRepay, new ErgoBoxCandidate(99_999_000_000L, liquidatorTree, hHalfYr)), hHalfYr, IndexedSeq(absurdOracle)), "oracle price > 1e17 total ERG supply")

      // 4) Gate 1 CRITICAL: Abusive minBox = 50 ERG lets liquidator skip borrower excess return & steal 11.80 ERG!
      val abusiveMinBoxLoan = new ErgoBox(
        100L * OneErg, loanTree, Colls.emptyColl,
        Map(
          R4 -> LongArrayConstant(Array(1000L, h0.toLong, 1000L, 13000L, 500L, 50L * OneErg)),
          R5 -> bytesColl(lenderH, borrowerH)
        ),
        txId("LOAN_MINBOX"), 0.toShort, h0
      )
      val freshCrashOracle = new ErgoBox(MinBoxErg, p2pkTree(), Colls.fromItems(tok(OracleNft)), Map(R4 -> LongConstant(80_000_000L)), txId("FRESH_ORC"), 0.toShort, hHalfYr)
      val stealExcessOuts = IndexedSeq(
        new ErgoBoxCandidate(MinBoxErg, lenderTree, hHalfYr, Colls.fromItems(tok(DebtToken, 1050L)), Map(R4 -> ByteArrayConstant(abusiveMinBoxLoan.id))),
        new ErgoBoxCandidate(99_999_000_000L, liquidatorTree, hHalfYr) // steals borrower's 11.80 ERG!
      )
      assertRejected(verifyTx(IndexedSeq(abusiveMinBoxLoan), stealExcessOuts, hHalfYr, IndexedSeq(freshCrashOracle)), "abusive minBox skips borrower excess return")

      // 5) Gate 1 CRITICAL: Negative APR (-10000 bps) wipes out debt so attacker repays 1 token to steal 100 ERG!
      val negAprLoan = new ErgoBox(
        100L * OneErg, loanTree, Colls.emptyColl,
        Map(
          R4 -> LongArrayConstant(Array(1000L, h0.toLong, -10000L, 13000L, 500L, MinBoxErg)),
          R5 -> bytesColl(lenderH, borrowerH)
        ),
        txId("LOAN_NEGAPR"), 0.toShort, h0
      )
      val cheapRepay = IndexedSeq(
        new ErgoBoxCandidate(MinBoxErg, lenderTree, hHalfYr, Colls.fromItems(tok(DebtToken, 500L)), Map(R4 -> ByteArrayConstant(negAprLoan.id))),
        new ErgoBoxCandidate(100L * OneErg, borrowerTree, hHalfYr, Colls.emptyColl, Map(R4 -> ByteArrayConstant(negAprLoan.id)))
      )
      assertRejected(verifyTx(IndexedSeq(negAprLoan), cheapRepay, hHalfYr), "negative APR debt reduction")

      // 6) Gate 1: Invalid liqBonus > 5000 bps rejected
      val badBonusLoan = new ErgoBox(
        100L * OneErg, loanTree, Colls.emptyColl,
        Map(
          R4 -> LongArrayConstant(Array(1000L, h0.toLong, 1000L, 13000L, 9000L, MinBoxErg)),
          R5 -> bytesColl(lenderH, borrowerH)
        ),
        txId("LOAN_BADBON"), 0.toShort, h0
      )
      assertRejected(
        verifyTx(
          IndexedSeq(badBonusLoan),
          IndexedSeq(
            new ErgoBoxCandidate(MinBoxErg, lenderTree, hHalfYr, Colls.fromItems(tok(DebtToken, 1050L)), Map(R4 -> ByteArrayConstant(badBonusLoan.id))),
            new ErgoBoxCandidate(99_999_000_000L, liquidatorTree, hHalfYr)
          ),
          hHalfYr,
          IndexedSeq(freshCrashOracle)
        ),
        "excessive liqBonus > 5000 bps"
      )
    }

  // =================================================================================================
  // SUITE 2: AtomicFlashLoanPool — Multi-Token Theft (tokens(2..n)) & Fee/Counter Bounds
  // =================================================================================================
  "AtomicFlashLoanPool (8-Gate Hardening)" should
    "block theft of tokens(2..n) in multi-token flash pools and enforce two-sided fee/counter/freshness bounds" in {
      val (flashTree, _) = LendingContracts.compileV6(LendingContracts.AtomicFlashLoanPoolScript, LendingContracts.flashEnv(PoolNft))
      val h0             = 3_500_000

      // 1) Gate 4 CRITICAL: 3-token Flash Pool [PoolNft, DebtToken(50k), ExtraTok(100 rsBTC)]
      //    Attacker replaces tokens(2) with (DustTok, 1L) and steals all 100 rsBTC!
      val multiPool = new ErgoBox(
        1000L * OneErg, flashTree,
        Colls.fromItems(tok(PoolNft), tok(DebtToken, 50_000L), tok(ExtraTok, 100L)),
        Map(R4 -> LongArrayConstant(Array(9L, MinBoxErg, 0L))),
        txId("FLASH_MULTI"), 0.toShort, h0
      )
      val stolenTokSucc = new ErgoBoxCandidate(
        1000L * OneErg + 900_000_000L, flashTree, h0 + 1,
        Colls.fromItems(tok(PoolNft), tok(DebtToken, 50_000L), tok(DustTok, 1L)),
        Map(R4 -> LongArrayConstant(Array(9L, MinBoxErg, 1L)))
      )
      val attackerLoot = new ErgoBoxCandidate(MinBoxErg, p2pkTree(), h0 + 1, Colls.fromItems(tok(ExtraTok, 100L)))
      assertRejected(verifyTx(IndexedSeq(multiPool), IndexedSeq(stolenTokSucc, attackerLoot), h0 + 1), "3rd token (rsBTC) theft from multi-token flash pool")

      // Positive control: returning ALL 3 tokens intact + 0.09% fee SUCCEEDS!
      val honestMultiSucc = new ErgoBoxCandidate(
        1000L * OneErg + 900_000_000L, flashTree, h0 + 1,
        Colls.fromItems(tok(PoolNft), tok(DebtToken, 50_000L), tok(ExtraTok, 100L)),
        Map(R4 -> LongArrayConstant(Array(9L, MinBoxErg, 1L)))
      )
      verifyTx(IndexedSeq(multiPool), IndexedSeq(honestMultiSucc), h0 + 1).get._1 shouldBe true

      // 2) Gate 1: Zero fee (feeBps == 0, minFeeErg == 0) rejected
      val zeroFeePool = new ErgoBox(
        100L * OneErg, flashTree, Colls.fromItems(tok(PoolNft)),
        Map(R4 -> LongArrayConstant(Array(0L, 0L, 0L))),
        txId("FLASH_0FEE"), 0.toShort, h0
      )
      val zeroFeeSucc = new ErgoBoxCandidate(100L * OneErg, flashTree, h0 + 1, Colls.fromItems(tok(PoolNft)), Map(R4 -> LongArrayConstant(Array(0L, 0L, 1L))))
      assertRejected(verifyTx(IndexedSeq(zeroFeePool), IndexedSeq(zeroFeeSucc), h0 + 1), "zero flash fee (feeBps=0, minFeeErg=0)")

      // 3) Gate 1: Negative minFeeErg rejected
      val negFeePool = new ErgoBox(
        100L * OneErg, flashTree, Colls.fromItems(tok(PoolNft)),
        Map(R4 -> LongArrayConstant(Array(0L, -OneErg, 0L))),
        txId("FLASH_NEGFEE"), 0.toShort, h0
      )
      val negFeeSucc = new ErgoBoxCandidate(99L * OneErg, flashTree, h0 + 1, Colls.fromItems(tok(PoolNft)), Map(R4 -> LongArrayConstant(Array(0L, -OneErg, 1L))))
      assertRejected(verifyTx(IndexedSeq(negFeePool), IndexedSeq(negFeeSucc), h0 + 1), "negative minFeeErg drain")

      // 4) Gate 3: Stale creationHeight == SELF.creationHeight at h0 + 20 rejected (rent grief)
      val staleFlashSucc = new ErgoBoxCandidate(
        1000L * OneErg + 900_000_000L, flashTree, h0, // EIP-39 legal stale creationHeight!
        Colls.fromItems(tok(PoolNft), tok(DebtToken, 50_000L), tok(ExtraTok, 100L)),
        Map(R4 -> LongArrayConstant(Array(9L, MinBoxErg, 1L)))
      )
      assertRejected(verifyTx(IndexedSeq(multiPool), IndexedSeq(staleFlashSucc), h0 + 20), "stale creationHeight on flash pool")
    }

  // =================================================================================================
  // GATE 5: Worst-Case Serialized ErgoBox <= 4,096 B for Every Contract
  // =================================================================================================
  "Gate 5 (Worst-Case ErgoBox Serialization)" should "stay strictly <= 4,096 B for every TRUSTLESS-LENDING contract" in {
    val (loanTree, loanBytes)   = LendingContracts.compileV6(LendingContracts.CollateralLoanVaultScript, LendingContracts.loanEnv(DebtToken, OracleNft))
    val (flashTree, flashBytes) = LendingContracts.compileV6(LendingContracts.AtomicFlashLoanPoolScript, LendingContracts.flashEnv(PoolNft))

    val h1 = Blake2b256.hash("LENDER_HASH".getBytes("UTF-8"))
    val h2 = Blake2b256.hash("BORROW_HASH".getBytes("UTF-8"))
    val worstLoan = new ErgoBox(
      Long.MaxValue / 2L, loanTree, Colls.emptyColl,
      Map(
        R4 -> LongArrayConstant(Array(Long.MaxValue / 2L, Int.MaxValue.toLong, 10000L, 20000L, 1000L, MinBoxErg)),
        R5 -> bytesColl(h1, h2)
      ),
      txId("WORST_LOAN"), Short.MaxValue, Int.MaxValue
    )
    // Worst-case flash pool with 8 liquid tokens + pool NFT
    val manyToks = (0 until 8).map(i => tok(Blake2b256.hash(s"TOK_$i".getBytes("UTF-8")), Long.MaxValue / 2L))
    val worstFlash = new ErgoBox(
      Long.MaxValue / 2L, flashTree, Colls.fromItems((tok(PoolNft) +: manyToks): _*),
      Map(R4 -> LongArrayConstant(Array(100L, OneErg, Long.MaxValue - 1L))),
      txId("WORST_FLASH"), Short.MaxValue, Int.MaxValue
    )

    val loanBoxBytes  = ErgoBox.sigmaSerializer.toBytes(worstLoan).length
    val flashBoxBytes = ErgoBox.sigmaSerializer.toBytes(worstFlash).length
    println(f"[Gate 5 LENDING] CollateralLoanVault: ErgoTree=${loanBytes.length}%4d B | WorstErgoBox=$loanBoxBytes%4d B (<= 4096)")
    println(f"[Gate 5 LENDING] AtomicFlashLoanPool: ErgoTree=${flashBytes.length}%4d B | WorstErgoBox=$flashBoxBytes%4d B (<= 4096, 9 tokens)")
    loanBoxBytes should be <= 4096
    flashBoxBytes should be <= 4096
  }
}
