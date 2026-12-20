package com.example.funding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.funding.db.Database;
import com.example.funding.domain.AppException;
import com.example.funding.domain.Caller;
import com.example.funding.domain.ErrorCode;
import com.example.funding.domain.RequestStatus;
import com.example.funding.service.FundingService;
import com.example.funding.service.Views.FundBalance;
import com.example.funding.service.Views.PaymentResult;
import com.example.funding.service.Views.Request;
import com.example.funding.service.Views.RequestFilter;
import com.example.funding.service.Views.Summary;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/** State transitions and funding arithmetic: AC-1 .. AC-9 and AC-18 (invariants after every test). */
class FundingServiceTest {

    @TempDir
    Path dir;

    Database db;
    FundingService service;
    Caller cw;
    Caller pm;
    Caller fin;

    @BeforeEach
    void setUp() {
        db = TestSupport.freshDb(dir);
        service = new FundingService(db);
        cw = TestSupport.caller(db, "cb-cw-1");
        pm = TestSupport.caller(db, "cb-pm-1");
        fin = TestSupport.caller(db, "cb-fin-1");
    }

    @AfterEach
    void invariantsHold() { // AC-18 / BR-9
        TestSupport.assertInvariants(db);
    }

    private Request create(String fund, long cents) {
        return service.createRequest(cw, "cb-p-001", fund, "rent support", cents);
    }

    private FundBalance fund(String fundId) {
        return service.fundingSummary(pm, fundId).funds().get(0);
    }

    private static void assertBalance(FundBalance f, long allocation, long committed, long paid, long available) {
        assertEquals(allocation, f.allocationCents(), "allocation");
        assertEquals(committed, f.committedCents(), "committed");
        assertEquals(paid, f.paidCents(), "paid");
        assertEquals(available, f.availableCents(), "available");
    }

    private void assertFails(ErrorCode code, Executable call) {
        String before = TestSupport.dump(db);
        AppException e = assertThrows(AppException.class, call);
        assertEquals(code, e.code(), e.getMessage());
        assertEquals(before, TestSupport.dump(db), "a rejected call must not change state (BR-7)");
    }

    @Test
    void ac1_fullLifecycleMatchesWorkedExample() {
        Request r = create("cb-fund-housing", 30_000);
        assertEquals(RequestStatus.PENDING, r.status());

        var approved = service.approve(pm, r.requestId(), "ok");
        assertEquals(RequestStatus.APPROVED, approved.request().status());
        assertEquals("cb-pm-1", approved.request().decidedBy());
        assertBalance(approved.fund(), 1_000_000, 30_000, 0, 970_000);
        assertBalance(fund("cb-fund-housing"), 1_000_000, 30_000, 0, 970_000);

        PaymentResult paid = service.recordPayment(fin, r.requestId(), "PAY-1");
        assertFalse(paid.replayed());
        assertEquals(RequestStatus.PAID, paid.request().status());
        assertEquals(30_000, paid.request().payment().amountCents());
        assertEquals("PAY-1", paid.request().payment().paymentReference());
        assertBalance(paid.fund(), 1_000_000, 0, 30_000, 970_000);
        assertBalance(fund("cb-fund-housing"), 1_000_000, 0, 30_000, 970_000);
    }

    @Test
    void ac2_createDoesNotReserve() {
        Summary before = service.fundingSummary(pm, null);
        Request r = create("cb-fund-housing", 30_000);
        assertEquals(before, service.fundingSummary(pm, null));
        assertNull(r.decidedBy());
        assertNull(r.payment());
    }

    @Test
    void ac3_rejectLeavesFundingUnchangedAndIsFinal() {
        Request r = create("cb-fund-housing", 30_000);
        Request rejected = service.reject(pm, r.requestId(), "not eligible");
        assertEquals(RequestStatus.REJECTED, rejected.status());
        assertEquals("not eligible", rejected.decisionNote());
        assertBalance(fund("cb-fund-housing"), 1_000_000, 0, 0, 1_000_000);
        assertFails(ErrorCode.INVALID_STATE, () -> service.approve(pm, r.requestId(), null));
        assertFails(ErrorCode.INVALID_STATE, () -> service.reject(pm, r.requestId(), null));
    }

    @Test
    void ac4_insufficientFundsLeavesRequestPendingAndFundUnchanged() {
        Request first = create("cb-fund-utilities", 30_000);
        Request second = create("cb-fund-utilities", 30_000);
        service.approve(pm, first.requestId(), null);

        String before = TestSupport.dump(db);
        AppException e = assertThrows(AppException.class, () -> service.approve(pm, second.requestId(), null));
        assertEquals(ErrorCode.INSUFFICIENT_FUNDS, e.code());
        assertEquals(Map.of("available", "200.00", "requested", "300.00"), e.details());
        assertEquals(before, TestSupport.dump(db));
        assertEquals(RequestStatus.PENDING, service.getRequest(pm, second.requestId()).status());
        assertBalance(fund("cb-fund-utilities"), 50_000, 30_000, 0, 20_000);
    }

    @Test
    void ac5_spendingExactlyToZeroIsAllowedThenOneCentFails() {
        service.approve(pm, create("cb-fund-utilities", 30_000).requestId(), null);
        var exact = service.approve(pm, create("cb-fund-utilities", 20_000).requestId(), null);
        assertBalance(exact.fund(), 50_000, 50_000, 0, 0);
        Request cent = create("cb-fund-utilities", 1);
        assertFails(ErrorCode.INSUFFICIENT_FUNDS, () -> service.approve(pm, cent.requestId(), null));
    }

    @Test
    void ac5b_requestLargerThanAllocationCanBeCreatedButNeverApproved() { // A-3
        Request big = create("cb-fund-utilities", 50_001);
        assertFails(ErrorCode.INSUFFICIENT_FUNDS, () -> service.approve(pm, big.requestId(), null));
    }

    @Test
    void ac6_repeatedApprovalIsInvalidStateWithoutSecondReservation() {
        Request r = create("cb-fund-housing", 30_000);
        service.approve(pm, r.requestId(), null);
        AppException e = assertThrows(AppException.class, () -> service.approve(pm, r.requestId(), null));
        assertEquals(ErrorCode.INVALID_STATE, e.code());
        assertEquals("APPROVED", e.details().get("currentStatus"));
        assertBalance(fund("cb-fund-housing"), 1_000_000, 30_000, 0, 970_000);
        // An approved request cannot be rejected either.
        assertFails(ErrorCode.INVALID_STATE, () -> service.reject(pm, r.requestId(), null));
    }

    @Test
    void ac7_paymentRequiresApproved() {
        Request pending = create("cb-fund-housing", 30_000);
        assertFails(ErrorCode.INVALID_STATE, () -> service.recordPayment(fin, pending.requestId(), "PAY-1"));
        Request rejected = create("cb-fund-housing", 30_000);
        service.reject(pm, rejected.requestId(), null);
        assertFails(ErrorCode.INVALID_STATE, () -> service.recordPayment(fin, rejected.requestId(), "PAY-1"));
        assertEquals(0, TestSupport.count(db, "payment"));
    }

    @Test
    void ac8_paymentRetryWithSameReferenceIsReplayedWithoutNewEffect() {
        Request r = create("cb-fund-housing", 30_000);
        service.approve(pm, r.requestId(), null);
        PaymentResult first = service.recordPayment(fin, r.requestId(), "PAY-1");
        String after = TestSupport.dump(db);

        PaymentResult retry = service.recordPayment(fin, r.requestId(), "PAY-1");
        assertTrue(retry.replayed());
        assertEquals(first.request().payment(), retry.request().payment());
        assertEquals(after, TestSupport.dump(db));
        assertBalance(fund("cb-fund-housing"), 1_000_000, 0, 30_000, 970_000);
    }

    @Test
    void ac9_secondPaymentWithDifferentReferenceIsInvalidState() {
        Request r = create("cb-fund-housing", 30_000);
        service.approve(pm, r.requestId(), null);
        service.recordPayment(fin, r.requestId(), "PAY-1");
        assertFails(ErrorCode.INVALID_STATE, () -> service.recordPayment(fin, r.requestId(), "PAY-2"));
        assertEquals(1, TestSupport.count(db, "payment"));
    }

    @Test
    void unknownIdsAreNotFound() {
        assertFails(ErrorCode.NOT_FOUND, () -> service.createRequest(cw, "cb-p-999", "cb-fund-housing", "x", 100));
        assertFails(ErrorCode.NOT_FOUND, () -> service.createRequest(cw, "cb-p-001", "cb-fund-none", "x", 100));
        assertFails(ErrorCode.NOT_FOUND, () -> service.approve(pm, "req_missing", null));
        assertFails(ErrorCode.NOT_FOUND, () -> service.recordPayment(fin, "req_missing", "P"));
        assertFails(ErrorCode.NOT_FOUND, () -> service.fundingSummary(pm, "cb-fund-none"));
    }

    @Test
    void listRequestsFiltersAndOrdersNewestFirst() {
        Request a = create("cb-fund-housing", 100);
        Request b = create("cb-fund-utilities", 200);
        Request c = create("cb-fund-housing", 300);
        service.approve(pm, b.requestId(), null);

        var all = service.listRequests(fin, new RequestFilter(null, null, null), 50, 0);
        assertEquals(3, all.total());
        assertEquals(c.requestId(), all.items().get(0).requestId());
        assertEquals(a.requestId(), all.items().get(2).requestId());

        var approved = service.listRequests(fin, new RequestFilter(RequestStatus.APPROVED, null, null), 50, 0);
        assertEquals(1, approved.total());
        assertEquals(b.requestId(), approved.items().get(0).requestId());

        var housing = service.listRequests(fin, new RequestFilter(null, null, "cb-fund-housing"), 1, 1);
        assertEquals(2, housing.total());
        assertEquals(1, housing.items().size());
        assertEquals(a.requestId(), housing.items().get(0).requestId());
    }

    @Test
    void summaryTotalsAddUpAcrossFunds() {
        service.approve(pm, create("cb-fund-housing", 30_000).requestId(), null);
        Summary s = service.fundingSummary(fin, null);
        assertEquals(3, s.funds().size());
        assertEquals(1_250_000, s.totals().allocationCents());
        assertEquals(30_000, s.totals().committedCents());
        assertEquals(1_220_000, s.totals().availableCents());
    }
}
