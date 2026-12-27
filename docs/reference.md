# 上下文记忆服务接口与字段参考手册

本文档列出 `context-memory-mcp` 的 `SessionMemory` 字段定义、条件复用三态判定规则、MCP JSON-RPC 2.0 工具入参与出参、8 个业务错误码、六类信息存储映射以及监控与验收指标口径。方案背景与设计取舍见 [技术方案](technical-proposal.md)，启动与测试步骤见 [运行指南](../README.md)。

## 1. SessionMemory 字段与压缩规则

`SessionMemory` 是常驻主上下文的 JSON 视图，默认参数为 `token_budget = 1200`、`max_active_refs = 6`、`max_active_conclusions = 8`。

| 字段路径 | 类型 | 说明 | 压缩与归档规则 |
| --- | --- | --- | --- |
| `session_id` | `string` | 会话唯一标识，全部存储读写与审计的隔离键 | 禁止压缩 |
| `user_requirement.goal` | `string` | 当前分析目标 | 禁止压缩，支持原地更新 |
| `user_requirement.time_range` | `string` | 当前生效时间范围，如 `T1`、`T2` | 禁止压缩，变更后立即重算全部数据引用的 `reuse_state` |
| `user_requirement.filters` | `object` | 当前生效结构化筛选条件键值表 | 禁止压缩，支持合并更新、传 `null` 删除键或通过 `replace_filters: true` 整体替换 |
| `data_refs` | `map<string, DataRefHeader>` | 当前常驻的活跃数据引用摘要集合，最多保留 `max_active_refs` 条 | 引用摘要禁止压缩，超出上限时先移出最早的 `stale: true` 引用，再按创建时间移出最早的引用，底层数据保留在独立明细表中 |
| `data_refs[ref_id].ref_id` | `string` | 数据引用编号，按会话递增，如 `ref_01` | 禁止压缩或改写 |
| `data_refs[ref_id].source` | `string` | 写入该数据集的子智能体标识 | 禁止压缩 |
| `data_refs[ref_id].count` | `integer` | 独立明细表中的精确行数 | 禁止压缩，每次读取实时核对 |
| `data_refs[ref_id].id_hash` | `string` | 去重排序后 `group_id`（UTF-8 字节序）以 `\n` 拼接的 SHA-256 十六进制小写前 16 位 | 禁止压缩，每次读取实时重算核对 |
| `data_refs[ref_id].record_hash` | `string` | 按 `group_id` 升序排列后，每行以 `group_id\tcategory_code\tsorted_tags` 拼接的 SHA-256 十六进制小写前 16 位 | 禁止压缩，每次读取实时重算核对，用于检测分类编码或标签篡改 |
| `data_refs[ref_id].tag_counts` | `map<string, integer>` | 按 `category_code:tag` 统计的频次表，按键名排序 | 禁止压缩 |
| `data_refs[ref_id].sample_group_ids` | `string[]` | 按字典序排列的前 3 个样例 `group_id` | 固定最多 3 条 |
| `data_refs[ref_id].filters_snapshot` | `object` | 数据集写入时的 `time_range` 与 `filters` 快照，派生引用继承源快照并叠加过滤条件 | 禁止压缩 |
| `data_refs[ref_id].reuse_state` | `enum` | 与当前需求比对后的三态结果，取值 `exact`、`narrowed` 或 `incompatible` | 随需求更新即时重算 |
| `data_refs[ref_id].stale` | `boolean` | 过期标记，仅当 `reuse_state == "incompatible"` 时为 `true` | 随需求更新即时重算 |
| `archived_ref_count` | `integer` | 已从常驻 `data_refs` 移出但仍保存在独立明细表中的较早引用数 | 实时统计 |
| `conclusions` | `ConclusionItem[]` | 当前常驻的阶段结论列表，最多保留 `max_active_conclusions` 条 | 超预算先压缩较早条目的 `summary`，仍超预算或超条数上限时按从旧到新移入 `archived_conclusions` |
| `conclusions[*].turn` | `integer` | 产生该结论的对话轮次 | 禁止压缩 |
| `conclusions[*].summary` | `string` | 结论正文或压缩后的精炼摘要，默认确定性摘要上限 60 字符 | 可压缩，完整原文保存在 `raw_payloads[raw_key]` |
| `conclusions[*].refs` | `string[]` | 该结论关联的 `ref_id` 列表 | 禁止压缩 |
| `conclusions[*].tags` | `string[]` | 该结论关联的业务标签列表 | 禁止压缩 |
| `conclusions[*].raw_key` | `string` | 会话内唯一原文回溯键，格式 `raw_turn_<turn>_<seq>`，如 `raw_turn_1_1` | 禁止压缩，单调递增永不覆写 |
| `conclusions[*].compressed` | `boolean` | 该条目是否已触发摘要压缩 | 压缩后置为 `true` |
| `archived_conclusion_count` | `integer` | 已移出常驻 `conclusions` 但仍可检索回查的历史结论数 | 实时统计 |
| `execution_trace.metric_defs` | `map<string, string>` | 当前生效指标口径定义表 | 禁止压缩 |
| `execution_trace.recent_steps` | `string[]` | 近期执行步骤摘要 | 超预算时折叠最早条目，保留最近 2 条 |
| `execution_trace.folded_step_count` | `integer` | 已折叠至审计日志的历史步骤总数 | 只增不减 |

## 2. 条件复用三态判定规则

服务端维护每个数据引用的 `filters_snapshot` 与实际具备非空值的行级可下钻维度集合 `available_dimensions`。`available_dimensions` 必含 `category_code` 与 `tag`，仅当该数据集全部行的 `cluster_id` 均非空时才包含 `cluster_id`。将当前会话条件定义为 `current = {"time_range": user_requirement.time_range, **user_requirement.filters}`，三态判定如下表所示。

| 条件比对结果 | `reuse_state` | `stale` | 读取与过滤行为 |
| --- | --- | --- | --- |
| `time_range` 与全部过滤键值按严格类型完全相等，区分布尔与整数 | `exact` | `false` | 允许直接读取与复用 |
| `time_range` 相等，旧快照键值全部保留且值不变，新增键全部属于 `available_dimensions` 且取值均为单个非空字符串 | `narrowed` | `false` | 允许直接读取，未传 `allow_stale: true` 时服务端自动叠加会话新增的收窄维度过滤，显式传入冲突过滤值时返回 `FILTER_CONFLICT` 阻断 |
| `time_range` 变更、任一旧键被删除或改值、新增键不在 `available_dimensions` 内，或新增键值为空串、数组、对象等非单值类型 | `incompatible` | `true` | 默认返回 `STALE_DATA_REF` 阻断，显式传入 `allow_stale: true` 时放行跨周期对比读取，通过 `save_as_ref: true` 派生的新引用仍继承旧 `filters_snapshot` |

## 3. MCP 工具与 JSON-RPC 2.0 规范

服务端遵循 MCP JSON-RPC 2.0 规范，协议版本 `protocolVersion` 为 `2024-11-05`，通过按换行分隔的 stdin 与 stdout 通信。

- 支持方法：`initialize`、`ping`（返回 `{}`）、`tools/list`、`tools/call`。
- 通知处理：任何不含 `id` 字段的合法 JSON-RPC 通知，例如 `notifications/initialized` 与 `notifications/cancelled`，均不向 stdout 输出响应。
- 协议错误码：JSON 解析失败返回 `-32700`，顶层非对象或非法 `jsonrpc`/`method` 返回 `-32600`，未知方法或未知工具返回 `-32601`，缺失必填参数或参数类型错误返回 `-32602`，服务内部未捕获异常返回 `-32603`。
- 工具响应格式：`tools/call` 响应同时填充 `content[0].text`（规范化紧凑 JSON 字符串）、`structuredContent`（结果对象）与 `isError`（`!ok`）。

### 3.1 `store_dataset`

校验明细行结构与完整性，将记录写入独立明细表并注册引用摘要，响应不包含明细行。

入参（5 个参数）：

| 参数名 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `string` | 是 | 非空会话标识 |
| `source` | `string` | 是 | 非空写入方智能体名称，如 `data_explorer`、`quality_inspector` |
| `rows` | `DatasetRow[]` | 是 | 明细列表，每行须含非空且批内唯一的 `group_id`、非空 `category_code`、非空字符串数组 `tags`，可选字符串 `cluster_id` 与数值字典 `metrics` |
| `filters_snapshot` | `object` | 否 | 生成该数据集时的条件快照，省略时自动继承当前 `user_requirement` 快照 |
| `turn` | `integer` | 否 | 当前轮次编号，默认 `0`，用于审计记录 |

成功出参：`{"ok": true, "blocked": false, "ref": DataRefHeader, "offloaded_raw_tokens": integer}`。

### 3.2 `sync_memory`

更新用户需求、重算全部数据引用三态、记录本轮结论与执行步骤，并在超出 `max_active_conclusions` 或 `token_budget` 时自动执行步骤折叠、结论压缩与较旧结论归档。

入参（8 个参数）：

| 参数名 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `string` | 是 | 非空会话标识 |
| `turn` | `integer` | 是 | 当前轮次编号 |
| `requirement_patch` | `object` | 否 | 可含 `goal`、`time_range`、`filters` 与布尔字段 `replace_filters`，`filters` 中键值为 `null` 表示删除该键 |
| `conclusion_text` | `string` | 否 | 本轮完整分析结论，同时以唯一键 `raw_turn_<turn>_<seq>` 存入 `raw_payloads` |
| `refs` | `string[]` | 否 | 本轮结论关联的 `ref_id` 列表 |
| `tags` | `string[]` | 否 | 本轮结论关联的业务标签列表 |
| `trace_step` | `object` | 否 | 可含字符串 `step`（执行步骤摘要）与对象 `metric_defs`（指标口径键值表） |
| `token_budget` | `integer` | 否 | 常驻视图 token 预算上限，默认 `1200` |

成功出参：`{"ok": true, "blocked": false, "session_memory": SessionMemory, "metrics": MetricsSummary}`。

### 3.3 `retrieve_memory`

按 `mode` 读取校验后的独立明细或分组聚合结果、无损回查历史结论原文（含已归档结论）或查询运行态监控指标。

入参（18 个参数，Python、Go、Java 的 `tools/list` 逐字节一致）：

| 参数名 | 类型 | 必填 | 适用模式 | 说明 |
| --- | --- | --- | --- | --- |
| `session_id` | `string` | 是 | 全部 | 非空会话标识 |
| `mode` | `enum` | 是 | 全部 | 取值 `dataset`、`conclusion` 或 `metrics` |
| `ref_id` | `string` | `dataset` 必填 | `dataset` | 主数据源引用标识 |
| `intersect_ref_id` | `string` | 否 | `dataset` | 与 `ref_id` 按 `group_id` 求交集的第二个引用标识，命中记录保留主行字段并合并去重双方 `tags` |
| `filter_category` | `string` | 否 | `dataset` | 按 `category_code` 精确过滤 |
| `filter_tag` | `string` | 否 | `dataset` | 按 `tags` 包含指定标签过滤 |
| `filter_cluster_id` | `string` | 否 | `dataset` | 按 `cluster_id` 精确过滤 |
| `filter_group_ids` | `string[]` | 否 | `dataset` | 限定指定 `group_id` 子集 |
| `group_by` | `enum` | 否 | `dataset` | 分组聚合维度，白名单为 `category_code`、`cluster_id`、`tag`、`group_id` |
| `limit` | `integer` | 否 | `dataset` | 限制本次 `rows` 返回条数，不影响 `count`、`id_hash`、`record_hash`、`grouped` 与 `derived_ref` |
| `save_as_ref` | `boolean` | 否 | `dataset` | 为 `true` 且命中行数大于 0 时，将过滤后全集注册为新引用，继承源快照并叠加本次过滤条件 |
| `allow_stale` | `boolean` | 否 | `dataset` | 为 `true` 时允许读取 `stale: true` 的引用并跳过 `narrowed` 自动过滤，默认 `false` |
| `consumer_agent` | `string` | 否 | `dataset`、`conclusion` | 调用方智能体标识，非空且不等于源引用 `source` 时计入跨智能体传递 |
| `raw_key` | `string` | 否 | `conclusion` | 按原文键精确回查压缩前完整文本，覆盖常驻与已归档结论 |
| `keyword` | `string` | 否 | `conclusion` | 在结论摘要与原文中按子串检索，覆盖常驻与已归档结论 |
| `tag` | `string` | 否 | `conclusion` | 按结论关联标签检索，覆盖常驻与已归档结论 |
| `filter_turn` | `integer` | 否 | `conclusion` | 按结论产生轮次过滤，覆盖常驻与已归档结论 |
| `turn` | `integer` | 否 | 全部 | 当前审计轮次，默认 `0`，在 `conclusion` 模式未传 `raw_key`、`keyword`、`tag`、`filter_turn` 且 `turn > 0` 时兼作轮次筛选 |

各模式成功出参字段：

| 模式 | 成功出参字段 |
| --- | --- |
| `mode="dataset"` | `ok`（`true`）、`blocked`（`false`）、`ref_id`、`integrity_verified`（`true`）、`count`、`id_hash`、`record_hash`、`reuse_state`、`rows`（`DatasetRow[]`）。传入 `group_by` 时附加 `grouped`，键为分组值，值为 `{count, avg_metrics, sum_metrics}`，其中数值指标均按远离零方向四舍五入保留 2 位小数。`save_as_ref=true` 且 `count > 0` 时附加 `derived_ref`（`DataRefHeader`） |
| `mode="conclusion"`（按 `raw_key`） | `ok`（`true`）、`blocked`（`false`）、`raw_key`、`raw_text` |
| `mode="conclusion"`（按条件检索） | `ok`（`true`）、`blocked`（`false`）、`matches`，每项包含 `ConclusionItem` 全部字段与布尔标记 `archived` |
| `mode="metrics"` | `ok`（`true`）、`blocked`（`false`）、`metrics`，完整字段见第 5.1 节 |

### 3.4 业务错误码与阻断行为

服务端共定义 8 个业务错误码，全部通过 `structuredContent` 返回，调用方须检查 `blocked` 字段决定是否终止结论输出。

| `error_code` | `blocked` | 触发场景 | 下游处理要求 |
| --- | --- | --- | --- |
| `INTEGRITY_INVALID_ROW` | `true` | `store_dataset` 传入空 `rows`、非对象行、缺失或重复 `group_id`、缺失 `category_code`、空 `tags` 或含空标签元素 | 拒绝入库，禁止生成全量分析结论 |
| `REF_NOT_FOUND` | `true` | `retrieve_memory(mode="dataset")` 未传 `ref_id`，或指定的 `ref_id`、`intersect_ref_id` 不存在 | 禁止生成全量分析结论，核对会话内数据引用列表 |
| `STALE_DATA_REF` | `true` | 读取 `reuse_state == "incompatible"` 的引用且未传 `allow_stale: true` | 禁止直接复用，按当前需求重查上游或显式传入 `allow_stale: true` 做对比 |
| `FILTER_CONFLICT` | `true` | 读取 `reuse_state == "narrowed"` 的引用时，显式传入的过滤参数值与当前会话新增的收窄条件冲突 | 修正过滤参数，或先调用 `sync_memory` 更新 `user_requirement` |
| `INTEGRITY_CHECKSUM_MISMATCH` | `true` | 读取明细行时发现字段损坏，或重算行数、`id_hash`、`record_hash` 任一项与引用摘要不一致，出参附带期望与实测值 | 立即阻断，禁止输出全量结论，向调用方报告校验偏差 |
| `INVALID_GROUP_BY` | `false` | `group_by` 不在 `category_code`、`cluster_id`、`tag`、`group_id` 白名单内 | 改用白名单字段后重试 |
| `RAW_KEY_NOT_FOUND` | `false` | `retrieve_memory(mode="conclusion")` 指定的 `raw_key` 不存在 | 核对 `SessionMemory.conclusions[*].raw_key` 或改用条件检索 |
| `INVALID_MODE` | `false` | `retrieve_memory` 传入 `dataset`、`conclusion`、`metrics` 之外的 `mode` | 传入合法 `mode` 后重试 |

## 4. 六类信息与存储结构映射

| 需求分类 | 对应字段或独立存储表 | 完整性与压缩策略 |
| --- | --- | --- |
| 用户需求 | `SessionMemory.user_requirement` | 完整保留，支持动态更新，禁止压缩 |
| 唯一标识 | 独立明细表 `dataset_rows.group_id` 与 `data_refs[*].id_hash` | 完整保留，入库校验非空与批内唯一，读取重算 `id_hash` |
| 业务标签 | 独立明细表 `dataset_rows.category_code`、`tags` 与 `data_refs[*].record_hash`、`tag_counts` | 与 `group_id` 行级绑定存储，入库校验非空，读取重算 `record_hash` |
| 分析数据 | 独立明细表 `dataset_rows`（含 `cluster_id` 与 `metrics`，按 `session_id` 与 `ref_id` 索引） | 与推理上下文分离，按 `ref_id` 过滤、求交集与分组聚合读取 |
| 分析结论 | `SessionMemory.conclusions`、`archived_conclusions` 与 `raw_payloads` | 超预算自动压缩较早条目摘要并按上限归档，完整原文按 `raw_key` 回查 |
| 执行过程 | `SessionMemory.execution_trace` 与 `audit_events` | 主上下文保留 `metric_defs` 与最近 2 条步骤，完整调用与异常记录落审计流 |

## 5. 监控指标与验收口径

### 5.1 监控输出字段

调用 `retrieve_memory(mode="metrics")` 返回的 `metrics` 对象包含以下 15 个字段。

| 字段名 | 计算口径 |
| --- | --- |
| `current_memory_tokens` | 对当前 `SessionMemory` 规范化紧凑 UTF-8 JSON 执行 `estimate_tokens` 的结果 |
| `raw_cumulative_tokens` | 会话累计原始明细、未压缩结论正文与执行步骤的 `estimate_tokens` 总和 |
| `token_saving_ratio` | `1 - current_memory_tokens / max(raw_cumulative_tokens, 1)`，按远离零方向四舍五入保留 4 位小数 |
| `raw_conclusion_tokens` | 所有原始未压缩结论正文的估算 tokens 总和 |
| `current_conclusion_tokens` | 当前常驻 `SessionMemory.conclusions[*].summary` 的估算 tokens 总和 |
| `compression_trigger_count` | `sync_memory` 实际发生步骤折叠、结论压缩或结论归档的累计次数 |
| `history_reload_count` | `retrieve_memory(mode="conclusion")` 的累计调用次数 |
| `cross_agent_transfer_count` | `retrieve_memory(mode="dataset")` 中 `consumer_agent` 非空且不等于源引用 `source` 的累计次数 |
| `integrity_block_count` | 因 `INTEGRITY_INVALID_ROW`、`REF_NOT_FOUND` 或 `INTEGRITY_CHECKSUM_MISMATCH` 触发阻断的累计次数 |
| `stale_block_count` | 因 `STALE_DATA_REF` 触发阻断的累计次数 |
| `total_refs` | 会话累计创建的数据集引用总数 |
| `active_refs` | 当前常驻 `SessionMemory.data_refs` 中的活跃引用数，不超过 `max_active_refs` |
| `archived_ref_count` | 已移出常驻卡片但仍保留在独立存储中的较早引用数 |
| `archived_conclusion_count` | 已移出常驻卡片但仍保留在后台检索池中的历史结论数 |
| `audit_events` | 只增不改的审计事件列表，每条含 `seq`、`event`、`turn`、`agent`、`ref_id`、`detail` |

### 5.2 六项验收指标计算与断言口径

| 验收指标 | 目标阈值 | 验证位置 | 动态计算与断言口径 |
| --- | --- | --- | --- |
| 上下文超限失败率 | `0%` | 8 轮基准第 1 至 8 轮 | 统计 `current_memory_tokens` 超过 `1200` 或 `12000` 的轮次除以 `8`，断言为 `0.0%` |
| 唯一标识保留准确率 | `100%` | 8 轮基准与三语言单测 | 逐行比对取回记录的 `group_id` 与测试数据真值并校验 `id_hash`，脏行与删行触发 `blocked: true` |
| 标签内容及关联关系保留准确率 | `100%` | 8 轮基准与三语言单测 | 逐行比对 `(group_id, category_code, sorted_tags)` 并校验 `record_hash`，单行标签篡改触发 `blocked: true` |
| 跨智能体应传递数据完整率 | `100%` | 8 轮基准第 2、3、7 轮 | 统计 3 次跨智能体交接校验通过的行数之和除以期望行数之和（`685 / 685`），断言为 `100.0%` |
| 连续有效分析轮次 | `>= 7 轮` | 8 轮基准与 20 轮长会话单测 | 按轮次累计校验通过的连续轮次达到 `8`，20 轮长会话测试持续维持在 `1200 tokens` 预算内 |
| 追加分析历史对象及条件引用准确率 | `>= 95%` | 8 轮基准第 3、4、6、7 轮与边界单测 | 统计 5 项核验（`narrowed` 判定、自动收窄下钻、`STALE_DATA_REF` 阻断、`ref_04` 第二标签定位、`raw_turn_1_1` 原文还原）通过率达到 `100.0%` |
