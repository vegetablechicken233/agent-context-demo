package agentcontext

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestIDHashMatchesFixture(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join("..", "..", "fixtures", "customer_service_8turns.json"))
	if err != nil {
		t.Fatalf("read fixture: %v", err)
	}
	var parsed struct {
		DatasetT1 []DatasetRow `json:"dataset_t1"`
	}
	if err := json.Unmarshal(raw, &parsed); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	ids := make([]string, len(parsed.DatasetT1))
	for i, r := range parsed.DatasetT1 {
		ids[i] = r.GroupID
	}
	if got := ComputeIDHash(ids); got != "31805062ef66cfde" {
		t.Fatalf("id_hash mismatch: got %s want 31805062ef66cfde", got)
	}
}

func TestReuseStateTristateAndEdgeCases(t *testing.T) {
	snap := map[string]any{"time_range": "T1", "scope": "all", "exclude_test": true}
	if st, stale := ComputeReuseState(snap, "T1", map[string]any{"scope": "all", "exclude_test": true}, nil); st != "exact" || stale {
		t.Fatalf("expected exact/false, got %s/%v", st, stale)
	}
	if st, stale := ComputeReuseState(snap, "T1", map[string]any{"scope": "all", "exclude_test": true, "cluster_id": "CLUSTER_02"}, nil); st != "narrowed" || stale {
		t.Fatalf("expected narrowed/false, got %s/%v", st, stale)
	}
	if st, stale := ComputeReuseState(snap, "T1", map[string]any{"scope": "all", "exclude_test": 1}, nil); st != "incompatible" || !stale {
		t.Fatalf("expected bool vs int incompatible, got %s/%v", st, stale)
	}
	if st, stale := ComputeReuseState(snap, "T1", map[string]any{"scope": "all", "exclude_test": true, "cluster_id": []string{"CLUSTER_02"}}, nil); st != "incompatible" || !stale {
		t.Fatalf("expected slice narrow value incompatible, got %s/%v", st, stale)
	}
	if st, stale := ComputeReuseState(snap, "T1", map[string]any{"scope": "all", "exclude_test": true, "cluster_id": "CLUSTER_02"}, map[string]bool{"category_code": true, "tag": true}); st != "incompatible" || !stale {
		t.Fatalf("expected missing cluster_id dim incompatible, got %s/%v", st, stale)
	}
}

func TestDerivedRefPreservesSnapshotAndBlocksStaleLaundering(t *testing.T) {
	store := NewMemoryStore(nil, 6)
	sid := "sess_derived"
	store.SyncMemory(SyncMemoryParams{
		SessionID: sid, Turn: 1,
		RequirementPatch: map[string]any{"goal": "t", "time_range": "T1", "filters": map[string]any{"scope": "all"}},
	})
	store.StoreDataset(sid, "data_explorer", []DatasetRow{
		{GroupID: "G1", CategoryCode: "CAT_SERVICE", Tags: []string{"服务问题"}, ClusterID: "CLUSTER_01"},
		{GroupID: "G2", CategoryCode: "CAT_PROCESS", Tags: []string{"流程问题"}, ClusterID: "CLUSTER_02"},
	}, nil, 1)

	derived := store.RetrieveMemory(RetrieveMemoryParams{
		SessionID: sid, Mode: "dataset", RefID: "ref_01", FilterTag: "服务问题", SaveAsRef: true, Turn: 2,
	})
	dRef := derived["derived_ref"].(map[string]any)
	if dRef["filters_snapshot"].(map[string]any)["tag"] != "服务问题" {
		t.Fatalf("derived ref missing tag snapshot: %v", dRef)
	}
	s2 := store.SyncMemory(SyncMemoryParams{
		SessionID: sid, Turn: 2, RequirementPatch: map[string]any{"filters": map[string]any{"tag": "流程问题"}},
	})
	hdr2 := s2["session_memory"].(map[string]any)["data_refs"].(map[string]any)["ref_02"].(map[string]any)
	if hdr2["reuse_state"] != "incompatible" || !hdr2["stale"].(bool) {
		t.Fatalf("expected ref_02 incompatible/stale on tag switch, got %v", hdr2)
	}

	store.SyncMemory(SyncMemoryParams{
		SessionID: sid, Turn: 3, RequirementPatch: map[string]any{"time_range": "T2", "filters": map[string]any{"tag": nil}},
	})
	staleDerived := store.RetrieveMemory(RetrieveMemoryParams{
		SessionID: sid, Mode: "dataset", RefID: "ref_01", AllowStale: true, SaveAsRef: true, Turn: 3,
	})
	dRef3 := staleDerived["derived_ref"].(map[string]any)
	if dRef3["filters_snapshot"].(map[string]any)["time_range"] != "T1" || dRef3["reuse_state"] != "incompatible" || !dRef3["stale"].(bool) {
		t.Fatalf("stale derived ref must remain incompatible/T1, got %v", dRef3)
	}
}

func TestNarrowedAutoFilterAndEmptyClusterIDGuard(t *testing.T) {
	store := NewMemoryStore(nil, 6)
	sid := "sess_narrow"
	store.SyncMemory(SyncMemoryParams{
		SessionID: sid, Turn: 1, RequirementPatch: map[string]any{"time_range": "T1", "filters": map[string]any{"scope": "all"}},
	})
	store.StoreDataset(sid, "data_explorer", []DatasetRow{
		{GroupID: "G1", CategoryCode: "CAT_SERVICE", Tags: []string{"服务问题"}, ClusterID: ""},
	}, nil, 1)
	store.StoreDataset(sid, "data_explorer", []DatasetRow{
		{GroupID: "G1", CategoryCode: "CAT_SERVICE", Tags: []string{"服务问题"}, ClusterID: "CLUSTER_01"},
		{GroupID: "G2", CategoryCode: "CAT_SERVICE", Tags: []string{"服务问题"}, ClusterID: "CLUSTER_02"},
	}, nil, 1)

	s2 := store.SyncMemory(SyncMemoryParams{
		SessionID: sid, Turn: 2, RequirementPatch: map[string]any{"filters": map[string]any{"cluster_id": "CLUSTER_01"}},
	})
	refs := s2["session_memory"].(map[string]any)["data_refs"].(map[string]any)
	if refs["ref_01"].(map[string]any)["reuse_state"] != "incompatible" {
		t.Fatalf("empty cluster_id ref must be incompatible")
	}
	if refs["ref_02"].(map[string]any)["reuse_state"] != "narrowed" {
		t.Fatalf("populated cluster_id ref must be narrowed")
	}
	autoRead := store.RetrieveMemory(RetrieveMemoryParams{SessionID: sid, Mode: "dataset", RefID: "ref_02", Turn: 2})
	if !autoRead["ok"].(bool) || autoRead["count"].(int) != 1 {
		t.Fatalf("expected auto-filtered count=1, got %v", autoRead)
	}
	conflict := store.RetrieveMemory(RetrieveMemoryParams{SessionID: sid, Mode: "dataset", RefID: "ref_02", FilterClusterID: "CLUSTER_02", Turn: 2})
	if conflict["ok"].(bool) || conflict["error_code"] != "FILTER_CONFLICT" {
		t.Fatalf("expected FILTER_CONFLICT, got %v", conflict)
	}
}

func TestSameTurnConclusionsAnd20TurnArchiving(t *testing.T) {
	store := NewMemoryStore(nil, 6)
	sid := "sess_long"
	a := "第一条同轮结论：流程问题 200 条。" + strings.Repeat("详情。", 40)
	b := "第二条同轮结论：服务问题 140 条。" + strings.Repeat("原因。", 40)
	store.SyncMemory(SyncMemoryParams{SessionID: sid, Turn: 1, ConclusionText: a, Refs: []string{"ref_01"}, Tags: []string{"TAG_01"}, TokenBudget: 200})
	store.SyncMemory(SyncMemoryParams{SessionID: sid, Turn: 1, ConclusionText: b, Refs: []string{"ref_01"}, Tags: []string{"TAG_01B"}, TokenBudget: 200})
	r1 := store.RetrieveMemory(RetrieveMemoryParams{SessionID: sid, Mode: "conclusion", RawKey: "raw_turn_1_1"})
	r2 := store.RetrieveMemory(RetrieveMemoryParams{SessionID: sid, Mode: "conclusion", RawKey: "raw_turn_1_2"})
	if r1["raw_text"] != a || r2["raw_text"] != b {
		t.Fatalf("same turn raw_key overwritten")
	}

	sid2 := "sess_20"
	for turn := 1; turn <= 20; turn++ {
		txt := fmt.Sprintf("第 %d 轮结论：核心指标波动 %d，关键词 KEYWORD_T%02d。", turn, turn*10, turn) + strings.Repeat("详细原因分析正文内容。", 20)
		res := store.SyncMemory(SyncMemoryParams{
			SessionID: sid2, Turn: turn, ConclusionText: txt, Refs: []string{"ref_01"}, Tags: []string{fmt.Sprintf("TAG_%02d", turn)}, TokenBudget: 1200,
		})
		if res["metrics"].(map[string]any)["current_memory_tokens"].(int) > 1200 {
			t.Fatalf("turn %d exceeded budget 1200", turn)
		}
	}
	mem := store.BuildSessionMemory(sid2)
	if mem["archived_conclusion_count"].(int) < 12 {
		t.Fatalf("expected >=12 archived conclusions, got %v", mem["archived_conclusion_count"])
	}
	byKw := store.RetrieveMemory(RetrieveMemoryParams{SessionID: sid2, Mode: "conclusion", Keyword: "KEYWORD_T01"})
	matches := byKw["matches"].([]any)
	if len(matches) != 1 || !matches[0].(map[string]any)["archived"].(bool) {
		t.Fatalf("expected archived match for KEYWORD_T01, got %v", byKw)
	}
	t1 := 1
	byTurn := store.RetrieveMemory(RetrieveMemoryParams{SessionID: sid2, Mode: "conclusion", FilterTurn: &t1})
	if len(byTurn["matches"].([]any)) != 1 {
		t.Fatalf("expected 1 match for turn 1, got %v", byTurn)
	}
}

func TestMaxActiveRefsArchivingPreservesRetrieval(t *testing.T) {
	store := NewMemoryStore(nil, 6)
	sid := "sess_cap"
	store.SyncMemory(SyncMemoryParams{
		SessionID: sid, Turn: 1,
		RequirementPatch: map[string]any{"goal": "cap test", "time_range": "T1", "filters": map[string]any{"scope": "all"}},
	})
	for i := 1; i <= 8; i++ {
		res := store.StoreDataset(sid, "data_explorer", []DatasetRow{
			{GroupID: fmt.Sprintf("GRP-CAP-%03d", i), CategoryCode: "CAT_SERVICE", Tags: []string{"服务问题"}, ClusterID: "CLUSTER_02"},
		}, nil, i)
		if !res["ok"].(bool) {
			t.Fatalf("store ref %d failed", i)
		}
	}
	mem := store.BuildSessionMemory(sid)
	if len(mem["data_refs"].(map[string]any)) != 6 || mem["archived_ref_count"].(int) != 2 {
		t.Fatalf("expected 6 active / 2 archived, got %v", mem)
	}
	read := store.RetrieveMemory(RetrieveMemoryParams{SessionID: sid, Mode: "dataset", RefID: "ref_01", ConsumerAgent: "quality_inspector"})
	if !read["ok"].(bool) || read["count"].(int) != 1 {
		t.Fatalf("expected archived ref_01 retrievable, got %v", read)
	}
}

func TestIntegrityBlockingAndGroupByValidation(t *testing.T) {
	store := NewMemoryStore(nil, 6)
	sid := "sess_err"
	bad := store.StoreDataset(sid, "data_explorer", []DatasetRow{
		{GroupID: "", CategoryCode: "CAT_SERVICE", Tags: []string{"服务问题"}},
	}, nil, 1)
	if bad["ok"].(bool) || !bad["blocked"].(bool) || bad["error_code"] != "INTEGRITY_INVALID_ROW" {
		t.Fatalf("expected invalid row block, got %v", bad)
	}
	store.StoreDataset(sid, "data_explorer", []DatasetRow{
		{GroupID: "GRP-1", CategoryCode: "CAT_SERVICE", Tags: []string{"服务问题"}, ClusterID: "CLUSTER_01"},
		{GroupID: "GRP-2", CategoryCode: "CAT_SERVICE", Tags: []string{"服务问题"}, ClusterID: "CLUSTER_01"},
	}, nil, 1)
	store.CorruptRowTagForTest(sid, "ref_01")
	tampered := store.RetrieveMemory(RetrieveMemoryParams{SessionID: sid, Mode: "dataset", RefID: "ref_01"})
	if tampered["ok"].(bool) || !tampered["blocked"].(bool) || tampered["error_code"] != "INTEGRITY_CHECKSUM_MISMATCH" {
		t.Fatalf("expected tag tamper checksum block, got %v", tampered)
	}
	store.StoreDataset(sid, "data_explorer", []DatasetRow{
		{GroupID: "GRP-3", CategoryCode: "CAT_SERVICE", Tags: []string{"服务问题"}, ClusterID: "CLUSTER_01"},
	}, nil, 1)
	badGB := store.RetrieveMemory(RetrieveMemoryParams{SessionID: sid, Mode: "dataset", RefID: "ref_02", GroupBy: "unknown_col"})
	if badGB["ok"].(bool) || badGB["error_code"] != "INVALID_GROUP_BY" {
		t.Fatalf("expected INVALID_GROUP_BY, got %v", badGB)
	}
}

func TestStdioJSONRPCProtocolCompliance(t *testing.T) {
	srv := NewMcpServer(nil)
	in := strings.Join([]string{
		`{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}`,
		`{"jsonrpc":"2.0","method":"notifications/initialized"}`,
		`{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":99}}`,
		`{"jsonrpc":"2.0","id":2,"method":"ping"}`,
		`{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}`,
		`[]`,
		`{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sync_memory","arguments":{"session_id":"s1","turn":"turn_one"}}}`,
		`{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"store_dataset","arguments":{"session_id":"","source":"data_explorer","rows":[]}}}`,
	}, "\n") + "\n"
	var out bytes.Buffer
	if err := srv.ServeStdio(strings.NewReader(in), &out); err != nil {
		t.Fatalf("serve stdio: %v", err)
	}
	lines := strings.Split(strings.TrimSpace(out.String()), "\n")
	if len(lines) != 6 {
		t.Fatalf("expected 6 responses (2 silent notifications), got %d: %s", len(lines), out.String())
	}
	var pingResp, arrResp, badTurnResp, badSidResp map[string]any
	_ = json.Unmarshal([]byte(lines[1]), &pingResp)
	_ = json.Unmarshal([]byte(lines[3]), &arrResp)
	_ = json.Unmarshal([]byte(lines[4]), &badTurnResp)
	_ = json.Unmarshal([]byte(lines[5]), &badSidResp)
	if pingResp["id"].(float64) != 2 || len(pingResp["result"].(map[string]any)) != 0 {
		t.Fatalf("unexpected ping response: %v", pingResp)
	}
	if int(arrResp["error"].(map[string]any)["code"].(float64)) != -32600 {
		t.Fatalf("expected -32600 for [], got %v", arrResp)
	}
	if int(badTurnResp["error"].(map[string]any)["code"].(float64)) != -32602 {
		t.Fatalf("expected -32602 for string turn, got %v", badTurnResp)
	}
	if int(badSidResp["error"].(map[string]any)["code"].(float64)) != -32602 {
		t.Fatalf("expected -32602 for empty session_id, got %v", badSidResp)
	}
}
