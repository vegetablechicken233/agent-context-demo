package agentcontext

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"math"
	"net/http"
	"os"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode"
)

const (
	DefaultTokenBudget          = 1200
	DefaultMaxActiveRefs        = 6
	DefaultMaxActiveConclusions = 8
	ProtocolVersion             = "2024-11-05"
)

var allowedNarrowDimensions = map[string]bool{
	"cluster_id":    true,
	"category_code": true,
	"tag":           true,
}

var allowedGroupByFields = map[string]bool{
	"category_code": true,
	"cluster_id":    true,
	"tag":           true,
	"group_id":      true,
}

// CanonicalJSON serializes an arbitrary value to compact UTF-8 JSON with sorted object keys
// and integer-formatted whole floats, matching the Python and Java implementations bit-for-bit.
func CanonicalJSON(v any) string {
	var buf bytes.Buffer
	writeCanonical(&buf, v)
	return buf.String()
}

func writeCanonical(buf *bytes.Buffer, v any) {
	switch val := v.(type) {
	case nil:
		buf.WriteString("null")
	case bool:
		if val {
			buf.WriteString("true")
		} else {
			buf.WriteString("false")
		}
	case int:
		buf.WriteString(strconv.Itoa(val))
	case int64:
		buf.WriteString(strconv.FormatInt(val, 10))
	case float64:
		if math.Trunc(val) == val && !math.IsInf(val, 0) && !math.IsNaN(val) {
			buf.WriteString(strconv.FormatInt(int64(val), 10))
		} else {
			rounded := math.Round(val*1e6) / 1e6
			buf.WriteString(strconv.FormatFloat(rounded, 'f', -1, 64))
		}
	case string:
		writeJSONString(buf, val)
	case []string:
		buf.WriteByte('[')
		for i, item := range val {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeJSONString(buf, item)
		}
		buf.WriteByte(']')
	case []any:
		buf.WriteByte('[')
		for i, item := range val {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeCanonical(buf, item)
		}
		buf.WriteByte(']')
	case []DatasetRow:
		buf.WriteByte('[')
		for i, item := range val {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeCanonical(buf, item.ToMap())
		}
		buf.WriteByte(']')
	case map[string]int:
		keys := make([]string, 0, len(val))
		for k := range val {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		buf.WriteByte('{')
		for i, k := range keys {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeJSONString(buf, k)
			buf.WriteByte(':')
			buf.WriteString(strconv.Itoa(val[k]))
		}
		buf.WriteByte('}')
	case map[string]string:
		keys := make([]string, 0, len(val))
		for k := range val {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		buf.WriteByte('{')
		for i, k := range keys {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeJSONString(buf, k)
			buf.WriteByte(':')
			writeJSONString(buf, val[k])
		}
		buf.WriteByte('}')
	case map[string]any:
		keys := make([]string, 0, len(val))
		for k := range val {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		buf.WriteByte('{')
		for i, k := range keys {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeJSONString(buf, k)
			buf.WriteByte(':')
			writeCanonical(buf, val[k])
		}
		buf.WriteByte('}')
	default:
		raw, err := json.Marshal(val)
		if err != nil {
			writeJSONString(buf, fmt.Sprint(val))
			return
		}
		var generic any
		if err := json.Unmarshal(raw, &generic); err != nil {
			buf.Write(raw)
			return
		}
		writeCanonical(buf, generic)
	}
}

func writeJSONString(buf *bytes.Buffer, s string) {
	buf.WriteByte('"')
	for _, r := range s {
		switch r {
		case '"':
			buf.WriteString(`\"`)
		case '\\':
			buf.WriteString(`\\`)
		case '\b':
			buf.WriteString(`\b`)
		case '\f':
			buf.WriteString(`\f`)
		case '\n':
			buf.WriteString(`\n`)
		case '\r':
			buf.WriteString(`\r`)
		case '\t':
			buf.WriteString(`\t`)
		default:
			if r < 0x20 {
				buf.WriteString(fmt.Sprintf(`\u%04x`, r))
			} else {
				buf.WriteRune(r)
			}
		}
	}
	buf.WriteByte('"')
}

// EstimateTokens estimates tokens with CJK runes=1 and other Unicode code points at ~4 chars/token.
func EstimateTokens(text string) int {
	cjk := 0
	other := 0
	for _, cp := range text {
		if (cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0x3000 && cp <= 0x303F) || (cp >= 0xFF00 && cp <= 0xFFEF) {
			cjk++
		} else {
			other++
		}
	}
	return cjk + (other+3)/4
}

// ComputeIDHash computes SHA-256[:16] over sorted unique group_ids (UTF-8 order) joined by "\n".
func ComputeIDHash(groupIDs []string) string {
	uniq := make(map[string]struct{}, len(groupIDs))
	for _, id := range groupIDs {
		uniq[id] = struct{}{}
	}
	sorted := make([]string, 0, len(uniq))
	for id := range uniq {
		sorted = append(sorted, id)
	}
	sort.Strings(sorted)
	sum := sha256.Sum256([]byte(strings.Join(sorted, "\n")))
	return hex.EncodeToString(sum[:])[:16]
}

// ComputeRecordHash computes SHA-256[:16] over sorted (group_id, category_code, sorted_tags) tuples.
func ComputeRecordHash(rows []DatasetRow) string {
	ordered := make([]DatasetRow, len(rows))
	copy(ordered, rows)
	sort.Slice(ordered, func(i, j int) bool { return ordered[i].GroupID < ordered[j].GroupID })
	lines := make([]string, len(ordered))
	for i, r := range ordered {
		tags := append([]string{}, r.Tags...)
		sort.Strings(tags)
		lines[i] = r.GroupID + "\t" + r.CategoryCode + "\t" + strings.Join(tags, ",")
	}
	sum := sha256.Sum256([]byte(strings.Join(lines, "\n")))
	return hex.EncodeToString(sum[:])[:16]
}

// ComputeReuseState compares filters_snapshot against current requirement with optional available dimensions.
func ComputeReuseState(snapshot map[string]any, currentTimeRange string, currentFilters map[string]any, availableDims map[string]bool) (string, bool) {
	dims := allowedNarrowDimensions
	if availableDims != nil {
		dims = make(map[string]bool)
		for k := range allowedNarrowDimensions {
			if availableDims[k] {
				dims[k] = true
			}
		}
	}
	current := map[string]any{"time_range": currentTimeRange}
	for k, v := range currentFilters {
		current[k] = v
	}
	if CanonicalJSON(snapshot["time_range"]) != CanonicalJSON(current["time_range"]) {
		return "incompatible", true
	}
	for k, v := range snapshot {
		if k == "time_range" {
			continue
		}
		cv, ok := current[k]
		if !ok || CanonicalJSON(cv) != CanonicalJSON(v) {
			return "incompatible", true
		}
	}
	added := make([]string, 0)
	for k := range current {
		if k == "time_range" {
			continue
		}
		if _, exists := snapshot[k]; !exists {
			added = append(added, k)
		}
	}
	if len(added) == 0 {
		return "exact", false
	}
	for _, k := range added {
		if !dims[k] {
			return "incompatible", true
		}
		val, ok := current[k].(string)
		if !ok || strings.TrimSpace(val) == "" {
			return "incompatible", true
		}
	}
	return "narrowed", false
}

// Summarizer is the pluggable summarization interface for conclusion compression.
type Summarizer interface {
	Summarize(text string, preserveRefs []string, preserveTags []string, maxChars int) string
}

// DeterministicSummarizer is the zero-cost local default used by all tests and benchmarks.
type DeterministicSummarizer struct{}

func (DeterministicSummarizer) Summarize(text string, preserveRefs []string, preserveTags []string, maxChars int) string {
	if maxChars <= 0 {
		maxChars = 60
	}
	replaced := strings.ReplaceAll(text, "\n", "。")
	rawSegs := strings.Split(replaced, "。")
	segs := make([]string, 0, len(rawSegs))
	for _, s := range rawSegs {
		trimmed := strings.TrimSpace(s)
		if trimmed != "" {
			segs = append(segs, trimmed)
		}
	}
	if len(segs) == 0 {
		return ""
	}
	summary := segs[0]
	if len(segs) > 1 && len([]rune(summary)) < 40 {
		chosen := ""
		for _, seg := range segs[1:] {
			hasDigit := false
			for _, r := range seg {
				if unicode.IsDigit(r) {
					hasDigit = true
					break
				}
			}
			if hasDigit || strings.Contains(seg, "ref_") {
				chosen = seg
				break
			}
		}
		if chosen == "" {
			chosen = segs[1]
		}
		summary = summary + "。" + chosen
	}
	runes := []rune(summary)
	if len(runes) > maxChars {
		return string(runes[:maxChars-1]) + "…"
	}
	if !strings.HasSuffix(summary, "。") && !strings.HasSuffix(summary, "…") {
		summary += "。"
	}
	return summary
}

// OpenAICompatibleSummarizer optionally calls an OpenAI-compatible chat endpoint when explicitly enabled.
type OpenAICompatibleSummarizer struct {
	BaseURL  string
	APIKey   string
	Model    string
	Timeout  time.Duration
	fallback DeterministicSummarizer
}

func NewOpenAICompatibleSummarizerFromEnv() *OpenAICompatibleSummarizer {
	baseURL := strings.TrimRight(os.Getenv("OPENAI_BASE_URL"), "/")
	if baseURL == "" {
		baseURL = "https://api.openai.com/v1"
	}
	model := os.Getenv("OPENAI_MODEL")
	if model == "" {
		model = "gpt-4o-mini"
	}
	return &OpenAICompatibleSummarizer{
		BaseURL: baseURL,
		APIKey:  os.Getenv("OPENAI_API_KEY"),
		Model:   model,
		Timeout: 15 * time.Second,
	}
}

func (s *OpenAICompatibleSummarizer) Summarize(text string, preserveRefs []string, preserveTags []string, maxChars int) string {
	if s.APIKey == "" {
		return s.fallback.Summarize(text, preserveRefs, preserveTags, maxChars)
	}
	prompt := fmt.Sprintf("请将以下分析结论压缩至不超过 %d 个中文字符，必须保留关键数值、句柄标识(%s)与业务标签(%s)：\n%s",
		maxChars, strings.Join(preserveRefs, ", "), strings.Join(preserveTags, ", "), text)
	reqBody, _ := json.Marshal(map[string]any{
		"model":       s.Model,
		"temperature": 0.0,
		"messages": []map[string]string{
			{"role": "system", "content": "你是严谨的数据分析摘要器，禁止编造数字或改动标识。"},
			{"role": "user", "content": prompt},
		},
	})
	client := &http.Client{Timeout: s.Timeout}
	req, err := http.NewRequest("POST", s.BaseURL+"/chat/completions", bytes.NewReader(reqBody))
	if err != nil {
		return s.fallback.Summarize(text, preserveRefs, preserveTags, maxChars)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+s.APIKey)
	resp, err := client.Do(req)
	if err != nil {
		return s.fallback.Summarize(text, preserveRefs, preserveTags, maxChars)
	}
	defer resp.Body.Close()
	var parsed struct {
		Choices []struct {
			Message struct {
				Content string `json:"content"`
			} `json:"message"`
		} `json:"choices"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&parsed); err != nil || len(parsed.Choices) == 0 {
		return s.fallback.Summarize(text, preserveRefs, preserveTags, maxChars)
	}
	content := strings.TrimSpace(parsed.Choices[0].Message.Content)
	if content == "" {
		return s.fallback.Summarize(text, preserveRefs, preserveTags, maxChars)
	}
	return content
}

// DatasetRow represents a single structured customer-service record in sidecar storage.
type DatasetRow struct {
	GroupID      string         `json:"group_id"`
	CategoryCode string         `json:"category_code"`
	Tags         []string       `json:"tags"`
	ClusterID    string         `json:"cluster_id"`
	Metrics      map[string]any `json:"metrics"`
}

func (r DatasetRow) ToMap() map[string]any {
	metrics := r.Metrics
	if metrics == nil {
		metrics = map[string]any{}
	}
	tags := r.Tags
	if tags == nil {
		tags = []string{}
	}
	return map[string]any{
		"group_id":      r.GroupID,
		"category_code": r.CategoryCode,
		"tags":          tags,
		"cluster_id":    r.ClusterID,
		"metrics":       metrics,
	}
}

type DataRefHeader struct {
	RefID               string          `json:"ref_id"`
	Source              string          `json:"source"`
	Count               int             `json:"count"`
	IDHash              string          `json:"id_hash"`
	RecordHash          string          `json:"record_hash"`
	TagCounts           map[string]int  `json:"tag_counts"`
	SampleGroupIDs      []string        `json:"sample_group_ids"`
	FiltersSnapshot     map[string]any  `json:"filters_snapshot"`
	AvailableDimensions map[string]bool `json:"-"`
	ReuseState          string          `json:"reuse_state"`
	Stale               bool            `json:"stale"`
}

func (h *DataRefHeader) ToMap() map[string]any {
	return map[string]any{
		"ref_id":           h.RefID,
		"source":           h.Source,
		"count":            h.Count,
		"id_hash":          h.IDHash,
		"record_hash":      h.RecordHash,
		"tag_counts":       h.TagCounts,
		"sample_group_ids": h.SampleGroupIDs,
		"filters_snapshot": h.FiltersSnapshot,
		"reuse_state":      h.ReuseState,
		"stale":            h.Stale,
	}
}

type ConclusionItem struct {
	Turn       int      `json:"turn"`
	Summary    string   `json:"summary"`
	Refs       []string `json:"refs"`
	Tags       []string `json:"tags"`
	RawKey     string   `json:"raw_key"`
	Compressed bool     `json:"compressed"`
}

func (c *ConclusionItem) ToMap() map[string]any {
	refs := c.Refs
	if refs == nil {
		refs = []string{}
	}
	tags := c.Tags
	if tags == nil {
		tags = []string{}
	}
	return map[string]any{
		"turn":       c.Turn,
		"summary":    c.Summary,
		"refs":       refs,
		"tags":       tags,
		"raw_key":    c.RawKey,
		"compressed": c.Compressed,
	}
}

type sessionState struct {
	sessionID               string
	goal                    string
	timeRange               string
	filters                 map[string]any
	allDataRefs             map[string]*DataRefHeader
	refOrder                []string
	datasetRows             map[string][]DatasetRow
	conclusions             []*ConclusionItem
	archivedConclusions     []*ConclusionItem
	metricDefs              map[string]string
	recentSteps             []string
	foldedStepCount         int
	rawPayloads             map[string]string
	nextRefSeq              int
	nextConclusionSeq       int
	maxActiveRefs           int
	maxActiveConclusions    int
	rawCumulativeTokens     int
	rawConclusionTokens     int
	compressionTriggerCount int
	historyReloadCount      int
	crossAgentTransferCount int
	integrityBlockCount     int
	staleBlockCount         int
	auditEvents             []map[string]any
}

// MemoryStore manages structured session memory and indexed sidecar datasets.
type MemoryStore struct {
	summarizer                  Summarizer
	defaultMaxActiveRefs        int
	defaultMaxActiveConclusions int
	sessions                    map[string]*sessionState
}

func NewMemoryStore(summarizer Summarizer, maxActiveRefs int) *MemoryStore {
	if summarizer == nil {
		summarizer = DeterministicSummarizer{}
	}
	if maxActiveRefs <= 0 {
		maxActiveRefs = DefaultMaxActiveRefs
	}
	return &MemoryStore{
		summarizer:                  summarizer,
		defaultMaxActiveRefs:        maxActiveRefs,
		defaultMaxActiveConclusions: DefaultMaxActiveConclusions,
		sessions:                    make(map[string]*sessionState),
	}
}

func (m *MemoryStore) getOrCreateSession(sessionID string) *sessionState {
	if s, ok := m.sessions[sessionID]; ok {
		return s
	}
	s := &sessionState{
		sessionID:            sessionID,
		filters:              make(map[string]any),
		allDataRefs:          make(map[string]*DataRefHeader),
		refOrder:             make([]string, 0),
		datasetRows:          make(map[string][]DatasetRow),
		conclusions:          make([]*ConclusionItem, 0),
		archivedConclusions:  make([]*ConclusionItem, 0),
		metricDefs:           make(map[string]string),
		recentSteps:          make([]string, 0),
		rawPayloads:          make(map[string]string),
		nextRefSeq:           1,
		nextConclusionSeq:    1,
		maxActiveRefs:        m.defaultMaxActiveRefs,
		maxActiveConclusions: m.defaultMaxActiveConclusions,
		auditEvents:          make([]map[string]any, 0),
	}
	m.sessions[sessionID] = s
	return s
}

func (m *MemoryStore) appendAudit(s *sessionState, event string, turn int, agent, refID string, detail map[string]any) {
	if detail == nil {
		detail = map[string]any{}
	}
	s.auditEvents = append(s.auditEvents, map[string]any{
		"seq":    len(s.auditEvents) + 1,
		"event":  event,
		"turn":   turn,
		"agent":  agent,
		"ref_id": refID,
		"detail": detail,
	})
}

func (m *MemoryStore) currentSnapshot(s *sessionState) map[string]any {
	snap := map[string]any{"time_range": s.timeRange}
	for k, v := range s.filters {
		snap[k] = v
	}
	return snap
}

func (m *MemoryStore) refreshReuseStates(s *sessionState) {
	for _, h := range s.allDataRefs {
		state, stale := ComputeReuseState(h.FiltersSnapshot, s.timeRange, s.filters, h.AvailableDimensions)
		h.ReuseState = state
		h.Stale = stale
	}
}

func (m *MemoryStore) selectActiveRefs(s *sessionState) (map[string]any, int) {
	total := len(s.refOrder)
	capRefs := s.maxActiveRefs
	var activeIDs []string
	if total <= capRefs {
		activeIDs = append(activeIDs, s.refOrder...)
	} else {
		staleIDs := make([]string, 0)
		freshIDs := make([]string, 0)
		for _, rid := range s.refOrder {
			if s.allDataRefs[rid].Stale {
				staleIDs = append(staleIDs, rid)
			} else {
				freshIDs = append(freshIDs, rid)
			}
		}
		evictNeeded := total - capRefs
		evicted := make(map[string]bool, evictNeeded)
		for i := 0; i < len(staleIDs) && len(evicted) < evictNeeded; i++ {
			evicted[staleIDs[i]] = true
		}
		for i := 0; i < len(freshIDs) && len(evicted) < evictNeeded; i++ {
			evicted[freshIDs[i]] = true
		}
		for _, rid := range s.refOrder {
			if !evicted[rid] {
				activeIDs = append(activeIDs, rid)
			}
		}
	}
	activeMap := make(map[string]any, len(activeIDs))
	for _, rid := range activeIDs {
		activeMap[rid] = s.allDataRefs[rid].ToMap()
	}
	return activeMap, total - len(activeIDs)
}

func (m *MemoryStore) BuildSessionMemory(sessionID string) map[string]any {
	s := m.getOrCreateSession(sessionID)
	m.refreshReuseStates(s)
	activeRefs, archivedRefCount := m.selectActiveRefs(s)

	concs := make([]any, 0, len(s.conclusions))
	for _, c := range s.conclusions {
		concs = append(concs, c.ToMap())
	}
	filtersCopy := make(map[string]any, len(s.filters))
	for k, v := range s.filters {
		filtersCopy[k] = v
	}
	metricDefsCopy := make(map[string]string, len(s.metricDefs))
	for k, v := range s.metricDefs {
		metricDefsCopy[k] = v
	}
	stepsCopy := make([]string, len(s.recentSteps))
	copy(stepsCopy, s.recentSteps)

	return map[string]any{
		"session_id": s.sessionID,
		"user_requirement": map[string]any{
			"goal":       s.goal,
			"time_range": s.timeRange,
			"filters":    filtersCopy,
		},
		"data_refs":                 activeRefs,
		"archived_ref_count":        archivedRefCount,
		"conclusions":               concs,
		"archived_conclusion_count": len(s.archivedConclusions),
		"execution_trace": map[string]any{
			"metric_defs":       metricDefsCopy,
			"recent_steps":      stepsCopy,
			"folded_step_count": s.foldedStepCount,
		},
	}
}

func (m *MemoryStore) buildMetrics(s *sessionState) map[string]any {
	view := m.BuildSessionMemory(s.sessionID)
	currentTokens := EstimateTokens(CanonicalJSON(view))
	currentConcTokens := 0
	for _, c := range s.conclusions {
		currentConcTokens += EstimateTokens(c.Summary)
	}
	rawTotal := s.rawCumulativeTokens
	if rawTotal < 1 {
		rawTotal = 1
	}
	savingRatio := math.Round((1.0-float64(currentTokens)/float64(rawTotal))*10000) / 10000
	activeRefsMap := view["data_refs"].(map[string]any)
	return map[string]any{
		"current_memory_tokens":      currentTokens,
		"raw_cumulative_tokens":      s.rawCumulativeTokens,
		"token_saving_ratio":         savingRatio,
		"raw_conclusion_tokens":      s.rawConclusionTokens,
		"current_conclusion_tokens":  currentConcTokens,
		"compression_trigger_count":  s.compressionTriggerCount,
		"history_reload_count":       s.historyReloadCount,
		"cross_agent_transfer_count": s.crossAgentTransferCount,
		"integrity_block_count":      s.integrityBlockCount,
		"stale_block_count":          s.staleBlockCount,
		"total_refs":                 len(s.refOrder),
		"active_refs":                len(activeRefsMap),
		"archived_ref_count":         view["archived_ref_count"],
		"archived_conclusion_count":  len(s.archivedConclusions),
		"audit_events":               s.auditEvents,
	}
}

// StoreDataset validates and writes dataset rows to sidecar storage, returning only the handle summary.
func (m *MemoryStore) StoreDataset(sessionID, source string, rows []DatasetRow, filtersSnapshot map[string]any, turn int) map[string]any {
	s := m.getOrCreateSession(sessionID)
	if len(rows) == 0 {
		s.integrityBlockCount++
		m.appendAudit(s, "integrity_blocked", turn, source, "", map[string]any{"error_code": "INTEGRITY_INVALID_ROW", "reason": "empty rows"})
		return map[string]any{
			"ok":         false,
			"blocked":    true,
			"error_code": "INTEGRITY_INVALID_ROW",
			"message":    "数据集为空，拒绝入库并阻断后续全量结论生成",
		}
	}

	seen := make(map[string]bool, len(rows))
	validated := make([]DatasetRow, 0, len(rows))
	tagCounts := make(map[string]int)
	allHaveClusterID := true

	for idx, row := range rows {
		gid := strings.TrimSpace(row.GroupID)
		cat := strings.TrimSpace(row.CategoryCode)
		if gid == "" {
			s.integrityBlockCount++
			m.appendAudit(s, "integrity_blocked", turn, source, "", map[string]any{"error_code": "INTEGRITY_INVALID_ROW", "row_index": idx, "reason": "missing group_id"})
			return map[string]any{
				"ok":         false,
				"blocked":    true,
				"error_code": "INTEGRITY_INVALID_ROW",
				"message":    fmt.Sprintf("第 %d 行缺失唯一标识 group_id，拒绝入库并阻断后续全量结论生成", idx),
			}
		}
		if seen[gid] {
			s.integrityBlockCount++
			m.appendAudit(s, "integrity_blocked", turn, source, "", map[string]any{"error_code": "INTEGRITY_INVALID_ROW", "row_index": idx, "reason": "duplicate group_id", "group_id": gid})
			return map[string]any{
				"ok":         false,
				"blocked":    true,
				"error_code": "INTEGRITY_INVALID_ROW",
				"message":    fmt.Sprintf("检测到重复 group_id (%s)，拒绝入库并阻断分析", gid),
			}
		}
		if cat == "" {
			s.integrityBlockCount++
			m.appendAudit(s, "integrity_blocked", turn, source, "", map[string]any{"error_code": "INTEGRITY_INVALID_ROW", "row_index": idx, "reason": "missing category_code"})
			return map[string]any{
				"ok":         false,
				"blocked":    true,
				"error_code": "INTEGRITY_INVALID_ROW",
				"message":    fmt.Sprintf("第 %d 行缺失分类编码 category_code，拒绝入库并阻断分析", idx),
			}
		}
		validTags := len(row.Tags) > 0
		for _, t := range row.Tags {
			if strings.TrimSpace(t) == "" {
				validTags = false
				break
			}
		}
		if !validTags {
			s.integrityBlockCount++
			m.appendAudit(s, "integrity_blocked", turn, source, "", map[string]any{"error_code": "INTEGRITY_INVALID_ROW", "row_index": idx, "reason": "missing tags"})
			return map[string]any{
				"ok":         false,
				"blocked":    true,
				"error_code": "INTEGRITY_INVALID_ROW",
				"message":    fmt.Sprintf("第 %d 行缺失有效业务标签 tags，拒绝入库并阻断后续全量结论生成", idx),
			}
		}
		if strings.TrimSpace(row.ClusterID) == "" {
			allHaveClusterID = false
		}

		seen[gid] = true
		tagsCopy := make([]string, len(row.Tags))
		copy(tagsCopy, row.Tags)
		metricsCopy := make(map[string]any, len(row.Metrics))
		for k, v := range row.Metrics {
			metricsCopy[k] = v
		}
		validated = append(validated, DatasetRow{
			GroupID:      row.GroupID,
			CategoryCode: row.CategoryCode,
			Tags:         tagsCopy,
			ClusterID:    row.ClusterID,
			Metrics:      metricsCopy,
		})
		for _, tag := range tagsCopy {
			key := row.CategoryCode + ":" + tag
			tagCounts[key]++
		}
	}

	refID := fmt.Sprintf("ref_%02d", s.nextRefSeq)
	s.nextRefSeq++

	storedRows := make([]DatasetRow, len(validated))
	copy(storedRows, validated)
	sort.Slice(storedRows, func(i, j int) bool { return storedRows[i].GroupID < storedRows[j].GroupID })
	s.datasetRows[refID] = storedRows

	sortedIDs := make([]string, 0, len(storedRows))
	for _, r := range storedRows {
		sortedIDs = append(sortedIDs, r.GroupID)
	}
	idHash := ComputeIDHash(sortedIDs)
	recordHash := ComputeRecordHash(storedRows)
	sampleLen := 3
	if len(sortedIDs) < sampleLen {
		sampleLen = len(sortedIDs)
	}
	sampleIDs := make([]string, sampleLen)
	copy(sampleIDs, sortedIDs[:sampleLen])

	availDims := map[string]bool{"category_code": true, "tag": true}
	if allHaveClusterID {
		availDims["cluster_id"] = true
	}

	snap := make(map[string]any)
	if filtersSnapshot != nil {
		for k, v := range filtersSnapshot {
			snap[k] = v
		}
	} else {
		snap = m.currentSnapshot(s)
	}
	reuseState, stale := ComputeReuseState(snap, s.timeRange, s.filters, availDims)

	header := &DataRefHeader{
		RefID:               refID,
		Source:              source,
		Count:               len(validated),
		IDHash:              idHash,
		RecordHash:          recordHash,
		TagCounts:           tagCounts,
		SampleGroupIDs:      sampleIDs,
		FiltersSnapshot:     snap,
		AvailableDimensions: availDims,
		ReuseState:          reuseState,
		Stale:               stale,
	}
	s.allDataRefs[refID] = header
	s.refOrder = append(s.refOrder, refID)

	rawTokens := EstimateTokens(CanonicalJSON(validated))
	s.rawCumulativeTokens += rawTokens
	m.appendAudit(s, "store_dataset", turn, source, refID, map[string]any{
		"count":       header.Count,
		"id_hash":     header.IDHash,
		"record_hash": header.RecordHash,
		"raw_tokens":  rawTokens,
	})
	return map[string]any{
		"ok":                   true,
		"blocked":              false,
		"ref":                  header.ToMap(),
		"offloaded_raw_tokens": rawTokens,
	}
}

type SyncMemoryParams struct {
	SessionID        string
	Turn             int
	RequirementPatch map[string]any
	ConclusionText   string
	Refs             []string
	Tags             []string
	TraceStep        map[string]any
	TokenBudget      int
}

func (m *MemoryStore) SyncMemory(p SyncMemoryParams) map[string]any {
	s := m.getOrCreateSession(p.SessionID)
	budget := p.TokenBudget
	if budget <= 0 {
		budget = DefaultTokenBudget
	}

	if p.RequirementPatch != nil {
		if g, ok := p.RequirementPatch["goal"].(string); ok {
			s.goal = g
		}
		if tr, ok := p.RequirementPatch["time_range"].(string); ok {
			s.timeRange = tr
		}
		if fMap, ok := p.RequirementPatch["filters"].(map[string]any); ok {
			replace, _ := p.RequirementPatch["replace_filters"].(bool)
			if replace {
				s.filters = make(map[string]any)
				for k, v := range fMap {
					if v != nil {
						s.filters[k] = v
					}
				}
			} else {
				for k, v := range fMap {
					if v == nil {
						delete(s.filters, k)
					} else {
						s.filters[k] = v
					}
				}
			}
		}
	}

	m.refreshReuseStates(s)

	if strings.TrimSpace(p.ConclusionText) != "" {
		seq := s.nextConclusionSeq
		s.nextConclusionSeq++
		rawKey := fmt.Sprintf("raw_turn_%d_%d", p.Turn, seq)
		s.rawPayloads[rawKey] = p.ConclusionText
		cTokens := EstimateTokens(p.ConclusionText)
		s.rawCumulativeTokens += cTokens
		s.rawConclusionTokens += cTokens
		refsCopy := append([]string{}, p.Refs...)
		tagsCopy := append([]string{}, p.Tags...)
		s.conclusions = append(s.conclusions, &ConclusionItem{
			Turn:       p.Turn,
			Summary:    p.ConclusionText,
			Refs:       refsCopy,
			Tags:       tagsCopy,
			RawKey:     rawKey,
			Compressed: false,
		})
	}

	if p.TraceStep != nil {
		if md, ok := p.TraceStep["metric_defs"].(map[string]any); ok {
			for k, v := range md {
				s.metricDefs[k] = fmt.Sprint(v)
			}
		}
		if mdStr, ok := p.TraceStep["metric_defs"].(map[string]string); ok {
			for k, v := range mdStr {
				s.metricDefs[k] = v
			}
		}
		if step, ok := p.TraceStep["step"].(string); ok && strings.TrimSpace(step) != "" {
			trimmed := strings.TrimSpace(step)
			s.recentSteps = append(s.recentSteps, trimmed)
			s.rawCumulativeTokens += EstimateTokens(trimmed)
		}
	}

	tokensBefore := EstimateTokens(CanonicalJSON(m.BuildSessionMemory(p.SessionID)))
	compressedAny := false

	for len(s.conclusions) > s.maxActiveConclusions {
		oldest := s.conclusions[0]
		s.conclusions = s.conclusions[1:]
		if !oldest.Compressed {
			oldest.Summary = m.summarizer.Summarize(s.rawPayloads[oldest.RawKey], oldest.Refs, oldest.Tags, 60)
			oldest.Compressed = true
		}
		s.archivedConclusions = append(s.archivedConclusions, oldest)
		compressedAny = true
	}

	if EstimateTokens(CanonicalJSON(m.BuildSessionMemory(p.SessionID))) > budget {
		for len(s.recentSteps) > 2 {
			if EstimateTokens(CanonicalJSON(m.BuildSessionMemory(p.SessionID))) <= budget {
				break
			}
			s.recentSteps = s.recentSteps[1:]
			s.foldedStepCount++
			compressedAny = true
		}
		for _, item := range s.conclusions {
			if EstimateTokens(CanonicalJSON(m.BuildSessionMemory(p.SessionID))) <= budget {
				break
			}
			if !item.Compressed {
				rawText := s.rawPayloads[item.RawKey]
				item.Summary = m.summarizer.Summarize(rawText, item.Refs, item.Tags, 60)
				item.Compressed = true
				compressedAny = true
			}
		}
		for len(s.conclusions) > 0 {
			if EstimateTokens(CanonicalJSON(m.BuildSessionMemory(p.SessionID))) <= budget {
				break
			}
			oldest := s.conclusions[0]
			s.conclusions = s.conclusions[1:]
			s.archivedConclusions = append(s.archivedConclusions, oldest)
			compressedAny = true
		}
	}

	view := m.BuildSessionMemory(p.SessionID)
	tokensAfter := EstimateTokens(CanonicalJSON(view))
	if compressedAny {
		s.compressionTriggerCount++
		m.appendAudit(s, "compression_triggered", p.Turn, "", "", map[string]any{
			"tokens_before":        tokensBefore,
			"tokens_after":         tokensAfter,
			"budget":               budget,
			"archived_conclusions": len(s.archivedConclusions),
		})
	}
	m.appendAudit(s, "sync_memory", p.Turn, "", "", map[string]any{
		"tokens_after":         tokensAfter,
		"active_refs":          len(view["data_refs"].(map[string]any)),
		"archived_conclusions": len(s.archivedConclusions),
	})
	return map[string]any{
		"ok":             true,
		"blocked":        false,
		"session_memory": view,
		"metrics":        m.buildMetrics(s),
	}
}

type RetrieveMemoryParams struct {
	SessionID       string
	Mode            string
	RefID           string
	IntersectRefID  string
	FilterCategory  string
	FilterTag       string
	FilterClusterID string
	FilterGroupIDs  []string
	GroupBy         string
	Limit           *int
	SaveAsRef       bool
	AllowStale      bool
	ConsumerAgent   string
	RawKey          string
	Keyword         string
	Tag             string
	FilterTurn      *int
	Turn            int
}

func (m *MemoryStore) loadAndVerifyRows(s *sessionState, refID string, allowStale bool, turn int, consumerAgent string) ([]DatasetRow, map[string]any) {
	header, exists := s.allDataRefs[refID]
	if !exists {
		s.integrityBlockCount++
		m.appendAudit(s, "integrity_blocked", turn, consumerAgent, refID, map[string]any{"error_code": "REF_NOT_FOUND"})
		return nil, map[string]any{
			"ok":         false,
			"blocked":    true,
			"error_code": "REF_NOT_FOUND",
			"message":    fmt.Sprintf("引用句柄 %s 不存在，禁止输出全量分析结论", refID),
		}
	}
	m.refreshReuseStates(s)
	if header.Stale && !allowStale {
		s.staleBlockCount++
		m.appendAudit(s, "stale_ref_blocked", turn, consumerAgent, refID, map[string]any{
			"reuse_state":      header.ReuseState,
			"filters_snapshot": header.FiltersSnapshot,
		})
		return nil, map[string]any{
			"ok":         false,
			"blocked":    true,
			"error_code": "STALE_DATA_REF",
			"message":    fmt.Sprintf("句柄 %s 已过期（reuse_state=%s），禁止直接复用，请按当前条件重算或显式传入 allow_stale=true", refID, header.ReuseState),
		}
	}
	rows := s.datasetRows[refID]
	ids := make([]string, 0, len(rows))
	for _, r := range rows {
		if strings.TrimSpace(r.GroupID) == "" || strings.TrimSpace(r.CategoryCode) == "" || len(r.Tags) == 0 {
			s.integrityBlockCount++
			m.appendAudit(s, "integrity_blocked", turn, consumerAgent, refID, map[string]any{"error_code": "INTEGRITY_CHECKSUM_MISMATCH", "reason": "corrupted row"})
			return nil, map[string]any{
				"ok":         false,
				"blocked":    true,
				"error_code": "INTEGRITY_CHECKSUM_MISMATCH",
				"message":    "数据完整性校验失败，禁止输出全量分析结论",
			}
		}
		ids = append(ids, r.GroupID)
	}
	actualIDHash := ComputeIDHash(ids)
	actualRecordHash := ComputeRecordHash(rows)
	if len(rows) != header.Count || actualIDHash != header.IDHash || actualRecordHash != header.RecordHash {
		s.integrityBlockCount++
		m.appendAudit(s, "integrity_blocked", turn, consumerAgent, refID, map[string]any{
			"error_code":           "INTEGRITY_CHECKSUM_MISMATCH",
			"expected_count":       header.Count,
			"actual_count":         len(rows),
			"expected_id_hash":     header.IDHash,
			"actual_id_hash":       actualIDHash,
			"expected_record_hash": header.RecordHash,
			"actual_record_hash":   actualRecordHash,
		})
		return nil, map[string]any{
			"ok":                   false,
			"blocked":              true,
			"error_code":           "INTEGRITY_CHECKSUM_MISMATCH",
			"message":              "数据完整性校验失败，禁止输出全量分析结论",
			"expected_count":       header.Count,
			"actual_count":         len(rows),
			"expected_id_hash":     header.IDHash,
			"actual_id_hash":       actualIDHash,
			"expected_record_hash": header.RecordHash,
			"actual_record_hash":   actualRecordHash,
		}
	}
	out := make([]DatasetRow, len(rows))
	copy(out, rows)
	return out, nil
}

func (m *MemoryStore) resolveNarrowedFilters(
	s *sessionState,
	header *DataRefHeader,
	allowStale bool,
	filterCat, filterTag, filterCluster string,
	turn int,
	consumerAgent string,
) (string, string, string, map[string]any) {
	if allowStale || header.ReuseState != "narrowed" {
		return filterCat, filterTag, filterCluster, nil
	}
	checkDim := func(dim, current string) (string, map[string]any) {
		val, inCur := s.filters[dim]
		_, inSnap := header.FiltersSnapshot[dim]
		if !inCur || inSnap {
			return current, nil
		}
		reqVal := fmt.Sprint(val)
		if current != "" && current != reqVal {
			m.appendAudit(s, "filter_conflict_blocked", turn, consumerAgent, header.RefID, map[string]any{
				"dimension":        dim,
				"session_filter":   reqVal,
				"requested_filter": current,
			})
			return "", map[string]any{
				"ok":         false,
				"blocked":    true,
				"error_code": "FILTER_CONFLICT",
				"message":    fmt.Sprintf("句柄 %s 处于 narrowed 状态，调用参数 %s=%s 与当前会话收窄条件 %s=%s 冲突", header.RefID, dim, current, dim, reqVal),
			}
		}
		return reqVal, nil
	}
	var err map[string]any
	if filterCat, err = checkDim("category_code", filterCat); err != nil {
		return "", "", "", err
	}
	if filterTag, err = checkDim("tag", filterTag); err != nil {
		return "", "", "", err
	}
	if filterCluster, err = checkDim("cluster_id", filterCluster); err != nil {
		return "", "", "", err
	}
	return filterCat, filterTag, filterCluster, nil
}

func toFloat(v any) (float64, bool) {
	switch n := v.(type) {
	case float64:
		return n, true
	case int:
		return float64(n), true
	case int64:
		return float64(n), true
	default:
		return 0, false
	}
}

func containsStr(list []string, target string) bool {
	for _, item := range list {
		if item == target {
			return true
		}
	}
	return false
}

func (m *MemoryStore) RetrieveMemory(p RetrieveMemoryParams) map[string]any {
	s := m.getOrCreateSession(p.SessionID)

	switch p.Mode {
	case "metrics":
		return map[string]any{"ok": true, "blocked": false, "metrics": m.buildMetrics(s)}

	case "conclusion":
		s.historyReloadCount++
		if p.RawKey != "" {
			rawText, ok := s.rawPayloads[p.RawKey]
			if !ok {
				return map[string]any{
					"ok":         false,
					"blocked":    false,
					"error_code": "RAW_KEY_NOT_FOUND",
					"message":    fmt.Sprintf("未找到原文键 %s", p.RawKey),
				}
			}
			m.appendAudit(s, "history_reload", p.Turn, p.ConsumerAgent, "", map[string]any{"raw_key": p.RawKey})
			return map[string]any{
				"ok":       true,
				"blocked":  false,
				"raw_key":  p.RawKey,
				"raw_text": rawText,
			}
		}
		var targetTurn *int = p.FilterTurn
		if targetTurn == nil && p.Keyword == "" && p.Tag == "" && p.Turn > 0 {
			t := p.Turn
			targetTurn = &t
		}
		matches := make([]any, 0)
		appendIfMatch := func(item *ConclusionItem, archived bool) {
			if targetTurn != nil && item.Turn != *targetTurn {
				return
			}
			fullText := s.rawPayloads[item.RawKey]
			if p.Keyword != "" && !strings.Contains(item.Summary, p.Keyword) && !strings.Contains(fullText, p.Keyword) {
				return
			}
			if p.Tag != "" && !containsStr(item.Tags, p.Tag) {
				return
			}
			entry := item.ToMap()
			entry["archived"] = archived
			matches = append(matches, entry)
		}
		for _, item := range s.archivedConclusions {
			appendIfMatch(item, true)
		}
		for _, item := range s.conclusions {
			appendIfMatch(item, false)
		}
		m.appendAudit(s, "history_search", p.Turn, p.ConsumerAgent, "", map[string]any{
			"keyword": p.Keyword,
			"tag":     p.Tag,
			"matched": len(matches),
		})
		return map[string]any{"ok": true, "blocked": false, "matches": matches}

	case "dataset":
		if p.RefID == "" {
			return map[string]any{
				"ok":         false,
				"blocked":    true,
				"error_code": "REF_NOT_FOUND",
				"message":    "dataset 模式必须指定 ref_id",
			}
		}
		if p.GroupBy != "" && !allowedGroupByFields[p.GroupBy] {
			return map[string]any{
				"ok":         false,
				"blocked":    false,
				"error_code": "INVALID_GROUP_BY",
				"message":    fmt.Sprintf("不支持的 group_by 字段: %s，仅支持 category_code、cluster_id、tag、group_id", p.GroupBy),
			}
		}
		rows, errResp := m.loadAndVerifyRows(s, p.RefID, p.AllowStale, p.Turn, p.ConsumerAgent)
		if errResp != nil {
			return errResp
		}
		srcHeader := s.allDataRefs[p.RefID]
		effCat, effTag, effCluster, conflictErr := m.resolveNarrowedFilters(
			s, srcHeader, p.AllowStale, p.FilterCategory, p.FilterTag, p.FilterClusterID, p.Turn, p.ConsumerAgent,
		)
		if conflictErr != nil {
			return conflictErr
		}

		var otherHeader *DataRefHeader
		if p.IntersectRefID != "" {
			otherRows, otherErr := m.loadAndVerifyRows(s, p.IntersectRefID, p.AllowStale, p.Turn, p.ConsumerAgent)
			if otherErr != nil {
				return otherErr
			}
			otherHeader = s.allDataRefs[p.IntersectRefID]
			effCat, effTag, effCluster, conflictErr = m.resolveNarrowedFilters(
				s, otherHeader, p.AllowStale, effCat, effTag, effCluster, p.Turn, p.ConsumerAgent,
			)
			if conflictErr != nil {
				return conflictErr
			}
			otherMap := make(map[string]DatasetRow, len(otherRows))
			for _, r := range otherRows {
				otherMap[r.GroupID] = r
			}
			intersected := make([]DatasetRow, 0)
			for _, r := range rows {
				if or, ok := otherMap[r.GroupID]; ok {
					mergedTags := append([]string{}, r.Tags...)
					for _, t := range or.Tags {
						if !containsStr(mergedTags, t) {
							mergedTags = append(mergedTags, t)
						}
					}
					nr := r
					nr.Tags = mergedTags
					intersected = append(intersected, nr)
				}
			}
			rows = intersected
		}

		var allowedIDs map[string]bool
		if len(p.FilterGroupIDs) > 0 {
			allowedIDs = make(map[string]bool, len(p.FilterGroupIDs))
			for _, id := range p.FilterGroupIDs {
				allowedIDs[id] = true
			}
		}

		filtered := make([]DatasetRow, 0, len(rows))
		for _, r := range rows {
			if effCat != "" && r.CategoryCode != effCat {
				continue
			}
			if effTag != "" && !containsStr(r.Tags, effTag) {
				continue
			}
			if effCluster != "" && r.ClusterID != effCluster {
				continue
			}
			if allowedIDs != nil && !allowedIDs[r.GroupID] {
				continue
			}
			filtered = append(filtered, r)
		}
		sort.Slice(filtered, func(i, j int) bool { return filtered[i].GroupID < filtered[j].GroupID })

		matchedIDs := make([]string, len(filtered))
		for i, r := range filtered {
			matchedIDs[i] = r.GroupID
		}
		matchedCount := len(filtered)
		matchedHash := ComputeIDHash(matchedIDs)
		matchedRecordHash := ComputeRecordHash(filtered)

		var grouped map[string]any
		if p.GroupBy != "" {
			buckets := make(map[string][]DatasetRow)
			for _, r := range filtered {
				switch p.GroupBy {
				case "cluster_id":
					buckets[r.ClusterID] = append(buckets[r.ClusterID], r)
				case "category_code":
					buckets[r.CategoryCode] = append(buckets[r.CategoryCode], r)
				case "group_id":
					buckets[r.GroupID] = append(buckets[r.GroupID], r)
				case "tag":
					for _, t := range r.Tags {
						buckets[t] = append(buckets[t], r)
					}
				}
			}
			grouped = make(map[string]any, len(buckets))
			for gval, bRows := range buckets {
				n := len(bRows)
				metricSums := make(map[string]float64)
				for _, x := range bRows {
					for mk, mv := range x.Metrics {
						if fv, ok := toFloat(mv); ok {
							metricSums[mk] += fv
						}
					}
				}
				avgMetrics := make(map[string]any, len(metricSums))
				sumMetrics := make(map[string]any, len(metricSums))
				for mk, sv := range metricSums {
					avgMetrics[mk] = math.Round((sv/float64(n))*100) / 100
					sumMetrics[mk] = math.Round(sv*100) / 100
				}
				grouped[gval] = map[string]any{
					"count":       n,
					"avg_metrics": avgMetrics,
					"sum_metrics": sumMetrics,
				}
			}
		}

		var derivedRef map[string]any
		if p.SaveAsRef && matchedCount > 0 {
			derivedSnap := make(map[string]any, len(srcHeader.FiltersSnapshot))
			for k, v := range srcHeader.FiltersSnapshot {
				derivedSnap[k] = v
			}
			if otherHeader != nil {
				for k, v := range otherHeader.FiltersSnapshot {
					if k == "time_range" {
						continue
					}
					if _, exists := derivedSnap[k]; !exists {
						derivedSnap[k] = v
					}
				}
			}
			if effCat != "" {
				derivedSnap["category_code"] = effCat
			}
			if effTag != "" {
				derivedSnap["tag"] = effTag
			}
			if effCluster != "" {
				derivedSnap["cluster_id"] = effCluster
			}
			if len(p.FilterGroupIDs) > 0 {
				uniq := make([]string, 0, len(allowedIDs))
				for id := range allowedIDs {
					uniq = append(uniq, id)
				}
				sort.Strings(uniq)
				derivedSnap["group_ids"] = uniq
			}
			src := p.ConsumerAgent
			if src == "" {
				src = "derived_from_" + p.RefID
			}
			stored := m.StoreDataset(p.SessionID, src, filtered, derivedSnap, p.Turn)
			if ok, _ := stored["ok"].(bool); ok {
				derivedRef = stored["ref"].(map[string]any)
			}
		}

		if p.ConsumerAgent != "" && p.ConsumerAgent != srcHeader.Source {
			s.crossAgentTransferCount++
			derivedID := ""
			if derivedRef != nil {
				derivedID, _ = derivedRef["ref_id"].(string)
			}
			m.appendAudit(s, "cross_agent_transfer", p.Turn, p.ConsumerAgent, p.RefID, map[string]any{
				"from_agent":       srcHeader.Source,
				"to_agent":         p.ConsumerAgent,
				"intersect_ref_id": p.IntersectRefID,
				"matched_count":    matchedCount,
				"derived_ref_id":   derivedID,
			})
		}

		returned := filtered
		if p.Limit != nil && *p.Limit >= 0 && *p.Limit < len(filtered) {
			returned = filtered[:*p.Limit]
		}
		returnedMaps := make([]any, len(returned))
		for i, r := range returned {
			returnedMaps[i] = r.ToMap()
		}

		res := map[string]any{
			"ok":                 true,
			"blocked":            false,
			"ref_id":             p.RefID,
			"integrity_verified": true,
			"count":              matchedCount,
			"id_hash":            matchedHash,
			"record_hash":        matchedRecordHash,
			"reuse_state":        srcHeader.ReuseState,
			"rows":               returnedMaps,
		}
		if grouped != nil {
			res["grouped"] = grouped
		}
		if derivedRef != nil {
			res["derived_ref"] = derivedRef
		}
		return res

	default:
		return map[string]any{
			"ok":         false,
			"blocked":    false,
			"error_code": "INVALID_MODE",
			"message":    fmt.Sprintf("不支持的 retrieve_memory mode: %s", p.Mode),
		}
	}
}

// CorruptDatasetForTest deletes one backing row behind the header's back for fault-injection testing.
func (m *MemoryStore) CorruptDatasetForTest(sessionID, refID string) {
	s, ok := m.sessions[sessionID]
	if !ok {
		return
	}
	rows := s.datasetRows[refID]
	if len(rows) > 0 {
		s.datasetRows[refID] = rows[1:]
	}
}

// CorruptRowTagForTest mutates tags on one backing row without changing count or group_id.
func (m *MemoryStore) CorruptRowTagForTest(sessionID, refID string) {
	s, ok := m.sessions[sessionID]
	if !ok {
		return
	}
	rows := s.datasetRows[refID]
	if len(rows) > 0 {
		rows[0].Tags = []string{"篡改标签"}
	}
}
