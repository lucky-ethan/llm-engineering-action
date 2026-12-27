# 11 · AgentScope 生态栈与 2.1 新特性（官网补充）

> 前面 1~10 篇讲的是 **AgentScope Java 这个框架**（1.0 → 2.0 两代）。
> 这一篇补的是**官网（agentscope.io / docs.agentscope.io / java.agentscope.io）上、前面没覆盖的东西**：
> **它不只是一个框架，是一整个生态栈**；以及 **2.0 之后到 2.1 又长了哪些东西**。

---

## 一、先纠正一个印象：AgentScope 不是一个库，是一个栈

官网（`agentscope.io`）的定位：**「The open-source stack for developing, evaluating, hosting, and evolving agents」**——
从框架、运行时、记忆、评估、微调、到现成应用，围绕 Agent 全生命周期铺开。按官网分组：

```mermaid
flowchart TB
    subgraph F["Agent 框架 / 运行时"]
        F1["agentscope（Python 核心）"]
        F2["agentscope-java（JVM）"]
        F3["agentscope-typescript"]
        F4["agentscope-go（在路上）"]
    end
    subgraph I["智能与进化（记忆 / 评估 / 训练）"]
        I1["ReMe — 记忆（Remember Me, Refine Me）"]
        I2["OpenJudge — 评估 + 奖励（50+ graders）"]
        I3["Trinity-RFT — 强化微调"]
        I4["TuFT — 多租户微调"]
        I5["skills — 技能库"]
    end
    subgraph A["Agent 与 Playground"]
        A1["QwenPaw — 个人 AI 助手"]
        A2["PawFriends — Agent 社交"]
        A3["DojoZero — 实时数据预测"]
        A4["Agent Teams — 多 Agent OS"]
    end
    subgraph D["开发体验"]
        D1["agentscope-studio — 可视化"]
        D2["agentscope-samples — 示例"]
    end
```

**关键认知：你已经很清楚「框架」这一格（00~10 篇），但「智能与进化」这一格是空白**——而这格恰好是 2.0 之后增长最快的方向（记忆、评估、训练闭环）。

---

## 二、2.0 之后到 2.1 又长了什么（对标你 05~09 的 2.0 快照）

你 00~10 篇写的是 **2.0 快照**；官方 Python 仓库 news 已经走到 2.1 线，新增了这些：

| 新增 | 是什么 | 对应你哪篇 |
|---|---|---|
| **SOP（标准作业程序）** | 把多步任务拆成**有固定顺序、每步有独立校验器**的里程碑；`SOP`/`SOPStep`/`SOPEngine`/`SOPRunState` | 没覆盖（新的编排范式） |
| **TeamPipeline** | leader agent 把任务分派给成员 agent | 对应 07 的多智能体 |
| **ModelRouterMiddleware** | 为每条回复选合适的 chat 模型 | 没覆盖 |
| **RealtimeAgent（实时语音）** | 语音/文本共用同一会话历史；WebRTC | 没覆盖 |
| **语音 profile / cloning** | 保存的声音、声音克隆 | 没覆盖 |
| **`TeamPipeline` + SOP Service** | SOP 可以存进 agent service、在线签核 | 服务层 |

### 2.1 的 Java 版还多了「三层架构」（来自 java.agentscope.io/v2.1.0-beta2）

```mermaid
flowchart TB
    L1["Durable（持久化执行）<br/>任务跨请求/跨节点续跑 · Brain-Hands · Turn/Checkpoint"] --> L2["Harness（驾驭）<br/>Context · Subagents · Skills · Planning"] --> L3["Agent Loop（主循环）<br/>Reason → Act → Observe"]
```

- **Durable**：任务在请求结束或进程退出后**还能继续**；worker 挂了换个 worker 从 checkpoint 接手；**Brain** 驱动 agent，**Hands** 在资源所在处执行工具。
- **Harness**：让上下文聚焦当前步骤、支持计划追踪、**Skill 复用流程**、子 Agent 委派。
- **Agent Loop**：reason → 调工具 → 观察 → 再决定。

> **对照你 05 篇**：当时 2.0 是「HarnessAgent 只是加了 middleware 的编排层」；**2.1 把它抬成三层，Durable 成了一个独立的一等公民**——这是从「框架」向「运行时」的进化。

---

## 三、新东西里最值得看的一个：SOP

这是 2.1 里**跟你工程思路最贴**的一个。文档原话：

> 「把多步任务拆成**固定顺序的里程碑**，每个里程碑**必须被接受**才进下一个。」

**组件**：`SOP`（定义，无状态）/ `SOPStep`（一个「执行者干活 + 可选校验者判定」的步骤）/ `SOPEngine`（驱动：按顺序走、消耗尝试预算、把人工回答路由回停下的步骤）/ `SOPRunState`（可存盘可恢复）。

**两问判断该不该做成 SOP**（文档原话）：
- 不跑就知道有几步、谁做？——不是就不是 SOP。
- 做完**真的有人检验**吗？——没有就不该单独成一步。

**两种执行者**：
- `executor` 干活；
- `verifier` 只判定（**不写**）；通过 `handover`（结构化输出）交接。

**关键规则**（值得记）：
- **只有 handover 在步骤间传递**，文件和对话不传——**「给一个没见过你工作的人写交接」**。
- **拒绝会清空 handover、把 message 退回执行者**，带上第几次尝试；达到 `max_attempts`（默认 3）则整步 + 整个 run 失败。
- **判定必须是 verifier 的角色，不能另做一个步骤**——否则拒绝只会重跑一次判定，结论一样直到预算耗尽。
- `SOPPhase`：PENDING / RUNNING / AWAITING / COMPLETED / FAILED。
- **park & resume**：步骤停在工具确认或外部执行 → `AWAITING`，`reply_stream` 结束；答案回来再续。（`UserConfirmResultEvent` / `ExternalExecutionResultEvent` / `UserInterruptEvent`）
- `SOPRunState` 可 `model_dump_json()` 存、再 `model_validate_json()` 恢复（**哪怕另一个进程**）。

> **为什么这和 know-engine / 你的一般工程思路贴**：**「干活的人」和「判定的人」分开**、**交接只有结构化 handover**、**拒绝要有预算**——这套表述你之前在 RAG 评测、答案审核里也是同一个思路（执行 + 独立 reviewer）。**SOP 把这个思路产品化了。**

---

## 四、之前没写的两个 2.0 细节（官网文档比 00~10 细）

### 4.1 Permission 系统：一份「决策矩阵」

你 09 篇讲了 Plan Mode（`onActing` 确定性拒绝），但官网的权限系统比它完整。**每个工具调用走 6 个决策点、从上到下第一个决定性答案生效**：

| 决策点 | DEFAULT | ACCEPT_EDITS | EXPLORE | BYPASS | DONT_ASK |
|---|---|---|---|---|---|
| ① Deny 规则命中 | DENY | DENY | DENY | DENY | DENY |
| ② Ask 规则命中 | ASK | ASK | ASK | ASK | DENY |
| ③ 只读快捷路径 | ALLOW | ALLOW | ALLOW | ALLOW | ALLOW |
| ④ 工具 `check_permissions` | ALLOW/DENY/safety ASK | 同上 + 工作目录编辑→ALLOW | 跳过 | ALLOW/DENY（跳过 safety ASK） | 同上但任何 ASK→DENY |
| ⑤ Allow 规则命中 | ALLOW | ALLOW | 跳过 | ALLOW | ALLOW |
| ⑥ Fallback | ASK | ASK | DENY | ALLOW | DENY |

**亮点（你之前没写）**：
- **只读快捷路径是「按每次调用事实判定」的**，不是工具静态标记——`git status` 过、写文件的 bash 不过、带注入风险的命令**永远不当只读**。
- **`safety ASK`（`bypass_immune=True`）不能被 allow 规则静默**。
- **一句总结**：**规则先 deny→ask→allow，`Deny/Ask 在所有模式都生效`**。

### 4.2 RAG Service（deploy 层）vs RAG 库模式（building-blocks 层）

你 07 篇写的是「知识库（应用层 RAG）」，官网把它分成了**两层**：

| 层 | 是什么 |
|---|---|
| **库模式**（`/building-blocks/rag`） | 原子接口：parser / chunker / vector store / `RAGMiddleware` |
| **服务层**（`/deploy/rag`） | 多租户、可分布的 RAG 服务，包在 `create_app` 之上 |

**服务层能抄的工程点**（和你 know-engine 的入库状态机/补偿是同一个母题）：
- **上传和索引用消息总线解耦**：上传只写 blob + 记 `pending` + 推 `index_tasks`；worker 订阅 → 取租约 → 解析 → 分块 → 嵌入 → 写向量库 → `ready`。
- **单进程 / 分布式同一套代码**（`enable_index_worker` 切）。
- **租约 + CAS 防重入**：worker 用存储层 CAS 抢租约；租约 90s、心跳 45s 续期；长文档不超时。
- **sweeper 安全网**：过期租约或长期 `pending` → 重新入队。
- **状态机**：`pending → parsing → chunking → indexing → ready`，异常 → `error`；错误写进记录可见、**blob 与记录不自动删**。
- **幂等删除**：向量库 → 记录 → blob 顺序。
- **一条一致性**：上传与检索用**同一个知识库句柄**（`KnowledgeBaseService.search` → `KnowledgeBase.search` → 与 `RAGMiddleware` 完全同一路径）——**「用 /search 调试等价于复现 agent 推理时看到的内容」**。

> 这一条对你特别有用：**它和 know-engine 的「文档状态机 + 补偿任务」是同一套东西**——不同团队各自独立长出了「租约 + 心跳 + 过期重派」这套。

---

## 五、生态里其他三个「智能与进化」项目（官网一句话版）

| 项目 | 官网定位 | 一句话 |
|---|---|---|
| **ReMe**（v5） | **从记忆基础设施到上下文层** | 记忆**存成文件**（Markdown）+ 向量，按你授权的对话更新摘要；有 **Linux 风格 shell**（`reme shell`）可以直接 `grep` 原文；`remefs://` 路径；可经 CLI / MCP / HTTP 接入，**不同 agent 共享同一工作区** |
| **OpenJudge** | **评估 + 质量奖励框架** | **50+ 生产级 grader**（Agent 生命周期 / 工具调用 / 多模态 / 代码 / 数学）；可零样本生成 rubric、数据驱动建评估器、训专属 Judge；**与 LangSmith/Langfuse 对接**，**把评估转成奖励信号接 VERL**；**PawBench：同一组 150 个 Agent 任务跑遍多个 (模型 × Harness) 组合**，分两条轴看 |
| **Trinity-RFT** | **强化微调框架** | 拆成 **Explorer（采样）/ Trainer（更新）/ Buffer（数据）** 三件套；支持同步/异步、on/off-policy、离线/在线；**可直接训练 AgentScope 写的 agent**；内置几十种算法（PPO/GRPO/DPO/SFT/CHORD/REC…）；基于 verl/FSDP/Megatron-LM/vLLM/Ray |
| **TuFT** | 多租户微调平台 | 多人共享一套基础设施、通过统一 API（Tinker SDK 兼容）微调本地 LLM；**不用自己有 GPU**（Modal / Lambda / HF Jobs 按量） |

> 这几个只做「知道有这个东西」的定位——**不展开**，因为它们和你仓库里的 `fine-tuning/` 是两回事。

---

## 六、这一篇的结论

1. **AgentScope 不是一个框架，是一个栈**：框架（多语言）→ 记忆/评估/训练 → 应用 → 工具，**你之前 10 篇只覆盖了「框架」这一格**。
2. **2.1 把 Durable 抬成独立一层**（Durable → Harness → Agent Loop）——从「框架」向「运行时」进化。
3. **SOP 是 2.1 最值得看的新东西**：「执行者 / 校验者分开 + 只传 handover + 拒绝有预算」——把你工程里「执行 + 独立审核」的思路产品化了。
4. **Permission 决策矩阵 + RAG Service 的租约/状态机**，是官网比 00~10 更细的两处；后者和 know-engine 的补偿任务同源。
5. **生态里 ReMe/OpenJudge/Trinity-RFT** 是「智能与进化」那一格——尤其 **ReMe（文件即记忆 + remefs shell）** 和 **OpenJudge（评估转奖励）** 值得记住。
