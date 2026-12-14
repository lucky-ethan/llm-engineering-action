# Multica · 团队协作平台系列

`multica-ai/multica` · v0.2.0

一个「团队共享工作区 / 系统记录」型的 AI 协作平台：Agent 像同事一样认领工单、交接、评审。
和 Orca（个人 Agent IDE / 编排器）是**两条赛道**。

---

## 篇目

| 篇 | 文件 | 内容 |
|---|---|---|
| 1 | [Orca vs Multica 对比](Orca-vs-Multica-多智能体平台对比.md) | 一句话结论 · 定位差异 · 架构对比 · 任务模型 · 派发机制 · 智能路由 · 8 个设计哲学对比点 · 各自短板 · 怎么选 · 两边各抄什么 |

---

## 核心看点（速览）

- **服务端队列 + daemon 认领**：`FOR UPDATE SKIP LOCKED` 并发认领，部分唯一索引保证 `(issue, agent)` 串行
- **Squad 团队模型**：leader + members + 角色 + 交接模式（leader 回退 / direct 直连）+ 交接护栏
- **ReasonCode 19 种原因码**：区分「等」还是「不等」，每个拒绝原因配不同修复处方
- **issueworkflow**：状态 → handler 映射，状态机驱动指派

---

## 一句话总结

> Orca 解决「**并行生产的工程问题**」，Multica 解决「**团队协作的组织问题**」。要同时具备两者的产品，目前还不存在。
