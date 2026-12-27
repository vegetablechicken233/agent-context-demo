---
name: cs-context-memory
description: 客服流程多智能体上下文记忆管理规范。适用于多轮数据探索、智能质检与感知分析协作，通过外置结构化记忆与 MCP 工具防止上下文超限、群组 ID 与标签丢失及过期结果误复用。
---

# 客服分析智能体上下文记忆工作规范

你在执行多轮客服数据分析与跨子智能体协作时，必须配合 `context-memory-mcp` 提供的三个标准 MCP 工具（`store_dataset`、`sync_memory`、`retrieve_memory`）管理会话记忆，严格分离「主上下文推理状态」与「旁路大规模明细数据」。

## 核心红线

1. 禁止将全量明细塞入对话上下文。任何超过 20 行的明细数据集，不得直接以表格或 JSON 列表形式拼进提示词，必须先调用 `store_dataset` 落入旁路存储，主上下文仅保留返回的 `ref_id`、`count`、`id_hash`、`tag_counts` 与 `sample_group_ids`。
2. 禁止手抄或重新生成唯一标识与业务标签。跨子智能体传递数据对象时，只能传递 `ref_id` 及必要的筛选参数，由下游子智能体自行调用 `retrieve_memory(mode="dataset", ref_id=...)` 拉取并校验明细，严禁由模型转写 `group_id` 列表或重算标签映射。
3. 禁止忽略完整性阻断。当 `store_dataset` 或 `retrieve_memory` 返回 `blocked: true` 时，必须立即停止基于该句柄生成全量分析结论，向用户或上游说明具体 `error_code`（如 `INTEGRITY_INVALID_ROW`、`INTEGRITY_CHECKSUM_MISMATCH`、`STALE_DATA_REF`）并要求重新取数或修复数据源。
4. 禁止误复用过期句柄。每轮推理开始前先读取当前 `SessionMemory` 中的 `data_refs`。当用户变更分析目标、时间范围或筛选条件时，必须先调用 `sync_memory` 写入 `requirement_patch`，服务端自动更新每个句柄的 `reuse_state`（`exact`、`narrowed`、`incompatible`）与 `stale`。当 `reuse_state` 为 `narrowed` 且 `stale` 为 `false` 时，可直接对已有句柄按新增维度（如 `cluster_id`、`category_code`、`tag`）下钻；当 `reuse_state` 为 `incompatible` 且 `stale` 为 `true` 时，不得作为当前周期结论依据，必须按新条件重算生成新 `ref_id`。若用户明确要求做新旧周期对比，方可显式传入 `allow_stale: true`。

## 六类上下文信息处理规则

| 信息类别 | 存放位置 | 处理规则 |
| --- | --- | --- |
| 用户需求（目标、时间范围、筛选条件） | `SessionMemory.user_requirement` | 完整保留、支持原地更新、禁止压缩 |
| 唯一标识（`group_id`） | 旁路明细表 + `data_refs[*].id_hash` | 100% 完整保留、禁止压缩及改写 |
| 业务标签（`category_code`、`tags`） | 旁路明细表 + `data_refs[*].tag_counts` | 与 `group_id` 强绑定存储、禁止解耦 |
| 分析数据（明细、聚类 `cluster_id`、指标 `metrics`） | 旁路明细表（按 `ref_id` 索引） | 展示数据与推理上下文分离，按需过滤或聚合读取 |
| 分析结论（阶段发现、原因分析、处理建议） | `SessionMemory.conclusions` + 原文池 `raw_payloads` | 达预算水位自动压缩较早轮次为摘要，完整原文按 `raw_key` 无损回溯 |
| 执行过程（调用步骤、指标口径） | `SessionMemory.execution_trace` + `audit_log` | 主上下文折叠旧步骤并保留 `metric_defs`，全量审计日志落后台 |

## 标准轮次执行流程

### 1. 每轮开始：对齐需求与检查句柄状态

- 若用户本轮修改了时间范围或筛选条件，先调用 `sync_memory` 传入 `requirement_patch`，确认受影响的历史句柄已自动标记 `stale: true`。
- 当用户使用自然语言指代历史对象（例如「基于上述对象」「刚才的第二类问题」「其中涉及服务问题的记录」），优先查看 `SessionMemory.data_refs` 中 `stale: false` 的最新句柄及其 `tag_counts`、以及 `SessionMemory.conclusions` 的 `refs` 映射，定位准确的 `ref_id`、`cluster_id` 与标签，不凭记忆猜测。若早期句柄因超出 `max_active_refs` 被归档（`archived_ref_count > 0`），仍可通过 `conclusions[*].refs` 中的 `ref_id` 直接调用 `retrieve_memory` 读取。

### 2. 数据探索与质检落库：`store_dataset`

- 子智能体从上游数据源或质检模型拿到明细行后，调用 `store_dataset` 写入旁路存储：
  - 必填参数：`session_id`、`source`（当前智能体标识）、`rows`（每行须含非空唯一 `group_id`、非空 `category_code`、非空 `tags` 数组）。
  - 推荐传入当前生效条件的 `filters_snapshot`（省略时服务端自动继承当前 `SessionMemory.user_requirement` 快照）。
- 检查返回结果中的 `ok` 与 `blocked` 字段；成功后只将 `ref_id` 与摘要统计带入后续推理。

### 3. 跨智能体交接、二次筛选与交叉分析：`retrieve_memory(mode="dataset")`

- 下游子智能体通过 `ref_id` 消费上游结果，必须传入 `consumer_agent` 以便审计追踪跨智能体流转。
- 需要对两个阶段的结果集求交集（如全量数据探索集与智能质检结果集交叉）时，同时传入 `ref_id` 与 `intersect_ref_id`，按需叠加 `filter_category`、`filter_tag`、`filter_cluster_id`、`filter_group_ids` 与 `group_by`。
- 当筛选结果需要交给下一个子智能体继续分析时，设置 `save_as_ref: true`，由服务端直接注册新的派生 `ref_id` 并计算 `id_hash`，避免结果经模型中转。

### 4. 回溯压缩前原文与检索历史结论：`retrieve_memory(mode="conclusion")`

- 当用户追问早期轮次的详细原因、原文表述或具体依据，而 `SessionMemory.conclusions` 中对应条目 `compressed: true` 或已被归档（`archived_conclusion_count > 0`）时，使用该条目的 `raw_key`（如 `raw_turn_1_1`）调用 `retrieve_memory(mode="conclusion", raw_key=...)` 获取压缩前完整原文。
- 不确定 `raw_key` 时，传入 `keyword`、`tag` 或 `filter_turn` 检索常驻及已归档的历史结论与对应的 `raw_key`。

### 5. 每轮结束：同步记忆与触发预算治理：`sync_memory`

- 本轮得出阶段性结论后，调用 `sync_memory` 写入 `turn`、`conclusion_text`（连同关联的 `refs` 与 `tags`）及 `trace_step`（含本轮确立或变更的 `metric_defs`）。
- 服务端在主上下文估算容量超出 `token_budget` 时自动压缩较早轮次结论并折叠旧步骤，无需模型手动改写历史记忆卡。

### 6. 运行态巡检：`retrieve_memory(mode="metrics")`

- 需要汇报会话上下文使用量、压缩比、历史回溯次数、跨智能体引用传递次数或异常阻断记录时，调用 `retrieve_memory(mode="metrics")` 读取审计统计，禁止由模型自行估算或编造指标。
