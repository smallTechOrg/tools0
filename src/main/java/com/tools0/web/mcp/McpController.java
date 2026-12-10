package com.tools0.web.mcp;

import com.tools0.mcp.DocsTools;
import com.tools0.mcp.McpTokens;
import com.tools0.zer0.McpIdentityGate;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * tools0's MCP server: Streamable HTTP, stateless, JSON responses only (spec/mcp.md). Each request carries a
 * per-tenant bearer token; the tools run in that tenant.
 */
@RestController
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);
    static final String LATEST = "2025-06-18";
    static final Set<String> KNOWN = Set.of("2025-06-18", "2025-03-26");
    private static final int MAX_BODY_BYTES = 1_000_000;
    private static final Gson GSON = new GsonBuilder().serializeNulls().create();

    private final McpTokens tokens;
    private final DocsTools tools;
    private final McpIdentityGate identity;

    public McpController(McpTokens tokens, DocsTools tools, McpIdentityGate identity) {
        this.tokens = tokens;
        this.tools = tools;
        this.identity = identity;
    }

    @GetMapping("/mcp")
    public ResponseEntity<String> get() {
        // No server-initiated stream: this server only answers POSTs.
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header("Allow", "POST").build();
    }

    @PostMapping("/mcp")
    public ResponseEntity<String> post(HttpServletRequest request) throws IOException {
        Optional<Long> tenant = tokens.tenantFor(bearer(request.getHeader("Authorization")));
        if (tenant.isEmpty()) {
            return json(HttpStatus.UNAUTHORIZED, error(null, -32001, "Missing or invalid tools0 token"));
        }
        byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            return json(HttpStatus.PAYLOAD_TOO_LARGE, error(null, -32600, "Request too large"));
        }
        JsonObject message;
        try {
            JsonElement parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) {
                return json(HttpStatus.BAD_REQUEST, error(null, -32600, "Batches are not supported"));
            }
            message = parsed.getAsJsonObject();
        } catch (RuntimeException e) {
            return json(HttpStatus.BAD_REQUEST, error(null, -32700, "Parse error"));
        }
        JsonElement id = message.get("id");
        String method = message.get("method") != null && message.get("method").isJsonPrimitive()
                ? message.get("method").getAsString() : null;
        if (method == null) {
            // A response or something unknown from the client: nothing to answer.
            return ResponseEntity.accepted().build();
        }
        if (id == null || id.isJsonNull()) {
            // A notification (notifications/initialized, notifications/cancelled, ...).
            return ResponseEntity.accepted().build();
        }
        JsonObject params = message.get("params") instanceof JsonObject p ? p : new JsonObject();
        long tenantId = tenant.get();
        return switch (method) {
            case "initialize" -> json(HttpStatus.OK, result(id, initialize(params)));
            case "ping" -> json(HttpStatus.OK, result(id, Map.of()));
            case "tools/list" -> json(HttpStatus.OK, result(id, Map.of("tools", tools.definitions())));
            case "tools/call" -> json(HttpStatus.OK, result(id, call(tenantId, params,
                    request.getHeader(McpIdentityGate.HEADER))));
            default -> json(HttpStatus.OK, error(id, -32601, "Method not found: " + method));
        };
    }

    private static Map<String, Object> initialize(JsonObject params) {
        String asked = params.get("protocolVersion") != null && params.get("protocolVersion").isJsonPrimitive()
                ? params.get("protocolVersion").getAsString() : LATEST;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocolVersion", KNOWN.contains(asked) ? asked : LATEST);
        out.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        out.put("serverInfo", Map.of("name", "tools0", "version", "1.0"));
        out.put("instructions", "smallTech's documentation agent. Use ask_docs for questions; search_docs and "
                + "read_document to look things up yourself. Pass the audience from your code, never from a model.");
        return out;
    }

    private Map<String, Object> call(long tenantId, JsonObject params, String identityHeader) {
        String name = params.get("name") != null && params.get("name").isJsonPrimitive()
                ? params.get("name").getAsString() : null;
        JsonObject args = params.get("arguments") instanceof JsonObject a ? a : new JsonObject();
        // Who may use tools0 (Zer0 identity); which documents they may see is still the audience in the arguments.
        McpIdentityGate.Decision decision = identity.check(tenantId, name, identityHeader);
        DocsTools.Outcome outcome = decision.allowed() ? tools.call(tenantId, name, args, decision.identity())
                : DocsTools.Outcome.fail(decision.reason());
        log.info("MCP tool call: tenant={} tool={} sub={} error={}", tenantId, name,
                decision.identity() == null ? "-" : decision.identity().sub(), outcome.error() != null);
        Map<String, Object> out = new LinkedHashMap<>();
        if (outcome.error() != null) {
            out.put("content", List.of(Map.of("type", "text", "text", outcome.error())));
            if (outcome.code() != null) {
                // A reason the caller's code can act on (e.g. not_found), next to the sentence for people.
                Map<String, Object> structured = new LinkedHashMap<>();
                structured.put("error", outcome.code());
                structured.put("message", outcome.error());
                out.put("structuredContent", structured);
            }
            out.put("isError", true);
        } else {
            out.put("content", List.of(Map.of("type", "text", "text", GSON.toJson(outcome.result()))));
            out.put("structuredContent", outcome.result());
            out.put("isError", false);
        }
        return out;
    }

    static String bearer(String header) {
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        return header.substring(7).strip();
    }

    private static JsonObject result(JsonElement id, Object result) {
        JsonObject out = new JsonObject();
        out.addProperty("jsonrpc", "2.0");
        out.add("id", id);
        out.add("result", GSON.toJsonTree(result));
        return out;
    }

    private static JsonObject error(JsonElement id, int code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("jsonrpc", "2.0");
        out.add("id", id == null ? com.google.gson.JsonNull.INSTANCE : id);
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        out.add("error", error);
        return out;
    }

    private static ResponseEntity<String> json(HttpStatus status, JsonObject body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(GSON.toJson(body));
    }
}
