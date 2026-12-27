# 14 · RAG 评测怎么做：一页总结

> 这一篇把 13 系列（13-1/13-2/13-3）压缩成「**拿到一个 RAG 系统，评测到底该怎么做**」的操作手册。
> 不展开原理，只给**顺序、做法、阈值、坑**。

---

## 一句话总览

```mermaid
flowchart LR
    A["① 建评测集<br/>问题 + GT"] --> B["② 跑系统<br/>拿 AI回答 + 真实上下文"]
    B --> C["③ 跑指标<br/>RAGAS 五件套"]
    C --> D["④ 定位<br/>哪个指标低 → 哪个环节坏"]
    D --> E["⑤ 改一处<br/>重跑对比"]
    E -->|"分数涨 → 保留"| D
```

**评测的本质 = 用一份不变的考卷，逼出每一次改动的真实效果。**

---

## 步骤 0：先想清楚「为什么评」（别跳过）

| 想清楚的问题 | 答案 |
|---|---|
| 不评行不行？ | 不行。**错误是乘法**：检索 80% × 生成 80% = 端到端 64% |
| 评了得到什么？ | **能定位到哪一环坏了**（检索 / 生成），而不是只知道「答错了」 |
| 评完干什么？ | 变成**回归测试**——每次改动后重跑，分数能对比 |

---

## 步骤 1：建评测集（最容易被跳过、最不该跳过）

### 1.1 要凑齐「四件套」

```
user_input  |  reference  |  response  |  retrieved_contexts
用户问题      标准答案        AI 回答      系统真实检索到的上下文
```

> `reference` 来自来源（人工/生成）；`response` + `contexts` 必须**跑一遍 RAG 系统**拿真实的（不是生成 GT 时用的参考材料）。

### 1.2 数据从哪来（按优先级）

| 优先级 | 来源 | 关键提醒 |
|---|---|---|
| 1 | **线上真实对话 / 工单 / 客诉 / 论坛** | **黄金数据**；用前做 PII 脱敏 |
| 2 | 线上数据 + LLM 扩展（换问法 / 加错别字 / 口语 / 干扰） | 测鲁棒性 |
| 3 | 人工构建 | 专业度最高，量少 |
| 4 | RAGAS `TestsetGenerator` 基于文档生成 | **必须人工抽检** |

**必做**：刻意保留一部分「**知识库里没有答案**」的问题 → 用来测拒答。

### 1.3 规模（按阶段）

| 阶段 | 条数 |
|---|---|
| 跑通流程 | 10–20 |
| 日常迭代（黄金测试集） | **50–100** |
| 上线前验收 | 200–500+ |

> 「100 条人工校验 ≫ 1000 条 AI 生成未审核」。

### 1.4 怎么拿到「AI回答 + 真实上下文」

- 复用一个 **DatasetController** 接口：调 RAG 主流程，**过滤掉进度/引用/卡片等控制事件**，只拿答案 token + `getRagReferences()` 的 chunk 内容；
- 输出 CSV，列：`user_input | reference | response | retrieved_contexts`（contexts 用 `\n\n` 拼）。

---

## 步骤 2：选指标（RAGAS 五件套起步）

| 指标 | 一句话 | 需要什么 |
|---|---|---|
| **Context Precision** | 检出来的相关不相关、**排得靠前吗** | 问题 + 参考材料 + 标准答案 + LLM |
| **Context Recall** | 参考答案的**声明**有多少能被上下文支持 | 同上 |
| **Answer Relevancy** | 回答**切题**吗（反向生成问题比相似度） | 问题 + AI回答 + LLM + Embedding |
| **Faithfulness** | 回答的**声明**有多少有据（防幻觉） | 问题 + AI回答 + 上下文 + LLM |
| **Answer Correctness** | 答案**对不对**（语义 + 事实 F1） | 问题 + AI回答 + 标准答案 + LLM + Embedding |

**三个必记**：
- `Context Precision` **对顺序敏感**——别在中间破坏顺序；
- `Context Recall / Faithfulness` 是**拆声明→逐条取证**——GT 多写一句原文没有的话，Recall 就掉；
- `Answer Relevancy` 只测**「切不切题」不测「有没有用」**——有偏差就自建指标（Helpfulness）。

---

## 步骤 3：跑评测（脚本 + 6 个参数）

### 脚本骨架

```python
# 读 CSV → 并发评 5 个指标 → 写 CSV
client  = AsyncOpenAI(api_key=...)
eval_llm = llm_factory("qwen3.6-plus", client=client,
                       temperature=0, seed=42,
                       extra_body={"chat_template_kwargs": {"enable_thinking": False}},
                       max_tokens=10240)
emb = embedding_factory("openai", model="text-embedding-v4", client=client)

# 每行：contexts = raw.split("\n\n"); 5 个 ascore 用 asyncio.gather 并发
```

### 6 个参数（照着设）

| 参数 | 设成 | 为什么 |
|---|---|---|
| `temperature` | **0** | 降随机 |
| `seed` | **42** | 可复现 |
| `enable_thinking` | **False** | 快 + 省 token |
| `max_tokens` | **10240** | 拆声明输出 JSON 会很长，不然被截断 |
| `split("\n\n")` | 与上游拼接一致 | 切上下文 |
| 并发 | `asyncio.gather`（可加 Semaphore） | 成百上千条同时跑 |

### 稳定性 & 加速

- **不稳定** → 扩样本 + 多次取平均 + temp/seed；
- **慢** → 异步并发 + 单条内 5 指标并行 + 关 thinking + 全局复用客户端。

---

## 步骤 4：看分数 → 定位 → 改（**核心**）

### 一张诊断表

| 哪个指标低 | 指向 | 先查什么 |
|---|---|---|
| **Context Recall 低** | 没召回 | 切分粒度 · 中文分词 · Query 改写 · 召回阈值 |
| **Context Precision 低** | 排得乱 / 噪音 | RRF 去重键 · 融合顺序 · 重排阈值（minScore）· 保序 |
| **Faithfulness 低** | 幻觉 | 提示词（严禁编造）· 换模型 |
| **Answer Correctness 低** | 事实错 / 不完整 | **先对照 GT** 看是系统错还是基准错 |
| **全都很低** | 知识库没这个信息 | 拒答 / 补知识 |

### 改的时候守 3 条

1. **单点验证**：改一处 → 重跑 → 看分数是否真的涨（别一次全改）；
2. **先怀疑 Ground Truth**：GT 会过时 / 多写 / 漏写；
3. **换模型是兜底**：先排查 prompt、切分、检索，再换生成模型。

---

## 步骤 5：收口——7 条原则（贴在墙上）

```mermaid
flowchart LR
    A["① 先有评测集<br/>再谈优化"] --> B["② 错误是乘法<br/>分开看"]
    B --> C["③ 指标能定位<br/>哪一环坏"]
    C --> D["④ 质疑 GT<br/>标准答案也会错"]
    D --> E["⑤ 测试集有敌意<br/>含『无答案』题"]
    E --> F["⑥ 稳定性前提<br/>temp=0·seed·多次"]
    F --> G["⑦ 可回归<br/>重跑·分数可对比"]
```

---

## 一张「顺序 Checklist」

- [ ] 想清楚「为什么评」（错误是乘法）
- [ ] 建评测集：四件套凑齐；含「无答案」题；PII 脱敏
- [ ] 选指标：RAGAS 五件套；记住三个必懂
- [ ] 跑脚本：temp=0 + seed=42 + max_tokens 开够 + 并发
- [ ] 看分数 → 按诊断表定位 → 改一处 → 重跑对比
- [ ] 全部通过后：把评测集变成 **CI 回归测试**（DeepEval 那类）

---

## 最后：一张图看完「评测怎么做」

```mermaid
flowchart TB
    A["① 建评测集<br/>线上问题 + LLM生成 + 人工抽检"] --> B["② 跑系统<br/>DatasetController → 四件套"]
    B --> C["③ 跑指标<br/>RAGAS 五件套（temp/seed 固定）"]
    C --> D{"④ 哪个指标低？"}
    D -->|"Recall 低"| E1["切分/分词/改写/阈值"]
    D -->|"Precision 低"| E2["融合/去重键/重排阈值/保序"]
    D -->|"Faithfulness 低"| E3["提示词/换模型"]
    D -->|"Correctness 低"| E4["先核 GT"]
    D -->|"全低"| E5["拒答/补知识"]
    E1 --> C
    E2 --> C
    E3 --> C
    E4 --> C
    E5 --> C
```

---

## 附：详细内容去哪看

| 想深入 | 看哪篇 |
|---|---|
| 为什么评 / RAG Triad / 三阶段指标 / 四框架 / 方法论 7 原则 | `13-1-RAG评测-体系与方法论.md` |
| 评测集准备 / 完整脚本 / 5 指标打分标准 / 诊断决策树 | `13-2-RAG评测-数据与脚本与打分标准.md` |
| 指标本身的坑 / 13 个 bad case / 闭环图 / 建设清单 | `13-3-RAG评测-badcase与建设清单.md` |
| 总览与导航 | `13-RAG评测-从指标到badcase闭环.md` |
