# Ergo Trustless Lending — Over-Collateralized Loans & Atomic Flash Loans

> **Permissionless ERG-backed lending with borrower-protective partial liquidation and zero-collateral single-transaction Atomic Flash Loans on Ergo Sigma v6 (`treeVersion = 3`).**

[![CI](https://github.com/a-shannon/ergo-trustless-lending/actions/workflows/ci.yml/badge.svg)](https://github.com/a-shannon/ergo-trustless-lending/actions/workflows/ci.yml)
[![Interactive Simulator](https://img.shields.io/badge/Interactive-Flash%20Loan%20Lab-22c55e)](https://a-shannon.github.io/ergo-trustless-lending/)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

## Composable eUTXO DeFi: Single-Transaction Atomic Flash-Loan Liquidation

Because Ergo validates every input box against the **entire atomic output set of a transaction**, zero-collateral Flash Loans require no callbacks, no reentrancy guards, and no virtual-machine stack frames!
- `AtomicFlashLoanPool` simply checks that `OUTPUTS(0)` recreates itself with **100% of its token liquidity plus `>= 0.09%` ERG fee**. If the borrower fails to repay by even `1 nanoERG`, the entire transaction fails at Ergo L1 consensus as if it never happened.
- Composed with `CollateralLoanVault` in the **exact same transaction**, a zero-capital liquidator borrows `1,000 ERG`, liquidates an under-collateralized loan (`CR < 130%`), pays the lender in full, returns `11.80 ERG` excess collateral to the borrower, repays `1,000.90 ERG` to the flash pool, and pockets **`+3.30 ERG` pure atomic profit**—for just **`649` total cost (`0.06%` of a block)!**

---

## Two Composable DeFi Contracts

| Contract | Plain Role | ErgoTree Size | Measured Sigma v6 Block Cost |
| :--- | :--- | ---: | ---: |
| **`CollateralLoanVault`** | Over-collateralized ERG loan vault tracking linear per-block APR (`262,800` blocks/yr) and reading an authenticated `CONTEXT.dataInputs(0)` oracle (`oracleNftId`). Supports healthy repay (`R4 == SELF.id` receipts) and permissionless liquidation when `CR < 130%`, capping liquidator seizure at `debtValue × (1 + bonusBps)` and forcing 100% of remaining excess ERG back to the borrower! | **663 B** | **189** (`0.02%` of 1M) Healthy repay w/ APR |
| **`AtomicFlashLoanPool`** | Singleton zero-collateral ERG + native-token flash-loan vault (`poolNftId`, `0.09%` fee). Composes atomically with `CollateralLoanVault` inside one Ergo transaction! | **383 B** | **649** (`0.06%` of 1M) **Combined** Atomic Flash-Loan Liquidation across both boxes! |

> **Reference Node Parity:** Both contracts are verified **2/2 byte-for-byte identical** against the official Ergo v6 reference node (`ergo-6.0.3.jar` `/script/p2sAddress` `treeVersion = 3` and `/script/addressToTree`).

---

## Live Interactive Lending & Flash-Loan Lab

Launch **[Ergo Flash-Loan & Partial Liquidation Simulator](https://a-shannon.github.io/ergo-trustless-lending/)**:
- Drag the ERG/Debt oracle price slider to watch the loan's Collateral Ratio cross the **130% liquidation threshold**, then execute a 1-click **Zero-Capital Atomic Flash-Loan Liquidation** inspecting exact ERG flows (Flash Pool repayment, Lender repayment, Borrower excess refund, and Liquidator profit)!
- Test adversarial attacks: **1-nanoERG Flash-Fee Skim**, **Healthy Loan Liquidation**, **Stealing Borrower Excess Collateral**, and **Spoofed Unauthenticated Oracle**.

---

## Quick Start

```bash
# Run Healthy Repay, Adversarial Guards & Live Single-Tx Atomic Flash-Loan Liquidation tests
sbt test

# Compile both contracts and print mainnet P2S addresses
sbt "run demo"

# Optional: Verify 2/2 byte-for-byte parity against a local Ergo v6 reference node
sbt "run node-parity http://127.0.0.1:9052"
```

## Scope & Honest Limitations

- Reference specification, executable Sigma v6 test suite, and educational simulator; **not** externally audited or deployed with live mainnet funds.
- **Oracle Dependency & Bad Debt:** Liquidation safety relies on a timely, accurate `oracleNftId` feed (`CONTEXT.dataInputs(0)`). If ERG crashes faster than `1 + liqBonus` (instant `CR < 100%`), `maxSeize` caps cleanly at `SELF.value` so the loan remains liquidatable without deadlocking, though the lender absorbs uncovered shortfall.

## License

MIT — see [LICENSE](LICENSE).
