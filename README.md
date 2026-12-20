# Emergency Assistance Funding — MCP server

A headless MCP server (stdio) for case workers, program managers and finance staff to submit,
decide and pay emergency-assistance requests against fixed grant funds. Built from
[`SPEC.md`](SPEC.md): v1.0 was committed before any code (`31bbed7`); v1.1 changes are listed in SPEC §11.

**Stack (pinned in [`pom.xml`](pom.xml)):** Java 21 · Maven 3.9 · MCP Java SDK `io.modelcontextprotocol.sdk:mcp` 2.2.1 ·
`org.xerial:sqlite-jdbc` 3.55.0.0 · `slf4j-simple` 2.0.20 (stderr) · JUnit 5.14.5. The Maven enforcer plugin fails the
build if Java is older than 21 or any plugin is unpinned; the jar timestamp is fixed for reproducible builds.

## Setup, run, test

Prerequisites: JDK 21+ and Maven 3.9+ on `PATH`. Commands are the same in bash and PowerShell, except where noted.

```bash
mvn -B verify                                   # compile + all tests + target/funding-mcp.jar
java -jar target/funding-mcp.jar reset          # create/overwrite data/funding.db with the synthetic seed
java -cp target/funding-mcp.jar com.example.funding.demo.DemoClient   # scripted MCP demo (own DB: data/demo.db)
```

Run the server for one identity (normally your MCP client does this):

```bash
FUNDING_STAFF_ID=cb-cw-1 java -jar target/funding-mcp.jar             # bash
$env:FUNDING_STAFF_ID="cb-cw-1"; java -jar target/funding-mcp.jar     # PowerShell
```

| Env var | Meaning |
|---|---|
| `FUNDING_STAFF_ID` | Fixture identity the process acts for. Resolved server-side to role + nonprofit on every call. |
| `FUNDING_DB_PATH` | SQLite file, default `data/funding.db`. Shared by all server processes. |

- **Reset is separate from startup.** `serve` (the default) never creates, seeds or wipes data. On an uninitialised
  database it exits with code 1 and asks you to run `reset`.
- **MCP client configuration:** [`mcp-client-config.example.json`](mcp-client-config.example.json) defines three
  servers (case worker, program manager, finance) over one database. Replace `/ABSOLUTE/PATH`.

**Seed (fixed ids).** Community Bridge `np_cb` and Riverside Relief `np_rr`.

| Kind | Community Bridge (`np_cb`) | Riverside Relief (`np_rr`) |
|---|---|---|
| Staff | `cb-cw-1` (case worker), `cb-pm-1` (program manager), `cb-fin-1` (finance), `cb-cw-inactive` (inactive) | `rr-cw-1`, `rr-pm-1`, `rr-fin-1` |
| Participants | `cb-p-001`…`003` | `rr-p-001`, `rr-p-002` |
| Funds | `cb-fund-housing` $10,000.00, `cb-fund-utilities` $500.00, `cb-fund-transport` $2,000.00 | `rr-fund-rent` $5,000.00, `rr-fund-food` $1,000.00 |

**Tools:** `whoami`, `list_participants`, `list_funds`, `create_request`, `approve_request`, `reject_request`,
`record_payment`, `get_request`, `list_requests`, `get_funding_summary`. Schemas are in
[`FundingTools.java`](src/main/java/com/example/funding/mcp/FundingTools.java) and the contract is in SPEC §4.

## How it works

The code is in `src/main/java/com/example/funding/`. Each layer calls only the one below it:

`Main` (stdio) → `mcp/FundingTools` → `auth/*` → `service/FundingService` → `service/Repository` → `db/Database` (SQLite)

Every tool call goes through `FundingTools.call`, in the order SPEC §2 fixes:

1. **Authenticate.** `StaffIdentityProvider` looks up `FUNDING_STAFF_ID` in the `staff` table, every call.
2. **Check the role.** `Authorizer`, using the `Permission` matrix.
3. **Validate the arguments strictly.** `Args`: unknown keys and wrong JSON types are rejected.
4. **Run the service.** Lookups are scoped to the caller's nonprofit: there is no unscoped finder, so a foreign id is
   `NOT_FOUND`.

Errors are `isError:true` results with `{"error":{"code","message","details"?}}`. Money is integer cents in the
database and 2-decimal strings in the API; it is never a float.

### Competing approvals (BR-4): how they are handled

1. **One write lock.** Every write runs in its own connection inside `BEGIN IMMEDIATE`. SQLite takes its single
   database write lock before anything is read, so two approvals (threads or separate server processes) cannot
   interleave. The second waits (up to `busy_timeout` = 10 s) and then sees the first one's committed result.
2. **Checks inside the lock.** Within that transaction the request is re-read, its status checked and the fund's
   available balance checked.
3. **Compare-and-set writes.**
   `UPDATE … SET status='APPROVED' WHERE id=? AND nonprofit_id=? AND status='PENDING'` and
   `UPDATE fund SET committed_cents=committed_cents+? WHERE … AND allocation_cents-committed_cents-paid_cents >= ?`
   must each touch exactly one row; otherwise the transaction throws and rolls back.
4. **Database constraint.** `CHECK (committed_cents + paid_cents <= allocation_cents)` is the last line of defence.

**How it was verified:**
- `ConcurrencyTest` releases 20 threads at once with a latch, each on its own connection. This runs AC-15
  (20 × $100 on $1,000 → exactly 10 approved, 10 `INSUFFICIENT_FUNDS`), AC-16 (same request ×10 → 1 approved) and
  AC-17 (10 payments → 1), each repeated 3 times. `TestSupport.assertInvariants` then recomputes committed and paid
  from the requests (BR-9).
- A **negative control** runs a naive check-then-update approval. It approves $600 against $500, and the invariant
  check detects it. This proves the check can fail.
- The **mutation runs** below show each layer is either tested directly or covered by the layer behind it.

## Test results (as actually run)

**Run environment:** Windows 11, Temurin OpenJDK 21.0.13.1, Maven 3.9.16. Command: `mvn -B verify` → **BUILD SUCCESS**,
**105 tests, 0 failures, 0 errors, 0 skipped** (27.6 s).

| Test class | Tests | What it covers |
|---|---:|---|
| `MoneyTest` | 23 | BR-2 parsing and formatting (`0`, `-5`, `10.001`, `1e3`, `$5`, `1,000`, full-width digits, …) |
| `DatabaseTest` | 6 | reset repeatable and exact, seed, persistence, startup never seeds, composite FK, CHECK |
| `FundingServiceTest` | 13 | AC-1 … AC-9, A-3, NOT_FOUND, listing and summary; invariants checked after every test (AC-18) |
| `AccessControlTest` | 16 | AC-10 role matrix, AC-11 tenant isolation, AC-12 identity (7 identity variants × 10 tools) |
| `InputValidationTest` | 25 | AC-13 (21 invalid argument cases + missing, boundary, other tools), AC-14 prompt injection |
| `ToolContractTest` | 4 | 10 tools, closed schemas, annotations; every success validated against its output schema; error shape |
| `ConcurrencyTest` | 13 | AC-15/16/17 (each ×3), AC-17b, negative controls |
| `McpStdioEndToEndTest` | 5 | AC-1 over real stdio with 3 identities, AC-12, AC-19 restart, AC-20 raw stdout/stderr, startup without reset |

**Demo** (`DemoClient`, run after the build) completed. Its final housing fund was
allocation 10000.00 / committed 0.00 / paid 300.00 / available 9700.00, matching the brief's example. The retried
payment returned `replayed:true`.

**Mutation checks.** Each line is a deliberate break of the code, run against the relevant test classes and then
reverted with git (script kept outside the repo):

| Mutation | Result |
|---|---|
| M1 remove approve's status pre-check only | not caught: the CAS `AND status='PENDING'` still rejects (defence in depth) |
| M2 remove status pre-check **and** CAS guard | caught: `ac3`, `ac6`, `ac16` |
| M3 remove funds pre-check only | not caught: the reserve CAS still rejects with `INSUFFICIENT_FUNDS` |
| M4 remove funds pre-check **and** reserve guard | caught: `ac4`, `ac5`, `ac5b`, `ac15` and the control scenario (the DB CHECK then turns it into `INTERNAL`) |
| M5 `BEGIN` instead of `BEGIN IMMEDIATE` | caught: `ac15`, `ac16`, `ac17`, `ac17b` (the expected outcome counts are no longer met) |
| M6 request lookup without `nonprofit_id` filter | caught: `ac11_foreignRecordsAreNotFound`, `ac11_foreignAndMissing…` |
| M7 `Authorizer.require` as a no-op | caught: all `ac10_*` and the e2e AC-1 |
| M8 remove the payment replay branch | caught: `ac8`, `ac17b` |

**Not run / caveats:**
- `mvn clean` failed on this machine: a file under `target/classes` was locked, most likely by the VS Code Java
  extension or OneDrive sync. The final run is therefore an incremental `mvn verify`, not a clean build.
- No parallel multi-process stress test (see limitations).
- The MCP client config was not tried in a desktop AI client; the same launch path is exercised by the e2e test and
  the demo.

## Traceability: requirement → implementation → tests

Paths are relative to `src/main/java/com/example/funding/` and `src/test/java/com/example/funding/`.

| Req | Implementation | Tests |
|---|---|---|
| FR-1 | `FundingTools` list_participants / list_funds; `Repository.participants/funds` | `AccessControlTest.allRolesCanRead`, `ac11_listsAndSummaries…` |
| FR-2, A-3 | `FundingService.createRequest` | `FundingServiceTest.ac2_…`, `ac5b_…` |
| FR-3, BR-3 | `FundingService.approve`, `Repository.reserve` | `FundingServiceTest.ac1_…`, `ac4_…`, `ac5_…` |
| FR-4 | `FundingService.reject` | `FundingServiceTest.ac3_…` |
| FR-5, BR-5 | `FundingService.recordPayment`, `Repository.settle`, `payment.request_id UNIQUE` | `FundingServiceTest.ac1_…`, `ac7_…`; `ConcurrencyTest.ac17_…` |
| FR-6 | `getRequest`, `listRequests` (newest first, filters, paging) | `FundingServiceTest.listRequestsFiltersAndOrdersNewestFirst` |
| FR-7 | `FundingService.fundingSummary` | `FundingServiceTest.summaryTotalsAddUpAcrossFunds`, `McpStdioEndToEndTest.ac1_…` |
| FR-8 | `FundingTools` whoami | `InputValidationTest.ac14_…`, `McpStdioEndToEndTest.ac12_…` |
| BR-1 | `RequestStatus.canMoveTo`, `requireTransition`, CAS `Repository.decide/markPaid` | `FundingServiceTest.ac3_…`, `ac6_…`, `ac7_…` |
| BR-2, A-4 | `domain/Money`, `Args.requiredAmountCents`, schema `CHECK amount_cents > 0` | `MoneyTest`, `InputValidationTest.ac13_…` |
| BR-4 | `Database.write` (`BEGIN IMMEDIATE`), CAS updates, `fund` CHECK | `ConcurrencyTest` (AC-15/16/17, negative controls) |
| BR-6 | no edit tool exists | `ToolContractTest.exposesExactlyTheTenSpecifiedTools…` |
| BR-7 | `Database.inTransaction` rollback on any failure | every `assertFails`/`assertRejected` compares a full DB dump before/after |
| BR-8 | replay branch in `recordPayment`; status CAS | `FundingServiceTest.ac6_…`, `ac8_…`, `ac9_…`; `ConcurrencyTest.ac16_…`, `ac17b_…` |
| BR-9 | schema CHECKs | `TestSupport.assertInvariants` after every service and concurrency test; `DatabaseTest.checkConstraint…` |
| SEC-1 | `auth/StaffIdentityProvider` | `AccessControlTest.ac12_…` (null, blank, unknown, inactive, injection, wrong case; deactivation), `McpStdioEndToEndTest.ac12_…` |
| SEC-2 | `auth/Permission`, `Authorizer`, `FundingTools.call` | `AccessControlTest.ac10_…` (incl. role checked before arguments) |
| SEC-3 | `Repository` (every query filters `nonprofit_id`), composite FKs in `schema.sql` | `AccessControlTest.ac11_…`, `DatabaseTest.compositeForeignKey…` |
| SEC-4 | `Args.of` (unknown keys), `additionalProperties:false` | `InputValidationTest.ac13_…` (`role`, `nonprofitId`, `staffId`), `ac14_…` |
| SEC-5 | `Main` (`System.setOut(System.err)`), `simplelogger.properties`, log lines without free text | `McpStdioEndToEndTest.ac20_…` |
| NFR-1/2 | `db/Database`, `Main reset` vs `serve` | `DatabaseTest.*`, `McpStdioEndToEndTest.ac19_…`, `startupWithoutReset…` |
| NFR-3/5 | `Main`, `FundingTools` schemas/annotations | `ToolContractTest.*`, `McpStdioEndToEndTest.*` |
| NFR-4 | `pom.xml` pins, enforcer `requirePluginVersions`, `outputTimestamp` | `mvn verify` (enforcer runs first) |

## AI-assisted approach (three examples)

All work was done with Claude Code (Claude Opus 5.5) in this repository. Excerpts only.

**1. Requirements / specification.**
- *Context:* "here is the assignment … I will provide you the basic grooming I already did, you can make amends in
  that". The inputs were the brief (.docx) and my SPEC v1.0.
- *Suggestion:* keep v1.0 unchanged as the first commit, so "saved before implementation" is provable, and record
  amendments only in §11. The review against the brief found that §3 said "every row carries `nonprofit_id`" while
  `payment` did not. It also found that payment-reference scope and concurrent same-reference retries were
  undefined. These became v1.1 items, open questions 10–11 and AC-17b.
- *Evidence:* the git history (`31bbed7` is v1.0, byte-identical to my upload); the `payment` composite FK in
  `schema.sql`; `ConcurrencyTest.ac17b_…`.

**2. Implementation planning / coding.**
- *Context:* the MCP Java SDK on Maven Central was 2.2.1, newer than the assistant knew reliably. Instead of writing
  from memory, it downloaded the SDK source jars and read the server and transport classes.
- *Finding:* `McpAsyncServer` validates tool inputs against the schema **before** the handler
  (`ToolInputValidator`, default on). A bad argument from an unauthenticated caller would therefore be reported as a
  plain-text schema error instead of `UNAUTHENTICATED`, contradicting SPEC §2 and §4.
- *Change:* `validateToolInputs(false)` plus our own `Args` validation, and a test asserting the published schemas
  agree with it. Also logged in SPEC §11.
- *Evidence:* `AccessControlTest.ac10_roleIsCheckedBeforeArguments`, `ac12_…` (bogus arguments still give
  `UNAUTHENTICATED`), `ToolContractTest.inputSchemasAgreeWithServerSideValidation`, and the raw stdio smoke run that
  showed `amount: 300` (a JSON number) returning our `VALIDATION_ERROR` shape.

**3. Debugging / verification, including corrections.**
- *AI errors caught by review before any test ran:*
  - The schema loader split on `;` after stripping comments per statement, but a comment contained `;`. Fixed by
    stripping comments first.
  - `Instant.toString()` omits `.000` on whole seconds, which breaks "newest first" text ordering. Fixed with a
    fixed-width format (SPEC A-7).
- *A misleading test name:* `realApproveUnderTheSameInterleaving…` actually ran the approvals sequentially, so it
  was renamed to describe what it does.
- *A broken verification script:* the first mutation script mis-specified mutation M2 (it repeated M1). A stray
  empty heredoc also started an interactive Python prompt. The task was stopped, and the mutations were rerun from a
  standalone script with each patch asserted to apply exactly once.
- *Evidence:* the mutation table above, produced by that script, with the source tree confirmed clean by
  `git status` afterwards.

## Known limitations and deferred work

- **Concurrency coverage.** It is tested across threads, each with its own connection. Cross-*process* contention
  uses the same SQLite lock and is exercised only by the sequential multi-process e2e flow; there is no parallel
  multi-process stress test.
- **SDK warning on client close.** When the demo or e2e client closes a session, the SDK client calls
  `process.destroy()`. On Windows this logs `WARN … MCP server process failed with code 1`. This is expected:
  committed data is durable, and SQLite rolls back an interrupted transaction. With stdin EOF (the raw e2e test) the
  server exits with 0.
- **Not built (out of scope per the brief):** HTTP transport and OAuth (designed in SPEC §8 only), audit-log table,
  cancellation or expiry of approved-but-unpaid reservations (open question 5), dual approval for large amounts, and
  rate limiting.
- **No Maven wrapper.** Maven 3.9+ must be installed.
- **Next priorities:**
  1. An `audit_event` table written in the same transaction as each decision or payment.
  2. A multi-process concurrency test.
  3. The HTTP transport with the `IdentityProvider` token seam from SPEC §8.
