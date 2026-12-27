# 09 · AgentScope Java 2.0：进阶单项

> 系列第 9 篇。05~07 里只在「内置中间件表」出现、没有展开的几项，单独挖一遍：
> **`@` 路径展开 · Inbox 消息总线 · AsyncTool · Plan Mode · Skill 家族 · DistributedStore 9 组件**。
> 这些篇目在原系列里没有独立的文章（大多是**源码/注释**里见到的），所以这一篇会**把「有原文证实的」和「推测」分开标注**。

> ⚠️ 阅读约定：带 **[原文]** 的是系列文档里明确写到的；带 **[推断]** 的是我从命名/接口推断的，需查源码确认。

---

## 一、`@` 路径展开（AtPathExpansionMiddleware）

**[原文]**
- 内置中间件 `AtPathExpansionMiddleware`，挂在 **`onReasoning`**（每轮推理前都会跑）。
- 作用：**「展开用户消息里的 `@/path/to/file`」**。
- 开关：`.disableAtPathExpansion()`。

**[推断]**
- 用户在输入里写 `@src/main/java/Foo.java`，中间件把它**展开成文件内容**注入到消息里（类似 Claude Code 的 `@文件` 引用）。
- 放 `onReasoning` 而不是 `onAgent` 的原因：每轮都能看到最新的文件内容（文件可能被工具改过）。
- **为什么用中间件而不是让模型自己 read**：显式引用**命中率高**，省一次工具调用；代价是**上下文变长**（所以它和压缩/卸载是配套的）。

```mermaid
flowchart LR
    U["用户消息：@src/Foo.java 帮我改"] --> M["AtPathExpansionMiddleware<br/>onReasoning"]
    M -->|"读取文件内容并注入"| R["ReAct 推理"]
```

> **对比**：1.0 没有这个机制——引用文件要么模型自己调 `ReadFileTool`，要么在 sysPrompt 里手写；2.0 把它做成了「原生语法」。

---

## 二、Inbox / MessageBus：给 Agent 装一个「收件箱」

**[原文]**
- `InboxMiddleware` 挂在 **`onReasoning`**：**「从 MessageBus 拉待投递消息」**；开关：**有 messageBus 时自动**。
- `DistributedStore` 的 `messageBus()`：**「收件箱消息投递 / 会话事件流（如 Redis Pub/Sub）」**。
- 一句话理解：**别的进程/别的 agent 往这个会话投消息，agent 在下一轮推理前收到**。

**[推断]**
- 存在的意义：**让 Agent 可以被动接收新信息**（而不是只能等用户提问）——典型场景：
  - 子 Agent 异步任务完成 → 结果投递（`SubagentsMiddleware` 的 `<system-reminder>` 投递也是同类思路，见 07 篇）
  - 外部系统（审批、定时任务、其他用户）给这个 session 发消息
  - 多副本里「A 副本处理完 → B 副本的用户能看到」
- 它和 `SubagentsMiddleware` 的结果回传**不是一回事**：子 Agent 是**同一进程内**的结果投递；Inbox 是**跨进程/外部**的。

> **为什么值得看**：这是 2.0 把「Agent 从「请求-响应」变成「事件驱动」」的入口——有 Inbox 之后，agent 可以不依赖用户「再问一句」。

---

## 三、AsyncTool：工具可以「异步跑」

**[原文]**
- `AsyncToolMiddleware` 挂在 **`onActing`**：**「异步工具执行登记与超时」**；开关：**有 `asyncToolTimeout` 时自动**。
- `DistributedStore` 的 `asyncToolRegistry()`：**「异步工具执行追踪」**。

**[推断]**
- 场景：**慢工具**（长查询、远程调用）不该占住 ReAct 循环。把工具「提交为异步任务」、用 `timeout` 控制等待：
  - 超时 → 不阻塞主流程（与 07 篇「子 Agent 同步超时自动晋升后台」是同一个模式）
  - 完成后通过 Inbox/`<system-reminder>` 回传
- 和「子 Agent 异步」的差别：AsyncTool 是**一个工具调用**异步化，子 Agent 是**一个完整推理循环**异步化。

> **一句话**：2.0 在「Agent 能等」这件事上做了两档——**工具级异步（AsyncTool）** 和 **子 Agent 级异步（task）**。

---

## 四、Plan Mode：只读设计阶段

**[原文]**
- `PlanModeMiddleware` 挂在 **`onAgent`**：**「PlanMode 只读设计阶段的生命周期 + `<system-reminder>` 注入」**；开关：`.planMode(true)`。
- 用法：
  ```java
  HarnessAgent agent = HarnessAgent.builder()
          .enablePlanMode()
          .allowShellInPlanMode()     // 是否允许 plan 模式下跑 shell
          .planFileDirectory("plans")
          .build();

  agent.enterPlanMode(ctx);          // 进入：只能调只读工具
  // plan 输出写到 plans/
  agent.exitPlanMode(ctx);
  boolean active = agent.isPlanModeActive(ctx);
  ```
- 配套工具：**`plan_enter` / `plan_write` / `plan_exit`**；计划文件写 `plans/PLAN.md`。

**[推断]**
- 和 1.0 的 `PlanNotebook`（10 个工具的「自驱计划」）**不是同一个东西**：
  - 1.0 `PlanNotebook`：**运行时**维护任务清单、推进状态（`create_plan` / `update_subtask_state`…）
  - 2.0 `PlanMode`：**只读设计阶段**——进去之后**只允许只读工具**，把方案写到 `plans/`，出来才动手
- 「只读」是安全边界：**让 Agent 先想清楚、写下来、再执行**——避免边想边改、边改边错。

```mermaid
flowchart LR
    A["正常模式<br/>全部工具"] -->|"enterPlanMode"| B["Plan Mode<br/>只读工具"]
    B -->|"plan_write → plans/PLAN.md"| B
    B -->|"exitPlanMode"| A
```

---

## 五、Skill 家族：从「能加载」到「能自己管」

**[原文]**
- 2.0 里 `SkillBox` / `Builder.skillBox(...)` 被 `@Deprecated(forRemoval = true, since = "2.0.0")`，**下个 minor 会被干掉**。
- 替代：**`AgentSkillRepository` + `DynamicSkillMiddleware`**：
  - `.skillRepository(new FileSystemSkillRepository(...))`（**可调多次**，多个仓库按注册顺序合成）
  - `DynamicSkillMiddleware` 自动装配（`!skillRepositories.isEmpty() && dynamicSkillsEnabled`）
  - 它挂在 **`onSystemPrompt`**：**每次 call 前重新遍历所有仓库合成技能清单、重新生成提示词**；对结果算 **SHA-256 签名**，和上次一致就复用（**仓库没变不重复扫盘**）
- **`AgentSkillRepository` 接口**：`getSkill / getAllSkillNames / getAllSkills`（读）+ `save(List, boolean force) / delete`（写）+ `isWriteable()` 标明来源是否可写 + `getSource()`。**接自己的存储（Nacos、对象存储）实现它即可**。

**[原文] HarnessAgent 上还有两个配置（原文代码里出现，未展开）**：
- `.enableSkills("code-review", "unit-test")` —— 启用哪些技能
- `.enableSkillManageTool(SkillManageConfig.defaults())` —— **让 agent 自己创建/修改技能**（`skill_manage` 工具）
- `.enableSkillCurator(SkillCuratorConfig.defaults())` —— **技能策展/管理**
- **`SkillCuratorMiddleware` / `SkillUsageMiddleware` / `HarnessSkillMiddleware`** 挂在 `onReasoning` / `onSystemPrompt`：**「Skill 匹配、注入、使用统计」**
- `DistributedStore.baseStore()` 兼任 **`SkillUsageStore` 的后端**（使用统计的持久化）

**[推断]**
- `SkillCurator` 的「curate」= **从对话里发现值得沉淀的技能草稿**（对应 workspace 里的 `skills/_drafts/` 自学习草稿区，见 05 篇的目录树）——**技能可以进化**。
- `SkillUsageMiddleware` 记使用统计，可能用于排序/淘汰很少用的技能。

> **对比 1.0**：1.0 是 `SkillBox`（`registerSkill` + `getSkillPrompt` + `registerSkillLoadTool` + `setSkillActive`）；2.0 去掉了这个「桥」，**仓库直接挂在 Agent 上，动态合成 + 签名缓存**。

---

## 六、DistributedStore 的 9 个组件（逐个说）

> 2.0 分布式是「**一站式配置包**」：`StateStore` 只是它的**第 1 个组件**。下面是全部 9 个（**[原文]** 列自 2.0「DistributedStore 和 StateStore」篇）：

| # | 组件方法 | 必填 | 作用（原文） |
|---|---|---|---|
| 1 | `agentStateStore()` | 是 | 会话状态持久化（AgentState） |
| 2 | `baseStore()` | 是 | **工作区文件系统 KV**：`MEMORY.md` / `memory/` / `skills/` / `sessions/` 路由到共享存储（支撑 RemoteFilesystemSpec）；**还兼任 subagent 注册表、周期任务门、SkillUsageStore 的后端** |
| 3 | `sandboxSnapshotSpec()` | 否（默认 Noop） | Docker/K8s 沙箱工作区快照，**跨调用恢复** |
| 4 | `sandboxExecutionGuard()` | 否 | 多副本下**沙箱执行的分布式锁** |
| 5 | `messageBus()` | 否 | 收件箱消息投递 / 会话事件流（如 **Redis Pub/Sub**） |
| 6 | `asyncToolRegistry()` | 否 | 异步工具执行追踪 |
| 7 | `taskRepository()` | 否 | **子代理后台任务的分布式持久化** |
| 8 | `sessionTurnGate()` | 否 | 多副本下**每会话轮次串行化** |
| 9 | `teamClient()` | 否 | **AgentTeams** 协调 |

**[推断] 这 9 个合起来回答了「多副本跑 Agent」的 9 个问题**：

```
1 会话状态在哪       → agentStateStore
2 文件在哪（共享）   → baseStore
3 沙箱环境怎么恢复   → sandboxSnapshotSpec
4 多个副本抢同一个沙箱 → sandboxExecutionGuard
5 跨副本怎么通知     → messageBus
6 异步工具谁在跑     → asyncToolRegistry
7 子 Agent 后台任务  → taskRepository
8 同一会话两个请求进来怎么排队 → sessionTurnGate
9 多 Agent 团队怎么协调 → teamClient
```

**使用要点（原文）**：
- **配了 `distributedStore` 后无需再单独配 `stateStore`**（内部自动 `stateStore(=store.agentStateStore())`）
- 若同时显式调 `.stateStore(...)` 和 `.distributedStore(...)`，**显式的 `stateStore` 优先**
- `stateStore` 可以做「轻量」的（只共享会话状态）；`distributedStore` 是「多副本生产推荐，一行搞定」：`RedisDistributedStore.fromJedis(...)` → `.distributedStore(store)` + `.filesystem(new RemoteFilesystemSpec()...)`
- **混搭**：`DistributedStore.builder().agentStateStore(mysql...).baseStore(mysql...).sandboxSnapshotSpec(redis...).sandboxExecutionGuard(redis...).build()`

> **`baseStore` 是「工作区文件系统 KV」**——这意味着 2.0 的**长期记忆/技能/会话文件**在分布式下也一并路由到共享存储（而不是「状态存 DB、文件还在本地」）。

---

## 七、一张图：2.0 进阶能力在架构里的位置

```mermaid
flowchart TB
    subgraph MW["Middleware 链"]
        A1["AtPathExpansionMiddleware<br/>onReasoning · 展开 @文件"]
        A2["InboxMiddleware<br/>onReasoning · 拉 MessageBus"]
        A3["AsyncToolMiddleware<br/>onActing · 异步工具"]
        A4["PlanModeMiddleware<br/>onAgent · 只读设计阶段"]
        A5["SkillCurator / SkillUsage / HarnessSkill<br/>onReasoning·onSystemPrompt"]
    end

    subgraph DS["DistributedStore · 9 组件"]
        D1["agentStateStore"]
        D2["baseStore（文件 KV）"]
        D3["sandboxSnapshotSpec"]
        D4["sandboxExecutionGuard"]
        D5["messageBus"]
        D6["asyncToolRegistry"]
        D7["taskRepository"]
        D8["sessionTurnGate"]
        D9["teamClient"]
    end

    MW -.-> |"能力"| DS
```

---

## 八、这一篇记住的 5 件事

1. **`@` 路径展开** = 显式引用文件的「原生语法」，放在 `onReasoning`（每轮看到最新内容）。
2. **Inbox / MessageBus** = Agent 的「收件箱」——让 agent 不再只靠用户提问才能拿到新信息（跨进程/外部）。
3. **AsyncTool** = 工具级异步；**子 Agent 异步** = 推理循环级异步——2.0 的两档「能等」。
4. **Plan Mode** ≠ 1.0 的 PlanNotebook：**只读设计阶段**（`plan_enter/plan_write/plan_exit`），进来只能调只读工具。
5. **DistributedStore 9 组件** 回答了「多副本跑 Agent」的 9 个问题；**`baseStore` 让工作区文件（记忆/技能/会话）也进共享存储**。

---

## 九、仍需确认的点（留给看源码）

- `@` 展开的**触发语法**细节（是否只认 `@/路径`、是否支持目录）
- Inbox 的**消息格式**与 `MessageBus` 的默认实现
- `AsyncTool` 的**超时后行为**（是否像子 Agent 一样自动晋升后台）
- `SkillCurator` 的「curator」具体做什么（草稿生成？淘汰？）
- `sessionTurnGate` 的**串行化粒度**（整轮？还是按 userId/sessionId）

> 这些在 2.0 的 14 篇里都没有展开——**大多是源码里的类名/接口**，想知道细节得看 `agentscope-java` 的仓库。
