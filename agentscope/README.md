# AgentScope Java · 学习总结

> 阿里开源的多智能体（Multi-Agent）开发框架 **AgentScope 的 Java 版**（下称 ASJ），**以 Agentic 为核心**——和 Spring AI Alibaba（以 Graph/Workflow 为核心）是两条路线。
> 覆盖 **1.0** 与 **2.0** 两代，另补一篇**官网生态栈与 2.1 新特性**。与 `know-engine`（RAG 知识库）、`travel-agent`（Agent）、`fine-tuning`（微调）平级。

## 目录

| 篇 | 文件 | 内容 |
|---|---|---|
| 00 | `00-AgentScope-全景与核心特性.md` | **总览 + 分篇导航** |
| 01 | `01-AgentScope1.0-定位与ReAct主循环.md` | 定位与 SAA 对比 · ReAct 主循环（四分支/五终止/summarizing） |
| 02 | `02-AgentScope1.0-记忆与上下文.md` | 三层记忆 · Memory/Session 为什么分开 · 六级压缩（可逆卸载） |
| 03 | `03-AgentScope1.0-执行控制与Hook.md` | 流式/结构化/超时重试/执行控制/Hook |
| 04 | `04-AgentScope1.0-工具链路.md` | 工具/MCP/RAG/Skill/Plan/HITL |
| 05 | `05-AgentScope2.0-架构与核心机制.md` | HarnessAgent · Workspace · Middleware |
| 06 | `06-AgentScope2.0-记忆与持久化.md` | 三条正交记忆 · AgentState · 两层长期记忆 · 多租户 · 分布式 |
| 07 | `07-AgentScope2.0-沙箱与多智能体.md` | Filesystem · Sandbox · 子 Agent 自驱 · 知识库 |
| 08 | `08-AgentScope1.0-vs-2.0-对照总结.md` | 1.0 → 2.0 对照表 · 迁移要点 · 收口 |
| 09 | `09-AgentScope2.0-进阶单项.md` | **进阶单项**：@ 路径展开 · Inbox/MessageBus · AsyncTool · Plan Mode · Skill Curator · DistributedStore 9 组件 |
| 10 | `10-学习与方法论-AI建设思路.md` | **学习方法论 · Agent 建设思路 · 可借鉴的 AI 建设**（收尾） |
| 11 | `11-AgentScope生态栈-官网与2.1新特性.md` | **官网补充**：生态栈全景（框架/记忆/评估/训练/应用）· 2.1 新特性（Durable 三层 · SOP · TeamPipeline · ModelRouter）· Permission 决策矩阵 · RAG Service · ReMe / OpenJudge / Trinity-RFT |

## 一句话记住 ASJ

> **1.0 是「ReActAgent 里塞满可插拔能力」；2.0 是「HarnessAgent 套中间件 + Workspace 文件即状态」。**
>
> 一条主线：**把能力通过同一入口（toolkit + hook/middleware）插进 ReAct 主循环**——框架做的是「统一事件模型 + 可插拔能力」，模型做的是「自己决定下一步」。

## 与仓库其他内容的关系

| 关系 | 文档 |
|---|---|
| 多智能体系统拆解（对照） | `../travel-agent/` |
| RAG 知识库（ASJ 的 RAG 是应用层） | `../know-engine/` |
| 训练框架（同是「用框架而不是手写」） | `../llm-training-study/` |
