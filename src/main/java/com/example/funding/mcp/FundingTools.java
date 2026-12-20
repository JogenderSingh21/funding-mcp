package com.example.funding.mcp;

import static com.example.funding.mcp.Schemas.array;
import static com.example.funding.mcp.Schemas.bool;
import static com.example.funding.mcp.Schemas.enumOf;
import static com.example.funding.mcp.Schemas.integer;
import static com.example.funding.mcp.Schemas.money;
import static com.example.funding.mcp.Schemas.object;
import static com.example.funding.mcp.Schemas.pattern;
import static com.example.funding.mcp.Schemas.props;
import static com.example.funding.mcp.Schemas.string;
import static com.example.funding.mcp.Schemas.text;

import com.example.funding.auth.Authorizer;
import com.example.funding.auth.IdentityProvider;
import com.example.funding.auth.Permission;
import com.example.funding.domain.AppException;
import com.example.funding.domain.Caller;
import com.example.funding.domain.ErrorCode;
import com.example.funding.service.FundingService;
import com.example.funding.service.Views;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The ten MCP tools (SPEC §4). Every call goes through {@link #call}, which enforces the order of
 * checks from SPEC §2: authenticate, then role, then argument validation, then the service
 * (scoped lookup, state, funds). Failures become {@code isError:true} results carrying
 * {@code {"error":{"code","message","details"?}}}; nothing else in the request can change who the
 * caller is or what they may do (SEC-1, SEC-2, SEC-4).
 */
public final class FundingTools {

    private static final Logger LOG = LoggerFactory.getLogger(FundingTools.class);

    @FunctionalInterface
    interface Handler {
        Map<String, Object> handle(Caller caller, Map<String, Object> arguments);
    }

    /** One tool: its published definition plus the permission checked before its arguments are read. */
    record Definition(Tool tool, Permission permission, Handler handler) {
    }

    private final IdentityProvider identity;
    private final FundingService service;
    private final McpJsonMapper mapper;
    private final Map<String, Definition> definitions = new LinkedHashMap<>();

    public FundingTools(IdentityProvider identity, FundingService service, McpJsonMapper mapper) {
        this.identity = identity;
        this.service = service;
        this.mapper = mapper;
        register();
    }

    public List<Tool> tools() {
        return definitions.values().stream().map(Definition::tool).toList();
    }

    public List<SyncToolSpecification> specifications() {
        return definitions.values().stream()
                .map(d -> SyncToolSpecification.builder()
                        .tool(d.tool())
                        .callHandler((exchange, request) -> call(d.tool().name(), request.arguments()))
                        .build())
                .toList();
    }

    /** Executes a tool call. Never throws: every failure is mapped to an error result. */
    public CallToolResult call(String toolName, Map<String, Object> arguments) {
        Definition d = definitions.get(toolName);
        String staff = "-";
        try {
            if (d == null) {
                throw AppException.validation("unknown tool: " + toolName);
            }
            Caller caller = identity.currentCaller();            // 1. authenticate (SEC-1)
            staff = caller.staffId();
            Authorizer.require(caller, d.permission());          // 2. role (SEC-2)
            Map<String, Object> out = d.handler().handle(caller, arguments); // 3. args, 4+ service
            LOG.info("tool={} staff={} outcome=OK", toolName, staff);
            return success(out);
        } catch (AppException e) {
            LOG.info("tool={} staff={} outcome={}", toolName, staff, e.code());
            return error(e.code(), e.getMessage(), e.details());
        } catch (RuntimeException e) {
            // Never echo internals (or argument text) to the client or the log (SEC-5).
            LOG.error("tool={} staff={} outcome=INTERNAL exception={}", toolName, staff, e.getClass().getName());
            return error(ErrorCode.INTERNAL, "internal error; no changes were made", Map.of());
        }
    }

    private CallToolResult success(Map<String, Object> structured) {
        return CallToolResult.builder()
                .structuredContent(structured)
                .addContent(TextContent.builder(toJson(structured)).build())
                .isError(false)
                .build();
    }

    private CallToolResult error(ErrorCode code, String message, Map<String, Object> details) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code.name());
        err.put("message", message);
        if (!details.isEmpty()) {
            err.put("details", details);
        }
        return CallToolResult.builder()
                .addContent(TextContent.builder(toJson(Map.of("error", err))).build())
                .isError(true)
                .build();
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- tool definitions -----------------------------------------------------------------

    private static final Map<String, Object> NO_INPUT = object(props(), List.of());

    private void register() {
        Map<String, Object> idInput = object(props("requestId", pattern("Request id", Args.ID_PATTERN)),
                List.of("requestId"));
        Map<String, Object> decisionInput = object(props(
                "requestId", pattern("Id of a PENDING request", Args.ID_PATTERN),
                "note", text("Optional decision note (single line, stored as data)", Args.MAX_TEXT)),
                List.of("requestId"));

        add(tool("whoami", "Who am I",
                "Returns the staff identity this server acts for: staff id, name, role and nonprofit. "
                        + "Identity comes from the server's launch configuration and cannot be changed by tool arguments.",
                NO_INPUT,
                object(props("staffId", string("Staff id"), "name", string("Display name"),
                        "role", enumOf("Role", List.of("CASE_WORKER", "PROGRAM_MANAGER", "FINANCE")),
                        "nonprofitId", string("Nonprofit id"), "nonprofitName", string("Nonprofit name")),
                        List.of("staffId", "name", "role", "nonprofitId", "nonprofitName")),
                true),
                Permission.READ, (caller, raw) -> {
                    Args.of(raw, Set.of());
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("staffId", caller.staffId());
                    m.put("name", caller.name());
                    m.put("role", caller.role().name());
                    m.put("nonprofitId", caller.nonprofitId());
                    m.put("nonprofitName", caller.nonprofitName());
                    return m;
                });

        add(tool("list_participants", "List participants",
                "Lists participants of the caller's nonprofit, optionally filtered by a case-insensitive "
                        + "substring of name or id. Use it to find the participantId for create_request.",
                object(props(
                        "query", text("Substring of participant name or id", Args.MAX_QUERY),
                        "limit", integer("Page size (default 50)", 1, Args.MAX_LIMIT),
                        "offset", integer("Rows to skip (default 0)", 0, null)), List.of()),
                object(props(
                        "participants", array(object(props("participantId", string("Participant id"),
                                "name", string("Display name")), List.of("participantId", "name"))),
                        "total", integer("Total matching participants", 0, null)),
                        List.of("participants", "total")),
                true),
                Permission.READ, (caller, raw) -> {
                    Args a = Args.of(raw, Set.of("query", "limit", "offset"));
                    String query = a.optionalText("query", Args.MAX_QUERY);
                    Views.Page<Views.Participant> page = service.listParticipants(caller, query, a.limit(), a.offset());
                    return Map.of(
                            "participants", page.items().stream()
                                    .map(p -> Map.<String, Object>of("participantId", p.participantId(), "name", p.name()))
                                    .toList(),
                            "total", page.total());
                });

        add(tool("list_funds", "List funds",
                "Lists the funds of the caller's nonprofit with their fixed allocation. Use get_funding_summary "
                        + "for committed, paid and available amounts.",
                NO_INPUT,
                object(props("funds", array(object(props("fundId", string("Fund id"), "name", string("Fund name"),
                        "allocation", money("Fixed allocation")), List.of("fundId", "name", "allocation")))),
                        List.of("funds")),
                true),
                Permission.READ, (caller, raw) -> {
                    Args.of(raw, Set.of());
                    return Map.of("funds", service.listFunds(caller).stream()
                            .map(f -> Map.<String, Object>of("fundId", f.fundId(), "name", f.name(),
                                    "allocation", com.example.funding.domain.Money.format(f.allocationCents())))
                            .toList());
                });

        add(tool("create_request", "Create assistance request",
                "CASE_WORKER only. Submits an assistance request for an existing participant against one fund. "
                        + "The request starts PENDING and reserves no money; funds are checked only at approval. "
                        + "Requests cannot be edited after submission.",
                object(props(
                        "participantId", pattern("Participant id from list_participants", Args.ID_PATTERN),
                        "fundId", pattern("Fund id from list_funds", Args.ID_PATTERN),
                        "purpose", text("What the money is for (single line, 1-500 chars)", Args.MAX_TEXT),
                        "amount", pattern("Amount in USD as a string, e.g. \"300.00\"; > 0, max 9999999.99, "
                                + "at most 2 decimals", Args.AMOUNT_PATTERN)),
                        List.of("participantId", "fundId", "purpose", "amount")),
                object(props("request", Schemas.request()), List.of("request")),
                false),
                Permission.CREATE_REQUEST, (caller, raw) -> {
                    Args a = Args.of(raw, Set.of("participantId", "fundId", "purpose", "amount"));
                    String participantId = a.requiredId("participantId");
                    String fundId = a.requiredId("fundId");
                    String purpose = a.requiredText("purpose", Args.MAX_TEXT);
                    long cents = a.requiredAmountCents("amount");
                    return Map.of("request",
                            Json.request(service.createRequest(caller, participantId, fundId, purpose, cents)));
                });

        add(tool("approve_request", "Approve request",
                "PROGRAM_MANAGER only. Approves a PENDING request and reserves its full amount in its fund, "
                        + "atomically. Fails with INSUFFICIENT_FUNDS if amount > available, INVALID_STATE if the "
                        + "request is not PENDING (including a repeated approval).",
                decisionInput,
                object(props("request", Schemas.request(), "fund", Schemas.fundBalance()), List.of("request", "fund")),
                false),
                Permission.DECIDE_REQUEST, (caller, raw) -> {
                    Args a = Args.of(raw, Set.of("requestId", "note"));
                    String requestId = a.requiredId("requestId");
                    String note = a.optionalText("note", Args.MAX_TEXT);
                    Views.Decision d = service.approve(caller, requestId, note);
                    return Map.of("request", Json.request(d.request()), "fund", Json.fund(d.fund()));
                });

        add(tool("reject_request", "Reject request",
                "PROGRAM_MANAGER only. Rejects a PENDING request. Funding is unchanged. REJECTED is final.",
                decisionInput,
                object(props("request", Schemas.request()), List.of("request")),
                false),
                Permission.DECIDE_REQUEST, (caller, raw) -> {
                    Args a = Args.of(raw, Set.of("requestId", "note"));
                    String requestId = a.requiredId("requestId");
                    String note = a.optionalText("note", Args.MAX_TEXT);
                    return Map.of("request", Json.request(service.reject(caller, requestId, note)));
                });

        add(tool("record_payment", "Record payment",
                "FINANCE only. Records a simulated payment of the full amount of an APPROVED request, moving it "
                        + "from committed to paid. paymentReference is an idempotency key: retrying with the same "
                        + "reference returns the original payment with replayed=true; a different reference on a "
                        + "PAID request is INVALID_STATE.",
                object(props(
                        "requestId", pattern("Id of an APPROVED request", Args.ID_PATTERN),
                        "paymentReference", pattern("Client-chosen payment reference / idempotency key",
                                Args.REFERENCE_PATTERN)),
                        List.of("requestId", "paymentReference")),
                object(props("request", Schemas.request(), "fund", Schemas.fundBalance(),
                        "replayed", bool("true if this call repeated an earlier successful payment")),
                        List.of("request", "fund", "replayed")),
                false),
                Permission.RECORD_PAYMENT, (caller, raw) -> {
                    Args a = Args.of(raw, Set.of("requestId", "paymentReference"));
                    String requestId = a.requiredId("requestId");
                    String reference = a.requiredReference("paymentReference");
                    Views.PaymentResult p = service.recordPayment(caller, requestId, reference);
                    return Map.of("request", Json.request(p.request()), "fund", Json.fund(p.fund()),
                            "replayed", p.replayed());
                });

        add(tool("get_request", "Get request",
                "Returns one request of the caller's nonprofit, including decision and payment details.",
                idInput,
                object(props("request", Schemas.request()), List.of("request")),
                true),
                Permission.READ, (caller, raw) -> {
                    Args a = Args.of(raw, Set.of("requestId"));
                    return Map.of("request", Json.request(service.getRequest(caller, a.requiredId("requestId"))));
                });

        add(tool("list_requests", "List requests",
                "Lists requests of the caller's nonprofit, newest first, optionally filtered by status, "
                        + "participant or fund.",
                object(props(
                        "status", enumOf("Filter by status", List.of("PENDING", "APPROVED", "REJECTED", "PAID")),
                        "participantId", pattern("Filter by participant", Args.ID_PATTERN),
                        "fundId", pattern("Filter by fund", Args.ID_PATTERN),
                        "limit", integer("Page size (default 50)", 1, Args.MAX_LIMIT),
                        "offset", integer("Rows to skip (default 0)", 0, null)), List.of()),
                object(props("requests", array(Schemas.request()),
                        "total", integer("Total matching requests", 0, null),
                        "limit", integer("Page size used", 1, Args.MAX_LIMIT),
                        "offset", integer("Offset used", 0, null)),
                        List.of("requests", "total", "limit", "offset")),
                true),
                Permission.READ, (caller, raw) -> {
                    Args a = Args.of(raw, Set.of("status", "participantId", "fundId", "limit", "offset"));
                    Views.RequestFilter filter = new Views.RequestFilter(a.optionalStatus("status"),
                            a.optionalId("participantId"), a.optionalId("fundId"));
                    Views.Page<Views.Request> page = service.listRequests(caller, filter, a.limit(), a.offset());
                    return Map.of("requests", page.items().stream().map(Json::request).toList(),
                            "total", page.total(), "limit", page.limit(), "offset", page.offset());
                });

        add(tool("get_funding_summary", "Get funding summary",
                "Returns allocation, committed, paid and available per fund and in total for the caller's "
                        + "nonprofit (available = allocation - committed - paid). Optionally for one fund.",
                object(props("fundId", pattern("Restrict to one fund", Args.ID_PATTERN)), List.of()),
                object(props("funds", array(Schemas.fundBalance()), "totals", Schemas.totals()),
                        List.of("funds", "totals")),
                true),
                Permission.READ, (caller, raw) -> {
                    Args a = Args.of(raw, Set.of("fundId"));
                    Views.Summary s = service.fundingSummary(caller, a.optionalId("fundId"));
                    return Map.of("funds", s.funds().stream().map(Json::fund).toList(),
                            "totals", Json.totals(s.totals()));
                });
    }

    private void add(Tool tool, Permission permission, Handler handler) {
        definitions.put(tool.name(), new Definition(tool, permission, handler));
    }

    private static Tool tool(String name, String title, String description, Map<String, Object> input,
            Map<String, Object> output, boolean readOnly) {
        ToolAnnotations annotations = new ToolAnnotations(title, readOnly, false,
                readOnly || name.equals("record_payment"), false, null);
        return Tool.builder(name, input)
                .title(title)
                .description(description)
                .outputSchema(output)
                .annotations(annotations)
                .build();
    }
}
