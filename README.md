# Wallet service

A small wallet service. Accounts hold a balance in **paise** (whole numbers, never floating point), and money moves between them. It's plain Java 17 with no runtime dependencies (the JDK's built-in HTTP server), and JUnit 5 for the tests.

## Run it

You need JDK 17+ and Maven.

```bash
mvn test                       # run the tests
mvn -q package -DskipTests     # build target/wallet.jar
java -jar target/wallet.jar    # start the server on :8080
```

The server listens on `PORT` (default `8080`) and keeps its data in the directory `WALLET_DATA` (default `./data`). Stop it and start it again, and your balances are still there.

## Try it

Creating an account returns its **API key, once**. Use it as `Authorization: Bearer <key>` for that account.

```bash
curl -X POST localhost:8080/accounts          # {"id":1,"balance":0,"apiKey":"wk_..."}
curl -X POST localhost:8080/accounts          # {"id":2,"balance":0,"apiKey":"wk_..."}
KEY=wk_...                                    # account 1's key

curl -X POST localhost:8080/accounts/1/deposits -H "Authorization: Bearer $KEY" -d '{"amount": 10000}'
curl -X POST localhost:8080/transfers -H "Authorization: Bearer $KEY" -H 'Idempotency-Key: pay-001' \
     -d '{"from": 1, "to": 2, "amount": 2500}'
curl localhost:8080/accounts/1 -H "Authorization: Bearer $KEY"              # {"id":1,"balance":7500}
curl localhost:8080/accounts/1/transactions -H "Authorization: Bearer $KEY"
```

On Windows, run these in Git Bash. In PowerShell, `curl` is a different command, so use `Invoke-RestMethod`:

```powershell
$a = Invoke-RestMethod -Method Post http://localhost:8080/accounts
$b = Invoke-RestMethod -Method Post http://localhost:8080/accounts
$h = @{Authorization = "Bearer $($a.apiKey)"}
Invoke-RestMethod -Method Post http://localhost:8080/accounts/1/deposits -Headers $h -Body '{"amount": 10000}'
Invoke-RestMethod -Method Post http://localhost:8080/transfers -Headers $h -Body '{"from": 1, "to": 2, "amount": 2500}'
Invoke-RestMethod http://localhost:8080/accounts/1/transactions -Headers $h
```

| Endpoint | Auth | Success | Errors |
|---|---|---|---|
| `GET /health` | none | 200 `{status}` | |
| `POST /accounts` | none | 201 `{id, balance, apiKey}` | |
| `GET /accounts/{id}` | that account | 200 `{id, balance}` | 401 |
| `GET /accounts/{id}/transactions` | that account | 200, last 100 movements, newest first | 401 |
| `POST /accounts/{id}/deposits` `{amount}` | that account | 200 `{id, balance}` | 400, 401, 413 |
| `POST /transfers` `{from, to, amount}` | the `from` account | 200 `{from, to, amount, fromBalance, toBalance}` | 422 `insufficient_funds`, 400, 401, 404 (unknown `to`), 409 key reused, 413 |

Deposits and transfers take an optional `Idempotency-Key` header. An unknown account returns 401, not 404, so a caller can't probe which accounts exist.

## How it works

- **`Wallet`** holds all the logic. **`Server`** is a thin HTTP layer on top of it, and **`Journal`** does the file writes.
- **No balance goes below zero.** Every `Wallet` method is `synchronized`, so "check the balance, then move the money" runs as one step, and no other request can interleave between the check and the update.
- **Amounts** must be positive whole numbers. `10.5` is rejected at the JSON layer, and overflow past `Long.MAX_VALUE` is rejected too.
- **Auth.** Each account gets a random API key (24 bytes from `SecureRandom`). Only its SHA-256 hash is stored, and it's compared in constant time. Keys never appear in the data files or the logs.
- **Idempotency.** The first outcome for a key is stored, and a retry gets the same answer without the money moving again. That holds for a refusal too. Keys belong to one account, so two clients picking the same key don't collide. They expire after 24 hours, and expired keys are cleared at each snapshot, so memory doesn't grow forever. Reusing a key for a *different* request returns 409.
- **Persistence.** Every change gets a sequence number and is appended to `data/journal.log`, fsynced *before* it's applied in memory. If the process crashes while writing a line, the half-written line is dropped on start-up, because that change was never applied or acknowledged.
- **Snapshots.** Every 10,000 changes the full state is written to `data/snapshot` (temp file, fsync, atomic rename). Then the journal is moved to `journal-<seq>.archive`. Archives are kept as the audit trail, not deleted. Start-up loads the snapshot and replays only journal records with a higher sequence number, so a crash between the two steps can't apply a change twice.
- **Safety basics.** Request bodies over 16 KB get a 413, there's a `/health` endpoint, and each request logs one line: time, method, path, status and duration.

## Tests (`mvn test`)

- `WalletTest`: **a transfer that works** and **a transfer that's refused** (the required pair), plus the edge cases: exact balance, zero and negative amounts, unknown account, same account, overflow.
- `ConcurrencyTest`: 32 threads make 16,000 random transfers across 5 accounts. Afterwards no balance is negative and the total is unchanged.
- `IdempotencyTest`: a key sent twice, a key sent 50 times concurrently, a key reused for a different request, a retry after a refusal, expiry after 24 hours, keys scoped per account.
- `PersistenceTest`: a restart keeps balances, history and keys. A half-written line is ignored. Compaction keeps everything. A crash between snapshot and archive doesn't double-apply.
- `AuthTest`: right key, wrong key, missing key, another account's key, and the key is not stored in plain text.
- `HistoryTest`: both sides of a transfer, refused transfers left out, the 100-entry cap.
- `ApiTest`: the whole flow over real HTTP, including auth and every status code.

## How I checked my work

- I ran the whole suite repeatedly.
- **I made sure the tests can fail.** For each key safeguard I broke the code on purpose and checked that a test caught it: removing the transfer lock, removing auth on transfers, making keys never expire, removing the body limit, and removing the "skip records already in the snapshot" check. Two tests first passed when they shouldn't have, so I rewrote them until they failed on broken code:
  - The concurrency test called an overload that still held the lock.
  - The crash test replayed records that reset the balances first, which hid the double-apply.
- I started the server, ran the flow above, restarted it and checked the balances, and checked that the API key appears in neither the data file nor the log.

## Limitations (deliberately out of scope)

- **One process, one lock.** All requests queue behind a single lock, even transfers between unrelated accounts, and you can't run a second instance.
- **No HTTPS.** In production, TLS would end at a reverse proxy or load balancer in front of this.
- **No rate limiting,** no way to rotate or revoke an API key, and anyone can create accounts.
- **History** in the API is the last 100 movements per account. The full record is in the archived journals.
- **Compaction blocks requests** while it writes the snapshot.

## What I'd change

**Move to Postgres with row-level locks.** Lock just the two accounts in a transfer (`SELECT ... FOR UPDATE`, in id order so opposite transfers can't deadlock). Make the ledger a table with balances derived from it, and use a unique constraint for idempotency keys. That removes the single lock, lets several instances run behind a load balancer, and gives a queryable audit trail instead of archive files. I started with one in-process lock because it's obviously correct, and the concurrency test above is what I'd use to make sure the faster version still is.

## How this was built

Built with Claude (an AI assistant) instead of Codex. I gave it the brief, made the design calls (Java, a journal file instead of SQLite, which production fixes to add), reviewed the code, and ran every test and check above on my machine.
