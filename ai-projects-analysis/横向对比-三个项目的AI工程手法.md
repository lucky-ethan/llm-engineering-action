# 横向对比：三个项目的 AI 工程手法

> 三篇项目分析各自独立，这篇把三者拉到**同一张表**上对照：
> 它们在「状态机、幂等、并发、安全、评测、记忆、调度」这些**AI 系统的公共命题**上各自做到什么程度、
> 用了什么机制、谁更狠。
>
> 对照对象：**Orca**（并行 Agent IDE）· **Multica**（团队协作平台）· **Mem0**（AI 记忆层）

---

## 0. 一句话定位

| | Orca | Multica | Mem0 |
|---|---|---|---|
| 赛道 | 多 Agent **编排**（个人） | 多 Agent **协作**（团队） | AI **记忆**（能力） |
| 它回答的问题 | 一个人怎么让多个 Agent 并行干活 | 一个团队怎么让 Agent 像同事一样认领/交接 | AI 怎么长期记住并检索 |
| 核心隐喻 | **IDE / 操作系统** | **团队工作台 / 系统记录** | **记忆层** |
| 核心对象 | 会话 / worktree / dispatch | Issue / Squad / 成员 | 记忆 / 实体 / 关系 |
| 后端 | TypeScript（Electron 主进程） | Go + PostgreSQL | Python（可插拔后端） |
| 规模 | ~45 万行 | ~116 万行 Go + ~80 万行 TS | ~3.25 万行 Python |

---

## 1. 主对比表：八个公共命题 × 三个项目

| 命题 | Orca | Multica | Mem0 |
|---|---|---|---|
| **① 状态机** | 三层**正交**状态：settled / ended / destroyed（各管各的） | Issue 状态 → handler 映射（状态机驱动指派） | 记忆无生命周期状态机；只有 TTL `expiration_date` |
| **② 幂等 / 重复防护** | `operationId` 幂等重放 + `runtimeFence` 单调递增 + `expectedEpoch` | **DB 层**：部分唯一索引 `(issue_id, agent_id)` ≤1 pending | **内容层**：md5 哈希去重（批内 + 跨批） |
| **③ 并发正确性** | 应用层 fencing + `admitting()` 提交前二次检查 | `FOR UPDATE SKIP LOCKED` 并发认领 | 无并发 problem（单条写入管道） |
| **④ 安全 / 注入防御** | `bot-memory-fences`（代码围栏识别）+ `Never:` 清单 | 权限/私有边界（`SECURITY.md`） | prompt 硬约束（5 类 No-XXX）+ 整数映射防幻觉 |
| **⑤ 评测** | heldOut 留出集 + pending 记账 + **Wilson 区间** + standIn 替身 | 没看到独立评测体系（偏平台） | **约束式评测**：top_200 budget + 三维指标（准确/成本/延迟）+ 开源可复现 |
| **⑥ 记忆** | `SOUL.md` / `MEMORY.md` 纯文本 + 围栏防注入 | 没看到（偏 issue 上下文） | **专业记忆层**：ADD-only + 多信号融合 + 实体图 |
| **⑦ 派发 / 调度** | **push**：协调者 LLM 主动 `worker-start` | **pull**：服务端队列 → WebSocket 唤醒 → daemon `claim` | 无派发（检索是同步函数） |
| **⑧ 成本控制** | 限并行 `~4` + `--effort` + `end your turn` 零成本等待 | `max_concurrent_tasks` 限流 | **token efficiency**：<7k tokens/query vs full-context 25k+ |

---

## 2. 三个「幂等 / 重复」设计的本质差异

这是三观最不同、也最值得体会的一处：

```
Orca   →  幂等键（operationId）+ 运行时代际（fence/epoch）
           把「同一次操作」当作可重放的幂等事务

Multica → 数据库唯一约束（部分唯一索引）
           把「重复本身」在 DB 层就变成不可能——写不进去

Mem0    →  内容哈希（md5）
           把「同一事实」在入库时就识别为重复——不产生重复数据
```

**一句话**：Orca 管「重试不重复执行」；Multica 管「重复入队不可能」；Mem0 管「重复内容不重复存」。

---

## 3. 三个「诚实」的设计哲学

三个项目在**「不装懂、不瞎猜、说清楚边界」**这一点上惊人地一致：

| 项目 | 诚实的体现 |
|---|---|
| **Orca** | `unconfirmed` 明确承认「我无法证明它停了」；`workerAbandon ≠ workerStop`；benchmark 主动说「是托管平台数据」 |
| **Multica** | `ReasonCode` 19 种原因码区分「等一等就好」和「永远等不好」；`runtime_offline ≠ runtime_unusable` |
| **Mem0** | 评测分数标注 ±1 分置信区间；BEAM 10M 的弱项**公开承认是全领域未解**；benchmark 标「托管版数据，OSS 预期方向相似数值不等」 |

**共同的底层信条**：

> **不指望 AI / 模型自觉做对，用结构（schema / 约束 / 流程）把正确性落到不会出错的地方。**

---

## 4. 各自的「独门绝技」

| 项目 | 最值得抄的一个设计 | 为什么 |
|---|---|---|
| **Orca** | `end your turn` 零成本等待（+ 事件唤醒） | 解决多 Agent 系统最大的资源浪费：空闲期 token 消耗 |
| **Multica** | Squad 团队模型 + 交接护栏（3 轮/24h 强制回退 leader） | 给「Agent 团队」一个可治理的组织结构，防止无限交接 |
| **Mem0** | 「阈值先于融合」+ 自适应归一化分母 | 挡住「字面命中但语义无关」的噪音，知识库 RAG 最常踩的坑 |

---

## 5. 如果要把三者组合起来用

它们不是互斥的，可以**按层叠**：

```
用户入口（Slack/Linear/…）
   └── Orca 负责「编排」：派发 → 并行 → 汇聚 → 人审
        └── Multica 负责「协作」：issue/工单流、Squad 认领
             └── Mem0 负责「记忆」：把每次协作沉淀成可检索的长期记忆
```

**按赛道选**：

| 你的场景 | 看谁 |
|---|---|
| 一个人用多个 Agent 并行写代码 | **Orca** |
| 一个团队要让多个 Agent 像同事一样领工单 | **Multica** |
| 要让 AI 长期记住用户/对话 | **Mem0** |
| 要做 RAG 知识库 | **Mem0**（尤其是排序融合） |

---

## 6. 一句话总结

> **Orca 把 AI 当「不可靠进程」管（fencing / 幂等 / 正交状态）**；
> **Multica 把 AI 当「同事」管（issue / squad / 队列 / DB 约束）**；
> **Mem0 把 AI 当「记忆的容器」管（提取 / 融合 / 去重）**。
> 三者殊途同归：**不确定的决策交给可读文本（prompt/md）去约定，确定的机制用代码/数据库去保证。**

---

## 附：各项目深入文档

| 项目 | 深入阅读 |
|---|---|
| Orca | [架构深度分析](orca/架构深度分析/Orca-Agent-IDE-架构深度分析.md) · [多 Agent 编排深度剖析](orca/多agent编排/多Agent编排深度剖析.md) |
| Multica | [Orca vs Multica 对比](multica/Orca-vs-Multica-多智能体平台对比.md) |
| Mem0 | [记忆层深度设计分析](mem0/Mem0记忆层深度设计分析.md) · [RAG 排序融合借鉴](mem0/RAG与知识库排序-借鉴Mem0.md) |
