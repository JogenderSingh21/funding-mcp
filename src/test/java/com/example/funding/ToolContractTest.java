package com.example.funding;

import static com.example.funding.TestSupport.ok;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.funding.db.Database;
import com.example.funding.mcp.FundingTools;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** NFR-5 / SPEC §4: tool names, descriptions, schemas, annotations and output conformance. */
class ToolContractTest {

    @TempDir
    Path dir;

    static final Set<String> READ_TOOLS = Set.of("whoami", "list_participants", "list_funds", "get_request",
            "list_requests", "get_funding_summary");
    static final Set<String> WRITE_TOOLS = Set.of("create_request", "approve_request", "reject_request",
            "record_payment");

    final JsonSchemaValidator validator = McpJsonDefaults.getSchemaValidator();

    @Test
    void exposesExactlyTheTenSpecifiedToolsWithStrictSchemas() {
        Database db = TestSupport.freshDb(dir);
        List<Tool> tools = TestSupport.tools(db, "cb-cw-1").tools();
        assertEquals(10, tools.size());
        Set<String> names = tools.stream().map(Tool::name).collect(Collectors.toSet());
        assertEquals(union(READ_TOOLS, WRITE_TOOLS), names);
        for (Tool t : tools) {
            assertNotNull(t.description(), t.name());
            assertTrue(t.description().length() > 20, t.name());
            assertEquals("object", t.inputSchema().get("type"), t.name());
            assertEquals(false, t.inputSchema().get("additionalProperties"), t.name() + " input must be closed");
            assertNotNull(t.outputSchema(), t.name() + " needs an output schema");
            assertEquals(false, t.outputSchema().get("additionalProperties"), t.name());
            assertEquals(READ_TOOLS.contains(t.name()), t.annotations().readOnlyHint(), t.name());
            assertFalse(t.annotations().destructiveHint(), t.name());
            assertFalse(t.inputSchema().toString().contains("nonprofit"), t.name() + " must not accept a nonprofit");
        }
    }

    @Test
    void inputSchemasAgreeWithServerSideValidation() {
        Database db = TestSupport.freshDb(dir);
        Map<String, Tool> byName = TestSupport.tools(db, "cb-cw-1").tools().stream()
                .collect(Collectors.toMap(Tool::name, Function.identity()));
        Map<String, Object> create = byName.get("create_request").inputSchema();
        assertTrue(valid(create, Map.of("participantId", "cb-p-001", "fundId", "f", "purpose", "p",
                "amount", "300.00")));
        assertFalse(valid(create, Map.of("participantId", "cb-p-001", "fundId", "f", "purpose", "p",
                "amount", 300)));
        assertFalse(valid(create, Map.of("participantId", "cb-p-001", "fundId", "f", "purpose", "p",
                "amount", "10.001")));
        assertFalse(valid(create, Map.of("participantId", "cb-p-001", "fundId", "f", "purpose", "p",
                "amount", "1.00", "role", "PROGRAM_MANAGER")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void everySuccessfulResultConformsToItsOutputSchema() {
        Database db = TestSupport.freshDb(dir);
        FundingTools cw = TestSupport.tools(db, "cb-cw-1");
        FundingTools pm = TestSupport.tools(db, "cb-pm-1");
        FundingTools fin = TestSupport.tools(db, "cb-fin-1");
        Map<String, Tool> byName = cw.tools().stream().collect(Collectors.toMap(Tool::name, Function.identity()));

        Function<String, Map<String, Object>> create = purpose -> (Map<String, Object>) ok(
                check(byName, "create_request", cw.call("create_request", Map.of("participantId", "cb-p-001",
                        "fundId", "cb-fund-housing", "purpose", purpose, "amount", "300.00")))).get("request");
        String a = (String) create.apply("a").get("requestId");
        String b = (String) create.apply("b").get("requestId");

        check(byName, "whoami", cw.call("whoami", Map.of()));
        check(byName, "list_participants", cw.call("list_participants", Map.of("query", "a", "limit", 2)));
        check(byName, "list_funds", cw.call("list_funds", Map.of()));
        check(byName, "approve_request", pm.call("approve_request", Map.of("requestId", a, "note", "ok")));
        check(byName, "reject_request", pm.call("reject_request", Map.of("requestId", b)));
        check(byName, "record_payment", fin.call("record_payment", Map.of("requestId", a, "paymentReference", "P-1")));
        check(byName, "record_payment", fin.call("record_payment", Map.of("requestId", a, "paymentReference", "P-1")));
        check(byName, "get_request", fin.call("get_request", Map.of("requestId", a)));
        check(byName, "list_requests", fin.call("list_requests", Map.of("status", "PAID")));
        check(byName, "get_funding_summary", fin.call("get_funding_summary", Map.of()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void errorsAreIsErrorWithJsonBodyAndNoStructuredContent() {
        Database db = TestSupport.freshDb(dir);
        CallToolResult r = TestSupport.tools(db, "cb-cw-1").call("approve_request", Map.of("requestId", "x"));
        assertTrue(r.isError());
        assertNull(r.structuredContent());
        Map<String, Object> error = (Map<String, Object>) TestSupport.parse(TestSupport.text(r)).get("error");
        assertEquals("FORBIDDEN", error.get("code"));
        assertNotNull(error.get("message"));
    }

    private CallToolResult check(Map<String, Tool> byName, String tool, CallToolResult result) {
        ok(result);
        var v = validator.validate(byName.get(tool).outputSchema(), result.structuredContent());
        assertTrue(v.valid(), () -> tool + " output violates its schema: " + v.errorMessage());
        return result;
    }

    private boolean valid(Map<String, Object> schema, Map<String, Object> value) {
        return validator.validate(schema, value).valid();
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        return java.util.stream.Stream.concat(a.stream(), b.stream()).collect(Collectors.toSet());
    }
}
