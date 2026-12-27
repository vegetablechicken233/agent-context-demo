package com.agentcontext;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Structured session memory store with indexed in-memory sidecar datasets,
 * tri-state condition reuse checks, active-ref & conclusion archiving, and integrity blocking.
 */
public final class MemoryStore {
    public static final int DEFAULT_TOKEN_BUDGET = 1200;
    public static final int DEFAULT_MAX_ACTIVE_REFS = 6;
    public static final int DEFAULT_MAX_ACTIVE_CONCLUSIONS = 8;
    private static final Set<String> ALLOWED_NARROW_DIMENSIONS = Set.of("cluster_id", "category_code", "tag");
    private static final Set<String> ALLOWED_GROUP_BY_FIELDS = Set.of("category_code", "cluster_id", "tag", "group_id");

    public static final Comparator<String> UTF8_ORDER = (a, b) ->
            Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));

    private final Summarizer summarizer;
    private final int defaultMaxActiveRefs;
    private final int defaultMaxActiveConclusions;
    private final Map<String, SessionState> sessions = new HashMap<>();

    public MemoryStore() {
        this(new Summarizer.DeterministicSummarizer(), DEFAULT_MAX_ACTIVE_REFS, DEFAULT_MAX_ACTIVE_CONCLUSIONS);
    }

    public MemoryStore(Summarizer summarizer, int maxActiveRefs) {
        this(summarizer, maxActiveRefs, DEFAULT_MAX_ACTIVE_CONCLUSIONS);
    }

    public MemoryStore(Summarizer summarizer, int maxActiveRefs, int maxActiveConclusions) {
        this.summarizer = (summarizer != null) ? summarizer : new Summarizer.DeterministicSummarizer();
        this.defaultMaxActiveRefs = maxActiveRefs > 0 ? maxActiveRefs : DEFAULT_MAX_ACTIVE_REFS;
        this.defaultMaxActiveConclusions = maxActiveConclusions > 0 ? maxActiveConclusions : DEFAULT_MAX_ACTIVE_CONCLUSIONS;
    }

    public static int estimateTokens(String text) {
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if ((cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0x3000 && cp <= 0x303F) || (cp >= 0xFF00 && cp <= 0xFFEF)) {
                cjk++;
            } else {
                other++;
            }
        }
        return cjk + (other + 3) / 4;
    }

    private static String sha256Prefix16(String payload) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String computeIdHash(List<String> groupIds) {
        TreeSet<String> sorted = new TreeSet<>(UTF8_ORDER);
        sorted.addAll(groupIds);
        return sha256Prefix16(String.join("\n", sorted));
    }

    public static String computeRecordHash(List<DatasetRow> rows) {
        List<DatasetRow> ordered = new ArrayList<>(rows);
        ordered.sort((a, b) -> UTF8_ORDER.compare(a.groupId, b.groupId));
        List<String> lines = new ArrayList<>(ordered.size());
        for (DatasetRow r : ordered) {
            List<String> sortedTags = new ArrayList<>(r.tags);
            sortedTags.sort(UTF8_ORDER);
            lines.add(r.groupId + "\t" + r.categoryCode + "\t" + String.join(",", sortedTags));
        }
        return sha256Prefix16(String.join("\n", lines));
    }

    public record ReuseResult(String reuseState, boolean stale) {}

    public static ReuseResult computeReuseState(
            Map<String, Object> filtersSnapshot,
            String currentTimeRange,
            Map<String, Object> currentFilters
    ) {
        return computeReuseState(filtersSnapshot, currentTimeRange, currentFilters, null);
    }

    public static ReuseResult computeReuseState(
            Map<String, Object> filtersSnapshot,
            String currentTimeRange,
            Map<String, Object> currentFilters,
            Set<String> availableDimensions
    ) {
        Set<String> dims = new HashSet<>();
        if (availableDimensions == null) {
            dims.addAll(ALLOWED_NARROW_DIMENSIONS);
        } else {
            for (String d : ALLOWED_NARROW_DIMENSIONS) {
                if (availableDimensions.contains(d)) dims.add(d);
            }
        }

        Map<String, Object> current = new LinkedHashMap<>();
        current.put("time_range", currentTimeRange == null ? "" : currentTimeRange);
        if (currentFilters != null) {
            current.putAll(currentFilters);
        }

        if (!SimpleJson.canonical(filtersSnapshot.get("time_range"))
                .equals(SimpleJson.canonical(current.get("time_range")))) {
            return new ReuseResult("incompatible", true);
        }

        for (Map.Entry<String, Object> entry : filtersSnapshot.entrySet()) {
            String k = entry.getKey();
            if ("time_range".equals(k)) continue;
            if (!current.containsKey(k)
                    || !SimpleJson.canonical(current.get(k)).equals(SimpleJson.canonical(entry.getValue()))) {
                return new ReuseResult("incompatible", true);
            }
        }

        List<String> added = new ArrayList<>();
        for (String k : current.keySet()) {
            if (!"time_range".equals(k) && !filtersSnapshot.containsKey(k)) {
                added.add(k);
            }
        }
        if (added.isEmpty()) {
            return new ReuseResult("exact", false);
        }
        for (String k : added) {
            if (!dims.contains(k)) {
                return new ReuseResult("incompatible", true);
            }
            Object val = current.get(k);
            if (!(val instanceof String sv) || sv.isBlank()) {
                return new ReuseResult("incompatible", true);
            }
        }
        return new ReuseResult("narrowed", false);
    }

    public static final class DatasetRow {
        public final String groupId;
        public final String categoryCode;
        public final List<String> tags;
        public final String clusterId;
        public final Map<String, Object> metrics;

        public DatasetRow(String groupId, String categoryCode, List<String> tags, String clusterId, Map<String, Object> metrics) {
            this.groupId = groupId;
            this.categoryCode = categoryCode;
            this.tags = tags == null ? List.of() : new ArrayList<>(tags);
            this.clusterId = clusterId == null ? "" : clusterId;
            this.metrics = metrics == null ? Map.of() : new LinkedHashMap<>(metrics);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("group_id", groupId);
            m.put("category_code", categoryCode);
            m.put("tags", tags);
            m.put("cluster_id", clusterId);
            m.put("metrics", metrics);
            return m;
        }

        @SuppressWarnings("unchecked")
        public static DatasetRow fromMap(Map<String, Object> raw) {
            String gid = raw.get("group_id") instanceof String s ? s : "";
            String cat = raw.get("category_code") instanceof String s ? s : "";
            List<String> tags = new ArrayList<>();
            if (raw.get("tags") instanceof List<?> list) {
                for (Object item : list) {
                    tags.add(item instanceof String ts ? ts : "");
                }
            }
            String cid = raw.get("cluster_id") instanceof String s ? s : "";
            Map<String, Object> metrics = raw.get("metrics") instanceof Map<?, ?> mp
                    ? (Map<String, Object>) mp
                    : Map.of();
            return new DatasetRow(gid, cat, tags, cid, metrics);
        }
    }

    private static final class DataRefHeader {
        final String refId;
        final String source;
        final int count;
        final String idHash;
        final String recordHash;
        final Map<String, Integer> tagCounts;
        final List<String> sampleGroupIds;
        final Map<String, Object> filtersSnapshot;
        final Set<String> availableDimensions;
        String reuseState;
        boolean stale;

        DataRefHeader(String refId, String source, int count, String idHash, String recordHash,
                      Map<String, Integer> tagCounts, List<String> sampleGroupIds,
                      Map<String, Object> filtersSnapshot, Set<String> availableDimensions,
                      String reuseState, boolean stale) {
            this.refId = refId;
            this.source = source;
            this.count = count;
            this.idHash = idHash;
            this.recordHash = recordHash;
            this.tagCounts = new TreeMap<>(tagCounts);
            this.sampleGroupIds = new ArrayList<>(sampleGroupIds);
            this.filtersSnapshot = new TreeMap<>(filtersSnapshot);
            this.availableDimensions = new HashSet<>(availableDimensions);
            this.reuseState = reuseState;
            this.stale = stale;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ref_id", refId);
            m.put("source", source);
            m.put("count", count);
            m.put("id_hash", idHash);
            m.put("record_hash", recordHash);
            m.put("tag_counts", new TreeMap<>(tagCounts));
            m.put("sample_group_ids", new ArrayList<>(sampleGroupIds));
            m.put("filters_snapshot", new TreeMap<>(filtersSnapshot));
            m.put("reuse_state", reuseState);
            m.put("stale", stale);
            return m;
        }
    }

    private static final class ConclusionItem {
        final int turn;
        String summary;
        final List<String> refs;
        final List<String> tags;
        final String rawKey;
        boolean compressed;

        ConclusionItem(int turn, String summary, List<String> refs, List<String> tags, String rawKey, boolean compressed) {
            this.turn = turn;
            this.summary = summary;
            this.refs = refs == null ? List.of() : new ArrayList<>(refs);
            this.tags = tags == null ? List.of() : new ArrayList<>(tags);
            this.rawKey = rawKey;
            this.compressed = compressed;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("turn", turn);
            m.put("summary", summary);
            m.put("refs", new ArrayList<>(refs));
            m.put("tags", new ArrayList<>(tags));
            m.put("raw_key", rawKey);
            m.put("compressed", compressed);
            return m;
        }
    }

    private static final class SessionState {
        final String sessionId;
        String goal = "";
        String timeRange = "";
        Map<String, Object> filters = new LinkedHashMap<>();
        final Map<String, DataRefHeader> allDataRefs = new LinkedHashMap<>();
        final List<String> refOrder = new ArrayList<>();
        final Map<String, List<DatasetRow>> datasetRows = new HashMap<>();
        final List<ConclusionItem> conclusions = new ArrayList<>();
        final List<ConclusionItem> archivedConclusions = new ArrayList<>();
        final Map<String, String> metricDefs = new TreeMap<>();
        final List<String> recentSteps = new ArrayList<>();
        int foldedStepCount = 0;
        final Map<String, String> rawPayloads = new HashMap<>();
        int nextRefSeq = 1;
        int nextConclusionSeq = 1;
        final int maxActiveRefs;
        final int maxActiveConclusions;
        int rawCumulativeTokens = 0;
        int rawConclusionTokens = 0;
        int compressionTriggerCount = 0;
        int historyReloadCount = 0;
        int crossAgentTransferCount = 0;
        int integrityBlockCount = 0;
        int staleBlockCount = 0;
        final List<Map<String, Object>> auditEvents = new ArrayList<>();

        SessionState(String sessionId, int maxActiveRefs, int maxActiveConclusions) {
            this.sessionId = sessionId;
            this.maxActiveRefs = maxActiveRefs;
            this.maxActiveConclusions = maxActiveConclusions;
        }
    }

    private SessionState getOrCreateSession(String sessionId) {
        return sessions.computeIfAbsent(sessionId, sid -> new SessionState(sid, defaultMaxActiveRefs, defaultMaxActiveConclusions));
    }

    private void appendAudit(SessionState s, String event, int turn, String agent, String refId, Map<String, Object> detail) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("seq", s.auditEvents.size() + 1);
        e.put("event", event);
        e.put("turn", turn);
        e.put("agent", agent == null ? "" : agent);
        e.put("ref_id", refId == null ? "" : refId);
        e.put("detail", detail == null ? Map.of() : detail);
        s.auditEvents.add(e);
    }

    private Map<String, Object> currentSnapshot(SessionState s) {
        Map<String, Object> snap = new TreeMap<>();
        snap.put("time_range", s.timeRange);
        snap.putAll(s.filters);
        return snap;
    }

    private void refreshReuseStates(SessionState s) {
        for (DataRefHeader hdr : s.allDataRefs.values()) {
            ReuseResult rr = computeReuseState(hdr.filtersSnapshot, s.timeRange, s.filters, hdr.availableDimensions);
            hdr.reuseState = rr.reuseState();
            hdr.stale = rr.stale();
        }
    }

    private record ActiveSelection(Map<String, Object> activeMap, int archivedCount) {}

    private ActiveSelection selectActiveRefs(SessionState s) {
        int total = s.refOrder.size();
        int cap = s.maxActiveRefs;
        List<String> activeIds = new ArrayList<>();
        if (total <= cap) {
            activeIds.addAll(s.refOrder);
        } else {
            List<String> staleIds = new ArrayList<>();
            List<String> freshIds = new ArrayList<>();
            for (String rid : s.refOrder) {
                if (s.allDataRefs.get(rid).stale) {
                    staleIds.add(rid);
                } else {
                    freshIds.add(rid);
                }
            }
            int evictNeeded = total - cap;
            Set<String> evicted = new HashSet<>();
            for (int i = 0; i < staleIds.size() && evicted.size() < evictNeeded; i++) {
                evicted.add(staleIds.get(i));
            }
            for (int i = 0; i < freshIds.size() && evicted.size() < evictNeeded; i++) {
                evicted.add(freshIds.get(i));
            }
            for (String rid : s.refOrder) {
                if (!evicted.contains(rid)) {
                    activeIds.add(rid);
                }
            }
        }
        Map<String, Object> activeMap = new LinkedHashMap<>();
        for (String rid : activeIds) {
            activeMap.put(rid, s.allDataRefs.get(rid).toMap());
        }
        return new ActiveSelection(activeMap, total - activeIds.size());
    }

    public Map<String, Object> buildSessionMemory(String sessionId) {
        SessionState s = getOrCreateSession(sessionId);
        refreshReuseStates(s);
        ActiveSelection sel = selectActiveRefs(s);

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("goal", s.goal);
        req.put("time_range", s.timeRange);
        req.put("filters", new TreeMap<>(s.filters));

        List<Object> concList = new ArrayList<>();
        for (ConclusionItem c : s.conclusions) {
            concList.add(c.toMap());
        }

        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("metric_defs", new TreeMap<>(s.metricDefs));
        trace.put("recent_steps", new ArrayList<>(s.recentSteps));
        trace.put("folded_step_count", s.foldedStepCount);

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("session_id", s.sessionId);
        view.put("user_requirement", req);
        view.put("data_refs", sel.activeMap());
        view.put("archived_ref_count", sel.archivedCount());
        view.put("conclusions", concList);
        view.put("archived_conclusion_count", s.archivedConclusions.size());
        view.put("execution_trace", trace);
        return view;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildMetrics(SessionState s) {
        Map<String, Object> view = buildSessionMemory(s.sessionId);
        int currentTokens = estimateTokens(SimpleJson.canonical(view));
        int currentConcTokens = 0;
        for (ConclusionItem c : s.conclusions) {
            currentConcTokens += estimateTokens(c.summary);
        }
        int rawTotal = Math.max(s.rawCumulativeTokens, 1);
        double savingRatio = Math.round((1.0 - (double) currentTokens / rawTotal) * 10000.0) / 10000.0;
        Map<String, Object> activeRefs = (Map<String, Object>) view.get("data_refs");

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("current_memory_tokens", currentTokens);
        m.put("raw_cumulative_tokens", s.rawCumulativeTokens);
        m.put("token_saving_ratio", savingRatio);
        m.put("raw_conclusion_tokens", s.rawConclusionTokens);
        m.put("current_conclusion_tokens", currentConcTokens);
        m.put("compression_trigger_count", s.compressionTriggerCount);
        m.put("history_reload_count", s.historyReloadCount);
        m.put("cross_agent_transfer_count", s.crossAgentTransferCount);
        m.put("integrity_block_count", s.integrityBlockCount);
        m.put("stale_block_count", s.staleBlockCount);
        m.put("total_refs", s.refOrder.size());
        m.put("active_refs", activeRefs.size());
        m.put("archived_ref_count", view.get("archived_ref_count"));
        m.put("archived_conclusion_count", s.archivedConclusions.size());
        m.put("audit_events", new ArrayList<>(s.auditEvents));
        return m;
    }

    public Map<String, Object> storeDataset(
            String sessionId,
            String source,
            List<DatasetRow> rows,
            Map<String, Object> filtersSnapshot,
            int turn
    ) {
        SessionState s = getOrCreateSession(sessionId);
        if (rows == null || rows.isEmpty()) {
            s.integrityBlockCount++;
            appendAudit(s, "integrity_blocked", turn, source, "", Map.of("error_code", "INTEGRITY_INVALID_ROW", "reason", "empty rows"));
            return blockedError("INTEGRITY_INVALID_ROW", "数据集为空，拒绝入库并阻断后续全量结论生成");
        }

        Set<String> seen = new HashSet<>();
        List<DatasetRow> validated = new ArrayList<>(rows.size());
        Map<String, Integer> tagCounts = new TreeMap<>();
        boolean allHaveClusterId = true;

        for (int idx = 0; idx < rows.size(); idx++) {
            DatasetRow row = rows.get(idx);
            if (row == null || row.groupId == null || row.groupId.isBlank()) {
                s.integrityBlockCount++;
                appendAudit(s, "integrity_blocked", turn, source, "", Map.of("error_code", "INTEGRITY_INVALID_ROW", "row_index", idx, "reason", "missing group_id"));
                return blockedError("INTEGRITY_INVALID_ROW", "第 " + idx + " 行缺失唯一标识 group_id，拒绝入库并阻断后续全量结论生成");
            }
            if (!seen.add(row.groupId)) {
                s.integrityBlockCount++;
                appendAudit(s, "integrity_blocked", turn, source, "", Map.of("error_code", "INTEGRITY_INVALID_ROW", "row_index", idx, "reason", "duplicate group_id"));
                return blockedError("INTEGRITY_INVALID_ROW", "检测到重复 group_id (" + row.groupId + ")，拒绝入库并阻断分析");
            }
            if (row.categoryCode == null || row.categoryCode.isBlank()) {
                s.integrityBlockCount++;
                appendAudit(s, "integrity_blocked", turn, source, "", Map.of("error_code", "INTEGRITY_INVALID_ROW", "row_index", idx, "reason", "missing category_code"));
                return blockedError("INTEGRITY_INVALID_ROW", "第 " + idx + " 行缺失分类编码 category_code，拒绝入库并阻断分析");
            }
            boolean validTags = row.tags != null && !row.tags.isEmpty();
            if (validTags) {
                for (String t : row.tags) {
                    if (t == null || t.isBlank()) {
                        validTags = false;
                        break;
                    }
                }
            }
            if (!validTags) {
                s.integrityBlockCount++;
                appendAudit(s, "integrity_blocked", turn, source, "", Map.of("error_code", "INTEGRITY_INVALID_ROW", "row_index", idx, "reason", "missing tags"));
                return blockedError("INTEGRITY_INVALID_ROW", "第 " + idx + " 行缺失有效业务标签 tags，拒绝入库并阻断后续全量结论生成");
            }
            if (row.clusterId == null || row.clusterId.isBlank()) {
                allHaveClusterId = false;
            }
            validated.add(row);
            for (String tag : row.tags) {
                String key = row.categoryCode + ":" + tag;
                tagCounts.merge(key, 1, Integer::sum);
            }
        }

        String refId = String.format("ref_%02d", s.nextRefSeq++);
        List<DatasetRow> storedRows = new ArrayList<>(validated);
        storedRows.sort((a, b) -> UTF8_ORDER.compare(a.groupId, b.groupId));
        s.datasetRows.put(refId, storedRows);

        List<String> sortedIds = new ArrayList<>(storedRows.size());
        for (DatasetRow r : storedRows) {
            sortedIds.add(r.groupId);
        }
        String idHash = computeIdHash(sortedIds);
        String recordHash = computeRecordHash(storedRows);
        List<String> sampleIds = sortedIds.subList(0, Math.min(3, sortedIds.size()));

        Set<String> availDims = new HashSet<>(Set.of("category_code", "tag"));
        if (allHaveClusterId) {
            availDims.add("cluster_id");
        }

        Map<String, Object> snap = (filtersSnapshot != null) ? new TreeMap<>(filtersSnapshot) : currentSnapshot(s);
        ReuseResult rr = computeReuseState(snap, s.timeRange, s.filters, availDims);

        DataRefHeader header = new DataRefHeader(
                refId, source, validated.size(), idHash, recordHash, tagCounts, sampleIds, snap, availDims, rr.reuseState(), rr.stale()
        );
        s.allDataRefs.put(refId, header);
        s.refOrder.add(refId);

        List<Object> rawRowMaps = new ArrayList<>(validated.size());
        for (DatasetRow r : validated) {
            rawRowMaps.add(r.toMap());
        }
        int rawTokens = estimateTokens(SimpleJson.canonical(rawRowMaps));
        s.rawCumulativeTokens += rawTokens;
        appendAudit(s, "store_dataset", turn, source, refId, Map.of(
                "count", header.count, "id_hash", header.idHash, "record_hash", header.recordHash, "raw_tokens", rawTokens
        ));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("blocked", false);
        res.put("ref", header.toMap());
        res.put("offloaded_raw_tokens", rawTokens);
        return res;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> syncMemory(
            String sessionId,
            int turn,
            Map<String, Object> requirementPatch,
            String conclusionText,
            List<String> refs,
            List<String> tags,
            Map<String, Object> traceStep,
            int tokenBudget
    ) {
        SessionState s = getOrCreateSession(sessionId);
        int budget = tokenBudget > 0 ? tokenBudget : DEFAULT_TOKEN_BUDGET;

        if (requirementPatch != null) {
            if (requirementPatch.get("goal") instanceof String g) {
                s.goal = g;
            }
            if (requirementPatch.get("time_range") instanceof String tr) {
                s.timeRange = tr;
            }
            if (requirementPatch.get("filters") instanceof Map<?, ?> fRaw) {
                boolean replace = Boolean.TRUE.equals(requirementPatch.get("replace_filters"));
                if (replace) {
                    s.filters = new LinkedHashMap<>();
                }
                for (Map.Entry<?, ?> e : fRaw.entrySet()) {
                    String k = String.valueOf(e.getKey());
                    if (e.getValue() == null) {
                        s.filters.remove(k);
                    } else {
                        s.filters.put(k, e.getValue());
                    }
                }
            }
        }

        refreshReuseStates(s);

        if (conclusionText != null && !conclusionText.isBlank()) {
            int seq = s.nextConclusionSeq++;
            String rawKey = "raw_turn_" + turn + "_" + seq;
            s.rawPayloads.put(rawKey, conclusionText);
            int cTokens = estimateTokens(conclusionText);
            s.rawCumulativeTokens += cTokens;
            s.rawConclusionTokens += cTokens;
            s.conclusions.add(new ConclusionItem(turn, conclusionText, refs, tags, rawKey, false));
        }

        if (traceStep != null) {
            if (traceStep.get("metric_defs") instanceof Map<?, ?> md) {
                for (Map.Entry<?, ?> e : md.entrySet()) {
                    s.metricDefs.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
            if (traceStep.get("step") instanceof String step && !step.isBlank()) {
                String trimmed = step.trim();
                s.recentSteps.add(trimmed);
                s.rawCumulativeTokens += estimateTokens(trimmed);
            }
        }

        int tokensBefore = estimateTokens(SimpleJson.canonical(buildSessionMemory(sessionId)));
        boolean compressedAny = false;

        while (s.conclusions.size() > s.maxActiveConclusions) {
            ConclusionItem oldest = s.conclusions.remove(0);
            if (!oldest.compressed) {
                oldest.summary = summarizer.summarize(s.rawPayloads.get(oldest.rawKey), oldest.refs, oldest.tags, 60);
                oldest.compressed = true;
            }
            s.archivedConclusions.add(oldest);
            compressedAny = true;
        }

        if (estimateTokens(SimpleJson.canonical(buildSessionMemory(sessionId))) > budget) {
            while (s.recentSteps.size() > 2) {
                if (estimateTokens(SimpleJson.canonical(buildSessionMemory(sessionId))) <= budget) {
                    break;
                }
                s.recentSteps.remove(0);
                s.foldedStepCount++;
                compressedAny = true;
            }
            for (ConclusionItem item : s.conclusions) {
                if (estimateTokens(SimpleJson.canonical(buildSessionMemory(sessionId))) <= budget) {
                    break;
                }
                if (!item.compressed) {
                    String rawText = s.rawPayloads.get(item.rawKey);
                    item.summary = summarizer.summarize(rawText, item.refs, item.tags, 60);
                    item.compressed = true;
                    compressedAny = true;
                }
            }
            while (!s.conclusions.isEmpty()) {
                if (estimateTokens(SimpleJson.canonical(buildSessionMemory(sessionId))) <= budget) {
                    break;
                }
                s.archivedConclusions.add(s.conclusions.remove(0));
                compressedAny = true;
            }
        }

        Map<String, Object> view = buildSessionMemory(sessionId);
        int tokensAfter = estimateTokens(SimpleJson.canonical(view));
        if (compressedAny) {
            s.compressionTriggerCount++;
            appendAudit(s, "compression_triggered", turn, "", "", Map.of(
                    "tokens_before", tokensBefore, "tokens_after", tokensAfter, "budget", budget,
                    "archived_conclusions", s.archivedConclusions.size()
            ));
        }
        Map<String, Object> activeRefs = (Map<String, Object>) view.get("data_refs");
        appendAudit(s, "sync_memory", turn, "", "", Map.of(
                "tokens_after", tokensAfter, "active_refs", activeRefs.size(), "archived_conclusions", s.archivedConclusions.size()
        ));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("blocked", false);
        res.put("session_memory", view);
        res.put("metrics", buildMetrics(s));
        return res;
    }

    private record LoadResult(List<DatasetRow> rows, Map<String, Object> error) {}

    private LoadResult loadAndVerifyRows(SessionState s, String refId, boolean allowStale, int turn, String consumerAgent) {
        DataRefHeader header = s.allDataRefs.get(refId);
        if (header == null) {
            s.integrityBlockCount++;
            appendAudit(s, "integrity_blocked", turn, consumerAgent, refId, Map.of("error_code", "REF_NOT_FOUND"));
            return new LoadResult(null, blockedError("REF_NOT_FOUND", "引用句柄 " + refId + " 不存在，禁止输出全量分析结论"));
        }
        refreshReuseStates(s);
        if (header.stale && !allowStale) {
            s.staleBlockCount++;
            appendAudit(s, "stale_ref_blocked", turn, consumerAgent, refId, Map.of("reuse_state", header.reuseState));
            return new LoadResult(null, blockedError("STALE_DATA_REF",
                    "句柄 " + refId + " 已过期（reuse_state=" + header.reuseState + "），禁止直接复用，请按当前条件重算或显式传入 allow_stale=true"));
        }
        List<DatasetRow> rows = s.datasetRows.getOrDefault(refId, List.of());
        List<String> ids = new ArrayList<>(rows.size());
        for (DatasetRow r : rows) {
            if (r.groupId == null || r.groupId.isBlank() || r.categoryCode == null || r.categoryCode.isBlank()
                    || r.tags == null || r.tags.isEmpty()) {
                s.integrityBlockCount++;
                appendAudit(s, "integrity_blocked", turn, consumerAgent, refId, Map.of("error_code", "INTEGRITY_CHECKSUM_MISMATCH", "reason", "corrupted row"));
                return new LoadResult(null, blockedError("INTEGRITY_CHECKSUM_MISMATCH", "数据完整性校验失败，禁止输出全量分析结论"));
            }
            ids.add(r.groupId);
        }
        String actualIdHash = computeIdHash(ids);
        String actualRecordHash = computeRecordHash(rows);
        if (rows.size() != header.count || !actualIdHash.equals(header.idHash) || !actualRecordHash.equals(header.recordHash)) {
            s.integrityBlockCount++;
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("error_code", "INTEGRITY_CHECKSUM_MISMATCH");
            detail.put("expected_count", header.count);
            detail.put("actual_count", rows.size());
            detail.put("expected_id_hash", header.idHash);
            detail.put("actual_id_hash", actualIdHash);
            detail.put("expected_record_hash", header.recordHash);
            detail.put("actual_record_hash", actualRecordHash);
            appendAudit(s, "integrity_blocked", turn, consumerAgent, refId, detail);

            Map<String, Object> err = blockedError("INTEGRITY_CHECKSUM_MISMATCH", "数据完整性校验失败，禁止输出全量分析结论");
            err.put("expected_count", header.count);
            err.put("actual_count", rows.size());
            err.put("expected_id_hash", header.idHash);
            err.put("actual_id_hash", actualIdHash);
            err.put("expected_record_hash", header.recordHash);
            err.put("actual_record_hash", actualRecordHash);
            return new LoadResult(null, err);
        }
        return new LoadResult(new ArrayList<>(rows), null);
    }

    private record EffectiveFilters(String category, String tag, String clusterId, Map<String, Object> error) {}

    private EffectiveFilters resolveNarrowedFilters(
            SessionState s,
            DataRefHeader header,
            boolean allowStale,
            String filterCat,
            String filterTag,
            String filterCluster,
            int turn,
            String consumerAgent
    ) {
        if (allowStale || !"narrowed".equals(header.reuseState)) {
            return new EffectiveFilters(filterCat, filterTag, filterCluster, null);
        }
        String effCat = filterCat;
        String effTag = filterTag;
        String effCluster = filterCluster;
        for (String dim : List.of("category_code", "tag", "cluster_id")) {
            if (!s.filters.containsKey(dim) || header.filtersSnapshot.containsKey(dim)) {
                continue;
            }
            String reqVal = String.valueOf(s.filters.get(dim));
            String currentVal = switch (dim) {
                case "category_code" -> effCat;
                case "tag" -> effTag;
                default -> effCluster;
            };
            if (!currentVal.isEmpty() && !currentVal.equals(reqVal)) {
                appendAudit(s, "filter_conflict_blocked", turn, consumerAgent, header.refId, Map.of(
                        "dimension", dim, "session_filter", reqVal, "requested_filter", currentVal
                ));
                return new EffectiveFilters("", "", "", blockedError("FILTER_CONFLICT",
                        "句柄 " + header.refId + " 处于 narrowed 状态，调用参数 " + dim + "=" + currentVal + " 与当前会话收窄条件 " + dim + "=" + reqVal + " 冲突"));
            }
            switch (dim) {
                case "category_code" -> effCat = reqVal;
                case "tag" -> effTag = reqVal;
                default -> effCluster = reqVal;
            }
        }
        return new EffectiveFilters(effCat, effTag, effCluster, null);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> retrieveMemory(Map<String, Object> args) {
        String sessionId = str(args.get("session_id"));
        String mode = str(args.get("mode"));
        String consumerAgent = str(args.get("consumer_agent"));
        int turn = intVal(args.get("turn"), 0);
        SessionState s = getOrCreateSession(sessionId);

        if ("metrics".equals(mode)) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ok", true);
            res.put("blocked", false);
            res.put("metrics", buildMetrics(s));
            return res;
        }

        if ("conclusion".equals(mode)) {
            s.historyReloadCount++;
            String rawKey = str(args.get("raw_key"));
            if (!rawKey.isEmpty()) {
                String rawText = s.rawPayloads.get(rawKey);
                if (rawText == null) {
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("ok", false);
                    err.put("blocked", false);
                    err.put("error_code", "RAW_KEY_NOT_FOUND");
                    err.put("message", "未找到原文键 " + rawKey);
                    return err;
                }
                appendAudit(s, "history_reload", turn, consumerAgent, "", Map.of("raw_key", rawKey));
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("ok", true);
                res.put("blocked", false);
                res.put("raw_key", rawKey);
                res.put("raw_text", rawText);
                return res;
            }
            String keyword = str(args.get("keyword"));
            String tag = str(args.get("tag"));
            Integer targetTurn = args.get("filter_turn") instanceof Number n ? n.intValue() : null;
            if (targetTurn == null && keyword.isEmpty() && tag.isEmpty() && turn > 0) {
                targetTurn = turn;
            }

            List<Object> matches = new ArrayList<>();
            for (ConclusionItem item : s.archivedConclusions) {
                if (matchesConclusion(s, item, targetTurn, keyword, tag)) {
                    Map<String, Object> entry = item.toMap();
                    entry.put("archived", true);
                    matches.add(entry);
                }
            }
            for (ConclusionItem item : s.conclusions) {
                if (matchesConclusion(s, item, targetTurn, keyword, tag)) {
                    Map<String, Object> entry = item.toMap();
                    entry.put("archived", false);
                    matches.add(entry);
                }
            }
            appendAudit(s, "history_search", turn, consumerAgent, "", Map.of("keyword", keyword, "tag", tag, "matched", matches.size()));
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ok", true);
            res.put("blocked", false);
            res.put("matches", matches);
            return res;
        }

        if ("dataset".equals(mode)) {
            String refId = str(args.get("ref_id"));
            if (refId.isEmpty()) {
                return blockedError("REF_NOT_FOUND", "dataset 模式必须指定 ref_id");
            }
            String groupBy = str(args.get("group_by"));
            if (!groupBy.isEmpty() && !ALLOWED_GROUP_BY_FIELDS.contains(groupBy)) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("ok", false);
                err.put("blocked", false);
                err.put("error_code", "INVALID_GROUP_BY");
                err.put("message", "不支持的 group_by 字段: " + groupBy + "，仅支持 category_code、cluster_id、tag、group_id");
                return err;
            }
            boolean allowStale = Boolean.TRUE.equals(args.get("allow_stale"));
            LoadResult loaded = loadAndVerifyRows(s, refId, allowStale, turn, consumerAgent);
            if (loaded.error() != null) {
                return loaded.error();
            }
            List<DatasetRow> rows = loaded.rows();
            DataRefHeader srcHeader = s.allDataRefs.get(refId);

            EffectiveFilters eff = resolveNarrowedFilters(
                    s, srcHeader, allowStale,
                    str(args.get("filter_category")),
                    str(args.get("filter_tag")),
                    str(args.get("filter_cluster_id")),
                    turn, consumerAgent
            );
            if (eff.error() != null) {
                return eff.error();
            }

            DataRefHeader otherHeader = null;
            String intersectRefId = str(args.get("intersect_ref_id"));
            if (!intersectRefId.isEmpty()) {
                LoadResult other = loadAndVerifyRows(s, intersectRefId, allowStale, turn, consumerAgent);
                if (other.error() != null) {
                    return other.error();
                }
                otherHeader = s.allDataRefs.get(intersectRefId);
                eff = resolveNarrowedFilters(
                        s, otherHeader, allowStale, eff.category(), eff.tag(), eff.clusterId(), turn, consumerAgent
                );
                if (eff.error() != null) {
                    return eff.error();
                }
                Map<String, DatasetRow> otherMap = new HashMap<>();
                for (DatasetRow r : other.rows()) {
                    otherMap.put(r.groupId, r);
                }
                List<DatasetRow> intersected = new ArrayList<>();
                for (DatasetRow r : rows) {
                    DatasetRow match = otherMap.get(r.groupId);
                    if (match != null) {
                        List<String> mergedTags = new ArrayList<>(r.tags);
                        for (String t : match.tags) {
                            if (!mergedTags.contains(t)) {
                                mergedTags.add(t);
                            }
                        }
                        intersected.add(new DatasetRow(r.groupId, r.categoryCode, mergedTags, r.clusterId, r.metrics));
                    }
                }
                rows = intersected;
            }

            Set<String> allowedIds = null;
            if (args.get("filter_group_ids") instanceof List<?> fg && !fg.isEmpty()) {
                allowedIds = new HashSet<>();
                for (Object x : fg) allowedIds.add(String.valueOf(x));
            }

            List<DatasetRow> filtered = new ArrayList<>();
            for (DatasetRow r : rows) {
                if (!eff.category().isEmpty() && !eff.category().equals(r.categoryCode)) continue;
                if (!eff.tag().isEmpty() && !r.tags.contains(eff.tag())) continue;
                if (!eff.clusterId().isEmpty() && !eff.clusterId().equals(r.clusterId)) continue;
                if (allowedIds != null && !allowedIds.contains(r.groupId)) continue;
                filtered.add(r);
            }
            filtered.sort((a, b) -> UTF8_ORDER.compare(a.groupId, b.groupId));

            List<String> matchedIds = new ArrayList<>(filtered.size());
            for (DatasetRow r : filtered) matchedIds.add(r.groupId);
            int matchedCount = filtered.size();
            String matchedHash = computeIdHash(matchedIds);
            String matchedRecordHash = computeRecordHash(filtered);

            Map<String, Object> grouped = null;
            if (!groupBy.isEmpty()) {
                Map<String, List<DatasetRow>> buckets = new TreeMap<>(UTF8_ORDER);
                for (DatasetRow r : filtered) {
                    switch (groupBy) {
                        case "cluster_id" -> buckets.computeIfAbsent(r.clusterId, k -> new ArrayList<>()).add(r);
                        case "category_code" -> buckets.computeIfAbsent(r.categoryCode, k -> new ArrayList<>()).add(r);
                        case "group_id" -> buckets.computeIfAbsent(r.groupId, k -> new ArrayList<>()).add(r);
                        case "tag" -> {
                            for (String t : r.tags) {
                                buckets.computeIfAbsent(t, k -> new ArrayList<>()).add(r);
                            }
                        }
                    }
                }
                grouped = new LinkedHashMap<>();
                for (Map.Entry<String, List<DatasetRow>> e : buckets.entrySet()) {
                    List<DatasetRow> bRows = e.getValue();
                    int n = bRows.size();
                    Map<String, Double> metricSums = new TreeMap<>(UTF8_ORDER);
                    for (DatasetRow x : bRows) {
                        for (Map.Entry<String, Object> me : x.metrics.entrySet()) {
                            if (me.getValue() instanceof Number num) {
                                metricSums.merge(me.getKey(), num.doubleValue(), Double::sum);
                            }
                        }
                    }
                    Map<String, Object> avgMetrics = new LinkedHashMap<>();
                    Map<String, Object> sumMetrics = new LinkedHashMap<>();
                    for (Map.Entry<String, Double> me : metricSums.entrySet()) {
                        avgMetrics.put(me.getKey(), roundHalfAway(me.getValue() / n, 2));
                        sumMetrics.put(me.getKey(), roundHalfAway(me.getValue(), 2));
                    }
                    Map<String, Object> stats = new LinkedHashMap<>();
                    stats.put("count", n);
                    stats.put("avg_metrics", avgMetrics);
                    stats.put("sum_metrics", sumMetrics);
                    grouped.put(e.getKey(), stats);
                }
            }

            Map<String, Object> derivedRef = null;
            if (Boolean.TRUE.equals(args.get("save_as_ref")) && matchedCount > 0) {
                Map<String, Object> derivedSnap = new TreeMap<>(srcHeader.filtersSnapshot);
                if (otherHeader != null) {
                    for (Map.Entry<String, Object> e : otherHeader.filtersSnapshot.entrySet()) {
                        if ("time_range".equals(e.getKey())) continue;
                        derivedSnap.putIfAbsent(e.getKey(), e.getValue());
                    }
                }
                if (!eff.category().isEmpty()) derivedSnap.put("category_code", eff.category());
                if (!eff.tag().isEmpty()) derivedSnap.put("tag", eff.tag());
                if (!eff.clusterId().isEmpty()) derivedSnap.put("cluster_id", eff.clusterId());
                if (allowedIds != null) {
                    List<String> sortedAllowed = new ArrayList<>(allowedIds);
                    sortedAllowed.sort(UTF8_ORDER);
                    derivedSnap.put("group_ids", sortedAllowed);
                }
                String src = consumerAgent.isEmpty() ? ("derived_from_" + refId) : consumerAgent;
                Map<String, Object> stored = storeDataset(sessionId, src, filtered, derivedSnap, turn);
                if (Boolean.TRUE.equals(stored.get("ok"))) {
                    derivedRef = (Map<String, Object>) stored.get("ref");
                }
            }

            if (!consumerAgent.isEmpty() && !consumerAgent.equals(srcHeader.source)) {
                s.crossAgentTransferCount++;
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("from_agent", srcHeader.source);
                detail.put("to_agent", consumerAgent);
                detail.put("intersect_ref_id", intersectRefId);
                detail.put("matched_count", matchedCount);
                detail.put("derived_ref_id", derivedRef == null ? "" : str(derivedRef.get("ref_id")));
                appendAudit(s, "cross_agent_transfer", turn, consumerAgent, refId, detail);
            }

            int limit = args.get("limit") instanceof Number n ? n.intValue() : -1;
            List<DatasetRow> outRows = (limit >= 0 && limit < filtered.size()) ? filtered.subList(0, limit) : filtered;
            List<Object> outMaps = new ArrayList<>(outRows.size());
            for (DatasetRow r : outRows) outMaps.add(r.toMap());

            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ok", true);
            res.put("blocked", false);
            res.put("ref_id", refId);
            res.put("integrity_verified", true);
            res.put("count", matchedCount);
            res.put("id_hash", matchedHash);
            res.put("record_hash", matchedRecordHash);
            res.put("reuse_state", srcHeader.reuseState);
            res.put("rows", outMaps);
            if (grouped != null) res.put("grouped", grouped);
            if (derivedRef != null) res.put("derived_ref", derivedRef);
            return res;
        }

        Map<String, Object> err = new LinkedHashMap<>();
        err.put("ok", false);
        err.put("blocked", false);
        err.put("error_code", "INVALID_MODE");
        err.put("message", "不支持的 retrieve_memory mode: " + mode);
        return err;
    }

    private boolean matchesConclusion(SessionState s, ConclusionItem item, Integer targetTurn, String keyword, String tag) {
        if (targetTurn != null && item.turn != targetTurn) {
            return false;
        }
        String fullText = s.rawPayloads.getOrDefault(item.rawKey, item.summary);
        if (!keyword.isEmpty() && !item.summary.contains(keyword) && !fullText.contains(keyword)) {
            return false;
        }
        if (!tag.isEmpty() && !item.tags.contains(tag)) {
            return false;
        }
        return true;
    }

    public void corruptDatasetForTest(String sessionId, String refId) {
        SessionState s = sessions.get(sessionId);
        if (s == null) return;
        List<DatasetRow> rows = s.datasetRows.get(refId);
        if (rows != null && !rows.isEmpty()) {
            rows.remove(0);
        }
    }

    public void corruptRowTagForTest(String sessionId, String refId) {
        SessionState s = sessions.get(sessionId);
        if (s == null) return;
        List<DatasetRow> rows = s.datasetRows.get(refId);
        if (rows != null && !rows.isEmpty()) {
            DatasetRow first = rows.get(0);
            rows.set(0, new DatasetRow(first.groupId, first.categoryCode, List.of("篡改标签"), first.clusterId, first.metrics));
        }
    }

    private static Map<String, Object> blockedError(String code, String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("blocked", true);
        m.put("error_code", code);
        m.put("message", msg);
        return m;
    }

    private static String str(Object o) {
        return o instanceof String s ? s : "";
    }

    private static int intVal(Object o, int def) {
        return o instanceof Number n ? n.intValue() : def;
    }

    private static double roundHalfAway(double value, int digits) {
        double scale = Math.pow(10.0, digits);
        if (value >= 0) {
            return Math.floor(value * scale + 0.5) / scale;
        }
        return -Math.floor(-value * scale + 0.5) / scale;
    }
}
