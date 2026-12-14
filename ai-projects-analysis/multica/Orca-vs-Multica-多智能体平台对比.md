# Orca vs Multica：两种多智能体平台的设计理念与架构对比

> 两个项目都在做"让多个 AI Agent 协作完成工程工作"，但它们回答的是**两个不同的问题**。
>
> Orca：`stablyai/orca`（v1.4.214）｜Multica：`multica-ai/multica`（v0.2.0）
> 分析日期：2026-12-14

---

## 目录

1. [一句话结论](#1-一句话结论)
2. [定位差异：先把问题说清](#2-定位差异先把问题说清)
3. [架构对比：单机 IDE vs 分布式协作平台](#3-架构对比单机-ide-vs-分布式协作平台)
4. [任务模型对比：Task/Dispatch vs Issue/Agent/Squad](#4-任务模型对比taskdispatch-vs-issueagentsquad)
5. [任务怎么被派发：编排者指派 vs 服务端认领](#5-任务怎么被派发编排者指派-vs-服务端认领)
6. [「谁来决定派给谁」——两者都没做的智能路由](#6-谁来决定派给谁两者都没做的智能路由)
7. [设计哲学差异：8 个对比点](#7-设计哲学差异8-个对比点)
8. [各自的短板](#8-各自的短板)
9. [怎么选：一张决策表](#9-怎么选一张决策表)
10. [对做多智能体的借鉴：两边各抄什么](#10-对做多智能体的借鉴两边各抄什么)

---

## 1. 一句话结论

| 项目 | 它回答的问题 |
|---|---|
| **Orca** | "我一个人，怎么让多个 Agent **并行干活**、还能统一管控？" |
| **Multica** | "我们一个团队，怎么让 Agent **像同事一样**一起认领任务、交接、评审？" |

**不是一个赛道。Orca 是「Agent 的操作系统 / 个人 IDE」，Multica 是「Agent 的团队协作平台 / 系统记录」。**

一句话说透：
- Orca 的核心对象是 **会话（session）与工作区（worktree）**——你在里面盯着 Agent 干活
- Multica 的核心对象是 **工单（issue）与成员（agent/squad）**——Agent 像队友一样在板上流转

---

## 2. 定位差异：先把问题说清

### Orca 自己的定位（README）

> **Bots inside your agent IDE.**
> Open source. Bring your own everything: your Claude Code or Codex, your local or remote machines, your tools.
> **Next-gen IDE for parallel agentic development**

关键词：**IDE、并行、本地/远程机器、你自己的工具**。

### Multica 自己的定位（README + VISION）

> **The team workspace for your coding agents.**
> Multica connects Antigravity, Claude Code, Codex, and the other coding agents your team already uses **to one shared board**.
> **Where humans and AI agents ship as one team.**

VISION.md 更是一份明确的"产品哲学书"：

> **Multica — Multiplexed Information and Computing Agent**
> The name is a nod to **Multics**, the pioneering operating system of the 1960s that introduced **time-sharing** — letting multiple users share a single machine as if each had it to themselves.
> …
> Multica brings time-sharing back, but for an era where the "users" multiplexing the system are both **humans and autonomous agents**.
>
> **In Multica, agents are first-class teammates.** They get assigned issues, report progress, raise blockers, and ship code — just like their human colleagues.
> The assignee picker, the activity timeline, the task lifecycle, and the runtime infrastructure are all built around this idea from day one.

**Multics 的类比是关键**：Multica 想做的是"共享系统（system of record）"，让多个人和多个 Agent **共享同一张工作台**。

### 一句话对比

| | Orca | Multica |
|---|---|---|
| 核心隐喻 | **IDE / 操作系统** | **团队工作台 / 任务管理系统** |
| 核心对象 | 终端、工作区、会话、派发 | 工单、成员、Squad、队列 |
| 使用者 | 个人开发者（可多端配对） | 3–30 人的工程团队 |
| 交付形态 | 你在这里**看** Agent 干活 | Agent 在板上**像同事一样**领活 |

README 里 Multica 自己列了 "It's probably not what you need when"：

> You're one developer running a few agents side by side and want a diff viewer and terminal per task: **a local worktree manager fits better.**

——**它明确把自己和 Orca 划出了边界**：单机、看 diff、原始终端，那是 Orca 的地盘。

---

## 3. 架构对比：单机 IDE vs 分布式协作平台

### 3.1 技术栈

| 维度 | Orca | Multica |
|---|---|---|
| 后端语言 | **TypeScript**（Electron 主进程，~43 万行） | **Go**（~116 万行）+ PostgreSQL |
| 前端 | Electron + React | Web（Next.js）+ Desktop（Electron）+ Mobile（RN） |
| 数据库 | 本地 SQLite | **PostgreSQL（多租户、workspace 隔离）** |
| 分发 | Electron 桌面应用 + CLI + 移动桥 | Binaries（GoReleaser）+ Docker Compose 自托管 |
| 许可 | MIT | Apache 2.0（Multica License） |
| 规模 | ~45 万行 TS/Rust | ~116 万行 Go + ~80 万行 TS |

**最本质的差异**：Orca 是**单体桌面应用**，所有状态在本地；Multica 是**标准的服务端 + 多客户端**架构，数据在服务端数据库。

### 3.2 数据主权

| | Orca | Multica |
|---|---|---|
| 任务状态存哪 | 本地 SQLite（`agent-session-domain.db`） | **服务端 PostgreSQL** |
| 服务端必需吗 | ❌ 不需要，完全本地可跑 | ✅ 需要（可自托管，但要有 server） |
| 多租户 | 无 | workspace 隔离（`X-Workspace-ID`） |
| 机器间共享 | 靠配对（pairing）/ 远程 Orca Server | 靠"加入同一个 workspace" |

### 3.3 架构图

```mermaid
graph TB
    subgraph Orca["Orca · 单体桌面 IDE"]
        O1["渲染层 React<br/>终端/浏览器/Diff 分屏"] --> O2["主进程 TS<br/>ACP 适配 · Bot · 编排"]
        O2 --> O3["本地 SQLite<br/>状态 · 会话"]
        O2 --> O4["Daemon 进程<br/>socket + token"]
        O4 --> O5["Worker 进程<br/>独立 worktree"]
    end

    subgraph Multica["Multica · 服务端 + 多客户端"]
        M1["Web / Desktop / Mobile"] --> M2["Go Server + PostgreSQL<br/>workspace · issue · board"]
        M2 --> M3["分发队列<br/>WebSocket 唤醒"]
        M3 --> M4["Daemon（每台机器一个）"]
        M4 --> M5["Agent CLI 进程<br/>隔离任务目录"]
    end
```

### 3.4 Multica 的服务端-客户端关系

```
Go Server  ◄──HTTP/WS──►  Web / Desktop / Mobile / CLI
    │
    ├─ PostgreSQL（issues / agents / squads / runs / workspaces）
    │
    └─ WebSocket 唤醒 ──►  每台机器上的 daemon
                               │
                               └─ 拉起 Agent CLI，创建隔离目录，流式回传
```

而 Orca 是：

```
Electron 主进程  ◄──IPC──►  Renderer（桌面窗口）
    │
    ├─ 本地 SQLite + 文件系统
    │
    └─ daemon（独立可执行 + socket）
           │
           └─ Worker（PTY / Agent CLI）
```

---

## 4. 任务模型对比：Task/Dispatch vs Issue/Agent/Squad

这是**最本质的设计差异**——两者对"一个工作单元"的理解完全不同。

### 4.1 Orca 的五个实体

| 实体 | 含义 |
|---|---|
| **Run** | 一次编排会话 |
| **Task** | 一个工作单元，可带 `deps` 依赖（DAG） |
| **Dispatch** | 把 Task 委派给某个终端的记录（1:N 重试） |
| **Worker** | 执行任务的 Agent 进程 |
| **Mailbox** | Agent 间的消息队列 |

**特点**：围绕"一次执行"设计。核心是 **Task → Dispatch → Worker** 这条链，目的是精确控制"谁、在哪、怎么执行"。

### 4.2 Multica 的实体

| 实体 | 含义 |
|---|---|
| **Workspace** | 团队工作区（多租户边界） |
| **Issue** | 工单（有 KEY 如 `MUL-123`、status、priority、assignee） |
| **Agent** | 注册到服务端的 Agent（CLI 类型 + 模型配置 + skills） |
| **Squad** | **团队**（leader + members + handoff mode） |
| **Task / Run** | 一次执行（issue 被认领后产生的） |
| **Autopilot** | 定时/触发式自动化（创建 issue 或直接跑 agent） |

**特点**：围绕"团队协作"设计。核心是 **Issue（谁负责、什么状态）**，执行只是 issue 生命周期的一环。

### 4.3 关键概念：Squad（Multica 独有）

```
multica squad create --name "Product Delivery" --leader <agent>
multica squad update <id> --handoff-mode direct
multica squad update <id> --instructions "Route DB tasks to Alice and UI to Bob."
multica squad member add <id> --member-id <agent> --type agent --role "Owns frontend"
```

**Squad = Agent 的团队**，有 leader、有成员、有角色、有**交接模式**：

| handoff-mode | 语义 |
|---|---|
| **leader**（默认） | 成员回复默认回到 leader，除非 @ 了某人 |
| **direct** | 成员直接 @ 下一个成员，不唤醒 leader；有**护栏**（3 轮来回、24 小时 20 次交接等会回退到 leader） |

**这是 Orca 完全没有的概念**。Orca 是多一个"协调者 agent 派 worker"，Multica 是"有一支**有编制的队伍**，成员之间有通信规则和护栏"。

---

## 5. 任务怎么被派发：编排者指派 vs 服务端认领

这是**运行机制的根本差异**。

### 5.1 Orca：编排者主动派发（push from coordinator）

```
协调者 Agent
  → orchestration worker-start --task X --agent claude
  → 系统创建 Dispatch
  → 起 Worker 进程（独立 worktree）
```

- **谁决定派给谁**：协调者 Agent（一个 LLM）
- **派发指令**：`worker-start` / `dispatch`（由 Agent 主动调用 CLI）
- **执行位置**：协调者指定的 worktree
- **触发方式**：Agent 自己决定"该拆了"然后调命令

### 5.2 Multica：服务端排队 + daemon 认领（claim from server）

`CLI_AND_DAEMON.md:331-337` 写得很清楚：

```
1. On start, the daemon detects installed agent CLIs and registers a runtime
   for each agent in each watched workspace
2. The server pushes a wake signal over the WebSocket connection when work is
   waiting, and the daemon claims across all of its runtimes in one batch.
   A periodic poll (default: 30s) runs as the catch-up path
3. When a task arrives, it creates an isolated workspace directory, spawns
   the agent CLI, and streams results back
4. Heartbeats are sent periodically (default: 15s)
5. On shutdown, all runtimes are deregistered
```

图：

```mermaid
sequenceDiagram
    participant U as 人 / API / Autopilot
    participant S as Go Server
    participant D as Daemon (机器)
    participant A as Agent CLI

    U->>S: 创建 Issue 并 assign 给 Agent
    S->>S: 入队，等待 runtime 认领
    S-->>D: WebSocket 唤醒信号
    D->>S: 批量 claim（heartbeat 15s）
    S-->>D: 返回待办任务
    D->>D: 创建隔离任务目录
    D->>A: spawn agent CLI
    A-->>D: 流式输出
    D-->>S: 回传结果 + 状态
```

**差异总结**：

| 维度 | Orca | Multica |
|---|---|---|
| 派发发起方 | **协调者 Agent**（主动 push） | **服务端**（队列），daemon 认领（pull） |
| 派发依据 | Agent 的决策 | Issue 的 assignee 字段 |
| 执行者选择 | 协调者指定 `--agent` | 服务端按 assignee / squad leader 分配 |
| 心跳 | `recordHeartbeat`（事件驱动） | 15s 周期心跳 |
| 发现机制 | 不需要（同进程/本机） | **daemon 注册 runtime 到服务端** |
| 等待方式 | `end your turn`（事件唤醒） | 任务队列阻塞/轮询 |

### 5.3 一句话

**Orca 的派发是"智能体层的决策"，Multica 的派发是"系统层的调度"。**

前者像一个"项目经理 Agent"在调度，后者像 Jira + CI 的自动分派。

---

## 6. 「谁来决定派给谁」——两者都没做的智能路由

这是你在上一轮问的关键问题，对比之后发现：**两个项目都没有做"根据任务类型自动挑模型"**。但原因和处理方式不同。

### Orca：明确禁止，交给人

- 权威规则：`one the user named, else the agent you are running as ... otherwise ask the user`
- `Add --model only if the user named one.`
- **理由**：模型能力没有可靠元数据，任务类型难以可靠分类，选错了代价高

### Multica：没有模型路由，但有"组织路由"

Multica 的"任务该给谁"是**通过组织结构决定的**：

| 机制 | 一句话 |
|---|---|
| **Issue 的 assignee** | 指给某个 Agent（人手动选） |
| **Squad** | 指给一个团队 → 由 **leader** 决定分给谁 |
| **Autopilot** | 定时批量创建并指派（也是**预先指定**的目标） |
| **`--instructions`** | squad 的 instructions 可以写"Route DB tasks to Alice and UI to Bob" |

**`--instructions` 是 Multica 版的"SOUL.md 路由"**——它也是一段人话约定，交给 leader agent 去理解执行：

```
multica squad update <squad-id> --instructions "Route DB tasks to Alice and UI to Bob."
```

### 两者对比

| | Orca | Multica |
|---|---|---|
| 是否做"任务类型→模型"自动路由 | ❌ 明确不做 | ❌ 没有 |
| 路由的载体 | `SOUL.md`（人格文件） | **`squad.instructions` + leader agent** |
| 路由的粒度 | agent / model | agent / squad |
| 路由的约束 | `--model` 仅用户指定时 | assignee 字段显式指定 |
| 谁执行路由决策 | 协调者 LLM | squad leader LLM |

**殊途同归**：两边都把"智能决策"交给 LLM，把"决策规则"放进可读的文本里（SOUL.md / instructions），而不是硬编码。

---

## 7. 设计哲学差异：8 个对比点

### 对比点 1：协作主体是"个人"还是"团队"

| Orca | Multica |
|---|---|
| "我 + 一群 Agent" | "我们（多人）+ 一群 Agent" |
| 单用户视角，远程配对属于**延伸** | 多用户是**第一公民**（workspace、权限、成员） |
| 没有"队友"概念 | Human 和 Agent 都是 `assignee` 的可选值 |

Multica 的 assignee picker 同时列 **人和 Agent**；Orca 里没有"把任务指派给同事"这件事。

### 对比点 2：任务从哪来（意图的载体）

| Orca | Multica |
|---|---|
| **从对话来**（你在 chat/terminal 里说句话） | **从工单来**（Issue，有 KEY、状态、优先级） |
| 意图在对话里，容易丢 | 意图在 Issue 里，永久留存 |
| 会话结束 = 上下文可能在历史里 | **Issue 就是上下文的锚点** |

VISION.md 的那句是关键：

> The intent, the run, the decisions, and the diff **stay connected to the same issue** — so nobody reconstructs context

### 对比点 3：执行模型

| Orca | Multica |
|---|---|
| **并行 worktree** 隔离，每个 worker 一个 | **每任务隔离目录**（`multica-task-*`），带 GC |
| 协调者 Agent 派发 | 服务端队列认领 |
| 侧重"多个 Agent 同时跑" | 侧重"任务在流程里**流动**" |
| 4 个并行上限（人的审查带宽） | `max_concurrent_tasks`（每 daemon 可配） |

### 对比点 4：人类在环的方式

| Orca | Multica |
|---|---|
| **Review diff 精确行批注** → 反馈给 Agent | Issue 状态流转（todo → in_progress → in_review → done） |
| Needs you + 手机推送 | 评论 / @mention / 审批 |
| 聚焦"审代码" | 聚焦"看流程" |

### 对比点 5：Agent 是"进程"还是"成员"

| Orca | Multica |
|---|---|
| Worker = 一次执行实例 | Agent = **注册在案的身份**（有名字、有 skills、有 runtime_config） |
| Worker 用完即关（默认自动关闭） | Agent 长期存在，可跨 Issue 复用 |
| 没有"Agent 档案" | 每个 Agent 有自己的注册信息、记忆、模型配置 |

**Multica 的 Agent 有"身份"**（名字如 "Lambda"），Orca 的 Worker 是"临时工"。

### 对比点 6：上下文与记忆

| Orca | Multica |
|---|---|
| `SOUL.md` / `MEMORY.md`（Bot 人格） | Agent 的长期记忆（如 Hermes 的 `memories/`） |
| `ai-vault` 历史会话索引 | Issue 本身承载完整上下文 |
| 交接 prompt（focused/full） | Issue 的 comment thread |

### 对比点 7：自动化

| Orca | Multica |
|---|---|
| `automations`（定时/事件触发） | **Autopilot**（定时/触发式） |
| 触发后可做各种事 | 两种模式：`create_issue` / `run_only` |
| — | ⭐ **支持绑定 Squad 而非单个 Agent** |

### 对比点 8：可观测性

| Orca | Multica |
|---|---|
| journal 不可变日志、transcript 存档 | Issue activity timeline、run-messages（工具调用/思考/文本） |
| 面向"调试单个会话" | 面向"团队回顾工作流" |

---

## 8. 各自的短板

### Orca 的短板

| 短板 | 表现 |
|---|---|
| **不是团队工具** | 没有 workspace 权限、没有"指派给同事"、没有 board |
| **意图载体弱** | 意图在对话里，会话结束找起来难（虽然 ai-vault 做了索引） |
| **任务状态分散** | 状态在本地 SQLite，跨机器要配对 |
| **上手门槛高** | 围绕"终端 + worktree"，对非终端用户不友好 |

### Multica 的短板

| 短板 | 表现 |
|---|---|
| **要部署服务端** | 自托管需要 Docker Compose + PostgreSQL（虽然提供了方案） |
| **不是 IDE** | 没有 diff 行批注、没有分屏终端、没有"本地 worktree 管理"体验 |
| **依赖服务在线** | daemon 要连 server 才能领任务（断网则队列停滞） |
| **架构更重** | Go 服务 + PG + 多端 + WebSocket + 队列，运维成本高 |

README 里 Multica 自己承认的边界也正是它的短板：
> You're one developer running a few agents side by side ... **a local worktree manager fits better.**

---

## 9. 怎么选：一张决策表

| 你的情况 | 选谁 |
|---|---|
| 一个人写代码，想并行跑几个 Agent 看 diff | **Orca** |
| 想有本地终端、分屏、worktree 管理体验 | **Orca** |
| 需要"团队一起看板、指派给人或 Agent" | **Multica** |
| 需要 Agent 之间像团队一样交接（Squad） | **Multica** |
| 需要"工单驱动"（Linear/Jira 式） | **Multica** |
| 想要**不部署服务端**的轻量方案 | **Orca** |
| 想要**自托管、数据在自己服务器** | 两者都可以（Orca 远程 Server / Multica 自托管） |
| 要同时有"IDE 体验 + 团队看板" | 目前**没有单一产品同时做两者** |

---

## 10. 对做多智能体的借鉴：两边各抄什么

### 从 Orca 抄：确定性编排的工程细节

| 抄什么 | 为什么 |
|---|---|
| **三层模型记录** `requested/configured/runtime` | 防止"以为用了 X 实际用了 Y" |
| **未知态显式建模**（`unconfirmed`） | 不把"不知道"伪造成"成功" |
| **幂等键 + 结果回查** | 重试不会重复副作用 |
| **DAG 状态判定下沉到 SQL** | 无原子性窗口 |
| **`end your turn` + 事件唤醒** | 零成本等待 |
| **能力协商 capabilities** | 老版本不会静默忽略新参数 |
| **`Never:` 清单封死捷径** | 比写十条正面流程有效 |
| **评测的 heldOut / pending / Wilson 区间** | 防过拟合、诚实记账、不骗自己 |

### 从 Multica 抄：协作层的组织设计

| 抄什么 | 为什么 |
|---|---|
| **Issue 作为意图与上下文的锚点** | 意图不会随会话丢失，可追溯 |
| **Agent 是一等公民（有身份）** | 可复用、有记忆、可指派 |
| **Squad（leader + members + handoff mode）** | Agent 团队的组织模型 |
| **交接护栏**（3 轮/24 小时 20 次回退 leader） | 防止 Agent 间无限乒乓 |
| **服务端队列 + daemon 认领** | 任务可以在机器间流动，重启不丢 |
| **Autopilot 绑定 Squad** | 自动化也能"指派给一个团队" |
| **`instructions` 作为路由规则载体** | 可读、可改的组织级 routing 配置 |

### 一个值得借鉴的融合思路

如果要做一个"兼具两者"的系统：

```
Orca 的编排内核（确定性、幂等、DAG、状态机）
  +
Multica 的组织外壳（Issue、Squad、团队权限、Board）
  +
Orca 的工程纪律（规范即断言、评测即门禁）
```

**核心原则**（两者共同体现的）：
> **不确定的决策（选谁、谁做、怎么做）交给人或 LLM 在可读文本里约定；确定的机制（状态机、幂等、隔离、审计）用代码保证。**

---

## 附：关键文件索引

### Orca
| 关注点 | 文件 |
|---|---|
| 编排模型与实体 | `src/main/runtime/orchestration/` |
| 派发 CLI | `src/cli/orchestration/workers/worker-launch-handler.ts` |
| 三层模型记录 | `src/shared/orchestration/workers/worker-settings.ts` |
| 协调者行为宪法 | `src/cli/skills/guides/orchestration.md` |
| 三层生命周期 | `src/cli/skills/guides/orchestration/references/worker-teardown.md` |
| 分布式放置 | `src/cli/skills/guides/orchestration/references/placement-and-remote.md` |

### Multica
| 关注点 | 文件 |
|---|---|
| 产品哲学 | `VISION.md` |
| 定位与特性 | `README.md` |
| CLI 与 Daemon | `CLI_AND_DAEMON.md` |
| 仓库约定 | `AGENTS.md` |
| 自托管 | `SELF_HOSTING.md` |
| 服务端 | `server/`（Go） |
| 前端 | `apps/`（web/desktop/mobile）+ `packages/` |
| 数据库迁移 | `server/migrations/` |
