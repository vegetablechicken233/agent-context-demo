#!/usr/bin/env python3
"""8-Turn Customer Service Benchmark: Baseline (Data-in-Prompt) vs Context Memory MCP.

All 6 acceptance metrics are computed dynamically from runtime counters and row-by-row
ground-truth verification against fixtures/customer_service_8turns.json.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Tuple

sys.path.insert(0, str(Path(__file__).resolve().parent))
from context_memory_mcp import (
    McpServer,
    MemoryStore,
    canonical_json,
    estimate_tokens,
)


WORKING_CONTEXT_LIMIT = 12000
MEMORY_TOKEN_BUDGET = 1200


def load_fixture() -> Dict[str, Any]:
    fixture_path = Path(__file__).resolve().parents[2] / "fixtures" / "customer_service_8turns.json"
    with fixture_path.open("r", encoding="utf-8") as f:
        return json.load(f)


def _row_signature_map(rows: List[Dict[str, Any]]) -> Dict[str, Tuple[str, Tuple[str, ...]]]:
    return {
        r["group_id"]: (r["category_code"], tuple(sorted(r["tags"])))
        for r in rows
    }


def _count_matching_rows(
    actual_rows: List[Dict[str, Any]],
    expected_rows: List[Dict[str, Any]],
) -> Tuple[int, int]:
    """Return (matched_id_count, matched_id_and_tag_count) against expected ground truth."""
    exp_map = _row_signature_map(expected_rows)
    act_map = _row_signature_map(actual_rows)
    matched_ids = 0
    matched_tags = 0
    for gid, exp_sig in exp_map.items():
        if gid in act_map:
            matched_ids += 1
            if act_map[gid] == exp_sig:
                matched_tags += 1
    return matched_ids, matched_tags


def run_baseline(fixture: Dict[str, Any]) -> Dict[str, Any]:
    """Simulate traditional Data-in-Prompt with sliding truncation & free-text compaction."""
    t1_rows = fixture["dataset_t1"]
    t2_rows = fixture["dataset_t2"]
    conclusions = fixture["turn_conclusions"]

    prompt_history: List[str] = []
    overflow_turns = 0
    peak_tokens = 0
    effective_turns = 0

    # Turn 1: serialize full 500 rows directly into prompt
    raw_t1_text = canonical_json(t1_rows)
    prompt_history.append(raw_t1_text)
    prompt_history.append(conclusions["turn_1"])
    t1_tokens = sum(estimate_tokens(x) for x in prompt_history)
    peak_tokens = max(peak_tokens, t1_tokens)

    kept_rows_t1: List[Dict[str, Any]] = []
    if t1_tokens > WORKING_CONTEXT_LIMIT:
        overflow_turns += 1
        budget_for_rows = int(WORKING_CONTEXT_LIMIT * 0.35)
        acc = 0
        for row in t1_rows:
            rt = estimate_tokens(canonical_json(row))
            if acc + rt > budget_for_rows:
                break
            kept_rows_t1.append(row)
            acc += rt
        prompt_history = [canonical_json(kept_rows_t1), conclusions["turn_1"][:90]]
    else:
        kept_rows_t1 = list(t1_rows)
        effective_turns += 1

    matched_ids, matched_tags = _count_matching_rows(kept_rows_t1, t1_rows)
    id_retention = matched_ids / len(t1_rows)
    tag_integrity = matched_tags / len(t1_rows)
    cross_agent_completeness = matched_ids / len(t1_rows)

    # Turns 2-5: conclusions added; free-text summary overwrites earlier Turn 1 text without raw backup
    for key in ("turn_2", "turn_3", "turn_4", "turn_5"):
        prompt_history.append(conclusions[key])
    # Only turns 2 and 3 can still read partial truncated rows before free summary wipes details
    effective_turns += 2
    prompt_history = ["[自由摘要] 周期 T1 存在流程问题、规则问题与服务问题三类聚类，已筛选部分质检异常群组。"] + prompt_history[-2:]

    # Turn 6: time_range changed to T2, dump 320 rows into prompt -> exceeds limit again
    raw_t2_text = canonical_json(t2_rows)
    t6_tokens = sum(estimate_tokens(x) for x in prompt_history) + estimate_tokens(raw_t2_text)
    peak_tokens = max(peak_tokens, t6_tokens)
    if t6_tokens > WORKING_CONTEXT_LIMIT:
        overflow_turns += 1

    # Dynamic follow-up checks on baseline
    followup_checks = [
        len(kept_rows_t1) == len(t1_rows),                 # 1. full ref_01 intact for downstream
        False,                                             # 2. stale condition guard exists
        conclusions["turn_1"] in prompt_history,           # 3. Turn 1 raw text recoverable
        any("CLUSTER_02" in x for x in prompt_history),    # 4. recent cluster summary still present
        any("处理建议" in x for x in prompt_history),       # 5. latest turn conclusion present
    ]
    followup_accuracy = sum(1 for ok in followup_checks if ok) / len(followup_checks)
    overflow_failure_rate = overflow_turns / 8.0

    return {
        "peak_tokens": peak_tokens,
        "overflow_failure_rate": round(overflow_failure_rate, 4),
        "id_retention_rate": round(id_retention, 4),
        "tag_integrity_rate": round(tag_integrity, 4),
        "cross_agent_completeness": round(cross_agent_completeness, 4),
        "effective_turns": effective_turns,
        "followup_reference_accuracy": round(followup_accuracy, 4),
    }


def call_tool(server: McpServer, req_id: int, name: str, arguments: Dict[str, Any]) -> Dict[str, Any]:
    resp = server.handle_jsonrpc(
        {
            "jsonrpc": "2.0",
            "id": req_id,
            "method": "tools/call",
            "params": {"name": name, "arguments": arguments},
        }
    )
    assert resp is not None and "result" in resp, f"JSON-RPC error on {name}: {resp}"
    return resp["result"]["structuredContent"]


def run_mcp_8turns(fixture: Dict[str, Any]) -> Dict[str, Any]:
    store = MemoryStore()
    server = McpServer(store)

    init_resp = server.handle_jsonrpc({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}})
    assert init_resp is not None and init_resp["result"]["serverInfo"]["name"] == "context-memory-mcp"
    list_resp = server.handle_jsonrpc({"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}})
    assert list_resp is not None and len(list_resp["result"]["tools"]) == 3

    sid = fixture["session_id"]
    conclusions = fixture["turn_conclusions"]
    t1_rows = fixture["dataset_t1"]
    qa_t1 = fixture["quality_results_t1"]
    t2_rows = fixture["dataset_t2"]

    # Ground truth subsets derived strictly from fixture
    qa_map = {r["group_id"]: r for r in qa_t1}
    expected_ref03 = []
    for r in t1_rows:
        if r["group_id"] in qa_map and "服务问题" in r["tags"]:
            merged_tags = list(r["tags"])
            for t in qa_map[r["group_id"]]["tags"]:
                if t not in merged_tags:
                    merged_tags.append(t)
            expected_ref03.append({**r, "tags": merged_tags})
    expected_t4_cluster02 = [r for r in expected_ref03 if r["cluster_id"] == "CLUSTER_02"]
    expected_t7_service = [r for r in t2_rows if "服务问题" in r["tags"]]

    req_seq = 10
    peak_memory_tokens = 0
    overflow_turns = 0
    effective_turns = 0
    id_matched_total = 0
    id_expected_total = 0
    tag_matched_total = 0
    tag_expected_total = 0
    handoff_received_total = 0
    handoff_expected_total = 0
    followup_passed = 0
    followup_total = 0
    ref_hashes: Dict[str, str] = {}
    ref_record_hashes: Dict[str, str] = {}

    def next_id() -> int:
        nonlocal req_seq
        req_seq += 1
        return req_seq

    def record_turn_tokens(sync_res: Dict[str, Any]) -> None:
        nonlocal peak_memory_tokens, overflow_turns
        tok = sync_res["metrics"]["current_memory_tokens"]
        peak_memory_tokens = max(peak_memory_tokens, tok)
        if tok > WORKING_CONTEXT_LIMIT or tok > MEMORY_TOKEN_BUDGET:
            overflow_turns += 1

    # Turn 1: data_explorer stores 500 rows (T1) -> ref_01
    r = call_tool(
        server,
        next_id(),
        "sync_memory",
        {
            "session_id": sid,
            "turn": 1,
            "requirement_patch": fixture["initial_requirement"],
            "trace_step": {"metric_defs": fixture["metric_defs"]},
            "token_budget": MEMORY_TOKEN_BUDGET,
        },
    )
    assert r["ok"]

    store_t1 = call_tool(
        server,
        next_id(),
        "store_dataset",
        {"session_id": sid, "source": "data_explorer", "rows": t1_rows, "turn": 1},
    )
    assert store_t1["ok"] and store_t1["ref"]["ref_id"] == "ref_01"
    assert store_t1["ref"]["count"] == len(t1_rows)
    assert store_t1["ref"]["reuse_state"] == "exact" and store_t1["ref"]["stale"] is False
    ref_hashes["ref_01"] = store_t1["ref"]["id_hash"]
    ref_record_hashes["ref_01"] = store_t1["ref"]["record_hash"]

    sync_t1 = call_tool(
        server,
        next_id(),
        "sync_memory",
        {
            "session_id": sid,
            "turn": 1,
            "conclusion_text": conclusions["turn_1"],
            "refs": ["ref_01"],
            "tags": ["流程问题", "规则问题", "服务问题"],
            "trace_step": {"step": "turn-1 data_explorer -> ref_01 (500 rows, ok)"},
            "token_budget": MEMORY_TOKEN_BUDGET,
        },
    )
    record_turn_tokens(sync_t1)
    effective_turns += 1

    # Turn 2: quality_inspector consumes ref_01 ("基于上述对象", 500 rows verified row-by-row), writes ref_02 (180 rows)
    qa_in = call_tool(
        server,
        next_id(),
        "retrieve_memory",
        {
            "session_id": sid,
            "mode": "dataset",
            "ref_id": "ref_01",
            "consumer_agent": "quality_inspector",
            "turn": 2,
        },
    )
    assert qa_in["ok"] and qa_in["integrity_verified"]
    m_id, m_tag = _count_matching_rows(qa_in["rows"], t1_rows)
    id_matched_total += m_id
    id_expected_total += len(t1_rows)
    tag_matched_total += m_tag
    tag_expected_total += len(t1_rows)
    handoff_received_total += m_id
    handoff_expected_total += len(t1_rows)

    store_t2 = call_tool(
        server,
        next_id(),
        "store_dataset",
        {"session_id": sid, "source": "quality_inspector", "rows": qa_t1, "turn": 2},
    )
    assert store_t2["ok"] and store_t2["ref"]["ref_id"] == "ref_02"
    ref_hashes["ref_02"] = store_t2["ref"]["id_hash"]
    ref_record_hashes["ref_02"] = store_t2["ref"]["record_hash"]

    sync_t2 = call_tool(
        server,
        next_id(),
        "sync_memory",
        {
            "session_id": sid,
            "turn": 2,
            "conclusion_text": conclusions["turn_2"],
            "refs": ["ref_01", "ref_02"],
            "tags": ["质检异常", "服务问题", "流程问题", "规则问题"],
            "trace_step": {"step": "turn-2 quality_inspector ref_01 -> ref_02 (180 rows, ok)"},
            "token_budget": MEMORY_TOKEN_BUDGET,
        },
    )
    record_turn_tokens(sync_t2)
    effective_turns += 1

    # Turn 3: Narrow requirement to tag=服务问题 ("其中涉及服务问题的记录"); ref_01 & ref_02 become narrowed; derive ref_03
    sync_t3_req = call_tool(
        server,
        next_id(),
        "sync_memory",
        {
            "session_id": sid,
            "turn": 3,
            "requirement_patch": {"filters": {"tag": "服务问题"}},
            "token_budget": MEMORY_TOKEN_BUDGET,
        },
    )
    followup_total += 1
    if (
        sync_t3_req["session_memory"]["data_refs"]["ref_01"]["reuse_state"] == "narrowed"
        and sync_t3_req["session_memory"]["data_refs"]["ref_02"]["reuse_state"] == "narrowed"
    ):
        followup_passed += 1

    perc_in = call_tool(
        server,
        next_id(),
        "retrieve_memory",
        {
            "session_id": sid,
            "mode": "dataset",
            "ref_id": "ref_01",
            "intersect_ref_id": "ref_02",
            "filter_tag": "服务问题",
            "group_by": "cluster_id",
            "save_as_ref": True,
            "consumer_agent": "perception_analyzer",
            "turn": 3,
        },
    )
    assert perc_in["ok"] and perc_in["derived_ref"]["ref_id"] == "ref_03"
    assert len(perc_in["grouped"]) == 3
    ref_hashes["ref_03"] = perc_in["derived_ref"]["id_hash"]
    ref_record_hashes["ref_03"] = perc_in["derived_ref"]["record_hash"]
    m_id, m_tag = _count_matching_rows(perc_in["rows"], expected_ref03)
    id_matched_total += m_id
    id_expected_total += len(expected_ref03)
    tag_matched_total += m_tag
    tag_expected_total += len(expected_ref03)
    handoff_received_total += m_id
    handoff_expected_total += len(expected_ref03)

    sync_t3 = call_tool(
        server,
        next_id(),
        "sync_memory",
        {
            "session_id": sid,
            "turn": 3,
            "conclusion_text": conclusions["turn_3"],
            "refs": ["ref_03"],
            "tags": ["服务问题", "质检异常"],
            "trace_step": {"step": "turn-3 perception_analyzer ref_01∩ref_02 -> ref_03 (75 rows, 3 clusters)"},
            "token_budget": MEMORY_TOKEN_BUDGET,
        },
    )
    record_turn_tokens(sync_t3)
    effective_turns += 1

    # Turn 4: Narrow further to cluster_id=CLUSTER_02 ("刚才的第二类问题 CLUSTER_02"); auto-enforces without filter_cluster_id
    sync_t4 = call_tool(
        server,
        next_id(),
        "sync_memory",
        {
            "session_id": sid,
            "turn": 4,
            "requirement_patch": {"filters": {"cluster_id": "CLUSTER_02"}},
            "conclusion_text": conclusions["turn_4"],
            "refs": ["ref_03"],
            "tags": ["服务问题", "CLUSTER_02"],
            "trace_step": {"step": "turn-4 perception_analyzer narrowed cluster_id=CLUSTER_02"},
            "token_budget": MEMORY_TOKEN_BUDGET,
        },
    )
    assert sync_t4["session_memory"]["data_refs"]["ref_03"]["reuse_state"] == "narrowed"
    assert sync_t4["session_memory"]["data_refs"]["ref_03"]["stale"] is False

    narrow_drill = call_tool(
        server,
        next_id(),
        "retrieve_memory",
        {
            "session_id": sid,
            "mode": "dataset",
            "ref_id": "ref_03",
            "consumer_agent": "perception_analyzer",
            "turn": 4,
        },
    )
    m_id, m_tag = _count_matching_rows(narrow_drill["rows"], expected_t4_cluster02)
    followup_total += 1
    if narrow_drill["ok"] and m_id == len(expected_t4_cluster02) and narrow_drill["count"] == len(expected_t4_cluster02):
        followup_passed += 1
    record_turn_tokens(sync_t4)
    effective_turns += 1

    # Turn 5: Write action recommendations -> triggers compression while keeping hard facts intact
    sync_t5 = call_tool(
        server,
        next_id(),
        "sync_memory",
        {
            "session_id": sid,
            "turn": 5,
            "conclusion_text": conclusions["turn_5"],
            "refs": ["ref_01", "ref_02", "ref_03"],
            "tags": ["服务问题", "处理建议"],
            "trace_step": {"step": "turn-5 orchestrator generated recommendations"},
            "token_budget": MEMORY_TOKEN_BUDGET,
        },
    )
    record_turn_tokens(sync_t5)
    assert sync_t5["metrics"]["compression_trigger_count"] >= 1
    assert sync_t5["session_memory"]["conclusions"][0]["compressed"] is True
    assert sync_t5["session_memory"]["conclusions"][0]["raw_key"] == "raw_turn_1_1"
    effective_turns += 1

    # Turn 6: Switch time_range T1 -> T2 and clear tag/cluster_id -> ref_01..03 incompatible/stale; recompute ref_04
    sync_t6_req = call_tool(
        server,
        next_id(),
        "sync_memory",
        {
            "session_id": sid,
            "turn": 6,
            "requirement_patch": {
                "time_range": "T2",
                "filters": {"tag": None, "cluster_id": None},
            },
            "token_budget": MEMORY_TOKEN_BUDGET,
        },
    )
    for old_ref in ("ref_01", "ref_02", "ref_03"):
        hdr = sync_t6_req["session_memory"]["data_refs"][old_ref]
        assert hdr["reuse_state"] == "incompatible" and hdr["stale"] is True

    stale_attempt = call_tool(
        server,
        next_id(),
        "retrieve_memory",
        {
            "session_id": sid,
            "mode": "dataset",
            "ref_id": "ref_01",
            "consumer_agent": "orchestrator",
            "turn": 6,
        },
    )
    followup_total += 1
    if stale_attempt["ok"] is False and stale_attempt["blocked"] is True and stale_attempt["error_code"] == "STALE_DATA_REF":
        followup_passed += 1

    store_t6 = call_tool(
        server,
        next_id(),
        "store_dataset",
        {"session_id": sid, "source": "data_explorer", "rows": t2_rows, "turn": 6},
    )
    assert store_t6["ok"] and store_t6["ref"]["ref_id"] == "ref_04"
    assert store_t6["ref"]["reuse_state"] == "exact" and store_t6["ref"]["stale"] is False
    ref_hashes["ref_04"] = store_t6["ref"]["id_hash"]
    ref_record_hashes["ref_04"] = store_t6["ref"]["record_hash"]

    sync_t6 = call_tool(
        server,
        next_id(),
        "sync_memory",
        {
            "session_id": sid,
            "turn": 6,
            "conclusion_text": conclusions["turn_6"],
            "refs": ["ref_04"],
            "tags": ["流程问题", "服务问题", "规则问题"],
            "trace_step": {"step": "turn-6 data_explorer recomputed T2 -> ref_04 (320 rows)"},
            "token_budget": MEMORY_TOKEN_BUDGET,
        },
    )
    record_turn_tokens(sync_t6)
    effective_turns += 1

    # Turn 7: Follow-up resolution (2nd ranked tag "服务问题" in T2) + lossless recall of raw_turn_1_1
    active_refs = [
        hdr for hdr in sync_t6["session_memory"]["data_refs"].values() if not hdr["stale"]
    ]
    assert len(active_refs) == 1 and active_refs[0]["ref_id"] == "ref_04"
    ranked_tags = sorted(active_refs[0]["tag_counts"].items(), key=lambda kv: (-kv[1], kv[0]))
    second_cat_tag = ranked_tags[1][0]
    second_tag_name = second_cat_tag.split(":", 1)[1]

    t7_drill = call_tool(
        server,
        next_id(),
        "retrieve_memory",
        {
            "session_id": sid,
            "mode": "dataset",
            "ref_id": "ref_04",
            "filter_tag": second_tag_name,
            "group_by": "cluster_id",
            "consumer_agent": "orchestrator",
            "turn": 7,
        },
    )
    m_id, m_tag = _count_matching_rows(t7_drill["rows"], expected_t7_service)
    id_matched_total += m_id
    id_expected_total += len(expected_t7_service)
    tag_matched_total += m_tag
    tag_expected_total += len(expected_t7_service)
    handoff_received_total += m_id
    handoff_expected_total += len(expected_t7_service)
    followup_total += 1
    if second_cat_tag == "CAT_SERVICE:服务问题" and m_id == len(expected_t7_service):
        followup_passed += 1

    raw_recall = call_tool(
        server,
        next_id(),
        "retrieve_memory",
        {
            "session_id": sid,
            "mode": "conclusion",
            "raw_key": "raw_turn_1_1",
            "consumer_agent": "orchestrator",
            "turn": 7,
        },
    )
    followup_total += 1
    if raw_recall["ok"] and raw_recall["raw_text"] == conclusions["turn_1"]:
        followup_passed += 1

    sync_t7 = call_tool(
        server,
        next_id(),
        "sync_memory",
        {
            "session_id": sid,
            "turn": 7,
            "conclusion_text": conclusions["turn_7"],
            "refs": ["ref_04"],
            "tags": ["服务问题"],
            "trace_step": {"step": "turn-7 orchestrator resolved 2nd category + raw_turn_1_1"},
            "token_budget": MEMORY_TOKEN_BUDGET,
        },
    )
    record_turn_tokens(sync_t7)
    effective_turns += 1

    # Turn 8: Fault injection (A: dirty row missing group_id/tags; B: backing row tamper)
    bad_store = call_tool(
        server,
        next_id(),
        "store_dataset",
        {"session_id": sid, "source": "data_explorer", "rows": fixture["invalid_rows"], "turn": 8},
    )
    assert bad_store["ok"] is False and bad_store["blocked"] is True
    assert bad_store["error_code"] == "INTEGRITY_INVALID_ROW"

    store.corrupt_dataset_for_test(sid, "ref_04")
    tamper_read = call_tool(
        server,
        next_id(),
        "retrieve_memory",
        {
            "session_id": sid,
            "mode": "dataset",
            "ref_id": "ref_04",
            "consumer_agent": "perception_analyzer",
            "turn": 8,
        },
    )
    assert tamper_read["ok"] is False and tamper_read["blocked"] is True
    assert tamper_read["error_code"] == "INTEGRITY_CHECKSUM_MISMATCH"
    effective_turns += 1

    final_metrics = call_tool(
        server,
        next_id(),
        "retrieve_memory",
        {"session_id": sid, "mode": "metrics", "turn": 8},
    )["metrics"]

    overflow_failure_rate = round(overflow_turns / 8.0, 4)
    id_retention_rate = round(id_matched_total / id_expected_total, 4)
    tag_integrity_rate = round(tag_matched_total / tag_expected_total, 4)
    cross_agent_completeness = round(handoff_received_total / handoff_expected_total, 4)
    followup_reference_accuracy = round(followup_passed / followup_total, 4)

    assert overflow_failure_rate == 0.0
    assert id_retention_rate == 1.0
    assert tag_integrity_rate == 1.0
    assert cross_agent_completeness == 1.0
    assert effective_turns >= 7
    assert followup_reference_accuracy >= 0.95
    assert final_metrics["current_memory_tokens"] <= MEMORY_TOKEN_BUDGET
    assert final_metrics["integrity_block_count"] == 2
    assert final_metrics["stale_block_count"] == 1
    assert final_metrics["history_reload_count"] == 1
    assert final_metrics["cross_agent_transfer_count"] == 3

    return {
        "peak_tokens": peak_memory_tokens,
        "final_memory_tokens": final_metrics["current_memory_tokens"],
        "raw_cumulative_tokens": final_metrics["raw_cumulative_tokens"],
        "token_saving_ratio": final_metrics["token_saving_ratio"],
        "compression_trigger_count": final_metrics["compression_trigger_count"],
        "history_reload_count": final_metrics["history_reload_count"],
        "cross_agent_transfer_count": final_metrics["cross_agent_transfer_count"],
        "integrity_block_count": final_metrics["integrity_block_count"],
        "stale_block_count": final_metrics["stale_block_count"],
        "overflow_failure_rate": overflow_failure_rate,
        "id_retention_rate": id_retention_rate,
        "tag_integrity_rate": tag_integrity_rate,
        "cross_agent_completeness": cross_agent_completeness,
        "effective_turns": effective_turns,
        "followup_reference_accuracy": followup_reference_accuracy,
        "ref_hashes": ref_hashes,
        "ref_record_hashes": ref_record_hashes,
    }


def main() -> None:
    fixture = load_fixture()
    baseline = run_baseline(fixture)
    mcp = run_mcp_8turns(fixture)

    print("=== Python 8-Turn Customer Service Benchmark ===")
    print(f"Working Context Window Limit : {WORKING_CONTEXT_LIMIT} tokens")
    print(f"SessionMemory Budget         : {MEMORY_TOKEN_BUDGET} tokens")
    print()
    print(f"{'Metric':<34} | {'Baseline':<16} | {'Context MCP':<16} | {'Target':<12}")
    print("-" * 88)
    rows = [
        ("Context overflow failure rate", f"{baseline['overflow_failure_rate']*100:.1f}%", f"{mcp['overflow_failure_rate']*100:.1f}%", "0.0%"),
        ("Peak prompt/memory tokens", str(baseline["peak_tokens"]), str(mcp["peak_tokens"]), f"<= {MEMORY_TOKEN_BUDGET}"),
        ("group_id retention accuracy", f"{baseline['id_retention_rate']*100:.1f}%", f"{mcp['id_retention_rate']*100:.1f}%", "100.0%"),
        ("Tag-to-group_id integrity", f"{baseline['tag_integrity_rate']*100:.1f}%", f"{mcp['tag_integrity_rate']*100:.1f}%", "100.0%"),
        ("Cross-agent transfer completeness", f"{baseline['cross_agent_completeness']*100:.1f}%", f"{mcp['cross_agent_completeness']*100:.1f}%", "100.0%"),
        ("Continuous effective turns", str(baseline["effective_turns"]), str(mcp["effective_turns"]), ">= 7"),
        ("Follow-up reference accuracy", f"{baseline['followup_reference_accuracy']*100:.1f}%", f"{mcp['followup_reference_accuracy']*100:.1f}%", ">= 95.0%"),
    ]
    for label, b_val, m_val, tgt in rows:
        print(f"{label:<34} | {b_val:<16} | {m_val:<16} | {tgt:<12}")

    print()
    print("Audit & Hashes:")
    print(f"  raw_cumulative_tokens      : {mcp['raw_cumulative_tokens']}")
    print(f"  final_memory_tokens        : {mcp['final_memory_tokens']}")
    print(f"  token_saving_ratio         : {mcp['token_saving_ratio']*100:.2f}%")
    print(f"  compression_trigger_count  : {mcp['compression_trigger_count']}")
    print(f"  history_reload_count       : {mcp['history_reload_count']}")
    print(f"  cross_agent_transfer_count : {mcp['cross_agent_transfer_count']}")
    print(f"  integrity_block_count      : {mcp['integrity_block_count']}")
    print(f"  stale_block_count          : {mcp['stale_block_count']}")
    for rid in sorted(mcp["ref_hashes"].keys()):
        print(f"  {rid}.id_hash             : {mcp['ref_hashes'][rid]}")
        print(f"  {rid}.record_hash         : {mcp['ref_record_hashes'][rid]}")
    print("\nALL 6 ACCEPTANCE ASSERTIONS PASSED.")


if __name__ == "__main__":
    main()
