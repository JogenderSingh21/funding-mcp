package com.example.funding.demo;

import com.example.funding.Main;
import com.example.funding.auth.StaffIdentityProvider;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * An MCP client connected over stdio to a freshly launched server subprocess that acts for one
 * fixture staff identity. This is exactly what an MCP client's launcher config does (see README).
 */
public final class ServerSession implements AutoCloseable {

    private final McpSyncClient client;
    private final McpJsonMapper mapper = McpJsonDefaults.getMapper();

    private ServerSession(McpSyncClient client) {
        this.client = client;
    }

    /** Launches {@code java -cp <this classpath> com.example.funding.Main} with the given identity. */
    public static ServerSession start(String staffId, Path database, Consumer<String> stderr) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ServerParameters params = ServerParameters.builder(java)
                .args(List.of("-cp", System.getProperty("java.class.path"), Main.class.getName()))
                .env(Map.of(
                        // Empty string = "missing identity" (env entries can only be overridden, not removed).
                        StaffIdentityProvider.ENV_VAR, staffId == null ? "" : staffId,
                        Main.ENV_DB_PATH, database.toAbsolutePath().toString()))
                .build();
        StdioClientTransport transport = new StdioClientTransport(params, McpJsonDefaults.getMapper());
        transport.setStdErrorHandler(stderr);
        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(Duration.ofSeconds(30))
                .initializationTimeout(Duration.ofSeconds(30))
                .clientInfo(new McpSchema.Implementation("funding-demo-client", "1.0.0"))
                .build();
        client.initialize();
        return new ServerSession(client);
    }

    public List<McpSchema.Tool> listTools() {
        return client.listTools().tools();
    }

    public McpSchema.CallToolResult call(String tool, Map<String, Object> arguments) {
        return client.callTool(new McpSchema.CallToolRequest(tool, arguments, null));
    }

    /** Calls a tool that is expected to succeed and returns its structured content. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> callOk(String tool, Map<String, Object> arguments) {
        McpSchema.CallToolResult result = call(tool, arguments);
        if (Boolean.TRUE.equals(result.isError())) {
            throw new IllegalStateException(tool + " failed: " + text(result));
        }
        return (Map<String, Object>) result.structuredContent();
    }

    public static String text(McpSchema.CallToolResult result) {
        return result.content().stream()
                .filter(McpSchema.TextContent.class::isInstance)
                .map(c -> ((McpSchema.TextContent) c).text())
                .findFirst().orElse("");
    }

    public String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        client.closeGracefully();
    }
}
