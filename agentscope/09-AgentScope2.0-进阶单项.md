# 09 · AgentScope Java 2.0：进阶单项（源码级确认）

> 系列第 9 篇。05~07 里只在「内置中间件表」出现、没有展开的几项，这次**拉了 `agentscope-ai/agentscope-java` 源码逐类确认**。
> 覆盖：**`@` 路径展开 · Inbox/MessageBus · AsyncTool · Plan Mode · Skill Curator · DistributedStore 9 组件**。
>
> 标注约定：**[原文]** = 2.0 的 14 篇文档里写的；**[源码]** = 我读了 `agentscope-java` 对应类确认的；**[推断]** = 仍未证实。

---

## 一、`@` 路径展开（AtPathExpansionMiddleware）

**[源码]** `agentscope-harness/.../middleware/AtPathExpansionMiddleware.java`（11.3KB，一个独立的中间件类）

### 1.1 它到底干什么

> 类注释原话：**Expands `@path` references in user messages by reading the referenced files through the active `AbstractFilesystem` and appending an `<attached_file>` block at the end of the message. Mirrors the Claude Code CLI's `@file` input syntax.**
>
> （读用户消息里的 `@path` → 用当前 Filesystem 读文件 → 在消息**末尾**追加一个 `<attached_file>` 块。**明说对标 Claude Code 的 `@file` 语法**。）

**所以**：上一版我说「展开后原子文本被替换」——**不准确**。**原文保留，内容追加在消息后面**。
一个细节：**追加成新的 ContentBlock，而不是替换 content**——注释说「**原始消息里的图片等非文本块必须存活**」。

### 1.2 触发语法（源码就是这个正则）

```java
private static final Pattern AT_PATH = Pattern.compile(
    "(?<![A-Za-z0-9_])"
    + "@(?<path>[A-Za-z]:[\\\\/][\\w\\\\./\\-~]*"   // Windows 盘符：@C:\...
    + "|[~./][\\w./\\-~]*"                       // 相对/家目录：@./x @~/x @/x
    + "|/[\\w./\\-~]+"                         // 绝对：@/abs/path
    + "|[\\w\\-]+[/.][\\w./\\-~]*)");           // 相对带斜杠或点：@rel/foo
```

**三种合法形态**：
- 绝对：`@/abs/path`
- 相对：`@./rel` 或 `@rel/foo`
- 家目录：`@~/file`
- （外加 Windows 盘符 `@C:\...`）

**关键的设计约束**——**「裸 `@word` 不算」，必须带路径指示符**（斜杠、点、波浪线）：
> 注释原文：**A bare `@word` with no path-like character (slash, dot, tilde) is ignored to avoid swallowing handles such as `@alice`.**

> 就是「`@alice`」这种**人名/handle 不会被当成文件路径**。

**边界处理**：尾部标点（`. , ; : ! ?` 与 中文标点）会被排除在捕获路径外——**句子边界不会跑进路径里**。

### 1.3 挂在 `onAgent`，不是 `onReasoning`

**[源码]**
```java
@Override
public Set<ExtensionPoint> activePoints() {
    return EnumSet.of(ExtensionPoint.ON_AGENT);
}
```
> 上一版我推断「挂在 onReasoning 每轮看最新内容」——**错了**。源码是 **`ON_AGENT`**（整次 reply 的入口）。

**这意味着**：`@` 展开**只在调用开始时展开一次**（不是每轮都重读）。文件若在会话中途被工具改了，这个展开不会自动更新——**要重读得靠文件工具或下一轮**。

### 1.4 三个「按文件系统类型分流」的行为

**[源码] 类注释写的 dispatch（按 fs 类型）**：

| 文件系统 | 行为 |
|---|---|
| **Local**（`OverlayFilesystem` 包 `LocalFilesystemWithShell`） | 尝试 `fs.read`；成功 → 挂附件；失败（**典型是路径落在 `PathPolicy` 白名单外**）→ **保留 `@path` 文本不动** |
| **Sandbox**（`AbstractSandboxFilesystem`，未包 overlay） | 把引用当成**沙箱内路径**；**宿主路径上传不在本阶段范围** |
| **Remote**（`CompositeFilesystem`） | **直接禁用**——「agent 与用户不在一起，`@path` 没有有意义的解析」；引用**原样保留** |

> **[原文]** 未提这些，只在中间件表里有一行 —— **源码比文档细得多**。

### 1.5 各种硬限制（源码常量）

| 常量 | 值 | 含义 |
|---|---|---|
| `MAX_ATTACHED_LINES` | **1000** | 每个附件最多读 1000 行（**防止一个 `@log` 把上下文炸了**） |
| 总预算 | **64000 字符**（`remainingChars`） | 一次调用里所有展开内容的**总字符预算**，用完就停 |
| 截断提示 | `[Attachment preview truncated; read the original path for more.]` | 截断时明确告诉模型「去读原始路径」 |
| 预览 lead-in | `ATTACHMENT_LEAD_IN` | 追加块的抬头：「previews may be truncated - read the original path with file tools when complete content matters」 |
| 跳过二进制 | `if ("base64".equals(fs.read(...).encoding)) return null` | **base64（二进制）直接跳过**——注释：base64 进用户消息 rarely useful and just burns tokens |

**一个防注入的小细节**：`neutralizeCloseTag` —— **把内容里出现的 `</attached_file>` 改成 `<\/attached_file>`**。
> 注释：「so previews cannot forge block ends」（**防止文件内容伪造结束标签**）。

### 1.6 展开后的消息长什么样

```
Attached file previews follow; previews may be truncated - read the original path with file tools when complete content matters.

<attached_file path="/abs/path">
...文件内容...
</attached_file>
```

**放在消息末尾**（不是替换原文），**原文保留**。

```mermaid
flowchart LR
    U["USER: 帮我看看 @src/Foo.java"] --> M["onAgent · AtPathExpansionMiddleware"]
    M -->|"regex 匹配 3/4 种路径形态"| FS{"filesystem 类型?"}
    FS -->|"Local"| R["fs.read 限 1000 行"]
    FS -->|"Sandbox"| S["按沙箱内路径"]
    FS -->|"Remote(Composite)"| X["禁用 · 原样保留"]
    R --> A["末尾追加 <attached_file> 块<br/>（原文保留 + ContentBlock 追加）"]
```

---

## 二、Inbox / MessageBus：给 Agent 装「收件箱」

**[原文]** `InboxMiddleware` 挂在 **`onReasoning`**：从 MessageBus 拉待投递消息；有 messageBus 时自动。
**[源码]** `InboxMiddleware.java`（22KB）+ `MessageBus.java`（13.7KB）——**比文档厚得多**。

### 2.1 它到底干什么（类注释原话）

> Middleware that **drains the message bus inbox before each reasoning step** and injects the messages as **`HintBlock`s** into the agent's context.
>
> Producers（e.g. **`AsyncToolMiddleware`, team tools, schedulers**）push `HintBlock` payloads into the per-session inbox via `MessageBus#inboxPush`. This middleware **drains them at the start of each reasoning step**, appends them to the agent's context as **user-role notification messages**（also passed into the next reasoning step so they reach the immediately following model request）, and emits a **`HintBlockEvent`** for each so the **front-end event stream can render them in real time**.

**在我上一版说的基础上，补三点**：
1. 注入的是 **`HintBlock`**，并且**每个都发 `HintBlockEvent`**（**前端能实时看到**）
2. 追加的是 **user-role 的「通知消息」**——不是 system、不是 tool result
3. **生产者是一整组**：`AsyncToolMiddleware`、team tools、schedulers——**Inbox 是个共享通道**

### 2.2 默认参数（源码）

| 参数 | 默认 | 含义 |
|---|---|---|
| `maxDrainCount` | **100** | 一次最多拉 100 条 |
| `DEFAULT_STALE_TTL` | **10 分钟** | 过期的 hint（**stale**）会被丢弃 |

**`sessionId` 为空时直接 `next.apply(input)`**（不拉）。

### 2.3 MessageBus 的三种消费模式（源码注释）

> **Live message transport for coordinating work across sessions and processes.**

| 模式 | 语义 | 关键 |
|---|---|---|
| **Drain queue（Mode A）** | **at-most-once 投递** | **entry 被 claim 后才返回**；清理失败可能留在存储里（**不重投**） |
| **Replay log（Mode C）** | 多消费者、外部有界 | **每个 reader 有自己的 cursor**；entry 保留到被 trim / maxLen 截断 |
| **Transient broadcast（Mode D）** | fire-and-forget 的 pub/sub | **只有当前订阅者收到**；不留历史 |

**领域助手**：`inboxPush` / `inboxDrain` / `enqueueWakeup` —— 「把高层概念映射到这些原语，用了固定的 key 命名约定」。

**[源码] 实现类**：`WorkspaceMessageBus` —— **单进程、无外部依赖**（注释里就写了一个实现）。

### 2.4 「还有唤醒（wakeup）」—— 这是文档没提的机制

**[源码]** `MessageBus` 里有一组「后台完成」相关的 API：

```java
record BackgroundCompletion(userId, sessionId, agentId, executionId, payload, boolean wake)
default Mono<Void> backgroundCompletion(...)        // 发布终态结果
default Mono<List<BackgroundCompletion>> backgroundCompletions(...)   // 未确认的结果
default Mono<List<BackgroundCompletion>> backgroundWakeups(...)       // 唤醒候选（不消费）
default Mono<Boolean> hasBackgroundWakeup(userId, sessionId)          // 是否还有待唤醒
```

**`wake=true` 时**：`inboxPush` 之后**再 `enqueueWakeup(userId, sessionId, agentId)`**——
也就是说：**后台任务完成 → 结果进收件箱 + 排一个「叫醒」**。Agent 不需要轮询。

### 2.5 「清掉了是否算收到」—— 有一条严谨注释

**[源码]** 注释里提到：**at-most-once**：**drain 返回后如果调用方失败，entry 不会被重新投递**（「if a caller fails after the drain returns, they are not…」）。

> 也就是说：**这是「至多一次」语义**——拉走就没了。想要「至少一次」得自己处理（比如先 ack 再消费）。**这是工程上要留意的坑**。

```mermaid
flowchart LR
    P["生产者<br/>AsyncTool / team tools / schedulers"] -->|"MessageBus.inboxPush"| Q["每 session 的 inbox"]
    Q -->|"onReasoning 每轮前 inboxDrain（≤100）"| I["InboxMiddleware"]
    I -->|"user-role 通知消息 + HintBlockEvent（前端实时）"| C["Agent 上下文"]
    P -->|"wake=true 时 enqueueWakeup"| W["唤醒队列"]
```

---

## 三、AsyncTool：工具超时 → 转后台，不取消

**[原文]** `AsyncToolMiddleware` 挂 `onActing`：异步工具执行登记与超时。
**[源码]** `AsyncToolMiddleware.java`（16KB）——**类注释把整个流程写清楚了**：

> When the acting phase **exceeds the configured timeout**:
> 1. **The underlying tool execution continues in the background（never cancelled）**
> 2. **A placeholder `ToolResultBlock` is written to agent context** so the LLM can continue reasoning
> 3. When the background execution completes, **the real result is pushed to the session's inbox as a `HintBlock`** and **a wakeup is enqueued**
>
> The `InboxMiddleware` drains the inbox on the next reasoning step, making the real result available to the LLM.

**所以「超时后到底怎么处理」的答案**：**不中断、不取消** → 给一个占位结果 → **后台跑完 → 进 Inbox → 下一轮 reasoning 被拉出来**。

### 3.1 占位结果长这样（源码常量）

```
<system-reminder>Tool '<name>' is running in background (id=<executionId>) for over <N>s.
You will be notified automatically when it finishes, so DO NOT poll, query, or wait for the
result yourself. You have two options:
1. Continue with other independent tasks;
2. If nothing else to do, give a text reply without calling any tool.
</system-reminder>
```

> 这条占位**明确教模型**：「**别轮询、别等待**」，要么干别的、要么就回复文本。

### 3.2 子 Agent 的「同步超时晋升」是同一个模式

**[源码]** `AsyncToolMiddleware` 里有个 `SUBAGENT_RECEIPT` 正则：
```java
Pattern.compile("(?m)^status: (?:accepted|timeout_promoted)\\Rtask_id: \\S+$");
```
> 识别**子 Agent 的 receipt**（`status: accepted` / `timeout_promoted` + `task_id`）——**和 07 篇讲的「子 Agent 同步超时自动晋升后台」是同一套机制**。

### 3.3 总结：2.0 的「两档异步」

| 档 | 中间件 | 粒度 | 超时后 |
|---|---|---|---|
| 工具级 | `AsyncToolMiddleware`（onActing） | 一次工具调用 | 占位结果 + 后台继续（**不取消**） |
| 子 Agent 级 | 子 Agent spawn（`timeout_seconds`） | 一整个推理循环 | `timeout_promoted` + `task_id` |

> **两者都靠 Inbox 回传结果**——AsyncTool 的「完成 → inboxPush」和子 Agent 的「终态任务 → `<system-reminder>` 投递」是两条并行的路。

---

## 四、Plan Mode：只读设计阶段（源码级）

**[原文]** `PlanModeMiddleware` 挂 `onAgent`：PlanMode 只读设计阶段的生命周期 + `<system-reminder>` 注入。
**[源码]** `PlanModeMiddleware.java`（13KB）——**类注释说它到底怎么「只读」**：

> Enforces plan mode: while `AgentState.planModeContext.planActive` is `true`, **mutating tool calls are denied** so the agent can only read / investigate and draft a plan.
>
> **Enforcement is deterministic and happens in `onActing`**: each tool call is allowed **iff** it is **read-only** or one of the plan-control tools（`plan_enter` / `plan_write` / `plan_exit` / `todo_write`）；everything else gets a **synthetic `DENIED` tool result**（written to context and streamed as events）**without being executed**.

### 4.1 关键：它不复用 `PermissionMode.EXPLORE`

> **This intentionally does NOT reuse `PermissionMode.EXPLORE`**：that mode is **snapshotted immutably** by the `PermissionEngine` at construction and **cannot be toggled at runtime**, whereas **plan mode must switch dynamically**.

> **这是「为什么单独做一个 PlanMode，而不是复用现成的 EXPLORE 只读权限」的答案**：EXPLORE 是**构造期定的、不可运行时切换**；plan mode 要能在运行中开/关。

### 4.2 `ALWAYS_ALLOWED` 白名单（源码）

```
plan_enter, plan_write, plan_exit, todo_write,
agent_spawn, agent_send, agent_list, task_output, task_list
```

> 除了 plan-control 工具，**子 Agent 相关的工具也被放行**（`agent_spawn` / `agent_send` / `agent_list` / `task_output` / `task_list`）——**plan 模式下可以派子 Agent 去调研**（读类操作）。

### 4.3 拒绝时给模型什么（源码 `DENY_MESSAGE`）

```
Blocked: you are in PLAN mode (read-only). You may investigate and run read-only tools,
record your plan with plan_write, and call plan_exit when ready to execute.
Do not modify files or run mutating commands until the plan is approved.
```

> 注意：**denied 不是报错**，而是一个**合成的工具结果**（写进 context、也流式发出）——**让模型知道被拒、能调整**。

### 4.4 它还给模型发「模式 banner」

- **`PLAN_BANNER_TEMPLATE`**（`planActive` 时）：告诉模型「你在 PLAN mode，只读；用 `plan_write` 记计划，用 `plan_exit` 请求批准」
- **`BUILD_MODE_PLAN_HINT`**（退出 PLAN 后）：告诉模型「**现在回到 BUILD mode，只读限制解除**——去读那份 plan 并**一步一步执行，不要只产出了 plan 就停**」
- **`PLAN_EXTRA_TOOLS_HINT`**：额外的只读工具（如 shell 只允许 cat/ls/grep/git log 这类）会额外告知

> 这两段 banner 是**注入 system prompt**（`onSystemPrompt`）并在模式变更时（`onModelCall`）刷新。

### 4.5 源码里的 5 个 hook

- `onActing`：确定性强制（拒绝非只读调用）
- `onSystemPrompt`：收集模式指令
- `onModelCall`：**同一次 call 内模式变了就刷新**
- （`onAgent` / 其他）

---

## 五、Skill Curator：技能「策展」（源码级）

**[原文]** 只在 HarnessAgent 配置里出现 `.enableSkillCurator(SkillCuratorConfig.defaults())` 和 `SkillCuratorMiddleware`。
**[源码]** `SkillCuratorMiddleware.java` + `skill/curator/` 包（24 个类）——这是 2.0 里**「技能自己会进化」**的那一环。

### 5.1 Middleware 本身很小（只是个「调度器」）

> Schedules `SkillCurator` runs **after the main `call()` completes**. Gates on the curator's interval + `PeriodicGate`, and **runs on a single-thread daemon executor so the agent loop is never blocked**.

- 挂在 **`onAgent`**，`doOnComplete(this::maybeRunCurator)`
- **跑在单线程 daemon 的 `ScheduledExecutorService`**（线程名 `skill-curator-mw`）→ **不阻塞 agent**
- 门控：`curator.shouldRunNow(now)`（**interval + `PeriodicGate`**）
- 线程安全的 `shutdown` 标志 + `close()` 幂等

### 5.2 `SkillCurator` 干的活（类注释）

> Background skill maintenance orchestrator. **Mirrors hermes-agent's `agent/curator.py` lifecycle**:
> - **Pure-function `applyAutomaticTransitions`**：walk every agent-tracked skill, transition **`ACTIVE → STALE → ARCHIVED`** based on the latest activity timestamp from the sidecar. **Pinned + DRAFT skills are skipped**.
> - **LLM umbrella pass**：produces a markdown report of consolidation candidates；in **`DRY_RUN_ONLY` mode（default）** it does not call `skill_manage`, just writes the report. **Live consolidation (actually invoking `skill_manage`) is not implemented yet.**

**→ 「curate」在做什么**：**按技能使用活动时间做生命周期状态机 `ACTIVE → STALE → ARCHIVED`**，以及**跑一次 LLM 汇总报告**（**默认 dry-run，只写报告不真改**；**真合并还没实现**）。

### 5.3 四条「严格不变量」（源码）

- **只动 sidecar 里 `createdBy != null` 的条目**（**只碰 agent 自己创建的 skill**）
- **`Pinned` 技能跳过所有自动迁移**
- **从不删除——只归档**
- **`DRAFT` 状态归 promotion gate 管，不归 curator 管**

**落盘位置**：`skills/.curator_state.json`（状态）+ `skills/.curator_reports`（报告目录）

### 5.4 curator 包里的「一堆门」（这是真·复杂）

`skill/curator/` 共有 24 个类，除了主类还有一整组**过滤器 / 门 / 审计**：

| 类 | 名字读出来的意思 |
|---|---|
| `AllowListFilter` / `CanaryFilter` / `EnvironmentFilter` / `CompositeFilter` | 一组**过滤器**（什么技能可以进/该被看到） |
| `SkillVisibilityFilter` | 可见性过滤 |
| `SkillPromotionGate` / `LocalApprovalGate` / `NotifyAndWaitGate` / `RejectAllGate` | **晋升（promotion）的门**：批准/通知等待/全拒 |
| `SkillSecurityScanner` | **技能安全扫描** |
| `SkillAuditLog` | 审计日志 |
| `SkillCandidate` / `SkillPromoter` | 候选 / 晋升者 |
| `SkillUsageStore` / `SkillUsageRecord` / `BaseStoreSkillUsageBackend` / `FilesystemSkillUsageBackend` | **使用统计**（后端可换） |

> **所以「技能进化」不是一句话**：候选 → 过滤 → 安全扫描 → 晋升门（可能要人批准）→ 审计 → 使用统计 → curator 定期做状态迁移。
> 这和 `findings` 里 `skills/_drafts/`（自学习草稿区）对得上——**DRAFT 由 promotion gate 管**。

---

## 六、DistributedStore 的 9 个组件（再确认一遍）

**[原文]** 只列了 9 个组件方法名；**[源码]** 补充（`MessageBus` 的三种消费模式、`backgroundCompletion/wakeup`、`WorkspaceMessageBus` 单进程实现）。

| # | 组件方法 | 必填 | 作用 |
|---|---|---|---|
| 1 | `agentStateStore()` | 是 | 会话状态持久化（AgentState） |
| 2 | `baseStore()` | 是 | **工作区文件系统 KV**：`MEMORY.md` / `memory/` / `skills/` / `sessions/` 路由到共享存储（支撑 RemoteFilesystemSpec）；**还兼任 subagent 注册表、周期任务门、SkillUsageStore 后端** |
| 3 | `sandboxSnapshotSpec()` | 否 | Docker/K8s 沙箱工作区快照，**跨调用恢复** |
| 4 | `sandboxExecutionGuard()` | 否 | 多副本下**沙箱执行的分布式锁** |
| 5 | `messageBus()` | 否 | 收件箱消息投递 / 会话事件流（如 Redis Pub/Sub）；**三种消费模式：Drain / Replay / Broadcast** |
| 6 | `asyncToolRegistry()` | 否 | 异步工具执行追踪 |
| 7 | `taskRepository()` | 否 | 子 Agent 后台任务的分布式持久化 |
| 8 | `sessionTurnGate()` | 否 | 多副本下**每会话轮次串行化** |
| 9 | `teamClient()` | 否 | **AgentTeams** 协调 |

**用法要点（原文）**：配了 `distributedStore` 就**无需再单独配 `stateStore`**（内部自动取 `store.agentStateStore()`）；**显式 `stateStore` 优先**。

> **「9 个组件在回答多副本的 9 个问题」**（我自己的归纳）：
> 1 状态在哪 · 2 文件在哪 · 3 沙箱怎么恢复 · 4 谁抢沙箱 · 5 跨副本通知 · 6 异步工具谁在跑 · 7 后台任务 · 8 同一 session 排队 · 9 多 Agent 协调

---

## 七、把源码翻出来的「修正清单」

读源码后，我上一版有几处说法需要改：

| 上一版说法 | **源码事实** |
|---|---|
| `@` 路径展开挂在 `onReasoning`（每轮看最新） | **`onAgent`**（整次 reply 入口，**只在 call 开始时展开一次**） |
| 展开是「把 `@` 替换成内容」 | **原文保留 + 在消息末尾追加 `<attached_file>` 块**（追加新 ContentBlock，不替换） |
| 「只认 `@/路径`」 | 其实是 **3~4 种形态**（绝对 / 相对 / 家目录 / Windows 盘符），**但裸 `@word` 忽略**（防吞 handle） |
| （没提） | **限制**：每文件 ≤1000 行、总预算 64k 字符、二进制（base64）跳过、内容里 `</attached_file>` 会被转义 |
| Inbox「就是拉消息」 | 还**发 `HintBlockEvent` 给前端**、有 **10 分钟 stale TTL**、**maxDrain=100**、**at-most-once** 语义、有 **wakeup** 机制 |
| AsyncTool「大概类似子 Agent」 | **确实同一个模式**（正则还识别子 Agent 的 `status: accepted|timeout_promoted` + `task_id`）；**超时后不取消、给占位提示「别轮询」** |
| PlanMode「只读」 | **`onActing` 里确定性强制**；**刻意不复用 `PermissionMode.EXPLORE`**（那个构造期快照、不可切换）；还有 `BUILD_MODE_PLAN_HINT` 教模型「**去执行、别停在 plan**」 |
| SkillCurator「可能做草稿生成/淘汰」 | **是「技能生命周期维护」**：`ACTIVE → STALE → ARCHIVED` 状态机 + LLM 汇总报告（**默认 DRY_RUN，真合并尚未实现**）+ 4 条不变量（只碰 agent 创建的、Pinned 跳过、只归档不删、DRAFT 归 gate 管） |

---

## 八、仍需确认的点（源码里也还没看透）

- `AtPathExpansionMiddleware` 的 **`PathPolicy` 白名单**具体怎么配（在 `WorkspaceManager` / Filesystem 那边）
- **Inbox 的 `staleTtl` 过期后**到底怎么丢弃（只在构造参数里看到 10 分钟）
- `sessionTurnGate()` 的**串行化粒度**（整轮？按 userId/sessionId？）
- `WorkspaceMessageBus` 的**存储介质**（内存？文件？）
- `SkillPromoter` / `SkillPromotionGate` 的**晋升流程细节**

> 这些在 2.0 的 14 篇里都没有，**源码里也没在本篇覆盖**——真要看，得读 `agentscope-harness` 模块的其余类。

---

## 九、这一篇记住的 5 件事

1. **`@` 路径展开**：对标 Claude Code 的 `@file`，**原文保留 + 末尾追加 `<attached_file>`**；挂在 `onAgent`；**裸 `@word` 不增**；**每文件 1000 行 / 总 64k 字符 / 二进制跳过 / 转义 `</attached_file>`**。
2. **Inbox** = `onReasoning` 每轮 `inboxDrain`（≤100 条、10 分钟 TTL、**at-most-once**）；注入 user-role 通知 + **发 `HintBlockEvent` 给前端**；还带 **wakeup**（后台任务完成叫醒）。
3. **AsyncTool**：超时**不取消** → 占位结果（**「别轮询」**）→ 后台完成 → inboxPush → 下一轮被拉出。
4. **Plan Mode**：**`onActing` 确定性拒非只读**；**刻意不复用 `EXPLORE`**（不可运行时切换）；退出后 banner 教模型**去执行，别停在 plan**。
5. **Skill Curator**：**`ACTIVE → STALE → ARCHIVED` 状态机 + LLM 汇总报告（默认 DRY_RUN，真合并未实现）**；四条不变量（**只碰 agent 创建的、Pinned 跳过、只归档不删、DRAFT 归 gate**）；包里有 24 个类（过滤器/晋升门/安全扫描/审计/使用统计）。

---

> 源码来自 `github.com/agentscope-ai/agentscope-java`（main 分支），路径：
> `agentscope-harness/src/main/java/io/agentscope/harness/agent/middleware/`（AtPath / Inbox / AsyncTool / PlanMode / SkillCurator 等）
> + `.../harness/agent/bus/`（MessageBus / AsyncToolRegistry）
> + `.../harness/agent/skill/curator/`（SkillCurator 等 24 个类）
