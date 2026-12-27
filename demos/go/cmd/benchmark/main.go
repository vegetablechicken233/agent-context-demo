package main

import (
	"encoding/json"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"agentcontext"
)

const (
	workingContextLimit = 12000
	memoryTokenBudget   = 1200
)

type Fixture struct {
	SessionID          string                    `json:"session_id"`
	InitialRequirement map[string]any            `json:"initial_requirement"`
	MetricDefs         map[string]string         `json:"metric_defs"`
	DatasetT1          []agentcontext.DatasetRow `json:"dataset_t1"`
	QualityResultsT1   []agentcontext.DatasetRow `json:"quality_results_t1"`
	DatasetT2          []agentcontext.DatasetRow `json:"dataset_t2"`
	InvalidRows        []agentcontext.DatasetRow `json:"invalid_rows"`
	TurnConclusions    map[string]string         `json:"turn_conclusions"`
}

func loadFixture() Fixture {
	candidates := []string{
		filepath.Join("..", "..", "fixtures", "customer_service_8turns.json"),
		filepath.Join("fixtures", "customer_service_8turns.json"),
	}
	for _, p := range candidates {
		data, err := os.ReadFile(p)
		if err == nil {
			var f Fixture
			if err := json.Unmarshal(data, &f); err != nil {
				panic(err)
			}
			return f
		}
	}
	panic("could not locate fixtures/customer_service_8turns.json")
}

func assertTrue(cond bool, msg string) {
	if !cond {
		fmt.Fprintf(os.Stderr, "ASSERTION FAILED: %s\n", msg)
		os.Exit(1)
	}
}

func rowSignature(cat string, tags []string) string {
	cp := append([]string{}, tags...)
	sort.Strings(cp)
	return cat + "\t" + strings.Join(cp, ",")
}

func countMatchingDatasetRows(actual []agentcontext.DatasetRow, expected []agentcontext.DatasetRow) (int, int) {
	actMap := make(map[string]string, len(actual))
	for _, r := range actual {
		actMap[r.GroupID] = rowSignature(r.CategoryCode, r.Tags)
	}
	matchedIDs := 0
	matchedTags := 0
	for _, r := range expected {
		if sig, ok := actMap[r.GroupID]; ok {
			matchedIDs++
			if sig == rowSignature(r.CategoryCode, r.Tags) {
				matchedTags++
			}
		}
	}
	return matchedIDs, matchedTags
}

func countMatchingMapRows(actualAny []any, expected []agentcontext.DatasetRow) (int, int) {
	actual := make([]agentcontext.DatasetRow, 0, len(actualAny))
	for _, item := range actualAny {
		m := item.(map[string]any)
		var tags []string
		switch tv := m["tags"].(type) {
		case []string:
			tags = tv
		case []any:
			for _, x := range tv {
				tags = append(tags, x.(string))
			}
		}
		actual = append(actual, agentcontext.DatasetRow{
			GroupID:      m["group_id"].(string),
			CategoryCode: m["category_code"].(string),
			Tags:         tags,
		})
	}
	return countMatchingDatasetRows(actual, expected)
}

func callTool(srv *agentcontext.McpServer, id int, name string, args map[string]any) map[string]any {
	resp := srv.HandleJSONRPC(map[string]any{
		"jsonrpc": "2.0",
		"id":      id,
		"method":  "tools/call",
		"params":  map[string]any{"name": name, "arguments": args},
	})
	res, ok := resp["result"].(map[string]any)
	assertTrue(ok, "JSON-RPC error on "+name)
	return res["structuredContent"].(map[string]any)
}

func runBaseline(f Fixture) map[string]any {
	promptHistory := []string{agentcontext.CanonicalJSON(f.DatasetT1), f.TurnConclusions["turn_1"]}
	t1Tokens := 0
	for _, x := range promptHistory {
		t1Tokens += agentcontext.EstimateTokens(x)
	}
	peakTokens := t1Tokens
	overflowTurns := 0
	effectiveTurns := 0

	keptRows := make([]agentcontext.DatasetRow, 0)
	if t1Tokens > workingContextLimit {
		overflowTurns++
		budgetForRows := int(float64(workingContextLimit) * 0.35)
		acc := 0
		for _, row := range f.DatasetT1 {
			rt := agentcontext.EstimateTokens(agentcontext.CanonicalJSON(row.ToMap()))
			if acc+rt > budgetForRows {
				break
			}
			keptRows = append(keptRows, row)
			acc += rt
		}
		t1Runes := []rune(f.TurnConclusions["turn_1"])
		if len(t1Runes) > 90 {
			t1Runes = t1Runes[:90]
		}
		promptHistory = []string{agentcontext.CanonicalJSON(keptRows), string(t1Runes)}
	} else {
		keptRows = append(keptRows, f.DatasetT1...)
		effectiveTurns++
	}

	matchedIDs, matchedTags := countMatchingDatasetRows(keptRows, f.DatasetT1)
	idRet := math.Round((float64(matchedIDs)/float64(len(f.DatasetT1)))*10000) / 10000
	tagInt := math.Round((float64(matchedTags)/float64(len(f.DatasetT1)))*10000) / 10000

	for _, k := range []string{"turn_2", "turn_3", "turn_4", "turn_5"} {
		promptHistory = append(promptHistory, f.TurnConclusions[k])
	}
	effectiveTurns += 2
	promptHistory = []string{"[自由摘要] 周期 T1 存在流程问题、规则问题与服务问题三类聚类，已筛选部分质检异常群组。", promptHistory[len(promptHistory)-2], promptHistory[len(promptHistory)-1]}

	t6Tokens := agentcontext.EstimateTokens(agentcontext.CanonicalJSON(f.DatasetT2))
	for _, x := range promptHistory {
		t6Tokens += agentcontext.EstimateTokens(x)
	}
	if t6Tokens > peakTokens {
		peakTokens = t6Tokens
	}
	if t6Tokens > workingContextLimit {
		overflowTurns++
	}

	hasT1Raw := false
	hasCluster02 := false
	hasAdvice := false
	for _, x := range promptHistory {
		if x == f.TurnConclusions["turn_1"] {
			hasT1Raw = true
		}
		if strings.Contains(x, "CLUSTER_02") {
			hasCluster02 = true
		}
		if strings.Contains(x, "处理建议") {
			hasAdvice = true
		}
	}
	checks := []bool{len(keptRows) == len(f.DatasetT1), false, hasT1Raw, hasCluster02, hasAdvice}
	passedChecks := 0
	for _, ok := range checks {
		if ok {
			passedChecks++
		}
	}

	return map[string]any{
		"peak_tokens":                 peakTokens,
		"overflow_failure_rate":       math.Round((float64(overflowTurns)/8.0)*10000) / 10000,
		"id_retention_rate":           idRet,
		"tag_integrity_rate":          tagInt,
		"cross_agent_completeness":    idRet,
		"effective_turns":             effectiveTurns,
		"followup_reference_accuracy": math.Round((float64(passedChecks)/float64(len(checks)))*10000) / 10000,
	}
}

func containsStr(list []string, target string) bool {
	for _, s := range list {
		if s == target {
			return true
		}
	}
	return false
}

func main() {
	f := loadFixture()
	baseline := runBaseline(f)

	store := agentcontext.NewMemoryStore(nil, agentcontext.DefaultMaxActiveRefs)
	srv := agentcontext.NewMcpServer(store)

	initResp := srv.HandleJSONRPC(map[string]any{"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": map[string]any{}})
	assertTrue(initResp["result"] != nil, "initialize failed")
	listResp := srv.HandleJSONRPC(map[string]any{"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": map[string]any{}})
	assertTrue(listResp["result"] != nil, "tools/list failed")

	// Ground truth subsets computed from fixture
	qaMap := make(map[string]agentcontext.DatasetRow, len(f.QualityResultsT1))
	for _, r := range f.QualityResultsT1 {
		qaMap[r.GroupID] = r
	}
	expectedRef03 := make([]agentcontext.DatasetRow, 0)
	for _, r := range f.DatasetT1 {
		if q, ok := qaMap[r.GroupID]; ok && containsStr(r.Tags, "服务问题") {
			merged := append([]string{}, r.Tags...)
			for _, t := range q.Tags {
				if !containsStr(merged, t) {
					merged = append(merged, t)
				}
			}
			nr := r
			nr.Tags = merged
			expectedRef03 = append(expectedRef03, nr)
		}
	}
	expectedT4Cluster02 := make([]agentcontext.DatasetRow, 0)
	for _, r := range expectedRef03 {
		if r.ClusterID == "CLUSTER_02" {
			expectedT4Cluster02 = append(expectedT4Cluster02, r)
		}
	}
	expectedT7Service := make([]agentcontext.DatasetRow, 0)
	for _, r := range f.DatasetT2 {
		if containsStr(r.Tags, "服务问题") {
			expectedT7Service = append(expectedT7Service, r)
		}
	}

	sid := f.SessionID
	reqSeq := 10
	nextID := func() int { reqSeq++; return reqSeq }
	peakMem := 0
	overflowTurns := 0
	effectiveTurns := 0
	idMatchedTotal, idExpectedTotal := 0, 0
	tagMatchedTotal, tagExpectedTotal := 0, 0
	handoffRecTotal, handoffExpTotal := 0, 0
	followupPassed, followupTotal := 0, 0
	refHashes := map[string]string{}
	refRecordHashes := map[string]string{}

	recordTurnTokens := func(res map[string]any) {
		m := res["metrics"].(map[string]any)
		tok := m["current_memory_tokens"].(int)
		if tok > peakMem {
			peakMem = tok
		}
		if tok > workingContextLimit || tok > memoryTokenBudget {
			overflowTurns++
		}
	}

	// Turn 1
	r1Init := callTool(srv, nextID(), "sync_memory", map[string]any{
		"session_id":        sid,
		"turn":              1,
		"requirement_patch": f.InitialRequirement,
		"trace_step":        map[string]any{"metric_defs": f.MetricDefs},
		"token_budget":      memoryTokenBudget,
	})
	assertTrue(r1Init["ok"].(bool), "turn 1 req sync")

	st1 := callTool(srv, nextID(), "store_dataset", map[string]any{
		"session_id": sid, "source": "data_explorer", "rows": f.DatasetT1, "turn": 1,
	})
	assertTrue(st1["ok"].(bool), "turn 1 store_dataset")
	ref1 := st1["ref"].(map[string]any)
	assertTrue(ref1["ref_id"] == "ref_01" && ref1["count"] == len(f.DatasetT1) && ref1["reuse_state"] == "exact" && !ref1["stale"].(bool), "ref_01 header")
	refHashes["ref_01"] = ref1["id_hash"].(string)
	refRecordHashes["ref_01"] = ref1["record_hash"].(string)

	sync1 := callTool(srv, nextID(), "sync_memory", map[string]any{
		"session_id":      sid,
		"turn":            1,
		"conclusion_text": f.TurnConclusions["turn_1"],
		"refs":            []string{"ref_01"},
		"tags":            []string{"流程问题", "规则问题", "服务问题"},
		"trace_step":      map[string]any{"step": "turn-1 data_explorer -> ref_01 (500 rows, ok)"},
		"token_budget":    memoryTokenBudget,
	})
	recordTurnTokens(sync1)
	effectiveTurns++

	// Turn 2
	qaIn := callTool(srv, nextID(), "retrieve_memory", map[string]any{
		"session_id": sid, "mode": "dataset", "ref_id": "ref_01", "consumer_agent": "quality_inspector", "turn": 2,
	})
	assertTrue(qaIn["ok"].(bool) && qaIn["integrity_verified"].(bool), "quality_inspector read ref_01")
	mID, mTag := countMatchingMapRows(qaIn["rows"].([]any), f.DatasetT1)
	idMatchedTotal += mID
	idExpectedTotal += len(f.DatasetT1)
	tagMatchedTotal += mTag
	tagExpectedTotal += len(f.DatasetT1)
	handoffRecTotal += mID
	handoffExpTotal += len(f.DatasetT1)

	st2 := callTool(srv, nextID(), "store_dataset", map[string]any{
		"session_id": sid, "source": "quality_inspector", "rows": f.QualityResultsT1, "turn": 2,
	})
	ref2 := st2["ref"].(map[string]any)
	assertTrue(ref2["ref_id"] == "ref_02", "ref_02 header")
	refHashes["ref_02"] = ref2["id_hash"].(string)
	refRecordHashes["ref_02"] = ref2["record_hash"].(string)

	sync2 := callTool(srv, nextID(), "sync_memory", map[string]any{
		"session_id":      sid,
		"turn":            2,
		"conclusion_text": f.TurnConclusions["turn_2"],
		"refs":            []string{"ref_01", "ref_02"},
		"tags":            []string{"质检异常", "服务问题", "流程问题", "规则问题"},
		"trace_step":      map[string]any{"step": "turn-2 quality_inspector ref_01 -> ref_02 (180 rows, ok)"},
		"token_budget":    memoryTokenBudget,
	})
	recordTurnTokens(sync2)
	effectiveTurns++

	// Turn 3: Narrow requirement to tag=服务问题; derive ref_03
	sync3Req := callTool(srv, nextID(), "sync_memory", map[string]any{
		"session_id":        sid,
		"turn":              3,
		"requirement_patch": map[string]any{"filters": map[string]any{"tag": "服务问题"}},
		"token_budget":      memoryTokenBudget,
	})
	refs3Req := sync3Req["session_memory"].(map[string]any)["data_refs"].(map[string]any)
	followupTotal++
	if refs3Req["ref_01"].(map[string]any)["reuse_state"] == "narrowed" && refs3Req["ref_02"].(map[string]any)["reuse_state"] == "narrowed" {
		followupPassed++
	}

	percIn := callTool(srv, nextID(), "retrieve_memory", map[string]any{
		"session_id":       sid,
		"mode":             "dataset",
		"ref_id":           "ref_01",
		"intersect_ref_id": "ref_02",
		"filter_tag":       "服务问题",
		"group_by":         "cluster_id",
		"save_as_ref":      true,
		"consumer_agent":   "perception_analyzer",
		"turn":             3,
	})
	assertTrue(percIn["ok"].(bool), "turn 3 intersection")
	ref3 := percIn["derived_ref"].(map[string]any)
	assertTrue(ref3["ref_id"] == "ref_03" && len(percIn["grouped"].(map[string]any)) == 3, "ref_03 derived")
	refHashes["ref_03"] = ref3["id_hash"].(string)
	refRecordHashes["ref_03"] = ref3["record_hash"].(string)
	mID, mTag = countMatchingMapRows(percIn["rows"].([]any), expectedRef03)
	idMatchedTotal += mID
	idExpectedTotal += len(expectedRef03)
	tagMatchedTotal += mTag
	tagExpectedTotal += len(expectedRef03)
	handoffRecTotal += mID
	handoffExpTotal += len(expectedRef03)

	sync3 := callTool(srv, nextID(), "sync_memory", map[string]any{
		"session_id":      sid,
		"turn":            3,
		"conclusion_text": f.TurnConclusions["turn_3"],
		"refs":            []string{"ref_03"},
		"tags":            []string{"服务问题", "质检异常"},
		"trace_step":      map[string]any{"step": "turn-3 perception_analyzer ref_01∩ref_02 -> ref_03 (75 rows, 3 clusters)"},
		"token_budget":    memoryTokenBudget,
	})
	recordTurnTokens(sync3)
	effectiveTurns++

	// Turn 4: Narrow further to cluster_id=CLUSTER_02; auto-enforces without explicit filter_cluster_id
	sync4 := callTool(srv, nextID(), "sync_memory", map[string]any{
		"session_id":        sid,
		"turn":              4,
		"requirement_patch": map[string]any{"filters": map[string]any{"cluster_id": "CLUSTER_02"}},
		"conclusion_text":   f.TurnConclusions["turn_4"],
		"refs":              []string{"ref_03"},
		"tags":              []string{"服务问题", "CLUSTER_02"},
		"trace_step":        map[string]any{"step": "turn-4 perception_analyzer narrowed cluster_id=CLUSTER_02"},
		"token_budget":      memoryTokenBudget,
	})
	ref3State := sync4["session_memory"].(map[string]any)["data_refs"].(map[string]any)["ref_03"].(map[string]any)
	assertTrue(ref3State["reuse_state"] == "narrowed" && !ref3State["stale"].(bool), "turn 4 narrowed state")

	drill4 := callTool(srv, nextID(), "retrieve_memory", map[string]any{
		"session_id":     sid,
		"mode":           "dataset",
		"ref_id":         "ref_03",
		"consumer_agent": "perception_analyzer",
		"turn":           4,
	})
	mID, _ = countMatchingMapRows(drill4["rows"].([]any), expectedT4Cluster02)
	followupTotal++
	if drill4["ok"].(bool) && mID == len(expectedT4Cluster02) && drill4["count"] == len(expectedT4Cluster02) {
		followupPassed++
	}
	recordTurnTokens(sync4)
	effectiveTurns++

	// Turn 5
	sync5 := callTool(srv, nextID(), "sync_memory", map[string]any{
		"session_id":      sid,
		"turn":            5,
		"conclusion_text": f.TurnConclusions["turn_5"],
		"refs":            []string{"ref_01", "ref_02", "ref_03"},
		"tags":            []string{"服务问题", "处理建议"},
		"trace_step":      map[string]any{"step": "turn-5 orchestrator generated recommendations"},
		"token_budget":    memoryTokenBudget,
	})
	recordTurnTokens(sync5)
	m5 := sync5["metrics"].(map[string]any)
	assertTrue(m5["compression_trigger_count"].(int) >= 1, "turn 5 compression")
	c0 := sync5["session_memory"].(map[string]any)["conclusions"].([]any)[0].(map[string]any)
	assertTrue(c0["compressed"].(bool) && c0["raw_key"] == "raw_turn_1_1", "turn 5 raw_turn_1_1")
	effectiveTurns++

	// Turn 6
	sync6Req := callTool(srv, nextID(), "sync_memory", map[string]any{
		"session_id": sid,
		"turn":       6,
		"requirement_patch": map[string]any{
			"time_range": "T2",
			"filters":    map[string]any{"tag": nil, "cluster_id": nil},
		},
		"token_budget": memoryTokenBudget,
	})
	refs6 := sync6Req["session_memory"].(map[string]any)["data_refs"].(map[string]any)
	for _, old := range []string{"ref_01", "ref_02", "ref_03"} {
		hdr := refs6[old].(map[string]any)
		assertTrue(hdr["reuse_state"] == "incompatible" && hdr["stale"].(bool), old+" must be incompatible/stale")
	}

	staleAttempt := callTool(srv, nextID(), "retrieve_memory", map[string]any{
		"session_id": sid, "mode": "dataset", "ref_id": "ref_01", "consumer_agent": "orchestrator", "turn": 6,
	})
	followupTotal++
	if !staleAttempt["ok"].(bool) && staleAttempt["blocked"].(bool) && staleAttempt["error_code"] == "STALE_DATA_REF" {
		followupPassed++
	}

	st6 := callTool(srv, nextID(), "store_dataset", map[string]any{
		"session_id": sid, "source": "data_explorer", "rows": f.DatasetT2, "turn": 6,
	})
	ref4 := st6["ref"].(map[string]any)
	assertTrue(ref4["ref_id"] == "ref_04" && ref4["reuse_state"] == "exact" && !ref4["stale"].(bool), "ref_04 header")
	refHashes["ref_04"] = ref4["id_hash"].(string)
	refRecordHashes["ref_04"] = ref4["record_hash"].(string)

	sync6 := callTool(srv, nextID(), "sync_memory", map[string]any{
		"session_id":      sid,
		"turn":            6,
		"conclusion_text": f.TurnConclusions["turn_6"],
		"refs":            []string{"ref_04"},
		"tags":            []string{"流程问题", "服务问题", "规则问题"},
		"trace_step":      map[string]any{"step": "turn-6 data_explorer recomputed T2 -> ref_04 (320 rows)"},
		"token_budget":    memoryTokenBudget,
	})
	recordTurnTokens(sync6)
	effectiveTurns++

	// Turn 7
	dataRefs6 := sync6["session_memory"].(map[string]any)["data_refs"].(map[string]any)
	var activeHdr map[string]any
	for _, v := range dataRefs6 {
		hdr := v.(map[string]any)
		if !hdr["stale"].(bool) {
			activeHdr = hdr
		}
	}
	assertTrue(activeHdr != nil && activeHdr["ref_id"] == "ref_04", "only ref_04 active")
	tc := activeHdr["tag_counts"].(map[string]int)
	type kv struct {
		k string
		v int
	}
	ranked := make([]kv, 0, len(tc))
	for k, v := range tc {
		ranked = append(ranked, kv{k, v})
	}
	sort.Slice(ranked, func(i, j int) bool {
		if ranked[i].v != ranked[j].v {
			return ranked[i].v > ranked[j].v
		}
		return ranked[i].k < ranked[j].k
	})
	secondCatTag := ranked[1].k
	secondTag := strings.SplitN(secondCatTag, ":", 2)[1]

	drill7 := callTool(srv, nextID(), "retrieve_memory", map[string]any{
		"session_id": sid, "mode": "dataset", "ref_id": "ref_04", "filter_tag": secondTag, "group_by": "cluster_id", "consumer_agent": "orchestrator", "turn": 7,
	})
	mID, mTag = countMatchingMapRows(drill7["rows"].([]any), expectedT7Service)
	idMatchedTotal += mID
	idExpectedTotal += len(expectedT7Service)
	tagMatchedTotal += mTag
	tagExpectedTotal += len(expectedT7Service)
	handoffRecTotal += mID
	handoffExpTotal += len(expectedT7Service)
	followupTotal++
	if secondCatTag == "CAT_SERVICE:服务问题" && mID == len(expectedT7Service) {
		followupPassed++
	}

	rawRecall := callTool(srv, nextID(), "retrieve_memory", map[string]any{
		"session_id": sid, "mode": "conclusion", "raw_key": "raw_turn_1_1", "consumer_agent": "orchestrator", "turn": 7,
	})
	followupTotal++
	if rawRecall["ok"].(bool) && rawRecall["raw_text"] == f.TurnConclusions["turn_1"] {
		followupPassed++
	}

	sync7 := callTool(srv, nextID(), "sync_memory", map[string]any{
		"session_id":      sid,
		"turn":            7,
		"conclusion_text": f.TurnConclusions["turn_7"],
		"refs":            []string{"ref_04"},
		"tags":            []string{"服务问题"},
		"trace_step":      map[string]any{"step": "turn-7 orchestrator resolved 2nd category + raw_turn_1_1"},
		"token_budget":    memoryTokenBudget,
	})
	recordTurnTokens(sync7)
	effectiveTurns++

	// Turn 8
	badStore := callTool(srv, nextID(), "store_dataset", map[string]any{
		"session_id": sid, "source": "data_explorer", "rows": f.InvalidRows, "turn": 8,
	})
	assertTrue(!badStore["ok"].(bool) && badStore["blocked"].(bool) && badStore["error_code"] == "INTEGRITY_INVALID_ROW", "invalid row blocked")

	store.CorruptDatasetForTest(sid, "ref_04")
	tamperRead := callTool(srv, nextID(), "retrieve_memory", map[string]any{
		"session_id": sid, "mode": "dataset", "ref_id": "ref_04", "consumer_agent": "perception_analyzer", "turn": 8,
	})
	assertTrue(!tamperRead["ok"].(bool) && tamperRead["blocked"].(bool) && tamperRead["error_code"] == "INTEGRITY_CHECKSUM_MISMATCH", "checksum mismatch blocked")
	effectiveTurns++

	finalMetrics := callTool(srv, nextID(), "retrieve_memory", map[string]any{
		"session_id": sid, "mode": "metrics", "turn": 8,
	})["metrics"].(map[string]any)

	overflowRate := math.Round((float64(overflowTurns)/8.0)*10000) / 10000
	idRetentionRate := math.Round((float64(idMatchedTotal)/float64(idExpectedTotal))*10000) / 10000
	tagIntegrityRate := math.Round((float64(tagMatchedTotal)/float64(tagExpectedTotal))*10000) / 10000
	crossAgentRate := math.Round((float64(handoffRecTotal)/float64(handoffExpTotal))*10000) / 10000
	followupRate := math.Round((float64(followupPassed)/float64(followupTotal))*10000) / 10000

	assertTrue(overflowRate == 0.0, "overflow rate == 0")
	assertTrue(idRetentionRate == 1.0, "id retention == 1")
	assertTrue(tagIntegrityRate == 1.0, "tag integrity == 1")
	assertTrue(crossAgentRate == 1.0, "cross agent == 1")
	assertTrue(effectiveTurns >= 7, "effective turns >= 7")
	assertTrue(followupRate >= 0.95, "followup >= 0.95")
	assertTrue(finalMetrics["current_memory_tokens"].(int) <= memoryTokenBudget, "final memory <= budget")
	assertTrue(finalMetrics["integrity_block_count"].(int) == 2, "integrity block count == 2")
	assertTrue(finalMetrics["stale_block_count"].(int) == 1, "stale block count == 1")
	assertTrue(finalMetrics["history_reload_count"].(int) == 1, "history reload == 1")
	assertTrue(finalMetrics["cross_agent_transfer_count"].(int) == 3, "cross agent transfer == 3")

	fmt.Println("=== Go 8-Turn Customer Service Benchmark ===")
	fmt.Printf("Working Context Window Limit : %d tokens\n", workingContextLimit)
	fmt.Printf("SessionMemory Budget         : %d tokens\n\n", memoryTokenBudget)
	fmt.Printf("%-34s | %-16s | %-16s | %-12s\n", "Metric", "Baseline", "Context MCP", "Target")
	fmt.Println(strings.Repeat("-", 88))
	fmt.Printf("%-34s | %-16s | %-16s | %-12s\n", "Context overflow failure rate", fmt.Sprintf("%.1f%%", baseline["overflow_failure_rate"].(float64)*100), fmt.Sprintf("%.1f%%", overflowRate*100), "0.0%")
	fmt.Printf("%-34s | %-16d | %-16d | %-12s\n", "Peak prompt/memory tokens", baseline["peak_tokens"].(int), peakMem, fmt.Sprintf("<= %d", memoryTokenBudget))
	fmt.Printf("%-34s | %-16s | %-16s | %-12s\n", "group_id retention accuracy", fmt.Sprintf("%.1f%%", baseline["id_retention_rate"].(float64)*100), fmt.Sprintf("%.1f%%", idRetentionRate*100), "100.0%")
	fmt.Printf("%-34s | %-16s | %-16s | %-12s\n", "Tag-to-group_id integrity", fmt.Sprintf("%.1f%%", baseline["tag_integrity_rate"].(float64)*100), fmt.Sprintf("%.1f%%", tagIntegrityRate*100), "100.0%")
	fmt.Printf("%-34s | %-16s | %-16s | %-12s\n", "Cross-agent transfer completeness", fmt.Sprintf("%.1f%%", baseline["cross_agent_completeness"].(float64)*100), fmt.Sprintf("%.1f%%", crossAgentRate*100), "100.0%")
	fmt.Printf("%-34s | %-16d | %-16d | %-12s\n", "Continuous effective turns", baseline["effective_turns"].(int), effectiveTurns, ">= 7")
	fmt.Printf("%-34s | %-16s | %-16s | %-12s\n", "Follow-up reference accuracy", fmt.Sprintf("%.1f%%", baseline["followup_reference_accuracy"].(float64)*100), fmt.Sprintf("%.1f%%", followupRate*100), ">= 95.0%")

	fmt.Println("\nAudit & Hashes:")
	fmt.Printf("  raw_cumulative_tokens      : %d\n", finalMetrics["raw_cumulative_tokens"].(int))
	fmt.Printf("  final_memory_tokens        : %d\n", finalMetrics["current_memory_tokens"].(int))
	fmt.Printf("  token_saving_ratio         : %.2f%%\n", finalMetrics["token_saving_ratio"].(float64)*100)
	fmt.Printf("  compression_trigger_count  : %d\n", finalMetrics["compression_trigger_count"].(int))
	fmt.Printf("  history_reload_count       : %d\n", finalMetrics["history_reload_count"].(int))
	fmt.Printf("  cross_agent_transfer_count : %d\n", finalMetrics["cross_agent_transfer_count"].(int))
	fmt.Printf("  integrity_block_count      : %d\n", finalMetrics["integrity_block_count"].(int))
	fmt.Printf("  stale_block_count          : %d\n", finalMetrics["stale_block_count"].(int))
	for _, rid := range []string{"ref_01", "ref_02", "ref_03", "ref_04"} {
		fmt.Printf("  %s.id_hash             : %s\n", rid, refHashes[rid])
		fmt.Printf("  %s.record_hash         : %s\n", rid, refRecordHashes[rid])
	}
	fmt.Println("\nALL 6 ACCEPTANCE ASSERTIONS PASSED.")
}
