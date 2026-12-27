# 03 · AgentScope Java 1.0：执行控制与 Hook

> 系列第 3 篇。**流式输出、结构化输出、超时与重试、执行控制（maxIters/中断/优雅关机）、Hook 事件链**。
> Hook 是 ASJ 的「基石」——HITL、结构化输出纠错、上下文压缩、Plan、Skill 注入……很多能力都建立在它上面。

---

## 一、流式输出：Flux + 事件类型

- `agent.stream(Msg, StreamOptions)` → `Flux<Event>`
- **事件类型**：`REASONING`（推理，含 tool_use）、`TOOL_RESULT`、`SUMMARY`（超 maxIters 强制总结时）、`AGENT_RESULT`（最终返回）、`HINT`（RAG/Memory/Planning 注入的辅助信息）、`ALL`
- **StreamOptions**：`incremental`（增量/累积）、`includeReasoningChunk`、`includeReasoningResult`
- 注意：`model` 要 `.stream(true)`；只输出文本时用 `.map(...getTextContent()).filter(...)`

---

## 二、结构化输出

- `agent.call(Msg, Class<T>)` → 返回含结构化数据的 Msg
- `msg.getStructuredData(Class<T>)` 提取对象
- **自动纠错**（`createStructuredOutputTool` 工具模式）：模型第一次没按格式输出，框架自动重试并引导模型调用指定工具

---

## 三、超时与重试：ExecutionConfig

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

---

## 四、执行控制：三层机制

1. **迭代次数限制**：`maxIters`（默认 10）→ 超了自动进 Summary
2. **安全中断**：`agent.interrupt(msg)`；中断源 `USER / TOOL / SYSTEM`；中断后**保留完整上下文**并返回恢复消息
3. **优雅关机**：`GracefulShutdownConfig`（关机超时 + `PartialReasoningPolicy.SAVE/DISCARD`）——**不会粗暴截断正在进行的推理或工具调用**，等当前阶段完整结束后再中断；只有全局超时耗尽才强制中断。检查点：`PostReasoningEvent`、`PostActingEvent`、`PostSummaryEvent`

---

## 五、Hook：基石级机制

### 5.1 定义

```java
public interface Hook {
    <T extends HookEvent> Mono<T> onEvent(T event);
    default int priority() { return 100; }
}
```

- `priority()` 数值越小越优先；官方建议分段：**0-50 系统级（鉴权/安全）、51-100 高优（验证/预处理）、101-500 业务逻辑、501-1000 低优（日志/监控）**
- `HookEvent` 是 **sealed class**（`permits PreCallEvent, PostCallEvent, ReasoningEvent, ActingEvent, SummaryEvent, ErrorEvent`）——**刻意封闭的设计**，编译器可检查 switch 穷举性
- 所有事件共享 `Agent agent`——hook 随时能拿到当前 Agent

### 5.2 关键事件与能力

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

### 5.3 调度

- `AgentBase`：负责 `PreCall / PostCall / Error` 的调度（`notifyPreCall` 依次 flatMap 每个 hook）
- `ReActAgent`：负责 `Reasoning / Acting / Summary` 的调度
- 支持动态添加/移除 hook；静态全局 hook：`addSystemHook` / `removeSystemHook`

> **⭐ 重要提示**：**Hook 系统自 2.0.0 起已被 `@Deprecated(forRemoval = true)`，官方推荐迁到 `MiddlewareBase` 中间件系统**——但大量现有代码仍依赖它，理解其原理仍然必要。

---

## 这一篇记住 3 件事

1. **流式 = Flux<Event>**，6 种事件类型；`model.stream(true)` 才能流式。
2. **超时重试分模型/工具两套配置**（模型默认重试 3 次、工具不重试）。
3. **Hook 是基石**：`sealed HookEvent` + priority 分段 + `stopAgent()`/`gotoReasoning()`；**2.0 起弃用 → Middleware**。

下一篇：`04-AgentScope1.0-工具链路.md`（工具集成 / MCP / RAG / Skill / Plan / HITL）。
