# Wallet service

A small wallet service. Accounts hold a balance in **paise** (whole numbers, never floating point), and money moves between them. It's plain Java 17 with no runtime dependencies (the JDK's built-in HTTP server), and JUnit 5 for the tests.

## Run it

You need JDK 17+ and Maven.

```bash
mvn test                       # run the tests
mvn -q package -DskipTests     # build target/wallet.jar
java -jar target/wallet.jar    # start the server on :8080
```

The server listens on `PORT` (default `8080`) and keeps its data in `WALLET_DATA` (default `./wallet.journal`). Stop it and start it again, and your balances are still there.

## Try it

```bash
curl -X POST localhost:8080/accounts                      # {"id":1,"balance":0}
curl -X POST localhost:8080/accounts                      # {"id":2,"balance":0}
curl -X POST localhost:8080/accounts/1/deposits -d '{"amount": 10000}'
curl -X POST localhost:8080/transfers -H 'Idempotency-Key: pay-001' \
     -d '{"from": 1, "to": 2, "amount": 2500}'
curl localhost:8080/accounts/1                            # {"id":1,"balance":7500}
```

(On Windows, run these in Git Bash. In PowerShell, `curl` is a different command, so use `Invoke-RestMethod`, for example `Invoke-RestMethod -Method Post http://localhost:8080/accounts`.)

| Endpoint | Success | Errors |
|---|---|---|
| `POST /accounts` | 201 `{id, balance}` | |
| `GET /accounts/{id}` | 200 `{id, balance}` | 404 unknown account |
| `POST /accounts/{id}/deposits` `{amount}` | 200 `{id, balance}` | 400 bad amount, 404 |
| `POST /transfers` `{from, to, amount}` | 200 `{from, to, amount, fromBalance, toBalance}` | 422 `insufficient_funds`, 400, 404, 409 key reused |

Deposits and transfers take an optional `Idempotency-Key` header.

## How it works

- **`Wallet`** holds all the logic. **`Server`** is a thin HTTP layer on top of it, and **`Journal`** is the on-disk log.
- **No balance goes below zero.** Every `Wallet` method is `synchronized`, so "check the balance, then move the money" runs as one step, and no other request can interleave between the check and the update.
- **Amounts** must be positive whole numbers. `10.5` is rejected at the JSON layer, and overflow past `Long.MAX_VALUE` is rejected too.
- **Idempotency.** The first outcome for a key is stored, and a retry gets the same answer without the money moving again. That holds for a refusal too: a retry with the same key stays refused even if the balance has grown since. Reusing a key for a *different* request returns 409.
- **Persistence.** Every change is appended to `wallet.journal` and fsynced *before* it is applied in memory, and on start-up the journal is replayed. If the process crashes halfway through writing a line, the half-written line is dropped, because that change was never applied or acknowledged.

## Tests (`mvn test`)

- `WalletTest`: **a transfer that works** and **a transfer that's refused** (the required pair), plus the edge cases: exact balance, zero and negative amounts, unknown account, same account, overflow.
- `ConcurrencyTest`: 32 threads make 16,000 random transfers across 5 accounts. Afterwards no balance is negative and the total is unchanged.
- `IdempotencyTest`: a key sent twice, a key sent 50 times concurrently, a key reused for a different request, a retry after a refusal.
- `PersistenceTest`: a restart keeps balances, account ids and idempotency keys, and a half-written last line is ignored.
- `ApiTest`: the whole flow over real HTTP, including the status codes.

## How I checked my work

- I ran the whole suite repeatedly.
- **I made sure the concurrency test can fail.** I removed `synchronized` from `transfer` and re-ran it: it failed every time (one run "created" 134,349 paise out of 50,000). With the lock back, it passes. Before that I'd hit a false pass, because the test called an overload that still held the lock. That's why I check that a test fails when the code is broken.
- I started the server and ran the `curl` flow above, then restarted it and checked the balances.

## What I'd change

**I'd replace the single wallet-wide lock with per-account locks (or move to Postgres with row locks).** At the moment every request waits for every other request, even two transfers that touch completely different accounts. With per-account locks, always taken in account-id order so two opposite transfers can't deadlock, unrelated transfers could run in parallel. I started with one lock because it's obviously correct, and the concurrency test above is what I'd use to make sure the faster version still is.

Smaller follow-ups: give idempotency keys an expiry (right now they're kept forever), add a snapshot so the journal doesn't have to be replayed from the beginning on every start, and add a `GET /accounts/{id}/transactions` history.

## How this was built

Built with an AI coding assistant (Claude). I gave it the brief, reviewed the design and the code, and ran the checks above.
