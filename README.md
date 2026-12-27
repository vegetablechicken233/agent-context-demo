# 客服流程多智能体上下文记忆优化示例仓库

本仓库提供客服流程多智能体上下文记忆服务的 Python、Go、Java 三套零外部依赖可运行实现，以及配套技术方案与智能体工作规范。

- 技术方案与取舍说明：[docs/technical-proposal.md](docs/technical-proposal.md)
- 字段、工具入参出参与错误码参考：[docs/reference.md](docs/reference.md)
- 智能体挂载提示词规范：[skill/SKILL.md](skill/SKILL.md)
- 三语言共享 8 轮测试夹具：[fixtures/customer_service_8turns.json](fixtures/customer_service_8turns.json)

## 前置环境

在运行对应语言示例前，确认本机已安装以下运行时之一（三套实现均仅依赖各自标准库，无需外网下载依赖包，也无需配置付费模型 API Key）：

- Python 3.10 及以上（验证环境为 Python 3.13）
- Go 1.21 及以上（验证环境为 Go 1.25）
- JDK 21 及以上（验证环境为 OpenJDK 21）

## 目录结构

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
            │   ├── SimpleJson.java
            │   ├── Summarizer.java
            │   ├── MemoryStore.java
            │   ├── McpServer.java
            │   └── BenchmarkMain.java
            └── test/java/com/agentcontext/
                └── MemoryStoreTest.java
```

## 运行单元测试与 8 轮对比基准

所有命令默认在仓库根目录执行。

### Python

运行单元测试（含 stdio MCP 通信测试）与 8 轮对比基准：

```bash
python3 -m unittest discover -s demos/python -p "test_*.py" -v
python3 demos/python/benchmark_8turns.py
```

### Go

进入 `demos/go` 运行单元测试与 8 轮对比基准：

```bash
(cd demos/go && go test -v ./... && go run ./cmd/benchmark)
```

### Java

编译源码与测试类后运行单元测试与 8 轮对比基准：

```bash
javac -encoding UTF-8 -d demos/java/out $(find demos/java/src -name "*.java")
java -cp demos/java/out com.agentcontext.MemoryStoreTest
java -cp demos/java/out com.agentcontext.BenchmarkMain
```

## 预期输出

三套语言的 8 轮基准程序均会在终端打印对照组汇总表并执行 6 项硬断言，最后输出 `ALL 6 ACCEPTANCE ASSERTIONS PASSED.` 并以退出码 `0` 结束。三套实现在同一夹具上输出的核心数值与校验和完全一致：

```text
Metric                             | Baseline         | Context MCP      | Target
----------------------------------------------------------------------------------------
Context overflow failure rate      | 25.0%            | 0.0%             | 0.0%
Peak prompt/memory tokens          | 22731            | 1193             | <= 1200
group_id retention accuracy        | 18.6%            | 100.0%           | 100.0%
Tag-to-group_id integrity          | 18.6%            | 100.0%           | 100.0%
Cross-agent transfer completeness  | 18.6%            | 100.0%           | 100.0%
Continuous effective turns         | 2                | 8                | >= 7
Follow-up reference accuracy       | 20.0%            | 100.0%           | >= 95.0%

Audit & Hashes:
  raw_cumulative_tokens      : 50941
  final_memory_tokens        : 1138
  token_saving_ratio         : 97.77%
  compression_trigger_count  : 5
  history_reload_count       : 1
  cross_agent_transfer_count : 3
  integrity_block_count      : 2
  stale_block_count          : 1
  ref_01.id_hash             : c6648871c90c081b
  ref_02.id_hash             : e7aeb78b886acdf7
  ref_03.id_hash             : 906da85688a7459f
  ref_04.id_hash             : 44a3b329df16314c
```

## 启动标准 MCP stdio 服务

三套实现均支持以标准 MCP JSON-RPC 2.0（换行分隔）通过 stdin/stdout 启动，可直接配置到任意支持 MCP 的智能体客户端：

```bash
# Python MCP Server
python3 demos/python/context_memory_mcp.py

# Go MCP Server
(cd demos/go && go run ./cmd/mcp-server)

# Java MCP Server（需先执行上文 javac 编译）
java -cp demos/java/out com.agentcontext.McpServer
```

默认启用本地确定性摘要器，不发起外网请求。如需在生产或手工测试中启用 OpenAI 兼容 HTTP 摘要接口，在启动上述服务前显式设置环境变量：

```bash
export ENABLE_LLM_SUMMARIZER=1
export OPENAI_BASE_URL="https://api.openai.com/v1"
export OPENAI_API_KEY="<your-api-key>"
export OPENAI_MODEL="gpt-4o-mini"
```
