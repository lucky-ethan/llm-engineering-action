# 00 · AgentScope Java 全景与导航

> **AgentScope Java（ASJ）**：阿里开源、**以 Agentic 为核心**的多智能体开发框架（Java 版）——和 Spring AI Alibaba（以 Graph/Workflow 为核心）是两条路。
>
> 本系列覆盖 **1.0** 与 **2.0** 两代。**00 是总览 + 分篇导航**；细节看各分篇。

---

## 一、一句话定位

> **1.0 是「ReActAgent 里塞满可插拔能力」；2.0 是「HarnessAgent 套中间件 + Workspace 文件即状态」。**
>
> 要「流程编排」→ Spring AI Alibaba；要「自主型 Agent」→ AgentScope Java。

---

## 二、分篇导航

### 1.0 部分（4 篇）

| 篇 | 文件 | 内容 |
|---|---|---|
| 01 | `01-AgentScope1.0-定位与ReAct主循环.md` | 定位与 SAA 对比；**ReAct 主循环**（Builder 装配、`call()` 统一契约、`doCall()` 四分支、五种终止、`summarizing()`） |
| 02 | `02-AgentScope1.0-记忆与上下文.md` | **三层记忆**（Memory / Session / LongTermMemory）；**Memory 与 Session 为什么分开**；**六级渐进式上下文压缩**（可逆卸载） |
| 03 | `03-AgentScope1.0-执行控制与Hook.md` | 流式输出、结构化输出、**超时重试**、执行控制（maxIters/中断/优雅关机）、**Hook 事件链** |
| 04 | `04-AgentScope1.0-工具链路.md` | **工具**（@Tool / AgentTool / Tool Group）、**MCP**、**RAG**（GENERIC/AGENTIC）、**Skill**、**Plan-and-Execute**、**HITL** |

### 2.0 部分（3 篇）

| 篇 | 文件 | 内容 |
|---|---|---|
| 05 | `05-AgentScope2.0-架构与核心机制.md` | **HarnessAgent**、**Workspace**（目录即配置/文件即状态）、**Middleware**（洋葱式+变换式、内置中间件清单） |
| 06 | `06-AgentScope2.0-记忆与持久化.md` | **三条正交记忆**、**AgentState**、**两层长期记忆**（Flush/Consolidation/Compaction）、**多租户槽位**、**分布式 Store** |
| 07 | `07-AgentScope2.0-沙箱与多智能体.md` | **Filesystem**（三种落地）、**Sandbox**（五后端+快照）、**LLM 自驱子 Agent**（四阶段）、**知识库**（两种方式） |

### 收口（1 篇）

| 篇 | 文件 | 内容 |
|---|---|---|
| 08 | `08-AgentScope1.0-vs-2.0-对照总结.md` | **1.0 → 2.0 对照表**、几个「为什么这样改」、迁移要点、两张骨架图、可借鉴设计 |
| 09 | `09-AgentScope2.0-进阶单项.md` | **进阶单项**：@ 路径展开 · Inbox/MessageBus · AsyncTool · Plan Mode · Skill Curator · **DistributedStore 9 组件** |
| 10 | `10-学习与方法论-AI建设思路.md` | **学习方法论 · Agent 建设思路 · 可借鉴的 6 条**（收尾） |

### 官网补充（1 篇）

| 篇 | 文件 | 内容 |
|---|---|---|
| 11 | `11-AgentScope生态栈-官网与2.1新特性.md` | **生态栈全景**（框架/记忆/评估/训练/应用）· **2.1 新特性**（Durable 三层 · SOP · TeamPipeline · ModelRouter）· Permission 决策矩阵 · RAG Service（租约/状态机）· ReMe / OpenJudge / Trinity-RFT |

---

## 三、全景一张图（2.0 视角）

```mermaid
flowchart TB
    U["用户请求<br/>（RuntimeContext: userId, sessionId）"] --> H["HarnessAgent"]

    subgraph MW["Middleware 链（替代 1.0 的 Hook）"]
        M1["onAgent"]
        M2["onReasoning"]
        M3["onActing"]
        M4["onModelCall"]
        M5["onSystemPrompt（Transformer）"]
    end

    H --> MW
    MW --> R["ReActAgent 主循环<br/>reasoning ↔ acting"]
    MW --> W["Workspace 目录<br/>AGENTS.md / MEMORY.md / memory/ / skills/ / knowledge/ / subagents/ / tools.json"]
    MW --> S["AgentState + AgentStateStore<br/>(userId, sessionId) 槽位<br/>JSON / Redis / MySQL"]
    MW --> F["AbstractFilesystem<br/>本地 + shell / 沙箱 / 远程"]
    MW --> SA["子 Agent（LLM 自驱）<br/>agent_spawn → 同步/异步"]
```

---

## 四、值得先记住的 6 条设计

1. **统一入口**：所有能力都走 toolkit + hook/middleware 同一入口，主循环对扩展透明。
2. **可逆的压缩**（1.0 offload+UUID；2.0 flush+offload）——把原文存起来而不是丢掉。
3. **状态 ≠ 消息列表**：AgentState 把对话/权限/工具组/任务/计划一起快照。
4. **持久化时机交开发者**（1.0 的 commit point），2.0 升级为按 call 自动 + CAS。
5. **目录即配置，文件即状态**（2.0 Workspace）——改人设不用改代码。
6. **编排从编译期挪到运行期**（2.0 子 Agent 自驱）——决策权真的交给模型。

---

## 五、系列说明

- 1.0 基于 **1.0.12**；2.0 内容以目录为准（2.0 为当时快照版）。
- 2.0 中 `Hook`、`Memory`、`SkillBox`、`.knowledge()` 均被 `@Deprecated`/移除——**从 1.0 迁移看 `08` 的迁移要点表**。
