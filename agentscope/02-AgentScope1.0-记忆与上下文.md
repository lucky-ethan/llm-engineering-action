# 02 · AgentScope Java 1.0：三层记忆与上下文压缩

> 系列第 2 篇。**Memory 短期 / Session 持久化 / LongTermMemory 长期** 三层，以及**六级渐进式上下文压缩**。
> 其中「Memory 与 Session 为什么要分开」「压缩可逆」两条设计最值得学。

---

## 一、三层各管什么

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

---

## 二、Memory 与 Session 为什么要分开（很值得学）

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

---

## 三、LongTermMemory 的三种工作模式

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

---

## 四、AutoContextMemory：六级渐进式压缩

**问题**：长对话 / 多轮 ReAct 工具调用 → token 爆炸、上下文溢出。
**传统做法**只能「截断」或「全量摘要」；**AutoContextMemory** 按场景决定「压什么、怎么压」。

**触发**：消息数 ≥ `msgThreshold`（默认 100）**或** token ≥ `maxToken × tokenRatio`（默认 0.75）。任一满足即触发。

**设计哲学**：**先压「代价低、收益高」的，再压「代价高、收益不确定」的**。两个维度：
- **是否调 LLM**（贵）
- **是否影响当前轮**（最近的对话最敏感）

### 六级策略（按代价从低到高，试到一个生效就停）

| 级 | 策略 | 内容 | 调 LLM？ |
|---|---|---|---|
| 1 | 历史工具调用压缩 | 找连续工具消息段（token ≥ 5000 才压）→ 卸载原文 + LLM 摘要 → 替换成 1 条摘要+UUID | ✅ |
| 2/3 | 大消息卸载 | 倒序找大消息 → 卸载原文 + 预览+UUID 标签（**零 LLM**）；策略 2 多「最近 50 条保护」 | ❌ |
| 4 | 历史轮次摘要 | 找 `(user, assistant)` 对 → 倒序处理 → 卸载 + LLM 摘要，整轮压成一句 | ✅ |
| 5 | 当前轮大消息 | 倒序找当前轮大消息 → 卸载 + LLM 摘要，**保留 ToolUse/ToolResult 结构**，只替换文本块 | ✅ |
| 6 | 当前轮整体（兜底） | 整个当前轮按 **`currentRoundCompressionRatio`（默认 0.3）** 压缩 | ✅ |

### 最关键的设计：压缩不是永久丢失，是可逆的

> 所有被压缩/卸载的内容都通过 **UUID** 存在 `offloadContext`，可以调 `ContextOffloadTool` 按 uuid 拉回来。
> 压缩不是「永久丢失」，而是「**懒加载**」：Agent 看到 `<context_offload uuid="xxx"/>` 知道原文被搬走了，需要时 `context_offload(uuid="xxx")` 取回。

> 对比传统「截断」：截断是**单向、丢信息**的；卸载是**双向、保留信息**的。代价是存储与工具调用，收益是**永远可以回到任意压缩点查原文**。
>
> **一句话总结**：先压结构性强的（工具序列），再压结构性弱的（自由文本）；先压历史不调 LLM，再压历史调 LLM，最后压当前调 LLM；**所有压缩都可逆，所有结构都保留，所有边界都谨慎**。

### 用法

`AutoContextMemory` 也是 `Memory` 实现类，配 `AutoContextConfig`（tokenRatio、lastKeep），**并必须加 `AutoContextHook`**（`PreReasoning` 前调 `compressIfNeeded()`）。

---

## 这一篇记住 3 件事

1. **Memory 与 Session 分开**——状态不止消息列表（还有 Toolkit/PlanNotebook/StatefulTools/元数据）；**持久化时机交开发者定**（类似事务 commit）。
2. **LongTermMemory 三模式**：AGENT_CONTROL（工具）/ STATIC_CONTROL（Hook 自动）/ BOTH。
3. **六级压缩 + 可逆卸载**（UUID 取回）——「截断是丢信息，卸载是保留信息」。

下一篇：`03-AgentScope1.0-执行控制与Hook.md`（流式/结构化/超时/执行控制/Hook）。
