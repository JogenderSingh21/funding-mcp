package com.example.funding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.funding.db.Database;
import com.example.funding.domain.AppException;
import com.example.funding.domain.Caller;
import com.example.funding.domain.ErrorCode;
import com.example.funding.service.FundingService;
import com.example.funding.service.Views.FundBalance;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opentest4j.AssertionFailedError;

/**
 * BR-4: competing approvals and payments, each on its own thread and its own SQLite connection,
 * released simultaneously by a latch (AC-15, AC-16, AC-17). The negative control shows that a
 * naive check-then-update implementation really does overspend and that the invariant check
 * used throughout the suite detects it.
 */
class ConcurrencyTest {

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
        TestSupport.addFund(db, "np_cb", "cb-fund-race", 100_000); // $1,000.00
    }

    /** Runs all tasks at once; returns the error code of each (or "OK"). */
    private Map<String, Integer> race(List<Callable<?>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch go = new CountDownLatch(1);
        Map<String, AtomicInteger> outcomes = new ConcurrentHashMap<>();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Callable<?> task : tasks) {
                futures.add(pool.submit(() -> {
                    go.await();
                    String outcome;
                    try {
                        task.call();
                        outcome = "OK";
                    } catch (AppException e) {
                        outcome = e.code().name();
                    }
                    outcomes.computeIfAbsent(outcome, k -> new AtomicInteger()).incrementAndGet();
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        Map<String, Integer> result = new java.util.TreeMap<>();
        outcomes.forEach((k, v) -> result.put(k, v.get()));
        return result;
    }

    private FundBalance fund(String id) {
        return service.fundingSummary(pm, id).funds().get(0);
    }

    @RepeatedTest(3)
    void ac15_twentyConcurrentApprovalsNeverOverspend() throws Exception {
        List<Callable<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String id = service.createRequest(cw, "cb-p-001", "cb-fund-race", "race " + i, 10_000).requestId();
            tasks.add(() -> service.approve(pm, id, null));
        }
        assertEquals(Map.of("OK", 10, "INSUFFICIENT_FUNDS", 10), race(tasks));
        FundBalance f = fund("cb-fund-race");
        assertEquals(100_000, f.committedCents());
        assertEquals(0, f.availableCents());
        TestSupport.assertInvariants(db);
    }

    @RepeatedTest(3)
    void ac16_tenConcurrentApprovalsOfTheSameRequestReserveOnce() throws Exception {
        String id = service.createRequest(cw, "cb-p-001", "cb-fund-race", "same", 10_000).requestId();
        List<Callable<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> service.approve(pm, id, null));
        }
        assertEquals(Map.of("OK", 1, "INVALID_STATE", 9), race(tasks));
        assertEquals(10_000, fund("cb-fund-race").committedCents());
        TestSupport.assertInvariants(db);
    }

    @RepeatedTest(3)
    void ac17_tenConcurrentPaymentsWithDistinctReferencesPayOnce() throws Exception {
        String id = service.createRequest(cw, "cb-p-001", "cb-fund-race", "pay", 10_000).requestId();
        service.approve(pm, id, null);
        List<Callable<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String ref = "PAY-" + i;
            tasks.add(() -> service.recordPayment(fin, id, ref));
        }
        assertEquals(Map.of("OK", 1, "INVALID_STATE", 9), race(tasks));
        FundBalance f = fund("cb-fund-race");
        assertEquals(10_000, f.paidCents());
        assertEquals(0, f.committedCents());
        assertEquals(1, TestSupport.count(db, "payment"));
        TestSupport.assertInvariants(db);
    }

    @Test
    void ac17b_concurrentRetriesWithTheSameReferenceAllSucceedButPayOnce() throws Exception {
        String id = service.createRequest(cw, "cb-p-001", "cb-fund-race", "pay", 10_000).requestId();
        service.approve(pm, id, null);
        List<Callable<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> service.recordPayment(fin, id, "PAY-SAME"));
        }
        assertEquals(Map.of("OK", 10), race(tasks));
        assertEquals(10_000, fund("cb-fund-race").paidCents());
        assertEquals(1, TestSupport.count(db, "payment"));
        TestSupport.assertInvariants(db);
    }

    // ---- negative control ---------------------------------------------------------------------

    /**
     * Two "approvals" of $300 against the $500 utilities fund, done the naive way: each reads the
     * available balance, decides there is enough, then writes the new committed total. Interleaved
     * deterministically, both succeed and $600 is approved against $500 while committed shows $300.
     */
    @Test
    void negativeControl_naiveCheckThenUpdateOverspendsAndIsDetected() throws Exception {
        String x = service.createRequest(cw, "cb-p-001", "cb-fund-utilities", "x", 30_000).requestId();
        String y = service.createRequest(cw, "cb-p-001", "cb-fund-utilities", "y", 30_000).requestId();
        try (Connection a = db.open(); Connection b = db.open()) {
            long committedSeenByA = committed(a);       // both read before either writes
            long committedSeenByB = committed(b);
            assertEquals(0, committedSeenByA);
            assertEquals(0, committedSeenByB);
            naiveApprove(a, x, committedSeenByA + 30_000); // 30000 <= 50000: "enough funds"
            naiveApprove(b, y, committedSeenByB + 30_000); // same stale view: "enough funds"
        }
        // $600 approved against a $500 fund (lost update hides it in committed_cents)...
        assertEquals(2, service.listRequests(pm, new com.example.funding.service.Views.RequestFilter(
                com.example.funding.domain.RequestStatus.APPROVED, null, null), 50, 0).total());
        // ...and the invariant check used after every scenario catches it.
        assertThrows(AssertionFailedError.class, () -> TestSupport.assertInvariants(db));
    }

    /** The DB CHECK is the last line of defence: an increment that would exceed allocation fails. */
    @Test
    void negativeControl_checkConstraintBlocksIncrementPastAllocation() throws Exception {
        try (Connection a = db.open()) {
            increment(a, 30_000);
            SQLException e = assertThrows(SQLException.class, () -> increment(a, 30_000));
            assertEquals(19, e.getErrorCode() & 0xff, "SQLITE_CONSTRAINT");
        }
        assertEquals(30_000, fund("cb-fund-utilities").committedCents());
    }

    @Test
    void controlScenarioThroughTheServiceRejectsTheSecondApproval() {
        String x = service.createRequest(cw, "cb-p-001", "cb-fund-utilities", "x", 30_000).requestId();
        String y = service.createRequest(cw, "cb-p-001", "cb-fund-utilities", "y", 30_000).requestId();
        service.approve(pm, x, null);
        AppException e = assertThrows(AppException.class, () -> service.approve(pm, y, null));
        assertEquals(ErrorCode.INSUFFICIENT_FUNDS, e.code());
        TestSupport.assertInvariants(db);
    }

    private static long committed(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT committed_cents FROM fund WHERE id = 'cb-fund-utilities'");
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void naiveApprove(Connection c, String requestId, long newCommitted) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE assistance_request SET status = 'APPROVED',"
                + " decided_by = 'cb-pm-1', decided_at = '2026-01-01T00:00:00.000Z' WHERE id = ?")) {
            ps.setString(1, requestId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE fund SET committed_cents = ? WHERE id = 'cb-fund-utilities'")) {
            ps.setLong(1, newCommitted);
            ps.executeUpdate();
        }
    }

    private static void increment(Connection c, long cents) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE fund SET committed_cents = committed_cents + ? WHERE id = 'cb-fund-utilities'")) {
            ps.setLong(1, cents);
            ps.executeUpdate();
        }
    }
}
