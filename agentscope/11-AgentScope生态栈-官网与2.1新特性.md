# 11 · AgentScope 官网深挖：2.1 的机制 + 生态栈

> 基于官网（agentscope.io / docs.agentscope.io / java.agentscope.io）整理：
> **2.1 的四个机制（Durable / Context / Permission / RAG Service）+ 生态栈的全貌**。
> 写「它怎么运作、有哪些数字、和 2.0 差在哪」。

---

## 一、先给全貌：AgentScope 是一个栈，不止一个框架

官网把整个项目分成四组：

```mermaid
flowchart TB
    F["① Agent 框架 / 运行时<br/>Python 核心 · Java · TypeScript · Go(在路上)"]
    I["② 智能与进化<br/>ReMe(记忆) · OpenJudge(评估+奖励)<br/>Trinity-RFT(强化微调) · TuFT(多租户微调) · skills"]
    A["③ Agent 与 Playground<br/>QwenPaw · PawFriends · DojoZero · Agent Teams"]
    D["④ 开发体验<br/>agentscope-studio · agentscope-samples"]
    F --> I --> A
    F --> D
```

**这一篇的落点**：既讲 2.1 的机制（在①「框架/运行时」里），也把②「智能与进化」这一组讲清。

---

## 二、2.1 相对 2.0 的根本变化：多了一层「Durable」

2.0 的骨架是 **HarnessAgent + Workspace + Middleware**。2.1 在它**上面又加了一层**，这层的定位说得很清楚——**「谁在请求结束/进程退出之后继续把任务做完」**。

### 2.1 三层，各回答一个问题

| 层 | 回答的命题 | 入口 |
|---|---|---|
| **Agent Loop** | 一次调用内：reason → act → observe → answer | `ReActAgent.builder()` → `call/streamEvents` |
| **Harness** | **跨调用**：用 workspace / skills / plans / memory / subagents 把上下文带过去 | `HarnessAgent.builder()`，`RuntimeContext` 传身份 |
| **Durable** | 请求**结束后**：排队、等人审批、换实例、给客户端一个可控任务 | `session.submit(...)` → 回去一个 `Turn ID` |

> 判断法：**「问一句——请求结束或进程退出之后，谁把任务做完？」** 答「没人」→ 用 Agent Loop/Harness；答「要有个东西接着做」→ 用 Durable。

### 2.1 的五个身份：Session / Thread / Turn / Run / Step

这是 Durable 的全部骨架，**理解这张表就理解了它**：

| 对象 | 范围与职责 | 该记哪个 ID |
|---|---|---|
| **Session** | 一个业务对话（命名空间内），有一个主 Thread 和公开时间线 | `sessionId`（用工单/会话号）→ 客户端能重开会话 |
| **Thread** | 一个**钉死的 Agent 定义** + 持续上下文 + **FIFO 队列**；**同 Session 里多个 Thread 可并发** | 主对话用 `main`，独立工作/子 agent 用独立 `threadId` |
| **Turn** | 一次**持久接纳**的任务（可跨多轮、可恢复） | `turnId`（观察、审批、取消都靠它） |
| **Run** | 一次**实际的 Agent 调用**（别的实例接管后是**新 Run**，但**同一个 Turn**） | `runId`（看这次调用/模型用量） |
| **Step** | 一个 Run 里的一步（模型请求 / 工具调用 / 结果应用） | `runId + stepId` 定位某次中断 |

```mermaid
sequenceDiagram
    participant App as 应用
    participant Session as Session
    participant Turn as Turn（持久任务）
    participant Brain as Brain（模型驱动）
    participant Hands as Hands（工具执行）
    participant Store as SessionBackend

    App->>Session: createSession(工单号)
    Session->>Turn: submit(requestId, 输入)
    Turn->>Store: 记录 accepted 任务
    Store-->>Brain: 就绪 Turn 被认领
    Brain->>Brain: 推理 → 产生工具调用
    Brain->>Store: 提交「工具意图 + 检查点」
    Brain->>Hands: 路由到资源所在处执行
    Hands-->>Brain: 返回结果（或在原处等待恢复）
    Brain->>Turn: 写回结果
    Turn-->>App: 返回 turnId（可进展/审批/取消）
```

**几条最关键的规则**：
1. **恢复只保留 Session / Thread / Turn 的身份；换实例会新建 Run、新建 Step，不会新建「用户任务」。**
2. **查历史/查状态永远不启动 Agent**（查询不产生副作用）。
3. Thread 隔离≠共享资源隔离：**共享文件、凭据、沙箱要显式配置访问控制**，闭线程也不会串行化共享写。

### Brain–Hands：工具在哪执行，而不是在哪调用

| 角色 | 干什么 | 可以部署在哪 |
|---|---|---|
| **Brain** | 抢到就绪 Turn，驱动 Agent、做模型调用、写检查点 | 多个 Brain 共享 PostgreSQL 做故障切换 |
| **Hands** | 在**工具的「资源所在处」**执行工具 | 可以放在私网/专用算力 |

**为了什么**：一个需要跑半小时的测试脚本，**不该在模型服务旁边执行**；Brain 记录「工具意图 + 检查点」、Hands 在授权的环境里跑——换 worker 还能接着等结果或取回已记录的结果。**开始可以都在一个进程里 + SQLite，生产再拆 Brain/Hands。**

### 恢复边界：几种情况下怎么接上

- **Brain 租约过期** → 兼容实例接管**同一个 Turn**；模型直连时未提交的响应可能重生成，**已完整记录的响应可复用**。
- **给 Hands 的工具**：Brain 把「工具意图 + 原生检查点」一起提交；接手的实例**按原执行 ID** 等结果或取回结果。
- **不可验证的结果**（比如退款已发但回执丢了）→ **保持 `UNKNOWN`**，先去支付方查原交易；**只有对方按同一 ID 幂等时重提才安全**。
- **审批**：把工具权限设为 `ASK`；第二天主管回来用 `turn.pendingInteractions()` 找到原请求，`turn.respond(...)` 交回决定；**等待期间 Agent 调用可以被释放**。
- **fork**：从某个已确认的检查点 fork 一个新 Thread 试另一条路——**「fork 之前的支付依然生效」**（这句很关键：**不是回滚**）。

---

## 三、Harness 的上下文管理

**一次模型请求的输入是怎么拼出来、超了怎么办**——这是 2.0 里最工程的一块。

### 3.1 一次请求的输入组装顺序（五步）

1. 恢复已提交的工作状态 + 接新输入
2. hook / middleware 准备输入
3. Harness 组装：**task/plan 状态** + **`contextSource`（业务上下文源）** + **workspace 材料** + **conversation** + **工具 schema**（schema 也占预算！）
4. **预算测量与裁剪**（在 final reasoning boundary）：
   - 先 **offload 超大工具结果**
   - 还超 → **移除可选 memory 材料 → 可选 knowledge → 其他可选来源**
   - 算出「固定材料 + 工具 schema」后的对话余量 → **做对话缩减（compaction / pruning / 参数截断）**
   - 把 task/plan 状态投影进去
   - 校验 **tool-call/result 配对** + 整体预算
   - 还超 → 抛 `ContextBudgetExceededException`
5. 校验通过 → 提交候选历史改动 + 发请求

```mermaid
flowchart TB
    A["① 恢复已提交的工作状态 + 接新输入"] --> B["② hook / middleware 准备输入"]
    B --> C["③ Harness 组装<br/>task/plan + contextSource + workspace + conversation + 工具 schema"]
    C --> D{"④ 预算够吗？"}
    D -->|"够"| G["投影 task/plan 状态"]
    D -->|"超了"| E["先 offload 超大工具结果<br/>> 80,000 字符"]
    E --> E2{"还超？"}
    E2 -->|"否"| G
    E2 -->|"是"| E3["移除可选 memory → knowledge → 其他可选来源"]
    E3 --> F["对话缩减<br/>compaction / pruning / 参数截断"]
    F --> G
    G --> H{"校验 tool-call/result 配对 + 整体预算"}
    H -->|"还超"| X["抛 ContextBudgetExceededException"]
    H -->|"通过"| I["⑤ 提交候选历史改动 + 发请求"]
```

**消息排列默认顺序**：`System → skill catalog → conversation → transient state → references`。
**一个细节**：如果这个顺序会让 Assistant 消息落在最后，Harness 会**把 catalog 挪到 conversation 之后**，保证最后一条是 User 消息。

**另一个细节（缓存）**：稳定的 System 来源合并成**一个 text block**；易变的框架状态（session facts / subagent 状态）**尾随在第二个 block**，标记 `SYSTEM_CACHE_PREFIX_BLOCKS`——这样**不变的前缀仍能被 Anthropic 显式缓存 / 自动前缀缓存命中**。

**材料注入位置表**（这段很值得抄）：

| 材料 | 模型里的位置 |
|---|---|
| 指令、AGENTS.md、session/subagent 事实 | **System** |
| 可用 skills（`<available_skills>`） | **仅本次请求的 User 消息**（通常在 conversation 之前） |
| 用户输入 + 历史动作（工具结果） | Conversation |
| 当前任务 / PLAN-BUILD 模式 / 计划路径 | **临时的 USER 消息**（task 投影） |
| 当前业务状态 | conversation 之后的**临时 User 材料**（`ContextBlock.runtime`） |
| 支撑文档、MEMORY.md、knowledge | Reference USER 材料 |

**一条硬性约束**：这些「临时材料（catalog / task state / runtime state / reference）」**都是按当前请求渲染、不写入持久对话历史**；而且 **动态块不能创建 System 指令**；`instruction` 只用于受信任的应用配置。
还有句很对的提醒：**`TASK_STATE` / `RUNTIME_STATE` 这些标签只表明来源和用途，不代表授权、也不隔离不可信指令**——**权限由 permission system 单独判**。

### 3.2 三个默认开启的「削峰手段」+ 一套数字

**① Tool-result Offload**（默认开，下一次推理前执行）
- 超大文本**写进 workspace 文件**，上下文里**替换成 head/tail 预览 + 路径**；
- 默认阈值 **80,000 字符**、预览 **首尾各 2,000 字符**、路径 `large_tool_results`；
- **写入失败就不会用损坏指针替换原文**（这点很稳）；
- **只 offload 文本**，图片/音频等非文本块保持原位置顺序；
- 豁免：内置 `read_file` / `write_file` / `edit_file` / `memory_search` / `memory_get` 标了 `@Tool(evictable=false)`。

**② Compaction（对话压缩）**（默认开）
- 触发：**50 条消息**，或「对话 token 额度」；
- **尾部保留**：额度 **25%**，限制在 **2,000–8,000 tokens**，且不超过可用对话预算的一半；
- 压缩前**先尽量抽取长期记忆**（`flushBeforeCompact=true`，best-effort）；
- **轻量裁剪**（可在压缩内默认开启）：聚合裁剪旧工具输出，**保护最新 40,000 tokens 的工具输出**，至少要有 20,000 可裁 tokens 才做；
- **参数截断**默认**关**（要显式开 `truncateArgs`），触发 25 条消息或 40,000 估算 tokens，保护最新 20 条；
- **摘要内容**：会话意图、用户偏好与纠正、每条真实用户消息、决策、产物、命令与错误、待办、当前工作；**仍生效的约束保留用户原始措辞**；
- **替换条件**：仅当**摘要完整且确实更小**才替换对话——被拒则保留已执行的轻量裁剪；
- **最新消息永远原样保留**，请求不会退化成只剩摘要；
- **压缩只改对话列表，不改单独存的 task / plan / permission 状态**。

**③ Provider Overflow 恢复**：估算器无法精确预测计费 → provider 报 overflow 时，**已启用的压缩强制生成更小对话并重试该请求一次**（保留输出约束、以已执行工具的结果继续）。

```mermaid
flowchart LR
    A["模型请求"] --> B{"provider 报 context overflow？"}
    B -->|"没报"| Z["正常返回"]
    B -->|"报了"| C["强制生成更小对话<br/>（用已启用压缩）"]
    C --> D["重试该请求一次<br/>保留输出约束 + 已执行工具结果"]
    D --> E{"还失败？"}
    E -->|"是"| F["错误向上传播"]
    E -->|"否"| Z
```

**预算数字**（这一段最能说明「工程化」到哪）：
- 输出预留：模型窗口的 **1/8**，上限 **4,096**
- 安全余量：窗口的 **2%**，各项至少 1 token
- 未知窗口：用 **64,000 token 输入 fallback**；若仍溢出，**记住 provider 报错里的窗口**替换后续 fallback（会学习！）
- 工作区 `maxContextTokens` 默认 **8,000**（只限材料准备，**不是**最终请求预算）

### 3.3 `contextSource`：业务上下文源（「每次请求前都该读」的信息）

```java
agentBuilder.contextSource("change-record", request -> Mono.just(List.of(
    ContextBlock.runtime("status", "Change 42: export fix under investigation"),
    ContextBlock.reference("format", "Export columns: date, account, amount"))));
```

- **注册/构造时不调用**，**请求准备时加载一次**，同次预算与渲染复用；
- **下一次推理准备会重新加载**（含 fallback/recovery 的新准备）；
- 默认超时 **5 秒**；失败默认**让准备失败**，可选 `OMIT`；
- **`OMIT` 不复用旧数据、也不会自动告诉模型这个源挂了**（要自己返回 unavailable block）；
- 源**串行执行**（延迟会累计）；
- `ContextBlock` 可 `.required()`（防被预算驱逐）、`.withPriority(20)`、`.withRevision("v7")`；
- `ContextRequest` 给 `agentId/userId/sessionId/callId/purpose`，**不暴露可变 AgentState，身份不构成授权**。

### 3.4 `ContextManifest`：一次请求「抽了什么、丢了什么」的诊断

- 每次 `agent.call()` 可能多步推理 → **每步一个 manifest**；
- `items()` 里能找到某块但回答仍忽略 → **问题在内容/指令**；
- **缺项看 `transforms()`**：`omitted_for_budget:source/xxx` = 被预算丢掉；`source_unavailable:...` = 源挂了；
- `validation` 有 `passed / budget_exceeded / invalid_tool_pairs / state_conflict / build_failed`；
- **`validation=passed` 只表示准备通过，不代表 provider 成功了**（这句很清醒）；
- `agent.threadJournal(ctx)` 可以看历史会话，与 session/turn/run 关联；**manifest 不能重放完整 prompt**。

### 3.5 Task / Todo 投影：任务状态在压缩后还活着

- `enableTaskList()` → `todo_write` 更新 `TaskContextState`；**每次请求用当前完整 Todo receipt**，缺失就从状态重建；
- **Todo 状态在对话压缩后仍存活**（因为它是独立状态，不是对话）；
- `includeRequirements()` / `includeVerificationResults()` **默认都关**；
- `VerificationService.verify` 记录「一次有界检查」；
- 注意：**这些状态都不会自动宣告任务完成——判定归应用所有**。

---

## 四、Permission 系统：一份可抄的「决策矩阵」

官网的权限系统**是一整个矩阵**。**每个工具调用从上到下走 6 个决策点，第一个决定性的答案生效**：

| 决策点 | DEFAULT | ACCEPT_EDITS | EXPLORE | BYPASS | DONT_ASK |
|---|---|---|---|---|---|
| ① Deny 规则命中 | DENY | DENY | DENY | DENY | DENY |
| ② Ask 规则命中 | ASK | ASK | ASK | ASK | **DENY** |
| ③ 只读快捷路径 | ALLOW | ALLOW | ALLOW | ALLOW | ALLOW |
| ④ 工具 `check_permissions` | ALLOW/DENY/safety ASK | 同上 + 工作目录编辑→ALLOW | **跳过** | ALLOW/DENY（跳过 safety ASK） | 同 ④ 但任何 ASK→DENY |
| ⑤ Allow 规则命中 | ALLOW | ALLOW | **跳过** | ALLOW | ALLOW |
| ⑥ Fallback | ASK | ASK | **DENY** | ALLOW | DENY |

**三个最精妙的点（原文）**：
1. **只读快捷路径是「按每次调用的事实」判的**——不是工具静态标记：`git status` 过、会写文件的 bash 不过、**带注入风险的命令永远不当只读**。
2. **`safety ASK`（`bypass_immune=True`）不能被 allow 规则静默**（安全 ASK 一票否决）。
3. **规则顺序 deny → ask → allow**；**Deny/Ask 在所有模式都生效**；`DONT_ASK` 模式里「ask 规则变成 DENY」——因为没人可答。

```mermaid
flowchart TB
    S["工具调用进来"] --> D1{"① Deny 规则命中？"}
    D1 -->|"是"| DENY["DENY"]
    D1 -->|"否"| D2{"② Ask 规则命中？"}
    D2 -->|"是"| ASK["ASK（DONT_ASK 模式下 → DENY）"]
    D2 -->|"否"| D3{"③ 只读快捷路径？"}
    D3 -->|"是"| ALLOW["ALLOW"]
    D3 -->|"否"| D4{"④ 工具 check_permissions"}
    D4 -->|"safety ASK（bypass_immune）"| ASK
    D4 -->|"ALLOW / DENY"| R4["ALLOW / DENY"]
    D4 -->|"PASSTHROUGH"| D5{"⑤ Allow 规则命中？"}
    D5 -->|"是"| ALLOW
    D5 -->|"否"| F["⑥ Fallback：DEFAULT→ASK · EXPLORE/DONT_ASK→DENY · BYPASS→ALLOW"]
```

---

## 五、RAG Service：把「上传 + 索引」用一条消息通道解耦

官网把 RAG 分**两层**：库模式（`/building-blocks/rag`，原子接口）和服务层（`/deploy/rag`，多租户可分布）。

```mermaid
flowchart TB
    U["上传文档"] --> API["API（路由）"]
    API --> BLOB["流式写 Blob（不经内存）"]
    API --> DB["持久化 pending 记录"]
    DB --> BUS["消息总线<br/>index_tasks"]
    BUS --> CONS["索引消费者（订阅 · 批量拉）"]
    CONS --> W["index worker<br/>取租约 → 解析 → 分块 → 嵌入 → 写向量库 → ready"]
    W --> VS[("向量库")]
    SW["sweeper（API 进程）"] -->|"过期租约 / 长期 pending → 重新入队"| BUS
    REM["/search 查询"] --> KS["与 worker 同一知识库句柄<br/>KnowledgeBaseService.search → KnowledgeBase.search"]
    KS --> VS
```

**核心设计就一句：用消息总线完全解耦「上传」和「索引」。**
上传是**毫秒级同步**路径，索引是**异步、可重试、可分布**路径——两者只通过总线上的 `index_tasks` 这**一条通道**交互，所以**同一套代码既能单进程跑 Quick Start，又能跨主机横向扩展**。

**四个角色**：API（发布任务）· 索引消费者（订阅、批量拉取）· index worker（跑完整流水线）· **sweeper（始终在 API 进程，重派卡住的任务）**。

**三条路径**：
1. 上传：route → **流式写 blob** → 记 `pending` → 推一个索引任务 → **HTTP 立即返回**（请求内不解析不嵌入）
2. 索引：消费者订阅 → 批量拉 → worker 跑：**租约 → 解析 → 分块 → 嵌入 → 写向量库 → ready**
3. 自愈（API 进程）：sweeper 扫过期租约/长期 `pending` → **重新入队**

**状态机**：`pending → parsing → chunking → indexing → ready`，任意阶段异常 → `error`。
**重试**：有编辑权限可 `POST .../retry` 用已存源重新索引 `error` 文档（返回 202 后再轮询）。

**容错（这套和 know-engine 的补偿任务同源）**：
- **租约 + CAS 防重入**：worker 用存储层 CAS 抢租约——重复入队/多 worker 竞抢只会执行一次；
- **租约 90s、心跳 45s 续期**（长文档不超时）；
- **竞态检测**：心跳发现租约被抢 → **立即取消流水线**，避免和新持有者双写向量库；
- **幂等删除**：向量库 → 记录 → blob 顺序；
- 错误写进记录可见，**blob 与记录不自动删**（供排查）。

**一条一致性承诺**：上传与检索**用同一个知识库句柄**，`KnowledgeBaseService.search → KnowledgeBase.search` 与 `RAGMiddleware` **完全同一路径**——**「用 /search 调试检索，等价于复现 agent 推理时看到的内容」**。

**性能坑**：解析器默认在**事件循环线程**上跑；引入 CPU 密集型解析器（PDF/PPT）**必须**传 `parser_executor=ProcessPoolExecutor(...)`，否则单进程部署时会阻塞 API 自身。

---

## 六、生态里的「智能与进化」组（②那一格）

这三个不需要展开，但要知道定位：

| 项目 | 官网定位 | 一句话机制 |
|---|---|---|
| **ReMe 5** | 从记忆基础设施到**上下文层** | 记忆**存成 Markdown 文件** + 向量；**有 `reme shell`（Linux 风格，直接 grep 原文）**；`remefs://project/...` 路径；按授权会话更新摘要；经 CLI / MCP / HTTP 接入，**不同 agent 共享同一工作区** |
| **OpenJudge** | **评估 + 质量奖励框架** | **50+ 生产级 grader**（Agent 生命周期 / 工具调用 / 多模态 / 代码 / 数学）；可**零样本生成 rubric**、数据驱动建评估器、训专属 Judge；对接 LangSmith/Langfuse；**把评估转成奖励信号接 VERL**；**PawBench**：同一组 150 个 Agent 任务跑遍多个 (模型 × Harness) 组合，**分两条轴看**——`Agent 表现 = f(模型, Harness)` |
| **Trinity-RFT** | 强化微调框架 | **Explorer（采样）/ Trainer（更新）/ Buffer（数据）** 三件套；同步/异步、on/off-policy、离线/在线；**能直接训练 AgentScope 写的 agent**；内置几十种算法（PPO/GRPO/DPO/SFT/CHORD/REC…）；基于 verl/FSDP/Megatron-LM/vLLM/Ray |

---

## 七、三句话带走

1. **2.1 多了一层 Durable**——「请求结束后谁把任务做完」；五个身份里 **恢复只保留 Turn、换 Run**。
2. **Harness 的上下文是「组装 + 预算 + 削减」三步**——数字很实（80k 字符 offload、50 条触发压缩、窗口 1/8 输出预留、2% 安全余量、未知窗口 64k fallback）。
3. **Permission 的 6 决策点矩阵 + RAG Service 的租约状态机**，可以直接当设计查表用——前者管「一次工具调用怎么判」，后者管「上传到可检索怎么补」。
