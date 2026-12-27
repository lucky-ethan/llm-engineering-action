# 04 · AgentScope Java 1.0：给 Agent 加能力 —— 工具 / MCP / RAG / Skill / Plan / HITL

> 系列第 4 篇。**所有能力都走「toolkit + hook list」同一入口插进 ReAct 主循环**——
> 这条「统一入口」是 ASJ 可扩展性的根，也是它和「每个能力各自造轮子」的区别。

---

## 一、工具集成：两种定义方式

**① 注解式**（最简单）：
```java
@Tool(name = "get_time", description = "获取当前时间")
public String getTime(@ToolParam(name = "zone", description = "时区") String zone) { ... }
```
- 返回值可以是 `String` / `Mono<String>` / `ToolResultBlock` / 任意可 JSON 序列化对象

**② 实现 `AgentTool` 接口**（更灵活）：
```java
public interface AgentTool {
    String getName();
    String getDescription();
    Map<String, Object> getParameters();   // JSON schema
    default Map<String, Object> getOutputSchema() { return null; }
    Mono<ToolResultBlock> callAsync(ToolCallParam param);
}
```
- 接口式让你**手动构造 schema**，可以做动态 schema；`getOutputSchema()` 主要用于 **MCP 工具**

**内置工具**：`ReadFileTool/WriteFileTool`、`ShellCommandTool`、`SubAgentTool`（把子 Agent 当 tool）、多模态工具、`McpTool`、**`SchemaOnlyTool`**（`callAsync` 直接抛 `ToolSuspendException`——让模型知道工具存在但不执行，**用来实现 HIL / 外部审批**）

**工具组（Tool Group）**：把工具按功能分组，**只有 active 状态对模型可见**（权限控制 / 场景切换 / 减少 LLM 可见工具数）。注册时 `.group("file_ops")`，运行时 `updateToolGroups` 激活/停用。

**ToolExecutionContext**：不想让模型决策的参数（当前用户信息、数据库连接、Session 上下文）走执行上下文注入。

---

## 二、MCP 接入

- ASJ 实现的是 **MCP Client** 端
- **`McpClientBuilder.create(name)`** 支持三种传输：**StdIO**（子进程 stdin/stdout）、**SSE**、**Streamable HTTP**（新版推荐）
- `buildAsync()` 内部：创建 transport → 建立连接 → `initialize` → `tools/list` → 包装成 `McpClientWrapper`
- **三个实现**：`McpAsyncClientWrapper`（推荐，响应式）、`McpSyncClientWrapper`（阻塞）、**`HigressMcpClientWrapper`**（对接 Higress AI 网关，鉴权/限流/路由/可观测下沉网关）
- 注册：`toolkit.registerMcpClient(mcpClient).block()` —— 遍历 `listTools` 的每个 tool 创建 `McpTool` 并注册，**和本地工具在 ToolRegistry 里一视同仁**

---

## 三、RAG：三个核心抽象 + 两种模式

**三个核心抽象**（整个 RAG 子系统由它们驱动）：
- **`Knowledge`** 接口只有两个方法：`addDocuments(List<Document>)` / `retrieve(query, RetrieveConfig)`
- **`Document`**：`id / metadata / embedding / score / vectorName`；**metadata 里装的是 ContentBlock（TextBlock/ImageBlock）** → 文本与图片共用一条 RAG 管线
- **`RetrieveConfig`**：`limit`（top-k 默认 5）、`scoreThreshold`（默认 0.5）、`vectorName`、`conversationHistory`

> 换底座只要换实现（`SimpleKnowledge` → `BailianKnowledge` / `DifyKnowledge`），Agent 代码不动。内置支持百炼、Dify、RAGFlow。

**两种 RAG 模式**（`RAGMode` 枚举）：

| 模式 | 触发方 | 注入位置 | 适合 |
|---|---|---|---|
| **GENERIC** | 框架（每次推理前自动） | `inputMessages` 末尾追加 user 消息（`GenericRAGHook`） | FAQ / 知识助手，每条都查 |
| **AGENTIC** | LLM 自己决策 | 作为 `retrieve_knowledge` 工具的结果回灌 | 多技能 Agent，RAG 是诸多工具之一 |
| **NONE** | — | — | 关掉 |

**GenericRAGHook 的一个细节**：检索失败 `onErrorResume` 返回原 event——**失败兜底，不打断主流程**。

---

## 四、Skill

**数据模型 `AgentSkill`**：`name` / `description`（决定 LLM 何时触发）/ `skillContent`（指令）/ `metadata` / `resources`（path→content）/ `source`

**六种创建方式**：直接构造、Builder、**从 Markdown 解析（推荐）**、从 ZIP 加载、Repository 模式（文件系统 / classpath / git / **MySQL** / **Nacos**）

**`SkillBox`（运行时管理中心）**：`registerSkill` / `getSkillPrompt()`（**生成全部技能的 XML 目录 prompt**）/ `registerSkillLoadTool()`（注入 `load_skill_through_path` 工具）/ `setSkillActive` / `deactivateAllSkills`（每次 call 开始重置）/ `syncToolGroupStates` / `uploadSkillFiles`

**注入方式**：`SkillHook` 在 `PreReasoningEvent` 阶段把 `skillBox.getSkillPrompt()` **合并进 system message**。

---

## 五、Plan-and-Execute：单 Agent 自驱模型

**两种范式对比**：
- **双 Agent（LangGraph）**：Planner 出 plan → Executor 执行 → 完不成回 Planner 重规划。优点职责清晰，缺点**状态在两个 Agent 之间穿梭、prompt 上下文冗长**
- **单 Agent 自驱（ASJ）**：同一个 ReActAgent 既能调规划工具又能调执行工具——**LLM 自己决定什么时候建计划、推进、改、收尾**

> ASJ 选后者，**代价是 prompt 工程要更精细，收益是统一了 ReAct 主循环**——没有特殊的 plan/execute 阶段，所有动作都还是 reasoning↔acting。

**一行开启**：`.enablePlan()`

**`PlanNotebook`**：`planToHint`（默认 `DefaultPlanToHint`）/ `storage`（默认内存，生产可换 DB）/ `maxSubtasks` / **`needUserConfirm`（默认 true：plan 创建后必须等用户说 go）** / `keyPrefix`（同 session 多 PlanNotebook 共存）

**10 个工具（4 组）**：生命周期（`create_plan` / `finish_plan` / `view_historical_plans` / `recover_historical_plan`）、结构修改（`update_plan_info` / `revise_current_plan`）、子任务执行（`update_subtask_state` / `finish_subtask` / `view_subtasks`）、状态查询（`get_subtask_count`）

**hint 的 5 种状态**（`DefaultPlanToHint`）：`NO_PLAN`（要不要建计划）→ `AT_THE_BEGINNING`（把第 0 个子任务置 IN_PROGRESS）→ `WHEN_A_SUBTASK_IN_PROGRESS`（推进 / 收尾 / 改 plan）→ `WHEN_NO_SUBTASK_IN_PROGRESS`（把下一个置 IN_PROGRESS）→ `AT_THE_END`（`finish_plan` 收尾）

> **关键**：hint 包在 `<system-hint>` 里、作为 USER 消息**临时追加到 inputMessages 末尾**——**不写回 memory**（每次 `prepareMessages()` 重建消息列表）。所以 LLM 每轮 reasoning 都能看到 plan 的当前进展。

---

## 六、Human-in-the-Loop（HITL）

**核心问题一句话**：怎么在全自动的 ReAct 循环里，**安全地插入一个「暂停—等用户—继续」的缝隙**。

**「安全」二字**：暂停后 memory 里可能留着**没填 result 的 ToolUseBlock**，下一次调用必须能恢复，**不能让模型看到悬空状态**。

**两种时机**：
- **敏感动作前确认**：Hook 监听 `PostReasoningEvent`，发现要调 `delete_file` / `send_email` → `e.stopAgent()` → Agent 返回带 **ToolUseBlock（未执行）** 的 Msg
- **关键动作后确认**：Hook 监听 `PostActingEvent`，工具已跑完但不满意 → 同样 `stopAgent()`

**应用层恢复**：
```java
Msg resp = agent.call(userMsg).block();
while (resp.hasContentBlocks(ToolUseBlock.class)) {
    showPendingToUser(resp);
    if (userClickYes()) resp = agent.call().block();           // 无参 → 继续跑 acting
    else                resp = agent.call(buildCancelMsg(resp)).block(); // 注入伪 result
}
```

**兜底策略 `PendingToolRecoveryHook`**（priority=10，最先跑）——解决「应用层忘了恢复怎么办」：
- 输入为空（用户在用 `agent.call()` 恢复）→ **不管**
- **输入里已有 ToolResult（应用层自己处理过）→ 不管**
- 否则 → **注入合成 error result**，避免崩溃

> **只在「用户没按规则恢复」时才兜底**——不越权干预正常的恢复流程。

---

## 这一篇记住 4 件事

1. **工具两种定义**：`@Tool` 注解 / `AgentTool` 接口；Tool Group 控制可见性；`SchemaOnlyTool` 是 HIL 的底座。
2. **MCP 客户端三种传输**；注册后与本地工具一视同仁。
3. **RAG 两个抽象**（Knowledge/Document/RetrieveConfig）+ 两种模式（GENERIC / AGENTIC）。
4. **HITL = stopAgent → 暂停 → 用户确认 → call() 续跑**；`PendingToolRecoveryHook` 兜底，**只在用户没按规则恢复时才管**。

下一篇：`05-AgentScope2.0-架构与核心机制.md`（2.0 怎么做了另一套）。
