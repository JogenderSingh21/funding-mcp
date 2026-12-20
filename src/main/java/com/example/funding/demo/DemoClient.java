package com.example.funding.demo;

import com.example.funding.db.Database;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

/**
 * Reproducible MCP client demonstration (no language model involved). It resets a separate demo
 * database, then drives three stdio server processes, one per fixture identity:
 * discover tools -> create (case worker) -> approve (program manager) -> pay (finance) -> summary.
 *
 * <p>Usage: {@code java -cp target/funding-mcp.jar com.example.funding.demo.DemoClient [db-path]}
 */
public final class DemoClient {

    private DemoClient() {
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        Path db = Path.of(args.length > 0 ? args[0] : "data/demo.db");
        new Database(db).reset();
        out.println("# Demo database reset: " + db.toAbsolutePath());

        String requestId;
        try (ServerSession cw = ServerSession.start("cb-cw-1", db, line -> { })) {
            out.println("\n## Case worker (FUNDING_STAFF_ID=cb-cw-1)");
            out.println("tools/list -> " + cw.listTools().stream().map(t -> t.name()).toList());
            show(out, cw, "whoami", Map.of());
            show(out, cw, "list_participants", Map.of("query", "Avery"));
            show(out, cw, "get_funding_summary", Map.of("fundId", "cb-fund-housing"));
            Map<String, Object> created = show(out, cw, "create_request", Map.of(
                    "participantId", "cb-p-001", "fundId", "cb-fund-housing",
                    "purpose", "October rent shortfall", "amount", "300.00"));
            requestId = (String) request(created).get("requestId");
        }
        try (ServerSession pm = ServerSession.start("cb-pm-1", db, line -> { })) {
            out.println("\n## Program manager (FUNDING_STAFF_ID=cb-pm-1)");
            show(out, pm, "approve_request", Map.of("requestId", requestId, "note", "Verified lease"));
        }
        try (ServerSession fin = ServerSession.start("cb-fin-1", db, line -> { })) {
            out.println("\n## Finance (FUNDING_STAFF_ID=cb-fin-1)");
            show(out, fin, "record_payment", Map.of("requestId", requestId, "paymentReference", "DEMO-PAY-1"));
            show(out, fin, "record_payment", Map.of("requestId", requestId, "paymentReference", "DEMO-PAY-1"));
            show(out, fin, "get_request", Map.of("requestId", requestId));
            show(out, fin, "get_funding_summary", Map.of());
        }
        out.println("\n# Demo complete.");
    }

    private static Map<String, Object> show(PrintStream out, ServerSession s, String tool, Map<String, Object> args) {
        Map<String, Object> result = s.callOk(tool, args);
        out.println("\n> " + tool + " " + s.toJson(args));
        out.println("< " + s.toJson(result));
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> request(Map<String, Object> result) {
        return (Map<String, Object>) result.get("request");
    }
}
