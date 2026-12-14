# Mem0：AI 记忆层的架构、算法与设计哲学

> 「Mem0」——为 AI Agent 提供长期记忆的层。它和 Orca/Multica 不在一个赛道：它解决的是**记忆**这个垂直问题。
>
> 分析对象：`~/work/workspace/ai-work/mem0`（v2.2.1）｜2026-12-14

---

## 目录

1. [定位：AI 的记忆层](#1-定位ai-的记忆层)
2. [整体架构](#2-整体架构)
3. [核心算法一：V3 写入管道（ADD-only）](#3-核心算法一v3-写入管道add-only)
4. [核心算法二：多信号融合检索](#4-核心算法二多信号融合检索)
5. [设计哲学一：用 prompt 驯化 LLM](#5-设计哲学一用-prompt-驯化-llm)
6. [设计哲学二：可插拔与能力协商](#6-设计哲学二可插拔与能力协商)
7. [工程治理与评测](#7-工程治理与评测)（含 7.1 评测体系）
8. [难点与设计权衡](#8-难点与设计权衡)
9. [对做多智能体的借鉴](#9-对做多智能体的借鉴)
10. [与 Orca / Multica 的对照](#10-与-orca--multica-的对照)

---

## 1. 定位：AI 的记忆层

Mem0 的 README 第一句：**"Mem0 ('mem-zero') enhances AI assistants and agents with an intelligent memory layer"**。YC S24，Apache-2.0，Python SDK `mem0ai`。

| 指标 | 数值 |
|---|---|
| Python 核心 | 148 文件，~3.25 万行 |
| TS SDK | 224 文件，~6.25 万行 |
| 向量库 | 24 种 |
| LLM 供应商 | 18 种 |
| Embedder | 12 种 |
| 测试 | 105 个 pytest 文件 |

**它解决三个问题：**

- **记住**（写入）：从对话里提取有价值的"事实"，存起来
- **找回**（检索）：根据 query 把相关记忆找出来
- **个性化**（作用）：把记忆注入 AI 上下文

---

## 2. 整体架构

```
┌─────────────────────────────────────────────────────────────┐
│ 上层 API · Memory（同步）/ AsyncMemory（异步）                │
│ add / search / get / get_all / update / delete / history    │
│ 多级记忆：user_id / agent_id / run_id                        │
└─────────────────────────────────────────────────────────────┘
                              │
        ┌─────────────────────┴─────────────────────┐
        ▼                                           ▼
┌───────────────────────┐           ┌────────────────────────┐
│ 写入：V3 分阶段管道    │           │ 检索：多信号融合        │
│ 0 上下文 → 1 取已有    │           │ ① 语义向量(over-fetch)  │
│ 2 LLM 提取(ADD-only)   │           │ ② BM25(sigmoid 归一)   │
│ 3 批量 embed           │           │ ③ 实体加成(+0.5)       │
│ 4 CPU 处理 → 5 哈希去重│           │ threshold 先于融合      │
│ 6 批量持久化 → 7 实体链接│          │ 自适应归一化            │
└───────────────────────┘           └────────────────────────┘
        │                                           │
        ▼                                           ▼
┌─────────────────────────────────────────────────────────────┐
│ 可插拔存储与模型适配                                         │
│ VectorStore 基类 · 24 种实现（qdrant/pgvector/pinecone/…）   │
│ embedder 12 种 · LLM 18 种 · reranker                        │
│ keyword_search 可选（不支持→退化纯语义）                      │
└─────────────────────────────────────────────────────────────┘
```

| 模块 | 作用 |
|---|---|
| `mem0/memory/main.py` | 核心 `Memory` 类（3916 行） |
| `mem0/vector_stores/` | 24 种向量库适配（统一 `VectorStoreBase`） |
| `mem0/llms/` | 18 种 LLM 适配 |
| `mem0/embeddings/` | 12 种 embedding 适配 |
| `mem0/configs/prompts.py` | **灵魂**：ADD-only 提取 prompt + ~30 组质量规则 |
| `mem0/utils/scoring.py` | 多信号融合打分公式 |
| `mem0/utils/entity_extraction.py` | spaCy 实体抽取 |

---

## 3. 核心算法一：V3 写入管道（ADD-only）

这是「Single-pass ADD-only extraction」—— v3 相比旧版最大的变化。旧版让 LLM 判断 ADD / UPDATE / DELETE（多次调用、易错、token 高），新版改成**一次 LLM 调用，只做 ADD**。

### 8 个阶段

| Phase | 做什么 |
|---|---|
| 0 | 收集上下文（最近 k 条消息） |
| 1 | 取已有记忆（top-10，做去重参照） |
| 2 | **LLM 单次调用**（ADDITIVE_EXTRACTION_PROMPT） |
| 3 | 批量 embed（失败逐个 fallback） |
| 4 | CPU 预处理（lemmatize 供 BM25） |
| 5 | 哈希去重（md5，批内也去重） |
| 6 | 批量持久化（只记录确认写入的） |
| 7 | 批量实体链接（spaCy 抽取 → 全局去重 → 批量 embed → 关联） |

```python
# mem0/memory/main.py:881-1040（节选）
session_scope = _build_session_scope(filters)
last_messages = self.db.get_last_messages(session_scope, limit=10)   # Phase 0

existing_results = self.vector_store.search(query=parsed_messages,
    vectors=query_embedding, top_k=10, filters=search_filters)      # Phase 1

# Phase 2: 一次 LLM 调用
system_prompt = ADDITIVE_EXTRACTION_PROMPT
user_prompt = generate_additive_extraction_prompt(
    existing_memories=existing_memories,
    new_messages=parsed_messages,
    last_k_messages=last_messages,
    custom_instructions=custom_instr,
)
response = self.llm.generate_response(messages=[...], response_format={"type": "json_object"})
```

### ADD-only 的代价与补偿

**不能 UPDATE/DELETE 旧记忆**，信息冲突时怎么办？

> 解法是「**关联**」而非「覆盖」：LLM 输出 `linked_memory_ids` 把新记忆连到相关旧记忆。所以一条"换猫粮"的记忆会关联到原来"吃旧猫粮"的那条。

### 细节：uuid 映射防幻觉

```python
# 把 UUID 映射为整数（anti-hallucination）
for idx, mem in enumerate(existing_results):
    uuid_mapping[str(idx)] = mem.id
    existing_memories.append({"id": str(idx), "text": mem.payload.get("data", "")})
```

LLM 输出 `{"linked_memory_ids": ["0", "2"]}` —— 用的是短小的序号，**不可能编造出看起来合理的 uuid**。

---

## 4. 核心算法二：多信号融合检索

官方评测文档写的是「**Multi-signal retrieval**」：**四路信号**并行打分（语义 + 关键词 + 实体 + 时间推理），融合后取 top-K。

> ⚠️ **OSS 与平台版的差异**：前 3 路（语义 / BM25 / 实体）在开源 SDK 中完整实现；
> 第 4 路 **temporal reasoning 是托管平台专属**——OSS 里只保留了参数校验与提示
> （`notices.py`：传入 `timestamp` / `reference_date` 会直接抛 `ValueError`：
> "not supported by the OSS Memory SDK"）。开源用户能用的时间能力只有字段级的 `expiration_date`（TTL）。

### 融合公式（scoring.py）

```python
# mem0/utils/scoring.py:60-140
semantic_score = result.get("score") or 0.0
if semantic_score < threshold:      # 阈值先于融合
    continue

raw_combined = semantic_score + bm25_score + entity_boost
combined = min(raw_combined / max_possible, 1.0)

# 分母按激活信号自适应
max_possible = 1.0
if has_bm25:    max_possible += 1.0
if has_entity:  max_possible += ENTITY_BOOST_WEIGHT   # 0.5
```

### 三个设计要点

1. **阈值先于融合**：`semantic_score < threshold → 跳到下一条`。语义是「准入」，BM25/实体只做「排序」。关键词匹配但语义无关的结果不会混进来。
2. **分母自适应**：只开语义 `max_possible=1.0`；加 BM25 变 2.0；加实体再 +0.5。最终分都落在 [0,1]。
3. **BM25 的 sigmoid 按 query 长度自适应**：

```python
# mem0/utils/scoring.py:16-40
def get_bm25_params(query, *, lemmatized=None):
    num_terms = len(lemmatized.split()) if lemmatized else 1
    if num_terms <= 3:  return 5.0, 0.7
    elif num_terms <= 6: return 7.0, 0.6
    elif num_terms <= 9: return 9.0, 0.5
    elif num_terms <= 15: return 10.0, 0.5
    else:                 return 12.0, 0.5
```

长 query 原始 BM25 天然更高，不校准会失真。

### 四路信号

| # | 信号 | 实现 | 归一 | OSS |
|---|---|---|---|---|
| 1 | 语义向量 | `vector_store.search`（over-fetch `max(k×4, 60)`） | 相似度 ∈ [0,1] | ✅ |
| 2 | BM25 关键词 | `vector_store.keyword_search` | sigmoid 自适应 | ✅ |
| 3 | 实体加成 | `_compute_entity_boosts` | +0.5（`ENTITY_BOOST_WEIGHT`） | ✅ |
| 4 | **时间推理** | query 的 temporal intent 分类 + 写入时的时间元数据打分 | 增量 nudging | ❌ 平台专属 |

#### 第 4 路：Temporal Reasoning（时间推理）

这路信号是 v3 检索最有意思的一块——**它不在 OSS 里，但设计思路值得单独说**：

**写入时**：独立跑一个 temporal pass（与提取解耦，可异步），为每条记忆抽取时间元数据：
- 事件何时发生、是否持续/已完成、时间精确度
- 记忆类型分 6 类：`event / state / plan / preference / relationship / absence`

**检索时**（**不额外调 LLM**）：先分类 query 的时间意图，再按写入时的时间元数据打分。

**关键设计约束**：*"semantic relevance always dominates"*——时间分是**可加性的 nudging**，**不过滤候选、不覆盖强语义匹配**，所以相关记忆永远不会因为时间分被丢掉。

| Query 类型 | 主要信号 | 例 |
|---|---|---|
| 概念型 | 语义 | "用户对远程办公怎么看？" |
| 事实/精确 | BM25 | "上周我参加了哪些会议？" |
| 实体中心 | 实体匹配 | "关于 Alice 我们知道什么？" |
| 时间型 | 时间推理 | "用户第一次提到这个项目是什么时候？" |

官方说：**融合分在所有类别的测试里都优于任何单一信号**。

---

## 5. 设计哲学一：用 prompt 驯化 LLM

Mem0 把 LLM 当作**需要精细约束的组件**。提取 prompt（`ADDITIVE_EXTRACTION_PROMPT`）长达数千字，只为把 LLM 的"自由发挥"压到最小。

> **"A slightly redundant memory is far less costly than a missing one."**
> —— 宁可多抽一条冗余的，也别漏掉一条有价值的。去重交给下游（md5 + 哈希），LLM 的任务只是「不要漏」。

### Prompt 里的核心质量规则

#### ① 时间锚定 —— 最值得学

```
Resolve ALL relative references against Observation Date:
"yesterday" → day before Observation Date
CRITICAL: "User went to Paris last week" is useless 6 months later.
          "User went to Paris the week of May 15, 2023" is meaningful forever.

Current Date: today's system date. Do NOT use this to resolve temporal
references in messages — only Observation Date grounds user statements.
```

**一条记忆 6 个月后价值几何，取决于它有没有被「锚定」到绝对日期。** 而且它明确区分 Observation Date 和 Current Date——不能让模型用"现在"去解"上周"。

#### ② 关键短语不许泛化

```
ALWAYS preserve exact proper nouns:
"tried the new restaurant Osteria Francescana" → KEEP "Osteria Francescana"
"promoted to assistant manager" → KEEP "assistant manager", NOT "manager"
"scored 3 goals in the semifinal" → KEEP "3 goals in the semifinal"
```

理由：**用户是按名字搜的**——不含名字的记忆等于不存在。

#### ③ 请求里藏着事实

```
"I've harvested cherry tomatoes from my garden — any companion plant suggestions?"
→ Extract BOTH "User grows cherry tomatoes in their garden"
Do NOT let the request overshadow the facts.
```

#### ④ 五类「不要做」的硬约束

| 规则 | 含义 |
|---|---|
| **No Fabrication** | 每个细节必须能追溯到输入 |
| **No Echo Extraction** | assistant 复述 user 说过的话不算新事实 |
| **No Detail Contamination** | 不许把旧记忆里的细节"混"进新记忆里 |
| **No Implicit Attribute Inference** | 不从名字推断性别；只记录明确说出的属性 |
| **No Meta-Extraction** | 抽内容本身，不抽"用户分享了什么"的描述 |

#### ⑤ 上下文丰富，不原子化

```
Bad:  "User has a dog"
Good: "User has a dog named Poppy and their morning walks together are the highlight of their day"

Bad:  "User prefers oat milk lattes"
Good: "User switched from almond milk to oat milk lattes after developing an almond sensitivity"
```

「变化」要记录**从什么变成什么**——只记新状态会丢掉"为什么变"。

---

## 6. 设计哲学二：可插拔与能力协商

工厂 + 基类契约，让 24 个向量库 / 18 个 LLM / 12 个 embedder 统一到一套接口。

```python
EmbedderFactory.create(provider, config)
VectorStoreFactory.create(provider, config)
LlmFactory.create(provider, config)
RerankerFactory.create(provider, config)
```

### VectorStoreBase：详尽的接口契约

```python
# mem0/vector_stores/base.py
class VectorStoreBase(ABC):
    @abstractmethod
    def search(self, query, vectors, top_k=5, filters=None):
        """所有实现必须返回相似度分（越高越相似）。
        用距离度量的实现必须转成相似度：
        - Cosine distance: score = max(0.0, 1.0 - distance)
        - L2 distance:     score = 1.0 / (1.0 + distance)
        - Inner product:   score = value"""

    def keyword_search(self, query, top_k=5, filters=None):
        """可选。不支持返回 None ← 这就是能力协商"""
```

强约束「相似度必须越高越好」——哪怕底层余弦距离是"越小越近"，适配器必须转过来。为了让上层 `score_and_rank` 的加法统一成立。

---

## 7. 工程治理与评测

### 一个 monorepo 里的多套工具链

`AGENTS.md` 明确「**每个包有自己的规则**」：

| 包 | linter / 行宽 |
|---|---|
| 根 Python（`mem0/`） | ruff，**行宽 120** |
| `cli/python/` | ruff，**行宽 100** |
| `cli/node/` | Biome |
| `mem0-ts/` | Prettier |
| `integrations/vercel-ai-sdk/` | ESLint |

### 评测数据（README 自述）

| Benchmark | Old | New | Tokens | Latency p50 |
|---|---|---|---|---|
| **LoCoMo** | 71.4 | **92.5** | 7.0K | 0.88s |
| **LongMemEval** | 67.8 | **94.4** | 6.8K | 1.09s |
| **BEAM (1M)** | — | **64.1** | 6.7K | 1.00s |
| **BEAM (10M)** | — | **48.6** | 6.9K | 1.05s |

> README 如实标注：*"Scores reflect Mem0's managed platform, which includes proprietary optimizations not available in the open-source SDK; open-source users should expect directionally similar gains but not identical numbers."*

这和 Orca 的诚实是同一种品质——**主动说明"benchmark 是托管平台的、开源版会有偏差"**。

---

### 7.1 评测体系：三个参数 + 约束式评测

Mem0 有一套完整的官方评测（`docs/core-concepts/memory-evaluation.mdx` + 开源仓库 `mem0ai/memory-benchmarks`）。**它的评测方法论比分数更值得抄。**

#### 核心论点：token efficiency 才是生产可用的标准

> Most AI agent memory systems retrieve information by maximizing context window size.
> That works on benchmarks but not in production, where every token adds cost.
> **Token efficiency** — high accuracy with less context per query — is what separates
> benchmark performance from production viability.

- Mem0 每次检索平均 **< 7,000 tokens**
- 同 benchmark 上「full-context」方案常规要 **25,000+ tokens / query**

#### 约束式评测：top_200 retrieval budget

所有分数默认在 **top_200 检索预算**下报告（每 query 只取排名最高的 200 条记忆）。
这是刻意设的硬约束——**防止靠「无限拉大上下文窗口」刷高分**：

> Some benchmarks today... can be materially improved by aggressive retrieval strategies,
> larger context windows, or frontier models. **That does not necessarily mean the
> underlying memory system has gotten better.**

评测跑在「反映生产真实运行」的约束下：有限上下文窗口 + 实际 token 预算。

#### 三个官方 benchmark

| Benchmark | 考什么 | 分数 | 平均 tokens/query |
|---|---|---|---|
| **LoCoMo** | 单跳 / 多跳 / 开放域 / 时间召回 | **92.5** | 6,956 |
| **LongMemEval** | 单会话 / 多会话 / 知识更新 / 时间推理 | **94.4** | 6,787 |
| **BEAM (1M)** | 1M token 规模 × 10 类任务 | **64.1** | 6,719 |
| **BEAM (10M)** | 10M token 规模 × 10 类任务 | **48.6** | 6,914 |

**BEAM 最值得关注**——它是**唯一在 1M / 10M token 规模上的公开 benchmark**，考的是生产级上下文量级。

**BEAM 10M 下的弱项（官方自己公开承认是全领域未解问题）**：

| 任务类 | 1M | 10M |
|---|---|---|
| preference_following | 88.3 | 90.4 |
| instruction_following | 85.2 | 82.5 |
| knowledge_update | 65.0 | 75.0 |
| **temporal_reasoning** | 61.8 | **16.3** |
| **event_ordering** | 53.6 | **20.2** |
| **multi_session_reasoning** | 65.2 | **26.1** |
| contradiction_resolution | 35.7 | 32.5 |

> Weaker categories at 10M... are **open problems across the field**.
> They require higher-order representations of how events relate to each other across time.

#### 评测方法论里值得抄的 4 点

| 设计 | 说明 |
|---|---|
| **约束式评测** | 固定 top_200 budget、同一模型栈、同一延迟预算 —— 不靠堆参数刷分 |
| **三维指标** | accuracy（准确）+ cost（token/query）+ performance（latency）；「优化一个容易，同时平衡三个才是真问题」 |
| **开源可复现** | 评测框架开源（`mem0ai/memory-benchmarks`），支持 Cloud 和自托管 OSS 两种后端 |
| **多档深度评估** | `--top-k-cutoffs 10,20,50,200` 同时看不同 retrieval 深度下的准确率 |
| **诚实的区间** | *"Scores carry a ±1 point confidence interval due to judge inconsistency."* |

#### 可运行的评测 CLI

评测是独立的 Python 模块，每个 benchmark 有自己的 runner：

```bash
# 通用 CLI 选项
--backend oss|cloud        # 自托管 or Mem0 Cloud
--top-k 200                # 每 query 检索多少条记忆
--top-k-cutoffs 10,20,50,200
--answerer-model / --judge-model / --provider
--predict-only             # 只跑 search，跳过 answer+judge
--evaluate-only            # 复用已有结果
--resume                   # 断点续跑
```

---

## 8. 难点与设计权衡

| 难点 | 问题 | Mem0 的解法 |
|---|---|---|
| **记忆该存什么** | 对话大量噪音 | LLM 提取 + 极精细 prompt（~30 组正反例） |
| **怎么去重** | 同一事实反复提取 | md5 哈希 + 批内去重 + 下游语义去重 |
| **信息冲突** | 用户改主意，旧记忆还在 | ADD-only + `linked_memory_ids` 关联 |
| **检索噪音** | 语义差但关键词匹配混进来 | **阈值先于融合**：语义先做准入 |
| **三路分数不可比** | 语义 [0,1]、BM25 [0,20]、实体 [0,0.5] | sigmoid 归一 + 自适应分母 |
| **时间维度** | 「我上周说了什么」这类 query 语义检索答不了 | 第 4 路 temporal reasoning（**平台版专属**，OSS 无） |
| **长 query BM25 校准** | 长 query 原始分天然更高 | 按词数选 sigmoid midpoint/steepness |
| **存储异构** | 24 种向量库，距离度量不同 | 基类契约强制「分越高越好」 |
| **不支持的存储** | 有的 store 无关键词搜索 | `keyword_search` 可选，None → 退化纯语义 |
| **LLM 编造 uuid** | 引用已有记忆 id 容易瞎编 | **整数映射**（anti-hallucination） |

**代价**：ADD-only 放弃"覆盖旧记忆"（用关联代替）；benchmark 数字含托管的专有优化；graph 记忆在本版本已移除（仅剩 kuzu 兼容报错）。

---

## 9. 对做多智能体的借鉴

| 抄什么 | 为什么 |
|---|---|
| **ADD-only + 关联** | 事实累积不覆盖；用 linked_memory_ids 记关系 |
| **阈值先于融合** | 语义是门控，其他信号只排序 |
| **整数映射防幻觉** | 让 LLM 引用已有对象时用短序号 |
| **Observation Date 锚定** | 记忆里的时间必须转绝对日期 |
| **不泛化具体信息** | 用户按专有名词检索：书名/地名/品牌/数字必须原样保留 |
| **「存疑就抽」** | 宁可冗余也别漏；去重交给下游 |
| **能力协商（keyword_search 可选）** | 不支持的实现返回 None 优雅退化 |
| **分数越高越好统一契约** | 让异构打分器可加、可比 |

> 你前面看 Orca 时，它的 Bot 记忆是 `MEMORY.md`（纯文本）+ `bot-memory-fences`（围栏防注入）。**Mem0 正好是「记忆层」的专业化实现**——如果要把 Orca 的 Bot 记忆做得更强，Mem0 这套「提取 → 检索 → 融合」机制就是可接入的核心。

### 9.1 做知识库 RAG：排序融合的 8 个可复用设计

上面第 4 节的融合检索，直接就是 RAG 知识库的**排序融合**样板。可照搬的 8 条（完整清单见同目录 `RAG与知识库排序-借鉴Mem0.md`）：

| # | 设计 | 一句话 | 源码 |
|---|---|---|---|
| 1 | **过取** | 每路召回取 `max(top_k×4, 60)`，融合后再截断 | `main.py:1654` |
| 2 | **阈值先于融合** | 语义分先过底线，其他信号只负责排序，不负责放行 | `scoring.py:score_and_rank` |
| 3 | **分母自适应归一化** | 分母 = 实际启用的信号之和（1.0 / 2.0 / 2.5） | `scoring.py:score_and_rank` |
| 4 | **BM25 sigmoid + 长度自适应** | 无界分用 logistic 压到 [0,1]，midpoint 随 query 词数走 | `scoring.py:get_bm25_params` |
| 5 | **实体 boost 封顶 + 轮换惩罚** | 第三路信号上限 0.5；高频实体用 `1/(1+0.001(n-1)²)` 衰减 | `main.py:_compute_entity_boosts` |
| 6 | **explain 暴露子分** | 每个信号贡献摊开，排查 bad case / 调参的抓手 | `scoring.py:score_and_rank` |
| 7 | **能力协商优雅降级** | 不支持稀疏检索返回 None → 退化为纯语义，分母自动变 1.0 | `base.py:keyword_search` |
| 8 | **过滤下推到每路召回** | 租户/权限过滤穿透向量、关键词、实体库全部信号 | `main.py:_search_vector_store` |

**最关键的一条**：**阈值门控在融合之前**——语义是准入条件，关键词只能排序不能放行。这一条能挡住"关键词字面命中但语义无关"的文档混进结果，是知识库 RAG 最常踩的坑。

**别直接照抄的**：具体数值（实体权重 0.5、BM25 midpoint 5/7/9、threshold 0.1、过取 ×4、实体封 8 个）都是针对记忆短文本调出来的，换语料必须重标。

---

## 10. 与 Orca / Multica 的对照

| 项目 | 解决什么 | 核心对象 | 最独特的设计 |
|---|---|---|---|
| **Orca** | 多 Agent 并行编排（个人） | 会话 / worktree / dispatch | 三层正交状态 + fencing 幂等 + `end your turn` |
| **Multica** | 团队多 Agent 协作（组织） | Issue / Squad / 成员 | Squad 交接护栏 + 服务端队列认领 + DB 约束 |
| **Mem0** | AI 长期记忆（能力） | 记忆 / 实体 / 关系 | ADD-only 管道 + 多信号融合 + prompt 驯化 |

**三者的共同底层原则**：

> **不指望 AI / 模型自觉做对，用结构（schema / 约束 / 流程）把正确性落到不会出错的地方。**
> - Orca：fencing / 幂等 / 正交状态
> - Multica：DB 约束 / 队列 / ReasonCode
> - Mem0：阈值门控 / 自适应归一化 / 整数映射 / prompt 硬约束

---

*资料来源：`~/work/workspace/ai-work/mem0` 源码（README.md、AGENTS.md、mem0/memory/main.py、mem0/utils/scoring.py、mem0/utils/entity_extraction.py、mem0/configs/prompts.py、mem0/vector_stores/base.py、docs/core-concepts/memory-evaluation.mdx）。版本 v2.2.1，README 描述的是 v3 算法，开源版可能略有差异。*

*评测数据来自官方文档 `docs/core-concepts/memory-evaluation.mdx` 与开源仓库 `mem0ai/memory-benchmarks`（2026-12 抓取）。分数为托管平台数据，OSS 预期「方向相似但数值不等」。*
