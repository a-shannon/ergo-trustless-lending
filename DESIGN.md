# Protocol & Accounting Design — `ergo-trustless-lending`

## 1. Zero-Callback eUTXO Flash Loans (`AtomicFlashLoanPool`, `383 B`)

Unlike EVM flash loans (which invoke an arbitrary reentrant callback `onFlashLoan(...)` and need reentrancy locks), Ergo's declarative eUTXO model verifies the **post-state directly**:
```scala
val isFlashRepaid =
  stateOk &&
  succ.propositionBytes == SELF.propositionBytes &&
  tokensReturned &&
  succ.value >= SELF.value + reqFee &&
  succ.R4[Coll[Long]].getOrElse(Coll[Long]()) == Coll(feeBps, minFeeErg, flashCnt + 1L)
```
There is **no reentrancy attack surface**, no external call stack, and `INPUTS.filter(poolNft).size == 1` guarantees single-pool uniqueness within the transaction.

---

## 2. Borrower Excess Collateral Protection (`CollateralLoanVault`, `663 B`)

Many naive CDP contracts let a liquidator seize 100% of collateral upon hitting `CR < 130%`. `CollateralLoanVaultScript` computes exact accrued linear interest (`elapsed * annualRateBps / (10000 * 262800)`), authenticates `CONTEXT.dataInputs(0).tokens(0) == (oracleNftId, 1L)`, caps liquidator seizure strictly at:
```scala
val maxSeizeB = (debtValBig * (10000L + liqBonus).toBigInt) / 10000.toBigInt
val maxSeize  = if (maxSeizeB >= SELF.value.toBigInt) SELF.value else maxSeizeB.toLong
val excessErg = SELF.value - maxSeize
```
and enforces an `R4 == SELF.id`-bound output paying `>= excessErg` straight back to `borrowerPayHash` whenever `excessErg >= minBox`. Both `lenderPaid` and `borrowerExcess` bind `R4 == SELF.id`, eliminating multi-loan double-satisfaction!
