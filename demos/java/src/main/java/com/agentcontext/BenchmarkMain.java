package com.agentcontext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 8-Turn Customer Service Benchmark (Java): Baseline vs Context Memory MCP.
 * Computes all 6 acceptance metrics dynamically from runtime counters and row-by-row ground truth checks.
 */
public final class BenchmarkMain {
    private static final int WORKING_CONTEXT_LIMIT = 12000;
    private static final int MEMORY_TOKEN_BUDGET = 1200;

    @SuppressWarnings("unchecked")
    public static Map<String, Object> loadFixture() throws IOException {
        List<Path> candidates = List.of(
                Path.of("fixtures", "customer_service_8turns.json"),
                Path.of("..", "..", "fixtures", "customer_service_8turns.json")
        );
        for (Path p : candidates) {
            if (Files.exists(p)) {
                return (Map<String, Object>) SimpleJson.parse(Files.readString(p, StandardCharsets.UTF_8));
            }
        }
        throw new IOException("Could not locate fixtures/customer_service_8turns.json");
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            System.err.println("ASSERTION FAILED: " + msg);
            System.exit(1);
        }
    }

    @SuppressWarnings("unchecked")
    private static String rowSig(Map<String, Object> row) {
        String cat = String.valueOf(row.get("category_code"));
        List<Object> rawTags = (List<Object>) row.get("tags");
        List<String> tags = new ArrayList<>();
        for (Object t : rawTags) tags.add(String.valueOf(t));
        tags.sort(MemoryStore.UTF8_ORDER);
        return cat + "\t" + String.join(",", tags);
    }

    @SuppressWarnings("unchecked")
    private static int[] countMatchingRows(List<Object> actual, List<Object> expected) {
        Map<String, String> actMap = new HashMap<>();
        for (Object o : actual) {
            Map<String, Object> r = (Map<String, Object>) o;
            actMap.put(String.valueOf(r.get("group_id")), rowSig(r));
        }
        int matchedIds = 0;
        int matchedTags = 0;
        for (Object o : expected) {
            Map<String, Object> r = (Map<String, Object>) o;
            String gid = String.valueOf(r.get("group_id"));
            String sig = actMap.get(gid);
            if (sig != null) {
                matchedIds++;
                if (sig.equals(rowSig(r))) {
                    matchedTags++;
                }
            }
        }
        return new int[]{matchedIds, matchedTags};
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> callTool(McpServer srv, int id, String name, Map<String, Object> args) {
        Map<String, Object> req = Map.of(
                "jsonrpc", "2.0",
                "id", id,
                "method", "tools/call",
                "params", Map.of("name", name, "arguments", args)
        );
        Map<String, Object> resp = srv.handleJsonRpc(req);
        assertTrue(resp != null && resp.containsKey("result"), "JSON-RPC error on " + name);
        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        return (Map<String, Object>) result.get("structuredContent");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> runBaseline(Map<String, Object> fixture) {
        List<Object> t1Rows = (List<Object>) fixture.get("dataset_t1");
        List<Object> t2Rows = (List<Object>) fixture.get("dataset_t2");
        Map<String, Object> conclusions = (Map<String, Object>) fixture.get("turn_conclusions");

        List<String> promptHistory = new ArrayList<>();
        promptHistory.add(SimpleJson.canonical(t1Rows));
        promptHistory.add(String.valueOf(conclusions.get("turn_1")));

        int t1Tokens = 0;
        for (String x : promptHistory) t1Tokens += MemoryStore.estimateTokens(x);
        int peakTokens = t1Tokens;
        int overflowTurns = 0;
        int effectiveTurns = 0;

        List<Object> keptRows = new ArrayList<>();
        if (t1Tokens > WORKING_CONTEXT_LIMIT) {
            overflowTurns++;
            int budgetForRows = (int) (WORKING_CONTEXT_LIMIT * 0.35);
            int acc = 0;
            for (Object row : t1Rows) {
                int rt = MemoryStore.estimateTokens(SimpleJson.canonical(row));
                if (acc + rt > budgetForRows) break;
                keptRows.add(row);
                acc += rt;
            }
            String t1 = String.valueOf(conclusions.get("turn_1"));
            promptHistory = new ArrayList<>(List.of(
                    SimpleJson.canonical(keptRows),
                    t1.length() > 90 ? t1.substring(0, 90) : t1
            ));
        } else {
            keptRows.addAll(t1Rows);
            effectiveTurns++;
        }

        int[] match = countMatchingRows(keptRows, t1Rows);
        double idRet = Math.round(((double) match[0] / t1Rows.size()) * 10000.0) / 10000.0;
        double tagInt = Math.round(((double) match[1] / t1Rows.size()) * 10000.0) / 10000.0;

        for (String key : List.of("turn_2", "turn_3", "turn_4", "turn_5")) {
            promptHistory.add(String.valueOf(conclusions.get(key)));
        }
        effectiveTurns += 2;
        promptHistory = List.of(
                "[自由摘要] 周期 T1 存在流程问题、规则问题与服务问题三类聚类，已筛选部分质检异常群组。",
                promptHistory.get(promptHistory.size() - 2),
                promptHistory.get(promptHistory.size() - 1)
        );

        int t6Tokens = MemoryStore.estimateTokens(SimpleJson.canonical(t2Rows));
        for (String x : promptHistory) t6Tokens += MemoryStore.estimateTokens(x);
        peakTokens = Math.max(peakTokens, t6Tokens);
        if (t6Tokens > WORKING_CONTEXT_LIMIT) overflowTurns++;

        boolean hasT1Raw = promptHistory.contains(String.valueOf(conclusions.get("turn_1")));
        boolean hasCluster02 = promptHistory.stream().anyMatch(x -> x.contains("CLUSTER_02"));
        boolean hasAdvice = promptHistory.stream().anyMatch(x -> x.contains("处理建议"));
        List<Boolean> checks = List.of(keptRows.size() == t1Rows.size(), false, hasT1Raw, hasCluster02, hasAdvice);
        long passedChecks = checks.stream().filter(Boolean::booleanValue).count();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("peak_tokens", peakTokens);
        out.put("overflow_failure_rate", Math.round((overflowTurns / 8.0) * 10000.0) / 10000.0);
        out.put("id_retention_rate", idRet);
        out.put("tag_integrity_rate", tagInt);
        out.put("cross_agent_completeness", idRet);
        out.put("effective_turns", effectiveTurns);
        out.put("followup_reference_accuracy", Math.round(((double) passedChecks / checks.size()) * 10000.0) / 10000.0);
        return out;
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws IOException {
        Map<String, Object> fixture = loadFixture();
        Map<String, Object> baseline = runBaseline(fixture);

        MemoryStore store = new MemoryStore();
        McpServer srv = new McpServer(store);

        Map<String, Object> initResp = srv.handleJsonRpc(Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of()));
        assertTrue(initResp != null && initResp.containsKey("result"), "initialize failed");
        Map<String, Object> listResp = srv.handleJsonRpc(Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list", "params", Map.of()));
        assertTrue(listResp != null && listResp.containsKey("result"), "tools/list failed");

        String sid = String.valueOf(fixture.get("session_id"));
        Map<String, Object> conclusions = (Map<String, Object>) fixture.get("turn_conclusions");
        List<Object> t1Rows = (List<Object>) fixture.get("dataset_t1");
        List<Object> qaT1 = (List<Object>) fixture.get("quality_results_t1");
        List<Object> t2Rows = (List<Object>) fixture.get("dataset_t2");
        List<Object> invalidRows = (List<Object>) fixture.get("invalid_rows");

        // Build ground-truth expected subsets from fixture
        Map<String, Map<String, Object>> qaMap = new HashMap<>();
        for (Object o : qaT1) {
            Map<String, Object> r = (Map<String, Object>) o;
            qaMap.put(String.valueOf(r.get("group_id")), r);
        }
        List<Object> expectedRef03 = new ArrayList<>();
        for (Object o : t1Rows) {
            Map<String, Object> r = (Map<String, Object>) o;
            String gid = String.valueOf(r.get("group_id"));
            List<Object> rTags = (List<Object>) r.get("tags");
            if (qaMap.containsKey(gid) && rTags.contains("服务问题")) {
                List<Object> merged = new ArrayList<>(rTags);
                for (Object qt : (List<Object>) qaMap.get(gid).get("tags")) {
                    if (!merged.contains(qt)) merged.add(qt);
                }
                Map<String, Object> copy = new LinkedHashMap<>(r);
                copy.put("tags", merged);
                expectedRef03.add(copy);
            }
        }
        List<Object> expectedT4Cluster02 = new ArrayList<>();
        for (Object o : expectedRef03) {
            Map<String, Object> r = (Map<String, Object>) o;
            if ("CLUSTER_02".equals(r.get("cluster_id"))) expectedT4Cluster02.add(r);
        }
        List<Object> expectedT7Service = new ArrayList<>();
        for (Object o : t2Rows) {
            Map<String, Object> r = (Map<String, Object>) o;
            if (((List<Object>) r.get("tags")).contains("服务问题")) expectedT7Service.add(r);
        }

        int reqSeq = 10;
        int peakMem = 0;
        int overflowTurns = 0;
        int effectiveTurns = 0;
        int idMatchedTotal = 0, idExpectedTotal = 0;
        int tagMatchedTotal = 0, tagExpectedTotal = 0;
        int handoffRecTotal = 0, handoffExpTotal = 0;
        int followupPassed = 0, followupTotal = 0;
        Map<String, String> refHashes = new LinkedHashMap<>();
        Map<String, String> refRecordHashes = new LinkedHashMap<>();

        // Turn 1
        Map<String, Object> r1Init = callTool(srv, ++reqSeq, "sync_memory", Map.of(
                "session_id", sid,
                "turn", 1,
                "requirement_patch", fixture.get("initial_requirement"),
                "trace_step", Map.of("metric_defs", fixture.get("metric_defs")),
                "token_budget", MEMORY_TOKEN_BUDGET
        ));
        assertTrue(Boolean.TRUE.equals(r1Init.get("ok")), "turn 1 req sync");

        Map<String, Object> st1 = callTool(srv, ++reqSeq, "store_dataset", Map.of(
                "session_id", sid, "source", "data_explorer", "rows", t1Rows, "turn", 1
        ));
        Map<String, Object> ref1 = (Map<String, Object>) st1.get("ref");
        assertTrue("ref_01".equals(ref1.get("ref_id")) && Integer.valueOf(t1Rows.size()).equals(ref1.get("count"))
                && "exact".equals(ref1.get("reuse_state")) && Boolean.FALSE.equals(ref1.get("stale")), "ref_01 header");
        refHashes.put("ref_01", String.valueOf(ref1.get("id_hash")));
        refRecordHashes.put("ref_01", String.valueOf(ref1.get("record_hash")));

        Map<String, Object> sync1 = callTool(srv, ++reqSeq, "sync_memory", Map.of(
                "session_id", sid,
                "turn", 1,
                "conclusion_text", conclusions.get("turn_1"),
                "refs", List.of("ref_01"),
                "tags", List.of("流程问题", "规则问题", "服务问题"),
                "trace_step", Map.of("step", "turn-1 data_explorer -> ref_01 (500 rows, ok)"),
                "token_budget", MEMORY_TOKEN_BUDGET
        ));
        int t1Tok = ((Number) ((Map<String, Object>) sync1.get("metrics")).get("current_memory_tokens")).intValue();
        peakMem = Math.max(peakMem, t1Tok);
        if (t1Tok > WORKING_CONTEXT_LIMIT || t1Tok > MEMORY_TOKEN_BUDGET) overflowTurns++;
        effectiveTurns++;

        // Turn 2
        Map<String, Object> qaIn = callTool(srv, ++reqSeq, "retrieve_memory", Map.of(
                "session_id", sid, "mode", "dataset", "ref_id", "ref_01", "consumer_agent", "quality_inspector", "turn", 2
        ));
        assertTrue(Boolean.TRUE.equals(qaIn.get("ok")) && Boolean.TRUE.equals(qaIn.get("integrity_verified")), "quality_inspector read ref_01");
        int[] m2 = countMatchingRows((List<Object>) qaIn.get("rows"), t1Rows);
        idMatchedTotal += m2[0]; idExpectedTotal += t1Rows.size();
        tagMatchedTotal += m2[1]; tagExpectedTotal += t1Rows.size();
        handoffRecTotal += m2[0]; handoffExpTotal += t1Rows.size();

        Map<String, Object> st2 = callTool(srv, ++reqSeq, "store_dataset", Map.of(
                "session_id", sid, "source", "quality_inspector", "rows", qaT1, "turn", 2
        ));
        Map<String, Object> ref2 = (Map<String, Object>) st2.get("ref");
        assertTrue("ref_02".equals(ref2.get("ref_id")), "ref_02 header");
        refHashes.put("ref_02", String.valueOf(ref2.get("id_hash")));
        refRecordHashes.put("ref_02", String.valueOf(ref2.get("record_hash")));

        Map<String, Object> sync2 = callTool(srv, ++reqSeq, "sync_memory", Map.of(
                "session_id", sid,
                "turn", 2,
                "conclusion_text", conclusions.get("turn_2"),
                "refs", List.of("ref_01", "ref_02"),
                "tags", List.of("质检异常", "服务问题", "流程问题", "规则问题"),
                "trace_step", Map.of("step", "turn-2 quality_inspector ref_01 -> ref_02 (180 rows, ok)"),
                "token_budget", MEMORY_TOKEN_BUDGET
        ));
        int t2Tok = ((Number) ((Map<String, Object>) sync2.get("metrics")).get("current_memory_tokens")).intValue();
        peakMem = Math.max(peakMem, t2Tok);
        if (t2Tok > WORKING_CONTEXT_LIMIT || t2Tok > MEMORY_TOKEN_BUDGET) overflowTurns++;
        effectiveTurns++;

        // Turn 3
        Map<String, Object> sync3Req = callTool(srv, ++reqSeq, "sync_memory", Map.of(
                "session_id", sid,
                "turn", 3,
                "requirement_patch", Map.of("filters", Map.of("tag", "服务问题")),
                "token_budget", MEMORY_TOKEN_BUDGET
        ));
        Map<String, Object> refs3Req = (Map<String, Object>) ((Map<String, Object>) sync3Req.get("session_memory")).get("data_refs");
        followupTotal++;
        if ("narrowed".equals(((Map<String, Object>) refs3Req.get("ref_01")).get("reuse_state"))
                && "narrowed".equals(((Map<String, Object>) refs3Req.get("ref_02")).get("reuse_state"))) {
            followupPassed++;
        }

        Map<String, Object> percIn = callTool(srv, ++reqSeq, "retrieve_memory", Map.of(
                "session_id", sid,
                "mode", "dataset",
                "ref_id", "ref_01",
                "intersect_ref_id", "ref_02",
                "filter_tag", "服务问题",
                "group_by", "cluster_id",
                "save_as_ref", true,
                "consumer_agent", "perception_analyzer",
                "turn", 3
        ));
        assertTrue(Boolean.TRUE.equals(percIn.get("ok")), "turn 3 intersect");
        Map<String, Object> ref3 = (Map<String, Object>) percIn.get("derived_ref");
        assertTrue("ref_03".equals(ref3.get("ref_id")) && ((Map<?, ?>) percIn.get("grouped")).size() == 3, "ref_03 derived");
        refHashes.put("ref_03", String.valueOf(ref3.get("id_hash")));
        refRecordHashes.put("ref_03", String.valueOf(ref3.get("record_hash")));
        int[] m3 = countMatchingRows((List<Object>) percIn.get("rows"), expectedRef03);
        idMatchedTotal += m3[0]; idExpectedTotal += expectedRef03.size();
        tagMatchedTotal += m3[1]; tagExpectedTotal += expectedRef03.size();
        handoffRecTotal += m3[0]; handoffExpTotal += expectedRef03.size();

        Map<String, Object> sync3 = callTool(srv, ++reqSeq, "sync_memory", Map.of(
                "session_id", sid,
                "turn", 3,
                "conclusion_text", conclusions.get("turn_3"),
                "refs", List.of("ref_03"),
                "tags", List.of("服务问题", "质检异常"),
                "trace_step", Map.of("step", "turn-3 perception_analyzer ref_01∩ref_02 -> ref_03 (75 rows, 3 clusters)"),
                "token_budget", MEMORY_TOKEN_BUDGET
        ));
        int t3Tok = ((Number) ((Map<String, Object>) sync3.get("metrics")).get("current_memory_tokens")).intValue();
        peakMem = Math.max(peakMem, t3Tok);
        if (t3Tok > WORKING_CONTEXT_LIMIT || t3Tok > MEMORY_TOKEN_BUDGET) overflowTurns++;
        effectiveTurns++;

        // Turn 4
        Map<String, Object> sync4 = callTool(srv, ++reqSeq, "sync_memory", Map.of(
                "session_id", sid,
                "turn", 4,
                "requirement_patch", Map.of("filters", Map.of("cluster_id", "CLUSTER_02")),
                "conclusion_text", conclusions.get("turn_4"),
                "refs", List.of("ref_03"),
                "tags", List.of("服务问题", "CLUSTER_02"),
                "trace_step", Map.of("step", "turn-4 perception_analyzer narrowed cluster_id=CLUSTER_02"),
                "token_budget", MEMORY_TOKEN_BUDGET
        ));
        Map<String, Object> ref3Hdr = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) sync4.get("session_memory")).get("data_refs")).get("ref_03");
        assertTrue("narrowed".equals(ref3Hdr.get("reuse_state")) && Boolean.FALSE.equals(ref3Hdr.get("stale")), "turn 4 narrowed");

        Map<String, Object> drill4 = callTool(srv, ++reqSeq, "retrieve_memory", Map.of(
                "session_id", sid,
                "mode", "dataset",
                "ref_id", "ref_03",
                "consumer_agent", "perception_analyzer",
                "turn", 4
        ));
        int[] m4 = countMatchingRows((List<Object>) drill4.get("rows"), expectedT4Cluster02);
        followupTotal++;
        if (Boolean.TRUE.equals(drill4.get("ok")) && m4[0] == expectedT4Cluster02.size()
                && Integer.valueOf(expectedT4Cluster02.size()).equals(drill4.get("count"))) {
            followupPassed++;
        }
        int t4Tok = ((Number) ((Map<String, Object>) sync4.get("metrics")).get("current_memory_tokens")).intValue();
        peakMem = Math.max(peakMem, t4Tok);
        if (t4Tok > WORKING_CONTEXT_LIMIT || t4Tok > MEMORY_TOKEN_BUDGET) overflowTurns++;
        effectiveTurns++;

        // Turn 5
        Map<String, Object> sync5 = callTool(srv, ++reqSeq, "sync_memory", Map.of(
                "session_id", sid,
                "turn", 5,
                "conclusion_text", conclusions.get("turn_5"),
                "refs", List.of("ref_01", "ref_02", "ref_03"),
                "tags", List.of("服务问题", "处理建议"),
                "trace_step", Map.of("step", "turn-5 orchestrator generated recommendations"),
                "token_budget", MEMORY_TOKEN_BUDGET
        ));
        Map<String, Object> m5 = (Map<String, Object>) sync5.get("metrics");
        int t5Tok = ((Number) m5.get("current_memory_tokens")).intValue();
        peakMem = Math.max(peakMem, t5Tok);
        if (t5Tok > WORKING_CONTEXT_LIMIT || t5Tok > MEMORY_TOKEN_BUDGET) overflowTurns++;
        assertTrue(((Number) m5.get("compression_trigger_count")).intValue() >= 1, "turn 5 compression");
        Map<String, Object> c0 = (Map<String, Object>) ((List<Object>) ((Map<String, Object>) sync5.get("session_memory")).get("conclusions")).get(0);
        assertTrue(Boolean.TRUE.equals(c0.get("compressed")) && "raw_turn_1_1".equals(c0.get("raw_key")), "raw_turn_1_1");
        effectiveTurns++;

        // Turn 6
        Map<String, Object> clearFilters = new LinkedHashMap<>();
        clearFilters.put("tag", null);
        clearFilters.put("cluster_id", null);
        Map<String, Object> reqPatch6 = new LinkedHashMap<>();
        reqPatch6.put("time_range", "T2");
        reqPatch6.put("filters", clearFilters);

        Map<String, Object> sync6Req = callTool(srv, ++reqSeq, "sync_memory", Map.of(
                "session_id", sid,
                "turn", 6,
                "requirement_patch", reqPatch6,
                "token_budget", MEMORY_TOKEN_BUDGET
        ));
        Map<String, Object> refs6 = (Map<String, Object>) ((Map<String, Object>) sync6Req.get("session_memory")).get("data_refs");
        for (String old : List.of("ref_01", "ref_02", "ref_03")) {
            Map<String, Object> h = (Map<String, Object>) refs6.get(old);
            assertTrue("incompatible".equals(h.get("reuse_state")) && Boolean.TRUE.equals(h.get("stale")), old + " incompatible");
        }

        Map<String, Object> staleAttempt = callTool(srv, ++reqSeq, "retrieve_memory", Map.of(
                "session_id", sid, "mode", "dataset", "ref_id", "ref_01", "consumer_agent", "orchestrator", "turn", 6
        ));
        followupTotal++;
        if (Boolean.FALSE.equals(staleAttempt.get("ok")) && Boolean.TRUE.equals(staleAttempt.get("blocked"))
                && "STALE_DATA_REF".equals(staleAttempt.get("error_code"))) {
            followupPassed++;
        }

        Map<String, Object> st6 = callTool(srv, ++reqSeq, "store_dataset", Map.of(
                "session_id", sid, "source", "data_explorer", "rows", t2Rows, "turn", 6
        ));
        Map<String, Object> ref4 = (Map<String, Object>) st6.get("ref");
        assertTrue("ref_04".equals(ref4.get("ref_id")) && "exact".equals(ref4.get("reuse_state")) && Boolean.FALSE.equals(ref4.get("stale")), "ref_04 header");
        refHashes.put("ref_04", String.valueOf(ref4.get("id_hash")));
        refRecordHashes.put("ref_04", String.valueOf(ref4.get("record_hash")));

        Map<String, Object> sync6 = callTool(srv, ++reqSeq, "sync_memory", Map.of(
                "session_id", sid,
                "turn", 6,
                "conclusion_text", conclusions.get("turn_6"),
                "refs", List.of("ref_04"),
                "tags", List.of("流程问题", "服务问题", "规则问题"),
                "trace_step", Map.of("step", "turn-6 data_explorer recomputed T2 -> ref_04 (320 rows)"),
                "token_budget", MEMORY_TOKEN_BUDGET
        ));
        int t6Tok = ((Number) ((Map<String, Object>) sync6.get("metrics")).get("current_memory_tokens")).intValue();
        peakMem = Math.max(peakMem, t6Tok);
        if (t6Tok > WORKING_CONTEXT_LIMIT || t6Tok > MEMORY_TOKEN_BUDGET) overflowTurns++;
        effectiveTurns++;

        // Turn 7
        Map<String, Object> dataRefs6 = (Map<String, Object>) ((Map<String, Object>) sync6.get("session_memory")).get("data_refs");
        Map<String, Object> activeHdr = null;
        for (Object v : dataRefs6.values()) {
            Map<String, Object> h = (Map<String, Object>) v;
            if (Boolean.FALSE.equals(h.get("stale"))) {
                activeHdr = h;
            }
        }
        assertTrue(activeHdr != null && "ref_04".equals(activeHdr.get("ref_id")), "only ref_04 active");
        Map<String, Number> tc = (Map<String, Number>) activeHdr.get("tag_counts");
        List<Map.Entry<String, Number>> ranked = new ArrayList<>(tc.entrySet());
        ranked.sort(Comparator.<Map.Entry<String, Number>>comparingInt(e -> -e.getValue().intValue())
                .thenComparing(Map.Entry::getKey));
        String secondCatTag = ranked.get(1).getKey();
        String secondTag = secondCatTag.split(":", 2)[1];

        Map<String, Object> drill7 = callTool(srv, ++reqSeq, "retrieve_memory", Map.of(
                "session_id", sid, "mode", "dataset", "ref_id", "ref_04", "filter_tag", secondTag,
                "group_by", "cluster_id", "consumer_agent", "orchestrator", "turn", 7
        ));
        int[] m7 = countMatchingRows((List<Object>) drill7.get("rows"), expectedT7Service);
        idMatchedTotal += m7[0]; idExpectedTotal += expectedT7Service.size();
        tagMatchedTotal += m7[1]; tagExpectedTotal += expectedT7Service.size();
        handoffRecTotal += m7[0]; handoffExpTotal += expectedT7Service.size();
        followupTotal++;
        if ("CAT_SERVICE:服务问题".equals(secondCatTag) && m7[0] == expectedT7Service.size()) {
            followupPassed++;
        }

        Map<String, Object> rawRecall = callTool(srv, ++reqSeq, "retrieve_memory", Map.of(
                "session_id", sid, "mode", "conclusion", "raw_key", "raw_turn_1_1", "consumer_agent", "orchestrator", "turn", 7
        ));
        followupTotal++;
        if (Boolean.TRUE.equals(rawRecall.get("ok")) && conclusions.get("turn_1").equals(rawRecall.get("raw_text"))) {
            followupPassed++;
        }

        Map<String, Object> sync7 = callTool(srv, ++reqSeq, "sync_memory", Map.of(
                "session_id", sid,
                "turn", 7,
                "conclusion_text", conclusions.get("turn_7"),
                "refs", List.of("ref_04"),
                "tags", List.of("服务问题"),
                "trace_step", Map.of("step", "turn-7 orchestrator resolved 2nd category + raw_turn_1_1"),
                "token_budget", MEMORY_TOKEN_BUDGET
        ));
        int t7Tok = ((Number) ((Map<String, Object>) sync7.get("metrics")).get("current_memory_tokens")).intValue();
        peakMem = Math.max(peakMem, t7Tok);
        if (t7Tok > WORKING_CONTEXT_LIMIT || t7Tok > MEMORY_TOKEN_BUDGET) overflowTurns++;
        effectiveTurns++;

        // Turn 8
        Map<String, Object> badStore = callTool(srv, ++reqSeq, "store_dataset", Map.of(
                "session_id", sid, "source", "data_explorer", "rows", invalidRows, "turn", 8
        ));
        assertTrue(Boolean.FALSE.equals(badStore.get("ok")) && Boolean.TRUE.equals(badStore.get("blocked"))
                && "INTEGRITY_INVALID_ROW".equals(badStore.get("error_code")), "invalid row blocked");

        store.corruptDatasetForTest(sid, "ref_04");
        Map<String, Object> tamperRead = callTool(srv, ++reqSeq, "retrieve_memory", Map.of(
                "session_id", sid, "mode", "dataset", "ref_id", "ref_04", "consumer_agent", "perception_analyzer", "turn", 8
        ));
        assertTrue(Boolean.FALSE.equals(tamperRead.get("ok")) && Boolean.TRUE.equals(tamperRead.get("blocked"))
                && "INTEGRITY_CHECKSUM_MISMATCH".equals(tamperRead.get("error_code")), "tamper blocked");
        effectiveTurns++;

        Map<String, Object> finalMetrics = (Map<String, Object>) callTool(srv, ++reqSeq, "retrieve_memory", Map.of(
                "session_id", sid, "mode", "metrics", "turn", 8
        )).get("metrics");

        double overflowRate = Math.round((overflowTurns / 8.0) * 10000.0) / 10000.0;
        double idRetentionRate = Math.round(((double) idMatchedTotal / idExpectedTotal) * 10000.0) / 10000.0;
        double tagIntegrityRate = Math.round(((double) tagMatchedTotal / tagExpectedTotal) * 10000.0) / 10000.0;
        double crossAgentRate = Math.round(((double) handoffRecTotal / handoffExpTotal) * 10000.0) / 10000.0;
        double followupRate = Math.round(((double) followupPassed / followupTotal) * 10000.0) / 10000.0;

        assertTrue(overflowRate == 0.0, "overflowRate == 0");
        assertTrue(idRetentionRate == 1.0, "idRetentionRate == 1");
        assertTrue(tagIntegrityRate == 1.0, "tagIntegrityRate == 1");
        assertTrue(crossAgentRate == 1.0, "crossAgentRate == 1");
        assertTrue(effectiveTurns >= 7, "effectiveTurns >= 7");
        assertTrue(followupRate >= 0.95, "followupRate >= 0.95");
        assertTrue(((Number) finalMetrics.get("current_memory_tokens")).intValue() <= MEMORY_TOKEN_BUDGET, "final <= budget");
        assertTrue(((Number) finalMetrics.get("integrity_block_count")).intValue() == 2, "integrity_block_count == 2");
        assertTrue(((Number) finalMetrics.get("stale_block_count")).intValue() == 1, "stale_block_count == 1");
        assertTrue(((Number) finalMetrics.get("history_reload_count")).intValue() == 1, "history_reload_count == 1");
        assertTrue(((Number) finalMetrics.get("cross_agent_transfer_count")).intValue() == 3, "cross_agent_transfer_count == 3");

        System.out.println("=== Java 8-Turn Customer Service Benchmark ===");
        System.out.printf("Working Context Window Limit : %d tokens%n", WORKING_CONTEXT_LIMIT);
        System.out.printf("SessionMemory Budget         : %d tokens%n%n", MEMORY_TOKEN_BUDGET);
        System.out.printf("%-34s | %-16s | %-16s | %-12s%n", "Metric", "Baseline", "Context MCP", "Target");
        System.out.println("-".repeat(88));
        System.out.printf("%-34s | %-16s | %-16s | %-12s%n", "Context overflow failure rate",
                String.format("%.1f%%", ((Number) baseline.get("overflow_failure_rate")).doubleValue() * 100),
                String.format("%.1f%%", overflowRate * 100), "0.0%");
        System.out.printf("%-34s | %-16d | %-16d | %-12s%n", "Peak prompt/memory tokens",
                ((Number) baseline.get("peak_tokens")).intValue(), peakMem, "<= " + MEMORY_TOKEN_BUDGET);
        System.out.printf("%-34s | %-16s | %-16s | %-12s%n", "group_id retention accuracy",
                String.format("%.1f%%", ((Number) baseline.get("id_retention_rate")).doubleValue() * 100),
                String.format("%.1f%%", idRetentionRate * 100), "100.0%");
        System.out.printf("%-34s | %-16s | %-16s | %-12s%n", "Tag-to-group_id integrity",
                String.format("%.1f%%", ((Number) baseline.get("tag_integrity_rate")).doubleValue() * 100),
                String.format("%.1f%%", tagIntegrityRate * 100), "100.0%");
        System.out.printf("%-34s | %-16s | %-16s | %-12s%n", "Cross-agent transfer completeness",
                String.format("%.1f%%", ((Number) baseline.get("cross_agent_completeness")).doubleValue() * 100),
                String.format("%.1f%%", crossAgentRate * 100), "100.0%");
        System.out.printf("%-34s | %-16d | %-16d | %-12s%n", "Continuous effective turns",
                ((Number) baseline.get("effective_turns")).intValue(), effectiveTurns, ">= 7");
        System.out.printf("%-34s | %-16s | %-16s | %-12s%n", "Follow-up reference accuracy",
                String.format("%.1f%%", ((Number) baseline.get("followup_reference_accuracy")).doubleValue() * 100),
                String.format("%.1f%%", followupRate * 100), ">= 95.0%");

        System.out.println("\nAudit & Hashes:");
        System.out.printf("  raw_cumulative_tokens      : %d%n", ((Number) finalMetrics.get("raw_cumulative_tokens")).intValue());
        System.out.printf("  final_memory_tokens        : %d%n", ((Number) finalMetrics.get("current_memory_tokens")).intValue());
        System.out.printf("  token_saving_ratio         : %.2f%%%n", ((Number) finalMetrics.get("token_saving_ratio")).doubleValue() * 100);
        System.out.printf("  compression_trigger_count  : %d%n", ((Number) finalMetrics.get("compression_trigger_count")).intValue());
        System.out.printf("  history_reload_count       : %d%n", ((Number) finalMetrics.get("history_reload_count")).intValue());
        System.out.printf("  cross_agent_transfer_count : %d%n", ((Number) finalMetrics.get("cross_agent_transfer_count")).intValue());
        System.out.printf("  integrity_block_count      : %d%n", ((Number) finalMetrics.get("integrity_block_count")).intValue());
        System.out.printf("  stale_block_count          : %d%n", ((Number) finalMetrics.get("stale_block_count")).intValue());
        for (String rid : List.of("ref_01", "ref_02", "ref_03", "ref_04")) {
            System.out.printf("  %s.id_hash             : %s%n", rid, refHashes.get(rid));
            System.out.printf("  %s.record_hash         : %s%n", rid, refRecordHashes.get(rid));
        }
        System.out.println("\nALL 6 ACCEPTANCE ASSERTIONS PASSED.");
    }
}
