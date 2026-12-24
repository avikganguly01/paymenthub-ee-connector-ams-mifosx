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

From this version on, only Fineract is supported. Fineract CN users stay on the version before.

## How it fits into Payment Hub EE

Payment Hub EE runs payment flows as BPMN processes on Zeebe (Camunda). This connector is the bridge between that orchestration layer and the Fineract core banking backend. It runs Zeebe workers that pick up jobs from the running process (party lookup, quote, transfer, party registration) and turns them into calls to the Fineract API. The reply from Fineract is passed back into the process so the flow can continue. Without this connector, Payment Hub could route and orchestrate a payment but could not check or update accounts in the core.

## Running without Fineract: `ams.local.enabled=false`

`ams.local.enabled` (`AMS_LOCAL_ENABLED`) ships `true`, and every real deployment (Gazelle included) keeps it `true`. The `fin12` profile, active by default (`spring.profiles.active: bb,fin12`), sets it too, so change it with `AMS_LOCAL_ENABLED` or a profile override, not in `application.yml`.

With `false`, a job goes one of three ways:

| What happens with `false` | Zeebe workers |
|---|---|
| **Completed in the worker with made-up values**: nothing is called, and the job succeeds | `block-funds`, `book-funds`, `release-block` (no failure flagged); `payer-local-quote-*`, `payee-quote-*` (a free quote); `payee-commit-transfer-*`; `party-lookup-local-*` (a party built from the tenant's fspId); `interop-party-registration-*` (currency TZS) |
| **Sent to the built-in stub** | the account lookup and transfer of `payee-deposit-transfer-*`, and loan repayment |
| **Sent to Fineract regardless** | `onus-transfer-*`, direct local quotes (`getLocalQuote`), and client and account reads |

**The built-in stub** is a small Fineract imitation inside the connector (`org.mifos.connector.fineractstub`). It is a development aid, not a test of anything:
- It listens on **7070** under `/fineract` (`server.port`, `server.servlet.contextPath`), on every interface. The connector's own API is on **5000** (`camel.server-port`). Neither the image nor the Service publishes 7070, but another pod can reach it at the pod's IP unless a NetworkPolicy blocks it.
- Its paths are `mock-service.local.*` in the `fin12` profile: lookups at `/fineract/savingsaccount`, transfers at `/fineract/savingsaccount/transfers`, loan repayments at `/fineract/transactions/loanrepayment`.
- A lookup always returns the same canned account, and a transfer or repayment always returns 200. No balance is checked or moved.

With `false`, a payment "succeeds" without touching any account. Use it only to run the connector's flows with no Fineract.

## What Fineract needs

- **Version 1.9.0 or later.** It is the first that knows the `Idempotency-Key` header. An older one ignores the key and pays a repeated loan repayment or on-us transfer twice.
- **A payment type that isn't cash.** Fineract shows our transfer code on a booked payment only if the entry has a payment type, and it takes the first type that isn't marked as cash. Without one, a payment that was booked looks as if it wasn't, to this connector and to a person who checks.
- **Optional: no second run after a conflict.** When two postings meet, Fineract runs the request again by itself. The connector does that too, so `org.eclipse.persistence.exceptions.OptimisticLockException` can be taken off Fineract's property `fineract.retry.instances.execute-command.retry-exceptions`. Other programs that use this Fineract then get the conflict and have to try again themselves.

## When a payment is repeated

Zeebe runs a step again when it gets no clear answer. The repeat carries the same `Idempotency-Key`, so Fineract gives its first answer again and doesn't move the money twice.

| Request | Key |
|---|---|
| on-us transfer, loan repayment | `transactionId` |
| hold, booking, release and credit to a savings account | `<transferCode>-<role>`, for example `<transferCode>-PAYER` |

The transfer code of a credit is the `transferId` in `switchTransferRequest`. Without one it is the `transactionId`.

Fineract stores failures under their key too. After a conflict with another posting, the connector goes on with `<key>#2` and so on, up to `<key>#20`. For a hold, booking, release or credit it does the same after any other stored failure, so a workflow that runs a refused step again makes a new attempt. Only "already held" and "already booked" stay the answer. Before `FineractClient` leaves a stored failure behind in this way, it waits 5 seconds and asks for it once more, because Fineract may still be running the request again. It does so once per call.

Each conflict and each failure that Fineract has stored uses up a key. Once `#20` has failed too, its answer stays and a restart no longer helps. Then do the step by hand in Fineract as described below, and end it by hand in the workflow.

Before you restart a step that stopped:
- **On-us transfer:** first look in the payer's account for `Payment Hub on-us payment <transactionId>`. The step looks at the bank as it is now before it asks Fineract with the key. If the payee's identifier or account was removed or closed after a try whose answer was lost, the payment is refused or sent through the switch although it was paid.
- **No answer, HTTP 502 or 503:** a restart sends the same key, so nothing is booked twice, apart from the on-us case above.
- **"This waits for approval in Fineract":** nothing has moved yet. Approve it there and then restart the step, and it gets the result. A restart before the approval gets HTTP 425. After a rejection every restart gets it, so cancel the workflow and send the payment again as a new one.
- **A hold (`block-funds`) that keeps failing, or "Fineract already has a hold for this payment":** if the payer's account in Fineract has the hold, release it there. Then cancel the old workflow and send the payment again as a new one.
- **A booking (`book-funds`) that keeps failing:** never send the payment again, because the payee already has the money. Fix the cause and restart. If that doesn't help, look at the account that has the hold. Only if it has no withdrawal under the transfer code yet, release the hold in Fineract and withdraw the payment's `amount` there (with a fee or commission the hold is a different sum). Give the withdrawal a payment type, the transfer code as receipt number and `INTEROPERATION` as routing code. Check both before you restart: with a typing mistake the restart takes the money again. The restart then ends as done. If it still fails, end the step by hand as done.
- **A release (`release-block`) that keeps failing:** release the hold in Fineract. A restart then ends as done. If it still fails, end the step by hand as done.
- **A credit (`payee-commit-transfer`, `payee-deposit-transfer`) that keeps failing:** the payee may have the money already. Fix the cause and restart: the step finds an earlier credit and ends as done. If that doesn't help, look at the payee's account.
  - It has a deposit under the transfer code: end the step by hand as done (`transferCreateFailed` is `false`).
  - It has none, and the `expiration` in `switchTransferRequest` has passed: never pay by hand, because the payer gets the money back. End the step by hand as failed (`transferCreateFailed` is `true`).
  - It has none, and the transfer hasn't expired: deposit the `amount` in Fineract, with a payment type, the transfer code as receipt number and `INTEROPERATION` as routing code. Check both before you restart: with a typing mistake the restart pays again. The restart then ends as done. If it still fails, end the step by hand as done.
- **A credit or loan repayment that was refused:** don't pay by hand. The payment has been reported as failed, and the payer gets the money back.
- **"The loan is closed or unknown":** Fineract looks for open loans only, so an earlier try may have paid the loan off. Look in the loan for a repayment with this amount and date. If it is there, end the step by hand as done, because every restart gets the same answer.
- **HTTP 400, 403, 409 or 500 that comes back after a restart of a loan repayment or an on-us transfer:** Fineract has probably stored it, and then it won't change. Check in Fineract that nothing was booked, and then send the payment again as a new one.
- **HTTP 425:** Fineract is still working on the first request, so a later restart gets the result. If it never stops answering 425, Fineract ended before it could store the result, and the money may have moved. Check there.
- **An old payment:** Fineract's job "Purge Processed Commands" deletes stored successes after `purge-processed-commands-older-than-days`. After that, a restarted loan repayment or on-us transfer is paid again. Check in Fineract first.

## Outgoing calls

Calls through `FineractClient` ignore `http.proxyHost` and `javax.net.ssl.keyStore`; our certificate comes from `ams.local.keystore-path`. They wait 5 seconds to connect and 30 seconds for an answer, and are not sent again or redirected. All steps that move money use it. The on-us transfer sends no certificate of ours, and its limits are `ams.local.onus.connect-timeout` (5 seconds) and `ams.local.onus.read-timeout` (60 seconds).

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
