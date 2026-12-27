package com.agentcontext;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Self-contained unit and stdio transport regression test runner for Java Context Memory MCP.
 */
public final class MemoryStoreTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Test failed: " + msg);
        }
    }

    @SuppressWarnings("unchecked")
    private static void testIdHashAndUnicodeCodePoints() throws Exception {
        Map<String, Object> fixture = BenchmarkMain.loadFixture();
        List<Object> w51 = (List<Object>) fixture.get("dataset_w51");
        List<String> ids = new ArrayList<>(w51.size());
        for (Object item : w51) {
            Map<String, Object> row = (Map<String, Object>) item;
            ids.add(String.valueOf(row.get("group_id")));
        }
        check("c6648871c90c081b".equals(MemoryStore.computeIdHash(ids)), "id_hash matches fixture");

        // Supplementary plane code point U+1F600 counts as 1 non-CJK code point (not 2 UTF-16 chars)
        check(MemoryStore.estimateTokens("\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00") == 1, "supplementary code points == 1 token");
        // UTF-8 order puts U+E000 before U+10000 (UTF-16 order would invert surrogate pairs)
        check(MemoryStore.UTF8_ORDER.compare("\uE000", "\uD800\uDC00") < 0, "UTF-8 order U+E000 < U+10000");
        passed++;
        System.out.println("PASS: testIdHashAndUnicodeCodePoints");
    }

    private static void testReuseStateTristateAndEdgeCases() {
        Map<String, Object> snap = Map.of("time_range", "2026-W51", "region", "east", "exclude_test", true);
        var exact = MemoryStore.computeReuseState(snap, "2026-W51", Map.of("region", "east", "exclude_test", true));
        check("exact".equals(exact.reuseState()) && !exact.stale(), "exact");

        var narrowed = MemoryStore.computeReuseState(snap, "2026-W51",
                Map.of("region", "east", "exclude_test", true, "store_id", "STORE-SH-01"));
        check("narrowed".equals(narrowed.reuseState()) && !narrowed.stale(), "narrowed");

        var boolVsInt = MemoryStore.computeReuseState(snap, "2026-W51",
                Map.of("region", "east", "exclude_test", 1));
        check("incompatible".equals(boolVsInt.reuseState()) && boolVsInt.stale(), "bool vs int");

        var listNarrow = MemoryStore.computeReuseState(snap, "2026-W51",
                Map.of("region", "east", "exclude_test", true, "store_id", List.of("S1")));
        check("incompatible".equals(listNarrow.reuseState()) && listNarrow.stale(), "list narrow incompatible");

        var noStoreDim = MemoryStore.computeReuseState(snap, "2026-W51",
                Map.of("region", "east", "exclude_test", true, "store_id", "S1"), Set.of("category_code", "tag"));
        check("incompatible".equals(noStoreDim.reuseState()) && noStoreDim.stale(), "missing store_id dim incompatible");

        passed++;
        System.out.println("PASS: testReuseStateTristateAndEdgeCases");
    }

    @SuppressWarnings("unchecked")
    private static void testDerivedRefSnapshotAndNoStaleLaundering() {
        MemoryStore store = new MemoryStore();
        String sid = "sess_derived";
        store.syncMemory(sid, 1,
                Map.of("goal", "t", "time_range", "2026-W51", "filters", Map.of("region", "east")),
                null, null, null, null, 1200);
        store.storeDataset(sid, "exp", List.of(
                new MemoryStore.DatasetRow("G1", "CAT_SERVICE", List.of("服务态度"), "S1", Map.of()),
                new MemoryStore.DatasetRow("G2", "CAT_LOGISTICS", List.of("物流延迟"), "S2", Map.of())
        ), null, 1);

        Map<String, Object> derived = store.retrieveMemory(Map.of(
                "session_id", sid, "mode", "dataset", "ref_id", "ref_01", "filter_tag", "服务态度", "save_as_ref", true, "turn", 2
        ));
        Map<String, Object> dRef = (Map<String, Object>) derived.get("derived_ref");
        Map<String, Object> snap2 = (Map<String, Object>) dRef.get("filters_snapshot");
        check("服务态度".equals(snap2.get("tag")), "derived tag snapshot");

        Map<String, Object> s2 = store.syncMemory(sid, 2,
                Map.of("filters", Map.of("tag", "物流延迟")), null, null, null, null, 1200);
        Map<String, Object> hdr2 = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) s2.get("session_memory")).get("data_refs")).get("ref_02");
        check("incompatible".equals(hdr2.get("reuse_state")) && Boolean.TRUE.equals(hdr2.get("stale")), "tag switch marks ref_02 incompatible");

        Map<String, Object> clearTag = new LinkedHashMap<>();
        clearTag.put("tag", null);
        store.syncMemory(sid, 3, Map.of("time_range", "2026-W52", "filters", clearTag), null, null, null, null, 1200);
        Map<String, Object> staleDerived = store.retrieveMemory(Map.of(
                "session_id", sid, "mode", "dataset", "ref_id", "ref_01", "allow_stale", true, "save_as_ref", true, "turn", 3
        ));
        Map<String, Object> dRef3 = (Map<String, Object>) staleDerived.get("derived_ref");
        Map<String, Object> snap3 = (Map<String, Object>) dRef3.get("filters_snapshot");
        check("2026-W51".equals(snap3.get("time_range")) && "incompatible".equals(dRef3.get("reuse_state")) && Boolean.TRUE.equals(dRef3.get("stale")),
                "stale derived ref keeps W51 and incompatible");
        passed++;
        System.out.println("PASS: testDerivedRefSnapshotAndNoStaleLaundering");
    }

    @SuppressWarnings("unchecked")
    private static void testNarrowedAutoFilterAndEmptyStoreGuard() {
        MemoryStore store = new MemoryStore();
        String sid = "sess_narrow";
        store.syncMemory(sid, 1, Map.of("time_range", "2026-W51", "filters", Map.of("region", "east")), null, null, null, null, 1200);
        store.storeDataset(sid, "exp", List.of(
                new MemoryStore.DatasetRow("G1", "CAT_SERVICE", List.of("服务态度"), "", Map.of())
        ), null, 1);
        store.storeDataset(sid, "exp", List.of(
                new MemoryStore.DatasetRow("G1", "CAT_SERVICE", List.of("服务态度"), "S1", Map.of()),
                new MemoryStore.DatasetRow("G2", "CAT_SERVICE", List.of("服务态度"), "S2", Map.of())
        ), null, 1);
        Map<String, Object> s2 = store.syncMemory(sid, 2, Map.of("filters", Map.of("store_id", "S1")), null, null, null, null, 1200);
        Map<String, Object> refs = (Map<String, Object>) ((Map<String, Object>) s2.get("session_memory")).get("data_refs");
        check("incompatible".equals(((Map<String, Object>) refs.get("ref_01")).get("reuse_state")), "empty store_id incompatible");
        check("narrowed".equals(((Map<String, Object>) refs.get("ref_02")).get("reuse_state")), "valid store_id narrowed");

        Map<String, Object> autoRead = store.retrieveMemory(Map.of("session_id", sid, "mode", "dataset", "ref_id", "ref_02", "turn", 2));
        check(Boolean.TRUE.equals(autoRead.get("ok")) && Integer.valueOf(1).equals(autoRead.get("count")), "auto-filtered to S1");

        Map<String, Object> conflict = store.retrieveMemory(Map.of("session_id", sid, "mode", "dataset", "ref_id", "ref_02", "filter_store_id", "S2", "turn", 2));
        check(Boolean.FALSE.equals(conflict.get("ok")) && "FILTER_CONFLICT".equals(conflict.get("error_code")), "conflict blocked");
        passed++;
        System.out.println("PASS: testNarrowedAutoFilterAndEmptyStoreGuard");
    }

    @SuppressWarnings("unchecked")
    private static void testSameTurnConclusionsAnd20TurnArchiving() {
        MemoryStore store = new MemoryStore();
        String sid = "sess_same";
        String a = "第一条同轮结论：物流延迟 230 条。" + "详情。".repeat(40);
        String b = "第二条同轮结论：服务态度 120 条。" + "根因。".repeat(40);
        store.syncMemory(sid, 1, null, a, List.of("ref_01"), List.of("T1"), null, 200);
        store.syncMemory(sid, 1, null, b, List.of("ref_01"), List.of("T2"), null, 200);
        check(a.equals(store.retrieveMemory(Map.of("session_id", sid, "mode", "conclusion", "raw_key", "raw_turn_1_1")).get("raw_text")), "raw_turn_1_1 intact");
        check(b.equals(store.retrieveMemory(Map.of("session_id", sid, "mode", "conclusion", "raw_key", "raw_turn_1_2")).get("raw_text")), "raw_turn_1_2 intact");

        String sid2 = "sess_20";
        for (int t = 1; t <= 20; t++) {
            String txt = String.format("第 %d 轮结论：核心指标波动 %d，关键词 KEYWORD_T%02d。", t, t * 10, t) + "详细归因分析正文内容。".repeat(20);
            Map<String, Object> res = store.syncMemory(sid2, t, null, txt, List.of("ref_01"), List.of(String.format("TAG_%02d", t)), null, 1200);
            int tok = ((Number) ((Map<String, Object>) res.get("metrics")).get("current_memory_tokens")).intValue();
            check(tok <= 1200, "turn " + t + " within budget");
        }
        Map<String, Object> mem = store.buildSessionMemory(sid2);
        check(((Number) mem.get("archived_conclusion_count")).intValue() >= 12, "archived conclusions >= 12");
        List<Object> kwMatches = (List<Object>) store.retrieveMemory(Map.of("session_id", sid2, "mode", "conclusion", "keyword", "KEYWORD_T01")).get("matches");
        check(kwMatches.size() == 1 && Boolean.TRUE.equals(((Map<String, Object>) kwMatches.get(0)).get("archived")), "archived keyword match");
        List<Object> turnMatches = (List<Object>) store.retrieveMemory(Map.of("session_id", sid2, "mode", "conclusion", "filter_turn", 1)).get("matches");
        check(turnMatches.size() == 1, "archived filter_turn match");
        passed++;
        System.out.println("PASS: testSameTurnConclusionsAnd20TurnArchiving");
    }

    @SuppressWarnings("unchecked")
    private static void testMaxActiveRefsArchiving() {
        MemoryStore store = new MemoryStore(null, 6);
        String sid = "sess_cap";
        store.syncMemory(sid, 1,
                Map.of("goal", "cap test", "time_range", "2026-W51", "filters", Map.of("region", "east")),
                null, null, null, null, 1200);
        for (int i = 1; i <= 8; i++) {
            Map<String, Object> res = store.storeDataset(sid, "data_explorer_agent", List.of(
                    new MemoryStore.DatasetRow(String.format("GRP-CAP-%03d", i), "CAT_SERVICE",
                            List.of("服务态度"), "STORE-SH-01", Map.of("response_sec", 50))
            ), null, i);
            check(Boolean.TRUE.equals(res.get("ok")), "store ref " + i);
        }
        Map<String, Object> mem = store.buildSessionMemory(sid);
        Map<String, Object> active = (Map<String, Object>) mem.get("data_refs");
        check(active.size() == 6 && Integer.valueOf(2).equals(mem.get("archived_ref_count")), "6 active / 2 archived");
        Map<String, Object> read = store.retrieveMemory(Map.of("session_id", sid, "mode", "dataset", "ref_id", "ref_01", "consumer_agent", "qa_agent"));
        check(Boolean.TRUE.equals(read.get("ok")) && Integer.valueOf(1).equals(read.get("count")), "archived ref retrievable");
        passed++;
        System.out.println("PASS: testMaxActiveRefsArchiving");
    }

    private static void testIntegrityBlockingAndGroupByValidation() {
        MemoryStore store = new MemoryStore();
        String sid = "sess_err";
        Map<String, Object> bad = store.storeDataset(sid, "data_explorer_agent", List.of(
                new MemoryStore.DatasetRow("", "CAT_SERVICE", List.of("服务态度"), "S1", Map.of())
        ), null, 1);
        check(Boolean.FALSE.equals(bad.get("ok")) && Boolean.TRUE.equals(bad.get("blocked"))
                && "INTEGRITY_INVALID_ROW".equals(bad.get("error_code")), "invalid row blocked");

        store.storeDataset(sid, "data_explorer_agent", List.of(
                new MemoryStore.DatasetRow("GRP-1", "CAT_SERVICE", List.of("服务态度"), "S1", Map.of()),
                new MemoryStore.DatasetRow("GRP-2", "CAT_SERVICE", List.of("服务态度"), "S1", Map.of())
        ), null, 1);
        store.corruptRowTagForTest(sid, "ref_01");
        Map<String, Object> tampered = store.retrieveMemory(Map.of("session_id", sid, "mode", "dataset", "ref_id", "ref_01"));
        check(Boolean.FALSE.equals(tampered.get("ok")) && Boolean.TRUE.equals(tampered.get("blocked"))
                && "INTEGRITY_CHECKSUM_MISMATCH".equals(tampered.get("error_code")), "tag tamper blocked");

        store.storeDataset(sid, "data_explorer_agent", List.of(
                new MemoryStore.DatasetRow("GRP-3", "CAT_SERVICE", List.of("服务态度"), "S1", Map.of())
        ), null, 1);
        Map<String, Object> badGb = store.retrieveMemory(Map.of("session_id", sid, "mode", "dataset", "ref_id", "ref_02", "group_by", "unknown_col"));
        check(Boolean.FALSE.equals(badGb.get("ok")) && "INVALID_GROUP_BY".equals(badGb.get("error_code")), "INVALID_GROUP_BY");
        passed++;
        System.out.println("PASS: testIntegrityBlockingAndGroupByValidation");
    }

    @SuppressWarnings("unchecked")
    private static void testStdioJsonRpcComplianceAndSchema() throws Exception {
        McpServer srv = new McpServer(new MemoryStore());
        String input = String.join("\n",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":99}}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\",\"params\":{}}",
                "[]",
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"sync_memory\",\"arguments\":{\"session_id\":\"s1\",\"turn\":\"turn_one\"}}}",
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"store_dataset\",\"arguments\":{\"session_id\":\"\",\"source\":\"exp\",\"rows\":[]}}}"
        ) + "\n";
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        srv.serveStdio(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), new PrintStream(baos, true, StandardCharsets.UTF_8));
        String[] lines = baos.toString(StandardCharsets.UTF_8).trim().split("\n");
        check(lines.length == 6, "expected 6 jsonrpc lines (2 silent notifications), got " + lines.length);

        Map<String, Object> pingResp = (Map<String, Object>) SimpleJson.parse(lines[1]);
        check(((Map<?, ?>) pingResp.get("result")).isEmpty(), "ping returns {}");

        Map<String, Object> toolsResp = (Map<String, Object>) SimpleJson.parse(lines[2]);
        List<Object> tools = (List<Object>) ((Map<String, Object>) toolsResp.get("result")).get("tools");
        Map<String, Object> retTool = (Map<String, Object>) tools.get(2);
        Map<String, Object> retProps = (Map<String, Object>) ((Map<String, Object>) retTool.get("inputSchema")).get("properties");
        check(retProps.size() == 18, "retrieve_memory schema has all 18 properties, got " + retProps.size());
        Map<String, Object> fgSchema = (Map<String, Object>) retProps.get("filter_group_ids");
        check(fgSchema.containsKey("items"), "filter_group_ids has items");

        Map<String, Object> arrResp = (Map<String, Object>) SimpleJson.parse(lines[3]);
        check(Integer.valueOf(-32600).equals(((Map<String, Object>) arrResp.get("error")).get("code")), "[] -> -32600");
        Map<String, Object> badTurnResp = (Map<String, Object>) SimpleJson.parse(lines[4]);
        check(Integer.valueOf(-32602).equals(((Map<String, Object>) badTurnResp.get("error")).get("code")), "string turn -> -32602");
        Map<String, Object> badSidResp = (Map<String, Object>) SimpleJson.parse(lines[5]);
        check(Integer.valueOf(-32602).equals(((Map<String, Object>) badSidResp.get("error")).get("code")), "empty session_id -> -32602");
        passed++;
        System.out.println("PASS: testStdioJsonRpcComplianceAndSchema");
    }

    public static void main(String[] args) throws Exception {
        testIdHashAndUnicodeCodePoints();
        testReuseStateTristateAndEdgeCases();
        testDerivedRefSnapshotAndNoStaleLaundering();
        testNarrowedAutoFilterAndEmptyStoreGuard();
        testSameTurnConclusionsAnd20TurnArchiving();
        testMaxActiveRefsArchiving();
        testIntegrityBlockingAndGroupByValidation();
        testStdioJsonRpcComplianceAndSchema();
        System.out.println("ALL " + passed + " JAVA TESTS PASSED.");
    }
}
