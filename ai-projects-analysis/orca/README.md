# Orca · 并行 Agent IDE 系列

`github.com/stablyai/orca` · 源码 v1.4.214 · 开源

一个把「外部 AI 触发器 + 多 Agent 编排 + 全平台运行时」缝合到一起的 Agent IDE。
**它不是又一个 AI 编辑器**，而是「Agent 的操作系统 / 编排层」——把任意 CLI Agent 当可插拔内核。

---

## 篇目

| 篇 | 文件 | 内容 |
|---|---|---|
| 1 | [架构深度分析](架构深度分析/Orca-Agent-IDE-架构深度分析.md) | 一句话定位 · 五层解耦 · 四大技术支柱 · 核心业务流程 · AI 补齐 AI 短板 · 评测体系 · 难点权衡 · 对 AI 工程的启示 |
| 2 | [多 Agent 编排深度剖析](多agent编排/多Agent编排深度剖析.md) | 8 个业界难题 · 编排模型 · 派发机制 · Agent/模型选择 · DAG 调度 · 结果汇聚 · 4 个约束 · 设计哲学 · 评测闭环 · 可复用模式清单 |

---

## 核心看点（速览）

- **ACP 统一抽象层**：21 个方言适配器抹平 35+ Agent 的协议差异，容错式注册表 + 优雅降级
- **编排状态机**：Run/Task/Dispatch + mailbox + 决策门 + 版本化契约，`workerAbandon ≠ workerStop` 的诚实失败态
- **AI 智能体设计哲学**：`Never:` 清单封死捷径、`end your turn` 零成本等待、`~4` 并行度、熔断器、禁止幻觉
- **AI 补齐 AI 短板**：记忆纯文本化 + 代码围栏防注入、Computer Use 后台兜底、Design Mode 结构化上下文、版本匹配 skills
- **评测体系**：heldOut 留出集、pending 记账、standIn 替身 CLI、Wilson 区间统计

---

## 一句话总结

> Orca 的真正壁垒不在某一个功能，而在于它把「协议抽象（ACP）+ 进程编排（orchestration）+ 运行时抽象（本地/SSH/云VM/WSL）+ 外部事件源（connectors）+ 人类在环（review/Needs you）」这五个维度同时做到了工程化。
