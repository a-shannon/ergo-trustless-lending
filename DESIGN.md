# Protocol & Accounting Design — `ergo-trustless-lending`

## 1. Zero-Callback eUTXO Flash Loans (`AtomicFlashLoanPool`, `497 B` ErgoTree · `928 B` worst `ErgoBox`)

Unlike EVM flash loans (which invoke an arbitrary reentrant callback `onFlashLoan(...)` and need reentrancy locks), Ergo's declarative eUTXO model verifies the **post-state directly**:
```scala
val isFlashRepaid =
  stateOk &&
  succ.propositionBytes == SELF.propositionBytes &&
  tokensReturned &&
  succ.value.toBigInt >= SELF.value.toBigInt + reqFeeBig &&
  succ.R4[Coll[Long]].getOrElse(Coll[Long]()) == Coll(feeBps, minFeeErg, flashCnt + 1L) &&
  succ.creationInfo._1 >= HEIGHT - 5 &&
  succ.creationInfo._1 <= HEIGHT
```
`tokensReturned` zips `SELF.tokens` with `succ.tokens` (`forall`) so **every** token slot `0..n-1` is 100% conserved, `stateOk` enforces two-sided fee/counter bounds (`feeBps ∈ [0, 10000]`, `minFeeErg >= 0`, `feeBps > 0 || minFeeErg > 0`), and `INPUTS.filter(poolNft).size == 1` guarantees single-pool uniqueness within the transaction.

---

## 2. Borrower Excess Collateral Protection (`CollateralLoanVault`, `862 B` ErgoTree · `1,008 B` worst `ErgoBox`)

Many naive CDP contracts let a liquidator seize 100% of collateral upon hitting `CR < 130%`. `CollateralLoanVaultScript` computes overflow-free `BigInt` linear interest (`elapsed * annualRateBps / (10000 * 262800)`), enforces two-sided parameter bounds (`rateBps ∈ [0, 100000]`, `liqRatio ∈ [10000, 100000]`, `liqBonus ∈ [0, 5000]`, `minBox ∈ [0.001, 0.1] ERG`), authenticates a **fresh** `CONTEXT.dataInputs(0)` oracle (`tokens(0) == (oracleNftId, 1L)`, `borrowH <= creationInfo._1 <= HEIGHT`, age `<= 60` blocks, `0 < nanoPerTok <= 1e17`), caps liquidator seizure strictly at:
```scala
val maxSeizeB = (debtValBig * (10000L + liqBonus).toBigInt) / 10000.toBigInt
val maxSeize  = if (maxSeizeB >= SELF.value.toBigInt) SELF.value else maxSeizeB.toLong
val excessErg = SELF.value - maxSeize
```
and enforces an `R4 == SELF.id`-bound output paying `>= excessErg` straight back to `borrowerPayHash` whenever `excessErg >= minBox`. Both `lenderPaid` and `borrowerExcess` bind `R4 == SELF.id`, eliminating multi-loan double-satisfaction!
