# AgentScope Java · 学习总结

> 阿里开源的多智能体（Multi-Agent）开发框架 **AgentScope 的 Java 版**（下称 ASJ），**以 Agentic 为核心**——和 Spring AI Alibaba（以 Graph/Workflow 为核心）是两条路线。
> 与 `know-engine`（RAG 知识库）、`travel-agent`（Agent）、`fine-tuning`（微调）平级。

## 目录

| 篇 | 文件 | 内容 |
|---|---|---|
| 00 | `00-AgentScope-全景与核心特性.md` | 全景：定位与 SAA 对比 · ReAct 主循环（四分支/五终止/summarizing）· 三层记忆 · 六级上下文压缩 · Hook · 工具/MCP/RAG/Skill · HITL/Plan-and-Execute · 可借鉴设计 |

## 一句话记住 ASJ

> **「以 Agentic 为核心」**——不是「编排一个工作流」，是「让 Agent 自己决定下一步」。
> 框架做的事只有两件：**统一事件模型（Hook）** + **把能力（工具/记忆/RAG/Skill/Plan）通过同一入口插进 ReAct 主循环**。

## 与仓库其他内容的关系

| 关系 | 文档 |
|---|---|
| 多智能体系统拆解（对照） | `../travel-agent/` |
| RAG 知识库（ASJ 的 RAG 是框架级抽象） | `../know-engine/` |
| 训练框架（同是「用框架而不是手写」） | `../llm-training-study/` |
