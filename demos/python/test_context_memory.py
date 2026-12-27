#!/usr/bin/env python3
"""Unit and stdio transport regression tests for Python Context Memory MCP implementation."""

from __future__ import annotations

import json
import subprocess
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from benchmark_8turns import load_fixture, run_mcp_8turns
from context_memory_mcp import (
    McpServer,
    MemoryStore,
    compute_id_hash,
    compute_reuse_state,
)


class ContextMemoryTest(unittest.TestCase):
    def test_id_hash_matches_fixture(self) -> None:
        fixture = load_fixture()
        h = compute_id_hash([r["group_id"] for r in fixture["dataset_t1"]])
        self.assertEqual(h, "31805062ef66cfde")

    def test_reuse_state_tristate_and_edge_cases(self) -> None:
        snap = {"time_range": "T1", "scope": "all", "exclude_test": True}
        self.assertEqual(
            compute_reuse_state(snap, "T1", {"scope": "all", "exclude_test": True}),
            ("exact", False),
        )
        self.assertEqual(
            compute_reuse_state(
                snap,
                "T1",
                {"scope": "all", "exclude_test": True, "cluster_id": "CLUSTER_02"},
            ),
            ("narrowed", False),
        )
        # Bool vs int must not match in Python (True != 1)
        self.assertEqual(
            compute_reuse_state(snap, "T1", {"scope": "all", "exclude_test": 1}),
            ("incompatible", True),
        )
        # List value for narrowed dimension is incompatible
        self.assertEqual(
            compute_reuse_state(
                snap,
                "T1",
                {"scope": "all", "exclude_test": True, "cluster_id": ["CLUSTER_02"]},
            ),
            ("incompatible", True),
        )
        # Missing cluster_id column in available_dimensions prevents narrowing on cluster_id
        self.assertEqual(
            compute_reuse_state(
                snap,
                "T1",
                {"scope": "all", "exclude_test": True, "cluster_id": "CLUSTER_02"},
                available_dimensions={"category_code", "tag"},
            ),
            ("incompatible", True),
        )

    def test_derived_ref_preserves_snapshot_and_blocks_stale_laundering(self) -> None:
        store = MemoryStore()
        sid = "sess_derived"
        store.sync_memory(
            session_id=sid,
            turn=1,
            requirement_patch={"goal": "t", "time_range": "T1", "filters": {"scope": "all"}},
        )
        store.store_dataset(
            session_id=sid,
            source="data_explorer",
            rows=[
                {"group_id": "G1", "category_code": "CAT_SERVICE", "tags": ["服务问题"], "cluster_id": "CLUSTER_01", "metrics": {}},
                {"group_id": "G2", "category_code": "CAT_PROCESS", "tags": ["流程问题"], "cluster_id": "CLUSTER_02", "metrics": {}},
            ],
            turn=1,
        )
        # Counterexample 1: derive with filter_tag=服务问题, then switch session filter to tag=流程问题
        derived = store.retrieve_memory(
            session_id=sid, mode="dataset", ref_id="ref_01", filter_tag="服务问题", save_as_ref=True, turn=2
        )
        self.assertTrue(derived["ok"])
        self.assertEqual(derived["derived_ref"]["filters_snapshot"]["tag"], "服务问题")
        sync_conflict = store.sync_memory(
            session_id=sid, turn=2, requirement_patch={"filters": {"tag": "流程问题"}}
        )
        hdr2 = sync_conflict["session_memory"]["data_refs"]["ref_02"]
        self.assertEqual(hdr2["reuse_state"], "incompatible")
        self.assertTrue(hdr2["stale"])

        # Counterexample 2: switch time_range to T2, derive from stale ref_01 with allow_stale=True
        store.sync_memory(
            session_id=sid, turn=3, requirement_patch={"time_range": "T2", "filters": {"tag": None}}
        )
        stale_derived = store.retrieve_memory(
            session_id=sid, mode="dataset", ref_id="ref_01", allow_stale=True, save_as_ref=True, turn=3
        )
        self.assertTrue(stale_derived["ok"])
        self.assertEqual(stale_derived["derived_ref"]["filters_snapshot"]["time_range"], "T1")
        self.assertEqual(stale_derived["derived_ref"]["reuse_state"], "incompatible")
        self.assertTrue(stale_derived["derived_ref"]["stale"])

    def test_narrowed_auto_filter_and_empty_cluster_id_guard(self) -> None:
        store = MemoryStore()
        sid = "sess_narrow"
        store.sync_memory(
            session_id=sid, turn=1, requirement_patch={"time_range": "T1", "filters": {"scope": "all"}}
        )
        # Dataset with empty cluster_id cannot be narrowed on cluster_id
        store.store_dataset(
            session_id=sid,
            source="data_explorer",
            rows=[{"group_id": "G1", "category_code": "CAT_SERVICE", "tags": ["服务问题"], "cluster_id": "", "metrics": {}}],
            turn=1,
        )
        # Dataset with valid cluster_id CAN be narrowed and auto-filtered
        store.store_dataset(
            session_id=sid,
            source="data_explorer",
            rows=[
                {"group_id": "G1", "category_code": "CAT_SERVICE", "tags": ["服务问题"], "cluster_id": "CLUSTER_01", "metrics": {}},
                {"group_id": "G2", "category_code": "CAT_SERVICE", "tags": ["服务问题"], "cluster_id": "CLUSTER_02", "metrics": {}},
            ],
            turn=1,
        )
        s2 = store.sync_memory(session_id=sid, turn=2, requirement_patch={"filters": {"cluster_id": "CLUSTER_01"}})
        self.assertEqual(s2["session_memory"]["data_refs"]["ref_01"]["reuse_state"], "incompatible")
        self.assertEqual(s2["session_memory"]["data_refs"]["ref_02"]["reuse_state"], "narrowed")
        # Reading ref_02 without explicit filter_cluster_id must auto-filter to CLUSTER_01
        auto_read = store.retrieve_memory(session_id=sid, mode="dataset", ref_id="ref_02", turn=2)
        self.assertTrue(auto_read["ok"])
        self.assertEqual(auto_read["count"], 1)
        self.assertEqual(auto_read["rows"][0]["group_id"], "G1")
        # Passing conflicting cluster_id must block
        conflict = store.retrieve_memory(
            session_id=sid, mode="dataset", ref_id="ref_02", filter_cluster_id="CLUSTER_02", turn=2
        )
        self.assertFalse(conflict["ok"])
        self.assertEqual(conflict["error_code"], "FILTER_CONFLICT")

    def test_same_turn_multiple_conclusions_no_raw_key_overwrite(self) -> None:
        store = MemoryStore()
        sid = "sess_same_turn"
        text_a = "第一条同轮结论：流程问题 200 条。" + ("补充分析详情。" * 40)
        text_b = "第二条同轮结论：服务问题 140 条。" + ("补充原因细节。" * 40)
        store.sync_memory(session_id=sid, turn=1, conclusion_text=text_a, refs=["ref_01"], tags=["流程问题"], token_budget=200)
        res = store.sync_memory(session_id=sid, turn=1, conclusion_text=text_b, refs=["ref_01"], tags=["服务问题"], token_budget=200)
        concs = res["session_memory"]["conclusions"]
        keys = [c["raw_key"] for c in concs]
        self.assertEqual(len(set(keys)), len(keys))
        r1 = store.retrieve_memory(session_id=sid, mode="conclusion", raw_key="raw_turn_1_1")
        r2 = store.retrieve_memory(session_id=sid, mode="conclusion", raw_key="raw_turn_1_2")
        self.assertEqual(r1["raw_text"], text_a)
        self.assertEqual(r2["raw_text"], text_b)

    def test_long_20_turns_archives_conclusions_within_budget(self) -> None:
        store = MemoryStore(max_active_conclusions=8)
        sid = "sess_20turns"
        for t in range(1, 21):
            text = f"第 {t} 轮结论：核心指标波动 {t * 10}，涉及特定关键词 KEYWORD_T{t:02d}。" + ("详细原因分析正文内容。" * 20)
            res = store.sync_memory(
                session_id=sid, turn=t, conclusion_text=text, refs=["ref_01"], tags=[f"TAG_{t:02d}"], token_budget=1200
            )
            self.assertLessEqual(res["metrics"]["current_memory_tokens"], 1200)
            self.assertLessEqual(len(res["session_memory"]["conclusions"]), 8)

        mem = store.build_session_memory(sid)
        self.assertGreaterEqual(mem["archived_conclusion_count"], 12)
        # Archived Turn 1 must still be searchable by raw_key, keyword, tag, and turn
        by_key = store.retrieve_memory(session_id=sid, mode="conclusion", raw_key="raw_turn_1_1")
        self.assertTrue(by_key["ok"] and "KEYWORD_T01" in by_key["raw_text"])
        by_kw = store.retrieve_memory(session_id=sid, mode="conclusion", keyword="KEYWORD_T01")
        self.assertTrue(by_kw["ok"] and len(by_kw["matches"]) == 1 and by_kw["matches"][0]["archived"] is True)
        by_tag = store.retrieve_memory(session_id=sid, mode="conclusion", tag="TAG_01")
        self.assertTrue(by_tag["ok"] and len(by_tag["matches"]) == 1)
        by_turn = store.retrieve_memory(session_id=sid, mode="conclusion", filter_turn=1)
        self.assertTrue(by_turn["ok"] and len(by_turn["matches"]) == 1)

    def test_max_active_refs_archiving_preserves_retrieval(self) -> None:
        store = MemoryStore(max_active_refs=6)
        sid = "sess_cap"
        store.sync_memory(
            session_id=sid,
            turn=1,
            requirement_patch={"goal": "cap test", "time_range": "T1", "filters": {"scope": "all"}},
        )
        for i in range(1, 9):
            res = store.store_dataset(
                session_id=sid,
                source="data_explorer",
                rows=[
                    {
                        "group_id": f"GRP-CAP-{i:03d}",
                        "category_code": "CAT_SERVICE",
                        "tags": ["服务问题"],
                        "cluster_id": "CLUSTER_02",
                        "metrics": {"score": 4.0, "metric_a": 50, "metric_b": 100},
                    }
                ],
                turn=i,
            )
            self.assertTrue(res["ok"])

        mem = store.build_session_memory(sid)
        self.assertEqual(len(mem["data_refs"]), 6)
        self.assertEqual(mem["archived_ref_count"], 2)
        archived_read = store.retrieve_memory(
            session_id=sid, mode="dataset", ref_id="ref_01", consumer_agent="quality_inspector"
        )
        self.assertTrue(archived_read["ok"] and archived_read["count"] == 1)

    def test_integrity_blocks_invalid_row_delete_and_tag_tamper(self) -> None:
        store = MemoryStore()
        sid = "sess_err"
        bad = store.store_dataset(
            session_id=sid,
            source="data_explorer",
            rows=[{"group_id": "", "category_code": "CAT_SERVICE", "tags": ["服务问题"]}],
        )
        self.assertFalse(bad["ok"])
        self.assertTrue(bad["blocked"])
        self.assertEqual(bad["error_code"], "INTEGRITY_INVALID_ROW")

        store.store_dataset(
            session_id=sid,
            source="data_explorer",
            rows=[
                {"group_id": "GRP-1", "category_code": "CAT_SERVICE", "tags": ["服务问题"], "cluster_id": "CLUSTER_01", "metrics": {}},
                {"group_id": "GRP-2", "category_code": "CAT_SERVICE", "tags": ["服务问题"], "cluster_id": "CLUSTER_01", "metrics": {}},
            ],
        )
        # Tamper tag only (count and group_id unchanged) -> must trigger record_hash mismatch
        store.corrupt_row_tag_for_test(sid, "ref_01")
        tag_tampered = store.retrieve_memory(session_id=sid, mode="dataset", ref_id="ref_01")
        self.assertFalse(tag_tampered["ok"])
        self.assertTrue(tag_tampered["blocked"])
        self.assertEqual(tag_tampered["error_code"], "INTEGRITY_CHECKSUM_MISMATCH")

        # Unknown group_by must return INVALID_GROUP_BY instead of falling back
        store.store_dataset(
            session_id=sid,
            source="data_explorer",
            rows=[{"group_id": "GRP-3", "category_code": "CAT_SERVICE", "tags": ["服务问题"], "cluster_id": "CLUSTER_01", "metrics": {}}],
        )
        bad_gb = store.retrieve_memory(session_id=sid, mode="dataset", ref_id="ref_02", group_by="unknown_col")
        self.assertFalse(bad_gb["ok"])
        self.assertEqual(bad_gb["error_code"], "INVALID_GROUP_BY")

    def test_8turn_benchmark_assertions(self) -> None:
        fixture = load_fixture()
        result = run_mcp_8turns(fixture)
        self.assertEqual(result["overflow_failure_rate"], 0.0)
        self.assertEqual(result["id_retention_rate"], 1.0)
        self.assertEqual(result["tag_integrity_rate"], 1.0)
        self.assertEqual(result["cross_agent_completeness"], 1.0)
        self.assertEqual(result["effective_turns"], 8)
        self.assertEqual(result["followup_reference_accuracy"], 1.0)

    def test_stdio_jsonrpc_protocol_compliance(self) -> None:
        script = str(Path(__file__).resolve().parent / "context_memory_mcp.py")
        requests = [
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            {"jsonrpc": "2.0", "method": "notifications/cancelled", "params": {"requestId": 99}},
            {"jsonrpc": "2.0", "id": 2, "method": "ping"},
            {"jsonrpc": "2.0", "id": 3, "method": "tools/list", "params": {}},
            [],  # top-level non-object -> -32600
            {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {"name": "sync_memory", "arguments": {"session_id": "s1", "turn": "turn_one"}}},  # bad type -> -32602
            {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": "store_dataset", "arguments": {"session_id": "", "source": "data_explorer", "rows": []}}},  # empty session_id -> -32602
        ]
        stdin_payload = "\n".join(json.dumps(r, ensure_ascii=False) for r in requests) + "\n"
        proc = subprocess.run(
            [sys.executable, script],
            input=stdin_payload,
            text=True,
            capture_output=True,
            check=True,
        )
        lines = [json.loads(line) for line in proc.stdout.strip().splitlines() if line.strip()]
        # 2 notifications must produce NO output -> 6 responses total
        self.assertEqual(len(lines), 6)
        self.assertEqual(lines[0]["id"], 1)
        self.assertEqual(lines[1], {"jsonrpc": "2.0", "id": 2, "result": {}})
        self.assertEqual(len(lines[2]["result"]["tools"]), 3)
        self.assertEqual(lines[3]["error"]["code"], -32600)
        self.assertEqual(lines[4]["error"]["code"], -32602)
        self.assertEqual(lines[5]["error"]["code"], -32602)


if __name__ == "__main__":
    unittest.main()
