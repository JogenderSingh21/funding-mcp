package com.example.funding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.funding.auth.StaffIdentityProvider;
import com.example.funding.db.Database;
import com.example.funding.domain.Caller;
import com.example.funding.mcp.FundingTools;
import com.example.funding.service.FundingService;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Map;

/** Shared fixtures: fresh seeded database, real identity resolution, invariant checks (BR-9). */
public final class TestSupport {

    public static final McpJsonMapper MAPPER = McpJsonDefaults.getMapper();

    private TestSupport() {
    }

    public static Database freshDb(Path dir) {
        Database db = new Database(dir.resolve("test.db"));
        db.reset();
        return db;
    }

    /** Resolves a fixture identity exactly as the server does. */
    public static Caller caller(Database db, String staffId) {
        return new StaffIdentityProvider(staffId, db).currentCaller();
    }

    /** MCP tool layer acting for {@code staffId}, as a server launched with FUNDING_STAFF_ID=staffId would. */
    public static FundingTools tools(Database db, String staffId) {
        return new FundingTools(new StaffIdentityProvider(staffId, db), new FundingService(db), MAPPER);
    }

    public static void addFund(Database db, String nonprofitId, String fundId, long allocationCents) {
        db.write(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO fund (id, nonprofit_id, name, allocation_cents) VALUES (?, ?, ?, ?)")) {
                ps.setString(1, fundId);
                ps.setString(2, nonprofitId);
                ps.setString(3, "Test fund " + fundId);
                ps.setLong(4, allocationCents);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /** BR-9: recompute fund balances from requests and payments and compare with stored totals. */
    public static void assertInvariants(Database db) {
        db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT f.id, f.allocation_cents, f.committed_cents, f.paid_cents,
                      (SELECT coalesce(sum(amount_cents), 0) FROM assistance_request r
                         WHERE r.fund_id = f.id AND r.status = 'APPROVED'),
                      (SELECT coalesce(sum(amount_cents), 0) FROM assistance_request r
                         WHERE r.fund_id = f.id AND r.status = 'PAID'),
                      (SELECT coalesce(sum(p.amount_cents), 0) FROM payment p
                         JOIN assistance_request r ON r.id = p.request_id WHERE r.fund_id = f.id)
                    FROM fund f""");
                    ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String fund = rs.getString(1);
                    long allocation = rs.getLong(2);
                    long committed = rs.getLong(3);
                    long paid = rs.getLong(4);
                    assertEquals(rs.getLong(5), committed, fund + ": committed must equal sum of APPROVED");
                    assertEquals(rs.getLong(6), paid, fund + ": paid must equal sum of PAID");
                    assertEquals(rs.getLong(7), paid, fund + ": paid must equal sum of payments");
                    assertTrue(committed >= 0 && paid >= 0, fund + ": non-negative");
                    assertTrue(committed + paid <= allocation, fund + ": committed + paid <= allocation");
                }
            }
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT count(*) FROM assistance_request r
                    WHERE (r.status = 'PAID') != EXISTS (SELECT 1 FROM payment p WHERE p.request_id = r.id)""");
                    ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertEquals(0, rs.getInt(1), "exactly the PAID requests have a payment");
            }
            return null;
        });
    }

    /** Full, ordered dump of all business tables: used to prove "no state change" (BR-7). */
    public static String dump(Database db) {
        return db.read(c -> {
            StringBuilder sb = new StringBuilder();
            for (String table : new String[] {"nonprofit", "staff", "participant", "fund", "assistance_request",
                    "payment"}) {
                sb.append("## ").append(table).append('\n');
                dumpTable(c, table, sb);
            }
            return sb.toString();
        });
    }

    private static void dumpTable(Connection c, String table, StringBuilder sb) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + table + " ORDER BY id");
                ResultSet rs = ps.executeQuery()) {
            ResultSetMetaData md = rs.getMetaData();
            while (rs.next()) {
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    sb.append(md.getColumnName(i)).append('=').append(rs.getString(i)).append(';');
                }
                sb.append('\n');
            }
        }
    }

    public static long count(Database db, String table) {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM " + table);
                    ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    // ---- MCP result helpers ---------------------------------------------------------------

    public static String text(CallToolResult result) {
        return ((TextContent) result.content().get(0)).text();
    }

    /** Error code of a failed tool result, e.g. "FORBIDDEN"; fails the test if the call succeeded. */
    @SuppressWarnings("unchecked")
    public static String errorCode(CallToolResult result) {
        assertTrue(Boolean.TRUE.equals(result.isError()), () -> "expected an error but got " + text(result));
        return (String) ((Map<String, Object>) parse(text(result)).get("error")).get("code");
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> errorDetails(CallToolResult result) {
        Map<String, Object> error = (Map<String, Object>) parse(text(result)).get("error");
        return (Map<String, Object>) error.getOrDefault("details", Map.of());
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> ok(CallToolResult result) {
        assertTrue(!Boolean.TRUE.equals(result.isError()), () -> "expected success but got " + text(result));
        return (Map<String, Object>) result.structuredContent();
    }

    public static Map<String, Object> parse(String json) {
        try {
            return MAPPER.readValue(json, new TypeRef<Map<String, Object>>() { });
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
