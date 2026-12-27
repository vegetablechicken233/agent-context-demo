package agentcontext

import (
	"bufio"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"strings"
)

// McpServer wraps MemoryStore as a standard MCP JSON-RPC 2.0 server.
type McpServer struct {
	Store *MemoryStore
}

func NewMcpServer(store *MemoryStore) *McpServer {
	if store == nil {
		store = NewMemoryStore(nil, DefaultMaxActiveRefs)
	}
	return &McpServer{Store: store}
}

var toolDefinitions = []map[string]any{
	{
		"name":        "store_dataset",
		"description": "校验并落库大规模分析明细至旁路存储，在 SessionMemory.data_refs 注册句柄摘要。",
		"inputSchema": map[string]any{
			"type":     "object",
			"required": []string{"session_id", "source", "rows"},
			"properties": map[string]any{
				"session_id":       map[string]any{"type": "string"},
				"source":           map[string]any{"type": "string"},
				"rows":             map[string]any{"type": "array", "items": map[string]any{"type": "object"}},
				"filters_snapshot": map[string]any{"type": "object"},
				"turn":             map[string]any{"type": "integer"},
			},
		},
	},
	{
		"name":        "sync_memory",
		"description": "更新用户需求与三态复用状态，写入阶段结论与执行步骤，超预算时自动分层压缩。",
		"inputSchema": map[string]any{
			"type":     "object",
			"required": []string{"session_id", "turn"},
			"properties": map[string]any{
				"session_id":        map[string]any{"type": "string"},
				"turn":              map[string]any{"type": "integer"},
				"requirement_patch": map[string]any{"type": "object"},
				"conclusion_text":   map[string]any{"type": "string"},
				"refs":              map[string]any{"type": "array", "items": map[string]any{"type": "string"}},
				"tags":              map[string]any{"type": "array", "items": map[string]any{"type": "string"}},
				"trace_step":        map[string]any{"type": "object"},
				"token_budget":      map[string]any{"type": "integer"},
			},
		},
	},
	{
		"name":        "retrieve_memory",
		"description": "按需读取校验后的旁路明细/交叉聚合结果、无损回溯压缩前结论原文或查询运行态指标。",
		"inputSchema": map[string]any{
			"type":     "object",
			"required": []string{"session_id", "mode"},
			"properties": map[string]any{
				"session_id":       map[string]any{"type": "string"},
				"mode":             map[string]any{"type": "string", "enum": []string{"dataset", "conclusion", "metrics"}},
				"ref_id":           map[string]any{"type": "string"},
				"intersect_ref_id": map[string]any{"type": "string"},
				"filter_category":  map[string]any{"type": "string"},
				"filter_tag":       map[string]any{"type": "string"},
				"filter_cluster_id": map[string]any{"type": "string"},
				"filter_group_ids":  map[string]any{"type": "array", "items": map[string]any{"type": "string"}},
				"group_by":          map[string]any{"type": "string", "enum": []string{"category_code", "cluster_id", "tag", "group_id"}},
				"limit":            map[string]any{"type": "integer"},
				"save_as_ref":      map[string]any{"type": "boolean"},
				"allow_stale":      map[string]any{"type": "boolean"},
				"consumer_agent":   map[string]any{"type": "string"},
				"raw_key":          map[string]any{"type": "string"},
				"keyword":          map[string]any{"type": "string"},
				"tag":              map[string]any{"type": "string"},
				"filter_turn":      map[string]any{"type": "integer"},
				"turn":             map[string]any{"type": "integer"},
			},
		},
	},
}

func rpcErr(id any, code int, msg string) map[string]any {
	return map[string]any{
		"jsonrpc": "2.0",
		"id":      id,
		"error":   map[string]any{"code": code, "message": msg},
	}
}

func reqNonEmptyStr(m map[string]any, key string) (string, string) {
	v, ok := m[key].(string)
	if !ok || strings.TrimSpace(v) == "" {
		return "", fmt.Sprintf("Invalid or missing required string parameter: %s", key)
	}
	return v, ""
}

func optStr(m map[string]any, key string) (string, string) {
	raw, exists := m[key]
	if !exists || raw == nil {
		return "", ""
	}
	v, ok := raw.(string)
	if !ok {
		return "", fmt.Sprintf("Parameter %s must be a string", key)
	}
	return v, ""
}

func strictInt(raw any) (int, bool) {
	switch v := raw.(type) {
	case int:
		return v, true
	case int64:
		return int(v), true
	case float64:
		if !math.IsNaN(v) && !math.IsInf(v, 0) && math.Trunc(v) == v {
			return int(v), true
		}
		return 0, false
	default:
		return 0, false
	}
}

func optInt(m map[string]any, key string, def int) (int, string) {
	raw, exists := m[key]
	if !exists || raw == nil {
		return def, ""
	}
	v, ok := strictInt(raw)
	if !ok {
		return 0, fmt.Sprintf("Parameter %s must be an integer", key)
	}
	return v, ""
}

func optIntPtr(m map[string]any, key string) (*int, string) {
	raw, exists := m[key]
	if !exists || raw == nil {
		return nil, ""
	}
	v, ok := strictInt(raw)
	if !ok {
		return nil, fmt.Sprintf("Parameter %s must be an integer", key)
	}
	return &v, ""
}

func optBool(m map[string]any, key string) (bool, string) {
	raw, exists := m[key]
	if !exists || raw == nil {
		return false, ""
	}
	v, ok := raw.(bool)
	if !ok {
		return false, fmt.Sprintf("Parameter %s must be a boolean", key)
	}
	return v, ""
}

func optStrSlice(m map[string]any, key string) ([]string, string) {
	raw, exists := m[key]
	if !exists || raw == nil {
		return nil, ""
	}
	if ss, ok := raw.([]string); ok {
		return ss, ""
	}
	arr, ok := raw.([]any)
	if !ok {
		return nil, fmt.Sprintf("Parameter %s must be an array of strings", key)
	}
	out := make([]string, 0, len(arr))
	for _, x := range arr {
		s, ok := x.(string)
		if !ok {
			return nil, fmt.Sprintf("Parameter %s must be an array of strings", key)
		}
		out = append(out, s)
	}
	return out, ""
}

func optMap(m map[string]any, key string) (map[string]any, string) {
	raw, exists := m[key]
	if !exists || raw == nil {
		return nil, ""
	}
	mp, ok := raw.(map[string]any)
	if !ok {
		return nil, fmt.Sprintf("Parameter %s must be an object", key)
	}
	return mp, ""
}

func parseRowsStrict(raw any) ([]DatasetRow, bool) {
	if typed, ok := raw.([]DatasetRow); ok {
		return typed, true
	}
	arr, ok := raw.([]any)
	if !ok {
		return nil, false
	}
	rows := make([]DatasetRow, 0, len(arr))
	for _, item := range arr {
		m, ok := item.(map[string]any)
		if !ok {
			rows = append(rows, DatasetRow{})
			continue
		}
		gid, _ := m["group_id"].(string)
		cat, _ := m["category_code"].(string)
		cid, _ := m["cluster_id"].(string)
		metrics, _ := m["metrics"].(map[string]any)
		tags, tagErr := optStrSlice(m, "tags")
		if tagErr != "" {
			tags = nil
		}
		rows = append(rows, DatasetRow{
			GroupID:      gid,
			CategoryCode: cat,
			Tags:         tags,
			ClusterID:    cid,
			Metrics:      metrics,
		})
	}
	return rows, true
}

// HandleJSONRPC processes a single decoded JSON-RPC 2.0 message (object or invalid non-object).
func (s *McpServer) HandleJSONRPC(rawReq any) map[string]any {
	req, ok := rawReq.(map[string]any)
	if !ok || req == nil {
		return rpcErr(nil, -32600, "Invalid Request: expected JSON object")
	}

	reqID, hasID := req["id"]
	if v, exists := req["jsonrpc"]; exists {
		if str, ok := v.(string); !ok || str != "2.0" {
			return rpcErr(reqID, -32600, "Invalid Request: jsonrpc must be 2.0")
		}
	}
	method, ok := req["method"].(string)
	if !ok || strings.TrimSpace(method) == "" {
		return rpcErr(reqID, -32600, "Invalid Request: method must be a non-empty string")
	}

	// Per JSON-RPC 2.0, notifications (messages without "id") must not produce a response.
	if !hasID {
		return nil
	}

	var params map[string]any
	if rawParams, exists := req["params"]; !exists || rawParams == nil {
		params = map[string]any{}
	} else if mp, ok := rawParams.(map[string]any); ok {
		params = mp
	} else {
		return rpcErr(reqID, -32602, "Invalid params: expected JSON object")
	}

	if method == "ping" {
		return map[string]any{"jsonrpc": "2.0", "id": reqID, "result": map[string]any{}}
	}
	if method == "initialize" {
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      reqID,
			"result": map[string]any{
				"protocolVersion": ProtocolVersion,
				"capabilities":    map[string]any{"tools": map[string]any{}},
				"serverInfo":      map[string]any{"name": "context-memory-mcp", "version": "1.0.0"},
			},
		}
	}
	if method == "tools/list" {
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      reqID,
			"result":  map[string]any{"tools": toolDefinitions},
		}
	}
	if method == "tools/call" {
		name, nameErr := reqNonEmptyStr(params, "name")
		if nameErr != "" {
			return rpcErr(reqID, -32602, "Invalid params: tool name must be a non-empty string")
		}
		args, argsErr := optMap(params, "arguments")
		if argsErr != "" {
			return rpcErr(reqID, -32602, "Invalid params: arguments must be an object")
		}
		if args == nil {
			args = map[string]any{}
		}

		var out map[string]any
		switch name {
		case "store_dataset":
			sid, err := reqNonEmptyStr(args, "session_id")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			source, err := reqNonEmptyStr(args, "source")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			rawRows, exists := args["rows"]
			if !exists {
				return rpcErr(reqID, -32602, "Invalid or missing required array parameter: rows")
			}
			rows, ok := parseRowsStrict(rawRows)
			if !ok {
				return rpcErr(reqID, -32602, "Invalid or missing required array parameter: rows")
			}
			snap, err := optMap(args, "filters_snapshot")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			turn, err := optInt(args, "turn", 0)
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			out = s.Store.StoreDataset(sid, source, rows, snap, turn)

		case "sync_memory":
			sid, err := reqNonEmptyStr(args, "session_id")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			rawTurn, exists := args["turn"]
			if !exists {
				return rpcErr(reqID, -32602, "Invalid or missing required integer parameter: turn")
			}
			turn, ok := strictInt(rawTurn)
			if !ok {
				return rpcErr(reqID, -32602, "Invalid or missing required integer parameter: turn")
			}
			reqPatch, err := optMap(args, "requirement_patch")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			conc, err := optStr(args, "conclusion_text")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			refs, err := optStrSlice(args, "refs")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			tags, err := optStrSlice(args, "tags")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			traceStep, err := optMap(args, "trace_step")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			budget, err := optInt(args, "token_budget", DefaultTokenBudget)
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			out = s.Store.SyncMemory(SyncMemoryParams{
				SessionID:        sid,
				Turn:             turn,
				RequirementPatch: reqPatch,
				ConclusionText:   conc,
				Refs:             refs,
				Tags:             tags,
				TraceStep:        traceStep,
				TokenBudget:      budget,
			})

		case "retrieve_memory":
			sid, err := reqNonEmptyStr(args, "session_id")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			mode, err := reqNonEmptyStr(args, "mode")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			refID, err := optStr(args, "ref_id")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			intersectRefID, err := optStr(args, "intersect_ref_id")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			filterCat, err := optStr(args, "filter_category")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			filterTag, err := optStr(args, "filter_tag")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			filterCluster, err := optStr(args, "filter_cluster_id")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			filterGIDs, err := optStrSlice(args, "filter_group_ids")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			groupBy, err := optStr(args, "group_by")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			limPtr, err := optIntPtr(args, "limit")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			saveAsRef, err := optBool(args, "save_as_ref")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			allowStale, err := optBool(args, "allow_stale")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			consumer, err := optStr(args, "consumer_agent")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			rawKey, err := optStr(args, "raw_key")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			keyword, err := optStr(args, "keyword")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			tag, err := optStr(args, "tag")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			filterTurn, err := optIntPtr(args, "filter_turn")
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			turn, err := optInt(args, "turn", 0)
			if err != "" {
				return rpcErr(reqID, -32602, err)
			}
			out = s.Store.RetrieveMemory(RetrieveMemoryParams{
				SessionID:      sid,
				Mode:           mode,
				RefID:          refID,
				IntersectRefID: intersectRefID,
				FilterCategory: filterCat,
				FilterTag:       filterTag,
				FilterClusterID: filterCluster,
				FilterGroupIDs:  filterGIDs,
				GroupBy:        groupBy,
				Limit:          limPtr,
				SaveAsRef:      saveAsRef,
				AllowStale:     allowStale,
				ConsumerAgent:  consumer,
				RawKey:         rawKey,
				Keyword:        keyword,
				Tag:            tag,
				FilterTurn:     filterTurn,
				Turn:           turn,
			})

		default:
			return rpcErr(reqID, -32601, fmt.Sprintf("Unknown tool: %s", name))
		}

		okFlag, _ := out["ok"].(bool)
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      reqID,
			"result": map[string]any{
				"content":           []map[string]any{{"type": "text", "text": CanonicalJSON(out)}},
				"structuredContent": out,
				"isError":           !okFlag,
			},
		}
	}

	return rpcErr(reqID, -32601, fmt.Sprintf("Method not found: %s", method))
}

// ServeStdio serves newline-delimited JSON-RPC 2.0 over reader/writer streams.
func (s *McpServer) ServeStdio(r io.Reader, w io.Writer) error {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 0, 64*1024), 16*1024*1024)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var req any
		if err := json.Unmarshal([]byte(line), &req); err != nil {
			encoded, _ := json.Marshal(rpcErr(nil, -32700, fmt.Sprintf("Parse error: %v", err)))
			fmt.Fprintln(w, string(encoded))
			continue
		}
		resp := s.HandleJSONRPC(req)
		if resp != nil {
			encoded, _ := json.Marshal(resp)
			fmt.Fprintln(w, string(encoded))
		}
	}
	return scanner.Err()
}
