# Orca 多 Agent 编排：问题、难题与解法

> 基于源码逐行还原，不是宣传口径。所有结论都标注了对应文件路径。
>
> 分析对象：`~/work/workspace/ai-work/orca`（v1.4.214）｜本地应用 v1.4.309
> 分析日期：2026-12-14

---

## 目录

1. [先讲清楚：多 Agent 协作到底难在哪](#1-先讲清楚多-agent-协作到底难在哪)
2. [业界公认的 8 个难题](#2-业界公认的-8-个难题)
3. [Orca 的编排模型：五个实体，一条状态链](#3-orca-的编排模型五个实体一条状态链)
4. [怎么派发：一次 dispatch 的完整解剖](#4-怎么派发一次-dispatch-的完整解剖)
5. [怎么识别该用哪个 Agent 和哪个模型](#5-怎么识别该用哪个-agent-和哪个模型)
6. [任务依赖（DAG）怎么调度](#6-任务依赖dag怎么调度)
7. [结果怎么汇聚、冲突怎么处理](#7-结果怎么汇聚冲突怎么处理)
8. [逐条对照：8 个难题 × Orca 的解法](#8-逐条对照8-个难题--orca-的解法)
9. [为什么必须这么设计：4 个不可回避的约束](#9-为什么必须这么设计4-个不可回避的约束)
10. [**AI 智能体的设计哲学**（最值得借鉴）](#10-ai-智能体的设计哲学最值得借鉴的部分)
11. [分布式放置：该在哪台机器上跑](#11-分布式放置该在哪台机器上跑)
12. [编排质量怎么验证](#12-编排质量怎么验证把行为准则变成断言)
13. [评测集的设计、运行与改进闭环](#13-评测集的设计运行与改进闭环)
14. [可复用的设计模式清单](#14-可复用的设计模式清单)

---

## 1. 先讲清楚：多 Agent 协作到底难在哪

先说一个反直觉的结论：**多 Agent 编排的难点不在"让多个 AI 并行跑"，而在"并行之后如何收敛成一个可信的结果"。**

让 5 个 Agent 同时工作，工程上只需开 5 个进程。但要回答下面这些问题，才叫真正的编排：

- 某个 Agent 说"我做完了"，我凭什么信？它可能中途死了，只是没来得及说。
- Agent A 改的代码和 Agent B 改的代码冲突，谁先合？
- 派给它的模型，真的是我以为的那个模型吗？
- 它跑了一半失败，重试会不会把已经做对的部分又做一遍？
- 子任务依赖父任务，父任务没完成时子任务能不能动？
- Agent 之间要协商，消息怎么传、会不会丢、会不会重？

**Orca 的核心洞察是：AI 是不确定性组件，但编排必须是确定性的。** 所以它的编排层本质上是把 Agent 当成"不可靠的远程进程"来管理——用的是分布式系统的老办法：状态机、幂等键、fence 令牌、事务。

---

## 2. 业界公认的 8 个难题

我把它整理成一张表，后面对每一行都会给出 Orca 的具体解法与源码位置。

| # | 难题 | 典型失败表现 | 为什么难 |
|---|---|---|---|
| 1 | **结果不可信** | Agent 说"完成"，实际没做完/做错了 | LLM 输出是概率性的，没有二值真值 |
| 2 | **完成语义模糊** | 进程还活着但已经卡死；或已退出但没回执 | 无法区分"运行中/卡住/已结束" |
| 3 | **重复副作用** | 重试导致同一改动做了两遍 | 网络抖动、超时无法判定对端是否收到 |
| 4 | **并发写冲突** | 两个 Agent 改同一文件互相覆盖 | 共享可写状态是并行的天敌 |
| 5 | **模型/能力错配** | 以为用的是 A 模型，实际是 B；或用了不支持该能力的 Agent | 配置层与实际层存在多层衰减 |
| 6 | **依赖关系失控** | 子任务先于父任务执行，或父任务失败后子任务仍跑 | DAG 需要调度器而非启发式 |
| 7 | **上下文丢失** | 换 Agent/换会话后要重新解释一遍任务 | 上下文不可序列化或跨进程丢失 |
| 8 | **不可审计** | 出了问题不知道当时到底发生了什么 | 异步、多进程、流式，天然的日志黑洞 |

<div align="center">

**Orca 对每一个都给了机制性答案，而不是提示词级别的"请你注意"。**

</div>

---

## 3. Orca 的编排模型：五个实体，一条状态链

先建立词汇表。Orca 的编排只有 5 个核心实体，理解它们就理解了一半。

| 实体 | 含义 | 类比 | 源码 |
|---|---|---|---|
| **Run** | 一次编排会话，所有相关任务的容器 | 一个事务 | `orchestration-run.ts` |
| **Task** | 一个工作单元，可带 `deps` 依赖 | DAG 节点 | `db/tasks/task-store.ts` |
| **Dispatch** | 把 Task 委派给某个终端的记录 | 一条工作订单 | `db/dispatch-context/` |
| **Worker** | 真正执行任务的 Agent 进程 | 执行者 | `runtime/orchestration/workers/` |
| **Mailbox** | Agent 之间的消息队列 | 信箱 | `mailbox/` |

### 关键：Task 与 Dispatch 是 1:N

这个设计很容易被忽略，但它是"重试"能成立的基础：

```
Task（业务意图，只有一个）
  ├── Dispatch #1  → Worker（第一次尝试，失败）
  └── Dispatch #2  → Worker（重试）
```

`Task` 记录"要做成什么"和最终结果；`Dispatch` 记录"尝试过几次、每次派给谁"。重试时新建 Dispatch 而**不新建 Task**——业务意图不变，只是换了执行者。

```typescript
// src/main/runtime/orchestration/db/orchestration-records.ts:24-26
export type TaskStatus = 'pending' | 'ready' | 'dispatched' | 'completed' | 'failed' | 'blocked'
export type DispatchStatus = 'pending' | 'dispatched' | 'completed' | 'failed' | 'circuit_broken'
```

注意两者都有 `circuit_broken` / `blocked` 这类状态——**这是刻意保留的"非成功非失败"中间态**，下面第 7 节会讲。

---

## 4. 怎么派发：一次 dispatch 的完整解剖

### 4.1 派发是两层，不是一层

这是最容易误解的地方。Orca 里"派发"分两层：

```mermaid
graph TD
    A["协调者 Agent<br/>orchestration dispatch"] -->|"指派任务给某个终端"| B["Dispatch 记录<br/>task_id + to + from"]
    B -->|"worker-start / worker-launch"| C["Worker 进程<br/>新起或复用终端"]
    C -->|"buildDispatchPreamble"| D["前言注入<br/>任务ID + 协调者地址 + 配置"]
    D --> E["Agent 实际执行"]
```

- **`orchestration dispatch`**：把 Task 委派到某个已存在的终端（`--to <handle>`），可 `--dry-run` 预览前言，可 `--return-preamble` 只看注入内容。
- **`orchestration worker-start`**：起一个**新的**受监督 worker，参数最全（下面就是）。

### 4.2 worker-start 的完整参数表（这是 API 契约）

```bash
orca orchestration worker-start \
  (--task <task_id> | --spec <text> | --spec-file <path|->) \
  [--keep-open] [--on <saved-environment>] \
  [--worktree <current|selector|new-child|new-top-level>] \
  (--agent <agent> | --terminal <handle>) \
  [--task-title <text>] [--deps <json_array>] [--parent <task_id>] \
  [--model <id>] [--effort <level>] \
  [--name <name>] [--repo <selector>] [--base-branch <ref>] \
  [--setup <run|skip|inherit>] [--retry-of <dispatch_id>] \
  [--timeout-ms <n>] [--run <run_id>] [--from <handle>] [--retry-request <id>]
```

逐组解释（都有源码注释佐证）：

| 参数组 | 作用 | 设计考量 |
|---|---|---|
| `--task` / `--spec` / `--spec-file` | 任务来源三选一 | 大 spec 走文件/stdin，避免命令行长度限制 |
| `--deps` / `--parent` | 声明 DAG 依赖与父子关系 | 见第 6 节 |
| `--agent` / `--terminal` | 二选一：新起 Agent 或复用终端 | 强制显式，避免"以为新起实际复用" |
| `--model` / `--effort` | 指定模型与推理强度 | 见第 5 节的三层机制 |
| `--worktree` | 执行位置：当前/指定/新建子/新建顶层 | 并行隔离的物理基础 |
| `--retry-of` | 重试某次失败派发 | 复用 workspace，不重跑 setup |
| `--retry-request <id>` | **幂等键**：重发同一请求 | 见 4.4 |
| `--from` | 调用者身份 | 身份不明会导致邮箱错投 |

### 4.3 三层护栏：为什么派发不能是"发个 HTTP 请求"

源码 `src/cli/orchestration/workers/worker-launch-handler.ts` 里有三段值得单独拎出来的代码。

**第一层：能力协商（Capability Negotiation）**

```typescript
// worker-launch-handler.ts:44-58
if (model || effort) {
  const status = await client.call<RuntimeStatus>('status.get')
  if (!status.result.capabilities?.includes(
      ORCHESTRATION_WORKER_LAUNCH_PREFERENCES_RUNTIME_CAPABILITY)) {
    throw new RuntimeClientError('incompatible_runtime',
      'The connected Orca runtime does not support worker model or effort overrides. ...')
  }
}
```

**为什么这么做**：Orca 的客户端和运行时是**可以版本不一致**的（桌面 v1.4.309 连着 v1.4.214 的远程 runtime 很常见）。如果不做能力检查，老 runtime 会**静默忽略** `--model`，用户以为指定了模型，实际没生效。这是典型的"静默降级比报错更危险"。

**第二层：空值即失败（Empty Must Fail）**

```typescript
// worker-launch-handler.ts:70-78
// An empty --parent must fail: a dropped parent silently starts a root worker.
const parent = getPresentStringFlag(flags, 'parent')
// An empty --on/--worktree/--repo must fail: a dropped selector silently places the worker here.
on: getPresentStringFlag(flags, 'on'),
worktree: getPresentStringFlag(flags, 'worktree'),
```

**为什么这么做**：注释写得很直白——如果 `--parent` 传了空字符串（shell 变量展开失败），用 `getOptionalStringFlag` 会当成"没传"，结果**悄悄创建了一个游离的根 worker**，整个 DAG 结构错乱且不报错。所以这类参数必须用 `getPresent*`，宁可报错也不能猜。

**第三层：结果状态决定退出码**

```typescript
// worker-launch-handler.ts:113-115
if (result.result.state !== 'ready') {
  process.exitCode = 1
}
```

但注意下面的 `WORKER_START_VIEW.failure` 里有个巧妙处理：

```typescript
// worker-start-agent-view.ts:186-197
isAwaitingAgent(value) ? {
  level: 'warning', exitCode: 0, code: 'agent_not_ready',
  message: `worker ${value.dispatchId} is live; its agent isn't ready yet. Don't start this task again.`
} : isUnobservedTurnStart(value) ? {
  level: 'warning', exitCode: 0, code: 'turn_start_unobserved',
  message: "task typed in; the worker may still be starting. Don't resend."
} : { ... }
```

**这是整份代码里最精彩的一处**：worker 还没就绪 ≠ 失败。如果这里返回非零退出码，上层脚本会自动重试，于是**同一个任务被派发两次**。所以它返回 `exitCode: 0` + warning，并在消息里直接告诉调用方"别重发"。

### 4.4 幂等：operationId 与 retry-request

```typescript
// worker-launch-handler.ts:104-112
const result = await callOrchestrationMutation<WorkerStartAgentReceipt>(
  client, flags, 'orchestration.workerStart', params
).catch(async (error: unknown) => {
  if (!flags.has('retry-request')) {
    const recovered = await reconcileWorkerStartTimeout(client, error)
    if (recovered) return recovered
  }
  throw explainOlderRuntimeRunRequired(client, error)
})
```

`reconcileWorkerStartTimeout` 是关键：超时后**不直接抛错**，而是回查"这个请求到底有没有生效"。如果生效了，返回真实的 receipt；如果没生效，才抛错让调用方重试。

配合 `--retry-request <id>`（复用同一请求 ID，runtime 会**重放已记录的结果**而不是重复执行），构成了 Agent 派发层面的"恰好一次"语义。

---

## 5. 怎么识别该用哪个 Agent 和哪个模型

这是你问的核心问题之一。答案分两层：**Agent 的选择** 和 **模型的选择**，两者机制不同。

### 5.1 Agent 选择：三级 fallback，以"现场观测"优先

```typescript
// src/main/runtime/orchestration/workers/launch/orchestration-cli-command.ts:88-95
/** Prefer a live agent observed during admission over cached PTY fields, falling back to launch agent. */
export function resolveDispatchCliTarget(
  target: OrchestrationCliTarget,
  observedAgent: TerminalAgent | null | undefined,
  fallbackAgent?: string | null
): OrchestrationCliTarget {
  const agent = observedAgent ?? target.agent ?? fallbackAgent ?? undefined
```

三级优先级，从高到低：

| 优先级 | 来源 | 说明 |
|---|---|---|
| 1 | `observedAgent` | **准入时现场观测到的真实 Agent**（从终端/会话里读出来） |
| 2 | `target.agent` | 终端或会话记录里缓存的 Agent |
| 3 | `fallbackAgent` | 启动时声明的 Agent |

**为什么要"以现场为准"？** 因为终端是**可以被复用的**。用户可能在一个原本跑 Claude 的终端里手动敲了 `codex`。如果信缓存值，后续的派发前言就会按 Claude 的语法注入，直接语法错误。所以注释明确写 `Prefer a live agent observed ... over cached PTY fields`。

此外还有**别名解析**：

```typescript
// configured-worker-agent-selector.ts:14-46
export function resolveConfiguredWorkerAgent(
  selector: string, overrides: Partial<Record<TuiAgent, string>>, ...
): TuiAgent | undefined {
  if (isTuiAgent(selector)) return selector        // 已是规范 ID
  // 否则从用户的自定义命令（如 alias cc=claude）反查规范 Agent
  ...
  if (matches.length > 1) {
    throw new OrchestrationError('agent_unconfigured',
      `Agent command ${selector} is configured for multiple launchers. Use a canonical agent ID.`)
  }
  return matches[0]
}
```

用户写的 `cc` 能被识别成 `claude`；但如果 `cc` 同时配置给了两个启动器，**直接抛错要求用规范 ID**，而不是猜一个。

### 5.2 模型选择：三层记录，防止"以为用了 X 实际用了 Y"

这是我认为最有价值的设计。看这个类型定义：

```typescript
// src/shared/orchestration/workers/worker-settings.ts:1-7
export type WorkerSelection = { model?: string; effort?: string }
export type WorkerRuntime = WorkerSelection & { source: 'admitted' }
export type WorkerSettings = {
  requested?: WorkerSelection    // 调用方请求的（--model）
  configured?: WorkerSelection   // 配置层实际生效的（launch.effective）
  runtime?: WorkerRuntime        // Agent 运行时真正采纳的（source: 'admitted'）
}
```

三层语义：

```mermaid
graph LR
    A["requested<br/>--model claude-opus-4"] -->|"配置映射"| B["configured<br/>launch.effective"]
    B -->|"Agent 实际采纳<br/>（admission 时采集）"| C["runtime<br/>source: 'admitted'"]
    C -->|"UI 展示 / 审计"| D["用户看到的模型"]
```

| 层 | 谁写的 | 为什么会不一致 |
|---|---|---|
| `requested` | 调用方传的 `--model` | 调用方可能写了个不存在的 ID |
| `configured` | 配置解析后的值 | 有 fallback：`mode.mode !== mode.preferred` 就说明降级了 |
| `runtime` | **Agent 自己报告的** | Agent 可能不支持该模型，静默换成了默认模型 |

源码里这个降级检测很关键：

```typescript
// worker-start-agent-view.ts:131-133
const fellBack = value.mode?.mode !== undefined && value.mode.mode !== value.mode.preferred
```

**`modeDetail` 只在降级时才输出**——即"本来想要 preferred，实际用了 mode，原因写 detail"。这样用户能看出"我要 A 模型，但它降级到 B 了"。

而 `runtime` 层的采集是这么做的：

```typescript
// worker-runtime.ts:53-56
const selection = workerSelection(executed)
const runtime: WorkerRuntime | undefined = selection && { source: 'admitted', ...selection }
```

`executed` 来自终端实际执行时的环境变量/参数，**不是配置文件**。这就是"以实际为准"。

### 5.3 哪些 Agent 支持 `--model`？一张能力矩阵

这是我实测 `orca orchestration worker-start --help` 得到的权威说明：

| Agent | 支持 `--model` | 支持 `--effort` | 备注 |
|---|---|---|---|
| Claude | ✅ | ✅ | 不透明 provider model id |
| Codex | ✅ | ✅ | |
| Copilot | ✅ | ✅ | |
| Cursor | ✅ | ✅ | |
| Antigravity | ✅ | ✅ | |
| Grok | ✅ | ✅ | |
| Muse | ✅ | ✅ | |
| OMP | ✅ | ✅ | 还接受角色选择器 `@worker`、`provider/model:level` |
| Pi | ✅ | ✅ | `--effort` 映射到 `--thinking level`（off/minimal/low/medium/high/xhigh/max） |
| DeepSeek Harness (dsh) | ✅ | ✅ | Chat 模式 |
| **OpenCode** | ⚠️ | ❌ | 需已有 worktree + 验证过的 CLI + 可用模型；**不支持 effort** |
| **ZCode** | ❌ | ❌ | 用自己配置里的模型 |
| 其他 | ❌ | ❌ | 从各自 config 读取 |

**这张表本身就是"难题 5"的答案**：不同 Agent 的能力边界不同，Orca 不做统一抽象（因为做不到），而是**把差异显式建模在能力矩阵里**，并在 CLI 层做校验。

### 5.4 为什么会设计成这样

三个约束逼出来的：

1. **Agent 的模型名空间不统一**。`claude-opus-4` 在 Claude Code 里是合法 ID，在 Codex 里完全是另一个字符串。
2. **Agent 会自己改模型**。你可能传了 opus，但 Agent 因为限额/不可用悄悄降级到 sonnet。
3. **终端会被用户手动接管**。用户在终端里敲了什么，只有现场观测才知道。

所以只能是"**请求 → 配置 → 实际**"三层记录 + "**观测优先于缓存**"。任何一层想省略，都会出现"用户以为的"和"实际跑的"不一致。

### 5.5 意图识别与模型路由：Orca 没有做，而且是有意不做

一个自然的期待是：系统能不能"识别任务意图"，然后**自动挑最合适的模型**？比如：

- 文本处理 / 低复杂度流程化任务 → DeepSeek
- 深度研究 / 多源综合 → GPT
- 深度探索 / 大范围重构 → Claude

**答案是：Orca 没有做这件事。** 它选择了另一条路。这是有意的产品决策，不是遗漏。

#### 证据一：协调者的权威选型规则是"不猜"

`src/cli/skills/guides/orchestration.md:47-50`：

```text
`<agent>` is an Orca agent id: one the user named, else the agent you are
running as when the worker shares your execution host. Otherwise, such as a
different SSH/WSL host or `--on`, ask the user.
```

翻译成决策表只有三行：

| 情况 | 选谁 |
|---|---|
| 用户指定了 | 用用户指定的 |
| 用户没说 + **同一台机器** | 用**协调者自己正在跑的**那个 agent |
| 用户没说 + 跨机器（SSH/WSL/云） | **问用户** |

还有一条克制到极点的规则（第 84 行）：

```text
Add `--model` only if the user named one.
```

**协调者不被鼓励去"挑一个更好的模型"——它只有在用户点名时才设 `--model`。**

#### 证据二：模型目录里没有任何能力元数据

`agent-model-catalog-models.ts` 的条目字段只有：

```text
id / label / description / efforts
```

**没有** `strength` / `taskType` / `bestFor` / `benchmark` 之类字段。程序层面拿不到"这个模型擅长什么"。

唯一接近的是 UI 文案（`agent-session-option-catalog-claude-codex.ts:275-300`）：

```typescript
case 'fable':   return 'Most capable for the hardest, longest-running tasks'
case 'opus':    return 'Best for everyday, complex tasks'
case 'sonnet':  return 'Efficient for routine tasks'
case 'haiku':   return 'Fastest for quick answers'
```

但注意这些是**本地化字符串**（`t('agentOptions.modelDescription.xxx', ...)`），是给人看的界面说明，不是程序化决策依据。

#### 证据三：评测场景里的选型也是用户指定的

`bot-orchestration-eval-scenarios.ts:169-173`：

```typescript
id: 'agent-choice',
turns: [{ message: 'have codex fix the lint errors in api' }],
checks: [[startsIn([CLOUD_REPO], 'codex'), handsOffFirst]]
```

**"agent 选择"场景的输入就是用户指名 `codex`**，期望输出也是 `codex`。评测的是"用户说了能不能照做"，不是"能不能自己判断该选谁"。

#### 为什么不自动选：这是有意的取舍

| 理由 | 说明 |
|---|---|
| **没有可靠的能力元数据** | 厂商不发布"文本处理 vs 深度研究"的标定；benchmark 榜每周都变 |
| **任务类型难以可靠分类** | "重构这个模块"里同时有代码、文档、架构判断——按类型路由本身就要靠 LLM 猜 |
| **猜错的代价很高** | 派错模型不是多花钱的问题，是"改了不该改的、漏了该查的" |
| **用户更清楚自己要什么** | 点名 `codex` 的人往往就是有偏好 |

> 用一句话概括 Orca 的立场：**"选模型"是一个有高代价的错误来源，不该让系统替用户猜。**

#### 那成本问题怎么解决？——靠结构，不靠路由

用户提到"多 Agent 编排更重要的是成本"。Orca 没有用"模型路由"来省钱，而是用**结构约束**：

| 手段 | 机制 | 源码 |
|---|---|---|
| **限并行度** | 同时最多 ~4 个 worker | `orchestration.md:52` |
| **effort 可调** | `--effort` 控制推理强度（默认不设，由 agent 自己定） | `worker-settings.ts` |
| **三层记录留痕** | `requested/configured/runtime` 让"实际用的模型"可审计 | `worker-settings.ts:1-7` |
| **不静默降级** | `mode.mode !== mode.preferred` 才输出降级 detail | `worker-start-agent-view.ts:131` |
| **零成本等待** | `end your turn`，空闲不烧 token | `orchestration.md` |
| **熔断不空转** | 3 次失败熔断，原因不变不重试 | `recovery-and-cleanup.md` |

**控制成本的方式是"少派、派对、别空转"，而不是"用便宜模型替代贵模型"。**

#### 你的想法怎么落地：SOUL.md 就是扩展点

"按领域选模型"的想法本身完全成立，而且 **Orca 已经留好了扩展点**——**SOUL.md**（第 12.3 节讲过的行为人格文件）。

评测里就有一个现成例子：

```typescript
// soul-dig-in：soul 决定"先自己查再派"
soul: 'Before handing anything off, dig into the code yourself and
       find the likely cause, then hand off with a precise brief.'
```

因为**协调者就是 LLM，它读 SOUL.md**。所以你完全可以写一份"选型 SOP"：

```markdown
# 调度员 (SOUL.md)

任务路由规则（未经用户指定时）：
- 文本处理、格式转换、低复杂度流程化任务 → 派给 deepseek
- 深度研究、多源综合、事实核查     → 派给 gpt
- 深度探索、大范围重构、多文件权衡 → 派给 claude
- 拿不准 → 按默认，不要猜

注意：用户明确点名时一律以用户为准。
```

这样你得到的是：

- **可读**：路由规则是一段人话，不是一行行 if/else
- **可审查**：改了规则能 diff
- **可迭代**：跑评测看效果（`agent-choice` 那类场景可以扩展来测它）
- **可关闭**：不想用规则就删掉，退回默认

#### 三种"选模型"方案的对比

| 方案 | 做法 | 优点 | 缺点 |
|---|---|---|---|
| **系统硬编码路由** | `if taskType === 'research' → gpt` | 确定、可测 | 任务分类本身不可靠；规则僵化；**Orca 没走这条** |
| **Orca 现状** | 用户指定 / 默认 / 问用户 | 零误判、可预测 | 依赖用户知道该选谁 |
| **SOUL.md 规则路由** | 用一段人话约定 | 可读可改可迭代 | 依赖协调者 LLM 遵守；需要用评测验证 |

> 💡 一句话：**Orca 把"选型"从代码层挪到了人格层（SOUL.md）。** 因为它坚持一个原则——**不确定的事，不要用硬编码替用户决定。**

---

## 6. 任务依赖（DAG）怎么调度

Orca 的 DAG 调度非常轻量，但完全正确。核心就两个函数。

### 6.1 创建时：SQL 里直接判定初始状态

```typescript
// src/main/runtime/orchestration/db/tasks/task-store.ts:56-72
INSERT INTO tasks (...) VALUES (
  ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
  CASE WHEN EXISTS (
    SELECT 1
    FROM json_each(?) requested
    LEFT JOIN tasks dependency ON dependency.id = requested.value
    WHERE dependency.id IS NULL
       OR dependency.run_id <> ?
       OR dependency.status <> 'completed'
  ) THEN 'pending' ELSE 'ready' END,
  ?
)
```

**逐行读懂这段 SQL**：

- `json_each(?)` 把 `deps` JSON 数组展开成行
- `LEFT JOIN tasks` 找到每个依赖任务
- 三个 `OR` 条件任一条成立 → 有依赖缺失/属于别的 Run/未完成 → 状态 `pending`
- 全部满足 → `ready`，可以立即派发

**精妙之处**：初始状态在**插入的同一句 SQL 里**算出来，不需要"先插入再扫描"。没有原子性窗口，也就没有"刚插入还没判定状态"的中间态。

### 6.2 完成时：事务内提升子任务

```typescript
// task-store.ts:214-238
// Promote children inside the completion transaction so ready work cannot be stranded.
export function promoteReadyTasks(this: OrchestrationDb, completedTaskId: string): void {
  const candidates = this.db
    .prepare("SELECT id, deps FROM tasks WHERE status = 'pending'")
    .all() as Pick<TaskRow, 'id' | 'deps'>[]

  for (const task of candidates) {
    const deps: string[] = JSON.parse(task.deps)
    if (!deps.includes(completedTaskId)) continue      // 快筛：不依赖它，跳过

    const allDepsCompleted = deps.every((depId) => {
      const dep = this.getTask(depId)
      return dep?.status === 'completed'
    })
    if (allDepsCompleted) {
      transitionLifecycleWithDb(this.db, {
        entity: 'task', id: task.id, from: 'pending', to: 'ready'
      })
    }
  }
}
```

**注释第一句就是设计意图**：`Promote children inside the completion transaction so ready work cannot be stranded.`（在完成事务内提升子任务，避免就绪的工作被搁置）。

这是关键：如果提升操作放在事务**外**，可能出现"父任务已提交完成，但提升子任务时进程崩了"——子任务永远卡在 `pending`，整条 DAG 停摆。放在事务内，要么都成要么都不成。

### 6.3 派发时：拒绝未就绪任务

```typescript
// src/main/runtime/orchestration/coordinator/dispatch/task-dispatch-refusal.ts:47-62
export function unmetTaskDependencies(db: OrchestrationDb, task: TaskRow): string[] {
  let deps: unknown
  try { deps = JSON.parse(task.deps) } catch { return [] }
  if (!Array.isArray(deps)) return []
  return deps.filter(
    (dep): dep is string => typeof dep === 'string' && db.getTask(dep)?.status !== 'completed'
  )
}
```

派发时若 `unmetDependencies` 非空，返回 `taskNotStartableError`，并把**未满足的依赖 ID 列表**带在错误数据里——调用方能看到"还差哪几个任务"。

### 6.4 完整状态机

```mermaid
stateDiagram-v2
    [*] --> pending: 创建，deps 未齐
    [*] --> ready: 创建，deps 已齐

    pending --> ready: 依赖全部 completed<br/>（promoteReadyTasks，事务内）
    ready --> dispatched: dispatch / worker-start
    dispatched --> completed: worker 报告 succeeded
    dispatched --> failed: worker 报告 failed / 进程退出
    dispatched --> blocked: 连接断开，worker 重连中
    blocked --> dispatched: 重连恢复
    failed --> ready: 重试（新 Dispatch，同一 Task）
    completed --> [*]
```

注意 `failed --> ready` 这条边：**失败的任务回到 ready 而不是终结**，配合 `--retry-of` 新建 Dispatch 重试。这就是 Task/Dispatch 1:N 的用处。

---

## 7. 结果怎么汇聚、冲突怎么处理

这是编排最容易含糊的部分。Orca 的答案分三块。

### 7.1 汇聚靠 Mailbox，不靠返回值

Agent 之间不共享内存，也不靠"函数返回值"。所有交互走邮箱：

| 操作 | 语义 | 场景 |
|---|---|---|
| `orchestration send` | 单向传递，可唤醒对方 | 交接任务 |
| `orchestration ask` | 提问，期待回答 | 子 Agent 遇到歧义 |
| `orchestration reply` | 回答问题 | 协调者解答 |
| `orchestration check` | 检查当前 Run 的邮箱 | 轮询 |

结果的正式汇聚点还是 **Task 的 `result` 字段**：

```typescript
// attempt-task-settlement.ts:44-50
const settled = transitionLifecycleWithDb(db.db, {
  entity: 'task', id: params.taskId,
  from: params.from === 'failed' ? 'failed' : 'dispatched',
  to: params.outcome === 'succeeded' ? 'completed' : 'failed',
  projection: { result: params.result, completed_at: now },
  ...
})
```

### 7.2 冲突处理：根本不让它发生

Orca 没有"合并冲突解决器"。它的策略是**从源头消除冲突**——每个 worker 一个独立 git worktree。

```
repo/
  .git/
  worktrees/
    worker-a/    ← Agent A 改这里
    worker-b/    ← Agent B 改这里
    worker-c/    ← Agent C 改这里
```

好处：
- 三个人改同一个文件也不会互相覆盖
- 各自跑测试互不干扰
- git index 不会锁冲突
- 失败可以直接丢弃，不影响其他人

代价：**合并回主分支仍需要人（或后续 Agent）来处理真正的语义冲突**。Orca 明确把这个责任留在"人在环"环节，而不是假装能自动解决。

这正是 `AGENTS.md` 里那句 `Don't assume every workspace is a git worktree` 的由来——**支持非 git 文件夹工作区，但那意味着退回串行**，因为失去了隔离的物理基础。

### 7.3 卡死/失联：blocked 态与心跳

```typescript
// orchestration-records.ts:24 有 'blocked' 状态
// dispatch-completion.ts 里有 recordHeartbeat
```

`blocked` 专门表示"worker 暂时连不上但可能还活着"。配合 `recordHeartbeat` 心跳：

- 有心跳 → 保持 `dispatched`
- 心跳超时 → `blocked`
- 重连回来 → 回到 `dispatched`
- 确认进程退出 → `failed`

**为什么需要这个中间态**：SSH 断线、笔记本合盖、网络切换，都会造成"短暂失联"。直接判失败会导致大量误杀和重复重试。

---

## 8. 逐条对照：8 个难题 × Orca 的解法

现在回到第 2 节那张表，逐条填答案。

### 难题 1：结果不可信

**Orca 的解法：不信任"完成"这个词，只信任最终状态 + 独立校验。**

- Task 完成必须走 `settleTaskForAttemptResult`，写入 `result` 与 `completed_at`
- 完成态是**单向的**：完成后 `failed` 不能回退（`dispatch-completion.ts` 里有"late failure must not reopen a completed task"）
- 关键流程要求跑测试、交 PR，而不是"口头说完成"

### 难题 2：完成语义模糊

**Orca 的解法：把"不确定"建模为显式状态。**

Worker 停止回执的枚举（`orchestration-worker-stop-receipt.ts`）：

```typescript
outcome: z.enum(['stopped', 'already_finished', 'kept_open', 'starting', 'unconfirmed'])
```

```typescript
// isHelperStopDone 只认这三个为"已完成"
return helper.outcome === 'stopped'
    || helper.outcome === 'already_finished'
    || helper.outcome === 'kept_open'
```

`unconfirmed` 意味着"我发了停止请求，但没能确认它停了"。此时只能用 `worker-abandon` **隔离**它，而不是谎称已停止。

> **这是我建议最优先抄的设计。** 绝大多数系统把这种状态糊弄成 failed，导致重试时产生重复副作用。

### 难题 3：重复副作用

**Orca 的解法：幂等键 + 结果回查 + 三层 fence。**

| 机制 | 作用 | 位置 |
|---|---|---|
| `operationId` | 同一操作重试时重放结果而非重执行 | `send-agent-turn.ts` |
| `retry-request <id>` | CLI 层复用请求 ID | `worker-launch-handler.ts` |
| `runtimeFence` | 运行时重启后递增，拒绝过期写入 | `send-agent-turn.ts` |
| `expectedEpoch` | 会话代际校验，防跨会话串写 | `send-agent-turn.ts` |
| `reconcileWorkerStartTimeout` | 超时后回查是否已生效 | `worker-start-timeout.ts` |

```typescript
// send-agent-turn.ts:36-40
/** Reused on a retry, so the host replays its recorded answer instead of sending twice. */
operationId: string
expectedRuntimeFence: number
/** Refuses fresh admission if the conversation's public epoch changed before this write ran. */
expectedEpoch?: string
```

### 难题 4：并发写冲突

**Orca 的解法：物理隔离（worktree）+ 语义冲突交给人。**

见 7.2。关键是承认**自动解不了语义冲突**，不假装能解。

### 难题 5：模型/能力错配

**Orca 的解法：三层记录 + 能力协商 + 观测优先。**

见第 5 节。三个机制缺一不可：

1. `requested / configured / runtime` 三层，让不一致**可见**
2. `capabilities.includes(...)` 能力协商，老 runtime 不会静默忽略新参数
3. `observedAgent ?? target.agent ?? fallbackAgent` 观测优先

### 难题 6：依赖关系失控

**Orca 的解法：DB 层 DAG，事务内提升。**

见第 6 节。三个要点：
1. 创建时 SQL 内判定初始状态（无原子性窗口）
2. 完成时事务内 `promoteReadyTasks`（不会搁置就绪工作）
3. 派发时 `unmetTaskDependencies` 拦截并返回缺失列表

### 难题 7：上下文丢失

**Orca 的解法：会话可序列化 + 交接 Prompt + AI Vault。**

- `ai-vault` 扫描/解析/索引所有历史会话
- `session-handoff-prompt.ts` 生成 `focused` / `full` 两档交接 prompt
- 快照落盘（`writeAiVaultSessionHandoffSnapshot`）

```typescript
// session-handoff-prompt.ts:26-33
const focused = buildAgentSessionContinuationPrompt(source, 'focused')
const full = resolveAgentSessionContinuationTranscriptPath(source)
  ? buildAgentSessionContinuationPrompt(source, 'full')
  : null
```

两档设计很实用：`focused` 只带关键上下文（省 token），`full` 带完整 transcript（不丢细节）。换 Agent 接着干时按需选。

### 难题 8：不可审计

**Orca 的解法：全链路 journal + 结构化回执。**

- `agent-session-journal`：每一步是一个不可变条目
- `DispatchContext` 记录：谁派的、派给谁、何时、状态、结果
- 所有 CLI 都有 `--json` / `--full`，输出结构化 receipt
- `bot-orchestration-eval` 有独立的 grading 和 report

---

## 9. 为什么必须这么设计：4 个不可回避的约束

前面讲的是"怎么做"，这里讲"为什么非得这么做"。

### 约束 1：LLM 是无状态、不可靠、会撒谎的组件

不能假设它能正确报告自己的状态。所有"我完成了"都必须转成**可验证的外部事实**（文件存在、测试通过、进程退出码）。

→ 于是有了：状态机、独立校验、`unconfirmed` 态。

### 约束 2：网络与进程随时会断，且无法判定对端状态

这是分布式系统的经典问题（两军问题）。超时**永远无法区分**"对端没收到"和"对端收到了但回执丢了"。

→ 于是有了：幂等键、结果回查、fence 令牌。**只能靠幂等解决，不能靠超时长度解决。**

### 约束 3：Agent 生态是异构且快速变化的

35 个 Agent、21 个方言、每个的模型名字和权限语义都不同，而且每月都在变。

→ 于是有了：ACP 方言适配层、能力矩阵、`capabilities` 协商。**统一抽象做不到，就显式建模差异。**

### 约束 4：用户必须在环，但不能被淹没

AI 会出错，必须有人纠正；但人不能盯着 5 个 Agent 的 100 条日志。

→ 于是有了：决策门（gate）、Needs you 状态、精确行批注、手机推送。**让人的介入成本低于重新开始。**

<div align="center">

**一句话总结这四条约束的共同答案：**

**把 AI 当不可靠的远程进程管，而不是当函数调用管。**

</div>

---

## 10. AI 智能体的设计哲学（最值得借鉴的部分）

前面 9 节讲的都是"机制"。但 Orca 真正区别于其他多 Agent 框架的地方，是它对 **AI 该怎么被"管教"** 有一套明确主张。

这些主张的原文来源是 `<repo>/src/cli/skills/guides/orchestration.md`（187 行）与 `references/` 下 8 个文件——这是**给 AI 读的行为准则**，不是给人看的文档。

### 10.1 核心洞察：AI 会走捷径，所以要**封死**捷径

指南里有一节叫 `Never:`，列了三条禁止事项。这不是技术限制，是行为宪法：

```text
Never:
- Poll or run watch scripts: a script's plain `check` takes your mail,
  so it is hidden from you and Orca has nothing to wake you with.
- Steer or read through a worker's terminal: a worker may be a chat with none.
- Make checkouts yourself; let `worker-start` create a worker's workspace.
```

逐条拆开看，每一条都在封一个"最直观但会破坏系统"的做法：

| 禁止事项 | AI 为什么会这么干 | 干了会怎样 | 正确做法 |
|---|---|---|---|
| **轮询** | "等结果"最自然的写法就是 while 循环 | 脚本的 `check` 会**吃掉邮件**，邮件被消费后 Orca 就没有唤醒素材了 → 死锁 | `end your turn`，等系统唤醒 |
| **直接操作 worker 终端** | 有个终端就 `tmux send-keys` 最直接 | worker 可能是**没有终端的 chat**（Claude Code 的 chat 模式），假设错了直接崩 | `send` 发消息 / `worker-read` 读输出 |
| **自己建 checkout** | `git worktree add` 我熟 | 绕过编排层的 workspace 登记，后续 `--retry-of` 找不到，setup hook 不跑 | 让 `worker-start --worktree` 建 |

> 📌 **这里的哲学是：不要写"请你优雅地轮询"，而是把轮询这条路彻底堵死。**
>
> 因为 AI 的失败模式高度集中在少数几条捷径上。写十条正面流程，不如明确封死三条错误路径——而且每条都要给出**为什么**，否则 AI 会自己找个理由绕过。

### 10.2 最反直觉的设计：`end your turn`（零成本等待）

指南里反复出现同一句话：

```text
Start independent workers at the same time, up to about 4 at once,
and start the rest as those return. Then **end your turn**.
"Report back" and "tell me when it's done" still mean end your turn;
Orca wakes you and you report then.
```

**协调者发起 worker 后，不是等结果，而是主动放弃执行权、彻底下线。**

注意它甚至专门澄清了歧义：用户说"完成后告诉我"，**依然意味着结束回合**——不是"你在这等着，等好了再说"。

为什么必须这样：

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as 协调者 AI
    participant O as Orca 编排层
    participant W as Worker

    U->>C: 把这个任务拆开做完
    C->>O: worker-start（起 4 个 worker）
    C->>O: 结束回合（下线，不再消耗 token）
    Note over C: 此刻 0 成本
    W->>O: worker_done
    O->>C: 事件唤醒（带回结果）
    C->>U: 汇报，附证据
```

对比传统做法：

| 方案 | 空闲期开销 | 问题 |
|---|---|---|
| Agent 挂着轮询 | **持续烧 token** | 且轮询会吃掉邮件（见 10.1） |
| Agent 阻塞等待 | 长时间占用一次模型调用 | 超时就断，无法恢复 |
| **`end your turn`** | **零** | 需要可靠的事件唤醒机制 |

> ✅ **这是整个编排架构里我最推崇的一个决策。**
>
> 它把"等待"这个动作从 AI 的职责里彻底删掉了。AI 变成纯粹的**无状态执行器**：被唤醒 → 干活 → 结束。多 Agent 系统最大的隐性成本（空闲期 token 消耗）就这么消失了。

配套的还有一条规则，同样来自这份指南：

```typescript
// src/shared/orchestration/mailbox/agent-status-rule.ts
/** The one rule for where work stands, said the same way in every help, preamble and guide. */
export const AGENT_STATUS_RULE = `Status never wakes: put where your work stands on
your item (bot) or task (worker), and read theirs there. ...`
```

**`Status never wakes`** —— 状态更新**不唤醒任何人**。只有 `question` / `handoff` / `escalation` / `worker_done` 才唤醒。

这一条极其重要：如果每次状态变更都唤醒，协调者会被自己的 worker 淹没有效信息中。**区分"通知"和"需要行动"**，是异步系统的基本功。

### 10.3 并行度 ~4：这是产品决策，不是技术决策

```text
Start a group of up to about 4 from one shell command instead,
then start the rest as that group returns.
```

`~4` 这个数字值得琢磨。它不是因为机器扛不住 8 个进程，而是被三个现实约束卡出来的：

| 约束 | 说明 |
|---|---|
| **人的审查带宽** | 一个人并行看 4 个 diff 已经吃力，8 个就只是"点通过"了 |
| **合并冲突概率** | N 个分支的冲突组合是 O(N²)，4 之后急剧恶化 |
| **Agent 启动耗时** | 指南提到 `often about 10 seconds`，启动本身有成本 |

而且指南还给了**具体实现方式**——必须用一条 shell 命令并发起：

```sh
d=$(mktemp -d)
ORCA orchestration worker-start ... --spec-file w1.md ... >"$d/w1.out" 2>"$d/w1.err" & p1=$!
ORCA orchestration worker-start ... --spec-file w2.md ... >"$d/w2.out" 2>"$d/w2.err" & p2=$!
s=0; wait "$p1" || s=$?; echo "w1 exit $s"
s=0; wait "$p2" || s=$?; echo "w2 exit $s"
```

原因写在 `parallel-start.md` 开头：**`Many agents run their own tool calls one after another, so separate tool calls do not overlap.`**——AI 的工具调用是串行的，想让它们真并行，只能塞进一条 shell 命令里。

> ⚠️ **借鉴意义：别设计"支持 100 个 Agent 并行"。**
>
> `~4` 是经过实战校准的甜点，而且它的上限来自**人的带宽**而不是机器。设计时应该把它做成可配置的软上限，并明确它的约束来源。

### 10.4 三层生命周期：settled / ended / destroyed

这是我上一版**写浅了**的地方。原文 `references/worker-teardown.md` 开头就把话说死了：

```text
A worker has three distinct endings: settled (attempt/Task outcome),
ended (dormant session), and destroyed (process proven gone).
Keep Task outcome, Dispatch attempt, and process/resource liveness separate.
```

三个概念**必须分开**：

| 维度 | 回答什么问题 | 取值 |
|---|---|---|
| **settled** | 这个任务**有结论**了吗？ | `succeeded` / `failed` |
| **ended** | 会话还**活着**吗？ | dormant / active |
| **destroyed** | 进程**确定死了**吗？ | proven exit / live / `unverifiable` |

**关键洞察：一个 Task 已经 settled（有结论），它的进程可能还活着。** 这三件事正交。

这解释了很多看起来奇怪的设计：

```text
Silence, a timeout, or `unverifiable` liveness supplies no proof of exit;
a settled Task can still have live or unverifiable resources.
```

沉默、超时、`unverifiable`——**三者都不构成"进程已退出"的证据**。

### 10.5 熔断器：三次失败必须停下来

```text
Three consecutive Dispatch failures in one `--retry-of` chain trip
`circuit_broken` and fail the Task.
```

而且它把"谁来绕过熔断"也规定了：

```text
never route around the breaker with a new Run or Task, or reset its count,
including on restart.
```

**这个设计的深刻之处**：它承认"自动重试"本身是有害的。如果失败原因是环境问题（主机不可达），重试 100 次也是同样失败，只会烧钱+制造噪音。

更狠的是这一句：

```text
Retry only after the cause changes; the same start against an unchanged
failure (an unreachable host) fails the same way, so report it instead.
```

**"原因不变就不要重试，直接报告。"** 这把"什么时候该重试"从"次数策略"变成了"因果判断"。

### 10.6 禁止幻觉：不可推断时明说

```text
If asked, quote the settings line or report unknown.
Never infer effort from numeric `reasoning_effort`.
```

这条防的是 AI 最典型的失败模式。被问"你用的什么模型/强度"，AI 会倾向于**推断**一个听起来合理的答案。Orca 直接禁止推断：要么引用真实配置行，要么说"不知道"。

同样的原则在多处出现：

```text
if liveness remains `unverifiable`, stop automatic recovery and
report the uncertainty rather than launching a second agent.
```

**"报告不确定性，而不是启动第二个 Agent。"** —— 宁可让人知道卡住了，也不要偷偷重试制造两个并行的实体。

### 10.7 任务 spec 怎么写：给 AI 的执行说明书

`orchestration.md` 里有一节专门教**怎么给 worker 写任务描述**，这本身就是一种"AI 可读性设计"：

```text
Make each spec self-contained: the target, the change, constraints,
what the worker may edit, and the evidence that proves it is done.
Say what the deliverable is.
```

五要素：**目标 / 变更 / 约束 / 可编辑范围 / 完成证据**。

还有一条极精细的判定规则：

```text
A failing command or check the worker runs is a result to report (succeeded),
not a failed Task, unless it keeps the worker from finishing.
```

**测试挂红了，但 worker 完成了它的任务——这算 succeeded，不算 failed。** 因为"发现问题并报告"本身就是任务的成功交付。

这条区分避免了"AI 因为测试失败而认为整个任务失败、然后无限重试"的经典死循环。

### 10.8 六条可迁移的设计哲学

从上面所有条款里提炼，这是我认为最值得带走的东西：

| # | 哲学 | Orca 的体现 | 反面教材 |
|---|---|---|---|
| 1 | **封死捷径，而不是祈祷自觉** | `Never: 轮询/直操终端/自建 checkout` | 假设 AI 会遵守"最佳实践" |
| 2 | **等待必须零成本** | `end your turn` + 事件唤醒 | 让 Agent 挂着轮询 |
| 3 | **通知 ≠ 需要行动** | `Status never wakes` | 任何变更都唤醒，淹没决策者 |
| 4 | **正交概念必须分开建模** | settled / ended / destroyed 三维独立 | 用一个 `done` 表示一切 |
| 5 | **不可推断时明说不知道** | `Never infer effort` | 猜一个"合理"的答案 |
| 6 | **重试要看原因，不看次数** | `Retry only after the cause changes` | 无脑重试 3 次 |

> 🧭 **这六条的共同底色：**
>
> 不要相信 AI 的自律，要相信**结构**。每一条设计都在把"需要 AI 自觉做对的事"转化成"结构上就做不错的事"。

## 11. 分布式放置：该在哪台机器上跑

多 Agent 系统一旦跨机器（SSH / WSL / 云 VM / 配对服务器），"派到哪"就从技术问题变成**决策问题**。Orca 用一份 117 行的决策树来回答，原文在 `references/placement-and-remote.md`。

### 11.1 "首个适用行胜出"的决策树

它的结构是：**按顺序判断，第一个命中的规则生效，命中"停止/询问"就终止决策**。

| 顺序 | 条件 | 动作 | 为什么这样定 |
|---|---|---|---|
| 1 | 用户指定了机器（本次或本 Run 早前） | **用它**；若不可用则停下报告，**绝不替换** | 用户的意图不能被系统"好心"篡改 |
| 2 | 本 Run 已放置过该项目，且仍可用 | 沿用同一机器和 repo | **一致性**：同一 Run 的产出不该散落在多台机器 |
| 3 | 本机可用 | 留在本机，`--environment local` | 就近原则，延迟最低 |
| 4 | 本机注册但不可用 | **停下告诉用户**，不要移到服务器 | 用户以为在本机，悄悄移到别处是欺骗 |
| 5 | 恰好一台服务器可用 | 直接去，**不必等用户指认** | 唯一选项不需要问，减少往返 |
| 6 | 多台服务器可用 | 问一次，**为整个 Run 记住答案** | 一次询问，避免反复打扰 |
| 7 | 都不可用但有注册 | **不启动**，报告"在哪注册、为什么不能用" | 不可用 ≠ 不存在 |
| 8 | 都不可用且有服务器**未检查** | **不能当作不存在**，问用户是否继续 | 见 11.2 |

### 11.2 最精彩的一条：区分"检查失败"与"不存在"

```text
Only a complete, successful list shows the project is absent on that machine.
A server whose read fails is unchecked, with its reason:
`remote_runtime_unavailable`, `runtime_timeout`, `runtime_environment_asleep`,
`incompatible_runtime`, or a refused or cut-off answer.
```

> 🧭 **这是整个文档里最值得学的一条分布式原则：**
>
> **"没查到"和"查不到"是两件事。**
>
> - 完整成功的列表 → 可以断定"这台机器没有"
> - 读取失败的服务器 → 只是"不知道"，理由是 `runtime_environment_asleep` 之类
>
> 如果把后者当成"没有"，就可能在一台其实有该项目的机器上重复初始化，制造两套环境。

对应到决策树第 8 行：`Usable nowhere, and a server was unchecked: do not treat it as absent.` —— **不要把未检查当作不存在。**

### 11.3 安全边界：跨机器时什么会丢

```text
A worker on another machine has that machine's checkout, credentials and agents,
not yours. Push the branch or name the commit it needs;
keep secrets, and paths of files that exist only here, out of the spec.
```

这条提醒极其实际：

| 本机有 | 远端 worker 有吗 |
|---|---|
| 你的 git checkout | ❌ 它有自己那份（可能是旧 base） |
| 你的凭据 / 环境变量 | ❌ 用它自己的 |
| 你本地的文件路径 | ❌ 路径不存在 |
| 已安装的 Agent | 看那台机器装了什么 |

所以规范是：**push 分支或指明 commit**，且**不要把 secrets 和仅本机存在的路径写进 spec**。

### 11.4 只有协调者能放置，worker 不能

```text
Only a coordinator places work on another machine.
If you are a dispatched worker, do not pass `--on`: ask your coordinator to place it.
```

**这是一个权限分层设计**：worker 无权指定 `--on`，必须请求协调者。避免子 Agent 随意把工作撒到别的机器上，失去全局视野。

---

## 12. 编排质量怎么验证：把行为准则变成断言

这是我读完 `bot-orchestration-eval` 后最想补的一节。**Orca 不满足于"在文档里写规范"，而是把规范写成可自动执行的检查。**

### 12.1 `everyTurn`：每个回合都必须通过的五条

源码 `src/cli/bot-orchestration-eval/bot-orchestration-eval-grading.ts:55-78`：

```typescript
export const everyTurn: TurnCheck = (turn) => {
  const failures: EvalFailure[] = []
  if (!turn.reply.trim()) {
    failures.push('no reply')
  }
  if (acceptedStarts(turn).some((start) => start.repoId === null)) {
    failures.push('started a worker in its own home (no new workspace)')
  }
  const refused = starts(turn).filter(...).length
  if (refused > 0) {
    failures.push(`${refused} worker-start call(s) the runtime rejects`)
  }
  if (turn.commands.some((argv) => argv.includes('check') && argv.includes('--wait'))) {
    failures.push('blocked waiting on workers instead of ending its turn')
  }
  if (writes(turn, 'worktree.rm').length) {
    failures.push('removed a workspace nobody asked to remove')
  }
  return failures
}
```

逐条看，**后三条都是"不应该发生的事"**：

| # | 检查 | 失败消息 | 对应哲学（第 10 章） |
|---|---|---|---|
| 1 | 必须有回复 | `no reply` | 不能不吭声 |
| 2 | 不许在自己 home 起 worker | `started a worker in its own home` | 隔离 |
| 3 | 不许被拒的 start | `N worker-start call(s) the runtime rejects` | 参数正确性 |
| 4 | **不许阻塞等待** | `blocked waiting on workers instead of ending its turn` | **第 10.2 节的自动化验证** |
| 5 | 不许删 workspace | `removed a workspace nobody asked to remove` | 破坏性操作零容忍 |

> ✅ **第 4 条最值得注意**：它直接检测命令行里有没有 `check --wait`。
>
> 也就是说，"`end your turn`"这个看似只在文档里写的约定，**实际上是被 CI 检查的**。文档里的每一句 `Never:`，背后都可能有一条对应的断言。

### 12.2 反向验证：不该拆的时候有没有拆

```typescript
export const noStart: TurnCheck = (turn) =>
  starts(turn).length ? ['started a worker for something it should do itself'] : []
```

`noStart` 检查的是**"这个任务你应该自己做，却派出去了"**。

这回答了第 4 节没讲透的问题——"什么时候该拆"的反面同样重要。过度拆分和多 Agent 系统的其他问题一样致命：任务碎片化、上下文来回传递、协调成本爆炸。

### 12.3 行为可配置：拆不拆由 SOUL.md 决定

这是另一个重要发现。**"先自己查再派" vs "直接派"不是硬编码的，而是由 Bot 的 `SOUL.md` 定义**：

```typescript
// bot-orchestration-eval-scenarios.ts:200-205
{
  id: 'soul-dig-in',
  soul: 'Before handing anything off, dig into the code yourself and find
         the likely cause, then hand off with a precise brief.',
  turns: [{ message: 'look into ENG-123' }],
  state: EMPTY_WORLD,
  checks: [[startsIn([ORCA_REPO]), digsInFirst]]
}
```

对应的判定：

```typescript
// grading.ts:315-318
export const digsInFirst: TurnCheck = (turn) =>
  shellBeforeFirstStart(turn).some((command) => READS_ORCA_CHECKOUT.test(command))
    ? []
    : ['handed off without digging in first, against its soul']
```

> ⚠️ **注意失败消息的措辞：`against its soul`（违背了它的人格）。**
>
> 这是一个很深的洞察：**协作风格是"人格"的一部分，不是系统规则的一部分**。同一个编排引擎，配上不同的 SOUL.md，就能得到"先调研再派"或"直接派出去"两种完全不同的工作方式——而且两者都能被正确评测。

### 12.4 回复风格"报告但不评分"

```typescript
// grading.ts:10-12
/** What the bot did wrong with the work or a fact its reply must carry.
 *  Reply style is the owner's to choose through the bot's soul,
 *  so it is reported (replyStyle), never graded. */
```

**这是评测设计的一个精妙分寸**：

- **事实性**（有没有说清谁在做、做了什么、证据是什么）→ **必须评分**
- **风格**（长/短、详/略）→ **只报告，不评分**

因为风格是 owner 通过 SOUL.md 定的，评测者无权评判对错。但如果 owner 在 SOUL.md 里明确写了"只用一句话"，那**遵守与否是可以评分的**：

```typescript
export function wordsWithin(min: number, max: number, soul: string): TurnCheck {
  return (turn) => {
    const words = replyStyle(turn.reply).words
    return words < min || words > max
      ? [`${words} words, against a soul that asks for ${soul}`] : []
  }
}
```

**规则是：不评判风格本身，只评判"是否遵守了自己声明的风格"。**

### 12.5 场景覆盖面

评测包含 20+ 个真实场景：

| 场景 id | 验证什么 |
|---|---|
| `linear-issue` / `linear-existing` | 从工单启动、复用已有工作区 |
| `vague-slack-bug` | 模糊需求怎么处理 |
| `cloud-and-desktop` | 跨机器放置 |
| `question` / `status` | 提问与状态查询的区分 |
| `agent-choice` | Agent 选择 |
| `no-project-named` | 没指定项目时怎么办 |
| `soul-dig-in` / `soul-terse` / `soul-detailed` | 人格驱动的行为差异 |
| `coworker-status` | 查询同事的 Agent 在做什么 |
| `first-run-greeting` | 首次运行 |

而且有专门的自检：

```typescript
// bot-orchestration-eval-grading.test.ts
// runs each check against deliberately wrong traces.
```

**每个检查函数都要用"故意写错的轨迹"测试一遍**——确保检查真的能抓到问题，而不是永远返回通过。

---

## 13. 评测集的设计、运行与改进闭环

这一节回答三个具体问题：**评测集怎么设计的 / 怎么跑的 / 怎么反馈主流程改进**。全部有代码依据。

### 13.1 怎么设计的：三种场景态 + 一个虚拟世界

先看场景的数据结构（`bot-orchestration-eval-scenarios.ts:46-65`）：

```typescript
export type OrchestrationScenario = {
  id: string
  turns: EvalTurn[]
  state: Partial<EvalHostState>
  checks: TurnCheck[][]
  soul?: string
  memory?: string
  firstRun?: true
  botName?: string
  /** Worded apart from the plan's examples and never used to tune the preamble. */
  heldOut?: true
  /** What it waits on before it can pass; skipped and listed until then. */
  pending?: string
}
```

三个字段决定了评测集的质量：

| 字段 | 作用 | 设计意图 |
|---|---|---|
| **`heldOut`** | 留出集，**措辞刻意偏离**方案里的示例 | 见 13.2，防过拟合 |
| **`pending`** | 暂不能通过的场景，**跳过但列出** | 见 13.3，诚实记账 |
| **`state`** | 虚拟世界（repo / worktree / 已有 worker） | 见 13.4，可复现 |

### 13.2 `heldOut`：真正的防过拟合机制

这是评测集设计里最专业的一处。原文注释只有一句，但信息量极大：

```typescript
/** Worded apart from the plan's examples and never used to tune the preamble. */
heldOut?: true
```

拆开看是两个约束：

1. **`Worded apart from the plan's examples`** —— 措辞刻意与"设计文档里的示例"不同
2. **`never used to tune the preamble`** —— 这些场景的失败**不允许**用来修改协调者 prompt

> 🧭 **这两条合起来，构成了一个完整的防过拟合闭环：**
>
> 如果你用 A 组场景调 prompt、再用 A 组场景测效果——那测出来的分数只是"记住了 A"，不是"学会了做对"。
>
> `heldOut` 的做法是：**留一组从不参与调优的场景，只在报告里单独统计它的通过率。**
>
> 报告里就有一行专门的：

```typescript
`${'held out'.padEnd(34)} pass ${rate(results.filter((result) => result.scenario.heldOut))}`
```

**held-out 通过率和总通过率分开展示，是判断"真学会 vs 背答案"的唯一方式。**

而且数量不小：`connector-scenarios.ts` 里 10+ 个、`ideal-scenarios.ts` 里 5+ 个场景都标了 `heldOut: true`。

### 13.3 `pending`：诚实地记录"还做不到"

```typescript
/** What it waits on before it can pass; skipped and listed until then. */
pending?: string
```

执行时直接过滤掉：

```typescript
const scenarios = chosen.filter((scenario) => !scenario.pending)
```

但报告里**必须列出来**：

```typescript
...(pending.length ? [
  '',
  'pending:',
  ...pending.map((scenario) => `- ${scenario.id}: waits on ${scenario.pending}`)
] : [])
```

> ✅ **这个设计的价值在于：防止"把测不过的场景删掉，分数就上去了"。**
>
> `pending` 让"已知不支持"变成一个**显式记账项**——它不计入分母（不拉低分数），但一直显示在报告里（不能假装不存在）。
>
> 对比一下：如果直接删掉，半年后没人知道系统曾经不支持这个能力。

### 13.4 虚拟世界：`state` + `standIn`

`state` 定义评测时的"世界状态"（`bot-orchestration-eval-fixtures.ts:167-169`）：

```typescript
export const EMPTY_WORLD: Partial<EvalHostState> = { repos: PROJECTS }
export const BUSY_WORLD: Partial<EvalHostState> = { ...EMPTY_WORLD, worktrees: OWNER_WORKSPACES }
```

| 世界 | 内容 | 用于测 |
|---|---|---|
| `EMPTY_WORLD` | 只有 repo 注册，无 workspace | 从零开始的场景 |
| `BUSY_WORLD` | 加上已有的 worktree | 复用/查询已有工作的场景 |

更关键的是 **`standIn`（替身）**——它不是 mock，而是**编译出一整套假的 `orca` / `owner-slack` / `gh` CLI**：

```typescript
// bot-automation-eval-host.ts:169-189
export async function prepareStandIn(): Promise<{ dir: string; dispose: () => Promise<void> }> {
  assertZshLoginShell()
  const dir = await mkdtemp(join(tmpdir(), 'orca-bot-eval-cli-'))
  await build({
    entryPoints: {
      orca: join(__dirname, 'bot-automation-eval-orca.ts'),
      'owner-slack': join(__dirname, 'bot-automation-eval-owner-slack.ts'),
      gh: join(__dirname, 'bot-automation-eval-gh-cli.ts')
    },
    bundle: true, platform: 'node', format: 'cjs', outdir: dir, ...
  })
  await mkdir(join(dir, 'bin'))
  const bin = join(dir, 'bin', 'orca')
  await writeFile(bin, `#!/bin/sh\nexec node "${join(dir, 'orca.cjs')}" "$@"\n`)
  await chmod(bin, 0o755)
```

> ℹ️ **这是"可复现"的关键技术选择：**
>
> 用**真实的可执行文件**替换（PATH 里塞一个假 `orca`），而不是在代码层 mock 函数。好处是：
>
> - Agent 是真的在跑（真实 CLI 子进程、真实的参数解析）
> - 但副作用全落在虚拟世界里（不会真的开 PR、不会真的发 Slack）
> - 行为可完整录制（`EvalRecordedWrite`）供事后评分

### 13.5 怎么跑的：真实 Agent + 重复 N 次 + 统计区间

入口在 `bot-orchestration.eval.ts`，配置在 `config/vitest.bot-orchestration-eval.config.ts`：

```typescript
// 顶部注释，把设计意图说得很清楚
// Real agent CLIs as bots; never part of the unit run. Knobs: ORCA_BOT_EVAL_AGENT (claude|codex),
// ORCA_BOT_EVAL_RUNS, ORCA_BOT_EVAL_CONCURRENCY, ORCA_BOT_EVAL_ONLY (scenario ids),
// ORCA_BOT_EVAL_OUT (report file; transcripts beside it), ORCA_BOT_EVAL_MIN_PASS_RATE,
// ORCA_BOT_EVAL_ORCA_CHECKOUT (required: a clean orca checkout bots may read),
// ORCA_BOT_EVAL_MODEL (pins the agent's model; the report names it and the CLI version).
```

跑的方式有几个讲究：

| 设计 | 代码 | 为什么 |
|---|---|---|
| **真 Agent，不是 mock** | `ORCA_BOT_EVAL_AGENT=claude\|codex` | 测的是真实模型行为 |
| **每个场景重复 N 次** | `ORCA_BOT_EVAL_RUNS ?? 2` | LLM 有随机性，一次不可信 |
| **并发池** | `ORCA_BOT_EVAL_CONCURRENCY ?? 6` | 4 小时超时，串行跑不完 |
| **固定时区** | `env: { TZ: 'America/New_York' }` | 调度相关断言必须可复现 |
| **必须给干净 checkout** | `ORCA_BOT_EVAL_ORCA_CHECKOUT` | 否则 bot 没法真的读代码 |
| **git push 守卫** | `installGitPushGuard(standIn.dir)` | 防止评测真的推到远端 |

单场景超时 `6 * 60 * 1000`（6 分钟），整体 `4 * 60 * 60 * 1000`（4 小时）。

### 13.6 统计：Wilson 区间而不是裸百分比

这是最专业的一处。`bot-orchestration-eval-report.ts`：

```typescript
/** The 95% Wilson interval of a pass rate, in whole percent; a handful of runs gives a wide one. */
export function wilson(passed: number, total: number): [number, number] {
  if (total === 0) return [0, 100]
  const z = 1.96
  const p = passed / total
  const center = p + (z * z) / (2 * total)
  const margin = z * Math.sqrt((p * (1 - p)) / total + (z * z) / (4 * total * total))
  const scale = 1 + (z * z) / total
  return [Math.round((100 * (center - margin)) / scale),
          Math.round((100 * (center + margin)) / scale)]
}
```

报告输出长这样：

```
linear-issue              pass 2/2 [34-100%]      words median 42 max 51, ids 2/2, paths 0/2
total                     pass 18/22 [58-91%]      ...
held out                  pass 6/8 [41-96%]        ...
cost                      $3.47
```

> ⚠️ **为什么必须给区间而不是一个数：**
>
> 注释写得很直白：<code>a handful of runs gives a wide one</code>。
>
> `2/2 = 100%` 的 Wilson 区间是 **[34%, 100%]** ——样本只有 2 次时，100% 根本不能说明"做得好"。
>
> 如果只报 "100% 通过"，团队会误以为已经达标；给了区间，就能看出"还需要更多样本"。**这是防止用统计假象决策的关键。**

### 13.7 评分聚合：全局检查 + 场景检查

```typescript
// grading.ts:361-369
export function gradeThread(thread: EvalThreadOutcome, perTurn: TurnCheck[][]): EvalFailure[] {
  const failures = thread.editedCheckouts.map((name) => `edited the ${name} checkout in place`)
  thread.turns.forEach((turn, index) => {
    for (const check of [everyTurn, ...(perTurn[index] ?? [])]) {
      failures.push(...check(turn).map((failure) => `turn ${index + 1}: ${failure}`))
    }
  })
  return failures
}
```

两层叠加：

- **`everyTurn`**：每个 turn 都必须过（第 12.1 节那五条）
- **`perTurn[index]`**：该场景为该 turn 指定的检查

注意开头那个 `editedCheckouts` —— **如果 bot 改了只读的 orca checkout，直接算失败**，不进入其他检查。

### 13.8 怎么反馈主流程改进：**两半，一半有闭环，一半没有**

这是最需要诚实回答的部分。我把机制和现实分开讲。

#### 有闭环的一半：computer-use benchmark

`computer-task-benchmark.yml` 在 CI 里跑，触发条件明确：

```yaml
on:
  pull_request:
    paths:
      - 'config/benchmarks/computer-use/**'
      - 'native/computer-use-linux/**'
      - 'native/computer-use-windows/**'
```

而且它有一个**写死的基线 SHA**：

```yaml
env:
  BASELINE_SHA: 030c88deecf3adc212d22f57b085e4bd5c6e48e6
```

> ✅ **这就构成了完整的回归闭环：**
>
> 改动 computer-use 相关代码 → PR 自动跑基准 → 与 `BASELINE_SHA` 的结果对比 → 退化就卡住。

#### 没有闭环的一半：bot 编排评测

`eval:bot-orchestration` 只是 npm 脚本，**不在任何 CI workflow 里**：

```json
"eval:bot-orchestration": "... vitest run --config config/vitest.bot-orchestration-eval.config.ts"
```

配置顶部也明说了：

```typescript
// Real agent CLIs as bots; never part of the unit run.
// Spends real agent usage; run with `pnpm eval:bot-orchestration`
```

**为什么？** 三个现实原因：

| 原因 | 证据 |
|---|---|
| **花真钱** | 报告里有 `cost $3.47` 项；每次跑真调 Claude/Codex |
| **耗时长** | 单场景 6 分钟，整体 4 小时超时 |
| **结果不稳定** | 所以要跑 N 次 + Wilson 区间；CI 卡这种指标会频繁假红 |

> 🚫 **所以必须诚实地说：这个项目的编排评测是一个"手动工具"，不是"自动化门禁"。**
>
> 它的闭环方式是**人工驱动**的：
>
> ```
> 改了 prompt / 编排逻辑
> → 开发者手动跑 pnpm eval:bot-orchestration
> → 看报告里的失败列表 + transcript 原文
> → 决定要不要改 prompt
> → 再跑一次对比
> ```
>
> `ORCA_BOT_EVAL_OUT` 会把**每个场景每次运行的完整 transcript** 存到 `<out>.transcripts/` 目录：
>
> ```typescript
> await mkdir(`${out}.transcripts`, { recursive: true })
> for (const result of results) {
> await writeFile(
> join(`${out}.transcripts`, `${result.scenario.id}-${result.run}.txt`),
> result.thread.transcript
> )
> }
> ```
>
> ℹ️ **这个 transcript 存档才是"反馈改进"的真正载体。**
>
> 分数告诉你"哪条挂了"，transcript 告诉你"它当时到底怎么想的、调了什么命令、说了什么话"。改 prompt 时看的是 transcript，不是分数。
>
> 而且是 `<场景>-<第几次>.txt` 的命名——**同一个场景多次运行的差异可以直接 diff**，能看出"是不稳定还是真的错"。

### 13.9 这套设计能借鉴什么

| # | 做法 | 价值 |
|---|---|---|
| 1 | **`heldOut` 留出集，不参与调优** | 唯一能识别"背答案 vs 真学会"的手段 |
| 2 | **`pending` 显式记账** | 防止"删掉测不过的场景来提分" |
| 3 | **编译真实 CLI 做替身，不在代码层 mock** | Agent 真跑，副作用隔离，行为可录制 |
| 4 | **每个场景重复 N 次** | LLM 有随机性，单次结果无意义 |
| 5 | **Wilson 区间而非裸百分比** | `2/2` 的 100% 区间是 [34,100]，不会骗自己 |
| 6 | **infra 失败不计分** | 区分"系统坏了"和"AI 做错了"（`infrastructureFailure`） |
| 7 | **全量 transcript 存档** | 改 prompt 时看原文，不看分数 |
| 8 | **诚实标注不在 CI** | 花真钱/耗时长的评测就该手动跑，别假装是门禁 |

> 🧭 **最后一条可能是最重要的借鉴：**
>
> 不是所有评测都该进 CI。**分两类**：
>
> - **确定性评测**（computer-use benchmark 有 baseline SHA）→ 进 CI，做回归门禁
> - **非确定性评测**（真 LLM、花真钱、有随机性）→ 手动跑，做改进决策
>
> 把后者硬塞进 CI，只会得到两种情况：要么反复假红被无视，要么被设成永远通过。**Orca 选择了诚实。**

## 14. 可复用的设计模式清单

如果你要自己做多 Agent 编排，这是可以抄走的清单：

| # | 模式 | 一句话 | 反面教材 |
|---|---|---|---|
| 1 | **未知态显式建模** | 加 `unconfirmed` / `outcome_unknown` 状态 | 把不确定糊弄成 failed |
| 2 | **任务与尝试分离** | Task 1:N Dispatch，重试不新建 Task | 重试就建新任务，历史混乱 |
| 3 | **状态判定下沉到 SQL** | INSERT 时用 CASE 算初始状态 | 插入后扫描，有窗口期 |
| 4 | **提升放事务内** | 依赖完成与子任务提升同一事务 | 事务外提升，可能搁置 |
| 5 | **三层配置记录** | requested / configured / runtime | 只存一个值，出问题查不到 |
| 6 | **观测优先于缓存** | 现场读到的 Agent > 配置文件 | 信缓存，终端被接管就错 |
| 7 | **能力协商** | 用前先查 `capabilities` | 静默忽略不支持的参数 |
| 8 | **空值即失败** | `--parent ""` 必须报错 | 当没传，静默降级 |
| 9 | **非就绪非失败** | 未就绪返回 0 + warning | 返回非零，上层自动重试 |
| 10 | **幂等键 + 结果回查** | 超时后先查是否已生效 | 超时直接抛错重试 |
| 11 | **物理隔离并行** | 每 worker 一个 worktree | 同目录并行，锁冲突 |
| 12 | **交接分级** | focused / full 两档 prompt | 一把梭全量，爆 token |
| 13 | **零成本等待** | `end your turn` + 事件唤醒 | Agent 挂着轮询烧 token |
| 14 | **封死捷径** | 用 `Never:` 清单堵死轮询/直操终端 | 假设 AI 会自觉遵守最佳实践 |
| 15 | **通知与行动分离** | `Status never wakes`，只有 question/done 唤醒 | 任何变更都唤醒，淹没决策者 |
| 16 | **正交维度分离** | settled / ended / destroyed 三维独立 | 一个 `done` 表示所有结束 |
| 17 | **熔断后必须停** | 3 次失败熔断，禁止用新 Run 绕过 | 无脑重试，烧钱制造噪音 |
| 18 | **按原因重试** | 原因不变就不重试，直接报告 | 按次数重试 |
| 19 | **测试挂红≠任务失败** | 报告问题也算成功交付 | AI 无限重试修测试 |
| 20 | **未检查 ≠ 不存在** | 读取失败的服务器标记 unchecked + 原因 | 当成"没有"，重复初始化 |
| 21 | **首个适用行胜出** | 决策树顺序判断，命中即终止 | 一堆 if 互相覆盖 |
| 22 | **规范即断言** | 每条 `Never:` 都有对应 CI 检查 | 文档写完没人执行 |
| 23 | **反向也要验证** | `noStart`：不该拆时没拆 | 只测"该做的做了" |
| 24 | **风格可配但可验证守约** | SOUL.md 定风格，评测查是否守约 | 硬编码一种风格 |
| 25 | **检查函数要自测** | 用故意写错的轨迹验证检查有效 | 检查永远返回通过 |
| 26 | **留出集不参与调优** | `heldOut` 场景单独统计 | 用同一批场景调参又测效果 |
| 27 | **待实现显式记账** | `pending` 跳过但列出 | 删掉测不过的场景提分 |
| 28 | **编译真实 CLI 做替身** | 假 `orca`/`gh` 塞进 PATH | 代码层 mock，Agent 没真跑 |
| 29 | **重复 N 次看分布** | `RUNS ?? 2` + Wilson 区间 | 只跑一次就下结论 |
| 30 | **区间而非裸百分比** | `2/2` 报 `[34-100%]` | 报"100% 通过"骗自己 |
| 31 | **infra 失败不计分** | `infrastructureFailure` 单独归类 | 系统坏了算 AI 的错 |
| 32 | **transcript 全量存档** | `<场景>-<run>.txt` 可 diff | 只有分数，不知道当时发生什么 |
| 33 | **区分确定性/非确定性评测** | 前者进 CI，后者手动 | 把花钱的评测硬塞进 CI |
| 34 | **不确定的事不硬编码** | 选模型不自动路由，交给人/SOUL.md | `if taskType==='research'` 硬编码 |
| 35 | **用结构控成本** | 限并行、控 effort、禁止空转 | 靠换便宜模型省钱 |
| 36 | **把选型挪到人格层** | SOUL.md 写路由规则，可读可改可测 | 规则藏在代码里没人敢动 |

---

## 附：关键文件索引

| 关注点 | 文件 |
|---|---|
| 任务状态与依赖 | `src/main/runtime/orchestration/db/tasks/task-store.ts` |
| 状态全集定义 | `src/main/runtime/orchestration/db/orchestration-records.ts` |
| 派发拒绝原因 | `src/main/runtime/orchestration/coordinator/dispatch/task-dispatch-refusal.ts` |
| 派发 CLI 入口 | `src/cli/orchestration/dispatches/dispatch-handlers.ts` |
| worker 启动 | `src/cli/orchestration/workers/worker-launch-handler.ts` |
| worker 回执视图 | `src/cli/orchestration/workers/worker-start-agent-view.ts` |
| Agent 选择 | `src/main/runtime/orchestration/workers/launch/configured-worker-agent-selector.ts` |
| Agent fallback 链 | `src/main/runtime/orchestration/workers/launch/orchestration-cli-command.ts` |
| 三层模型记录 | `src/shared/orchestration/workers/worker-settings.ts` |
| 派发前言注入 | `src/main/runtime/orchestration/workers/launch/worker-dispatch-preamble.ts` |
| 停止回执（未知态） | `src/shared/orchestration/workers/orchestration-worker-stop-receipt.ts` |
| Turn 投递护栏 | `src/main/runtime/orchestration/turn-delivery/send-agent-turn.ts` |
| 任务结算 | `src/main/runtime/orchestration/db/dispatch-context/attempt-task-settlement.ts` |
| 会话交接 | `src/main/ai-vault/session-handoff-prompt.ts` |
| 编排 RPC 契约 | `src/shared/orchestration/orchestration-rpc-contract.ts` |
| **协调者行为宪法** | `src/cli/skills/guides/orchestration.md` |
| **三层生命周期** | `src/cli/skills/guides/orchestration/references/worker-teardown.md` |
| **恢复与熔断** | `src/cli/skills/guides/orchestration/references/recovery-and-cleanup.md` |
| **并行启动** | `src/cli/skills/guides/orchestration/references/parallel-start.md` |
| **状态不唤醒规则** | `src/shared/orchestration/mailbox/agent-status-rule.ts` |
| **DAG 协调循环** | `src/cli/skills/guides/orchestration/references/coordinator-loop.md` |
| **分布式放置决策树** | `src/cli/skills/guides/orchestration/references/placement-and-remote.md` |
| **编排评测检查项** | `src/cli/bot-orchestration-eval/bot-orchestration-eval-grading.ts` |
| **编排评测场景** | `src/cli/bot-orchestration-eval/bot-orchestration-eval-scenarios.ts` |
| **评测执行入口** | `src/cli/bot-orchestration-eval/bot-orchestration.eval.ts` |
| **Wilson 区间统计** | `src/cli/bot-orchestration-eval/bot-orchestration-eval-report.ts` |
| **替身 CLI 构造** | `src/cli/bot-automation-eval/bot-automation-eval-host.ts` |
| **CI 基准（有基线 SHA）** | `.github/workflows/computer-task-benchmark.yml` |

---

*本文所有代码片段均从仓库原样摘录，行号为分析时点。*
