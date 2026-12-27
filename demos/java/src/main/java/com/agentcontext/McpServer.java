package com.agentcontext;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standard MCP JSON-RPC 2.0 server wrapping MemoryStore.
 */
public final class McpServer {
    public static final String PROTOCOL_VERSION = "2024-11-05";
    private final MemoryStore store;

    public McpServer(MemoryStore store) {
        this.store = (store != null) ? store : new MemoryStore();
    }

    public MemoryStore getStore() {
        return store;
    }

    private static Map<String, Object> objOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private static List<Map<String, Object>> toolDefinitions() {
        Map<String, Object> storeProps = objOf(
                "session_id", objOf("type", "string"),
                "source", objOf("type", "string"),
                "rows", objOf("type", "array", "items", objOf("type", "object")),
                "filters_snapshot", objOf("type", "object"),
                "turn", objOf("type", "integer")
        );
        Map<String, Object> syncProps = objOf(
                "session_id", objOf("type", "string"),
                "turn", objOf("type", "integer"),
                "requirement_patch", objOf("type", "object"),
                "conclusion_text", objOf("type", "string"),
                "refs", objOf("type", "array", "items", objOf("type", "string")),
                "tags", objOf("type", "array", "items", objOf("type", "string")),
                "trace_step", objOf("type", "object"),
                "token_budget", objOf("type", "integer")
        );
        Map<String, Object> retrieveProps = objOf(
                "session_id", objOf("type", "string"),
                "mode", objOf("type", "string", "enum", List.of("dataset", "conclusion", "metrics")),
                "ref_id", objOf("type", "string"),
                "intersect_ref_id", objOf("type", "string"),
                "filter_category", objOf("type", "string"),
                "filter_tag", objOf("type", "string"),
                "filter_cluster_id", objOf("type", "string"),
                "filter_group_ids", objOf("type", "array", "items", objOf("type", "string")),
                "group_by", objOf("type", "string", "enum", List.of("category_code", "cluster_id", "tag", "group_id")),
                "limit", objOf("type", "integer"),
                "save_as_ref", objOf("type", "boolean"),
                "allow_stale", objOf("type", "boolean"),
                "consumer_agent", objOf("type", "string"),
                "raw_key", objOf("type", "string"),
                "keyword", objOf("type", "string"),
                "tag", objOf("type", "string"),
                "filter_turn", objOf("type", "integer"),
                "turn", objOf("type", "integer")
        );
        return List.of(
                objOf(
                        "name", "store_dataset",
                        "description", "校验并落库大规模分析明细至旁路存储，在 SessionMemory.data_refs 注册句柄摘要。",
                        "inputSchema", objOf("type", "object", "required", List.of("session_id", "source", "rows"), "properties", storeProps)
                ),
                objOf(
                        "name", "sync_memory",
                        "description", "更新用户需求与三态复用状态，写入阶段结论与执行步骤，超预算时自动分层压缩。",
                        "inputSchema", objOf("type", "object", "required", List.of("session_id", "turn"), "properties", syncProps)
                ),
                objOf(
                        "name", "retrieve_memory",
                        "description", "按需读取校验后的旁路明细/交叉聚合结果、无损回溯压缩前结论原文或查询运行态指标。",
                        "inputSchema", objOf("type", "object", "required", List.of("session_id", "mode"), "properties", retrieveProps)
                )
        );
    }

    private static boolean isStrictInt(Object v) {
        return (v instanceof Integer) || (v instanceof Long);
    }

    private static String validateOptStr(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v != null && !(v instanceof String)) {
            return "Parameter " + key + " must be a string";
        }
        return null;
    }

    private static String validateOptInt(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v != null && !isStrictInt(v)) {
            return "Parameter " + key + " must be an integer";
        }
        return null;
    }

    private static String validateOptBool(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v != null && !(v instanceof Boolean)) {
            return "Parameter " + key + " must be a boolean";
        }
        return null;
    }

    private static String validateOptStrList(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return null;
        if (!(v instanceof List<?> list)) {
            return "Parameter " + key + " must be an array of strings";
        }
        for (Object item : list) {
            if (!(item instanceof String)) {
                return "Parameter " + key + " must be an array of strings";
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> handleJsonRpc(Object rawReq) {
        if (!(rawReq instanceof Map<?, ?> rawMap)) {
            return errRpc(null, -32600, "Invalid Request: expected JSON object");
        }
        Map<String, Object> req = (Map<String, Object>) rawMap;
        boolean hasId = req.containsKey("id");
        Object reqId = req.get("id");

        if (req.containsKey("jsonrpc") && !"2.0".equals(req.get("jsonrpc"))) {
            return errRpc(reqId, -32600, "Invalid Request: jsonrpc must be 2.0");
        }
        Object rawMethod = req.get("method");
        if (!(rawMethod instanceof String method) || method.isBlank()) {
            return errRpc(reqId, -32600, "Invalid Request: method must be a non-empty string");
        }

        // Per JSON-RPC 2.0, any message without "id" is a notification and produces no response.
        if (!hasId) {
            return null;
        }

        Object rawParams = req.get("params");
        Map<String, Object> params;
        if (rawParams == null) {
            params = Map.of();
        } else if (rawParams instanceof Map<?, ?> mp) {
            params = (Map<String, Object>) mp;
        } else {
            return errRpc(reqId, -32602, "Invalid params: expected JSON object");
        }

        if ("ping".equals(method)) {
            return okRpc(reqId, Map.of());
        }
        if ("initialize".equals(method)) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("protocolVersion", PROTOCOL_VERSION);
            result.put("capabilities", Map.of("tools", Map.of()));
            result.put("serverInfo", Map.of("name", "context-memory-mcp", "version", "1.0.0"));
            return okRpc(reqId, result);
        }
        if ("tools/list".equals(method)) {
            return okRpc(reqId, Map.of("tools", toolDefinitions()));
        }
        if ("tools/call".equals(method)) {
            Object rawName = params.get("name");
            if (!(rawName instanceof String name) || name.isBlank()) {
                return errRpc(reqId, -32602, "Invalid params: tool name must be a non-empty string");
            }
            Object rawArgs = params.get("arguments");
            Map<String, Object> args;
            if (rawArgs == null) {
                args = Map.of();
            } else if (rawArgs instanceof Map<?, ?> mp) {
                args = (Map<String, Object>) mp;
            } else {
                return errRpc(reqId, -32602, "Invalid params: arguments must be an object");
            }

            Map<String, Object> out;
            switch (name) {
                case "store_dataset" -> {
                    if (!(args.get("session_id") instanceof String sid) || sid.isBlank()) {
                        return errRpc(reqId, -32602, "Invalid or missing required string parameter: session_id");
                    }
                    if (!(args.get("source") instanceof String source) || source.isBlank()) {
                        return errRpc(reqId, -32602, "Invalid or missing required string parameter: source");
                    }
                    if (!(args.get("rows") instanceof List<?>)) {
                        return errRpc(reqId, -32602, "Invalid or missing required array parameter: rows");
                    }
                    if (args.get("filters_snapshot") != null && !(args.get("filters_snapshot") instanceof Map<?, ?>)) {
                        return errRpc(reqId, -32602, "Parameter filters_snapshot must be an object");
                    }
                    String turnErr = validateOptInt(args, "turn");
                    if (turnErr != null) return errRpc(reqId, -32602, turnErr);

                    List<MemoryStore.DatasetRow> rows = parseRows(args.get("rows"));
                    Map<String, Object> snap = (Map<String, Object>) args.get("filters_snapshot");
                    int turn = args.get("turn") instanceof Number n ? n.intValue() : 0;
                    out = store.storeDataset(sid, source, rows, snap, turn);
                }
                case "sync_memory" -> {
                    if (!(args.get("session_id") instanceof String sid) || sid.isBlank()) {
                        return errRpc(reqId, -32602, "Invalid or missing required string parameter: session_id");
                    }
                    if (!isStrictInt(args.get("turn"))) {
                        return errRpc(reqId, -32602, "Invalid or missing required integer parameter: turn");
                    }
                    if (args.get("requirement_patch") != null && !(args.get("requirement_patch") instanceof Map<?, ?>)) {
                        return errRpc(reqId, -32602, "Parameter requirement_patch must be an object");
                    }
                    if (args.get("trace_step") != null && !(args.get("trace_step") instanceof Map<?, ?>)) {
                        return errRpc(reqId, -32602, "Parameter trace_step must be an object");
                    }
                    for (String err : List.of(
                            orEmpty(validateOptStr(args, "conclusion_text")),
                            orEmpty(validateOptStrList(args, "refs")),
                            orEmpty(validateOptStrList(args, "tags")),
                            orEmpty(validateOptInt(args, "token_budget"))
                    )) {
                        if (!err.isEmpty()) return errRpc(reqId, -32602, err);
                    }
                    int turn = ((Number) args.get("turn")).intValue();
                    Map<String, Object> patch = (Map<String, Object>) args.get("requirement_patch");
                    String conc = (String) args.get("conclusion_text");
                    List<String> refs = toStringList(args.get("refs"));
                    List<String> tags = toStringList(args.get("tags"));
                    Map<String, Object> trace = (Map<String, Object>) args.get("trace_step");
                    int budget = args.get("token_budget") instanceof Number n
                            ? n.intValue()
                            : MemoryStore.DEFAULT_TOKEN_BUDGET;
                    out = store.syncMemory(sid, turn, patch, conc, refs, tags, trace, budget);
                }
                case "retrieve_memory" -> {
                    if (!(args.get("session_id") instanceof String sid) || sid.isBlank()) {
                        return errRpc(reqId, -32602, "Invalid or missing required string parameter: session_id");
                    }
                    if (!(args.get("mode") instanceof String mode) || mode.isBlank()) {
                        return errRpc(reqId, -32602, "Invalid or missing required string parameter: mode");
                    }
                    for (String k : List.of("ref_id", "intersect_ref_id", "filter_category", "filter_tag",
                            "filter_cluster_id", "group_by", "consumer_agent", "raw_key", "keyword", "tag")) {
                        String err = validateOptStr(args, k);
                        if (err != null) return errRpc(reqId, -32602, err);
                    }
                    for (String k : List.of("limit", "filter_turn", "turn")) {
                        String err = validateOptInt(args, k);
                        if (err != null) return errRpc(reqId, -32602, err);
                    }
                    for (String k : List.of("save_as_ref", "allow_stale")) {
                        String err = validateOptBool(args, k);
                        if (err != null) return errRpc(reqId, -32602, err);
                    }
                    String fgErr = validateOptStrList(args, "filter_group_ids");
                    if (fgErr != null) return errRpc(reqId, -32602, fgErr);
                    out = store.retrieveMemory(args);
                }
                default -> {
                    return errRpc(reqId, -32601, "Unknown tool: " + name);
                }
            }
            boolean okFlag = Boolean.TRUE.equals(out.get("ok"));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("content", List.of(Map.of("type", "text", "text", SimpleJson.canonical(out))));
            result.put("structuredContent", out);
            result.put("isError", !okFlag);
            return okRpc(reqId, result);
        }
        return errRpc(reqId, -32601, "Method not found: " + method);
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    public void serveStdio(InputStream in, PrintStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            Object parsed;
            try {
                parsed = SimpleJson.parse(trimmed);
            } catch (Exception e) {
                out.println(SimpleJson.canonical(errRpc(null, -32700, "Parse error: " + e.getMessage())));
                out.flush();
                continue;
            }
            try {
                Map<String, Object> resp = handleJsonRpc(parsed);
                if (resp != null) {
                    out.println(SimpleJson.canonical(resp));
                    out.flush();
                }
            } catch (Exception e) {
                out.println(SimpleJson.canonical(errRpc(null, -32603, "Internal error: " + e.getMessage())));
                out.flush();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<MemoryStore.DatasetRow> parseRows(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<MemoryStore.DatasetRow> rows = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof MemoryStore.DatasetRow dr) {
                rows.add(dr);
            } else if (item instanceof Map<?, ?> mp) {
                rows.add(MemoryStore.DatasetRow.fromMap((Map<String, Object>) mp));
            } else {
                rows.add(null);
            }
        }
        return rows;
    }

    private static List<String> toStringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object x : list) {
            if (x instanceof String s) out.add(s);
        }
        return out;
    }

    private static Map<String, Object> okRpc(Object id, Map<String, Object> result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    private static Map<String, Object> errRpc(Object id, int code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", Map.of("code", code, "message", message));
        return m;
    }

    public static void main(String[] args) throws IOException {
        boolean useLlm = "1".equals(System.getenv("ENABLE_LLM_SUMMARIZER"))
                && System.getenv("OPENAI_API_KEY") != null
                && !System.getenv("OPENAI_API_KEY").isBlank();
        Summarizer summ = useLlm
                ? new Summarizer.OpenAICompatibleSummarizer(null, null, null)
                : new Summarizer.DeterministicSummarizer();
        McpServer server = new McpServer(new MemoryStore(summ, MemoryStore.DEFAULT_MAX_ACTIVE_REFS));
        server.serveStdio(System.in, System.out);
    }
}
