# Mem0 排序融合设计 → 知识库 RAG 的借鉴清单

> 目的：做知识库（RAG）时的**排序与融合**环节，可以直接借鉴 Mem0 的哪些设计。
> 所有结论来自源码，出处在每节末尾标注。

---

## 0. 一句话总览

Mem0 的检索不是"向量检索 + 元数据过滤"这么简单，而是一条 **9 步的混合打分管道**：

```
query 预处理 → 向量召回(过取) → 关键词召回 → BM25 归一化
        → 实体 boost 计算 → 候选集 → 阈值门控 → 加法融合 → 排序取 top_k
```

对 RAG 知识库的启示集中在三段：**召回要过取（over-fetch）、分数要校准后才能相加、阈值要放在融合之前。**

---

## 1. 必须借鉴的 8 个设计

### 1.1 过取（over-fetch）：召回池远大于最终 top_k

```python
internal_limit = max(limit * 4, 60)          # 最终取 20 条，实际召回 80 条
semantic_results = vector_store.search(..., top_k=internal_limit)
keyword_results  = vector_store.keyword_search(..., top_k=internal_limit)
```

**为什么**：融合打分要重新排序，候选集必须比最终结果大。如果向量检索只取 `top_k=5`，融合就没有可以重排的余地，多信号等于白做。

**RAG 启示**：
- 每个召回源（向量、BM25、实体）都取 `max(top_k × 4, 60)` 级别
- 融合后再截断到 `top_k`
- 一条经验值：**召回池 ≥ 最终 top_k 的 4 倍**才谈得上"重排"

---

### 1.2 阈值门控在融合之前（最反直觉、最值钱）

```python
# score_and_rank() 的核心：先门控，再融合
for result in semantic_results:
    semantic_score = result.get("score") or 0.0
    if semantic_score < threshold:     # ← 语义不达线，直接丢弃
        continue                        #   哪怕 BM25/实体分再高
    raw_combined = semantic_score + bm25_score + entity_boost
```

**为什么**：如果先融合再统一卡阈值，一个"语义完全不相关、但字面命中关键词"的文档，会被 BM25 抬过线混进结果。**语义是准入条件，关键词只负责排序。**

**RAG 启示**：
- 融合前对**每个信号单独设阈值**，尤其语义分不能低于底线
- 文档型知识库里，常见坑是标题/关键词匹配高分但语义无关 → 这条能挡住
- 阈值必须是**可配置参数**（Mem0 默认 0.1，并显式处理 `None` 向后兼容）

---

### 1.3 信号归一化到 [0,1] 后再相��（分母自适应）

```python
has_bm25   = bool(bm25_scores)
has_entity = bool(entity_boosts)
max_possible = 1.0
if has_bm25:   max_possible += 1.0
if has_entity: max_possible += 0.5
combined = min(raw_combined / max_possible, 1.0)
```

| 启用的信号 | max_possible |
|---|---|
| 仅语义 | 1.0 |
| 语义 + BM25 | 2.0 |
| 语义 + BM25 + 实体 | 2.5 |
| 语义 + 实体（无 BM25） | 1.5 |

**为什么**：三种分数的量纲完全不同（余弦相似度 0-1、BM25 无上界 0-20+、实体 boost 0-0.5）。直接相加必须先归一化。**分母按实际启用的信号动态算**，所以在不同向量库能力下最终分都落在 [0,1]，可解释、可比较。

**RAG 启示**：
- 融合前把每个信号的分数映射到同一区间（见 1.4 的 BM25 归一化做法）
- 分母随"实际有信号的项"调整，而不是写死 3
- 统一成 [0,1] 后，**阈值、截断、展示**都用同一把尺子

---

### 1.4 BM25 的 sigmoid 归一化 + query 长度自适应

```python
def get_bm25_params(query) -> (midpoint, steepness):
    num_terms = len(lemmatized.split())
    if num_terms <= 3:  return 5.0, 0.7
    elif num_terms <= 6: return 7.0, 0.6
    elif num_terms <= 9: return 9.0, 0.5
    elif num_terms <= 15: return 10.0, 0.5
    else:                 return 12.0, 0.5

def normalize_bm25(raw, midpoint, steepness):
    return 1.0 / (1.0 + math.exp(-steepness * (raw - midpoint)))
```

**为什么**：BM25 原始分**无上界**，且**长 query 天然分更高**——不能直接和余弦相似度相加。
- 用 logistic sigmoid 压到 (0,1)
- **midpoint / steepness 随 query 词数变**：长 query 的原始分整体上移，就同步抬高 midpoint（5→12）让 sigmoid 在合理位置过渡
- 这就是"自适应校准"，不是简单 min-max 归一化（min-max 会被极端值毁掉，且跨 query 不稳定）

**RAG 启示**：
- 任何无界分数的信号（BM25 / 自定义 rerank score）都要先变到 [0,1]
- 归一化的参数应该**随 query 特征变化**，而不是固定阈值
- 如果不想搞 sigmoid：简化的替代方案是"该 query 下的 max 分做分母"——但 Mem0 这版更稳定

---

### 1.5 实体 / 概念作为第三路信号：上限封顶 + 轮换惩罚

第三路信号不是平权的一票，而是**有上限、有惩罚**的：

```python
ENTITY_BOOST_WEIGHT = 0.5                     # 实体 boost 最高 0.5（语义/BM25 各 1.0）

# 多实体轮换惩罚：一个实体挂的 memory 越多，每个 memory 拿到的 boost 越小
num_linked = max(len(linked_memory_ids), 1)
memory_count_weight = 1.0 / (1.0 + 0.001 * ((num_linked - 1) ** 2))
boost = similarity * ENTITY_BOOST_WEIGHT * memory_count_weight
```

抓取的实体也有门槛与上限：实体抽取最多 **8 个**、实体库匹配要求**相似度 ≥ 0.5**、单实体查 **top 500**、**4 线程并发**查询。

**为什么**：实体 boost 是"精确匹配加分"，如果某个实体（比如"Python"）挂了 1 万条知识，不加惩罚的话，命中它反而让一堆弱相关文档被抬上来。`1/(1+0.001·(n-1)²)` 让"挂了几条"和"挂了一万条"的实体都能贡献，但不会垄断。

**RAG 启示**（知识库场景特别有用）：
- 给知识图谱 / 实体 / 标签这一路信号**封顶**（比如 0.5），不让它盖过语义主线
- **对"超高频实体"做惩罚**：知识库里"用户""系统"这种词挂满文档，命中它们不该加分
- 实体匹配本身也有门槛（≥0.5），防止弱匹配污染

---

### 1.6 explain 模式：把打分过程全部暴露

```python
if explain:
    scored_result["score_details"] = {
        "semantic_score": ..., "bm25_score": ..., "entity_boost": ...,
        "raw_score": ..., "max_possible_score": ..., "final_score": ...,
        "threshold": ...
    }
```

**为什么**：排序是个黑盒——**出了 bad case 你没法判断是召回有问题、还是权重有问题、还是阈值定高了**。explain 把每个信号的贡献摊开，调参才有依据。

**RAG 启示**：
- 检索接口强制提供 `explain=True` 开关，返回每个信号的子分
- 线上 bad case 排查时，**不用加日志、不用重跑**，直接开 explain 就能定位
- 这也是**调参和评测的抓手**：你能看懂"这条为什么排第二"

---

### 1.7 能力协商：不支持的关键词检索自动退化

```python
keyword_results = self.vector_store.keyword_search(...)
bm25_scores = {}
if keyword_results is not None:   # None = 该向量库不支持
    ...                            # 不支持就跳过，退化成纯语义
```

基类契约：`keyword_search` 不支持时**返回 None 而不是抛错**。上层不需要 `if has_keyword` 到处判断——它就默默退化成纯语义检索，融合分母也自动变 1.0。

**RAG 启示**：
- 向量库能力参差不齐（有的有稀疏检索、有的没有）——**用"返回 None"作为不支持信号**，让上层统一处理
- 不要用抛错逼调用方 try/except，也不要做能力开关矩阵
- 这跟 Orca 的 ACP 方言适配是同一套思想：**显式建模差异，优雅降级**

---

### 1.8 元数据过滤 + 逻辑组合（跨租户/权限隔离）

检索接口的 `filters` 支持完整算子，不是只有等值匹配：

```python
{"key": "value"}              # 精确
{"key": {"in": [...]}}        # 包含
{"key": {"gt": 10}}           # 比较
{"ANDS": [...]} / {"OR": [...]} / {"NOT": [...]}   # 逻辑组合
```

同时**每个检索层都带 filters**（向量、关键词、实体库），因为多租户/权限隔离必须**贯穿所有信号**，不能只在最终结果过滤——否则召回阶段就可能把别人的数据拉进来参与排序，甚至漏进 top_k（如果最终过滤把结果删到不足 top_k）。

**RAG 启示**：
- `filters` 要支持比较/包含/逻辑组合，不是只有 `key == value`
- **租户/权限过滤必须下推到每一路召回**（向量 / BM25 / 实体）都带，而不是只做结果层 filter
- 结果层过滤会导致"拉进来参与排序、然后被删掉"——**既漏召见又浪费**；下推到召回才能保证召回池干净

---

## 2. 可选的进阶

### 2.1 可插拔 reranker 作为第二层

Mem0 有 `mem0/reranker/` 抽象（目前只有 Cohere 实现），`search(rerank=True)` 触发。**第一层是多信号融合，第二层是 rerank 精排**——两层职责分明，rerank 可选可关。

**RAG 启示**：融合排序(粗排) + cross-encoder rerank(精排) 是行业标准的两段式，Mem0 把 rerank 做成可插拔独立层，值得照搬这个分层。

### 2.2 过期过滤在打分之前

```python
if not show_expired and _payload_is_expired(payload):
    continue    # 在构建候选集时就把过期文档剔掉
```

**RAG 启示**：知识库天然有"时效"（旧版本文档、已废弃流程）。**过期点在进入打分之前滤掉**，别让过期内容参与排序。时间敏感场景记得带上 (TTL / 有效期字段)。

---

## 3. 不要直接照抄的

| 项 | 为什么别抄 |
|---|---|
| 实体 boost `0.5` 这个具体权重 | 数值是针对记忆短文本调出来的；知识库文档更长、实体密度更高，**权重要自己标定** |
| BM25 midpoint（5/7/9/10/12） | 你的语料长度分布不同，midpoint 要跟着语料重新标 |
| `threshold=0.1` | 依 embedding 模型而定；换模型必须重标 |
| 实体抽取封 8 个 | 记忆场景够用；长文档/多实体场景可能不够 |
| 过取系数 `×4` | 看你的召回质量；召回差时要更大（如 ×6~×8） |

---

## 4. 落地映射表（直接照着改）

| Mem0 的设计 | → 知识库 RAG 里的对应物 |
|---|---|
| 过取 `max(top_k*4, 60)` | 每路召回都取大池，融合后截断 |
| 语义阈值门控在融合前 | 语义分先过下限，再过关键词 |
| `max_possible` 分母自适应 | 归一化分母 = 实际启用信号之和 |
| BM25 sigmoid + 长度自适应 | 关键词分用 sigmoid 校准到 [0,1] |
| 实体 boost 上限 0.5 | 图谱/标签/精确匹配那一路要封顶 |
| `1/(1+0.001(n-1)²)` 轮换惩罚 | 高频实体/词条做衰减惩罚 |
| `explain` 返回 score_details | 每路检索暴露子分，供排查与调参 |
| `keyword_search` 返回 None 降级 | 不支持稀疏检索的库退化为纯语义 |
| filters 下推到所有召回层 | 租户/权限过滤穿透到每一路召回 |
| 过期过滤先于打分 | 失效/旧版本内容不进候选集 |

---

## 5. 参考出处

| 设计 | 源码位置 |
|---|---|
| 多信号融合主流程（9 步） | `mem0/memory/main.py` `_search_vector_store`（约 1642 行起） |
| 打分与融合公式 | `mem0/utils/scoring.py` `score_and_rank` |
| BM25 归一化与自适应参数 | `mem0/utils/scoring.py` `get_bm25_params` / `normalize_bm25` |
| 实体 boost 与轮换惩罚 | `mem0/memory/main.py` `_compute_entity_boosts`（约 1747 行起） |
| 可插拔 reranker | `mem0/reranker/cohere_reranker.py` |
| 过期过滤 | `mem0/memory/main.py` `_payload_is_expired` 调用点 |
| 能力协商（返回 None） | `mem0/vector_stores/base.py` `keyword_search` 契约 |
