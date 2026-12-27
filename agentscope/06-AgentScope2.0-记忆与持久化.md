# 06 · AgentScope Java 2.0：记忆、上下文与持久化

> 系列第 6 篇。2.0 **把 1.0 的 `Memory` 接口干掉了**（`@Deprecated(forRemoval=true)`）——取而代之的是**三条正交的机制**：
> **AgentState 会话态** + **两层文件化长期记忆** + **Middleware 形式的压缩/卸载**。
> 还有：**持久化与多租户**（(userId, sessionId) 槽位）、**分布式**（StateStore / DistributedStore）。

---

## 一、记忆的「三条正交机制」

> **2.0 的「记忆」不是一个单体模块，而是三条正交的机制叠加在无状态 ReAct 循环之上**：

| 机制 | 层级 | 解决什么 |
|---|---|---|
| **会话态持久化** | core（AgentState + AgentStateStore） | 同一 `(userId, sessionId)` 跨请求/跨进程/跨机器能续上 |
| **两层长期记忆** | harness | `memory/YYYY-MM-DD.md`（**日志层，只追加**）+ `MEMORY.md`（**精炼层，LLM 定期合并去重**，注入 system prompt） |
| **上下文压缩 + 大结果卸载** | harness | `ConversationCompactor` 把超长历史蒸馏成摘要；超大工具结果落盘 |

> **在 2.0 里，记忆基本不太需要用户关心**——只要在 HarnessAgent 中配了 `workspace + model`，**默认就会启用记忆**。

---

## 二、AgentState：单个会话的完整可恢复快照

| 字段 | 类型 | 说明 |
|---|---|---|
| `session_id` | String | 会话 ID（未指定自动生成 32 位 hex） |
| `user_id` | String | 用户 ID |
| `summary` | String | 滚动摘要（上下文压缩用） |
| `context` | List\<Msg\> | **对话消息历史（2.0 中记忆的权威位置）** |
| `reply_id` | String | 每轮回复的唯一标识 |
| `cur_iter` | int | 当前 ReAct 推理迭代计数 |
| `shutdown_interrupted` | boolean | JVM 关闭中断标志 |
| `permission_context` | Object | 权限模式上下文 |
| `tool_context` | Object | 工具组激活状态 |
| `tasks_context` | Object | 任务（tasks）上下文 |
| `plan_mode_context` | Object | 规划模式上下文 |

> 对比 1.0：1.0 的 Memory 只管消息列表；2.0 的 AgentState **把 5 类状态全收进来**（对话、权限、工具组、任务、计划）。

### 持久化生命周期（三段式，全自动）

配置 `.stateStore(...)`（可选 `.defaultSessionId(...)`）后，Agent 全自动完成：

1. 每次 `call()` / `stream()` 执行时，**自动 `get`** 之前保存的 AgentState
2. 每次 `call()` / `stream()` 正常/异常结束，**自动 `saveIfVersion`** 保存
3. 运行中被 shutdown 时，**hook 兜底**保存一次

---

## 三、两层长期记忆

### 3.1 两个文件

**.agentscope/workspace/ 下（按 userId/sessionId 分目录）**：

```
alice/
├── MEMORY.md                    ← 精炼层（Consolidator 定期重写）
├── memory/
│   ├── 2026-07-20.md            ← 日志层（Flush 追加）
│   └── .consolidation_state     ← 合并水位线
└── agents/memoryDemo/sessions/
    ├── demo-session.log.jsonl   ← 永不压缩的原始会话日志
    ├── demo-session.jsonl       ← 供 LLM 用的归档上下文
    └── sessions.json            ← 会话索引
```

| 层 | 文件 | 写入者 | 特点 |
|---|---|---|---|
| **精炼层** | `MEMORY.md` | `MemoryConsolidator`（整体重写）/ `MemorySaveTool`（追加） | LLM 定期合并、去重、限长；**唯一被注入 system prompt 的一层** |
| **日志层** | `memory/YYYY-MM-DD.md` | `MemoryFlushManager` | **只追加、不去重**，每次 flush 追加一个带时间戳的小节 |

**日志层的样例**：
```
## Memory Flush — 2026-10-15T11:05:15.894872Z
- 用户是软件工程师。
- 用户的本地工作区路径是 ...

## Memory Flush — 2026-10-15T11:22:01.259437Z
- 用户在本会话中两次确认了自己的姓名与职业为软件工程师……
```

> 这其实就是**用户画像**相关的东西——也就是我们前面讲过的长期记忆。

### 3.2 三次 LLM 调用

| # | 操作 | 写到哪 | 默认提示词 | 自定义 |
|---|---|---|---|---|
| 1 | **Flush**：从对话窗口提取长期事实 | `memory/YYYY-MM-DD.md`（追加） | `MemoryFlushManager.DEFAULT_FLUSH_PROMPT` | `MemoryConfig.builder().flushPrompt(...)` |
| 2 | **Consolidation**：合并日记账 | `MEMORY.md`（整体重写） | `MemoryConsolidator.DEFAULT_CONSOLIDATION_PROMPT` | `MemoryConfig.builder().consolidationPrompt(...)` |
| 3 | **Compaction**：压缩对话前缀为摘要 | 注入当前上下文 | `CompactionConfig.DEFAULT_SUMMARY_PROMPT` | `CompactionConfig.builder().summaryPrompt(...)` |

> 前两个是「长期记忆沉淀」（`MemoryConfig` 管），第三个是「上下文压缩」（`CompactionConfig` 管）。
> 三者默认共用 Agent 主模型，但 **MemoryConfig / CompactionConfig 均支持 `.model(...)` 换成轻量模型省钱**。

### 3.3 Flush 的三个触发点

1. **每次 call() 结束**（默认 `FlushTrigger.always()`，可改 `never()` / `throttled(Duration)`）
2. **压缩前提取**：`CompactionConfig.flushBeforeCompact=true`（默认），压缩前先把前缀刷入日记账
3. **溢出安全网**：模型返回 `context_length_exceeded` 时强制压缩并重试（含 flush）

**Flush 与 offload 均异步执行**（响应流 `doOnComplete` 后 fire-and-forget），**不阻塞 call() 返回**。

### 3.4 两个关键配置

**MemoryConfig（长期记忆沉淀）**：

| 字段 | 默认 | 说明 |
|---|---|---|
| `model` | null（用主模型） | flush/consolidation 专用模型（可为 "provider:model" 串） |
| `consolidationMaxTokens` | 4000 | MEMORY.md token 上限 |
| `consolidationMinGap` | 30 min | 后台合并最小间隔 |
| `dailyFileRetentionDays` | 90 | 日记账归档天数 |
| `sessionRetentionDays` | 180 | 会话 JSONL 保留天数 |
| `flushTrigger` | always() | ALWAYS / NEVER / THROTTLED(Duration) |

**CompactionConfig（上下文压缩）**：

| 字段 | 默认 | 说明 |
|---|---|---|
| `triggerMessages` | 50 | 按消息数触发（0=关） |
| `triggerTokens` | 0 | 0=动态（模型窗口 - reserved） |
| `keepMessages` | 20 | 压缩后保留的尾部消息数 |
| `keepTokens` | -1 | -1=动态；0=用 keepMessages；>0=固定 token 预算 |
| `flushBeforeCompact` | true | 压缩前先 flush |
| `offloadBeforeCompact` | true | 压缩前把原始消息落 `*.log.jsonl` |
| `truncateArgs` | 关 | 非 LLM 的工具参数截断（先截后压缩省 token） |

### 3.5 记忆文件的 scope（按 RuntimeContext 确定）

| Scope | 命名空间前缀 | 说明 |
|---|---|---|
| **USER**（默认） | `userId`（缺失回退 `sessionId`） | 同一用户所有会话共享记忆 |
| **SESSION** | `sessionId` | 每会话独立记忆 |
| **AGENT** | 无（工作区本身按 Agent 隔离） | 同一 Agent 全局共享 |
| **GLOBAL** | 无 | 同一 store 全局共享（慎用） |

---

## 四、上下文压缩（2.0 版）

**2.0 把上下文压缩做成 Middleware 插到 `onReasoning` 钩子上**，自动运行、可独立开关：

| 策略 | 处理的问题维度 | 实现 |
|---|---|---|
| **对话摘要压缩** | context 的深度（消息条数/累计 token 太多） | `CompactionMiddleware` + `ConversationCompactor` |
| **大工具结果卸载** | context 的宽度（单条 TOOL 消息太大） | `ToolResultEvictionMiddleware` |
| **上下文溢出兜底** | 模型端仍抛 `context_length_exceeded` | `HarnessAgent.recoverFromOverflow + forceCompactAndRetry` |

### 4.1 `CompactionMiddleware.onReasoning` 的流程

```
① 拆 system 与 conversation
② 动态阈值展开（resolveEffectiveConfig）
③ 交给 ConversationCompactor.compactIfNeeded(...)
④ 就地覆写 AgentState.contextMutable()
⑤ 构造新 ReasoningInput 传给下游
⑥ 未压缩透传
⑦ 任何异常 → next.apply(input)（降级）
```

### 4.2 `ConversationCompactor` 的 5 步

**第一步：两层轻量级非 LLM 预处理**
- `truncateArgs`（截断旧消息 ToolUseBlock 的大字符串参数）
- `pruneToolResults`（对旧工具结果做 **head+tail 裁剪**）
- **只改「保留窗口之外」的旧消息，近期消息不动**
- `buildPrunePreview` 是「掐头去尾」截断：**平分预算**（头部一半、尾部一半）；头部通常是 JSON/XML 起始标记/状态码，尾部是结束标记或最后几条记录；**丢弃中间冗余长列表**，用 `...(N chars pruned)...` 让模型知道被截断

**第二步：检查触发条件**
- 消息数 `triggerMessages`（默认 50）或估算 token `triggerTokens`（0=动态：`模型窗口 - reserved`；reserved 默认 20k；模型没报窗口则回退 160k）
- Token 估算用 `TokenCounterUtil`：**字符比例法（每个 token ≈ 2.5 字符）+ 固定开销**——工程估算，不是精确 tokenizer

**第三步：确定 cutoff（从哪开始丢弃旧内容）**
- 支持按消息数保留（`keepMessages`）或按 token 预算保留（`keepTokens`）
- 默认动态：`keepTokens = min(8k, max(2k, (contextWindow - reserved) * 0.25))`
- `findSafeCutoffPoint` 调整——**确保不会把 ASSISTANT 的 tool-call 和对应的 TOOL result 拆开**

**第四步：长期记忆 flush 与消息 offload（可选，在 cutoff 之前）**
- `flushBeforeCompact`：把前缀里的长期记忆刷入持久化；**失败只打警告，best-effort**
- `offloadBeforeCompact`：原始消息序列化到 JSONL 文件（存档）；失败退化为简单格式

**第五步：LLM 摘要**（`DEFAULT_SUMMARY_PROMPT`，必须含 `{messages}` 占位符）

---

## 五、持久化与多租户

### 5.1 AgentStateStore 接口

```java
public interface AgentStateStore {
    long UNVERSIONED = -1L;

    void save(String userId, String sessionId, String key, State value);
    void save(String userId, String sessionId, String key, List<? extends State> values);

    <T extends State> Optional<T> get(String userId, String sessionId, String key, Class<T> type);
    <T extends State> List<T> getList(String userId, String sessionId, String key, Class<T> itemType);

    // —— 乐观并发控制（CAS）——
    default boolean supportsVersioning() { return false; }
    default <T extends State> VersionedState<T> getVersioned(...);
    default long saveIfVersion(..., State value, long expectedVersion);

    boolean exists(String userId, String sessionId);
    void delete(String userId, String sessionId);
    Set<String> listSessionIds(String userId);
}
```

**多种实现**：

| 实现 | 模块 | 要点 | 适用 |
|---|---|---|---|
| `InMemoryAgentStateStore` | core | Map，支持版本化 | 单测、单进程 |
| **`JsonFileAgentStateStore`** | core | 目录树 + JSON/JSONL，**HarnessAgent 默认** | 本地开发、单机 |
| **`RedisAgentStateStore`** | extensions-redis | `{prefix}{user}/{sessionId}:{key}`，Lua 脚本 CAS | **多副本生产默认** |
| `MysqlAgentStateStore` | extensions-mysql | 单表 + slotId 列 + version 列 | 复用现有 MySQL |
| `PostgresAgentStateStore` | extensions-postgresql | schema `agentscope` | 复用现有 PG |
| `JdbcAgentStateStore` | extensions-jdbc | 通用 JDBC | 其他关系库 |
| `MongoAgentStateStore` | extensions-mongodb | Mongo Collection | Mongo 技术栈 |
| `OssAgentStateStore` | extensions-oss | 对象存储 | 阿里云生态 |

### 5.2 多租户：(userId, sessionId) 二元组

> **所有状态以 `(userId, sessionId)` 二元组为唯一槽位（slot）寻址。**

- `sessionId`：必填非空，标识一次会话
- `userId`：可选；`null` = 匿名/单租户（CLI、测试）；**匿名会话统一归入 `__anon__` 命名空间**（避免与名为空的用户冲突）

**各后端如何物化槽位**：InMemory → 外层 Map key=`normalizeUser(userId)`、内层=sessionId；JsonFile → 目录层级；Redis → `slotId = __anon__ 或 userId + "/" + sessionId` 拼进 key 前缀；MySQL/PG/JDBC/Mongo → `slotId` 直接作为列值。

**运行时传递**：`RuntimeContext.builder().sessionId("s1").userId("alice").build()` → `agent.call(msg, ctx)`。

---

## 六、分布式：StateStore 与 DistributedStore

**本地文件方案在分布式场景不可行**——用户两次请求可能落到不同机器。用 `stateStore` + `distributedStore` 两个参数扩展：

```java
HarnessAgent agent = HarnessAgent.builder()
        .name("assistant")
        .model(model)
        .stateStore(new MysqlAgentStateStore(dataSource))
        .distributedStore(MysqlDistributedStore.create(dataSource))
        .build();
```

### 6.1 两者区别（很关键）

> **StateStore 是 DistributedStore 的一个成员变量**（看代码就知道）。

- **`stateStore`**：把每个 `(userId, sessionId)` 的 **AgentState**（对话 context、summary、permission/tool/tasks/plan 子上下文）做持久化——**「记忆/会话状态」落盘的那一层**
- **`distributedStore`**：**「包含 stateStore 在内的一站式配置包」**，`DistributedStore` 接口共 9 个组件方法：

| 组件 | 必填 | 作用 |
|---|---|---|
| `agentStateStore()` | 是 | 会话状态持久化 |
| `baseStore()` | 是 | **工作区文件系统 KV**：`MEMORY.md`、`memory/`、`skills/`、`sessions/` 路由到共享存储（支撑 RemoteFilesystemSpec）；还兼任 subagent 注册表、周期任务门、SkillUsageStore 的后端 |
| `sandboxSnapshotSpec()` | 否 | Docker/K8s 沙箱工作区快照 |
| `sandboxExecutionGuard()` | 否 | 多副本下沙箱执行的分布式锁 |
| `messageBus()` | 否 | 收件箱消息投递 / 会话事件流（如 Redis Pub/Sub） |
| `asyncToolRegistry()` | 否 | 异步工具执行追踪 |
| `taskRepository()` | 否 | 子代理后台任务的分布式持久化 |
| `sessionTurnGate()` | 否 | 多副本下每会话轮次串行化 |
| `teamClient()` | 否 | AgentTeams 协调 |

> **配了 `distributedStore` 后无需再单独配 `stateStore`**（内部自动 `stateStore(=store.agentStateStore())`）；若同时显式调 `.stateStore(redisStore)` 和 `.distributedStore(...)`，**显式的 stateStore 优先**。

### 6.2 三种用法（从轻到全）

```java
// A：只要会话状态持久化（轻量，单机或仅状态共享）
.stateStore(RedisAgentStateStore.builder().lettuceClient(redis).build())

// B：多副本生产推荐，一行搞定 状态 + 文件 + 沙箱 + 消息总线
DistributedStore store = RedisDistributedStore.fromJedis(new JedisPooled("redis://localhost:6379"));
.distributedStore(store)
.filesystem(new RemoteFilesystemSpec().isolationScope(IsolationScope.USER))

// C：混搭 —— 状态/文件用 MySQL，锁/快照用 Redis
DistributedStore mixed = DistributedStore.builder()
        .agentStateStore(mysql.agentStateStore())
        .baseStore(mysql.baseStore())
        .sandboxSnapshotSpec(redis.sandboxSnapshotSpec())
        .sandboxExecutionGuard(redis.sandboxExecutionGuard())
        .build();
```

---

## 这一篇记住 4 件事

1. **2.0 记忆 = 三条正交**：AgentState（会话态）+ 两层文件化长期记忆（MEMORY.md 精炼 / memory/日 日志）+ Middleware 形式的压缩/卸载。
2. **长期记忆三次 LLM 调用**：Flush → Consolidation → Compaction；Flush 是异步的（不阻塞 call 返回）。
3. **多租户 = (userId, sessionId) 槽位**，userId=null 归 `__anon__`。
4. **StateStore ⊂ DistributedStore**；只做状态持久化用 `stateStore`，多副本生产用 `distributedStore`（一行搞定）。

下一篇：`07-AgentScope2.0-沙箱与多智能体.md`（Sandbox / 多智能体 / 知识库 / Filesystem）。
