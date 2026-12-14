# Controller 层与 RAG 主流程 · 切分规则

> 本文聚焦三块：**① Controller 接口层**（谁暴露了什么、怎么流转）**② RAG 主流程**（改写→路由→检索→Rerank 的设计与工业级手段）**③ 文档切分规则**（各种切分器到底怎么切）。
> 写法：讲设计与流程，不堆代码；关键处给出**业内通用做法**与**本项目的实现手段**的对比。

---

## 一、Controller 全图：两条链路各自从哪进入

一共 11 个 Controller。按职责分三大类：

```mermaid
flowchart TB
    subgraph 面向用户的
        C1[ChatController<br/>/chat/** 对话主入口]
        C2[ChatConversationController<br/>/chat/conversation 会话管理]
        C3[ChatMessageController<br/>/chat/message 消息管理]
        C4[ChatFeedbackController<br/>/feedback 点赞点踩]
        C5[AuthController<br/>/auth 登录]
        C6[QaCacheController<br/>/qa-cache 回答缓存运营]
    end
    subgraph 面向知识库管理的
        D1[KnowledgeDocumentController<br/>/api/document 文档与版本]
        D2[KnowledgeSegmentController<br/>/api/segment 分段]
    end
    subgraph 面向调试与数据集的
        R1[RagModuleController<br/>/ai/module 各模块单点测试]
        R2[演示接口<br/>/know/engine 基础用法演示]
        R3[DatasetController<br/>/dataset 问答数据集生成]
    end
```

### 1.1 ChatController —— 对话的唯一入口

只有 4 个接口，而且**极其薄**：

| 接口 | 作用 |
|---|---|
| `POST /chat/send` | 流式对话主入口，返回 `text/event-stream`，**userId 从登录态取**，不接收前端传入 |
| `GET /chat/list` | 当前用户会话列表 |
| `GET /chat/messages` | 会话消息列表 |
| `DELETE /chat/{id}` | 删会话（连带消息） |

关键设计：`send` 只做一件事——拿 userId、调 `ChatApplicationService.chat(...)`，把 `ChatSource.USER_WEB` 传进去。**所有编排逻辑都在 Service 里，Controller 不写业务。**

> 为什么重要：`chat()` 还支持另一个入口（企业内部 IM 机器人回调，来源是 `STAFF_DING`），两者代码完全相同。把来源做成枚举传进来，是让「同一个流程服务多个渠道」的标准写法。

### 1.2 KnowledgeDocumentController —— 文档与版本的生命周期

这是**最重的一个 Controller（324 行）**，也是入库链路的操作台。把它的接口按阶段排一下，就能看出整个文档处理流程：

```mermaid
flowchart LR
    subgraph 上传
        U1[POST /upload<br/>新文档]
        U2[POST /upload-version<br/>上传新版本]
    end
    subgraph 版本
        V1[GET /versions/{docId}<br/>版本列表]
        V2[POST /switch-version<br/>切换版本]
        V3[POST /deactivate-version<br/>版本失效]
        V4[POST /activate-version<br/>版本生效]
    end
    subgraph 处理
        P1[POST /split/{documentId}<br/>手动触发切分]
        P2[GET /data/{docId}<br/>预览动态表数据]
    end
    subgraph 查询管理
        Q1[GET /page · /list · /{id}]
        Q2[DELETE /{id} · /batch]
    end
    U1 --> V2 --> P1
```

几个值得注意的设计点：

- **版本管理的完整闭环**：上传新版本 → 切换版本 → 失效/生效。`switch-version` 的动作是「清理当前版本的分段和向量，恢复目标版本的文件URL和状态，状态置为 CONVERTED 等待重新切片」——**每个版本的状态是独立的，不是覆盖**。
- **`deactivate-version` 与 `activate-version` 是一对开关**：失效是「清理 ES 向量、把分段降级」；生效是「把 STORED 分段重新 embed 写入 ES」。
- **`split` 接口注释写明「手动触发，正常流程由事件驱动自动执行」**——这是设计意图的明确表达：手动接口用于调试/补偿，主流程不依赖它。
- **`upload` 在 Controller 外侧做了异常处理**：`@ExceptionHandler(IllegalArgumentException.class)` → 返回 409，用于「内容重复」这类业务异常。
- **文件类型用 `tableName` 等可选参数区分**，还有 `knowledgeBaseType`（DOCUMENT_SEARCH / DATA_QUERY）用来判定「这是普通文档还是数据查询类文档」。

### 1.3 KnowledgeSegmentController —— 分段（片段）的 CRUD

只有一个值得讲的点：**`PUT` 更新时禁止直接改父分段**。

```
existing.getSkipEmbedding() == 1 → 抛异常「父分段不支持直接修改，请修改对应的子分段」
```

因为父分段的文本是由子分段「拼」出来的（下面切分规则会讲），直接改父分段会和子分段的元数据失同步。**这是「父分段的文本来源唯一」这条约束在接口层的强制。**

### 1.4 RagModuleController —— 每个模块都能单独测

`/ai/module` 下 6 个接口，每个对应一个 RAG 环节：

| 接口 | 测试什么 |
|---|---|
| `/router` | 查询路由：给一个 query 看路由到哪些 retriever |
| `/testTransformer` | 查询改写：看改写后的 query |
| `/testRetriever` | 完整检索链（改写 + 检索 + 流式回答） |
| `/testPromptRouter` | 意图识别 → 该用哪套提示词 |
| `/testPromptRouter1` | 提示词注入：把资料塞进提示词长什么样 |
| `/testReranker` | 精排：给一组文档看打分排序 |

**这个类的价值不在业务，在「可测试性」**——RAG 的每一环都能单独拆出来验证，不用整条链跑一次才知道哪里不对。很多项目把整个 RAG 做成一个黑盒 Service，出问题只能靠日志猜；这个项目把每个可调参的环节都暴露成了独立入口。

`DatasetController` 也值得一提：它**完全复用正式对话主流程**（`chatApplicationService.doChat`）来生成问答对，只是 `ChatSource` 用了非网页来源、并且过滤掉进度/引用等控制事件。**「用生产链路生成评测数据」**，保证数据集和真实行为一致，而不是另写一套。

---

## 二、RAG 主流程：从一次提问说起

### 2.1 全链路时序

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as ChatController
    participant S as ChatApplicationService
    participant Q as QA缓存
    participant I as 意图识别
    participant R as RAG管道
    participant M as 大模型

    U->>C: POST /chat/send
    C->>S: chat(userId, content, conversationId, USER_WEB)
    S->>S: 建会话(无id时) + 异步生成标题
    S->>S: 落库 user/assistant 占位消息
    S->>Q: lookup(问题)
    alt 命中缓存
        Q-->>S: 直接返回缓存答案
    else 未命中
        S->>U: [PROGRESS] 正在识别您的意图...
        S->>I: chat(conversationId, 问题)
        I-->>S: related / intent / entities
        S->>S: 清空本会话记忆缓存
        alt related = false
            S->>M: 通用对话(不走RAG)
        else related = true
            S->>R: ragChat(带意图与实体)
            Note over R: 改写→路由→检索→聚合→精排→生成
            R-->>U: 进度 / 引用 / 卡片 / token
        end
    end
    S->>U: [DONE]:conversationId
```

### 2.2 查询改写（Query Transformation）

**问题**：用户原话往往不适合直接做向量检索——太长、有错别字、缺上下文、有指代。

**做法**：用一个 LLM 按 **5 类策略**产出**一个**改写后的 query：

| 策略 | 解决什么 |
|---|---|
| 简洁化 | 删语气词、去重复、疑问句转陈述句 |
| 抽象化 | 「踩刹车吱吱响」→「车辆刹车异响故障排查」 |
| 错别字 | 「保羊周期」→「保养周期」，拼音错字 |
| 实体标准化 | 口语/昵称 → 标准车型名（示例以通用词代替） |
| 上下文补全 | 用历史对话补全「保险什么时候到期」的车型/保单 |

**实现细节**：

- 改写结果通过**虚拟线程异步回写**数据库（`chat_message.transform_content`），**失败不影响主流程**。
- **改写只返回 1 个 query**（源码里能看到旧逻辑被注释——曾返回「改写 + 原 query」两个，后来砍成一个）。原因：双份检索放大噪音和成本。
- 改写上下文 = `query.metadata().chatMemory()`，并且**过滤掉带工具调用请求的 AI 消息**，只保留纯文本对话。
- 改写 prompt 里有 **8 个 Input/Output 示例**，要求「不需要改写则原样输出」。

> **业内通用做法**：查询改写（Query Rewriting）有三大流派——**Rule-based**（固定模板）、**LLM-based**（同义扩展、HyDE 假设性文档、Step-back）、**Multi-query**（生成多个查询再合并）。本项目是 **LLM-based 单查询** 路线，特点是「多策略融合到一个结果」而不是生成多个 query。
> **取舍**：Multi-query 召回更全但成本翻倍、噪音更多；单查询快且干净，但会丢失一部分召回率。这里选了干净。

### 2.3 查询路由（Query Routing）

**问题**：一个知识引擎有三类数据——**文档**（语义检索）、**关系库**（结构化查询）、**图谱**（关系推理）。问「我的保险还有多久到期」去查文档是错的；问「发动机异响」去查 SQL 也是错的。

**做法**：LLM 判断「该走哪一路」，输出策略名 + 理由 + 置信度。

```mermaid
flowchart TB
    Q[改写后的 query] --> J{LLM 判断}
    J -->|relational_db| SQL[Text2SQL]
    J -->|graph_db| CY[Text2Cypher]
    J -->|knowledge_base| KV[向量 + 全文]
    J -->|解析失败 / 未知策略| ALL[降级: 全路都查]
    SQL -->|空 / 异常| FB1[回退向量检索]
    CY -->|空 / 异常| FB2[回退向量检索]
```

**三个关键设计**：

1. **路由 Prompt 的判断标准写得很具体**，不是「结构化数据走 SQL」这种泛泛而谈，而是点明：
   - 关系库：涉及**用户个人拥有的车辆信息**（发动机号、下次保养时间、里程）、明确的时间范围、数值比较、聚合
   - 图库：关注**关系/路径/连接性/层级**，出现「谁的发动机是」「A 和 B 什么关系」「最短路径」「影响链」
   - 文档：语义相似、模糊匹配

2. **路由失败降级为「全部召回」**，不是返回空——宁可多查，不可漏查。

3. **降级方向是不对称的**（最值得学的一点）：
   - 图查询失败 → **回退文档检索合理**：图里查的是「关系」，同一信息在文档里通常也有描述
   - 结构化查询失败 → **回退文档检索是错的**：查的是用户私有数据，文档里没有；退过去只会得到「如何查询某记录」的说明书

> **业内通用做法**：路由一般有三档——**默认查全部**（最简单）、**规则路由**（按关键词/类型）、**LLM 路由**（本项目）。LLM 路由最灵活，但有延迟和成本；所以配上「失败降级全部」兜底。

### 2.4 混合检索（Hybrid Retrieval）

**问题**：单一路径召回不全——向量擅长语义近似、漏精确术语；全文擅长精确匹配、不懂同义。

**本项目的实际实现**（注意：和 README 说法不同）：

- 主链路其实是**两个独立的 retriever**：KNN retriever（`maxResults=5, minScore=0.5`）+ FullText retriever（`maxResults=5`），**各自独立召回**。
- **不是** ES 原生 hybrid（那套配置在代码里有分支，但主链路未启用）。

**融合用的是 RRF（倒数排名融合）**，而且做了**两级融合**：

```mermaid
flowchart LR
    A[KNN top5] --> C[同一 query 内 RRF 融合<br/>框架原生]
    B[全文 top5] --> C
    C --> D[跨 query 再融合<br/>自研 RRF k=60]
    D --> E[BGE 精排]
```

**两个容易被做错的细节**：

1. **去重键必须是 embeddingId，不是文本内容**。不同 retriever 返回同一片段时，**元数据里的相似度分数不同**——按文本+元数据判等会判成两个，RRF 分数就白叠了。项目自定义了一个 Content 子类，只按 `embeddingId` 做 `equals/hashCode`。
2. **融合公式是标准的 RRF**：`score = Σ 1/(k + rank)`，k 经验值 60。这个公式本身不复杂，坑在「怎么去重、怎么两两融合」。

### 2.5 重排（Rerank）

**问题**：初筛的 top-k 里，真正最相关的未必排在第一。需要更精细的相关性打分。

**做法**：

- 用 **BGE-Reranker 的 ONNX 量化模型**，在 **Java 进程内**通过 ONNX Runtime 推理，不依赖外部 API。
- 关键参数：`minScore=0.6`（过滤），`maxResults=5`（limit），最大序列长度 8192。
- **启动时预加载**（`@PostConstruct`），单例 + 双重检查锁；JAR 包内资源会自动复制到临时文件再加载——这是打包部署会踩的坑。
- 打分 → 过滤 → 降序 → 写回 `RERANKED_SCORE` → limit。

> **业内通用做法**：Rerank 一般有三种——**Cross-encoder（如 BGE、Cohere）**（最准）、**LLM rerank**（效果最好但贵、慢）、**RRF 融合**（不需要模型）。本项目是「RRF 融合 + Cross-encoder 精排」组合：先用 RRF 把多路结果合成一个顺序，再用 cross-encoder 重打分。
> 用 ONNX 本地跑而非 API，是「延迟和成本敏感」的工业级选择。

### 2.6 聚合：结构化结果为什么特殊对待

**问题**：三路召回的形态完全不同，混在一起排序会出问题：

| 来源 | 形态 | 该不该 Rerank |
|---|---|---|
| 向量/全文 | 一段段**证据**，分数可比 | ✅ 适合 |
| SQL | 一条**事实**（「已投保 2 份」） | ❌ 只有一条、且是精确答案 |
| 图谱 | 一条**关系** | ❌ 同上 |

**做法**：SQL/Cypher 结果打 `skipRerank` 标记，聚合器先把结构化结果分流出去，**透传并置顶**；只有非结构化结果进 RRF + Rerank。最终输出顺序：**结构化在前，非结构化在后**。

一句话：**精确答案不该被语义相似度打折。**

### 2.7 父子分段：检索精度 vs 上下文完整性

**问题**：为检索精准，切片要小；为让模型读懂，上下文要完整。这两个需求天然冲突。

**做法**：同一内容存两份粒度——**小的（子分片）参与检索，大的（父分片）只取回原文不建索引**。

```mermaid
flowchart LR
    A[长章节 3000 字] --> B[切成若干子分片<br/>每片约 400 字 · 参与检索]
    A --> C[保留完整原文<br/>标记 skipEmbedding=1 · 不建索引]
    B --> D[各带 parentChunkId]
    C --> E[只用于回填上下文]
    D --> F[检索命中子分片]
    F --> G[按 parentChunkId 取回完整原文]
    G --> H[用原文喂给模型]
```

检索时还有**兄弟分片扩展**：命中某子分片时，把同父的其他子分片也召回（`brotherChunkId` 定位），补全上下文。**同一个父分片只处理一次**（缓存去重）。

### 2.8 引用溯源与流式输出

- **双粒度引用**：文档级（给前端渲染） + 片段级（落库做评估）。会过滤掉没有 `chunkId` 的引用（结构化结果不算「参考资料」）。
- **7 类 SSE 事件**：进度、引用、卡片、实体选择卡片、消息 ID、完成 + token 正文。
- 有一条性能细节：阻塞的 RAG 管道跑在弹性线程池，而推送用另一个调度器独立 drain——「否则进度消息会卡在缓冲区里，等 RAG 全结束才一起到达」就等于没进度。

### 2.9 各环节与通用做法的对照

| 环节 | 通用做法 | 本项目的做法 | 差异点 |
|---|---|---|---|
| 意图识别 | 一次 LLM 分类 | **先判相关再判意图** | 相关性前置，不相关直接跳过整条 RAG |
| 查询改写 | Multi-query / HyDE | 单 query、5 策略融合 | 选「干净」而非「全」 |
| 路由 | 全查 / 规则 | LLM 判断 + 失败降级全部 | 路由本身也要兜底 |
| 检索 | 向量 + 全文 | 两个独立 retriever | 不做 ES 原生 hybrid |
| 融合 | RRF | RRF 两级 + 按 embeddingId 去重 | 去重键是成败关键 |
| 精排 | API 调用 | 本地 ONNX 推理 | 延迟/成本考量 |
| 重排豁免 | — | 结构化结果 skipRerank | 精确答案不打折 |
| 切片 | 固定长度 | 5 种策略 + 父子 + 兄弟 | 见下一章 |

---

## 三、文档切分规则：这一章是重头

### 3.1 五种切分策略（工厂模式）

| 策略 | 实现 | 适用场景 |
|---|---|---|
| `TITLE` | `MarkdownHeaderParentTextSplitter(titleLevel, ...)` | 有清晰标题层级的文档（按 1~N 级标题切） |
| `SMART` | `MarkdownHeaderParentTextSplitter(chunkSize, chunkSize*0.1)` | 默认推荐：标题 + 10% overlap |
| `LENGTH` | `DocumentByWordSplitter(chunkSize, overlap)` | 纯文本，按字数硬切 |
| `REGEX` | `DocumentByRegexSplitter(regex, ...)` | 有固定分隔符的日志/清单 |
| `SEPARATOR` | `DocumentByRegexSplitter(separator, ...)` | 按指定字符切 |

**Excel/CSV 不走这个工厂**——因为它的切法是「按行」，和文本切法语义完全不同，硬塞进同一接口只会让接口变脏。**当两个实现的输入语义完全不同时，不要强行抽象。**

```mermaid
flowchart TB
    UP[上传文档] --> FT{文件类型}
    FT -->|Markdown/PDF/Word| DOC[转成 Document]
    FT -->|Excel/CSV| EX[ExcelSplitter 单独处理]
    DOC --> F[DocumentSplitterFactory]
    F -->|TITLE / SMART| MH[按标题层级切 + 父子关系]
    F -->|LENGTH| WL[按字数切]
    F -->|REGEX / SEPARATOR| RG[按正则/分隔符切]
    MH --> SEG[产出 TextSegment]
    EX --> SEG
```

### 3.2 Markdown 标题切分：三道保护

`MarkdownHeaderParentTextSplitter` 做的事远不止「按 `#` 切」：

**保护一：标题栈处理层级**

维护一个标题栈，遇到新标题时弹出所有「级别 >= 当前」的标题——这样从 `###` 回退到 `##` 时能正确恢复层级。每段内容都带上路径元数据（title / subtitle / subsubtitle）。

**保护二：代码块保护**

检测 `` ``` `` / `~~~` 围栏，**围栏内不做标题检测**——否则代码里的 `# 注释` 会被误判成标题。整块代码保留。

**保护三：标题与首段合并**

聚合时有个巧妙的分支：如果上一行「以标题结尾」且「未剥离标题」，则把标题和它下面的第一段内容合并到同一个分块。**避免出现一个只有标题、没有内容的空分块。**

### 3.3 父子关系是切分时「凭空造」出来的

这是最精妙的一步。在 `aggregateLinesToChunks` 里：

```text
遍历所有分块：
  跳过「顶级标题(level=1)」或「无标题」的分块
  对非顶级分块：向前找第一个「级别更低」的标题分块
  → 把自己的 parentChunkId 设成那个父节点的 chunkId
```

**为什么是「向前找第一个级别更低」而不是「最近的上一块」？**

因为文档结构是 `## A` → `### A1` → `#### A1a` → `### A2`。对 `### A2` 来说，「级别更低」的最近一块是 `## A`（level 2 < 3），而不是 `### A1`（同级不是父）。向前找正好能找到正确的父级。

### 3.4 超长分块二次切割：兄弟分片机制

**问题**：一个 `##` 标题下面可能有一万字的正文，超过 `chunkSize` 就得二次切。但切完之后，「这几片本来是一段」的关系就丢了。

**做法**：给同一组切出来的子分片**共享一个 `brotherChunkId`**，并回填序号：

- `brotherChunkIndex`（第几片）
- `brotherChunkTotal`（总共几片）

检索命中其中一片时，可以用 `brotherChunkId` 把整组都找出来，按序拼接。

```mermaid
flowchart LR
    A[超长章节] -->|按 chunkSize 切| B1[子片1]
    A --> C[子片2]
    A --> D[子片3]
    B1 --> E[标 brotherChunkId=X<br/>index=1 total=3]
    C --> F[index=2 total=3]
    D --> G[index=3 total=3]
    E --> H[检索命中一片<br/>可扩展取回整组]
```

**切割算法**：`start = end - min(overlap, end)` 实现相邻分片重叠；循环到 `end == content.length()` 结束。

> 这就是「父子分段」的另一半：**父子**解决「大片段拆成小片段后要能还原」，**兄弟**解决「超长片段拆成多片后要能拼回去」——一个管纵向层级，一个管横向分片。

### 3.5 Excel 切分：双模式

**问题**：表格靠**行列位置**表达语义，但向量检索只能处理文本。

**做法**：两种模式，由调用方决定：

| 模式 | 输出形态 | 适合 |
|---|---|---|
| **键值对模式**（默认） | `表头1：值1；表头2：值2` | 检索友好（语义密集、无 HTML 噪音） |
| **HTML 表格模式** | `<table>` 表格，按 chunkSize 分块 | 表格理解（结构完整、可对比） |

**HTML 模式的分块铁律**：**同一行不会被拆到不同分块**——如果当前分块加上这一行会超过 `chunkSize`，就先把当前分块输出、另起一块。**行级完整性优先于字符数对齐。**

还有些实际的细节：

- 解析用 EasyExcel，但**默认第一行当表头**不会返回给监听器——所以设 `headRowNumber(0)` 让它从第一行就读。
- CSV 自己写了个简单的行解析（处理引号包裹字段）。
- 每个单元格会清理控制字符（保留换行和制表符）。

### 3.6 文件类型检测：不看扩展名

**用一个很实用的原则：用文件头魔数判断，不信文件名。**

| 文件头 | 判定 |
|---|---|
| `PK`（ZIP 头） | `.xlsx` / `.docx`（Office 2007+ 本质是 zip 包） |
| `D0 CF 11 E0`（OLE 头） | `.xls` / `.doc`（Office 97-2003） |
| 含逗号 + 换行 | `.csv` |

> **为什么**：用户会把 `.xlsx` 改名成 `.xls` 再上传（觉得「兼容性更好」）。按扩展名走 xls 分支解析会失败。还处理了 BOM 编码检测。

### 3.7 切分之后：元数据是贯穿全链路的

切分器产出的每一段都带一套 `metadata`，后面检索、过滤、溯源全靠它：

| 元数据键 | 谁写入 | 用处 |
|---|---|---|
| `chunkId` | 切分器（雪花ID） | 片段唯一标识，**同时是去重键** |
| `parentChunkId` | 切分器（标题父子） | 取回父分片原文 |
| `brotherChunkId` | 切分器（超长二次切） | 拼回同组兄弟分片 |
| `brotherChunkIndex/Total` | 切分器 | 按序拼接 |
| `skipEmbedding` | 切分器 | **=1 的父分片不参与向量检索** |
| `headerLevel` | 切分器 | 判定父子层级 |
| `docId` / `fileName` / `url` / `version` | `enrichMetadata` | 文档来源与溯源 |
| `accessibleBy` | `enrichMetadata` | **权限过滤** |

> 注意 `accessibleBy` 是在**入库时写进元数据**的，检索时在索引查询内用它过滤——**权限过滤在检索之前发生**，不是检索完再过滤。这点很重要，见上一份 `07` 文档里的安全讨论。

---

## 四、一个「切分决定上限」的提醒

再强调一次这条判断，因为它是整份总结里最有实操意义的一条：

**RAG 的效果上限由切片决定。** 检索、重排、Prompt 都只能在这个上限内优化——切片切碎了，后面全是补救。

所以遇到「答得不好」，**先回去看切片结果，再调 Prompt**。

| 切分难点 | 这个项目的解法 |
|---|---|
| 章节超长会截断 | 父子分段 + 兄弟补全 |
| 代码块被切断 | 围栏识别，整块保留 |
| 表格行被拆开 | 行级完整性铁律 |
| 表格语义丢失 | 双模式（键值对 / HTML） |
| 文件类型误判 | 魔数检测 |
| 切分完上下文丢失 | 元数据贯穿（parentId 回溯） |

---

## 五、一句话总结

**Controller 层薄而清楚，RAG 主流程的每环都可单测；切分是这套系统最花心思的地方——它用「父子 + 兄弟 + 双模式 + 魔数」四个机制，回答了同一个问题：怎样让切出来的碎片，仍然是一段能读懂的完整内容。**
