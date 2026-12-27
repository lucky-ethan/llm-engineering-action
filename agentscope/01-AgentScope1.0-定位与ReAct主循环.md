# 01 · AgentScope Java 1.0：定位、对比与 ReAct 主循环

> 系列第 1 篇。**定位它是什么、和 Spring AI Alibaba 的区别、以及整个框架的心脏 —— ReAct 主循环。**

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

## 这一篇记住 3 件事

1. **AgentScope 是「Agentic 核心」**——和 Spring AI Alibaba 的 Graph/Workflow 是两条路。
2. **ReAct 主循环回答 5 个问题**；`call()` 是统一契约，`doCall()` 四分支、五种终止、`summarizing()` 强制收尾。
3. **Toolkit 深拷贝 + 注册顺序有意为之**——保证多个 Agent / 多个扩展互不污染。

下一篇：`02-AgentScope1.0-记忆与上下文.md`（三层记忆 + 六级压缩）。
