# 07 · AgentScope Java 2.0：沙箱、多智能体、知识库与 Filesystem

> 系列第 7 篇。2.0 的四个「执行面」话题：**Filesystem（一套代码三种落地）→ Sandbox（隔离执行）→ 多智能体（LLM 自驱子 Agent）→ 知识库（应用层 RAG）**。

---

## 一、Filesystem：一套 Agent 代码，三种落地形态

### 1.1 为什么需要抽象

Agent 干活离不开文件：读代码、写报告、改配置、搜日志、跑 shell 命令。**naive 做法**是在工具代码里直接写死 `java.nio.file.Files`——三个硬伤：

1. **部署形态被锁死**：单机没问题；部署成 3 个副本时，副本 1 对话写的 `MEMORY.md`，副本 2 读不到
2. **安全边界不清晰**：Agent 执行 LLM 生成的 shell 命令有风险，直接在宿主机跑可能毁掉生产环境
3. **多用户数据互相污染**：SaaS 场景下 A / B 用户的记忆文件必须隔离

### 1.2 AbstractFilesystem：统一接口

```java
public interface AbstractFilesystem {
    LsResult    ls(RuntimeContext rc, String path);
    ReadResult  read(RuntimeContext rc, String filePath, int offset, int limit);
    WriteResult write(RuntimeContext rc, String filePath, String content);
    EditResult  edit(RuntimeContext rc, String filePath, String oldString, String newString, boolean replaceAll);
    GrepResult  grep(RuntimeContext rc, String pattern, String path, String glob);
    GlobResult  glob(RuntimeContext rc, String pattern, String path);
    ...
    WriteResult delete(RuntimeContext rc, String path);
    WriteResult move(RuntimeContext rc, String fromPath, String toPath);
    boolean     exists(RuntimeContext rc, String path);
}
```

- **`RuntimeContext` 是每个操作的第一个参数**——携带 userId / sessionId，是实现多租户隔离的通道
- **返回值都是结果模型而不是抛异常**（`isSuccess()` / `error()`）——**工具层把错误信息喂回 LLM，让它自己纠正**
- 静态工具 `validatePath()`：拒绝 null、空串和 `..` 路径穿越

### 1.3 三种落地形态

| 模式 | 一句话 | 有没有 shell | 典型场景 |
|---|---|---|---|
| **① 共享存储** | 文件存本地，关键路径（长期记忆/技能）路由到 Redis 等 KV | 没有 | 多副本部署、记忆共享 |
| **② 沙箱** | 文件操作和 shell 全部转发到 Docker/K8s 等隔离容器 | 有（容器内） | 执行不可信代码、保护宿主 |
| **③ 本地 + shell（默认）** | 一切发生在本地磁盘和宿主机 shell | 有（宿主机） | 单机开发、CLI 工具 |

> **切换形态不需要改任何 agent 业务代码**——只换 `.filesystem(...)` 的 spec。

---

## 二、Sandbox：把文件操作和命令执行搬进隔离环境

> **Filesystem** 解决了「agent 读写文件」的抽象问题，但**默认模式（本地 + shell）下，agent 的命令直接跑在宿主机上**——一旦接收到不可信输入、或 LLM 幻觉出 `rm -rf /`，宿主机就遭殃。

**Sandbox 的三个额外收益**：
- **执行边界**：不可信输入、可疑脚本、`rm -rf` 类命令全被容器/远程沙箱吸收
- **跨 call 恢复**：不仅会话状态能恢复，**`pip install` / `npm install` / 生成的临时文件（也就是可执行环境本身）也会被快照**，下次 call 在同一个沙箱里继续，不用重装
- **多副本友好**：多个副本服务同一个逻辑用户时，沙箱状态可共享一个 slot，任意节点都能恢复同一个 workspace

> **沙箱与文件系统是同一套 API 的两种部署形态**——agent 代码、toolkit、`AGENTS.md` 都不用改，只换 `.filesystem(...)` 的 spec。

### 2.1 DockerFilesystemSpec：Docker 沙箱的「说明书」

```java
.filesystem(new DockerFilesystemSpec().image("ubuntu:latest"))
```

它包含 4 部分：
- **`SandboxClient`**：真正「生产沙箱实例」的工厂（`DockerSandboxClient.create()` → `DockerSandbox`）——正常不用设，`options.createClient()` 自动创建；要换客户端实现（测试 mock / 复用实例）才 `.client(...)`
- **`DockerSandboxClientOptions`**：描述「容器长什么样」（**默认镜像 `ubuntu:22.04`、工作区 `/workspace`、禁网**）——还有 workspaceRoot、environment、memorySizeBytes、cpuCount、exposedPorts、network、additionalRunArgs
- **`SnapshotSpec`**：工作区快照策略
- **`WorkspaceSpec`**：工作区规格

### 2.2 五种后端

| 后端 | 适合 |
|---|---|
| **Docker** | 本地开发 / 单机 / 信任 shell |
| **Kubernetes** | 自建 K8s 集群（WorkPool / PVC 持久化） |
| **Daytona** | 通用托管沙箱 HTTP API |
| **E2B** | 通用托管沙箱 + 平台原生快照 |
| **AgentRun** | 阿里云托管沙箱（函数计算 FC 3.0） |

### 2.3 五种快照策略（SnapshotSpec）

| Spec | 何时用 | 备注 |
|---|---|---|
| `NoopSnapshotSpec`（默认） | 不持久化，容器消失就冷启动 | 本地开发 |
| `LocalSnapshotSpec(basePath)` | 单机长运行，快照存本地目录 | `{basePath}/{sessionId}.tar` |
| `OssSnapshotSpec(...)` | 多副本，OSS/S3 兼容 | 阿里云 OSS |
| `RedisSnapshotSpec` | 多副本，低延迟，小 workspace | Redis |
| `JdbcSnapshotSpec` | 多副本，已有关系型数据库 | MySQL BLOB |

**何时触发**：`stop()` 末尾调用 `doPersistWorkspace()` 把 workspace 打成 tar；`start()` 的恢复路径调用 `snapshot.restore()` 解压。

---

## 三、多智能体：LLM 自主驱动的子 Agent 模式

### 3.1 2.0 的变化

> **ASJ 2.0 彻底移除了 1.0 中 Agent 的显式编排**（`SequentialPipeline`、`FanoutPipeline`）。
> 取而代之的是 **LLM 自主驱动的子 Agent 模式**：**编排决策从「编译期」挪到了「运行期」**，由模型在推理循环中决定「要不要派子 Agent、派谁、同步还是异步」。

> 1.0 的 **Agent as Tool**（把子智能体当工具调用）**保留了下来**。

### 3.2 为什么创建子 Agent（4 个理由）

1. **上下文隔离（最核心）**——重上下文任务（读 50 个文件、全文检索）如果主 Agent 自己干，几十万 token 会塞满主线程上下文。子 Agent 在独立会话里消化，**只有最终结论回传** → 「派临时工」哲学：**干完即弃，只交报告**
2. **并行加速**——同一轮多个同步 spawn **默认并行执行**（`Toolkit parallel=true`），模型一轮发三个工具调用即可
3. **专业化与最小权限**——每个子 Agent 类型可有：专属系统提示词、更便宜或更强的模型、**收窄的工具白名单**、**ISOLATED workspace**（防写坏主工作区）、DENY 规则继承与 Plan Mode 传播（防借子 Agent 越权）
4. **设计哲学**——把编排从编译期挪到运行期：真实任务结构经常无法预知，「该拆成几步、拆给谁，只有看到任务才知道」

### 3.3 决策者是 LLM，不是代码

- **装配阶段（开发者只做这一步）**：`HarnessAgent.build()` 时只要 `!disableSubagents && model != null && !leafSubagent`，就自动挂上 `SubagentsMiddleware`，注册 `agent_spawn` 等工具，并向系统提示注入委派指南
- **运行阶段（模型决策）**：模型在 ReAct 循环里读到指南，自行判断并发起 `agent_spawn` 工具调用

**系统提示模板教的「该派」场景**：可完全隔离委派的多步任务、可并行执行的多个子任务、上下文很重的子任务。
**「不该派」场景**：几次工具调用就能搞定的小事；需要看中间步骤或中途交互的任务。

> 用户说「帮我调研 LLM agent 最新趋势」→ 模型看到自己有个 researcher 类型可用，判断「重上下文、可隔离」→ 发起 spawn。**这一切发生在运行时，开发者没写过一行「何时调用 researcher」的代码。**

### 3.4 四个阶段（声明 → 决策 → 实例化 → 回传）

| 阶段 | 触发 | 执行者 | 关键动作 |
|---|---|---|---|
| **一 声明注册** | build() | 框架 | 三来源合并 → 生成工厂（快照父配置）→ volatile 注册表 → 系统提示注入 → 注册工具 |
| **二 决策调用** | 推理循环 | LLM | 读指南 → 发起 `agent_spawn(agent_id, task, label, timeout_seconds, expose_to_user)` |
| **三 校验实例化** | 工具执行 | 框架 | 深度校验 → 注册表查找（PRIMARY 拒绝）→ 实例化（克隆父配置+声明覆盖）→ 会话隔离 → 安全传播 → 同步/异步调度 |
| **四 结果回传** | 下一轮推理前 | 框架 | 终态任务以 `<system-reminder>` 投递 → 推理成功后标记已投递 |

**阶段一的三个来源**：程序式（`builder().subagent(SubagentDeclaration)`）、文件式（`subagents/*.md`，YAML front matter）、内置（框架自动注册 `general-purpose`）。

**阶段三的校验**：嵌套深度 ≤ **`MAX_SPAWN_DEPTH=3`**；`agent_id` 必须在注册表且**非 PRIMARY**（PRIMARY 只能作主代理入口，不可被派生）；实例化 = **克隆父配置（30 余项）+ 声明覆盖**；子代理有独立 sessionId；父的 Plan Mode 只读状态与 DENY 规则传播给子代；`persistSession=true` 时句柄由 `(父会话, 类型, label)` 确定性哈希生成——**同参重入直接复用已有实例**。

**阶段三的调度：同步 / 异步**
- `timeout_seconds = 0`（异步）→ 提交 `TaskRepository`，立即返回 `task_id`
- `timeout_seconds > 0`（同步）→ 等待完成，返回结果全文
  - **超时 → 不中断执行，自动晋升为后台任务**，返回 `status: timeout_promoted + task_id`（**工作不丢失**）

**阶段四：不靠模型轮询**——`SubagentsMiddleware.onReasoning` 每轮推理前：`findPendingDeliveries` 捞出已终态未投递的任务 → 构造 `<system-reminder>` 注入本轮输入 → 单次最多聚合 **10 条**（`MAX_DELIVERIES_PER_REMINDER`）→ **推理成功后才 markDelivered**（先投递后标记，崩溃时可重推不丢）→ 未投递的在途任务以摘要列入系统提示（`MAX_TASK_SUMMARY_ENTRIES=10`）。

---

## 四、知识库：2.0 的两种方式

> **ASJ 2.0 中，1.0 的 `.knowledge()` 被彻底废弃**，取而代之两种新方式。（作者评价：「我认为大可不必这么极端……现在的 RAG 能力是真的渣」。）

### 4.1 方式一：HarnessAgent 的工作区静态知识

- **`workspace/knowledge/KNOWLEDGE.md`** 是核心领域知识文档；同目录其它文件（pdf、md、数据）是知识资产
- 注入由 `WorkspaceContextMiddleware` 完成：**`KNOWLEDGE.md` 全文注入 + `Knowledge files:` 相对路径索引列表**，包进 `<domain_knowledge_context>`
- 系统提示明确告诉模型：**这是知识导航地图**——`KNOWLEDGE.md` 已全文注入；文件清单只是索引，**需要细看就自己用文件工具读**

**几个要点**：
- **无检索、无筛选**：`KNOWLEDGE.md` 每次全量进提示词（受上下文 token 预算约束，与记忆共享 `maxContextTokens` 默认 8000）
- **多租户安全**：路径经 `WorkspaceManager` 解析，隔离作用域下每个租户有独立 knowledge 目录
- **适合放什么**：领域规则、产品术语表、固定业务约束——**小而稳定的知识**；不适合动态大库（**那是 RAG 的活**）

### 4.2 方式二：应用层 RAG

> 2.0 对 RAG 的立场一直没变：**框架把「推理-行动循环、工具、权限、持久化」做到极致，而「检索」作为应用业务逻辑的一部分由应用层自行组合。**

官方示例 `ApplicationLayerRagExample` 的三步：

```
① 检索   应用代码调用任意检索器（向量库、关键词、混合……）
② 拼提示 应用代码把检索结果格式化为带上下文的 prompt
③ 调 Agent 一个普通的 ReActAgent（无任何 RAG 配置）回答
```

> 说白了就是**自己检索知识库，然后拼到提示词中给 LLM**。

---

## 这一篇记住 4 件事

1. **Filesystem 一套代码三种形态**（共享存储 / 沙箱 / 本地+shell），切换只换 `.filesystem(...)` 的 spec。
2. **Sandbox 是「执行边界」**——不可信代码被容器吸收；**连可执行环境都会被快照**，跨 call 恢复。
3. **2.0 多智能体 = LLM 自驱子 Agent**（无 pipeline）：四阶段 + 两来源 + 超时自动晋升后台 + 结果 `<system-reminder>` 投递。
4. **知识库两种方式**：workspace 的 `KNOWLEDGE.md`（静态、全量注入）vs 应用层 RAG（自己检索自己拼）——**2.0 把 RAG 交给了应用层**。

下一篇：`08-AgentScope1.0-vs-2.0-对照总结.md`（一句话看全 1.0 → 2.0 改了什么）。
