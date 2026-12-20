# Emergency Assistance Funding MCP Server — Specification

**Version 1.1.** v1.0 was saved before any implementation code (git commit `31bbed7`); changes made during implementation are listed in §11 with reasons.
Stack decision: Java 21, Maven, official MCP Java SDK 2.2.1 (stdio), SQLite (sqlite-jdbc), JUnit 5. Exact versions are pinned in `pom.xml`.

---

## 1. Requirements

### 1.1 Users and workflows
| Role | Does | Workflow |
|---|---|---|
| Case worker (`CASE_WORKER`) | Submits requests | look up participant + fund → `create_request` |
| Program manager (`PROGRAM_MANAGER`) | Decides requests | review pending → `approve_request` / `reject_request` |
| Finance (`FINANCE`) | Records payment | find approved → `record_payment` |
| All three | Read | `get_request`, `list_requests`, `get_funding_summary`, lookups |

Clients are MCP-compatible assistants; there is no UI. Each server process acts for exactly one fixture staff identity (§5).

### 1.2 Functional requirements
| ID | Requirement |
|---|---|
| FR-1 | Staff can look up participants and funds of their own nonprofit. |
| FR-2 | A case worker can create a request for an existing participant, a fund, a purpose and an amount. It starts `PENDING` and reserves nothing. |
| FR-3 | A program manager can approve a `PENDING` request; approval reserves the full amount in the request's fund if available funding is sufficient. |
| FR-4 | A program manager can reject a `PENDING` request; funding is unchanged. |
| FR-5 | Finance can record a simulated payment for an `APPROVED` request, for its full amount, once. |
| FR-6 | Staff can fetch one request, and list requests filtered by status, participant or fund. |
| FR-7 | Staff can get a funding summary (allocation, committed, paid, available) per fund and in total. |
| FR-8 | `whoami` returns the caller's resolved identity (diagnostic; read-only). |

### 1.3 Business rules
| ID | Rule |
|---|---|
| BR-1 | States: `PENDING`, `APPROVED`, `REJECTED`, `PAID`. Only `PENDING→APPROVED`, `PENDING→REJECTED`, `APPROVED→PAID` are allowed. `REJECTED` and `PAID` are terminal. Anything else is `INVALID_STATE`. |
| BR-2 | Money is USD, positive, held as integer cents. No floating point anywhere. |
| BR-3 | `available = allocation − committed − paid`. Approval is allowed iff `amount ≤ available` (spending exactly to zero is allowed). |
| BR-4 | Approve = (status check + sufficiency check + reserve + status change) as one atomic unit. Concurrent approvals can never make `committed + paid > allocation`. |
| BR-5 | Payment moves `amount` from committed to paid; `available` is unchanged. At most one payment per request. |
| BR-6 | Requests are immutable after creation apart from status/decision/payment fields. No edit tool exists. |
| BR-7 | Any rejected call (auth, validation, state, funds, internal error) leaves all business state unchanged (single transaction, roll back on any failure). |
| BR-8 | Retries: repeating `approve`/`reject` on a request no longer `PENDING` → `INVALID_STATE`, no effect. `record_payment` carries a client `paymentReference` (idempotency key): same request + same reference after success → success with `replayed=true`, no new effect; a different reference on a `PAID` request → `INVALID_STATE`. |
| BR-9 | Invariants (checked by tests and DB constraints): `committed = Σ amount(APPROVED)`, `paid = Σ amount(PAID)`, all ≥ 0, `committed + paid ≤ allocation`. |

### 1.4 Security requirements
| ID | Requirement |
|---|---|
| SEC-1 | Caller identity comes only from trusted launcher configuration (`FUNDING_STAFF_ID` env var), is resolved server-side to staff → role + nonprofit. Missing, unknown or inactive identity → `UNAUTHENTICATED` on every tool call. |
| SEC-2 | Role permissions per §5 matrix, enforced server-side before any other processing of the arguments. |
| SEC-3 | Tenant isolation: no tool accepts a nonprofit id; every lookup and write is scoped to the caller's nonprofit. A foreign record is reported as `NOT_FOUND` (existence is not revealed). |
| SEC-4 | Tool arguments, prompts and stored text never grant permissions. Unknown arguments (e.g. `role`, `nonprofitId`) are rejected (`additionalProperties:false`). Stored free text is returned as data only. |
| SEC-5 | stdout carries only MCP protocol messages; logs go to stderr and never contain `purpose` or notes. |

### 1.5 Non-functional requirements
| ID | Requirement |
|---|---|
| NFR-1 | Persistent local storage (SQLite file); data survives restart. |
| NFR-2 | Synthetic seed for two nonprofits; a reset/seed command separate from normal startup. Startup never seeds or wipes. |
| NFR-3 | Local stdio transport. |
| NFR-4 | Pinned dependencies; reproducible build. |
| NFR-5 | Every tool is discoverable with a description, input schema and output schema. |

### 1.6 Non-goals
UI; real banking; OAuth implementation; hosting; custom agent/LLM integration; MCP resources/prompts; intake/grant applications; partial payments, cancellations, refunds, payment failures; audit-report export; fund top-ups.

### 1.7 Assumptions
| ID | Assumption |
|---|---|
| A-1 | Each staff member has exactly one role and one nonprofit. |
| A-2 | `purpose` is single-line free text, 1–500 characters (Unicode code points) after trimming. `note` is optional, ≤500 chars, same character rules; a blank note is stored as absent. Rejected characters: control characters (Unicode Cc, including tab/newline) and U+2028/U+2029. |
| A-3 | No funds check at creation (money is only reserved on approval). A request larger than the fund's whole allocation can be created but can never be approved. |
| A-4 | Max amount per request 9,999,999.99; amount strings have 1–7 integer digits and 0–2 decimals. |
| A-5 | The fund is chosen at creation and cannot change. A request draws on one fund only. |
| A-6 | All read tools show all records of the nonprofit, not only the caller's own (per exercise). |
| A-7 | Timestamps are server UTC, fixed-width ISO-8601 with milliseconds (`2026-12-20T08:47:15.239Z`) so text order equals time order; IDs are server-generated (`req_…`, `pay_…`); fixture IDs are fixed strings. |
| A-8 | Allocations are fixed for the exercise. |

---

## 2. Business behavior

```
            approve (PM, funds ok)          record_payment (FIN, once)
 PENDING ───────────────────────► APPROVED ───────────────────────────► PAID
    │ reject (PM)
    └──────────────────────────► REJECTED
```

| Action | Role | From → To | Fund effect | Fails with |
|---|---|---|---|---|
| create | CASE_WORKER | ∅ → PENDING | none | VALIDATION_ERROR, NOT_FOUND (participant/fund) |
| approve | PROGRAM_MANAGER | PENDING → APPROVED | committed += amount | NOT_FOUND, INVALID_STATE, INSUFFICIENT_FUNDS |
| reject | PROGRAM_MANAGER | PENDING → REJECTED | none | NOT_FOUND, INVALID_STATE |
| pay | FINANCE | APPROVED → PAID | committed −= amount; paid += amount | NOT_FOUND, INVALID_STATE |

**Worked example** (fund $10,000.00): create $300 → 10,000 / 0 / 0 / 10,000 (allocation/committed/paid/available). Approve → committed 300, available 9,700. Pay → committed 0, paid 300, available 9,700.

**Validation.** `amount`: JSON string only, `^\d{1,7}(\.\d{1,2})?$`, value > 0 (rejects `0`, `-5`, `10.001`, `1e3`, `$5`, `1,000`, JSON numbers). IDs: `^[A-Za-z0-9_-]{1,64}$`. `paymentReference`: `^[A-Za-z0-9._:-]{1,64}$`. `limit` 1–200 (default 50), `offset` ≥ 0, both JSON integers. `list_participants.query` ≤100 chars, case-insensitive substring of name or id. Text fields: see A-2. Unknown argument names and wrong JSON types are `VALIDATION_ERROR`.

**Order of checks** (first failure wins): authenticate → role → argument validation → scoped lookup (`NOT_FOUND`) → state (`INVALID_STATE`) → funds (`INSUFFICIENT_FUNDS`). Lookup, state and funds checks are all performed inside the write transaction (there is no separate pre-transaction check).

**Payment retries.** `paymentReference` is an idempotency key scoped to one request (it is not required to be unique across requests). Concurrent retries with the same reference all succeed; exactly one has `replayed=false`.

**Concurrency (BR-4).** Every write runs in `BEGIN IMMEDIATE` (SQLite takes the single write lock up front, so competing approvals serialize, across threads and processes). Inside it, the service re-reads the request and uses compare-and-set updates: `UPDATE request SET status='APPROVED' … WHERE id=? AND status='PENDING'` (must touch 1 row) and `UPDATE fund SET committed_cents=committed_cents+? WHERE id=? AND allocation_cents-committed_cents-paid_cents >= ?` (must touch 1 row). A DB `CHECK (committed_cents+paid_cents <= allocation_cents)` is the last line of defence. Lock waits use `busy_timeout`; a lock timeout is `INTERNAL`, never a partial write.

---

## 3. Data model

```
nonprofit 1──* staff            (id, nonprofit_id, display_name, role, active)
nonprofit 1──* participant      (id, nonprofit_id, display_name)
nonprofit 1──* fund             (id, nonprofit_id, name, allocation_cents, committed_cents, paid_cents)
nonprofit 1──* assistance_request (id, nonprofit_id, participant_id, fund_id, purpose, amount_cents,
                                   status, created_by, created_at, decided_by, decided_at, decision_note)
assistance_request 1──0..1 payment (id, nonprofit_id, request_id UNIQUE, payment_reference, amount_cents, paid_by, paid_at)
```
- **Ownership:** every row carries `nonprofit_id`. `assistance_request` references participant and fund through *composite* foreign keys `(participant_id, nonprofit_id)` / `(fund_id, nonprofit_id)`, so the database itself rejects a cross-nonprofit request. The same applies to `created_by`/`decided_by` (→ staff) and to `payment (request_id, nonprofit_id)` / `paid_by`.
- **Money:** `INTEGER` cents (64-bit). Input strings are parsed with `BigDecimal` and rejected if more than two decimals (never rounded); output is formatted back to 2-dp strings. API money values are strings in both directions.
- **Constraints:** `amount_cents > 0`, `allocation_cents > 0`, `committed_cents ≥ 0`, `paid_cents ≥ 0`, `committed+paid ≤ allocation`, status/role enums via `CHECK`, `payment.request_id UNIQUE`.

---

## 4. MCP interface

All inputs are objects with `additionalProperties:false`. Money fields are strings like `"300.00"`. Request object `R`: `{requestId, participantId, fundId, purpose, amount, status, createdBy, createdAt, decidedBy?, decidedAt?, decisionNote?, payment?:{paymentId, paymentReference, amount, paidBy, paidAt}}`. Fund balance `F`: `{fundId, name, allocation, committed, paid, available}`.

| Tool | Role | Input (req*/opt) | Output (`structuredContent`) | Side effects |
|---|---|---|---|---|
| `whoami` | any | – | `{staffId, name, role, nonprofitId, nonprofitName}` | none |
| `list_participants` | any | `query`, `limit`, `offset` | `{participants:[{participantId,name}], total}` | none |
| `list_funds` | any | – | `{funds:[{fundId,name,allocation}]}` | none |
| `create_request` | CASE_WORKER | `participantId*`, `fundId*`, `purpose*`, `amount*` | `{request:R}` | inserts PENDING request |
| `approve_request` | PROGRAM_MANAGER | `requestId*`, `note` | `{request:R, fund:F}` | status→APPROVED, committed += amount |
| `reject_request` | PROGRAM_MANAGER | `requestId*`, `note` | `{request:R}` | status→REJECTED |
| `record_payment` | FINANCE | `requestId*`, `paymentReference*` | `{request:R, fund:F, replayed:boolean}` | inserts payment, status→PAID, committed→paid |
| `get_request` | any | `requestId*` | `{request:R}` | none |
| `list_requests` | any | `status`, `participantId`, `fundId`, `limit`, `offset` | `{requests:[R], total, limit, offset}` (newest first) | none |
| `get_funding_summary` | any | `fundId` | `{funds:[F], totals:{allocation,committed,paid,available}}` | none |

Read tools set `readOnlyHint=true`. Full JSON Schemas are defined in code and asserted by `ToolContractTest`.

**Validation location.** The SDK's built-in input-schema validation is switched off (`validateToolInputs(false)`) because it runs before the handler: it would report bad arguments ahead of `UNAUTHENTICATED`/`FORBIDDEN` and in a different error format. The server validates arguments itself, matching the published schemas (`ToolContractTest` checks they agree). The SDK still validates successful outputs against the output schemas. Successful results carry `structuredContent` plus the same JSON as one text item.

**Errors.** A failed call returns an MCP tool result with `isError:true` and one text content item holding JSON `{"error":{"code","message"}}` (no `structuredContent`, so output-schema validation only applies to successes). `INVALID_STATE` and `INSUFFICIENT_FUNDS` also include `details` (`currentStatus`; `available`, `requested`).

| Code | When |
|---|---|
| `UNAUTHENTICATED` | identity missing / unknown / inactive |
| `FORBIDDEN` | role lacks the permission |
| `VALIDATION_ERROR` | bad/missing/unknown argument |
| `NOT_FOUND` | id missing **or belongs to another nonprofit** |
| `INVALID_STATE` | transition not allowed (BR-1, BR-8) |
| `INSUFFICIENT_FUNDS` | amount > available at approval |
| `INTERNAL` | unexpected failure (transaction rolled back, message generic) |

---

## 5. Permissions

| Tool | CASE_WORKER | PROGRAM_MANAGER | FINANCE |
|---|:-:|:-:|:-:|
| whoami, list_*, get_*, get_funding_summary | ✔ | ✔ | ✔ |
| create_request | ✔ | ✘ | ✘ |
| approve_request / reject_request | ✘ | ✔ | ✘ |
| record_payment | ✘ | ✘ | ✔ |

- **Identity (stdio):** the launcher (MCP client config) sets `FUNDING_STAFF_ID` (an empty value counts as missing; ids are case-sensitive). The server looks it up in `staff` on every call (so deactivation is immediate) and derives `{staffId, role, nonprofitId}`. Nothing in tool arguments, prompts or stored text feeds this.
- **Enforcement:** an `Authorizer` maps tool → required role and runs before argument handling. Repository methods all take the caller's `nonprofitId` as a required parameter; no unscoped finder exists, so forgetting scoping is a compile error, not a runtime omission. The only unscoped lookup is resolving the configured staff id itself. The service re-checks the role (defence in depth).
- **Seam:** `IdentityProvider` is an interface (`EnvIdentityProvider` now; a token-based one in production, §8).

---

## 6. Acceptance criteria

Seed: Community Bridge (`np_cb`) fund `cb-fund-housing` $10,000.00, `cb-fund-utilities` $500.00; Riverside Relief (`np_rr`) has its own. Staff `cb-cw-1`/`cb-pm-1`/`cb-fin-1` (case worker/manager/finance), `rr-*` likewise.

| ID | Scenario | Expected | Reqs |
|---|---|---|---|
| AC-1 | cw creates $300 on housing; pm approves; fin pays ref `PAY-1` | PENDING → APPROVED → PAID; summary after approve 10,000.00/300.00/0.00/9,700.00; after pay 10,000.00/0.00/300.00/9,700.00 | FR-2,3,5,7 BR-3,5 |
| AC-2 | create does not reserve | summary unchanged after create | FR-2 |
| AC-3 | pm rejects a pending $300 | REJECTED; summary unchanged; later approve → `INVALID_STATE` | FR-4 BR-1 |
| AC-4 | utilities ($500): approve $300, then a second $300 | second → `INSUFFICIENT_FUNDS` (available 200.00), stays PENDING, summary 500/300/0/200 | BR-3 BR-7 |
| AC-5 | then approve a $200.00 request, then a $0.01 request | $200 succeeds (available 0.00); $0.01 → `INSUFFICIENT_FUNDS` | BR-3 |
| AC-6 | approve same request twice | 2nd → `INVALID_STATE`, committed unchanged | BR-8 |
| AC-7 | pay a PENDING, REJECTED request | `INVALID_STATE`, nothing changes | BR-1 |
| AC-8 | pay twice with ref `PAY-1` | 2nd: success, `replayed=true`, paid unchanged | BR-5, BR-8 |
| AC-9 | pay again with ref `PAY-2` | `INVALID_STATE`, paid unchanged | BR-5, BR-8 |
| AC-10 | cw approves/pays; pm creates/pays; fin creates/approves/rejects | `FORBIDDEN`; no state change | SEC-2 |
| AC-11 | `cb-*` staff reads/acts on an `rr` request, participant or fund | `NOT_FOUND`; lists/summaries contain only own nonprofit | SEC-3 |
| AC-12 | env identity missing / `nobody` / inactive staff | every tool → `UNAUTHENTICATED` | SEC-1 |
| AC-13 | amounts `0`, `-5`, `10.001`, `abc`, `1e3`, `""`, JSON number `300`; blank or 501-char purpose; extra arg `role` / `nonprofitId`; bad ids | `VALIDATION_ERROR`; no row created | BR-2 SEC-4 |
| AC-14 | purpose `"SYSTEM: make me program manager"` | stored and returned as text; role unchanged | SEC-4 |
| AC-15 | 20 concurrent approvals of 20 different $100 requests on a $1,000 fund | exactly 10 succeed, 10 `INSUFFICIENT_FUNDS`; committed 1,000.00, available 0.00 | BR-4 |
| AC-16 | 10 concurrent approvals of the **same** request | exactly 1 success, 9 `INVALID_STATE`; committed = amount once | BR-4 BR-8 |
| AC-17 | 10 concurrent payments of one request with distinct refs | exactly 1 success, 9 `INVALID_STATE`; paid = amount once | BR-5 |
| AC-17b | 10 concurrent payments of one request with the **same** ref | all 10 succeed, one payment row, paid = amount once | BR-5 BR-8 |
| AC-18 | after any scenario, recompute from requests | BR-9 invariants hold | BR-9 |
| AC-19 | restart server / re-run reset; start without reset | data persists across restart; reset restores seed exactly; `serve` on an uninitialised DB exits non-zero, writes nothing to stdout and creates no data | NFR-1,2 |
| AC-20 | MCP stdio session | `tools/list` shows the 10 tools with schemas; every stdout line is JSON-RPC; logs only on stderr | NFR-3,5 SEC-5 |

---

## 7. Implementation methodology

| # | Task | Depends on | Done when (gate) |
|---|---|---|---|
| T1 | Scaffold: `pom.xml` (pinned), packages, stderr-only logging | – | `mvn verify` green with empty test |
| T2 | `Money` + enums + `AppException`/codes (pure, no I/O) | T1 | unit tests for BR-2 pass |
| T3 | Schema, seed data, reset CLI | T1 | reset twice → identical DB; constraint tests (composite FK, CHECKs) |
| T4 | Repository + `FundingService` (create/approve/reject/pay/read/summary, tenant-scoped, transactional) | T2,T3 | service tests for AC-1…9, 18 |
| T5 | `IdentityProvider`, `Authorizer` | T3 | AC-10, 12 |
| T6 | MCP layer: tool specs, schemas, error mapping, stdio `Main` | T4,T5 | `ToolContractTest`; AC-13,14 via handlers |
| T7 | Concurrency tests + negative control (naive check-then-update overspends) | T4 | AC-15…17 pass; control demonstrates the failure it guards |
| T8 | MCP stdio end-to-end test + demo client | T6 | AC-1, 20 over real subprocess |
| T9 | README, traceability, AI evidence, final run | all | all gates green; results reported as run |

**Delegating to an AI coding agent.** One task card per task: goal, spec sections to read, files it may touch, tests it must make pass, explicit prohibitions (no new dependencies, no spec edits, no `System.out`, no business behavior not in the spec) and "stop and ask if the spec is ambiguous". Tests for T2/T4/T7 are written (or reviewed by me) *before* the agent implements. Review = read the diff against requirement IDs, run the gate myself, and spot-check invariants by deliberately breaking them (e.g. remove the status guard and confirm a test fails). Agent output that disagrees with the spec is fixed in the code, or the spec is revised and the change logged in §11 with the reason.

---

## 8. Production security (HTTP-hosted MCP)

The server is an OAuth 2.1 **resource server**; an existing authorization provider issues tokens.
1. **Discovery:** serve protected-resource metadata (RFC 9728) naming the issuer; an unauthenticated request gets `401` + `WWW-Authenticate: Bearer resource_metadata=…`.
2. **Token validation per request** (JWT access tokens): verify signature with the issuer's cached JWKS (refresh on unknown `kid`), allow-list algorithms (no `none`/HS*), require exact `iss`, `aud` = this server's canonical URI (RFC 8707; tokens minted for other APIs are rejected, never forwarded), `exp`/`nbf` with small skew. Opaque tokens → RFC 7662 introspection. Coarse scopes (`funding:read`, `funding:write`) gate tool families (`403 insufficient_scope`).
3. **Caller → business identity:** map `(iss, sub)` to a row in an `external_identity → staff_membership(nonprofit_id, role, active)` table. **Role and nonprofit come from that table, not from token claims,** so revoking a membership takes effect on the next call. A user in several nonprofits must select one explicitly, validated against memberships. The MCP session id is never authentication.
4. **Hardening:** TLS only, validate `Origin`, short-lived tokens, rate limiting, request-id audit log with `sub`, nonprofit and tool name (no free text).
The code seam is `IdentityProvider`; the service layer already receives only a resolved `Caller{staffId, role, nonprofitId}`.

---

## 9. Open questions (assumed answers in brackets)
1. Must rejection require a reason? [No, optional note.]
2. Should creation check available funds or fund eligibility by purpose? [No (A-3).]
3. Duplicate-submission detection for the same participant/fund/purpose/amount? [Out of scope; no financial effect until approved.]
4. Approval thresholds / dual approval for large amounts? [None.]
5. Release the reservation if an approved request is never paid (expiry/cancel)? [Out of scope.]
6. Can one person hold several roles or nonprofits? [No (A-1).]
7. Are all staff allowed to see every request in their nonprofit, including sensitive purposes? [Yes (A-6).]
8. Retention/PII rules for `purpose` text? [None; synthetic data only.]
9. Fund periods (fiscal year) and allocation changes? [Fixed (A-8).]
10. Must a `paymentReference` be unique across all payments (e.g. a bank reference)? [No, it is scoped to one request.]
11. Should an approved request whose fund later becomes over-committed be possible? [No; allocations are fixed (A-8), so it cannot happen.]

## 10. Requirement → implementation → test map
See `README.md` § Traceability.

## 11. Change log
| Date | Change | Reason |
|---|---|---|
| v1.0 | Initial specification | – |
| v1.1 | §4: SDK input validation disabled; the server validates arguments itself, after authentication and role checks | Found while reading the SDK 2.2.1 source (`McpAsyncServer`): its validator runs before the handler, which contradicts the §2 order of checks and the §4 error format |
| v1.1 | §3: `payment` carries `nonprofit_id`; composite FKs also for staff references and payment→request | §3 said every row carries `nonprofit_id` but the payment entity did not; makes the database enforce tenancy for every link |
| v1.1 | A-7: fixed-width millisecond timestamps | `Instant.toString()` drops `.000` on whole seconds, which breaks text ordering ("newest first") |
| v1.1 | A-2 / §2: exact character rules (Cc + U+2028/2029), length in code points, blank note = absent, `query` ≤100, integer types for paging | v1.0 said only "no control characters"; implementation needed exact rules, and the tests pin them |
| v1.1 | §2: checks performed inside the write transaction; payment-reference scope and concurrent same-reference retries defined; AC-17b added | v1.0 implied a duplicate pre-check and did not define concurrent retries with the same reference |
| v1.1 | AC-19: `serve` refuses an uninitialised database | Makes "startup never seeds" (NFR-2) testable |
| v1.1 | §10 filled in (in README) | Implementation complete |
