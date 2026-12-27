# AgentScope Java 1.0 · 全景与核心特性

> **一句话**：AgentScope Java（ASJ）是阿里开源、**以 Agentic 为核心**的多智能体开发框架——和 Spring AI Alibaba（以 Graph/Workflow 为核心）是两条路。
>
> **本文覆盖**：AgentScope 1.0 目录下 14 篇内容的整理：定位 → ReAct 主循环 → 记忆三层 → 上下文与 Hook → 工具/MCP/RAG/Skill → HITL/Plan → 还有哪些可总结。

---

## 一、它是什么，和 Spring AI Alibaba 什么关系

**AgentScope** 是阿里开源的、以开发者为中心的**多智能体（Multi-Agent）应用开发框架**，定位是「让开发者更轻松地构建基于 LLM 的分布式、高容错、多智能体应用」。

**AgentScope Java（ASJ）** 是它的 Java 版，提供智能体所需的一切：**ReAct 推理、工具调用、内存管理、多智能体协作**。

### 与 Spring AI Alibaba 的关系

| 维度 | **Spring AI Alibaba** | **AgentScope Java** |
|---|---|---|
| 核心编排 | **Graph / StateGraph** | **Agentic（Agent 自己决策）** |
| 定位 | 智能体开发 + **Spring 生态无缝集成** | 帮助 Java 开发者降低 Agent 门槛 |
| 强项 | 与 Spring / 阿里云生态（Qwen、Higress、Nacos）深度整合 | 自主型 Agent、多智能体协作 |
| 官方建议 | **基于 Workflow 构建** → 用 Spring AI Alibaba | **以 Agentic 为核心** → 用 AgentScope-Java |

> **选型一句话**：**要「流程编排」→ Spring AI Alibaba；要「自主型 Agent」→ AgentScope Java。**

> 版本说明：本文基于 **1.0.12**；2.0 有较大改动但当时还是 snapshot（且 Hook 已被标 `@Deprecated`，官方推荐迁到 `MiddlewareBase`）。

---

## 二、ReAct 主循环：整个框架的心脏

### 2.1 ReAct 要解决的五个问题

> ReAct 论文的思想就一句话：让 LLM 交替**「思考（Reasoning）」**和**「行动（Acting）」**，直到得出最终答案。
> 落到工程上要回答五个问题：

1. **怎么把 LLM 决定的工具调用真正执行掉**（reasoning → acting）
2. **怎么把工具结果再喂回 LLM**（acting → reasoning）
3. **什么时候停**（maxIters / 没有 tool_use / HITL stop / 完成）
4. **流式输出**怎么既展示给用户、又能在结束时拼成完整 Msg
5. **任意一步暂停或崩溃后**，下次能从中间状态恢复

> **ReActAgent 的所有复杂度，都是在回答这五个问题。**

### 2.2 Builder 装配：ReActAgent 自己不持有工具

```java
public ReActAgent build() {
    Toolkit agentToolkit = this.toolkit.copy();        // ① 深拷贝，防 Agent 间互相污染
    if (enableMetaTool)               agentToolkit.registerMetaTool();
    if (enablePendingToolRecovery)    hooks.add(new PendingToolRecoveryHook());
    if (longTermMemory != null)       configureLongTermMemory(agentToolkit);
    if (!knowledgeBases.isEmpty())    configureRAG(agentToolkit);
    if (planNotebook != null)         configurePlan(agentToolkit);
    if (skillBox != null)             configureSkillBox(agentToolkit);
    return new ReActAgent(this, agentToolkit);
}
```

**几个刻意的设计**：

| 设计 | 为什么 |
|---|---|
| **Toolkit 深拷贝** | 同一个 Toolkit 注册到多个 Agent 时各自独立——RAG/Skill 给 Agent A 注册的工具不会污染 Agent B |
| **注册顺序有意为之** | LongTermMemory 优先（STATIC 模式要早拿到 `PreReasoningEvent`）；PendingToolRecoveryHook 最早期（priority=10，能在用户 hook 前补救悬空 ToolUse） |
| **扩展都走同一入口** | LongTermMemory / RAG / Skill / Plan 全都通过「toolkit + hook list」插进来——**所有扩展能力对主循环是透明的** |

### 2.3 `call()`：所有 Agent 的统一行为契约

```java
public final Mono<Msg> call(List<Msg> msgs) {
    return Mono.using(
        this::acquireExecution,                          // ① 占执行权
        resource -> TracerRegistry.get().callAgent(
            this, msgs,
            () -> notifyPreCall(msgs)                    // ② PreCallEvent
                  .flatMap(this::doCall)                 // ③ 子类实现
                  .flatMap(this::notifyPostCall)         // ④ PostCallEvent
                  .onErrorResume(createErrorHandler(...))// ⑤ 兜底 + handleInterrupt
        ),
        this::releaseExecution,                          // ⑥ 释放
        true);
}
```

> 这条链定义了**所有 Agent 的统一行为契约**：`doCall` 拿到的是 PreCall hook **修改后**的 input（可以改写、注入）；返回的 Msg 又会被 PostCall hook 包一层（可全局改写最终回答）。

### 2.4 `doCall()` 的四个分支

| 分支 | 条件 | 含义 |
|---|---|---|
| ① | memory 干净（无 pending 工具调用） | **最常见**：把用户消息入 memory，从 iteration 0 开始 reasoning |
| ② | 有 pending、但本次输入为空 | **HITL 恢复**：上一轮暂停，这次空 call → 直接进 acting 把那批 pending 跑掉 |
| ③ | 用户主动注入了 ToolResult | 回填工具结果（如 ToolSuspendException 后用户填表）/ 伪造失败让模型重规划 |
| ④ | 有 pending 但什么都没有 | **直接报错，而不是「假装没看见」** |

### 2.5 `reasoning()` / `acting()` / 终止条件

**流程**：`PreReasoning` → `model.stream(...)`（流式 chunk 进 `ReasoningContext`）→ `PostReasoning` → 看几个信号：
- **HITL stop**（`stopRequested`）→ 返回带 `REASONING_STOP_REQUESTED` 的消息
- **gotoReasoning**（重新思考）→ 递归 `reasoning(iter+1, ignoreMaxIters=true)`
- **已完成**（没有 ToolUseBlock）→ 直接返回
- 否则 → 进入 `acting()`

**五种终止条件**：`isFinished(msg)`（无 ToolUseBlock）/ `isStopRequested()`（HITL）/ `ToolSuspendException`（工具挂起）/ `iter >= maxIters` → `summarizing()` / 中断。

> **`summarizing()` 是强制收尾**：达到 maxIters 仍未完成时，让模型对当前已完成的工作做总结（带 `GenerateReason.MAX_ITERATIONS`），并写回 memory。

### 2.6 一张图

```mermaid
flowchart TB
    A["agent.call(msg)"] --> B["acquireExecution（占执行权）"]
    B --> C["PreCallEvent<br/>Hook 可改 input"]
    C --> D["doCall 四分支"]
    D --> E["reasoning<br/>PreReasoning → model.stream → PostReasoning"]
    E -->|"有 ToolUse"| F["acting<br/>PreActing → executeToolCalls → PostActing"]
    E -->|"无 ToolUse / 完成"| G["返回"]
    E -->|"stopRequested"| H["HITL 暂停（返回未执行的 ToolUse）"]
    E -->|"maxIters"| I["summarizing → 总结"]
    F -->|"未暂停"| E
    F -->|"stopRequested / ToolSuspend"| H
    D -->|"空 msgs（恢复）"| F
    D -->|"注入 ToolResult"| F
    G --> J["PostCallEvent（Hook 可改最终答案）"]
    I --> J
    H --> K["用户确认后 agent.call() 续跑"]
    K --> F
```

---

## 三、记忆的三层体系

### 3.1 三层各管什么

| 层 | 组件 | 生命周期 | 解决什么问题 |
|---|---|---|---|
| **短期** | `Memory`（`InMemoryMemory` / `AutoContextMemory`） | 当前进程/会话 | 多轮对话的上下文 |
| **持久化** | `Session`（JSON / Redis / MySQL） | 跨重启 | 会话状态恢复 |
| **长期** | `LongTermMemory`（百炼 / Mem0 / ReMe） | 跨会话 | 用户级事实（偏好、画像） |

```mermaid
flowchart LR
    U["用户消息"] --> M["Memory 短期<br/>InMemoryMemory / AutoContextMemory"]
    M -->|"saveSession"| S["Session 持久化<br/>JSON / Redis / MySQL"]
    S -->|"loadIfExists 恢复"| M
    M -->|"record（每轮或按需）"| L["LongTermMemory 长期<br/>百炼 / Mem0 / ReMe"]
    L -->|"retrieve → 注入"| M
```

### 3.2 Memory 与 Session 为什么要分开（很值得学）

ASJ 的 Agent **状态远不止「消息列表」**，而且对持久化**时机**有严格控制需求：

**① 状态不只是消息**——一个 ReActAgent 的完整状态包含 5 块：
- **Memory**（消息历史）
- **Toolkit**（当前激活的工具组 activeGroups）
- **PlanNotebook**（多步计划的执行进度）
- **StatefulTools**（有状态工具的自身状态）
- **Agent 元数据**（sysPrompt 可能被动态修改）

> Spring AI Alibaba 的 ChatMemory 面向简单「一问一答」，状态 ≈ 消息列表，把持久化做进 Memory 是自然的。
> AgentScope 用 **Session 作为独立抽象层**，统一解决「**所有有状态组件的持久化**」。

**② 持久化时机要开发者控制**——
- 一次 `call()` 里 `addMessage()` 可能被调十几次（每步推理、每个工具结果、流式 chunk）
- 如果每次 `addMessage` 都写：**同步写**→拖慢响应；**异步写**→中间状态不一致；**缓冲写**→职责不纯

> **AgentScope 让开发者选 commit point**，类似数据库事务——你不会希望每条 SQL 自动 commit，而是业务逻辑完成后显式提交。
> 框架也提供了部分自动化：`GracefulShutdown` 自动保存。

**③ `StatePersistence` 精细控制**：默认 `all()`；可以只 `memoryOnly()`、`none()`，或 builder 逐项开（`memoryManaged` / `toolkitManaged` / `planNotebookManaged` / `statefulToolsManaged`）。

### 3.3 LongTermMemory 的三种工作模式

```java
public enum LongTermMemoryMode {
    AGENT_CONTROL,    // Agent 自己决定何时记录/检索（注册为工具）
    STATIC_CONTROL,   // 框架自动管理（每轮自动检索+记录）
    BOTH              // 两者结合（推荐）
}
```

| 模式 | 触发方 | 机制 |
|---|---|---|
| **AGENT_CONTROL** | LLM 主动 | 注册两个工具：`recordToMemory(thinking, content)` / `retrieveFromMemory(keywords)`——适合「只在用户说记住时才存」 |
| **STATIC_CONTROL** | 框架自动 | `StaticLongTermMemoryHook`：`PreCallEvent` 检索+注入（`<long_term_memory>` 标签，name=`long_term_memory` 的 USER 消息）；`PostCallEvent` 把 Memory 里所有消息 `record()`；支持 `asyncRecord`（专用 boundedElastic、1 worker、队列 3） |
| **BOTH** | 两者 | 自动后台记录全量 + Agent 按需召回（推荐） |

**三种实现**：`BailianLongTermMemory`（百炼记忆库，带 topK/minScore/rerank/judge/rewrite 参数）、`Mem0LongTermMemory`（对接 Mem0，userId 隔离）、`ReMeLongTermMemory`（AgentScope 团队自己的长期记忆框架，对标 Mem0）。

### 3.4 AutoContextMemory：六级渐进式压缩

**问题**：长对话 / 多轮 ReAct 工具调用 → token 爆炸、上下文溢出。
**传统做法**只能「截断」或「全量摘要」；**AutoContextMemory** 按场景决定「压什么、怎么压」。

**触发**：消息数 ≥ `msgThreshold`（默认 100）**或** token ≥ `maxToken × tokenRatio`（默认 0.75）。任一满足即触发。

**设计哲学**：**先压「代价低、收益高」的，再压「代价高、收益不确定」的**。两个维度：
- **是否调 LLM**（贵）
- **是否影响当前轮**（最近的对话最敏感）

**六级策略（按代价从低到高，试到一个生效就停）**：

| 级 | 策略 | 内容 | 调 LLM？ |
|---|---|---|---|
| 1 | 历史工具调用压缩 | 找连续工具消息段（token ≥ 5000 才压）→ 卸载原文 + LLM 摘要 → 替换成 1 条摘要+UUID | ✅ |
| 2/3 | 大消息卸载 | 倒序找大消息 → 卸载原文 + 预览+UUID 标签（**零 LLM**）；策略 2 多「最近 50 条保护」 | ❌ |
| 4 | 历史轮次摘要 | 找 `(user, assistant)` 对 → 倒序处理 → 卸载 + LLM 摘要，整轮压成一句 | ✅ |
| 5 | 当前轮大消息 | 倒序找当前轮大消息 → 卸载 + LLM 摘要，**保留 ToolUse/ToolResult 结构**，只替换文本块 | ✅ |
| 6 | 当前轮整体（兜底） | 整个当前轮按 **`currentRoundCompressionRatio`（默认 0.3）** 压缩 | ✅ |

**最关键的设计：压缩不是永久丢失，是可逆的**——

> 所有被压缩/卸载的内容都通过 **UUID** 存在 `offloadContext`，可以调 `ContextOffloadTool` 按 uuid 拉回来。
> 压缩不是「永久丢失」，而是「**懒加载**」：Agent 看到 `<context_offload uuid="xxx"/>` 知道原文被搬走了，需要时 `context_offload(uuid="xxx")` 取回。

> 对比传统「截断」：截断是**单向、丢信息**的；卸载是**双向、保留信息**的。代价是存储与工具调用，收益是**永远可以回到任意压缩点查原文**。
>
> **一句话总结**：先压结构性强的（工具序列），再压结构性弱的（自由文本）；先压历史不调 LLM，再压历史调 LLM，最后压当前调 LLM；**所有压缩都可逆，所有结构都保留，所有边界都谨慎**。

**用法**：`AutoContextMemory` 也是 `Memory` 实现类，配 `AutoContextConfig`（tokenRatio、lastKeep），**并必须加 `AutoContextHook`**（`PreReasoning` 前调 `compressIfNeeded()`）。

---

## 四、上下文之外：执行控制 + Hook

### 4.1 流式输出：Flux + 事件类型

- `agent.stream(Msg, StreamOptions)` → `Flux<Event>`
- **事件类型**：`REASONING`（推理，含 tool_use）、`TOOL_RESULT`、`SUMMARY`（超 maxIters 强制总结时）、`AGENT_RESULT`（最终返回）、`HINT`（RAG/Memory/Planning 注入的辅助信息）、`ALL`
- **StreamOptions**：`incremental`（增量/累积）、`includeReasoningChunk`、`includeReasoningResult`
- 注意：`model` 要 `.stream(true)`；只输出文本时用 `.map(...getTextContent()).filter(...)`

### 4.2 结构化输出

- `agent.call(Msg, Class<T>)` → 返回含结构化数据的 Msg
- `msg.getStructuredData(Class<T>)` 提取对象
- **自动纠错**（`createStructuredOutputTool` 工具模式）：模型第一次没按格式输出，框架自动重试并引导模型调用指定工具

### 4.3 超时与重试：ExecutionConfig

| 配置项 | 模型调用默认 | 工具执行默认 |
|---|---|---|
| `timeout` | 5 分钟 | 5 分钟 |
| `maxAttempts` | 3（1 次 + 2 次重试） | 1（不重试） |
| `initialBackoff` | 2 秒 | — |
| `maxBackoff` | 30 秒 | — |
| `backoffMultiplier` | 2.0（指数退避） | — |
| `retryOn` | 429 / 5xx / 超时 / 网络异常 | — |

- **不重试**：400（参数错误）、401/403（认证）、其他 4xx
- 模型用 `modelExecutionConfig`，工具用 `toolExecutionConfig`，分别配置
- 底层还有 `HttpTransportConfig`（connect/read/write 超时）

### 4.4 执行控制：三层机制

1. **迭代次数限制**：`maxIters`（默认 10）→ 超了自动进 Summary
2. **安全中断**：`agent.interrupt(msg)`；中断源 `USER / TOOL / SYSTEM`；中断后**保留完整上下文**并返回恢复消息
3. **优雅关机**：`GracefulShutdownConfig`（关机超时 + `PartialReasoningPolicy.SAVE/DISCARD`）——**不会粗暴截断正在进行的推理或工具调用**，等当前阶段完整结束后再中断；只有全局超时耗尽才强制中断。检查点：`PostReasoningEvent`、`PostActingEvent`、`PostSummaryEvent`

### 4.5 Hook：基石级机制

**定义**：
```java
public interface Hook {
    <T extends HookEvent> Mono<T> onEvent(T event);
    default int priority() { return 100; }
}
```

- `priority()` 数值越小越优先；官方建议分段：**0-50 系统级（鉴权/安全）、51-100 高优（验证/预处理）、101-500 业务逻辑、501-1000 低优（日志/监控）**
- `HookEvent` 是 **sealed class**（`permits PreCallEvent, PostCallEvent, ReasoningEvent, ActingEvent, SummaryEvent, ErrorEvent`）——**刻意封闭的设计**，编译器可检查 switch 穷举性
- 所有事件共享 `Agent agent`——hook 随时能拿到当前 Agent

**关键事件与能力**（部分）：

| 事件 | 时机 | 可修改 |
|---|---|---|
| `PreCallEvent` | call 开始 | 改 input / system |
| `PreReasoningEvent` | 每轮推理前 | 改 input / generate options / 追加 system |
| `PostReasoningEvent` | 推理完 | `stopAgent()` / `gotoReasoning(msgs)` |
| `PreActingEvent` | 单个工具执行前 | 改 ToolUse / **`skipTool`** |
| `PostActingEvent` | 单个工具执行后 | 改结果 / `stopAgent()` |
| `ReasoningChunkEvent` / `ActingChunkEvent` / `SummaryChunkEvent` | 流式 | **不可改**（只读） |
| `ErrorEvent` | 出错 | 不可改 |

**两个关键能力**（HITL 的底座）：
- **`stopAgent()`**：调用后 Agent 立即返回当前消息、不执行工具 → **实现了 human-in-the-loop**
- **`gotoReasoning(msgs)`**：跳过 acting 直接回到下一轮 reasoning（典型用途：结构化输出 Hook 发现格式不对，塞一条 hint 让它重试；内部有 `ToolValidator` 校验 ToolResult 与 ToolUse 配对）

**Hook 调度**：
- `AgentBase`：负责 `PreCall / PostCall / Error` 的调度（`notifyPreCall` 依次 flatMap 每个 hook）
- `ReActAgent`：负责 `Reasoning / Acting / Summary` 的调度
- 支持动态添加/移除 hook；静态全局 hook：`addSystemHook` / `removeSystemHook`

**⭐ 重要提示**：**Hook 系统自 2.0.0 起已被 `@Deprecated(forRemoval = true)`，官方推荐迁到 `MiddlewareBase` 中间件系统**——但大量现有代码仍依赖它，理解其原理仍然必要。

---

## 五、给 Agent 加能力：工具 / MCP / RAG / Skill / Plan

### 5.1 工具集成：两种定义方式

**① 注解式**（最简单）：
```java
@Tool(name = "get_time", description = "获取当前时间")
public String getTime(@ToolParam(name = "zone", description = "时区") String zone) { ... }
```
- 返回值可以是 `String` / `Mono<String>` / `ToolResultBlock` / 任意可 JSON 序列化对象

**② 实现 `AgentTool` 接口**（更灵活）：
```java
public interface AgentTool {
    String getName();
    String getDescription();
    Map<String, Object> getParameters();   // JSON schema
    default Map<String, Object> getOutputSchema() { return null; }
    Mono<ToolResultBlock> callAsync(ToolCallParam param);
}
```
- 接口式让你**手动构造 schema**，可以做动态 schema；`getOutputSchema()` 主要用于 **MCP 工具**

**内置工具**：`ReadFileTool/WriteFileTool`、`ShellCommandTool`、`SubAgentTool`（把子 Agent 当 tool）、多模态工具、`McpTool`、**`SchemaOnlyTool`**（`callAsync` 直接抛 `ToolSuspendException`——让模型知道工具存在但不执行，**用来实现 HIL / 外部审批**）

**工具组（Tool Group）**：把工具按功能分组，**只有 active 状态对模型可见**（权限控制 / 场景切换 / 减少 LLM 可见工具数）。注册时 `.group("file_ops")`，运行时 `updateToolGroups` 激活/停用。

**ToolExecutionContext**：不想让模型决策的参数（当前用户信息、数据库连接、Session 上下文）走执行上下文注入。

### 5.2 MCP 接入

- ASJ 实现的是 **MCP Client** 端
- **`McpClientBuilder.create(name)`** 支持三种传输：**StdIO**（子进程 stdin/stdout）、**SSE**、**Streamable HTTP**（新版推荐）
- `buildAsync()` 内部：创建 transport → 建立连接 → `initialize` → `tools/list` → 包装成 `McpClientWrapper`
- **三个实现**：`McpAsyncClientWrapper`（推荐，响应式）、`McpSyncClientWrapper`（阻塞）、**`HigressMcpClientWrapper`**（对接 Higress AI 网关，鉴权/限流/路由/可观测下沉网关）
- 注册：`toolkit.registerMcpClient(mcpClient).block()` —— 遍历 `listTools` 的每个 tool 创建 `McpTool` 并注册，**和本地工具在 ToolRegistry 里一视同仁**

### 5.3 RAG：三个核心抽象 + 两种模式

**三个核心抽象**（整个 RAG 子系统由它们驱动）：
- **`Knowledge`** 接口只有两个方法：`addDocuments(List<Document>)` / `retrieve(query, RetrieveConfig)`
- **`Document`**：`id / metadata / embedding / score / vectorName`；**metadata 里装的是 ContentBlock（TextBlock/ImageBlock）** → 文本与图片共用一条 RAG 管线
- **`RetrieveConfig`**：`limit`（top-k 默认 5）、`scoreThreshold`（默认 0.5）、`vectorName`、`conversationHistory`

> 换底座只要换实现（`SimpleKnowledge` → `BailianKnowledge` / `DifyKnowledge`），Agent 代码不动。内置支持百炼、Dify、RAGFlow。

**两种 RAG 模式**（`RAGMode` 枚举）：

| 模式 | 触发方 | 注入位置 | 适合 |
|---|---|---|---|
| **GENERIC** | 框架（每次推理前自动） | `inputMessages` 末尾追加 user 消息（`GenericRAGHook`） | FAQ / 知识助手，每条都查 |
| **AGENTIC** | LLM 自己决策 | 作为 `retrieve_knowledge` 工具的结果回灌 | 多技能 Agent，RAG 是诸多工具之一 |
| **NONE** | — | — | 关掉 |

**GenericRAGHook 的一个细节**：检索失败 `onErrorResume` 返回原 event——**失败兜底，不打断主流程**。

### 5.4 Skill

**数据模型 `AgentSkill`**：`name` / `description`（决定 LLM 何时触发）/ `skillContent`（指令）/ `metadata` / `resources`（path→content）/ `source`

**六种创建方式**：直接构造、Builder、**从 Markdown 解析（推荐）**、从 ZIP 加载、Repository 模式（文件系统 / classpath / git / **MySQL** / **Nacos**）

**`SkillBox`（运行时管理中心）**：`registerSkill` / `getSkillPrompt()`（**生成全部技能的 XML 目录 prompt**）/ `registerSkillLoadTool()`（注入 `load_skill_through_path` 工具）/ `setSkillActive` / `deactivateAllSkills`（每次 call 开始重置）/ `syncToolGroupStates` / `uploadSkillFiles`

**注入方式**：`SkillHook` 在 `PreReasoningEvent` 阶段把 `skillBox.getSkillPrompt()` **合并进 system message**。

### 5.5 Plan-and-Execute：单 Agent 自驱模型

**两种范式对比**：
- **双 Agent（LangGraph）**：Planner 出 plan → Executor 执行 → 完不成回 Planner 重规划。优点职责清晰，缺点**状态在两个 Agent 之间穿梭、prompt 上下文冗长**
- **单 Agent 自驱（ASJ）**：同一个 ReActAgent 既能调规划工具又能调执行工具——**LLM 自己决定什么时候建计划、推进、改、收尾**

> ASJ 选后者，**代价是 prompt 工程要更精细，收益是统一了 ReAct 主循环**——没有特殊的 plan/execute 阶段，所有动作都还是 reasoning↔acting。

**一行开启**：`.enablePlan()`

**`PlanNotebook`**：`planToHint`（默认 `DefaultPlanToHint`）/ `storage`（默认内存，生产可换 DB）/ `maxSubtasks` / **`needUserConfirm`（默认 true：plan 创建后必须等用户说 go）** / `keyPrefix`（同 session 多 PlanNotebook 共存）

**10 个工具（4 组）**：生命周期（`create_plan` / `finish_plan` / `view_historical_plans` / `recover_historical_plan`）、结构修改（`update_plan_info` / `revise_current_plan`）、子任务执行（`update_subtask_state` / `finish_subtask` / `view_subtasks`）、状态查询（`get_subtask_count`）

**hint 的 5 种状态**（`DefaultPlanToHint`）：`NO_PLAN`（要不要建计划）→ `AT_THE_BEGINNING`（把第 0 个子任务置 IN_PROGRESS）→ `WHEN_A_SUBTASK_IN_PROGRESS`（推进 / 收尾 / 改 plan）→ `WHEN_NO_SUBTASK_IN_PROGRESS`（把下一个置 IN_PROGRESS）→ `AT_THE_END`（`finish_plan` 收尾）

> **关键**：hint 包在 `<system-hint>` 里、作为 USER 消息**临时追加到 inputMessages 末尾**——**不写回 memory**（每次 `prepareMessages()` 重建消息列表）。所以 LLM 每轮 reasoning 都能看到 plan 的当前进展。

### 5.6 Human-in-the-Loop（HITL）

**核心问题一句话**：怎么在全自动的 ReAct 循环里，**安全地插入一个「暂停—等用户—继续」的缝隙**。

**「安全」二字**：暂停后 memory 里可能留着**没填 result 的 ToolUseBlock**，下一次调用必须能恢复，**不能让模型看到悬空状态**。

**两种时机**：
- **敏感动作前确认**：Hook 监听 `PostReasoningEvent`，发现要调 `delete_file` / `send_email` → `e.stopAgent()` → Agent 返回带 **ToolUseBlock（未执行）** 的 Msg
- **关键动作后确认**：Hook 监听 `PostActingEvent`，工具已跑完但不满意 → 同样 `stopAgent()`

**应用层恢复**：
```java
Msg resp = agent.call(userMsg).block();
while (resp.hasContentBlocks(ToolUseBlock.class)) {
    showPendingToUser(resp);
    if (userClickYes()) resp = agent.call().block();           // 无参 → 继续跑 acting
    else                resp = agent.call(buildCancelMsg(resp)).block(); // 注入伪 result
}
```

**兜底策略 `PendingToolRecoveryHook`**（priority=10，最先跑）——解决「应用层忘了恢复怎么办」：
- 输入为空（用户在用 `agent.call()` 恢复）→ **不管**

- **输入里已有 ToolResult（应用层自己处理过）→ 不管**
- 否则 → **注入合成 error result**，避免崩溃

> **只在「用户没按规则恢复」时才兜底**——不越权干预正常的恢复流程。

---

## 六、一张总图：AgentScope 1.0 全景

```mermaid
flowchart TB
    subgraph REACT["ReActAgent 主循环"]
        C["call()"] --> R["reasoning"]
        R --> A["acting"]
        A --> R
        R -->|"完成/maxIters/HITL"| S["返回 / summarizing"]
    end

    subgraph CAP["可插拔能力（都走 toolkit + hook 同一入口）"]
        T["Toolkit 工具<br/>Tool Group · AgentTool · McpTool"]
        L["LongTermMemory<br/>百炼 / Mem0 / ReMe · 三种模式"]
        K["RAG<br/>Knowledge/Document/RetrieveConfig · GENERIC/AGENTIC"]
        SK["Skill · SkillBox"]
        P["PlanNotebook · 10 工具 + hint"]
    end

    subgraph MEM["记忆三层"]
        M["Memory 短期<br/>InMemoryMemory / AutoContextMemory"]
        SE["Session 持久化<br/>JSON/Redis/MySQL"]
        LT["LongTermMemory 长期"]
    end

    subgraph INFRA["横切能力"]
        H["Hook 事件链<br/>sealed HookEvent · priority"]
        EC["ExecutionConfig 超时重试"]
        IC["执行控制<br/>maxIters/interrupt/优雅关机"]
        ST["流式 Flux&lt;Event&gt; · 结构化输出"]
    end

    CAP --> REACT
    MEM --> REACT
    INFRA --> REACT
    REACT -->|"HITL stop"| U["用户确认 → agent.call() 续跑"]
```

---

## 七、还有什么没讲 / 值得继续挖

**已覆盖**（本文）：定位与对比、ReAct 主循环、记忆三层、上下文压缩、Hook、工具/MCP/RAG/Skill/Plan、HITL。

**值得继续挖的**：

| 主题 | 为什么值得挖 |
|---|---|
| **AgentScope 2.0** | 目录里有「AgentScope 2.0」入口；Hook 已被 `@Deprecated` → 换 `MiddlewareBase`；RAG 与长期记忆被标「rewritten on v2 architecture」——**架构大改，值得单独看** |
| **多智能体协作** | 14 篇里只有「SubAgentTool / 把子 Agent 当 tool」的线索；A2A、MsgHub、分布式角色编排这些**没展开** |
| **Middleware 系统（2.0）** | Hook → Middleware 是 2.0 的主线，是「代替 Hook 的新方案」 |
| **Tracer / 可观测** | 代码里出现 `TracerRegistry`，但系列没讲 |
| **Session 的 Redis/MySQL 实现** | 系列只演示了 `JsonSession`；分布式场景怎么做没讲 |

---

## 八、可借鉴到我们项目的设计

1. **Toolkit 深拷贝**——多个 Agent 共享一个 Toolkit 时**各自独立副本**，防止能力互相污染（我们在 `travel-agent` 里也有类似「能力隔离」的诉求）。
2. **「可逆的压缩」**——AutoContextMemory 的 `offload + UUID + 按需取回`，比「截断」高级太多，**是上下文管理的一个可复用范式**。
3. **Memory / Session 分离**——**状态 ≠ 消息列表**；把「commit point 交给开发者」的思路（类似事务）很值得借鉴。
4. **`<system-hint>` 临时注入、不写回 memory**——让「全局状态提示」在每轮可见但**不污染历史**。
5. **HookEvent 用 sealed**——事件家族封闭，**编译器能检查穷举性**，是 Java 21 的好用法。
6. **降级不打断主流程**——GenericRAGHook 检索失败 `onErrorResume` 返回原 event。

---

## 附：一句话记住每一篇

| 篇 | 一句话 |
|---|---|
| 初探 | 以 Agentic 为核心；和 Spring AI Alibaba 是两条路 |
| 流式/结构化/超时/控制 | Flux<Event> 事件流；ExecutionConfig 分开配模型与工具；三层执行控制 |
| 多轮与持久化 | Memory 管当前 / Session 管持久；**状态不止消息**，持久化时机交开发者定 |
| 长期记忆 | 三种模式（AGENT/STATIC/BOTH）；三种实现（百炼/Mem0/ReMe） |
| 智能上下文压缩 | 六级渐进式 + 可逆卸载（UUID 取回） |
| 三层记忆实战 | 短期 AutoContextMemory + 长期 LongTermMemory + Session 一起用 |
| Hook | sealed 事件链 + priority；**2.0 起 @Deprecated → Middleware** |
| ReAct 原理 | 四个分支 + 五种终止条件；summarizing 强制收尾 |
| 工具集成 | @Tool 注解 / AgentTool 接口；Tool Group；内置 SchemaOnlyTool |
| MCP | 客户端三种传输（StdIO/SSE/Streamable HTTP）；注册后与本地工具一视同仁 |
| RAG | Knowledge/Document/RetrieveConfig；GENERIC vs AGENTIC |
| Skill | AgentSkill + SkillBox；Hook 注入 system |
| HITL | stopAgent → 暂停 → 用户确认 → call() 续跑；PendingToolRecoveryHook 兜底 |
| Plan-and-Execute | 单 Agent 自驱；10 工具 + 5 种 hint；hint 临时注入不写回 memory |
