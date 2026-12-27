# 上下文记忆服务接口与字段参考手册

本文档记录 `context-memory-mcp` 的数据结构定义、MCP JSON-RPC 2.0 工具参数、出参结构与错误码、业务信息映射关系及监控指标口径。架构背景与取舍说明见 [技术方案](technical-proposal.md)，启动与测试步骤见 [运行指南](../README.md)。

## 1. SessionMemory 字段与压缩规则

`SessionMemory` 是常驻主上下文的 JSON 视图，默认预算上限 `token_budget = 1200`，活跃句柄上限 `max_active_refs = 6`，活跃结论上限 `max_active_conclusions = 8`。

| 字段路径 | 类型 | 说明 | 压缩与归档规则 |
| --- | --- | --- | --- |
| `session_id` | `string` | 会话唯一标识，所有旁路查询与审计的隔离键 | 禁止压缩 |
| `user_requirement.goal` | `string` | 当前分析目标 | 禁止压缩，支持原地更新 |
| `user_requirement.time_range` | `string` | 当前生效时间范围（如 `2026-W51`） | 禁止压缩，更新后触发句柄 `reuse_state` 重算 |
| `user_requirement.filters` | `object` | 当前生效结构化筛选条件键值表 | 禁止压缩，支持合并更新、传 `null` 删除键或 `replace_filters: true` 整体替换 |
| `data_refs` | `map<string, DataRefHeader>` | 当前活跃数据集句柄头集合，最多保留 `max_active_refs` 条 | 句柄头本身禁止压缩；超出上限时按「先 `stale: true` 最早，后其余最早」顺序移出常驻视图，底层数据与索引完整保留 |
| `data_refs[ref_id].ref_id` | `string` | 句柄编号（按会话递增，如 `ref_01`） | 禁止压缩或改写 |
| `data_refs[ref_id].source` | `string` | 产出该句柄的子智能体标识 | 禁止压缩 |
| `data_refs[ref_id].count` | `integer` | 旁路明细精确行数 | 禁止压缩，每次读取实时核对 |
| `data_refs[ref_id].id_hash` | `string` | 去重排序后 `group_id`（UTF-8 字节序）以 `\n` 拼接的 SHA-256 十六进制小写前 16 位 | 禁止压缩，每次读取实时重算核对 |
| `data_refs[ref_id].record_hash` | `string` | 按 `group_id` 排序后每行 `group_id\tcategory_code\tsorted_tags` 拼接的 SHA-256 十六进制小写前 16 位 | 禁止压缩，每次读取实时重算核对，防标签或分类被篡改 |
| `data_refs[ref_id].tag_counts` | `map<string, integer>` | 按 `category_code:tag` 统计的频次表 | 禁止压缩 |
| `data_refs[ref_id].sample_group_ids` | `string[]` | 排序后前 3 个样例 `group_id` | 固定最多 3 条 |
| `data_refs[ref_id].filters_snapshot` | `object` | 句柄生成时的 `time_range` 与 `filters` 快照（派生句柄继承源快照并叠加过滤条件） | 禁止压缩 |
| `data_refs[ref_id].reuse_state` | `enum` | 与当前需求比对后的三态结果：`exact`、`narrowed`、`incompatible` | 随需求变更即时重算 |
| `data_refs[ref_id].stale` | `boolean` | 过期标记，仅当 `reuse_state == "incompatible"` 时为 `true` | 随需求变更即时重算 |
| `archived_ref_count` | `integer` | 已从常驻 `data_refs` 视图移出但仍保留在旁路存储的冷句柄数 | 实时统计 |
| `conclusions` | `ConclusionItem[]` | 当前常驻的阶段结论列表，最多保留 `max_active_conclusions` 条 | 超预算先压缩较早条目 `summary`；仍超预算或超条数上限时按由旧到新移入后台 `archived_conclusions` |
| `conclusions[*].turn` | `integer` | 产生结论的对话轮次 | 禁止压缩 |
| `conclusions[*].summary` | `string` | 结论正文或压缩后的精炼摘要（默认确定性摘要上限 60 字符） | 可压缩，完整原文存 `raw_payloads[raw_key]` |
| `conclusions[*].refs` | `string[]` | 该结论引用的 `ref_id` 列表 | 禁止压缩 |
| `conclusions[*].tags` | `string[]` | 该结论关联的业务标签列表 | 禁止压缩 |
| `conclusions[*].raw_key` | `string` | 会话内唯一原文回溯键（格式 `raw_turn_<turn>_<seq>`，如 `raw_turn_1_1`） | 禁止压缩，单调递增永不覆写 |
| `conclusions[*].compressed` | `boolean` | 是否已触发摘要压缩 | 压缩后置为 `true` |
| `archived_conclusion_count` | `integer` | 已移出常驻 `conclusions` 列表但仍可检索回读的历史结论条数 | 实时统计 |
| `execution_trace.metric_defs` | `map<string, string>` | 生效业务指标口径定义 | 禁止压缩 |
| `execution_trace.recent_steps` | `string[]` | 近期执行步骤摘要 | 超预算时折叠最早条目，保留最近 2 条 |
| `execution_trace.folded_step_count` | `integer` | 已折叠至审计日志的历史步骤总数 | 只增不减 |

## 2. 条件复用三态判定规则

给定句柄快照 `filters_snapshot`、该句柄实际具备非空值的可下钻维度集合 `available_dimensions`（`{category_code, tag}` 必含；仅当全部行的 `store_id` 均非空时含 `store_id`），以及当前会话条件 `current = {"time_range": user_requirement.time_range, **user_requirement.filters}`：

| 条件关系 | `reuse_state` | `stale` | 读取与过滤行为 |
| --- | --- | --- | --- |
| `time_range` 与全部键值按严格类型完全相等（区分布尔与整数） | `exact` | `false` | 允许直接读取与复用 |
| `time_range` 相等，旧快照键值全部保留且值不变，新增键全部属于该句柄的 `available_dimensions` 且取值均为非空字符串标量 | `narrowed` | `false` | 允许直接读取，且在未传 `allow_stale: true` 时自动叠加当前会话新增的收窄维度过滤；若显式传入冲突值则返回 `FILTER_CONFLICT` 阻断 |
| `time_range` 变更、任一旧键被删除或改值、新增键不在 `available_dimensions` 内，或新增键值为非字符串/空值/数组 | `incompatible` | `true` | 默认以 `STALE_DATA_REF` 阻断；传入 `allow_stale: true` 时放行历史对比读取（派生新句柄仍继承旧 `filters_snapshot`，不洗白为 `exact`） |

## 3. MCP 工具与 JSON-RPC 2.0 规范

服务端遵循 MCP JSON-RPC 2.0 规范（`protocolVersion: "2024-11-05"`），传输层为按换行分隔的 stdio JSON-RPC：

- 支持方法：`initialize`、`ping`（返回 `{}`）、`tools/list`、`tools/call`。
- 通知处理：任何不含 `id` 字段的合法 JSON-RPC 通知（如 `notifications/initialized`、`notifications/cancelled`）一律静默处理，不向 stdout 输出任何内容。
- 顶层与参数校验：JSON 解析失败返回 `-32700`；非对象顶层结构（如 `[]`）或非法 `jsonrpc`/`method` 返回 `-32600`；缺失必填参数或参数类型错误（如整数传入字符串）统一返回 `-32602`。
- `tools/call` 成功或业务级错误响应均填充 `content[0].text`（规范化 JSON 字符串）、`structuredContent`（对象）与 `isError`（`!ok`）。

### 3.1 `store_dataset`

校验明细完整性并写入旁路明细表，返回句柄摘要而不返回明细行。

入参：

| 参数名 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `string` | 是 | 非空会话标识 |
| `source` | `string` | 是 | 非空写入方智能体名称 |
| `rows` | `DatasetRow[]` | 是 | 明细列表，每行须含非空唯一 `group_id`、非空 `category_code`、非空 `tags` 字符串数组，可选 `store_id` 与 `metrics` |
| `filters_snapshot` | `object` | 否 | 生成该数据集的条件快照；省略时自动继承当前 `user_requirement` 快照 |
| `turn` | `integer` | 否 | 当前轮次编号，用于审计记录 |

成功出参：`{"ok": true, "blocked": false, "ref": DataRefHeader, "offloaded_raw_tokens": integer}`。

### 3.2 `sync_memory`

更新需求、重算三态复用、记录阶段结论与执行步骤，并在超出 `max_active_conclusions` 或 `token_budget` 时自动折叠旧步骤、压缩早期结论及归档冷结论。

入参：

| 参数名 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `string` | 是 | 非空会话标识 |
| `turn` | `integer` | 是 | 当前轮次编号 |
| `requirement_patch` | `object` | 否 | 可含 `goal`、`time_range`、`filters` 及可选布尔字段 `replace_filters`；`filters` 中键值为 `null` 表示删除该键 |
| `conclusion_text` | `string` | 否 | 本轮完整分析结论，同时写入 `raw_payloads["raw_turn_<turn>_<seq>"]` |
| `refs` | `string[]` | 否 | 本轮结论关联的 `ref_id` 列表 |
| `tags` | `string[]` | 否 | 本轮结论关联的业务标签列表 |
| `trace_step` | `object` | 否 | 可含 `step`（步骤描述）与 `metric_defs`（指标口径键值） |
| `token_budget` | `integer` | 否 | 常驻视图 token 预算上限，默认 `1200` |

成功出参：`{"ok": true, "blocked": false, "session_memory": SessionMemory, "metrics": MetricsSummary}`。

### 3.3 `retrieve_memory`

按 `mode` 读取校验后的旁路数据集、历史结论原文（含已归档结论）或运行态监控指标。

入参（三语言 `tools/list` 统一声明全部 18 个参数）：

| 参数名 | 类型 | 必填 | 适用模式 | 说明 |
| --- | --- | --- | --- | --- |
| `session_id` | `string` | 是 | 全部 | 非空会话标识 |
| `mode` | `enum` | 是 | 全部 | 取值 `dataset`、`conclusion` 或 `metrics` |
| `ref_id` | `string` | `dataset` 必填 | `dataset` | 主数据源句柄 |
| `intersect_ref_id` | `string` | 否 | `dataset` | 交叉求交集的第二个句柄（按 `group_id` 求交并合并标签） |
| `filter_category` | `string` | 否 | `dataset` | 按 `category_code` 精确过滤 |
| `filter_tag` | `string` | 否 | `dataset` | 按 `tags` 包含指定标签过滤 |
| `filter_store_id` | `string` | 否 | `dataset` | 按 `store_id` 精确过滤 |
| `filter_group_ids` | `string[]` | 否 | `dataset` | 限定指定 `group_id` 子集 |
| `group_by` | `enum` | 否 | `dataset` | 分组统计字段，仅支持 `category_code`、`store_id`、`tag`、`group_id` |
| `limit` | `integer` | 否 | `dataset` | 限制本次返回明细行数（不影响 `count`、`id_hash`、`record_hash`、`grouped` 与派生保存） |
| `save_as_ref` | `boolean` | 否 | `dataset` | 为 `true` 时将筛选结果注册为新句柄，继承源句柄 `filters_snapshot` 并叠加本次过滤条件 |
| `allow_stale` | `boolean` | 否 | `dataset` | 为 `true` 时允许读取 `stale: true` 的历史句柄并跳过自动收窄，默认 `false` |
| `consumer_agent` | `string` | 否 | `dataset`、`conclusion` | 调用方智能体名称；与源句柄 `source` 不同时计入跨智能体传递 |
| `raw_key` | `string` | 否 | `conclusion` | 按原文键精确回读压缩前完整文本（覆盖常驻与已归档结论） |
| `keyword` | `string` | 否 | `conclusion` | 在结论摘要与原文中按子串检索（覆盖常驻与已归档结论） |
| `tag` | `string` | 否 | `conclusion` | 按结论关联标签检索（覆盖常驻与已归档结论） |
| `filter_turn` | `integer` | 否 | `conclusion` | 按结论产生轮次过滤（覆盖常驻与已归档结论） |
| `turn` | `integer` | 否 | 全部 | 当前审计轮次；在 `conclusion` 模式未传 `raw_key`、`keyword`、`tag`、`filter_turn` 且 `turn > 0` 时兼作轮次筛选 |

各模式成功出参字段：

| 模式 | 成功出参字段 |
| --- | --- |
| `mode="dataset"` | `ok` (`true`)、`blocked` (`false`)、`ref_id`、`integrity_verified` (`true`)、`count`、`id_hash`、`record_hash`、`reuse_state`、`rows` (`DatasetRow[]`)；若传入 `group_by` 附加 `grouped` (`map<string, {count, avg_response_sec, avg_complaint_score, sum_order_amount}>`)；若 `save_as_ref=true` 且命中行数 > 0 附加 `derived_ref` (`DataRefHeader`) |
| `mode="conclusion"`（按 `raw_key`） | `ok` (`true`)、`blocked` (`false`)、`raw_key`、`raw_text` |
| `mode="conclusion"`（按条件检索） | `ok` (`true`)、`blocked` (`false`)、`matches`（每项含 `ConclusionItem` 全部字段与布尔标记 `archived`） |
| `mode="metrics"` | `ok` (`true`)、`blocked` (`false`)、`metrics`（完整字段见第 5.1 节） |

### 3.4 业务错误码与阻断行为

| `error_code` | `blocked` | 触发场景 | 下游处理要求 |
| --- | --- | --- | --- |
| `INTEGRITY_INVALID_ROW` | `true` | `store_dataset` 传入空行集、缺失或重复 `group_id`、缺失 `category_code`、空 `tags` 或结构损坏 | 拒绝入库，禁止生成全量分析结论 |
| `REF_NOT_FOUND` | `true` | `retrieve_memory(mode="dataset")` 指定的 `ref_id` 或 `intersect_ref_id` 不存在 | 禁止生成全量分析结论，核对活跃与已归档句柄 |
| `STALE_DATA_REF` | `true` | 读取 `reuse_state == "incompatible"` 的句柄且未传 `allow_stale: true` | 禁止直接复用，按当前需求重查上游或显式做跨期对比 |
| `FILTER_CONFLICT` | `true` | 读取 `reuse_state == "narrowed"` 的句柄时，显式传入的过滤值与当前会话新增的收窄条件冲突 | 修正过滤条件或先通过 `sync_memory` 更新 `user_requirement` |
| `INTEGRITY_CHECKSUM_MISMATCH` | `true` | 读取时旁路行缺失、损坏，或重算行数、`id_hash`、`record_hash` 任一项与句柄头不一致 | 立即阻断，禁止输出全量结论，报告偏差详情 |
| `INVALID_GROUP_BY` | `false` | `group_by` 不在 `{category_code, store_id, tag, group_id}` 白名单内 | 修正 `group_by` 参数后重试 |
| `RAW_KEY_NOT_FOUND` | `false` | `retrieve_memory(mode="conclusion")` 指定的 `raw_key` 不存在 | 检查 `SessionMemory.conclusions[*].raw_key` 或条件检索结果 |
| `INVALID_MODE` | `false` | 传入不支持的 `mode` 值 | 使用 `dataset`、`conclusion` 或 `metrics` |

## 4. 六类业务信息到存储结构映射

| 需求分类 | 对应字段或存储表 | 完整性与压缩策略 |
| --- | --- | --- |
| 用户需求 | `SessionMemory.user_requirement` | 完整保留、原地更新、禁止压缩 |
| 唯一标识 | 旁路 `dataset_rows.group_id` + `data_refs[*].id_hash` | 100% 原样保留、入库去重非空校验、读取重算校验和 |
| 业务标签 | 旁路 `dataset_rows.category_code`、`tags` + `data_refs[*].record_hash`、`tag_counts` | 与 `group_id` 行级强绑定、入库非空校验、读取重算行级校验和 |
| 分析数据 | 旁路 `dataset_rows`（按 `session_id` + `ref_id` 索引） | 不进入主上下文提示词，按 `ref_id` 过滤、交集、聚合读取 |
| 分析结论 | `SessionMemory.conclusions` + 后台 `archived_conclusions` + 旁路 `raw_payloads` | 超预算自动压缩旧条目 `summary` 并按上限归档，原文按 `raw_key` 无损回溯 |
| 执行过程 | `SessionMemory.execution_trace` + 旁路 `audit_log` | 主上下文保留 `metric_defs` 与最近 2 条步骤，全量审计落后台 |

## 5. 验收指标与监控口径

### 5.1 监控输出字段（`mode="metrics"`）

| 字段名 | 计算口径 |
| --- | --- |
| `current_memory_tokens` | 对当前 `SessionMemory` 规范化紧凑 JSON 调用 `estimate_tokens` 的结果 |
| `raw_cumulative_tokens` | 会话累计旁路明细、原始结论正文与执行步骤的 `estimate_tokens` 总和 |
| `token_saving_ratio` | `round(1 - current_memory_tokens / max(raw_cumulative_tokens, 1), 4)` |
| `raw_conclusion_tokens` | 所有原始未压缩结论正文的估算 tokens 总和 |
| `current_conclusion_tokens` | 当前常驻 `SessionMemory.conclusions[*].summary` 的估算 tokens 总和 |
| `compression_trigger_count` | `sync_memory` 实际发生步骤折叠、结论压缩或结论归档的次数 |
| `history_reload_count` | `retrieve_memory(mode="conclusion")` 调用次数 |
| `cross_agent_transfer_count` | `retrieve_memory(mode="dataset")` 中 `consumer_agent` 非空且不等于源句柄 `source` 的次数 |
| `integrity_block_count` | 因 `INTEGRITY_INVALID_ROW`、`REF_NOT_FOUND` 或 `INTEGRITY_CHECKSUM_MISMATCH` 触发阻断的次数 |
| `stale_block_count` | 因 `STALE_DATA_REF` 触发阻断的次数 |
| `total_refs` | 会话累计创建的数据集句柄总数 |
| `active_refs` | 当前常驻 `SessionMemory.data_refs` 中的句柄数（`<= max_active_refs`） |
| `archived_ref_count` | 已从常驻卡片移出但保留在旁路存储的冷句柄数 |
| `archived_conclusion_count` | 已从常驻卡片移出但保留在后台检索池的历史结论数 |
| `audit_events` | 只追加审计事件流，每条包含 `seq`、`event`、`turn`、`agent`、`ref_id`、`detail` |

### 5.2 六项硬验收指标覆盖矩阵

| 客户验收指标 | 目标阈值 | 验证用例位置 | 动态计算与断言口径 |
| --- | --- | --- | --- |
| 上下文超限导致任务失败率 | `0%` | 8 轮基准第 1 至 8 轮 | 按轮次统计 `current_memory_tokens > 1200` 的超限轮数除以 8，断言为 `0.0%` |
| 唯一标识保留准确率 | `100%` | 8 轮基准与三语言单测 | 逐行比对取回行的 `group_id` 与夹具真值并校验 `id_hash`，脏行与删行触发 `blocked: true` |
| 业务标签与标识关联完整率 | `100%` | 8 轮基准与三语言单测 | 逐行比对 `(group_id, category_code, sorted_tags)` 并校验 `record_hash`，单行标签篡改触发 `blocked: true` |
| 跨智能体应传递数据完整率 | `100%` | 8 轮基准第 2、3、7 轮 | 统计 3 次跨智能体交接实际校验通过行数之和除以期望行数之和（675 / 675），断言为 `100.0%` |
| 连续有效分析轮次 | `>= 7 轮` | 8 轮基准与 20 轮归档单测 | 按轮次累计通过校验的连续轮次达到 `8`（超长单测验证 20 轮持续满足预算） |
| 追加分析历史对象及条件引用准确率 | `>= 95%` | 8 轮基准第 3、4、6、7 轮及边界单测 | 统计 5 项条件/追问核验（`narrowed` 识别、自动收窄下钻、`stale` 阻断、`ref_04` 第二类问题定位、`raw_turn_1_1` 还原）通过率达到 `100.0%` |
