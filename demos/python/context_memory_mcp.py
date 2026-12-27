#!/usr/bin/env python3
"""Context Memory MCP Server (Python Reference Implementation).

Implements:
- 1 resident SessionMemory JSON view (bounded by token budget, max_active_refs, max_active_conclusions)
- Sidecar storage: in-memory SQLite table for structured datasets + raw payload pool + archived conclusions + audit log
- 3 standard MCP JSON-RPC 2.0 tools: store_dataset, sync_memory, retrieve_memory
- Pluggable Summarizer interface (deterministic local default; optional OpenAI-compatible HTTP client)
"""

from __future__ import annotations

import hashlib
import json
import math
import os
import sqlite3
import sys
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Protocol, Set, Tuple


ALLOWED_NARROW_DIMENSIONS = frozenset({"cluster_id", "category_code", "tag"})
ALLOWED_GROUP_BY_FIELDS = frozenset({"category_code", "cluster_id", "tag", "group_id"})
DEFAULT_TOKEN_BUDGET = 1200
DEFAULT_MAX_ACTIVE_REFS = 6
DEFAULT_MAX_ACTIVE_CONCLUSIONS = 8
PROTOCOL_VERSION = "2024-11-05"


def _normalize_for_canonical(value: Any) -> Any:
    if isinstance(value, bool) or value is None or isinstance(value, (int, str)):
        return value
    if isinstance(value, float):
        if value.is_integer():
            return int(value)
        return round(value, 6)
    if isinstance(value, dict):
        return {str(k): _normalize_for_canonical(v) for k, v in sorted(value.items(), key=lambda kv: str(kv[0]))}
    if isinstance(value, (list, tuple)):
        return [_normalize_for_canonical(v) for v in value]
    return str(value)


def canonical_json(obj: Any) -> str:
    """Serialize object to deterministic compact UTF-8 JSON with sorted keys."""
    normalized = _normalize_for_canonical(obj)
    return json.dumps(normalized, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def strict_equal(a: Any, b: Any) -> bool:
    """Strict type-aware equality preventing Python bool/int coercion (True == 1)."""
    if isinstance(a, bool) or isinstance(b, bool):
        return type(a) is type(b) and a == b
    if isinstance(a, (int, float)) and isinstance(b, (int, float)):
        return a == b
    if type(a) is not type(b):
        return False
    if isinstance(a, dict):
        if len(a) != len(b) or set(a.keys()) != set(b.keys()):
            return False
        return all(strict_equal(a[k], b[k]) for k in a)
    if isinstance(a, list):
        if len(a) != len(b):
            return False
        return all(strict_equal(x, y) for x, y in zip(a, b))
    return a == b


def estimate_tokens(text: str) -> int:
    """Estimate token count without external tokenizer dependencies.

    Counts CJK ideographs/punctuation as 1 token each and other Unicode code points at ~4 chars/token.
    """
    cjk = 0
    other = 0
    for ch in text:
        cp = ord(ch)
        if (0x4E00 <= cp <= 0x9FFF) or (0x3000 <= cp <= 0x303F) or (0xFF00 <= cp <= 0xFFEF):
            cjk += 1
        else:
            other += 1
    return cjk + (other + 3) // 4


def compute_id_hash(group_ids: List[str]) -> str:
    """Compute SHA-256[:16] over sorted unique group_ids (UTF-8 order) joined by newline."""
    unique_sorted = sorted(set(group_ids))
    digest = hashlib.sha256("\n".join(unique_sorted).encode("utf-8")).hexdigest()
    return digest[:16]


def compute_record_hash(rows: List[Dict[str, Any]]) -> str:
    """Compute SHA-256[:16] over sorted (group_id, category_code, sorted_tags) tuples."""
    ordered = sorted(rows, key=lambda r: r["group_id"])
    lines = [
        f"{r['group_id']}\t{r['category_code']}\t{','.join(sorted(r['tags']))}"
        for r in ordered
    ]
    digest = hashlib.sha256("\n".join(lines).encode("utf-8")).hexdigest()
    return digest[:16]


def _round_half_away(value: float, digits: int) -> float:
    scale = 10.0 ** digits
    if value >= 0:
        return math.floor(value * scale + 0.5) / scale
    return -math.floor(-value * scale + 0.5) / scale


def compute_reuse_state(
    filters_snapshot: Dict[str, Any],
    current_time_range: str,
    current_filters: Dict[str, Any],
    available_dimensions: Optional[Set[str]] = None,
) -> Tuple[str, bool]:
    """Compare a dataset handle's filters_snapshot against current requirement.

    Returns (reuse_state, stale):
    - ("exact", False): time_range and all filters match identically (strict type equality).
    - ("narrowed", False): same time_range, all snapshot filters preserved, and every added
      dimension is in available_dimensions (subset of {cluster_id, category_code, tag}) with a
      non-empty string scalar value.
    - ("incompatible", True): otherwise.
    """
    dims = ALLOWED_NARROW_DIMENSIONS if available_dimensions is None else (available_dimensions & ALLOWED_NARROW_DIMENSIONS)
    current: Dict[str, Any] = {"time_range": current_time_range}
    for k, v in current_filters.items():
        current[k] = v

    if not strict_equal(filters_snapshot.get("time_range"), current.get("time_range")):
        return "incompatible", True

    for k, v in filters_snapshot.items():
        if k == "time_range":
            continue
        if k not in current or not strict_equal(current[k], v):
            return "incompatible", True

    added_keys = [k for k in current.keys() if k != "time_range" and k not in filters_snapshot]
    if not added_keys:
        return "exact", False

    for k in added_keys:
        if k not in dims:
            return "incompatible", True
        val = current[k]
        if not isinstance(val, str) or not val.strip():
            return "incompatible", True

    return "narrowed", False


class Summarizer(Protocol):
    """Pluggable summarization interface for conclusion compression."""

    def summarize(
        self,
        text: str,
        preserve_refs: List[str],
        preserve_tags: List[str],
        max_chars: int = 60,
    ) -> str:
        ...


class DeterministicSummarizer:
    """Zero-cost local deterministic summarizer used by default and in all tests."""

    def summarize(
        self,
        text: str,
        preserve_refs: List[str],
        preserve_tags: List[str],
        max_chars: int = 60,
    ) -> str:
        segments = [seg.strip() for seg in text.replace("\n", "。").split("。") if seg.strip()]
        if not segments:
            return ""
        summary = segments[0]
        if len(segments) > 1 and len(summary) < 40:
            chosen = None
            for seg in segments[1:]:
                if any(ch.isdigit() for ch in seg) or "ref_" in seg:
                    chosen = seg
                    break
            if chosen is None:
                chosen = segments[1]
            summary = f"{summary}。{chosen}"
        if len(summary) > max_chars:
            return summary[: max_chars - 1] + "…"
        if not summary.endswith(("。", "…")):
            summary += "。"
        return summary


class OpenAICompatibleSummarizer:
    """Optional HTTP summarizer targeting standard OpenAI-compatible chat endpoints."""

    def __init__(
        self,
        base_url: Optional[str] = None,
        api_key: Optional[str] = None,
        model: Optional[str] = None,
        timeout_sec: float = 15.0,
    ) -> None:
        self.base_url = (base_url or os.environ.get("OPENAI_BASE_URL", "https://api.openai.com/v1")).rstrip("/")
        self.api_key = api_key or os.environ.get("OPENAI_API_KEY", "")
        self.model = model or os.environ.get("OPENAI_MODEL", "gpt-4o-mini")
        self.timeout_sec = timeout_sec
        self._fallback = DeterministicSummarizer()

    def summarize(
        self,
        text: str,
        preserve_refs: List[str],
        preserve_tags: List[str],
        max_chars: int = 60,
    ) -> str:
        if not self.api_key:
            return self._fallback.summarize(text, preserve_refs, preserve_tags, max_chars=max_chars)
        prompt = (
            f"请将以下分析结论压缩至不超过 {max_chars} 个中文字符，"
            f"必须保留关键数值、句柄标识({', '.join(preserve_refs)})与业务标签({', '.join(preserve_tags)})：\n{text}"
        )
        body = json.dumps(
            {
                "model": self.model,
                "temperature": 0.0,
                "messages": [
                    {"role": "system", "content": "你是严谨的数据分析摘要器，禁止编造数字或改动标识。"},
                    {"role": "user", "content": prompt},
                ],
            }
        ).encode("utf-8")
        req = urllib.request.Request(
            url=f"{self.base_url}/chat/completions",
            data=body,
            headers={
                "Content-Type": "application/json",
                "Authorization": f"Bearer {self.api_key}",
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=self.timeout_sec) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                content = data["choices"][0]["message"]["content"].strip()
                return content if content else self._fallback.summarize(text, preserve_refs, preserve_tags, max_chars)
        except (urllib.error.URLError, KeyError, IndexError, ValueError, TimeoutError):
            return self._fallback.summarize(text, preserve_refs, preserve_tags, max_chars=max_chars)


@dataclass
class DataRefHeader:
    ref_id: str
    source: str
    count: int
    id_hash: str
    record_hash: str
    tag_counts: Dict[str, int]
    sample_group_ids: List[str]
    filters_snapshot: Dict[str, Any]
    available_dimensions: Set[str] = field(default_factory=lambda: set(ALLOWED_NARROW_DIMENSIONS))
    reuse_state: str = "exact"
    stale: bool = False

    def to_dict(self) -> Dict[str, Any]:
        return {
            "ref_id": self.ref_id,
            "source": self.source,
            "count": self.count,
            "id_hash": self.id_hash,
            "record_hash": self.record_hash,
            "tag_counts": dict(sorted(self.tag_counts.items())),
            "sample_group_ids": list(self.sample_group_ids),
            "filters_snapshot": dict(sorted(self.filters_snapshot.items())),
            "reuse_state": self.reuse_state,
            "stale": self.stale,
        }


@dataclass
class ConclusionItem:
    turn: int
    summary: str
    refs: List[str]
    tags: List[str]
    raw_key: str
    compressed: bool = False

    def to_dict(self) -> Dict[str, Any]:
        return {
            "turn": self.turn,
            "summary": self.summary,
            "refs": list(self.refs),
            "tags": list(self.tags),
            "raw_key": self.raw_key,
            "compressed": self.compressed,
        }


@dataclass
class SessionState:
    session_id: str
    user_requirement: Dict[str, Any] = field(
        default_factory=lambda: {"goal": "", "time_range": "", "filters": {}}
    )
    all_data_refs: Dict[str, DataRefHeader] = field(default_factory=dict)
    ref_order: List[str] = field(default_factory=list)
    conclusions: List[ConclusionItem] = field(default_factory=list)
    archived_conclusions: List[ConclusionItem] = field(default_factory=list)
    metric_defs: Dict[str, str] = field(default_factory=dict)
    recent_steps: List[str] = field(default_factory=list)
    folded_step_count: int = 0
    raw_payloads: Dict[str, str] = field(default_factory=dict)
    next_ref_seq: int = 1
    next_conclusion_seq: int = 1
    max_active_refs: int = DEFAULT_MAX_ACTIVE_REFS
    max_active_conclusions: int = DEFAULT_MAX_ACTIVE_CONCLUSIONS
    # Monitoring counters
    raw_cumulative_tokens: int = 0
    raw_conclusion_tokens: int = 0
    compression_trigger_count: int = 0
    history_reload_count: int = 0
    cross_agent_transfer_count: int = 0
    integrity_block_count: int = 0
    stale_block_count: int = 0
    audit_events: List[Dict[str, Any]] = field(default_factory=list)


class MemoryStore:
    """Structured session memory backed by an in-memory SQLite dataset table."""

    def __init__(
        self,
        summarizer: Optional[Summarizer] = None,
        max_active_refs: int = DEFAULT_MAX_ACTIVE_REFS,
        max_active_conclusions: int = DEFAULT_MAX_ACTIVE_CONCLUSIONS,
    ) -> None:
        self.summarizer: Summarizer = summarizer or DeterministicSummarizer()
        self.default_max_active_refs = max_active_refs
        self.default_max_active_conclusions = max_active_conclusions
        self._sessions: Dict[str, SessionState] = {}
        self._conn = sqlite3.connect(":memory:")
        self._conn.row_factory = sqlite3.Row
        self._init_schema()

    def _init_schema(self) -> None:
        self._conn.execute(
            """
            CREATE TABLE dataset_rows (
                session_id TEXT NOT NULL,
                ref_id TEXT NOT NULL,
                group_id TEXT NOT NULL,
                category_code TEXT NOT NULL,
                tags_json TEXT NOT NULL,
                cluster_id TEXT NOT NULL,
                metrics_json TEXT NOT NULL
            )
            """
        )
        self._conn.execute(
            "CREATE INDEX idx_dataset_session_ref ON dataset_rows(session_id, ref_id)"
        )
        self._conn.execute(
            "CREATE INDEX idx_dataset_group ON dataset_rows(session_id, ref_id, group_id)"
        )
        self._conn.commit()

    def _get_or_create_session(self, session_id: str) -> SessionState:
        if session_id not in self._sessions:
            self._sessions[session_id] = SessionState(
                session_id=session_id,
                max_active_refs=self.default_max_active_refs,
                max_active_conclusions=self.default_max_active_conclusions,
            )
        return self._sessions[session_id]

    def _append_audit(
        self,
        session: SessionState,
        event: str,
        turn: int = 0,
        agent: str = "",
        ref_id: str = "",
        detail: Optional[Dict[str, Any]] = None,
    ) -> None:
        session.audit_events.append(
            {
                "seq": len(session.audit_events) + 1,
                "event": event,
                "turn": turn,
                "agent": agent,
                "ref_id": ref_id,
                "detail": detail or {},
            }
        )

    def _current_snapshot(self, session: SessionState) -> Dict[str, Any]:
        req = session.user_requirement
        snap: Dict[str, Any] = {"time_range": req.get("time_range", "")}
        for k, v in sorted(req.get("filters", {}).items()):
            snap[k] = v
        return snap

    def _refresh_reuse_states(self, session: SessionState) -> None:
        req = session.user_requirement
        time_range = req.get("time_range", "")
        filters = req.get("filters", {})
        for header in session.all_data_refs.values():
            state, stale = compute_reuse_state(
                header.filters_snapshot,
                time_range,
                filters,
                header.available_dimensions,
            )
            header.reuse_state = state
            header.stale = stale

    def _select_active_refs(self, session: SessionState) -> Tuple[Dict[str, Dict[str, Any]], int]:
        total = len(session.ref_order)
        cap = session.max_active_refs
        if total <= cap:
            active_ids = list(session.ref_order)
        else:
            stale_ids = [rid for rid in session.ref_order if session.all_data_refs[rid].stale]
            fresh_ids = [rid for rid in session.ref_order if not session.all_data_refs[rid].stale]
            evict_needed = total - cap
            evicted = set(stale_ids[:evict_needed])
            remaining_evict = evict_needed - len(evicted)
            if remaining_evict > 0:
                evicted.update(fresh_ids[:remaining_evict])
            active_ids = [rid for rid in session.ref_order if rid not in evicted]

        active_dict = {rid: session.all_data_refs[rid].to_dict() for rid in active_ids}
        archived_count = total - len(active_ids)
        return active_dict, archived_count

    def build_session_memory(self, session_id: str) -> Dict[str, Any]:
        session = self._get_or_create_session(session_id)
        self._refresh_reuse_states(session)
        active_refs, archived_ref_count = self._select_active_refs(session)
        return {
            "session_id": session.session_id,
            "user_requirement": {
                "goal": session.user_requirement.get("goal", ""),
                "time_range": session.user_requirement.get("time_range", ""),
                "filters": dict(sorted(session.user_requirement.get("filters", {}).items())),
            },
            "data_refs": active_refs,
            "archived_ref_count": archived_ref_count,
            "conclusions": [c.to_dict() for c in session.conclusions],
            "archived_conclusion_count": len(session.archived_conclusions),
            "execution_trace": {
                "metric_defs": dict(sorted(session.metric_defs.items())),
                "recent_steps": list(session.recent_steps),
                "folded_step_count": session.folded_step_count,
            },
        }

    def _build_metrics(self, session: SessionState) -> Dict[str, Any]:
        view = self.build_session_memory(session.session_id)
        current_tokens = estimate_tokens(canonical_json(view))
        current_conclusion_tokens = sum(estimate_tokens(c.summary) for c in session.conclusions)
        raw_total = max(session.raw_cumulative_tokens, 1)
        saving_ratio = _round_half_away(1.0 - (current_tokens / raw_total), 4)
        return {
            "current_memory_tokens": current_tokens,
            "raw_cumulative_tokens": session.raw_cumulative_tokens,
            "token_saving_ratio": saving_ratio,
            "raw_conclusion_tokens": session.raw_conclusion_tokens,
            "current_conclusion_tokens": current_conclusion_tokens,
            "compression_trigger_count": session.compression_trigger_count,
            "history_reload_count": session.history_reload_count,
            "cross_agent_transfer_count": session.cross_agent_transfer_count,
            "integrity_block_count": session.integrity_block_count,
            "stale_block_count": session.stale_block_count,
            "total_refs": len(session.ref_order),
            "active_refs": len(view["data_refs"]),
            "archived_ref_count": view["archived_ref_count"],
            "archived_conclusion_count": len(session.archived_conclusions),
            "audit_events": list(session.audit_events),
        }

    def store_dataset(
        self,
        session_id: str,
        source: str,
        rows: List[Dict[str, Any]],
        filters_snapshot: Optional[Dict[str, Any]] = None,
        turn: int = 0,
    ) -> Dict[str, Any]:
        session = self._get_or_create_session(session_id)
        if not isinstance(rows, list) or len(rows) == 0:
            session.integrity_block_count += 1
            self._append_audit(
                session,
                event="integrity_blocked",
                turn=turn,
                agent=source,
                detail={"error_code": "INTEGRITY_INVALID_ROW", "reason": "empty rows"},
            )
            return {
                "ok": False,
                "blocked": True,
                "error_code": "INTEGRITY_INVALID_ROW",
                "message": "数据集为空，拒绝入库并阻断后续全量结论生成",
            }

        seen_ids: Set[str] = set()
        validated_rows: List[Dict[str, Any]] = []
        tag_counts: Dict[str, int] = {}
        all_have_cluster_id = True

        for idx, row in enumerate(rows):
            if not isinstance(row, dict):
                session.integrity_block_count += 1
                self._append_audit(
                    session,
                    event="integrity_blocked",
                    turn=turn,
                    agent=source,
                    detail={"error_code": "INTEGRITY_INVALID_ROW", "row_index": idx},
                )
                return {
                    "ok": False,
                    "blocked": True,
                    "error_code": "INTEGRITY_INVALID_ROW",
                    "message": f"第 {idx} 行结构损坏，拒绝入库并阻断分析",
                }
            gid = row.get("group_id")
            cat = row.get("category_code")
            tags = row.get("tags")
            if not isinstance(gid, str) or not gid.strip():
                session.integrity_block_count += 1
                self._append_audit(
                    session,
                    event="integrity_blocked",
                    turn=turn,
                    agent=source,
                    detail={"error_code": "INTEGRITY_INVALID_ROW", "row_index": idx, "reason": "missing group_id"},
                )
                return {
                    "ok": False,
                    "blocked": True,
                    "error_code": "INTEGRITY_INVALID_ROW",
                    "message": f"第 {idx} 行缺失唯一标识 group_id，拒绝入库并阻断后续全量结论生成",
                }
            if gid in seen_ids:
                session.integrity_block_count += 1
                self._append_audit(
                    session,
                    event="integrity_blocked",
                    turn=turn,
                    agent=source,
                    detail={"error_code": "INTEGRITY_INVALID_ROW", "row_index": idx, "reason": "duplicate group_id", "group_id": gid},
                )
                return {
                    "ok": False,
                    "blocked": True,
                    "error_code": "INTEGRITY_INVALID_ROW",
                    "message": f"检测到重复 group_id ({gid})，拒绝入库并阻断分析",
                }
            if not isinstance(cat, str) or not cat.strip():
                session.integrity_block_count += 1
                self._append_audit(
                    session,
                    event="integrity_blocked",
                    turn=turn,
                    agent=source,
                    detail={"error_code": "INTEGRITY_INVALID_ROW", "row_index": idx, "reason": "missing category_code"},
                )
                return {
                    "ok": False,
                    "blocked": True,
                    "error_code": "INTEGRITY_INVALID_ROW",
                    "message": f"第 {idx} 行缺失分类编码 category_code，拒绝入库并阻断分析",
                }
            if not isinstance(tags, list) or len(tags) == 0 or not all(isinstance(t, str) and t.strip() for t in tags):
                session.integrity_block_count += 1
                self._append_audit(
                    session,
                    event="integrity_blocked",
                    turn=turn,
                    agent=source,
                    detail={"error_code": "INTEGRITY_INVALID_ROW", "row_index": idx, "reason": "missing tags"},
                )
                return {
                    "ok": False,
                    "blocked": True,
                    "error_code": "INTEGRITY_INVALID_ROW",
                    "message": f"第 {idx} 行缺失有效业务标签 tags，拒绝入库并阻断后续全量结论生成",
                }

            seen_ids.add(gid)
            raw_cluster_id = row.get("cluster_id")
            cluster_id = raw_cluster_id if isinstance(raw_cluster_id, str) else ""
            if not cluster_id.strip():
                all_have_cluster_id = False
            metrics = row.get("metrics") if isinstance(row.get("metrics"), dict) else {}
            validated_rows.append(
                {
                    "group_id": gid,
                    "category_code": cat,
                    "tags": list(tags),
                    "cluster_id": cluster_id,
                    "metrics": dict(metrics),
                }
            )
            for tag in tags:
                key = f"{cat}:{tag}"
                tag_counts[key] = tag_counts.get(key, 0) + 1

        ref_id = f"ref_{session.next_ref_seq:02d}"
        session.next_ref_seq += 1

        self._conn.executemany(
            """
            INSERT INTO dataset_rows (session_id, ref_id, group_id, category_code, tags_json, cluster_id, metrics_json)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """,
            [
                (
                    session_id,
                    ref_id,
                    r["group_id"],
                    r["category_code"],
                    canonical_json(r["tags"]),
                    r["cluster_id"],
                    canonical_json(r["metrics"]),
                )
                for r in validated_rows
            ],
        )
        self._conn.commit()

        sorted_ids = sorted(seen_ids)
        id_hash = compute_id_hash(sorted_ids)
        record_hash = compute_record_hash(validated_rows)
        available_dims: Set[str] = {"category_code", "tag"}
        if all_have_cluster_id:
            available_dims.add("cluster_id")

        snap = dict(filters_snapshot) if filters_snapshot is not None else self._current_snapshot(session)
        reuse_state, stale = compute_reuse_state(
            snap,
            session.user_requirement.get("time_range", ""),
            session.user_requirement.get("filters", {}),
            available_dims,
        )

        header = DataRefHeader(
            ref_id=ref_id,
            source=source,
            count=len(validated_rows),
            id_hash=id_hash,
            record_hash=record_hash,
            tag_counts=dict(sorted(tag_counts.items())),
            sample_group_ids=sorted_ids[:3],
            filters_snapshot=dict(sorted(snap.items())),
            available_dimensions=available_dims,
            reuse_state=reuse_state,
            stale=stale,
        )
        session.all_data_refs[ref_id] = header
        session.ref_order.append(ref_id)

        raw_tokens = estimate_tokens(canonical_json(validated_rows))
        session.raw_cumulative_tokens += raw_tokens
        self._append_audit(
            session,
            event="store_dataset",
            turn=turn,
            agent=source,
            ref_id=ref_id,
            detail={
                "count": header.count,
                "id_hash": header.id_hash,
                "record_hash": header.record_hash,
                "raw_tokens": raw_tokens,
            },
        )
        return {
            "ok": True,
            "blocked": False,
            "ref": header.to_dict(),
            "offloaded_raw_tokens": raw_tokens,
        }

    def sync_memory(
        self,
        session_id: str,
        turn: int,
        requirement_patch: Optional[Dict[str, Any]] = None,
        conclusion_text: Optional[str] = None,
        refs: Optional[List[str]] = None,
        tags: Optional[List[str]] = None,
        trace_step: Optional[Dict[str, Any]] = None,
        token_budget: int = DEFAULT_TOKEN_BUDGET,
    ) -> Dict[str, Any]:
        session = self._get_or_create_session(session_id)

        if isinstance(requirement_patch, dict):
            if "goal" in requirement_patch and requirement_patch["goal"] is not None:
                session.user_requirement["goal"] = str(requirement_patch["goal"])
            if "time_range" in requirement_patch and requirement_patch["time_range"] is not None:
                session.user_requirement["time_range"] = str(requirement_patch["time_range"])
            if "filters" in requirement_patch and isinstance(requirement_patch["filters"], dict):
                if requirement_patch.get("replace_filters"):
                    session.user_requirement["filters"] = {
                        k: v for k, v in requirement_patch["filters"].items() if v is not None
                    }
                else:
                    merged = dict(session.user_requirement.get("filters", {}))
                    for k, v in requirement_patch["filters"].items():
                        if v is None:
                            merged.pop(k, None)
                        else:
                            merged[k] = v
                    session.user_requirement["filters"] = merged

        self._refresh_reuse_states(session)

        if conclusion_text is not None and conclusion_text.strip():
            seq = session.next_conclusion_seq
            session.next_conclusion_seq += 1
            raw_key = f"raw_turn_{turn}_{seq}"
            session.raw_payloads[raw_key] = conclusion_text
            c_tokens = estimate_tokens(conclusion_text)
            session.raw_cumulative_tokens += c_tokens
            session.raw_conclusion_tokens += c_tokens
            session.conclusions.append(
                ConclusionItem(
                    turn=turn,
                    summary=conclusion_text,
                    refs=list(refs or []),
                    tags=list(tags or []),
                    raw_key=raw_key,
                    compressed=False,
                )
            )

        if isinstance(trace_step, dict):
            if isinstance(trace_step.get("metric_defs"), dict):
                for k, v in trace_step["metric_defs"].items():
                    session.metric_defs[str(k)] = str(v)
            step_str = trace_step.get("step")
            if isinstance(step_str, str) and step_str.strip():
                session.recent_steps.append(step_str.strip())
                session.raw_cumulative_tokens += estimate_tokens(step_str.strip())

        tokens_before = estimate_tokens(canonical_json(self.build_session_memory(session_id)))
        compressed_any = False

        # Enforce max_active_conclusions cap first
        while len(session.conclusions) > session.max_active_conclusions:
            oldest = session.conclusions.pop(0)
            if not oldest.compressed:
                oldest.summary = self.summarizer.summarize(
                    session.raw_payloads[oldest.raw_key], oldest.refs, oldest.tags
                )
                oldest.compressed = True
            session.archived_conclusions.append(oldest)
            compressed_any = True

        if estimate_tokens(canonical_json(self.build_session_memory(session_id))) > token_budget:
            while len(session.recent_steps) > 2:
                if estimate_tokens(canonical_json(self.build_session_memory(session_id))) <= token_budget:
                    break
                session.recent_steps.pop(0)
                session.folded_step_count += 1
                compressed_any = True

            for item in session.conclusions:
                if estimate_tokens(canonical_json(self.build_session_memory(session_id))) <= token_budget:
                    break
                if not item.compressed:
                    raw_text = session.raw_payloads[item.raw_key]
                    item.summary = self.summarizer.summarize(raw_text, item.refs, item.tags)
                    item.compressed = True
                    compressed_any = True

            # If still above budget after compressing all resident conclusions, archive oldest conclusions
            while len(session.conclusions) > 0:
                if estimate_tokens(canonical_json(self.build_session_memory(session_id))) <= token_budget:
                    break
                oldest = session.conclusions.pop(0)
                session.archived_conclusions.append(oldest)
                compressed_any = True

        tokens_after = estimate_tokens(canonical_json(self.build_session_memory(session_id)))
        if compressed_any:
            session.compression_trigger_count += 1
            self._append_audit(
                session,
                event="compression_triggered",
                turn=turn,
                detail={
                    "tokens_before": tokens_before,
                    "tokens_after": tokens_after,
                    "budget": token_budget,
                    "archived_conclusions": len(session.archived_conclusions),
                },
            )

        view = self.build_session_memory(session_id)
        self._append_audit(
            session,
            event="sync_memory",
            turn=turn,
            detail={
                "tokens_after": tokens_after,
                "active_refs": len(view["data_refs"]),
                "archived_conclusions": len(session.archived_conclusions),
            },
        )
        return {
            "ok": True,
            "blocked": False,
            "session_memory": view,
            "metrics": self._build_metrics(session),
        }

    def _load_and_verify_rows(
        self,
        session: SessionState,
        ref_id: str,
        allow_stale: bool,
        turn: int,
        consumer_agent: str,
    ) -> Tuple[Optional[List[Dict[str, Any]]], Optional[Dict[str, Any]]]:
        if ref_id not in session.all_data_refs:
            session.integrity_block_count += 1
            self._append_audit(
                session,
                event="integrity_blocked",
                turn=turn,
                agent=consumer_agent,
                ref_id=ref_id,
                detail={"error_code": "REF_NOT_FOUND"},
            )
            return None, {
                "ok": False,
                "blocked": True,
                "error_code": "REF_NOT_FOUND",
                "message": f"引用句柄 {ref_id} 不存在，禁止输出全量分析结论",
            }

        self._refresh_reuse_states(session)
        header = session.all_data_refs[ref_id]
        if header.stale and not allow_stale:
            session.stale_block_count += 1
            self._append_audit(
                session,
                event="stale_ref_blocked",
                turn=turn,
                agent=consumer_agent,
                ref_id=ref_id,
                detail={"reuse_state": header.reuse_state, "filters_snapshot": header.filters_snapshot},
            )
            return None, {
                "ok": False,
                "blocked": True,
                "error_code": "STALE_DATA_REF",
                "message": f"句柄 {ref_id} 已过期（reuse_state={header.reuse_state}），禁止直接复用，请按当前条件重算或显式传入 allow_stale=true",
            }

        cur = self._conn.execute(
            """
            SELECT group_id, category_code, tags_json, cluster_id, metrics_json
            FROM dataset_rows
            WHERE session_id = ? AND ref_id = ?
            ORDER BY group_id ASC
            """,
            (session.session_id, ref_id),
        )
        rows: List[Dict[str, Any]] = []
        ids: List[str] = []
        for db_row in cur.fetchall():
            gid = db_row["group_id"]
            cat = db_row["category_code"]
            tags = json.loads(db_row["tags_json"])
            if not gid or not cat or not tags:
                session.integrity_block_count += 1
                self._append_audit(
                    session,
                    event="integrity_blocked",
                    turn=turn,
                    agent=consumer_agent,
                    ref_id=ref_id,
                    detail={"error_code": "INTEGRITY_CHECKSUM_MISMATCH", "reason": "corrupted row"},
                )
                return None, {
                    "ok": False,
                    "blocked": True,
                    "error_code": "INTEGRITY_CHECKSUM_MISMATCH",
                    "message": "数据完整性校验失败，禁止输出全量分析结论",
                }
            ids.append(gid)
            rows.append(
                {
                    "group_id": gid,
                    "category_code": cat,
                    "tags": tags,
                    "cluster_id": db_row["cluster_id"],
                    "metrics": json.loads(db_row["metrics_json"]),
                }
            )

        actual_id_hash = compute_id_hash(ids)
        actual_record_hash = compute_record_hash(rows)
        if len(rows) != header.count or actual_id_hash != header.id_hash or actual_record_hash != header.record_hash:
            session.integrity_block_count += 1
            self._append_audit(
                session,
                event="integrity_blocked",
                turn=turn,
                agent=consumer_agent,
                ref_id=ref_id,
                detail={
                    "error_code": "INTEGRITY_CHECKSUM_MISMATCH",
                    "expected_count": header.count,
                    "actual_count": len(rows),
                    "expected_id_hash": header.id_hash,
                    "actual_id_hash": actual_id_hash,
                    "expected_record_hash": header.record_hash,
                    "actual_record_hash": actual_record_hash,
                },
            )
            return None, {
                "ok": False,
                "blocked": True,
                "error_code": "INTEGRITY_CHECKSUM_MISMATCH",
                "message": "数据完整性校验失败，禁止输出全量分析结论",
                "expected_count": header.count,
                "actual_count": len(rows),
                "expected_id_hash": header.id_hash,
                "actual_id_hash": actual_id_hash,
                "expected_record_hash": header.record_hash,
                "actual_record_hash": actual_record_hash,
            }
        return rows, None

    def _resolve_narrowed_filters(
        self,
        session: SessionState,
        header: DataRefHeader,
        allow_stale: bool,
        filter_category: Optional[str],
        filter_tag: Optional[str],
        filter_cluster_id: Optional[str],
        turn: int,
        consumer_agent: str,
    ) -> Tuple[Optional[str], Optional[str], Optional[str], Optional[Dict[str, Any]]]:
        eff_cat = filter_category
        eff_tag = filter_tag
        eff_cluster = filter_cluster_id
        if allow_stale or header.reuse_state != "narrowed":
            return eff_cat, eff_tag, eff_cluster, None

        cur_filters = session.user_requirement.get("filters", {})
        snap = header.filters_snapshot
        added_dims = {
            k: cur_filters[k]
            for k in ALLOWED_NARROW_DIMENSIONS
            if k in cur_filters and k not in snap
        }
        if "category_code" in added_dims:
            req_val = str(added_dims["category_code"])
            if eff_cat and eff_cat != req_val:
                return None, None, None, self._filter_conflict_error(session, header.ref_id, "category_code", req_val, eff_cat, turn, consumer_agent)
            eff_cat = req_val
        if "tag" in added_dims:
            req_val = str(added_dims["tag"])
            if eff_tag and eff_tag != req_val:
                return None, None, None, self._filter_conflict_error(session, header.ref_id, "tag", req_val, eff_tag, turn, consumer_agent)
            eff_tag = req_val
        if "cluster_id" in added_dims:
            req_val = str(added_dims["cluster_id"])
            if eff_cluster and eff_cluster != req_val:
                return None, None, None, self._filter_conflict_error(session, header.ref_id, "cluster_id", req_val, eff_cluster, turn, consumer_agent)
            eff_cluster = req_val
        return eff_cat, eff_tag, eff_cluster, None

    def _filter_conflict_error(
        self,
        session: SessionState,
        ref_id: str,
        dim: str,
        req_val: str,
        call_val: str,
        turn: int,
        consumer_agent: str,
    ) -> Dict[str, Any]:
        self._append_audit(
            session,
            event="filter_conflict_blocked",
            turn=turn,
            agent=consumer_agent,
            ref_id=ref_id,
            detail={"dimension": dim, "session_filter": req_val, "requested_filter": call_val},
        )
        return {
            "ok": False,
            "blocked": True,
            "error_code": "FILTER_CONFLICT",
            "message": f"句柄 {ref_id} 处于 narrowed 状态，调用参数 {dim}={call_val} 与当前会话收窄条件 {dim}={req_val} 冲突",
        }

    def retrieve_memory(
        self,
        session_id: str,
        mode: str,
        ref_id: Optional[str] = None,
        intersect_ref_id: Optional[str] = None,
        filter_category: Optional[str] = None,
        filter_tag: Optional[str] = None,
        filter_cluster_id: Optional[str] = None,
        filter_group_ids: Optional[List[str]] = None,
        group_by: Optional[str] = None,
        limit: Optional[int] = None,
        save_as_ref: bool = False,
        allow_stale: bool = False,
        consumer_agent: str = "",
        raw_key: Optional[str] = None,
        keyword: Optional[str] = None,
        tag: Optional[str] = None,
        filter_turn: Optional[int] = None,
        turn: int = 0,
    ) -> Dict[str, Any]:
        session = self._get_or_create_session(session_id)

        if mode == "metrics":
            return {"ok": True, "blocked": False, "metrics": self._build_metrics(session)}

        if mode == "conclusion":
            session.history_reload_count += 1
            if raw_key:
                if raw_key not in session.raw_payloads:
                    return {
                        "ok": False,
                        "blocked": False,
                        "error_code": "RAW_KEY_NOT_FOUND",
                        "message": f"未找到原文键 {raw_key}",
                    }
                self._append_audit(
                    session,
                    event="history_reload",
                    turn=turn,
                    agent=consumer_agent,
                    detail={"raw_key": raw_key},
                )
                return {
                    "ok": True,
                    "blocked": False,
                    "raw_key": raw_key,
                    "raw_text": session.raw_payloads[raw_key],
                }

            target_turn = filter_turn
            if target_turn is None and not keyword and not tag and turn > 0:
                target_turn = turn

            matches = []
            combined: List[Tuple[ConclusionItem, bool]] = (
                [(c, True) for c in session.archived_conclusions]
                + [(c, False) for c in session.conclusions]
            )
            for item, is_archived in combined:
                full_text = session.raw_payloads.get(item.raw_key, item.summary)
                if target_turn is not None and item.turn != target_turn:
                    continue
                if keyword and (keyword not in item.summary and keyword not in full_text):
                    continue
                if tag and (tag not in item.tags):
                    continue
                entry = item.to_dict()
                entry["archived"] = is_archived
                matches.append(entry)
            self._append_audit(
                session,
                event="history_search",
                turn=turn,
                agent=consumer_agent,
                detail={
                    "keyword": keyword or "",
                    "tag": tag or "",
                    "filter_turn": target_turn,
                    "matched": len(matches),
                },
            )
            return {"ok": True, "blocked": False, "matches": matches}

        if mode == "dataset":
            if not ref_id:
                return {
                    "ok": False,
                    "blocked": True,
                    "error_code": "REF_NOT_FOUND",
                    "message": "dataset 模式必须指定 ref_id",
                }
            if group_by and group_by not in ALLOWED_GROUP_BY_FIELDS:
                return {
                    "ok": False,
                    "blocked": False,
                    "error_code": "INVALID_GROUP_BY",
                    "message": f"不支持的 group_by 字段: {group_by}，仅支持 category_code、cluster_id、tag、group_id",
                }

            rows, err = self._load_and_verify_rows(session, ref_id, allow_stale, turn, consumer_agent)
            if err is not None:
                return err
            assert rows is not None
            src_header = session.all_data_refs[ref_id]

            eff_cat, eff_tag, eff_cluster, conflict_err = self._resolve_narrowed_filters(
                session, src_header, allow_stale, filter_category, filter_tag, filter_cluster_id, turn, consumer_agent
            )
            if conflict_err is not None:
                return conflict_err

            other_header: Optional[DataRefHeader] = None
            if intersect_ref_id:
                other_rows, other_err = self._load_and_verify_rows(
                    session, intersect_ref_id, allow_stale, turn, consumer_agent
                )
                if other_err is not None:
                    return other_err
                assert other_rows is not None
                other_header = session.all_data_refs[intersect_ref_id]
                eff_cat, eff_tag, eff_cluster, other_conflict = self._resolve_narrowed_filters(
                    session, other_header, allow_stale, eff_cat, eff_tag, eff_cluster, turn, consumer_agent
                )
                if other_conflict is not None:
                    return other_conflict
                other_map = {r["group_id"]: r for r in other_rows}
                intersected: List[Dict[str, Any]] = []
                for r in rows:
                    if r["group_id"] in other_map:
                        merged_tags = list(r["tags"])
                        for t in other_map[r["group_id"]]["tags"]:
                            if t not in merged_tags:
                                merged_tags.append(t)
                        intersected.append({**r, "tags": merged_tags})
                rows = intersected

            if eff_cat:
                rows = [r for r in rows if r["category_code"] == eff_cat]
            if eff_tag:
                rows = [r for r in rows if eff_tag in r["tags"]]
            if eff_cluster:
                rows = [r for r in rows if r["cluster_id"] == eff_cluster]
            if filter_group_ids:
                allowed = set(filter_group_ids)
                rows = [r for r in rows if r["group_id"] in allowed]

            rows.sort(key=lambda r: r["group_id"])
            matched_count = len(rows)
            matched_hash = compute_id_hash([r["group_id"] for r in rows])
            matched_record_hash = compute_record_hash(rows)

            grouped: Optional[Dict[str, Dict[str, Any]]] = None
            if group_by:
                buckets: Dict[str, List[Dict[str, Any]]] = {}
                for r in rows:
                    if group_by == "tag":
                        for t in r["tags"]:
                            buckets.setdefault(t, []).append(r)
                    else:
                        gval = str(r.get(group_by, ""))
                        buckets.setdefault(gval, []).append(r)
                grouped = {}
                for gval in sorted(buckets.keys()):
                    b_rows = buckets[gval]
                    n = len(b_rows)
                    metric_sums: Dict[str, float] = {}
                    for x in b_rows:
                        for mk, mv in x["metrics"].items():
                            if not isinstance(mv, bool) and isinstance(mv, (int, float)):
                                metric_sums[mk] = metric_sums.get(mk, 0.0) + float(mv)
                    avg_metrics = {mk: _round_half_away(metric_sums[mk] / n, 2) for mk in sorted(metric_sums.keys())}
                    sum_metrics = {mk: _round_half_away(metric_sums[mk], 2) for mk in sorted(metric_sums.keys())}
                    grouped[gval] = {
                        "count": n,
                        "avg_metrics": avg_metrics,
                        "sum_metrics": sum_metrics,
                    }

            derived_ref: Optional[Dict[str, Any]] = None
            if save_as_ref and matched_count > 0:
                derived_snap = dict(src_header.filters_snapshot)
                if other_header is not None:
                    for k, v in other_header.filters_snapshot.items():
                        if k == "time_range":
                            continue
                        if k not in derived_snap:
                            derived_snap[k] = v
                if eff_cat:
                    derived_snap["category_code"] = eff_cat
                if eff_tag:
                    derived_snap["tag"] = eff_tag
                if eff_cluster:
                    derived_snap["cluster_id"] = eff_cluster
                if filter_group_ids:
                    derived_snap["group_ids"] = sorted(set(filter_group_ids))
                stored = self.store_dataset(
                    session_id=session_id,
                    source=consumer_agent or f"derived_from_{ref_id}",
                    rows=rows,
                    filters_snapshot=derived_snap,
                    turn=turn,
                )
                if stored.get("ok"):
                    derived_ref = stored["ref"]

            if consumer_agent and consumer_agent != src_header.source:
                session.cross_agent_transfer_count += 1
                self._append_audit(
                    session,
                    event="cross_agent_transfer",
                    turn=turn,
                    agent=consumer_agent,
                    ref_id=ref_id,
                    detail={
                        "from_agent": src_header.source,
                        "to_agent": consumer_agent,
                        "intersect_ref_id": intersect_ref_id or "",
                        "matched_count": matched_count,
                        "derived_ref_id": derived_ref["ref_id"] if derived_ref else "",
                    },
                )

            returned_rows = rows[:limit] if (limit is not None and limit >= 0) else rows
            result: Dict[str, Any] = {
                "ok": True,
                "blocked": False,
                "ref_id": ref_id,
                "integrity_verified": True,
                "count": matched_count,
                "id_hash": matched_hash,
                "record_hash": matched_record_hash,
                "reuse_state": src_header.reuse_state,
                "rows": returned_rows,
            }
            if grouped is not None:
                result["grouped"] = grouped
            if derived_ref is not None:
                result["derived_ref"] = derived_ref
            return result

        return {
            "ok": False,
            "blocked": False,
            "error_code": "INVALID_MODE",
            "message": f"不支持的 retrieve_memory mode: {mode}",
        }

    def corrupt_dataset_for_test(self, session_id: str, ref_id: str) -> None:
        """Test-only fault injection: delete one backing row behind the header's back."""
        self._conn.execute(
            """
            DELETE FROM dataset_rows
            WHERE rowid IN (
                SELECT rowid FROM dataset_rows
                WHERE session_id = ? AND ref_id = ?
                ORDER BY group_id ASC
                LIMIT 1
            )
            """,
            (session_id, ref_id),
        )
        self._conn.commit()

    def corrupt_row_tag_for_test(self, session_id: str, ref_id: str) -> None:
        """Test-only fault injection: tamper tags on one backing row without changing group_id/count."""
        self._conn.execute(
            """
            UPDATE dataset_rows
            SET tags_json = ?
            WHERE rowid IN (
                SELECT rowid FROM dataset_rows
                WHERE session_id = ? AND ref_id = ?
                ORDER BY group_id ASC
                LIMIT 1
            )
            """,
            (canonical_json(["篡改标签"]), session_id, ref_id),
        )
        self._conn.commit()


TOOL_DEFINITIONS: List[Dict[str, Any]] = [
    {
        "name": "store_dataset",
        "description": "校验并落库大规模分析明细至旁路存储，在 SessionMemory.data_refs 注册句柄摘要。",
        "inputSchema": {
            "type": "object",
            "required": ["session_id", "source", "rows"],
            "properties": {
                "session_id": {"type": "string"},
                "source": {"type": "string"},
                "rows": {"type": "array", "items": {"type": "object"}},
                "filters_snapshot": {"type": "object"},
                "turn": {"type": "integer"},
            },
        },
    },
    {
        "name": "sync_memory",
        "description": "更新用户需求与三态复用状态，写入阶段结论与执行步骤，超预算时自动分层压缩。",
        "inputSchema": {
            "type": "object",
            "required": ["session_id", "turn"],
            "properties": {
                "session_id": {"type": "string"},
                "turn": {"type": "integer"},
                "requirement_patch": {"type": "object"},
                "conclusion_text": {"type": "string"},
                "refs": {"type": "array", "items": {"type": "string"}},
                "tags": {"type": "array", "items": {"type": "string"}},
                "trace_step": {"type": "object"},
                "token_budget": {"type": "integer"},
            },
        },
    },
    {
        "name": "retrieve_memory",
        "description": "按需读取校验后的旁路明细/交叉聚合结果、无损回溯压缩前结论原文或查询运行态指标。",
        "inputSchema": {
            "type": "object",
            "required": ["session_id", "mode"],
            "properties": {
                "session_id": {"type": "string"},
                "mode": {"type": "string", "enum": ["dataset", "conclusion", "metrics"]},
                "ref_id": {"type": "string"},
                "intersect_ref_id": {"type": "string"},
                "filter_category": {"type": "string"},
                "filter_tag": {"type": "string"},
                "filter_cluster_id": {"type": "string"},
                "filter_group_ids": {"type": "array", "items": {"type": "string"}},
                "group_by": {"type": "string", "enum": ["category_code", "cluster_id", "tag", "group_id"]},
                "limit": {"type": "integer"},
                "save_as_ref": {"type": "boolean"},
                "allow_stale": {"type": "boolean"},
                "consumer_agent": {"type": "string"},
                "raw_key": {"type": "string"},
                "keyword": {"type": "string"},
                "tag": {"type": "string"},
                "filter_turn": {"type": "integer"},
                "turn": {"type": "integer"},
            },
        },
    },
]


def _is_strict_int(val: Any) -> bool:
    return isinstance(val, int) and not isinstance(val, bool)


def _require_nonempty_str(args: Dict[str, Any], key: str) -> Tuple[Optional[str], Optional[str]]:
    val = args.get(key)
    if not isinstance(val, str) or not val.strip():
        return None, f"Invalid or missing required string parameter: {key}"
    return val, None


def _opt_int(args: Dict[str, Any], key: str, default: Optional[int]) -> Tuple[Optional[int], Optional[str]]:
    if key not in args or args[key] is None:
        return default, None
    val = args[key]
    if not _is_strict_int(val):
        return None, f"Parameter {key} must be an integer"
    return val, None


def _opt_str(args: Dict[str, Any], key: str) -> Tuple[Optional[str], Optional[str]]:
    if key not in args or args[key] is None:
        return None, None
    val = args[key]
    if not isinstance(val, str):
        return None, f"Parameter {key} must be a string"
    return val, None


def _opt_bool(args: Dict[str, Any], key: str, default: bool = False) -> Tuple[bool, Optional[str]]:
    if key not in args or args[key] is None:
        return default, None
    val = args[key]
    if not isinstance(val, bool):
        return default, f"Parameter {key} must be a boolean"
    return val, None


def _opt_str_list(args: Dict[str, Any], key: str) -> Tuple[Optional[List[str]], Optional[str]]:
    if key not in args or args[key] is None:
        return None, None
    val = args[key]
    if not isinstance(val, list) or not all(isinstance(x, str) for x in val):
        return None, f"Parameter {key} must be an array of strings"
    return val, None


class McpServer:
    """Standard MCP JSON-RPC 2.0 server wrapping MemoryStore."""

    def __init__(self, store: Optional[MemoryStore] = None) -> None:
        self.store = store or MemoryStore()

    @staticmethod
    def _rpc_err(req_id: Any, code: int, message: str) -> Dict[str, Any]:
        return {"jsonrpc": "2.0", "id": req_id, "error": {"code": code, "message": message}}

    def handle_jsonrpc(self, req: Any) -> Optional[Dict[str, Any]]:
        if not isinstance(req, dict):
            return self._rpc_err(None, -32600, "Invalid Request: expected JSON object")

        has_id = "id" in req
        req_id = req.get("id")
        if "jsonrpc" in req and req["jsonrpc"] != "2.0":
            return self._rpc_err(req_id, -32600, "Invalid Request: jsonrpc must be 2.0")

        method = req.get("method")
        if not isinstance(method, str) or not method.strip():
            return self._rpc_err(req_id, -32600, "Invalid Request: method must be a non-empty string")

        # Per JSON-RPC 2.0, any message without "id" is a notification and must not produce output.
        if not has_id:
            return None

        params = req.get("params")
        if params is None:
            params = {}
        elif not isinstance(params, dict):
            return self._rpc_err(req_id, -32602, "Invalid params: expected JSON object")

        if method == "ping":
            return {"jsonrpc": "2.0", "id": req_id, "result": {}}

        if method == "initialize":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "protocolVersion": PROTOCOL_VERSION,
                    "capabilities": {"tools": {}},
                    "serverInfo": {"name": "context-memory-mcp", "version": "1.0.0"},
                },
            }

        if method == "tools/list":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {"tools": TOOL_DEFINITIONS},
            }

        if method == "tools/call":
            name = params.get("name")
            if not isinstance(name, str) or not name.strip():
                return self._rpc_err(req_id, -32602, "Invalid params: tool name must be a non-empty string")
            args = params.get("arguments")
            if args is None:
                args = {}
            elif not isinstance(args, dict):
                return self._rpc_err(req_id, -32602, "Invalid params: arguments must be an object")

            if name == "store_dataset":
                sid, err = _require_nonempty_str(args, "session_id")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                source, err = _require_nonempty_str(args, "source")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                if "rows" not in args or not isinstance(args["rows"], list):
                    return self._rpc_err(req_id, -32602, "Invalid or missing required array parameter: rows")
                snap = args.get("filters_snapshot")
                if snap is not None and not isinstance(snap, dict):
                    return self._rpc_err(req_id, -32602, "Parameter filters_snapshot must be an object")
                turn, err = _opt_int(args, "turn", 0)
                if err:
                    return self._rpc_err(req_id, -32602, err)
                assert sid is not None and source is not None and turn is not None
                out = self.store.store_dataset(
                    session_id=sid, source=source, rows=args["rows"], filters_snapshot=snap, turn=turn
                )
            elif name == "sync_memory":
                sid, err = _require_nonempty_str(args, "session_id")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                if "turn" not in args or not _is_strict_int(args["turn"]):
                    return self._rpc_err(req_id, -32602, "Invalid or missing required integer parameter: turn")
                turn = args["turn"]
                req_patch = args.get("requirement_patch")
                if req_patch is not None and not isinstance(req_patch, dict):
                    return self._rpc_err(req_id, -32602, "Parameter requirement_patch must be an object")
                conc, err = _opt_str(args, "conclusion_text")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                refs, err = _opt_str_list(args, "refs")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                tags, err = _opt_str_list(args, "tags")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                trace_step = args.get("trace_step")
                if trace_step is not None and not isinstance(trace_step, dict):
                    return self._rpc_err(req_id, -32602, "Parameter trace_step must be an object")
                budget, err = _opt_int(args, "token_budget", DEFAULT_TOKEN_BUDGET)
                if err:
                    return self._rpc_err(req_id, -32602, err)
                assert sid is not None and budget is not None
                out = self.store.sync_memory(
                    session_id=sid,
                    turn=turn,
                    requirement_patch=req_patch,
                    conclusion_text=conc,
                    refs=refs,
                    tags=tags,
                    trace_step=trace_step,
                    token_budget=budget,
                )
            elif name == "retrieve_memory":
                sid, err = _require_nonempty_str(args, "session_id")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                mode, err = _require_nonempty_str(args, "mode")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                ref_id, err = _opt_str(args, "ref_id")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                intersect_ref_id, err = _opt_str(args, "intersect_ref_id")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                filter_cat, err = _opt_str(args, "filter_category")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                filter_tag, err = _opt_str(args, "filter_tag")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                filter_cluster, err = _opt_str(args, "filter_cluster_id")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                filter_gids, err = _opt_str_list(args, "filter_group_ids")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                group_by, err = _opt_str(args, "group_by")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                limit, err = _opt_int(args, "limit", None)
                if err:
                    return self._rpc_err(req_id, -32602, err)
                save_as_ref, err = _opt_bool(args, "save_as_ref", False)
                if err:
                    return self._rpc_err(req_id, -32602, err)
                allow_stale, err = _opt_bool(args, "allow_stale", False)
                if err:
                    return self._rpc_err(req_id, -32602, err)
                consumer, err = _opt_str(args, "consumer_agent")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                raw_key, err = _opt_str(args, "raw_key")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                keyword, err = _opt_str(args, "keyword")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                tag, err = _opt_str(args, "tag")
                if err:
                    return self._rpc_err(req_id, -32602, err)
                filter_turn, err = _opt_int(args, "filter_turn", None)
                if err:
                    return self._rpc_err(req_id, -32602, err)
                turn, err = _opt_int(args, "turn", 0)
                if err:
                    return self._rpc_err(req_id, -32602, err)
                assert sid is not None and mode is not None and turn is not None
                out = self.store.retrieve_memory(
                    session_id=sid,
                    mode=mode,
                    ref_id=ref_id,
                    intersect_ref_id=intersect_ref_id,
                    filter_category=filter_cat,
                    filter_tag=filter_tag,
                    filter_cluster_id=filter_cluster,
                    filter_group_ids=filter_gids,
                    group_by=group_by,
                    limit=limit,
                    save_as_ref=save_as_ref,
                    allow_stale=allow_stale,
                    consumer_agent=consumer or "",
                    raw_key=raw_key,
                    keyword=keyword,
                    tag=tag,
                    filter_turn=filter_turn,
                    turn=turn,
                )
            else:
                return self._rpc_err(req_id, -32601, f"Unknown tool: {name}")

            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "content": [{"type": "text", "text": canonical_json(out)}],
                    "structuredContent": out,
                    "isError": not bool(out.get("ok", False)),
                },
            }

        return self._rpc_err(req_id, -32601, f"Method not found: {method}")

    def serve_stdio(self) -> None:
        """Serve newline-delimited JSON-RPC 2.0 over stdin/stdout without crashing on bad inputs."""
        for raw_line in sys.stdin:
            line = raw_line.strip()
            if not line:
                continue
            try:
                req = json.loads(line)
            except json.JSONDecodeError as exc:
                resp = self._rpc_err(None, -32700, f"Parse error: {exc}")
                sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
                sys.stdout.flush()
                continue
            try:
                resp = self.handle_jsonrpc(req)
            except Exception as exc:  # pragma: no cover - defensive stdio guard
                req_id = req.get("id") if isinstance(req, dict) else None
                resp = self._rpc_err(req_id, -32603, f"Internal error: {exc}")
            if resp is not None:
                sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
                sys.stdout.flush()


if __name__ == "__main__":
    use_llm = os.environ.get("ENABLE_LLM_SUMMARIZER") == "1" and bool(os.environ.get("OPENAI_API_KEY"))
    summarizer: Summarizer = OpenAICompatibleSummarizer() if use_llm else DeterministicSummarizer()
    server = McpServer(MemoryStore(summarizer=summarizer))
    server.serve_stdio()
