# 08 · AgentScope 1.0 → 2.0 对照总结

> 系列第 8 篇（收口）。**2.0 是一轮「大改」**：把 1.0 里分散在 `ReActAgent` / `Memory` / `Hook` 上的东西，统一成
> **HarnessAgent（套中间件）+ Workspace（文件即状态）+ Middleware（替代 Hook）+ 文件化持久化**。
> 这一篇用「一张对照表 + 一句核心变化」把两代讲清。

---

## 一、一句话看 2.0 改了什么

> **1.0 是「ReActAgent 里塞满可插拔能力」；2.0 是「HarnessAgent 套中间件，状态落文件系统」。**

```
1.0:  ReActAgent + Memory + Hook + SkillBox + Knowledge + PlanNotebook
2.0:  HarnessAgent（= ReActAgent + Middleware × N）+ Workspace（AGENTS.md / MEMORY.md / skills / knowledge / subagents / plans）
```

---

## 二、一张对照表（1.0 → 2.0）

| 维度 | **1.0** | **2.0** | 变化 |
|---|---|---|---|
| **入口 Agent** | `ReActAgent` | **`HarnessAgent`**（内部持有 ReActAgent delegate） | 多了一层工程化外壳 |
| **扩展机制** | **Hook**（点式回调，`sealed HookEvent`） | **Middleware**（洋葱式 + 变换式，`Flux<AgentEvent>` 一等公民） | **Hook 被 `@Deprecated(forRemoval)` 替代** |
| **上下文/记忆** | `Memory` 接口（`InMemoryMemory` / `AutoContextMemory`）+ `LongTermMemory`（百炼/Mem0/ReMe）+ `Session` | **AgentState** + 两层文件化长期记忆（MEMORY.md + memory/日） + Middleware 压缩 | **Memory 接口被废弃**；长期记忆**内置、文件化** |
| **长期记忆** | 外部能力（百炼 / Mem0 / ReMe） | **内置**：Flush → Consolidation → Compaction 三次 LLM | 不再依赖外部服务 |
| **上下文压缩** | `AutoContextMemory` 六级渐进（可逆卸载） | **Middleware**：`CompactionMiddleware` + `ToolResultEvictionMiddleware` + 溢出兜底 | 从「Memory 内部」搬到「Middleware」 |
| **Skill** | `SkillBox` + `SkillHook` | **`AgentSkillRepository` + `DynamicSkillMiddleware`**（`SkillBox` 被废弃） | 去掉了 SkillBox 这层桥 |
| **知识库 / RAG** | `.knowledge()` 三抽象（Knowledge/Document/RetrieveConfig）+ GENERIC/AGENTIC | **`.knowledge()` 被彻底废弃** | 改两种：workspace 的 `KNOWLEDGE.md` + **应用层 RAG** |
| **子 Agent** | `SubAgentTool`（Agent as Tool）+ 显式编排（`SequentialPipeline`、`FanoutPipeline`） | **LLM 自驱子 Agent**（`agent_spawn` 工具）；**显式编排被移除**；Agent as Tool 保留 | **编排从编译期挪到运行期** |
| **持久化 / 多租户** | `Memory` + `Session`（JSON/Redis/MySQL） | **`AgentState` + `AgentStateStore`**（按 `(userId, sessionId)` 槽位） | 用 AgentState 取代 Memory |
| **分布式** | Session 扩展 | **`StateStore` + `DistributedStore`**（9 组件一站式） | 新增分布式配套 |
| **执行环境** | 无 Filesystem 抽象 | **`AbstractFilesystem`**：本地 / 沙箱 / 远程三形态 | 环境抽象化 |
| **沙箱** | 无 | **Sandbox**（Docker/K8s/Daytona/E2B/AgentRun + 5 种快照策略） | 新增 |
| **人设/配置** | sysPrompt 字符串、代码里 | **`AGENTS.md` / `tools.json` / `skills/` / `subagents/*.md`** | **目录即配置，文件即状态** |
| **可观测** | `TracerRegistry` | **`OtelTracingMiddleware` / `AgentTraceMiddleware`** | OTel 一等公民 |
| **Plan** | `PlanNotebook`（10 工具 + hint） | **Plan Mode**（`plan_enter/plan_write/plan_exit`，只读阶段） | 形态变了 |

---

## 三、几个「为什么这样改」

### 3.1 Hook → Middleware：点式回调 → 可拦截的响应式管道

| | 1.0 Hook | 2.0 Middleware |
|---|---|---|
| 形态 | **点式回调**（某个时刻被喊一声） | **洋葱式包裹**（拿到 `next`） |
| 能力 | 改输入 / 改输出 / stop | **可短路、可回退、可包裹流式** |
| 流式事件 | 拿不到 | **`Flux<AgentEvent>` 一等公民** |
| 自带能力 | 各自零散 | **内置能力全部就是 middleware** |

> **2.0 的内置能力（沙箱、二层记忆、压缩、子 Agent、PlanMode、OTel）全都通过内置 Middleware 拼装**——用户自定义的走**同一条通路**。

### 3.2 Memory → AgentState + 文件化：状态不止消息，且要能落文件

- 1.0 的 `Memory` 只管**消息列表**；2.0 的 `AgentState` 把**对话、权限、工具组、任务、计划** 5 类状态全收进一个可恢复快照
- 1.0 的长期记忆靠**外部服务**（百炼/Mem0）；2.0 **内置**成**两层文件**（精炼 MEMORY.md + 日志 memory/日）并**自动维护**
- **「改人设要改代码」的问题**→ 2.0 用 `AGENTS.md` 解决（文件即配置）

### 3.3 显式编排 → LLM 自驱：编排从编译期挪到运行期

- 1.0 的 `SequentialPipeline` / `FanoutPipeline` **要求开发者预知所有协作模式并写死在代码里**
- 2.0：**注册一批能力各异的子 Agent 类型 + 一套 spawn 工具，让模型在运行时自主编排**——「该拆成几步、拆给谁，只有看到任务才知道」

### 3.4 RAG → 应用层：框架做推理循环，检索是业务逻辑

> **2.0 对 RAG 的立场：框架把「推理-行动循环、工具、权限、持久化」做到极致，而「检索」作为应用业务逻辑的一部分由应用层自行组合。**
>
> 作者对 2.0 的吐槽：「**我认为大可不必这么极端……现在的 RAG 能力是真的渣。**」

---

## 四、对 1.0 用户意味着什么（迁移要点）

| 1.0 的写法 | 2.0 换什么 |
|---|---|
| `ReActAgent.builder()` | **`HarnessAgent.builder()`**（先配 workspace + model，就默认带记忆） |
| `.memory(...)` / `.longTermMemory(...)` | 不用配了——**配了 workspace 就默认启用两层长期记忆** |
| `.hook(...)` / `Hook` 接口 | **`MiddlewareBase`** |
| `.skillBox(...)` | **`.skillRepository(...)`**（`SkillBox` 被 `@Deprecated`） |
| `.knowledge(...)` | **`.knowledge()` 已废弃** → workspace `knowledge/KNOWLEDGE.md` 或 应用层 RAG |
| `Session`（JsonSession 等） | **`AgentStateStore`**（`.stateStore(...)`）或 **`DistributedStore`**（`.distributedStore(...)`） |
| `SequentialPipeline` 等 | 移除 → **子 Agent 自驱**（`SubagentDeclaration` + `agent_spawn`） |
| 无 Filesystem 抽象 | **`.filesystem(...)`**（Local / Sandbox / Remote） |

> 迁移的「最小一步」：**先把 agent 的人设/记忆/技能/知识搬进一个 workspace 目录**——这是 2.0 一切的基础。

---

## 五、两张图：1.0 与 2.0 的骨架对比

```mermaid
flowchart LR
    subgraph V1["1.0 · ReActAgent 为主"]
        R1["ReActAgent"]
        R1 --> H1["Hook 事件链"]
        R1 --> M1["Memory 短期"]
        R1 --> S1["Session 持久化"]
        R1 --> L1["LongTermMemory<br/>百炼/Mem0/ReMe"]
        R1 --> K1["Knowledge / SkillBox / PlanNotebook"]
    end

    subgraph V2["2.0 · HarnessAgent + Workspace + Middleware"]
        R2["HarnessAgent"]
        R2 --> MW["Middleware 链<br/>onAgent/onReasoning/onActing/onModelCall/onSystemPrompt"]
        MW --> W2["Workspace 目录<br/>AGENTS.md · MEMORY.md · memory/ · skills/ · knowledge/ · subagents/"]
        MW --> ST2["AgentState + AgentStateStore<br/>（userId, sessionId）槽位"]
        MW --> FS2["AbstractFilesystem<br/>本地 / 沙箱 / 远程"]
    end
```

---

## 六、值得带走的设计（1.0 & 2.0 共通）

1. **「统一入口」**——所有能力都走 toolkit + hook/middleware 同一入口，主循环对扩展透明。
2. **「可逆的压缩」**——1.0 的 offload+UUID、2.0 的 flushBeforeCompact+offloadMessages 都是「把原文存起来而不是丢掉」。
3. **「状态 ≠ 消息列表」**——AgentState 把对话/权限/工具组/任务/计划一起快照。
4. **「持久化时机交开发者」**——commit point 思路（1.0），2.0 改成按 call 自动 + CAS。
5. **「目录即配置，文件即状态」**——2.0 把「改人设要改代码」变成了改一个 md 文件。
6. **「降级不打断主流程」**——检索失败、压缩失败都 onErrorResume 返回原 event。
7. **「编排从编译期挪到运行期」**——2.0 的子 Agent 自驱，是真把决策权交给模型。

---

## 七、一句话总结

> **1.0 教会你「一个 Agent 由哪些零件组成」；2.0 则把这些零件**收进一个 Workspace 目录 + 一条 Middleware 链**——
> 从「拼零件」走向「管文件 + 管中间件」。**

---

### 附：8 篇导航

| 篇 | 内容 |
|---|---|
| 00 | 全景与导航 |
| 01 | 1.0 · 定位与 ReAct 主循环 |
| 02 | 1.0 · 三层记忆与上下文压缩 |
| 03 | 1.0 · 执行控制与 Hook |
| 04 | 1.0 · 工具 / MCP / RAG / Skill / Plan / HITL |
| 05 | 2.0 · 架构与核心机制（HarnessAgent / Workspace / Middleware） |
| 06 | 2.0 · 记忆、上下文与持久化 |
| 07 | 2.0 · 沙箱 / 多智能体 / 知识库 / Filesystem |
| 08 | 1.0 → 2.0 对照总结（本篇） |
