package com.example.funding.service;

import com.example.funding.auth.Authorizer;
import com.example.funding.auth.Permission;
import com.example.funding.db.Database;
import com.example.funding.domain.AppException;
import com.example.funding.domain.Caller;
import com.example.funding.domain.ErrorCode;
import com.example.funding.domain.Money;
import com.example.funding.domain.RequestStatus;
import com.example.funding.service.Views.Decision;
import com.example.funding.service.Views.FundBalance;
import com.example.funding.service.Views.FundInfo;
import com.example.funding.service.Views.Page;
import com.example.funding.service.Views.Participant;
import com.example.funding.service.Views.PaymentResult;
import com.example.funding.service.Views.Request;
import com.example.funding.service.Views.RequestFilter;
import com.example.funding.service.Views.Summary;
import com.example.funding.service.Views.Totals;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Business operations (SPEC §2). Every operation is scoped to {@code caller.nonprofitId()} and every
 * write runs in one {@code BEGIN IMMEDIATE} transaction: status check, funds check and the
 * compare-and-set updates commit together or not at all (BR-4, BR-7).
 *
 * <p>Inputs are expected to be syntactically validated by the MCP layer; this class re-checks
 * permissions (defence in depth) and enforces all business rules.
 */
public final class FundingService {

    private final Database db;
    private final Clock clock;

    public FundingService(Database db) {
        this(db, Clock.systemUTC());
    }

    public FundingService(Database db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    // ---- reads (FR-1, FR-6, FR-7) ---------------------------------------------------------

    public Page<Participant> listParticipants(Caller caller, String query, int limit, int offset) {
        Authorizer.require(caller, Permission.READ);
        return db.read(c -> new Page<>(Repository.participants(c, caller.nonprofitId(), query, limit, offset),
                Repository.countParticipants(c, caller.nonprofitId(), query), limit, offset));
    }

    public List<FundInfo> listFunds(Caller caller) {
        Authorizer.require(caller, Permission.READ);
        return db.read(c -> Repository.funds(c, caller.nonprofitId()).stream()
                .map(f -> new FundInfo(f.fundId(), f.name(), f.allocationCents()))
                .toList());
    }

    public Request getRequest(Caller caller, String requestId) {
        Authorizer.require(caller, Permission.READ);
        return db.read(c -> loadRequest(c, caller, requestId));
    }

    public Page<Request> listRequests(Caller caller, RequestFilter filter, int limit, int offset) {
        Authorizer.require(caller, Permission.READ);
        return db.read(c -> new Page<>(Repository.requests(c, caller.nonprofitId(), filter, limit, offset),
                Repository.countRequests(c, caller.nonprofitId(), filter), limit, offset));
    }

    /** Per-fund balances and totals; {@code fundId} null means all funds of the caller's nonprofit. */
    public Summary fundingSummary(Caller caller, String fundId) {
        Authorizer.require(caller, Permission.READ);
        return db.read(c -> {
            List<FundBalance> funds = fundId == null
                    ? Repository.funds(c, caller.nonprofitId())
                    : List.of(loadFund(c, caller, fundId));
            long allocation = 0;
            long committed = 0;
            long paid = 0;
            for (FundBalance f : funds) {
                allocation = Math.addExact(allocation, f.allocationCents());
                committed = Math.addExact(committed, f.committedCents());
                paid = Math.addExact(paid, f.paidCents());
            }
            return new Summary(funds, new Totals(allocation, committed, paid));
        });
    }

    // ---- writes ---------------------------------------------------------------------------

    /** FR-2: creates a PENDING request. Reserves nothing and does not check available funds (A-3). */
    public Request createRequest(Caller caller, String participantId, String fundId, String purpose,
            long amountCents) {
        Authorizer.require(caller, Permission.CREATE_REQUEST);
        if (amountCents <= 0 || amountCents > Money.MAX_CENTS) {
            throw AppException.validation("amount out of range");
        }
        return db.write(c -> {
            String np = caller.nonprofitId();
            if (!Repository.participantExists(c, np, participantId)) {
                throw AppException.notFound("participant", participantId);
            }
            loadFund(c, caller, fundId);
            String id = "req_" + UUID.randomUUID().toString().replace("-", "");
            Repository.insertRequest(c, np, id, participantId, fundId, purpose, amountCents, caller.staffId(), now());
            return loadRequest(c, caller, id);
        });
    }

    /** FR-3: PENDING -> APPROVED and reserve the full amount, atomically (BR-3, BR-4). */
    public Decision approve(Caller caller, String requestId, String note) {
        Authorizer.require(caller, Permission.DECIDE_REQUEST);
        return db.write(c -> {
            String np = caller.nonprofitId();
            Request request = loadRequest(c, caller, requestId);
            requireTransition(request, RequestStatus.APPROVED);
            FundBalance fund = loadFund(c, caller, request.fundId());
            if (request.amountCents() > fund.availableCents()) {
                throw insufficient(fund, request);
            }
            // Compare-and-set guards. Under BEGIN IMMEDIATE they cannot fail after the checks above,
            // but they keep the write correct even if the locking strategy is ever weakened.
            if (Repository.decide(c, np, requestId, RequestStatus.PENDING, RequestStatus.APPROVED,
                    caller.staffId(), now(), note) != 1) {
                throw AppException.invalidState("request is no longer PENDING", currentStatus(c, caller, requestId));
            }
            if (Repository.reserve(c, np, request.fundId(), request.amountCents()) != 1) {
                throw insufficient(loadFund(c, caller, request.fundId()), request); // rolls back the status change
            }
            return new Decision(loadRequest(c, caller, requestId), loadFund(c, caller, request.fundId()));
        });
    }

    /** FR-4: PENDING -> REJECTED; funding unchanged. */
    public Request reject(Caller caller, String requestId, String note) {
        Authorizer.require(caller, Permission.DECIDE_REQUEST);
        return db.write(c -> {
            Request request = loadRequest(c, caller, requestId);
            requireTransition(request, RequestStatus.REJECTED);
            if (Repository.decide(c, caller.nonprofitId(), requestId, RequestStatus.PENDING, RequestStatus.REJECTED,
                    caller.staffId(), now(), note) != 1) {
                throw AppException.invalidState("request is no longer PENDING", currentStatus(c, caller, requestId));
            }
            return loadRequest(c, caller, requestId);
        });
    }

    /**
     * FR-5: APPROVED -> PAID, moving the amount from committed to paid (BR-5). Idempotent on
     * {@code paymentReference}: a retry with the same reference after success returns the existing
     * payment with {@code replayed=true}; any other reference on a PAID request is INVALID_STATE (BR-8).
     */
    public PaymentResult recordPayment(Caller caller, String requestId, String paymentReference) {
        Authorizer.require(caller, Permission.RECORD_PAYMENT);
        return db.write(c -> {
            String np = caller.nonprofitId();
            Request request = loadRequest(c, caller, requestId);
            if (request.status() == RequestStatus.PAID) {
                if (request.payment() != null && request.payment().paymentReference().equals(paymentReference)) {
                    return new PaymentResult(request, loadFund(c, caller, request.fundId()), true);
                }
                throw AppException.invalidState(
                        "request is already PAID under a different paymentReference", RequestStatus.PAID);
            }
            requireTransition(request, RequestStatus.PAID);
            String paymentId = "pay_" + UUID.randomUUID().toString().replace("-", "");
            Repository.insertPayment(c, np, paymentId, requestId, paymentReference, request.amountCents(),
                    caller.staffId(), now());
            if (Repository.markPaid(c, np, requestId) != 1) {
                throw AppException.invalidState("request is no longer APPROVED", currentStatus(c, caller, requestId));
            }
            if (Repository.settle(c, np, request.fundId(), request.amountCents()) != 1) {
                // Would mean committed < amount of an APPROVED request: a broken invariant (BR-9).
                throw new AppException(ErrorCode.INTERNAL, "internal error; no changes were made");
            }
            return new PaymentResult(loadRequest(c, caller, requestId), loadFund(c, caller, request.fundId()), false);
        });
    }

    // ---- helpers --------------------------------------------------------------------------

    private static Request loadRequest(Connection c, Caller caller, String requestId) throws SQLException {
        return Repository.request(c, caller.nonprofitId(), requestId)
                .orElseThrow(() -> AppException.notFound("request", requestId));
    }

    private static FundBalance loadFund(Connection c, Caller caller, String fundId) throws SQLException {
        return Repository.fund(c, caller.nonprofitId(), fundId)
                .orElseThrow(() -> AppException.notFound("fund", fundId));
    }

    private static RequestStatus currentStatus(Connection c, Caller caller, String requestId) throws SQLException {
        return loadRequest(c, caller, requestId).status();
    }

    private static void requireTransition(Request request, RequestStatus target) {
        if (!request.status().canMoveTo(target)) {
            throw AppException.invalidState(
                    "cannot move request from " + request.status() + " to " + target, request.status());
        }
    }

    private static AppException insufficient(FundBalance fund, Request request) {
        return new AppException(ErrorCode.INSUFFICIENT_FUNDS,
                "fund " + fund.fundId() + " has insufficient available funding for this request",
                Map.of("available", Money.format(fund.availableCents()),
                        "requested", Money.format(request.amountCents())));
    }

    /** Fixed-width UTC ISO-8601 (always millis) so text order equals time order (A-7). */
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private String now() {
        return TIMESTAMP.format(Instant.now(clock));
    }
}
