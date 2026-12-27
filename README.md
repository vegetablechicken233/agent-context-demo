# 客服流程多智能体上下文记忆优化示例仓库

本仓库提供客服流程多智能体上下文记忆服务的 Python、Go、Java 三套可运行实现，以及配套技术方案、接口参考和智能体工作规范。

- 技术方案与设计取舍：[docs/technical-proposal.md](docs/technical-proposal.md)
- 字段、MCP 工具参数、错误码与指标口径：[docs/reference.md](docs/reference.md)
- 智能体挂载提示词规范：[skill/SKILL.md](skill/SKILL.md)
- 三语言共享的中性模拟测试数据：[fixtures/customer_service_8turns.json](fixtures/customer_service_8turns.json)

由于客户需求文档第 6 节的典型案例尚待补充，仓库内的测试数据与 8 轮基准采用贴合需求字段定义与追问例句的中性模拟数据。

## 前置环境

三套实现均仅依赖各自语言的标准库，不需要安装第三方依赖包，默认运行也不需要外部大模型 API Key。按需准备以下运行时之一：

- Python 3.10 及以上，已验证版本为 Python 3.13
- Go 1.25 及以上，已验证版本为 Go 1.25
- JDK 21 及以上，已验证版本为 OpenJDK 21

## 目录结构

以下文件树对应仓库当前提交，可通过 `find . -maxdepth 6 -not -path '*/.*' -not -path './demos/java/out*' | sort` 核对。

```text
.
├── AGENTS.md
├── CLAUDE.md
├── README.md
├── docs/
│   ├── technical-proposal.md
│   └── reference.md
├── skill/
│   └── SKILL.md
├── fixtures/
│   └── customer_service_8turns.json
└── demos/
    ├── python/
    │   ├── context_memory_mcp.py
    │   ├── benchmark_8turns.py
    │   └── test_context_memory.py
    ├── go/
    │   ├── go.mod
    │   ├── memory.go
    │   ├── mcp.go
    │   ├── memory_test.go
    │   └── cmd/
    │       ├── mcp-server/main.go
    │       └── benchmark/main.go
    └── java/
        └── src/
            ├── main/java/com/agentcontext/
            │   ├── BenchmarkMain.java
            │   ├── McpServer.java
            │   ├── MemoryStore.java
            │   ├── SimpleJson.java
            │   └── Summarizer.java
            └── test/java/com/agentcontext/
                └── MemoryStoreTest.java
```

## 运行单元测试与 8 轮对比基准

以下命令均在仓库根目录执行。

### Python

运行全部单元测试（含 stdio MCP 协议合规性与 20 轮长会话测试）以及 8 轮对比基准：

```bash
python3 -m unittest discover -s demos/python -p "test_*.py" -v
python3 demos/python/benchmark_8turns.py
```

### Go

进入 `demos/go` 运行单元测试与 8 轮对比基准：

```bash
(cd demos/go && go test -v ./...)
(cd demos/go && go run ./cmd/benchmark)
```

### Java

编译源码与测试类，再分别运行单元测试与 8 轮对比基准：

```bash
javac -encoding UTF-8 -d demos/java/out $(find demos/java/src -name "*.java")
java -cp demos/java/out com.agentcontext.MemoryStoreTest
java -cp demos/java/out com.agentcontext.BenchmarkMain
```

## 预期基准输出

三套语言的 8 轮对比基准均会打印对照组汇总表、审计统计与 4 批数据集引用的双哈希校验和，并在全部 6 项验收断言通过后输出 `ALL 6 ACCEPTANCE ASSERTIONS PASSED.`，退出码为 `0`。三套实现在同一份模拟数据上输出的全部数值与哈希值逐项一致，仅首行标题中的语言名称不同：

```text
Working Context Window Limit : 12000 tokens
SessionMemory Budget         : 1200 tokens

Metric                             | Baseline         | Context MCP      | Target
----------------------------------------------------------------------------------------
Context overflow failure rate      | 25.0%            | 0.0%             | 0.0%
Peak prompt/memory tokens          | 20269            | 1123             | <= 1200
group_id retention accuracy        | 21.0%            | 100.0%           | 100.0%
Tag-to-group_id integrity          | 21.0%            | 100.0%           | 100.0%
Cross-agent transfer completeness  | 21.0%            | 100.0%           | 100.0%
Continuous effective turns         | 2                | 8                | >= 7
Follow-up reference accuracy       | 40.0%            | 100.0%           | >= 95.0%

Audit & Hashes:
  raw_cumulative_tokens      : 45978
  final_memory_tokens        : 1123
  token_saving_ratio         : 97.56%
  compression_trigger_count  : 5
  history_reload_count       : 1
  cross_agent_transfer_count : 3
  integrity_block_count      : 2
  stale_block_count          : 1
  ref_01.id_hash             : 31805062ef66cfde
  ref_01.record_hash         : f1aa014a1f29b7eb
  ref_02.id_hash             : b9feb850b0602a6d
  ref_02.record_hash         : c48479dd9da93b9c
  ref_03.id_hash             : 9c4fdf0eeb720809
  ref_03.record_hash         : 4852a3e261b25e1c
  ref_04.id_hash             : ff2535fd05844fa2
  ref_04.record_hash         : 435c7e5b2da5d031

ALL 6 ACCEPTANCE ASSERTIONS PASSED.
```

## 启动标准 MCP stdio 服务

三套实现均通过 stdin 与 stdout 提供按换行分隔的标准 MCP JSON-RPC 2.0 服务，暴露 `store_dataset`、`sync_memory`、`retrieve_memory` 三个工具，可直接配置到支持 MCP 的智能体客户端中：

```bash
# Python MCP Server
python3 demos/python/context_memory_mcp.py

# Go MCP Server
(cd demos/go && go run ./cmd/mcp-server)

# Java MCP Server（需先执行上文 javac 编译）
java -cp demos/java/out com.agentcontext.McpServer
```

服务端默认启用本地确定性摘要器，不发起外网请求。如需在手工联调或生产环境中改用 OpenAI 兼容 HTTP 摘要接口，在启动上述命令前设置以下环境变量：

```bash
export ENABLE_LLM_SUMMARIZER=1
export OPENAI_BASE_URL="https://api.openai.com/v1"
export OPENAI_API_KEY="<your-api-key>"
export OPENAI_MODEL="gpt-4o-mini"
```

当接口超时或返回异常时，服务端会自动回退到本地确定性摘要器，不会中断记忆同步流程。
