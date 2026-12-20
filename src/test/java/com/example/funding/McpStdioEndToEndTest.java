package com.example.funding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.funding.db.Database;
import com.example.funding.demo.ServerSession;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end over real MCP stdio: the server runs as a separate JVM, launched exactly as an MCP
 * client would launch it, with the identity in FUNDING_STAFF_ID (AC-1, AC-12, AC-19, AC-20).
 */
class McpStdioEndToEndTest {

    @TempDir
    Path dir;

    Path dbPath;

    @BeforeEach
    void setUp() {
        dbPath = dir.resolve("e2e.db");
        new Database(dbPath).reset();
    }

    private ServerSession session(String staffId) {
        return ServerSession.start(staffId, dbPath, line -> { });
    }

    @Test
    @SuppressWarnings("unchecked")
    void ac1_discoverCreateApprovePaySummaryAcrossThreeIdentities() {
        String requestId;
        try (ServerSession cw = session("cb-cw-1")) {
            List<Tool> tools = cw.listTools();
            assertEquals(10, tools.size());
            assertTrue(tools.stream().allMatch(t -> t.outputSchema() != null && t.description() != null));
            Map<String, Object> created = cw.callOk("create_request", Map.of("participantId", "cb-p-001",
                    "fundId", "cb-fund-housing", "purpose", "rent", "amount", "300.00"));
            Map<String, Object> request = (Map<String, Object>) created.get("request");
            assertEquals("PENDING", request.get("status"));
            requestId = (String) request.get("requestId");
            assertEquals("FORBIDDEN", TestSupport.errorCode(cw.call("approve_request", Map.of("requestId", requestId))));
        }
        try (ServerSession pm = session("cb-pm-1")) {
            Map<String, Object> approved = pm.callOk("approve_request", Map.of("requestId", requestId));
            assertEquals(Map.of("fundId", "cb-fund-housing", "name", "Housing Assistance Grant",
                    "allocation", "10000.00", "committed", "300.00", "paid", "0.00", "available", "9700.00"),
                    approved.get("fund"));
        }
        try (ServerSession fin = session("cb-fin-1")) {
            Map<String, Object> paid = fin.callOk("record_payment",
                    Map.of("requestId", requestId, "paymentReference", "PAY-1"));
            assertEquals(false, paid.get("replayed"));
            assertEquals(true, fin.callOk("record_payment",
                    Map.of("requestId", requestId, "paymentReference", "PAY-1")).get("replayed"));
            Map<String, Object> summary = fin.callOk("get_funding_summary", Map.of("fundId", "cb-fund-housing"));
            assertEquals(Map.of("allocation", "10000.00", "committed", "0.00", "paid", "300.00",
                    "available", "9700.00"), summary.get("totals"));
        }
        TestSupport.assertInvariants(new Database(dbPath));
    }

    @Test
    void ac12_missingIdentityOverMcpIsUnauthenticated() {
        try (ServerSession nobody = session(null)) {
            CallToolResult r = nobody.call("whoami", Map.of());
            assertEquals("UNAUTHENTICATED", TestSupport.errorCode(r));
            assertEquals(10, nobody.listTools().size(), "discovery works, calls do not");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void ac19_dataPersistsAcrossServerRestart() {
        String requestId;
        try (ServerSession cw = session("cb-cw-1")) {
            requestId = (String) ((Map<String, Object>) cw.callOk("create_request", Map.of("participantId",
                    "cb-p-002", "fundId", "cb-fund-utilities", "purpose", "power bill", "amount", "45.10"))
                    .get("request")).get("requestId");
        }
        try (ServerSession restarted = session("cb-pm-1")) {
            Map<String, Object> r = (Map<String, Object>) restarted.callOk("get_request",
                    Map.of("requestId", requestId)).get("request");
            assertEquals("45.10", r.get("amount"));
            assertEquals("power bill", r.get("purpose"));
        }
    }

    /** AC-20 / SEC-5: every stdout line is a JSON-RPC message; logs go to stderr without free text. */
    @Test
    void ac20_stdoutCarriesOnlyJsonRpcAndLogsGoToStderr() throws Exception {
        String secretPurpose = "PURPOSE-MUST-NOT-BE-LOGGED-7f3a";
        Process p = launch("cb-cw-1");
        List<String> stdout = new ArrayList<>();
        try (Writer in = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8);
                BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(),
                        StandardCharsets.UTF_8))) {
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":"
                    + "\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"raw\",\"version\":\"0\"}}}");
            stdout.add(out.readLine());
            send(in, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            stdout.add(out.readLine());
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"create_request\","
                    + "\"arguments\":{\"participantId\":\"cb-p-001\",\"fundId\":\"cb-fund-housing\",\"purpose\":\""
                    + secretPurpose + "\",\"amount\":\"12.34\"}}}");
            stdout.add(out.readLine());
            send(in, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"approve_request\","
                    + "\"arguments\":{\"requestId\":\"x\",\"note\":\"" + secretPurpose + "\"}}}");
            stdout.add(out.readLine());
            in.close(); // EOF: the server should shut down by itself
            String line;
            while ((line = out.readLine()) != null) {
                stdout.add(line);
            }
        }
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "server exits when stdin closes");
        String stderr = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);

        Set<Object> ids = new HashSet<>();
        for (String line : stdout) {
            Map<String, Object> msg = TestSupport.parse(line); // throws if any line is not JSON
            assertEquals("2.0", msg.get("jsonrpc"), line);
            ids.add(msg.get("id"));
        }
        assertEquals(Set.of(1, 2, 3, 4), ids);
        assertTrue(stdout.get(1).contains("\"record_payment\""), "tools/list response");
        assertTrue(stderr.contains("serving on stdio"), "logs are on stderr");
        assertTrue(stderr.contains("tool=create_request staff=cb-cw-1 outcome=OK"), stderr);
        assertFalse(stderr.contains(secretPurpose), "free text must never be logged");
    }

    @Test
    void startupWithoutResetRefusesToServeAndDoesNotCreateData() throws Exception {
        Path missing = dir.resolve("never-reset.db");
        ProcessBuilder pb = command("cb-cw-1", missing);
        Process p = pb.start();
        p.getOutputStream().close();
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertNotEquals(0, p.exitValue());
        assertEquals("", new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertTrue(new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).contains("reset"));
        assertFalse(Files.exists(missing) && Files.size(missing) > 0, "startup must not seed");
    }

    private Process launch(String staffId) throws Exception {
        return command(staffId, dbPath).start();
    }

    private static ProcessBuilder command(String staffId, Path db) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                Main.class.getName());
        pb.environment().put("FUNDING_STAFF_ID", staffId);
        pb.environment().put("FUNDING_DB_PATH", db.toString());
        return pb;
    }

    private static void send(Writer in, String json) throws Exception {
        in.write(json);
        in.write('\n');
        in.flush();
    }
}
