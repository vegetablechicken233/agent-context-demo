# Repository Guide

本仓库提供客服流程多智能体上下文记忆优化方案与多语言可运行实现（Python、Go、Java），基于同一接口规范实现「1 张常驻 `SessionMemory` JSON 卡 + 旁路存储 + 3 个标准 MCP 工具」。

## 核心接口不变量

1. Python、Go、Java 三套实现共享 `fixtures/customer_service_8turns.json`，对同一批明细必须计算出完全一致的 `count`、`id_hash`、`tag_counts`、压缩后上下文 token 估算值与 6 项验收指标。
2. `id_hash` 为去重 `group_id` 按 UTF-8 字节序升序以 `\n` 拼接后的 SHA-256 前 16 位；`record_hash` 为按 `group_id` 升序的 `group_id\tcategory_code\tsorted_tags` 拼接后的 SHA-256 前 16 位，读取时两项均须实时重算核对。
3. 服务端仅对外暴露 `store_dataset`、`sync_memory`、`retrieve_memory` 三个标准 MCP JSON-RPC 2.0 工具，不含 `id` 的通知一律静默不回包，支持 `ping`，缺必填字段或类型错误统一返回 `-32602`。
4. `store_dataset` 发现空或重复 `group_id`、缺失 `category_code` 或空 `tags` 时必须拒绝入库并返回 `blocked: true`；`retrieve_memory(mode="dataset")` 发现句柄不存在、行数/`id_hash`/`record_hash` 不匹配、未授权复用过期句柄或 `narrowed` 过滤冲突时必须返回 `blocked: true`。
5. `sync_memory` 更新 `user_requirement` 后即时比对每个句柄的 `filters_snapshot` 与实际非空行级维度，写入 `reuse_state`（`exact`、`narrowed`、`incompatible`）与 `stale`；派生句柄继承源快照并叠加过滤条件，禁止洗白过期句柄。
6. 常驻卡片受 `max_active_refs`（默认 6）与 `max_active_conclusions`（默认 8）及 `token_budget` 约束，超限句柄与冷结论移入后台并记录 `archived_ref_count`、`archived_conclusion_count`，每条结论分配唯一 `raw_turn_<turn>_<seq>`，所有归档记录均可通过 `retrieve_memory` 精确检索。
7. 所有单元测试与 8 轮基准默认使用本地确定性摘要器，严禁在自动化测试中发起外部收费模型请求；可选的 OpenAI 兼容 HTTP 摘要器仅在显式开启配置时启用。
8. 全仓代码、文档、注释与提交信息必须保持完全通用化，严禁出现任何特定企业名称、内部系统名称或专有框架标识，提交前须执行敏感词全仓检索确认零命中。

## 验证命令

```bash
# Python
python3 -m unittest discover -s demos/python -p "test_*.py" -v
python3 demos/python/benchmark_8turns.py

# Go
(cd demos/go && go test -v ./... && go run ./cmd/benchmark)

# Java
javac -d demos/java/out $(find demos/java/src -name "*.java")
java -cp demos/java/out com.agentcontext.MemoryStoreTest
java -cp demos/java/out com.agentcontext.BenchmarkMain
```

## 文档约定

- 外部方案文档位于 `docs/technical-proposal.md`，遵循正式工程中文书面语。
- 主智能体挂载提示词规范位于 `skill/SKILL.md`。
