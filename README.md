# paymenthub-ee-connector-ams-mifosx

The connector that lets Payment Hub EE talk to the Mifos/Fineract core banking system (the Account Management System) to look up accounts and move money.

[![License](https://img.shields.io/badge/License-MPL--2.0-blue.svg)](LICENSE)

## What it does

- Looks up and validates accounts and clients in Fineract (by account, party id, or mobile number).
- Registers and removes interoperable party identifiers so a Fineract account can be reached from the payment switch.
- Gets a local quote from the core for an incoming transfer.
- Moves money against the core: deposits into savings accounts and repayments on loans.
- Reads account details and transaction history from the core.
- Supports more than one tenant (financial institution) in the same running service.

## How it fits into Payment Hub EE

Payment Hub EE runs payment flows as BPMN processes on Zeebe (Camunda). This connector is the bridge between that orchestration layer and the Fineract core banking backend. It runs Zeebe workers that pick up jobs from the running process (party lookup, quote, transfer, party registration) and turns them into calls to the Fineract API. The reply from Fineract is passed back into the process so the flow can continue. Without this connector, Payment Hub could route and orchestrate a payment but could not check or update accounts in the core.

## Running without Fineract: `ams.local.enabled=false`

`ams.local.enabled` (`AMS_LOCAL_ENABLED`) chooses where three calls go. It ships `true`, and every real deployment (Gazelle included) keeps it `true`:

| Call | `true` | `false` |
|---|---|---|
| Party / account lookup (`getExternalAccount`) | Fineract `ams.local.interop` | the built-in stub |
| Transfer (`sendTransfer`) | Fineract, retried on Fineract's 409 conflict | the built-in stub |
| Loan repayment (`repayLoan`) | Fineract `ams.local.loan` | the built-in stub |

Every other call (quotes, client and account reads, party registration) goes to Fineract whatever the setting.

**The built-in stub** is a small Fineract imitation inside the connector (`org.mifos.connector.fineractstub`). It is a development aid, not a test of anything:
- It listens on **7070** under `/fineract` (`server.port`, `server.servlet.contextPath`). The connector's own API is on **5000** (`camel.server-port`), the only port the image exposes, so the stub is reachable only from inside the pod.
- Its paths are `mock-service.local.*` in the `fin12` profile (on by default: `spring.profiles.active: bb,fin12`): lookups at `/fineract/savingsaccount`, transfers at `/fineract/savingsaccount/transfers`, loan repayments at `/fineract/transactions/loanrepayment`.
- A lookup always answers the same canned account, and a transfer or repayment always answers 200. No balance is checked or moved.

With `false`, a payment "succeeds" without touching any account. Use it only to run the connector's flows with no Fineract.

## Tech stack

- Java 21
- Spring Boot 3.4
- Apache Camel 4 (routes plus the CXF JAX-RS REST client for the Fineract API)
- Zeebe (Camunda) job workers
- Gradle build
- Depends on `paymenthub-ee-bom` (shared version management) and `paymenthub-ee-core`

## Branches

- `dev` is the active development branch — all PRs should target `dev`.
- `main` holds released versions.

## Contributing

See [contributing.md](contributing.md), our [Code of Conduct](CODE_OF_CONDUCT.md) and the [security policy](security.md).
