# paymenthub-ee-connector-ams-mifosx

The connector that lets Payment Hub EE talk to the Mifos/Fineract core banking system (the Account Management System) to look up accounts and move money.

[![License](https://img.shields.io/badge/License-MPL--2.0-blue.svg)](LICENSE)

## What it does

- Looks up and validates accounts and clients in Fineract (by account, party id, or mobile number).
- Registers and removes interoperable party identifiers so a Fineract account can be reached from the payment switch.
- Gets a local quote from the core for an incoming transfer.
- Moves money in the core: holds, bookings, releases, credits, on-us transfers and loan repayments.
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
| **Sent to Fineract regardless** | `onus-transfer-*`, client and account reads, and the look for an earlier deposit when a transfer of `payee-deposit-transfer-*` has expired |

**The built-in stub** is a small Fineract imitation inside the connector (`org.mifos.connector.fineractstub`). It is a development aid, not a test of anything:
- Its paths begin with `/fineract` and are on both ports (see "Ports and paths"). Whoever reaches the connector reaches the stub too.
- Its paths are `mock-service.local.*` in the `fin12` profile: lookups at `/fineract/savingsaccount`, transfers at `/fineract/savingsaccount/transfers`, loan repayments at `/fineract/transactions/loanrepayment`.
- A lookup always returns the same canned account, and a transfer or repayment always returns 200. No balance is checked or moved.

With `false`, a payment "succeeds" without touching any account. Use it only to run the connector's flows with no Fineract.

## Ports and paths

One web server listens on two ports. Every path is on both.

| Setting | Default | Listens on |
|---|---|---|
| `camel.server-port` (`CAMEL_SERVER_PORT`) | 5000 | every address |
| `server.port` (`SERVER_PORT`) | 7070 | `server.address`, by default every address |

| Path | What it does |
|---|---|
| `GET /ams/accounts/{identifierType}/{identifier}/status`, `/accountname`, `/balance`, `/transactions` | reads an account in the bank named by `Platform-TenantId` |
| `GET /ams/accounts/{identifierType}/{identifier}/statemententries` | always answers 204 |
| `POST /batches/{batchId}?command=authorize` | checks the payer's funds for a batch. When 1000 checks are waiting it answers 503 and accepts nothing. Accepted checks are kept in memory only, so a restart loses those that are still waiting |
| `GET /` | answers 200 |
| `/fineract/actuator/health` | the health check |
| `/fineract/swagger-ui.html`, `/fineract/v3/api-docs` | the API pages |
| `/fineract/savingsaccount`, `/fineract/transactions` | the built-in stub |

Don't set `server.servlet.context-path` (`SERVER_SERVLET_CONTEXT_PATH`). It would move all of these paths.

An account path answers in one of these ways:

| What happened | Answer |
|---|---|
| nobody has the identifier | 404 with "No account for ..." |
| the bank isn't configured | 400 with "Unknown tenant ..." |
| Fineract answered the lookup with an error | its status |
| the lookup got no answer, or none that can be read | `status`: 503. The others: 400 without a body |
| the account was found, and then Fineract answered with an error | its status without a body. `transactions` and the image in `accountname` pass on what Fineract says |
| the account was found, and then no answer came, or none that can be read | 500 without a body |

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

The transfer code of a credit is the `transferId` in `switchTransferRequest`. Without such a request it is the `transactionId`.

Fineract stores failures under their key too. After a conflict with another posting, the connector goes on with `<key>#2` and so on, up to `<key>#20`. For a hold, booking, release or credit it does the same after any other stored failure, so a workflow that runs a refused step again makes a new attempt. Only "already held" and "already booked" stay the answer. Before `FineractClient` leaves a stored failure behind in this way, it waits 5 seconds and asks for it once more, because Fineract may still be running the request again. It does so once per call.

Each conflict and each failure that Fineract has stored uses up a key. One try makes at most three more attempts after new conflicts, then Zeebe tries again. Once `#20` has failed too, its answer stays and a restart no longer helps. Then use the table below.

After the connector was killed and runs again, its open steps start again by themselves after about 5 minutes. Then look for steps that have stopped, because a transfer from the switch can have expired in the meantime.

### When a step has stopped

Fix the cause and restart the step. It sends the same key, so nothing is paid twice. Only in two cases look in Fineract before you restart:
- **On-us transfer:** see the table.
- **Loan repayment older than Fineract's `purge-processed-commands-older-than-days`:** its stored answer is deleted, so a restart pays it again.

Some errors need patience, not the table:
- **No answer, HTTP 502, 503 or 504:** Fineract couldn't be reached or took too long. Restart later. For an on-us transfer see the table first.
- **"This waits for approval in Fineract":** nothing has moved yet. Approve it there and restart. But if the `expiration` of a credit has passed, the payer can get the money back: reject it there and restart, and the step refuses the transfer.
- **HTTP 425:** Fineract is still working on the first request. Restart later. If it never stops, find the request in Fineract's audit list. If it still waits for approval, see the point above. If a credit was rejected, never pay it by hand, but end the step as failed. In all other cases use the table.

If a restart doesn't help, use this table. "Fineract says no again" means HTTP 400, 403 or 500 after the restart, a 409 after several restarts, or a 425 that never stops.

| Step | What to do |
|---|---|
| `onus-transfer` | Does the payer's account have the entry `Payment Hub on-us payment <transactionId>`?<br>**Yes:** end the step as done. A restart could refuse the payment or send it through the switch.<br>**No:** restart. If Fineract says no again, cancel the workflow and send a new payment. |
| `block-funds` | Release the hold if the payer's account has it. Cancel the workflow and send a new payment. |
| `book-funds` | Never send a new payment, because the payee has the money. Does the account with the hold have a withdrawal under the transfer code?<br>**Yes:** end the step as done.<br>**No:** release the hold, withdraw the `amount` by hand (the hold can differ by a fee), and restart. |
| `release-block` | Release the hold and restart. |
| `payee-commit-transfer`, `payee-deposit-transfer` | **If the `expiration` in `switchTransferRequest` has passed:** pay nothing by hand, only restart. The step then refuses the transfer or stops with the message in the next row.<br>**If not:** does the payee's account have a deposit under the transfer code?<br>**Yes:** end the step as done.<br>**No:** deposit the `amount` by hand (`payee-deposit-transfer`: the one in `channelRequest`) and restart. |
| the same, with "The transfer has expired, but the payee has the money" | Look up the transfer in the switch itself. Some versions answer every query with `COMMITTED`.<br>**The payer got the money back:** undo the deposit in Fineract and restart. The step then refuses the transfer.<br>**The payer has paid, or the switch still holds the transfer:** end the step as done. The workflow then tells the switch. If the switch refuses that and the payer gets the money back, undo the deposit. |
| `release-block` or a credit, with "The account has too many entries" (50,000 deposits or withdrawals) | Look for the transfer code in the account in Fineract.<br>**Release, there is a withdrawal:** end the step with `transferReleaseFailed` set to `true`. **There is none:** end it as done.<br>**Credit, there is a deposit:** go on as in the row above, but if you undo the deposit, end the step as failed instead of restarting it. **There is none:** end the step as failed.<br>An entry that was undone doesn't count. |
| `payee-loan-transfer`, with "The loan is closed or unknown", or if Fineract says no again | Does the loan (`accountNumber`) have a repayment of this amount on the `requestedDate`? Check that it doesn't belong to another payment.<br>**Yes:** end the step as done.<br>**No:** end the step as failed. The sender has to pay again. |

- **Transfer code:** for a credit see above. For a hold, booking or release it is `transferCode`, or `transactionId` if that isn't set. In Fineract it is the receipt number of the entry. If our entries don't show it (see "What Fineract needs"), look for the amount and the date.
- **By hand:** give the entry a payment type, the transfer code as receipt number and `INTEROPERATION` as routing code. Check both before you restart: with a typing mistake the money moves again. If the restart fails although the money has moved, end the step as done.
- **Undo:** use Fineract's "undo". Its "reverse" adds an entry that looks like our deposit. After an undo, restart only once the transfer has expired. Until then the step ends as done although the payee has nothing. If you undid it by mistake and it hasn't expired, deposit the money again by hand and end the step as done.
- **End as done:** complete the step with `onUsTransferFailed` (on-us), `transferReleaseFailed` (release) or `transferCreateFailed` (booking, credit, loan repayment) set to `false`. `block-funds` reads `transferPrepareFailed`, but is never ended by hand.
- **End as failed:** complete it with `transferCreateFailed` set to `true`, and the reason in `errorCode` and `errorInformation`. Without `errorInformation` the switch is told that the payee has the money.
- **`inbound_transfer-mifos`** sends `fineractResponseBody` to the sender as the callback. So set it too, to a text, when you end one of its steps.
- **A refused credit or loan repayment** must not be paid by hand, because the payer gets the money back.

## How a step fails

The job workers follow core's [How a step fails](https://github.com/avikganguly01/paymenthub-ee-core/blob/lite/README.md#how-a-step-fails).

`FineractErrors` decides what an error of Fineract means. If its code is in one of the refusal lists there, the step fails at once. Any other error is tried again. A step that moves money then stops for a person.

To add a code, put it in `REFUSALS` in `FineractErrors` and in the list in `FineractErrorsTest`. Add only a code that means that Fineract has booked nothing and will say the same next time. With any other code a payment is reported as failed although the money has moved.

## Quotes, lookups and registrations

These steps move no money. If Fineract says no, or doesn't know the account or the bank, the step fails at once. If there is no clear answer, it is tried three times and then fails. A step that fails sets `localQuoteFailed`, `quoteFailed`, `partyLookupFailed` or `interopRegistrationFailed`, with the reason in `errorInformation`, and the workflow decides what happens next.

A registration that fails can leave the identifier removed from its old account. Running it again registers it, once Fineract accepts it. Fineract allows one identifier of each type on an account.

## Outgoing calls

**With `ams.local.server-cert-check` set to `true`,** the certificate and the host name are checked. The certificate's subject alternative name has to fit the address you use for Fineract. If it doesn't, no request is sent: a step stops or fails with `No answer: SSLPeerUnverifiedException`, an account path answers as if Fineract were down, and a batch authorization is accepted and then answered N.

With `false`, the default, neither is checked, and the connector says so in a warning when it starts. With `true`, a certificate must come from Java's list or from the key store in `ams.local.keystore-path`. The on-us transfer always checks both, against Java's list only.

No HTTP call of the connector uses `http.proxyHost` or `javax.net.ssl.keyStore`. Calls through `FineractClient` take our certificate from `ams.local.keystore-path`. They wait 5 seconds to connect and 30 seconds for an answer, and are not sent again or redirected. All steps that move money use it. The on-us transfer sends no certificate of ours, and its limits are `ams.local.onus.connect-timeout` (5 seconds) and `ams.local.onus.read-timeout` (60 seconds).

At most 20 calls to a Fineract host run at a time for the job workers, 20 for the account and batch paths, and 20 for on-us transfers. Further calls wait. One that gets no connection within 30 seconds (on-us transfers: the read timeout) isn't sent and counts as "no answer", so a job is tried again and an account path answers as described in "Ports and paths".

`send-callback` sends the callback once, with the same time limits. The answer to a batch authorization waits 10 seconds for the caller.

## For those who extended this connector with Camel routes

The connector no longer uses Camel or CXF. A route or processor of your own has to become a controller, a service or a job worker.

| Route | Replaced by |
|---|---|
| the paths below `/ams/accounts` and `GET /` | `AccountController` |
| `POST /batches/{batchId}`, `direct:batch-authorization-check`, `direct:batch-authorization-funds` | `BatchAuthorizationController` |
| `POST /transfer/deposit` | nothing: it could never make a deposit |
| `direct:get-external-account` | `FineractClient.accountId` |
| `direct:send-local-quote` | `Quotes` |
| `direct:send-transfers` | `PayerFunds`, `PayeeFunds` |
| `direct:send-transfers-loan` | `PayeeFunds` |
| `direct:get-party` | `Parties` |
| `direct:register-party`, `direct:register-party-finx` | `Parties` |
| `direct:add-interop-identifier-to-account`, `direct:remove-interop-identifier-from-account` | `FineractClient` |
| `direct:send-callback` | `Callbacks` |
| `direct:error-handler` | `FineractErrors` |

## Tech stack

- Java 21
- Spring Boot 3.4
- Zeebe (Camunda) job workers
- Gradle build
- Depends on `paymenthub-ee-bom` (shared version management) and `paymenthub-ee-core`

## Branches

- `dev` is the active development branch — all PRs should target `dev`.
- `main` holds released versions.

## Contributing

See [contributing.md](contributing.md), our [Code of Conduct](CODE_OF_CONDUCT.md) and the [security policy](security.md).
