# 05 · AgentScope Java 2.0：架构与核心机制

> 系列第 5 篇。**2.0 是一次大改**：把 1.0 里分散在 ReActAgent / Memory / Hook 上的东西，**统一成「Harness + Workspace + Middleware + File-based 状态」**。
> 这一篇讲 2.0 的骨架；下一篇 `06` 讲 2.0 的记忆/上下文/持久化；`07` 讲 2.0 的沙箱/多智能体/知识库；最后 `08` 做 1.0 ↔ 2.0 对照总结。

---

## 一、一句话看懂 2.0

> **1.0 是「ReActAgent 里塞满可插拔能力」；2.0 是「HarnessAgent 套一层中间件，状态落到文件系统」。**

```
HarnessAgent = ReActAgent + 一套按序套上的 Middleware + 一个 workspace 目录
```

- **HarnessAgent**：agent 的**工程化外壳**——把 ReAct 循环变成「可长期运行、可工程化部署」的 Agent，内部**持有一个 ReActAgent delegate**。
- **Workspace**：一个**纯文件目录**，放人设 / 记忆 / 技能 / 知识 / 子 Agent / 计划 / 会话。
- **Middleware**：**替代 1.0 的 Hook**，所有内置能力与用户能力都用它表达。
- **File-based 状态**：不需要数据库，`ls` 一下就能看到智能体的全部「灵魂」。

---

## 二、HarnessAgent：把 ReAct 循环工程化

### 2.1 它包装了什么

**HarnessAgent 内部持有一个 ReActAgent delegate**——所有 `call()` / `streamEvents()` / `observe()` 最终都会委托给它。Builder 上的模型、toolkit、maxIters、generateOptions 等配置都是**透传**到内部 `ReActAgent.Builder` 的。

> 可以理解为：**先配好一个 ReActAgent，再按顺序给它套上 sandbox / workspace / memory / compaction / subagent / skill / plan-mode 这些中间件，最后注册一批 harness 专属工具。**

**它叠加的能力（几大类）**：

| 能力 | 说明 |
|---|---|
| **工作区与上下文加载** | 自动读取 workspace 里的 `AGENTS.md`、`MEMORY.md`、`KNOWLEDGE.md`，注入 system prompt |
| **可插拔文件系统** | 本地 / 沙箱 / 远程 / 复合 |
| **上下文压缩** | `CompactionMiddleware`（摘要）+ `ToolResultEvictionMiddleware`（大结果卸载） |
| **长期记忆** | `MemoryFlushMiddleware`（flush 到 `memory/YYYY-MM-DD.md`）+ `MemoryMaintenanceMiddleware`（合并维护） |
| **子 Agent 编排** | `task` / `task_output` 工具，同步或后台运行 |
| **Skill 体系** | `AgentSkillRepository` 动态加载；`skill_manage` 让 agent 自己创建/修改 |
| **Plan Mode** | 只读设计阶段，`plan_enter` / `plan_write` / `plan_exit` |
| **MCP 与工具过滤** | 读 `workspace/tools.json` 注册 MCP server，做 allow/deny 过滤 |
| **持久化与多租户** | 基于 `AgentStateStore` 按 `(userId, sessionId)` 隔离，同一 session 调用自动串行 |

### 2.2 一行生效的 Workspace Demo

```java
HarnessAgent agent = HarnessAgent.builder()
        .name("quickstart-agent")
        .sysPrompt("You are a helpful assistant.")
        .model(model)
        .workspace(workspace)   // 一行配置，workspace 就生效了
        .build();

Msg reply = agent.call(new UserMessage("你好，我饿了"),
        RuntimeContext.builder().userId("alice").sessionId("s1").build()).block();
```

> 如果同时存在 `sysPrompt` 和 `AGENTS.md`，**AGENTS.md 的内容会作为 `<agents_context>` 注入 system prompt 的 `<loaded_context>` 块中，优先级高于 sysPrompt 中的人设描述**。

**不指定 workspace 的默认路径**：`${cwd}/.agentscope/workspace`。

---

## 三、Workspace：目录即配置，文件即状态

### 3.1 它解决什么问题

1.x 时代，智能体的**人设、记忆、技能、知识散落在代码各处**：人设写在 sysPrompt 字符串里，知识靠 RAG 管线注入，技能靠 `@Tool` 硬编码。三个问题：

- **改人设要改代码**：哪怕只改一句 prompt，也要重新编译部署
- **无法进化**：智能体学到的经验、积累的偏好没有统一的持久化位置
- **多租户困难**：不同用户共享同一份配置，无法做个性化覆盖

2.0 的 Workspace **用一个纯文件目录解决以上所有问题**：

| 需求 | Workspace 方案 |
|---|---|
| 定义智能体是谁 | `AGENTS.md`（人设）、`KNOWLEDGE.md`（领域知识） |
| 运行时积累记忆 | `MEMORY.md`（长期记忆）+ `memory/YYYY-MM-DD.md`（每日日志） |
| 可加载技能 | `skills/<name>/SKILL.md` |
| 子智能体定义 | `subagents/<id>.md` |
| 工具白名单 | `tools.json` |
| 计划文件 | `plans/PLAN.md` |
| 会话日志 | `agents/<agentId>/sessions/` |

> **核心设计哲学：目录即配置，文件即状态。** 不需要数据库、不需要注册中心，`ls` 一下就能看到智能体的全部「灵魂」。

### 3.2 工作区完整目录

```
my-workspace/
├── AGENTS.md              # 智能体人设（必须）
├── MEMORY.md              # 长期记忆（可选，运行时自动维护）
├── tools.json             # 工具白名单（可选）
│
├── memory/                # 每日记忆日志
│   ├── 2026-09-16.md
│   └── 2026-09-17.md
│
├── knowledge/             # 领域知识
│   ├── KNOWLEDGE.md       # 知识索引
│   └── api-conventions.md # 具体知识文件
│
├── skills/                # 可加载技能
│   ├── code-review/
│   │   ├── SKILL.md
│   │   └── examples/
│   └── _drafts/           # 自学习草稿
│
├── subagents/             # 子智能体定义
│   └── researcher.md
│
├── plans/                 # 计划文件
│   └── PLAN.md
│
├── agents/                # 运行时数据（按 agentId 隔离）
│   └── quickstart-agent/
│       ├── sessions/
│       └── tasks/
│
├── PREFERENCES.md         # 自定义上下文文件（名字随意）
└── .archive/              # 归档（技能删除时移到这里）
```

### 3.3 几个关键文件的细节

**`AGENTS.md`（唯一必须的文件）**——每次 `call()` 时由 `WorkspaceContextMiddleware` 读取、注入 system prompt。

**`MEMORY.md`（长期记忆）**——智能体自己在对话中通过工具写入，**不需要人工维护**。

**`knowledge/`**——`KNOWLEDGE.md` 是**知识索引**，同目录下其他 `.md` 是具体知识文档。注入方式：**`KNOWLEDGE.md` 全文直接注入 system prompt + 列出同目录文件名供模型按需读取**（模型用文件系统工具 read 具体文件）。

**`skills/`**——每个子目录是一个技能包（必须含 `SKILL.md`）。**不是启动时全部加载**，而是通过 `load_skill_through_path` 工具**按需加载**——只有模型判断需要时才读 `SKILL.md`。
> **删除是归档不是真删**：`moveSkill()` 把技能目录移到 `.archive/<name>-<timestamp>/`，保留历史。

---

## 四、Middleware：2.0 的核心扩展机制

### 4.1 为什么用 Middleware 替代 Hook

> **Middleware 在 Agent 生命周期的 5 个关键切点，以「洋葱式包裹」或「流水线变换」的方式，拦截、观察或改写 Agent 的行为**，不需要改 ReActAgent / HarnessAgent / ChatModel 的代码。

**1.0 的 Hook 只是「点式回调」**——在某个时刻被喊一声，**拿不到「下一层」**，无法观察流式事件，也无法优雅地做「包裹 / 变换 / 短路 / 回退」。
**Middleware 直接把 `Flux<AgentEvent>` 作为一等公民**，让 Agent 生命周期变成一条**可拦截的响应式管道**。

> **2.0 中 HarnessAgent 的沙箱管理、二层长期记忆、上下文压缩、工具结果外置、异步工具、@ 路径展开、消息 inbox、PlanMode、SubAgent 派发、OTel tracing……全部都是通过内置 Middleware 拼装出来的**——用户自定义的 middleware 与它们走的是**同一条通路**。

### 4.2 四类典型价值

| 类 | 例子 |
|---|---|
| **观测类** | OTel span 树；计时/token 计数/成本；事件流录制回放 |
| **改写类** | 动态 system prompt；消息注入（workspace 状态、待办、@ 文件展开）；模型/参数回退；工具白名单/参数改写 |
| **治理类** | 限速/并发/budget；HITL（工具全被拒时立即停机）；脱敏/审计 |
| **工程类** | 二层记忆 Flush/Consolidate；对话压缩；大结果外置；沙箱生命周期；子 Agent 调度 |

### 4.3 接口：5 个方法，两种风格

```java
public interface MiddlewareBase {
    // ── Onion 洋葱式（4 个，包裹执行，都有 next）──
    default Flux<AgentEvent> onAgent     (..., Function<AgentInput, Flux<AgentEvent>> next)
    default Flux<AgentEvent> onReasoning (..., Function<ReasoningInput, Flux<AgentEvent>> next)
    default Flux<AgentEvent> onActing    (..., Function<ActingInput, Flux<AgentEvent>> next)
    default Flux<AgentEvent> onModelCall (..., Function<ModelCallInput, Flux<AgentEvent>> next)

    // ── Transformer 变换式（1 个，串行接力，没有 next）──
    default Mono<String> onSystemPrompt(..., String currentPrompt)
}
```

| 位置 | 类型 | 说明 |
|---|---|---|
| `onAgent` | Onion | 包裹一次完整的 reply 流程 |
| `onReasoning` | Onion | 包裹一轮 ReAct 中的推理步骤 |
| `onActing` | Onion | 包裹一次工具调用的执行（**不含 external execution**） |
| `onModelCall` | Onion | 包裹一次底层 ChatModel API 调用，最贴近模型 |
| `onSystemPrompt` | Transformer | 每次组装 system prompt 时触发，**多个串行接力** |
| `onAgentStateReady` | Notification | 每次调用触发一次（2.0.4 新增） |

### 4.4 两种风格怎么选

```
Onion（洋葱）：mw1 前置 → mw2 前置 → core → mw2 后置 → mw1 后置
Transformer（流水线）：prompt → mw1 → mw2 → mw3 → final
```

- **Onion**：**拿到 `next`**——可以调 `next.apply(...)` 进内层，也可以**不调（短路）**、改输入、改输出、异常回退（`next.apply(in).onErrorResume(err -> next.apply(fallback))`）→ 适合**包裹一段执行**
- **Transformer**：只有「当前值 → 新值」，**没有 next**——不能短路、不能环绕、不能观察流 → 适合**把 prompt 字符串多次改写**

**何时用哪个**：整次 reply 打点 → `onAgent`；每轮注入 → `onReasoning`；改 system prompt → `onSystemPrompt`；限速/重试/回退 → `onModelCall`；观察/拦截工具 → `onActing`。

### 4.5 内置 Middleware（节选）

| 内置 Middleware | Hook | 作用 | 开关 |
|---|---|---|---|
| `SandboxLifecycleMiddleware` | onAgent | 沙箱申请/释放/快照 | 有沙箱配置时自动 |
| `AgentTraceMiddleware` | onAgent | 全链路 tracing | `.enableAgentTracingLog(true)` |
| `WorkspaceContextMiddleware` | onReasoning | workspace 状态注入 | `.disableWorkspaceContext()` |
| `AtPathExpansionMiddleware` | onReasoning | 展开 `@/path/to/file` | `.disableAtPathExpansion()` |
| `MemoryFlushMiddleware` | onReasoning | 记忆 Layer1：daily ledger append | `.disableMemoryHooks()` |
| `MemoryMaintenanceMiddleware` | onReasoning | 记忆 Layer2：MEMORY.md 合并 | `.disableMemoryHooks()` |
| `CompactionMiddleware` | onReasoning | 对话压缩 | `.disableCompaction()` |
| `ToolResultEvictionMiddleware` | onReasoning | 大工具结果外置 | `.disableToolResultEviction()` |
| `InboxMiddleware` | onReasoning | 从 MessageBus 拉待投递消息 | 有 messageBus 时自动 |
| `SubagentsMiddleware` | onActing | 子 agent 注册/派发 | `.disableSubagents()` |
| `AsyncToolMiddleware` | onActing | 异步工具执行 | 有 asyncToolTimeout 时自动 |
| `PlanModeMiddleware` | onAgent | PlanMode 生命周期 | `.planMode(true)` |
| `Skill*Middleware` | onReasoning/onSystemPrompt | Skill 匹配、注入、统计 | 与 skill 配置相关 |
| `HarnessRuntimeMiddleware` | onAgent | 把 harness runtime 注入 ctx | 默认开 |

> 全部内置能力都用「中间件」表达——**可插拔、可关闭、可替换**。这是 2.0 最不同于 1.0 的地方。

### 4.6 装配入口

```java
ReActAgent.builder()
    .name("assistant")
    .middlewares(List.of(
        new OtelTracingMiddleware(),
        new TimingMiddleware(),
        new RateLimitMiddleware(Duration.ofMillis(200))))
    .build();
```

- `Builder.middleware(mw)` 追加单个；`Builder.middlewares(list)` 批量装配
- `HarnessAgent.Builder` 继承自 `ReActAgent.Builder`，同名方法可用
- **HarnessAgent 会先在 `build()` 内部装用户自定义 middleware，再追加自己的内置 middleware**

---

## 这一篇记住 4 件事

1. **2.0 = HarnessAgent（套中间件）+ Workspace（文件即状态）+ Middleware（替代 Hook）+ 文件化状态**。
2. **Workspace 把「人设/记忆/技能/知识/子 Agent/计划/会话」都变成文件**——「目录即配置，文件即状态」。
3. **Middleware 两风格**：Onion（有 next，可包裹/短路）vs Transformer（无 next，流水线串行）。**内置能力也是 middleware**。
4. **`AGENTS.md` 优先级高于 sysPrompt**（作为 `<agents_context>` 注入 `<loaded_context>`）。

下一篇：`06-AgentScope2.0-记忆与持久化.md`（AgentState / 两层长期记忆 / 压缩 / 多租户 / 分布式）。
