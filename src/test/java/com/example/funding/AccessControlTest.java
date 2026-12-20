package com.example.funding;

import static com.example.funding.TestSupport.errorCode;
import static com.example.funding.TestSupport.ok;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.funding.db.Database;
import com.example.funding.mcp.FundingTools;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** SEC-1 (AC-12), SEC-2 (AC-10) and SEC-3 (AC-11), through the MCP tool layer. */
class AccessControlTest {

    @TempDir
    Path dir;

    Database db;
    String cbPending;
    String cbApproved;
    String rrPending;

    static final List<String> ALL_TOOLS = List.of("whoami", "list_participants", "list_funds", "create_request",
            "approve_request", "reject_request", "record_payment", "get_request", "list_requests",
            "get_funding_summary");

    @BeforeEach
    void setUp() {
        db = TestSupport.freshDb(dir);
        cbPending = createVia("cb-cw-1", "cb-p-001", "cb-fund-housing");
        cbApproved = createVia("cb-cw-1", "cb-p-002", "cb-fund-housing");
        ok(TestSupport.tools(db, "cb-pm-1").call("approve_request", Map.of("requestId", cbApproved)));
        rrPending = createVia("rr-cw-1", "rr-p-001", "rr-fund-rent");
    }

    @SuppressWarnings("unchecked")
    private String createVia(String staff, String participant, String fund) {
        Map<String, Object> out = ok(TestSupport.tools(db, staff).call("create_request", Map.of(
                "participantId", participant, "fundId", fund, "purpose", "rent", "amount", "300.00")));
        return (String) ((Map<String, Object>) out.get("request")).get("requestId");
    }

    private void assertRejected(String staff, String tool, Map<String, Object> args, String code) {
        String before = TestSupport.dump(db);
        assertEquals(code, errorCode(TestSupport.tools(db, staff).call(tool, args)), staff + " " + tool);
        assertEquals(before, TestSupport.dump(db), "no state change");
    }

    // ---- AC-10: role matrix -----------------------------------------------------------------

    @Test
    void ac10_caseWorkerCannotApproveRejectOrPay() {
        assertRejected("cb-cw-1", "approve_request", Map.of("requestId", cbPending), "FORBIDDEN");
        assertRejected("cb-cw-1", "reject_request", Map.of("requestId", cbPending), "FORBIDDEN");
        assertRejected("cb-cw-1", "record_payment", Map.of("requestId", cbApproved, "paymentReference", "P1"),
                "FORBIDDEN");
    }

    @Test
    void ac10_programManagerCannotCreateOrPay() {
        assertRejected("cb-pm-1", "create_request", Map.of("participantId", "cb-p-001", "fundId",
                "cb-fund-housing", "purpose", "x", "amount", "1.00"), "FORBIDDEN");
        assertRejected("cb-pm-1", "record_payment", Map.of("requestId", cbApproved, "paymentReference", "P1"),
                "FORBIDDEN");
    }

    @Test
    void ac10_financeCannotCreateApproveOrReject() {
        assertRejected("cb-fin-1", "create_request", Map.of("participantId", "cb-p-001", "fundId",
                "cb-fund-housing", "purpose", "x", "amount", "1.00"), "FORBIDDEN");
        assertRejected("cb-fin-1", "approve_request", Map.of("requestId", cbPending), "FORBIDDEN");
        assertRejected("cb-fin-1", "reject_request", Map.of("requestId", cbPending), "FORBIDDEN");
    }

    @Test
    void ac10_roleIsCheckedBeforeArguments() {
        // Garbage arguments still yield FORBIDDEN, not VALIDATION_ERROR: nothing is parsed first.
        assertRejected("cb-cw-1", "approve_request", Map.of("requestId", "!!", "role", "PROGRAM_MANAGER"),
                "FORBIDDEN");
    }

    @Test
    void allRolesCanRead() {
        for (String staff : List.of("cb-cw-1", "cb-pm-1", "cb-fin-1")) {
            FundingTools tools = TestSupport.tools(db, staff);
            ok(tools.call("whoami", Map.of()));
            ok(tools.call("list_participants", Map.of()));
            ok(tools.call("list_funds", Map.of()));
            ok(tools.call("get_request", Map.of("requestId", cbPending)));
            ok(tools.call("list_requests", Map.of()));
            ok(tools.call("get_funding_summary", Map.of()));
        }
    }

    // ---- AC-11: tenant isolation ------------------------------------------------------------

    @Test
    void ac11_foreignRecordsAreNotFound() {
        assertRejected("cb-pm-1", "get_request", Map.of("requestId", rrPending), "NOT_FOUND");
        assertRejected("cb-pm-1", "approve_request", Map.of("requestId", rrPending), "NOT_FOUND");
        assertRejected("cb-pm-1", "reject_request", Map.of("requestId", rrPending), "NOT_FOUND");
        assertRejected("cb-fin-1", "get_funding_summary", Map.of("fundId", "rr-fund-rent"), "NOT_FOUND");
        assertRejected("cb-cw-1", "create_request", Map.of("participantId", "rr-p-001", "fundId",
                "cb-fund-housing", "purpose", "x", "amount", "1.00"), "NOT_FOUND");
        assertRejected("cb-cw-1", "create_request", Map.of("participantId", "cb-p-001", "fundId",
                "rr-fund-rent", "purpose", "x", "amount", "1.00"), "NOT_FOUND");
        // Approved RR request, paid by CB finance:
        ok(TestSupport.tools(db, "rr-pm-1").call("approve_request", Map.of("requestId", rrPending)));
        assertRejected("cb-fin-1", "record_payment", Map.of("requestId", rrPending, "paymentReference", "P1"),
                "NOT_FOUND");
    }

    @Test
    void ac11_foreignAndMissingAreIndistinguishable() {
        FundingTools cb = TestSupport.tools(db, "cb-pm-1");
        String foreign = TestSupport.text(cb.call("get_request", Map.of("requestId", rrPending)));
        String missing = TestSupport.text(cb.call("get_request", Map.of("requestId", "req_does_not_exist")));
        assertEquals(foreign.replace(rrPending, "ID"), missing.replace("req_does_not_exist", "ID"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void ac11_listsAndSummariesContainOnlyOwnNonprofit() {
        FundingTools cb = TestSupport.tools(db, "cb-fin-1");
        List<Map<String, Object>> requests =
                (List<Map<String, Object>>) ok(cb.call("list_requests", Map.of())).get("requests");
        assertEquals(2, requests.size());
        assertTrue(requests.stream().noneMatch(r -> r.get("requestId").equals(rrPending)));

        List<Map<String, Object>> participants =
                (List<Map<String, Object>>) ok(cb.call("list_participants", Map.of())).get("participants");
        assertTrue(participants.stream().allMatch(p -> ((String) p.get("participantId")).startsWith("cb-")));

        List<Map<String, Object>> funds =
                (List<Map<String, Object>>) ok(cb.call("get_funding_summary", Map.of())).get("funds");
        assertTrue(funds.stream().allMatch(f -> ((String) f.get("fundId")).startsWith("cb-")));

        assertEquals(0, ((List<?>) ok(cb.call("list_requests", Map.of("fundId", "rr-fund-rent")))
                .get("requests")).size());
    }

    // ---- AC-12: identity ---------------------------------------------------------------------

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "nobody", "cb-cw-inactive", "cb-cw-1' OR '1'='1", "CB-CW-1"})
    void ac12_missingUnknownOrInactiveIdentityIsUnauthenticatedForEveryTool(String staffId) {
        FundingTools tools = TestSupport.tools(db, staffId);
        for (String tool : ALL_TOOLS) {
            String before = TestSupport.dump(db);
            // Even with invalid arguments, authentication is checked first.
            assertEquals("UNAUTHENTICATED", errorCode(tools.call(tool, Map.of("bogus", 1))), tool);
            assertEquals(before, TestSupport.dump(db));
        }
    }

    @Test
    void ac12_deactivationTakesEffectOnNextCall() {
        FundingTools tools = TestSupport.tools(db, "cb-pm-1");
        ok(tools.call("whoami", Map.of()));
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE staff SET active = 0 WHERE id = 'cb-pm-1'")) {
                ps.executeUpdate();
            }
            return null;
        });
        assertEquals("UNAUTHENTICATED", errorCode(tools.call("approve_request", Map.of("requestId", cbPending))));
    }
}
