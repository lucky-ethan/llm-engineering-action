# 13 · RAG 评测：从指标到 bad case 闭环

## 总览（总—分结构）

```mermaid
mindmap
  root((RAG 评测))
    为什么要评
      打掉「能用」幻觉
      错误是乘法·要拆开看
      建立质量闭环·防倒退
    评什么（体系）
      RAG Triad 三元组
      检索层 / 生成层 / 端到端
      LLM-as-a-Judge
    用什么评（框架）
      RAGAS
      TruLens
      DeepEval
      Phoenix
    怎么评（落地）
      评测集准备
      评测脚本
      打分标准
      方法论 7 原则
    怎么改（闭环）
      bad case 驱动
      13 个真实案例
      指标 → 环节 → 去改哪
```

| 章 | 回答的问题 | 归属 |
|---|---|---|
| 一 | **为什么评** | 总 · 观念 |
| 二 | **评什么**（体系 + 指标） | 分 · 体系 |
| 三 | **数据从哪来** | 分 · 落地 |
| 四 | **怎么跑**（脚本/稳定性/速度） | 分 · 落地 |
| 四·补 | **评的姿势**（7 原则） | 分 · 方法论 |
| 四·补二 | **分数怎么算** | 分 · 打分标准 |
| 五 | 指标本身的坑 | 分 · 反思 |
| 六 | **怎么改**（13 个 bad case） | 分 · 闭环 |
| 七 | 整体闭环 | 总 · 收口 |
| 八 | 可抄清单 | 总 · 收口 |

---

## 一、为什么 RAG 必须做评测

> **一句话**：不做评测，你只知道「答错了」，但不知道**错在哪一环**。

### 1.1 三条最硬的理由

| 理由 | 说明 |
|---|---|
| **打掉「能用」的幻觉** | Demo 问几个简单问题就能给出「看起来不错」的答案；真实业务里问题立刻暴露：明明有答案却没召回、找到了却还在瞎编 |
| **定位瓶颈在检索还是生成** | **错误在流水线里是"乘法关系"**：检索 80% × 生成 80% = 端到端只有 64%。不评测，你只知道「答错了」 |
| **建立质量闭环、防版本倒退** | 换 embedding / 调参数 / 改切分后，评测能告诉你「整体是变好还是变差」；回归测试防「按下葫芦浮起瓢」 |

### 1.2 为什么 RAG 比普通问答更难评

普通 LLM 问答只需关心「问题 ↔ 答案」；RAG 有**三个要素**——**问题、答案、检索资料**，要评三对关系：

```
        问题 (Query)
          ╱    ╲
    ①Context  ╱ ③Answer
    Relevance ╱  Relevance
        ╱     ╲
   检索资料 ───── 答案
         ②  Faithfulness
```

---

## 二、评估体系：RAG Triad + 三阶段指标

### 2.1 RAG Triad（三元组）——方法论

```mermaid
flowchart TB
    Q["问题 Query"]
    C["检索资料 Context"]
    R["答案 Response"]

    Q -->|"① Context Relevance<br/>找得准吗"| C
    C -->|"② Faithfulness<br/>答得有据吗"| R
    R -->|"③ Answer Relevance<br/>答对题了吗"| Q

    style Q fill:#e8f0fe,stroke:#4a6fa5
    style C fill:#e8f0fe,stroke:#4a6fa5
    style R fill:#e8f0fe,stroke:#4a6fa5
```

> 三个支点，两两关系 —— 不用标准答案也能评。

由 **TruLens** 提出：**不需要标准答案（Ground Truth）**，只分析三个要素的两两关系。

| 维度 | 评估关系 | 核心问题 | 低分意味着 |
|---|---|---|---|
| **Context Relevance**（上下文相关性） | Context ↔ Query | 检索器「找资料」准不准 | 召回一堆噪声（浪费算力 + 干扰 LLM） |
| **Faithfulness / Groundedness**（忠实度） | Response ↔ Context | 模型「写答案」老不老实 | **幻觉**：资料里没有或与资料矛盾的信息 |
| **Answer Relevance**（答案相关性） | Response ↔ Query | 是否完整回答了原始诉求 | 答非所问、不完整 |

> 命名差异：TruLens 叫 Groundedness，RAGAS / DeepEval 叫 Faithfulness，**本质相同**。

### 2.2 三阶段指标——「用哪些尺子量」

```mermaid
flowchart LR
    A["检索层 Retrieval<br/>Context Recall<br/>Context Precision<br/>F1 · MRR · NDCG"]
    B["生成层 Generation<br/>Faithfulness<br/>Answer Relevancy<br/>Answer Correctness"]
    C["端到端 / 工程化<br/>End-to-end Score<br/>鲁棒性 / 安全性<br/>性能 / 成本"]

    A -->|"资料准不准"| B -->|"整体好不好"| C
```

```
检索层（Retrieval）             生成层（Generation）            端到端 / 工程化
─────────────────              ─────────────────              ───────────────
Context Recall   (查全)        Faithfulness    (忠实)         End-to-end Score
Context Precision(查准)        Answer Relevancy(相关)         鲁棒性/安全性
F1 Score                       Answer Correctness (正确性)     性能与成本
MRR / NDCG      (排序位置)      ↑ 需要 Ground Truth
```

几个值得记住的点：

- **Context Precision / Recall 与传统的区别**：传统是「死板」的数学统计（对比文档 ID 是否命中）；这里是**「灵活」的语义评估**——用 LLM 当裁判直接读内容判断有没有用。
- **MRR / NDCG**：不只关心「有没有找到」，还关心「**找得靠不靠前**」。
- **Answer Correctness 是「金标准」**：综合「语义相似度 + 事实准确度」，**需要 Ground Truth**；主流框架里**事实准确度的权重更高**（避免「正确的废话」掩盖事实错误）。
- **Answer Relevancy vs Answer Correctness**：

| 维度 | Answer Relevancy | Answer Correctness |
|---|---|---|
| 核心拷问 | 答非所问了吗？ | 说对了吗？ |
| 依赖标准答案 | 不需要 | 必须 |
| 计算逻辑 | 让 LLM 反向生成问题，看语义像不像 | 语义相似度 + 事实准确度（TP/FP/FN 比对） |

### 2.3 LLM-as-a-Judge——为什么能规模化

- **两种模式**：**无参考评估**（只给 Query+Answer，评语气/偏见/流畅）和**有参考评估**（供 Ground Truth / Context，评事实准确、忠实度）。
- **为什么 RAG 常用它**：Context Relevance / Answer Relevance 涉及复杂语义，人工评估准确但难规模化。LLM-as-a-Judge 起到「放大器」作用——**规模化 + 多维度诊断**（能指出是「事实错误」还是「逻辑混乱」还是「废话太多」）。
- **代价**：**成本高**——要自己手搓数据集、答案生成、评判 prompt、评分维度、评分量表、统计。所以有了下面的框架。

### 2.4 四大评测框架怎么选

| 框架 | 核心特色 | 适合什么场景 |
|---|---|---|
| **RAGAS**（RAG 首选） | 专为 RAG 设计、**支持无参考答案**、独立不绑定任何 RAG 框架 | 评估**纯 RAG 系统** |
| **TruLens** | 提出 RAG Triad、**全链路可观测**（可回溯到具体环节）、Dashboard 多版本并行 | 复杂的**智能体**，诊断「流程中哪里出错」 |
| **DeepEval** | **像 pytest 一样写单测**、30+ 指标（含安全/Agent 指标）、红队测试 | 集成 **CI/CD** 防上线回退 |
| **Phoenix** | 生产级监控 + **告警与根因分析** + 把线上 bad case 转成测试集 | **线上监控 + 数据闭环** |

### 2.5 RAGAS 五大指标的计算逻辑（必懂）

| 指标 | 计算方式 |
|---|---|
| **Context Precision** | **Precision@k 的加权平均**；相关度由 LLM 判断（V_k ∈ {0,1}） |
| **Context Recall** | 把**参考答案拆成「声明」（Claims）**，逐条去检索上下文找证据；得分 = 被支持的声明数 / 总声明数 |
| **Answer Relevancy** | **反向重构**：由回答反向生成 N 个问题 → 与原问题算余弦相似度 → 取平均 **（不需要 Ground Truth）** |
| **Faithfulness** | 把**回答**拆成声明 → 逐条看能否从检索上下文推断出来 → 支持数 / 总数 |
| **Answer Correctness** | **语义相似度 + 事实正确性（F1）** 加权平均；F1 = TP / (TP + 0.5·(FP + FN))；可设 threshold 转 0/1 |

**关键理解**：
- **Context Precision 看「排序」**：改一下上下文顺序，分数会从 1.0 掉到 0.64（不相关的排前面 → Precision@k 都被拉低）。
- **Context Recall / Faithfulness 是「拆声明再取证」**——所以 **Ground Truth 里多一句「原文没有的」话，就能把召回率拉低**（后面 bad case 会讲）。
- **Answer Relevancy 的「反向重构」的漏洞**：它只测「**切不切题**」，不测「**完不完整**」——这是后面「自定义 Helpfulness 指标」的动因。

---

## 三、评测数据集怎么准备

### 3.1 一条数据从哪来（四类来源，两类目标）

| 目标 | 来源 | 产出 |
|---|---|---|
| 要「**问题 + 真实答案**」 | **LLM 生成** / **历史数据加工**（客户咨询/工单/论坛）/ **人工构建** | 问题 + Ground Truth |
| 要「**AI 回答 + 参考资料**」 | **线上 AI 问答**（把问题丢给 RAG 系统） | 回答 + 检索到的上下文 |

> **关键区分**：LLM 生成的那份「参考资料」是**生成标准答案时用的参考资料**，不是 RAG 实际检索回来的。要评 RAG，必须跑一遍系统拿到**实际检索结果**。

### 3.2 用 RAGAS 基于文档生成评测集

`TestsetGenerator` 的流水线（文档 → 测试集）：

```
HeadlinesExtractor（提标题）→ HeadlineSplitter（按标题切）
→ SummaryExtractor（提摘要）→ CustomNodeFilter（筛高信息密度片段）
→ EmbeddingExtractor（向量化）→ ThemesExtractor + NERExtractor（主题/命名实体）
→ CosineSimilarityBuilder + OverlapScoreBuilder（跨段关联，造多跳题）
→ Generating personas（用户画像）→ Generating Scenarios（场景）→ Generating Samples（最终样本）
```

产出 CSV：**用户问题 + 参考内容 + 标准答案**（注意：**没有 AI 回答**）。

### 3.3 怎样的评测集算「好的评测集」（4 个特征）

| 特征 | 要点 |
|---|---|
| **题型丰富** | 简单事实查询 / **多跳推理** / **模糊或对抗性提问**（测会不会胡编、能不能说「我不知道」）/ 长文本综合 |
| **严格贴合业务** | 别用 HotpotQA 这类通用集；问题措辞要符合行业术语 |
| **高质量的 Ground Truth** | **必须人工审核**——标尺歪了，评测就没意义 |
| **能支撑多维度评估** | 要能拿到 用户问题 / AI回答 / 参考答案 / 参考资料 四件套 |

### 3.4 该做多大 & 怎么攒——项目里的经验

**规模建议（按阶段）**：

| 阶段 | 条数 |
|---|---|
| 流程跑通 | 10–20 条 |
| 日常开发/快速迭代 | **50–100 条**（黄金测试集，几分钟跑完） |
| 上线前验收 | 200–500+ 条 |

> 一句话：**「100 条人工校验的高质量问答对，远比 1000 条 AI 自动生成但未审核的数据有价值。」**

**构成原则**：
1. **尽量用线上真实对话/工单/客诉/论坛**（黄金数据）—— 而且**刻意保留一部分「知识库里没有答案」的问题**，用来测**拒答能力**；
2. 线上数据不足就用 LLM **扩展问题**（换问法、加错别字/口语/干扰信息，考鲁棒性）；
3. 纯 AI 生成 → **必须人工抽检**；
4. 用线上数据前，**做 PII 脱敏**。

**如果 AI 生成，用什么模型**：优先顶尖闭源模型（GPT/Claude 旗舰）；用开源至少要 **70B 以上**，否则幻觉严重。

### 3.5 怎么拿到「AI 的回答 + 参考资料」——DatasetController

项目里专门写了一个 `/dataset/generate` 接口，**复用知识库 RAG 流程**（不是另写一套）：

```
创建临时会话（user = dataset-generator）
→ 存用户消息 + 存 assistant 消息
→ intentRecognitionService.chat() 识别意图
→ chatApplicationService.doChat(ChatParam) 流式产出
   │  过滤掉 [PROGRESS] / [REFERENCE] / [CARD_*] / [DONE] 等控制事件
   └─ 只拼接「答案 token」→ answer
→ 从落库的 assistant 消息读 getRagReferences() → chunkContent 列表
→ 返回 { question, answer, references }
```

这样**跑完测试集里所有问题**，就得到评测所需的四件套：

```
generated_dataset.csv 列：user_input | reference | response | retrieved_contexts
```

（`retrieved_contexts` 存的是 `\n\n` 分隔的字符串；读回来要 `split('\n\n')`。）

---

### 3.6 数据集准备的完整流程（一张图）

```mermaid
flowchart TB
    subgraph SRC["来源：怎么拿到「问题 + 标准答案」"]
        A1["线上真实对话 / 工单 / 客服记录"]
        A2["RAGAS TestsetGenerator<br/>基于文档生成"]
        A3["人工构建"]
    end

    subgraph B["加工"]
        B1["清洗 + PII 脱敏"]
        B2["人工抽检修正 Ground Truth"]
    end

    subgraph RUN["跑出「AI回答 + 真实参考资料」"]
        C1["DatasetController<br/>复用 RAG 主流程"]
        C2["过滤控制事件<br/>只留答案 token"]
        C3["从落库消息取<br/>getRagReferences()"]
    end

    D["评测集四件套<br/>user_input / reference /<br/>response / retrieved_contexts"]

    A1 --> B1 --> B2
    A2 --> B2
    A3 --> B2
    B2 --> C1 --> C2 --> D
    C1 --> C3 --> D
```

> 关键：**reference 来自来源，response/contexts 来自系统** —— 两拨数据凑齐，才能评 5 个指标。

---

## 四、跑评测：脚本、稳定性、速度

### 4.1 评测脚本 `eval.py` 的骨架

```
读 generated_dataset.csv
  ↓ 对每一行（并发）
  ├─ 解析 retrieved_contexts（split('\n\n')）
  └─ 并发的 5 个 ascore：
       ContextPrecision / ContextRecall / AnswerRelevancy / Faithfulness / AnswerCorrectness
  ↓ asyncio.gather
写 evaluation_results.csv
```

**关键点**：
- 用 **`AsyncOpenAI` + `asyncio.gather`**（见 4.3）；
- 评测 LLM 设 **`temperature=0` + `seed=42`**（降随机）；
- 一个易踩的坑：**`The output is incomplete due to a max_tokens length limit`** —— 拆声明时会一次输出很多 JSON，**要把 `max_tokens` 开大**（脚本里给了 10240），否则 JSON 被截断。

### 4.2 评测结果不稳定怎么办（RAGAS 的幻觉）

**现象**：`answer_relevancy` 分数不固定（0.9 和 0.7 之间跳），甚至出现「不完整的回答反而分更高」。

**两个原因**：
1. **两个答案语义太接近** —— 「法国在西欧,首都是巴黎」和「法国在西欧」在向量空间里拉不开距离；而且 `answer_relevancy` 只管**切题**（不跑偏就给高分）不管**完整**；
2. **裁判模型本身有幻觉/波动** —— 它生成的「反向问题」质量不稳。

**四个对策**：

| 对策 | 说明 |
|---|---|
| **扩大测试集取平均（必做）** | 小样本单次评估极易受偶然因素干扰 |
| **换更强/更合适的评估模型** | 必要时靠人工打标兜底；大厂会用微调的专门裁判模型 |
| **多次评估求平均** | 同一组数据重复评多次，取均值降低波动（有成本） |
| **调参数** | `temperature=0`、`seed=42` |

### 4.3 如何加速（5 招）

| 招 | 说明 |
|---|---|
| **异步并发架构** | `AsyncOpenAI` + `asyncio.gather`：成百上千条同时发，不排队 |
| **单条数据内多指标并行** | 一条数据 5 个指标 `gather`，耗时 = 最慢的那个，而不是 5 个之和 |
| **关思考模式** | `extra_body={"chat_template_kwargs": {"enable_thinking": False}}`，删掉大量推理 token |
| **纯内存字符串处理** | `split('\n\n')` 比 `ast.literal_eval`/正则轻得多 |
| **全局资源复用** | 客户端、llm、embeddings 放全局作用域，复用连接池 |

### 4.4 评测执行流程（脚本在干什么）

```mermaid
sequenceDiagram
    participant M as eval.py
    participant F as generated_dataset.csv
    participant L as 评测 LLM
    participant E as Embedding
    participant O as evaluation_results.csv

    M->>F: 读所有行
    loop 每行并发（asyncio.gather）
        M->>L: Context Precision
        M->>L: Context Recall
        M->>L: Answer Relevancy
        M->>E: 算语义相似度
        M->>L: Faithfulness
        M->>L: Answer Correctness
        M->>E: 算语义相似度
        L-->>M: 5 个分数
    end
    M->>O: 写出结果
```

**一条数据的 5 个指标是并行的**（耗时 = 最慢的那个，而不是 5 个之和）。

### 4.5 完整评测脚本 `eval.py`

> 这一份可直接改路径跑（RAGAS ≥ 0.4.3）。核心就是「**读 CSV → 并发评 5 个指标 → 写 CSV**」。

```python
import asyncio, csv, os
import pandas as pd
from openai import AsyncOpenAI
from dotenv import load_dotenv
from ragas.llms import llm_factory
from ragas.embeddings.base import embedding_factory
from ragas.metrics.collections import (
    ContextPrecision, ContextRecall, AnswerRelevancy, Faithfulness, AnswerCorrectness
)

load_dotenv()

# ---------- 1. 全局资源：只建一次，复用连接池 ----------
client = AsyncOpenAI(api_key=os.getenv("OPENAI_API_KEY"))

eval_llm = llm_factory(
    "qwen3.6-plus",
    client=client,
    temperature=0,     # 固定随机性
    seed=42,
    extra_body={"chat_template_kwargs": {"enable_thinking": False}},  # 关思考，省 token
    max_tokens=10240,  # 拆声明会长，必须开大
)
embeddings = embedding_factory("openai", model="text-embedding-v4", client=client)

# ---------- 2. 五个指标 ----------
scorers = {
    "Context Precision": ContextPrecision(llm=eval_llm),
    "Context Recall":    ContextRecall(llm=eval_llm),
    "Answer Relevancy":  AnswerRelevancy(llm=eval_llm, embeddings=embeddings),
    "Faithfulness":      Faithfulness(llm=eval_llm),
    "Answer Correctness": AnswerCorrectness(llm=eval_llm, embeddings=embeddings),
}


def split_contexts(raw: str) -> list[str]:
    """CSV 里的 retrieved_contexts 是用 \n\n 拼起来的字符串"""
    if not raw or pd.isna(raw):
        return []
    return [part.strip() for part in str(raw).split("\n\n") if part.strip()]


async def evaluate_single_row(row: dict):
    """对一条数据，5 个指标并发评"""
    try:
        user_input = row["user_input"]
        response   = row["response"]
        reference  = row["reference"]
        contexts   = split_contexts(row["retrieved_contexts"])

        cp, cr, ar, f, ac = await asyncio.gather(
            scorers["Context Precision"].ascore(
                user_input=user_input, reference=reference, retrieved_contexts=contexts),
            scorers["Context Recall"].ascore(
                user_input=user_input, reference=reference, retrieved_contexts=contexts),
            scorers["Answer Relevancy"].ascore(
                user_input=user_input, response=response),
            scorers["Faithfulness"].ascore(
                user_input=user_input, response=response, retrieved_contexts=contexts),
            scorers["Answer Correctness"].ascore(
                user_input=user_input, response=response, reference=reference),
        )
        return {
            "user_input": user_input,
            "Context Precision": cp.value,
            "Context Recall": cr.value,
            "Answer Relevancy": ar.value,
            "Faithfulness": f.value,
            "Answer Correctness": ac.value,
        }
    except Exception as e:
        print(f"[评测出错] {e}")
        return None


async def main():
    rows = list(csv.DictReader(open("generated_dataset.csv", encoding="utf-8")))
    print(f"共 {len(rows)} 条，开始并发评测...")

    results = await asyncio.gather(*[evaluate_single_row(r) for r in rows])
    valid = [r for r in results if r]

    with open("evaluation_results.csv", "w", newline="", encoding="utf-8-sig") as f:
        w = csv.DictWriter(f, fieldnames=list(valid[0].keys()) if valid else [])
        w.writeheader()
        w.writerows(valid)
    print(f"评测完成，有效 {len(valid)} 条 → evaluation_results.csv")


if __name__ == "__main__":
    asyncio.run(main())
```

**几个按钮（参数）怎么调**：

| 参数 | 作用 | 建议 |
|---|---|---|
| `temperature=0` + `seed=42` | 降低裁判模型的随机性 | 必设；否则同一份数据两次跑分不同 |
| `enable_thinking: False` | 关思考链 | 快且省；但复杂判断质量可能略降 |
| `max_tokens` | 拆声明输出 JSON 的长度 | **必须开大**（10240），否则报 `incomplete due to max_tokens` |
| `split("\n\n")` | 切上下文 | 上游拼接的格式要和这一致 |
| 并发量 | 同时发多少条 | 按 API QPS 限制加 `asyncio.Semaphore(N)` |

---

---

## 四·补 · 评测方法论的 7 条原则

> 前三节讲的是「用什么评」，这一节讲「**评的姿势**」——决定评测有没有可信度。

### 原则 1：先有评测集，再谈优化

**没有评测，优化就是盲调**。你改了一个参数，分数涨了还是跌了？不知道。评测集是**所有优化的对照组**——没有它，所有「我觉得好了」都是自我感觉。

### 原则 2：错误是「乘法」，指标要拆开看

端到端准确率 = 检索准确率 × 生成准确率。看总分没用，**要能分开看**：
- **检索层分数低** → 去改切分 / 分词 / 改写 / 融合 / 重排
- **生成层分数低** → 去改提示词 / 换模型 / 调温度

### 原则 3：指标要能定位到「哪一环坏了」

每个指标对应一个**具体的可修复点**，这是评测和「随便打个分」的本质区别：

| 指标低 | 指向的环节 | 去改哪里 |
|---|---|---|
| Context Recall | 检索没召回 | 切分、分词、Query 改写、召回阈值 |
| Context Precision | 排序不对 / 噪音多 | RRF 融合、去重键、重排阈值、保序 |
| Faithfulness | 模型瞎编 | 提示词（严禁编造）、换模型 |
| Answer Relevancy | 答非所问 | 提示词、问题理解 |
| Answer Correctness | 事实错 / 不完整 | 对照 Ground Truth，查是系统错还是基准错 |

### 原则 4：Ground Truth 也要被质疑

「标准答案」**不是绝对真理**，它本身会错：
- 人工标注偏差（疲劳、盲区、主观）
- **答案随时间变化**（产品升级 → 旧答案过时）
- 模型幻觉（AI 生成 GT 时）
- 数据污染

**查出答案正确率低时，第一反应应该是「拿原文逐句对一遍 GT」**，而不是立刻去改系统。

### 原则 5：测试集要「有敌意」

- **必须包含「知识库里没有答案」的题** → 测拒答（不然系统会瞎编）
- **模糊/对抗性提问** → 测鲁棒性
- **多跳推理** → 测跨段能力
- **只考简单事实题 → 系统拿高分但不可信**

### 原则 6：稳定性是评测的前提

同一份数据跑两次分数不一样 → 这份评测没有用。
**对策**：`temperature=0` + `seed=42` + 多次取平均 + 扩大样本量。**小样本单次评估的结论，不成立。**

### 原则 7：评测要可回归

评测集是「**黄金测试集**」——每次改动后重跑一遍，**分数能对比**：
- 改了 A 之后，B 的老问题有没有复发？
- 换了 embedding 后，整体是升还是降？

> 评测的终极形态 = **CI 里的回归测试**（DeepEval 那类「像写单测一样写评测」就是这个思路）。

---

## 四·补二 · 打分标准：每个指标到底怎么算分

> 只给「0 到 1 之间」是不够的——**分数是怎么来的**决定了你能不能看懂它、能不能调它。

### 1. Context Precision：Precision@k 的加权平均

- 对每个位置 k，算 **Precision@k** = 前 k 条里相关条数 / k
- 再按「是否相关」加权求平均
- **相关与否由 LLM 判**（V_k ∈ {0,1}）

**例子**（4 条上下文，前 3 条相关、第 4 条不相关）：

| k | 内容 | 相关? | Precision@k |
|---|---|---|---|
| 1 | 相关 | 1 | 1/1 = 1.0 |
| 2 | 相关 | 1 | 2/2 = 1.0 |
| 3 | 相关 | 1 | 3/3 = 1.0 |
| 4 | 不相关 | 0 | 3/4 = 0.75 |

加权和 = 1.0×1 + 1.0×1 + 1.0×1 + 0.75×0 = **3.0**，除以相关数 3 → **1.0**。
**把不相关的挪到第 1 位** → 得分掉到 **~0.64**（这就是「顺序敏感」的由来）。

> 所以它叫「**上下文精度**」：不仅看有没有相关，还看**相关的是不是排在前面**。

### 2. Context Recall：声明级召回率

```
Context Recall = 参考答案里「能被检索上下文支持」的声明数 / 参考答案的总声明数
```

三步：
1. **拆声明**：把 Ground Truth 拆成不可再分的客观事实（Claims）
2. **逐条取证**：每个声明去 retrieved contexts 里找依据，找到=**Attributed**，找不到=**Not Attributed**
3. **算比例**：支持的声明数 ÷ 总声明数

**例子**：GT 拆出 3 条声明（断桥/苏堤/雷峰塔），全部能在上下文找到 → **1.0**。
若 GT 多了「三潭印月」，但上下文没有 → 3/4 = **0.75**。

> **关键**：这就是「GT 里多一句原文没有的话 → 召回率被拉低」的机制（bad case #12）。

### 3. Faithfulness：回答的声明有多少有据

**和 Context Recall 对称**，但拆的是**回答**：

```
Faithfulness = 回答里「能被检索上下文支持」的声明数 / 回答的总声明数
```

**例子**：回答里 2 个声明（一个对、一个幻觉）→ **0.5**。
**越低 = 幻觉越多**。

### 4. Answer Relevancy：反向重构的余弦相似度

```
① 用 LLM 根据「回答」反向生成 N 个可能的问题
② 计算这些反向问题 与 原始问题 的语义相似度
③ 取平均值
```

- **不需要 Ground Truth**；
- 只衡量「切不切题」——**不衡量完整性**（answer_relevancy 的先天缺陷，后面会讲）。

### 5. Answer Correctness：语义 + 事实 F1

```
Answer Correctness = 语义相似度 × w1 + 事实正确性(F1) × w2
```

**事实正确性 F1**：

```
F1 = TP / (TP + 0.5 × (FP + FN))
```

| 项 | 含义 |
|---|---|
| **TP** | 在标准答案和生成答案中都存在的事实 |
| **FP** | 只在生成答案里存在（多出的 / 编造的） |
| **FN** | 只在标准答案里存在（生成答案缺失的） |

> 主流框架里 **事实准确度的权重更高**——避免「正确的废话」掩盖事实错误。
> 可设 `threshold`，把 `0~1` 的分数转成 `0/1`（达到阈值 = 1）。

### 6. 指标之间的「依赖矩阵」——该准备哪些数据

| 指标 | 问题 | AI回答 | 参考材料 | 标准答案 | LLM | Embedding |
|---|---|---|---|---|---|---|
| Context Precision | ✅ | | ✅ | ✅ | ✅ | |
| Context Recall | ✅ | | ✅ | ✅ | ✅ | |
| Answer Relevancy | ✅ | ✅ | | | ✅ | ✅ |
| Faithfulness | ✅ | ✅ | ✅ | | ✅ | |
| Answer Correctness | ✅ | ✅ | | ✅ | ✅ | ✅ |

**读法**：
- 只有 **问题 + AI回答 + 上下文**，就能评 **Faithfulness / Answer Relevancy**（不需标准答案）；
- 有 **标准答案（reference）**，才能评 **Context Precision / Recall / Answer Correctness**；
- **Answer Relevancy 和 Answer Correctness 需要 Embedding**（算语义相似度）。

> 这就是为什么评测集必须凑齐「四件套」：**user_input / response / retrieved_contexts / reference**。

### 7. 自定义打分：LLM-as-a-Judge 的评分量表怎么写

**通用结构（Helpfulness 是范例）**：

```
① 先判「回答类型」——direct_answer / clarification / refusal / evasive
② 再按维度打分——诉求推进 / 可操作性 / 完整性 / 清晰度
③ 设「特殊情境豁免」——如用户前提有误被纠正、如实告知客观限制 → 视为最优处理
④ 分数锚点——Level 1~10，每级写清「什么样」
⑤ 输出严格 JSON——{response_type, level, reason}
```

**BARS（行为锚定量表）的核心是「每一级都能举例子」**——不是「1=很差、10=很好」，而是：

- `[10] 完美解决：诉求完整解决，信息准确，步骤可直接照做`
- `[7] 明显有用：明确推进了诉求，个别非关键细节缺失`
- `[3] 帮助有限：几乎没有推进诉求`
- `[1] 无用或误导：完全无关，或给出错误指引把用户带偏`

**判分阈值**：项目里 **level ≥ 7 算「比较好」**。

> **为什么锚点要具体**？—— 因为裁判模型只会照着「它看到的描述」对齐。你写「很好」它没法判，你写「诉求实质解决或本轮已给最优处理」它就能判。

### 8. 打分的「合理性」检查

| 检查 | 怎么查 |
|---|---|
| 分数和直觉一致吗 | 挑高分/低分的 case 人工看一遍 |
| 排序敏感吗 | 把上下文顺序打乱，Context Precision 应该掉 |
| 声明级敏感吗 | GT 加一句原文没有的话，Recall 应该掉 |
| 重复稳定吗 | 同数据跑 3 次，分数波动多大 |
| 分布合理吗 | 看是不是全是 0.9+（说明裁判太松） |

---

## 五、评价指标背后的「坑」与改进

### 5.1 Answer Relevancy 的「偏差」：切题 ≠ 有用

上线后 `answer_relevancy` 会误报——**两类错配**：

- **切题但没用 → 给高分**：用户问「GPS 信号弱怎么解决」，AI 答「可能原因有 123」解释了一通，完全跑题于「要的是具体排查步骤」——但语义上完全切题，得分 0.9+；
- **有用但低分**：用户只丢一个车牌号，AI 直接识别出隐性意图（查质保）给出结论——**反向重构的问题与原问题相似度极低**，被判低分。

**解法：自定义 `Answer Helpfulness` 指标（LLM-as-a-Judge，1–10 级）**

核心判据：**评的是「是否帮到用户」，而不是「字面上与问题是否相似」**。

- 先判**回答类型**：`direct_answer` / `clarification` / `refusal` / `evasive`
- 再按 **4 个维度**打：**诉求推进 / 可操作性 / 完整性 / 清晰度**
- 设**特殊情境豁免**：用户前提有误的纠正、客观不可变更的限制、提问过于宽泛、系统确无记录——**如实告知 + 给出合理下一步 → 视为「当前情境下最优处理」高分**
- 分数锚点 Level 1–10（**level ≥ 7 算比较好**）

> 项目里的实测：上线后**告警误报率降低 60%+**。

### 5.2 指标体系的可操作性结论

- 指标不是越多越好——**要能定位到「哪个环节坏了」**；
- **指标本身也可能有偏差**（如 answer_relevancy）——必要时自建业务指标；
- 评测集**要能撑起多指标**，否则只有总分没诊断价值。

---

## 六、bad case 驱动优化：13 个真实案例

> 这是这套课最值钱的部分：**每个 bad case 都是「发现一个指标低 → 定位原因 → 改一处 → 重跑评测看分数」的闭环**。

### 6.1 总览：优化链路的演进

```
第一轮（某车型的「超级桌面」如何开启？——召回率低）
   ├─ mineru 标题全变 1 级 → 用 PDF 书签重建多级标题
   ├─ 中文分词没生效（IK 没用上）→ 建索引模板/重建索引
   └─ 问题改写把 userId+时间硬拼进 query → 业务上下文下沉到 SQL 检索器
   → Context Recall 从 0.09 提升到 0.73
第二轮（同一个问题——上下文准确率低）
   ├─ 引用补全用 HashMap 去重导致乱序 → 改 LinkedHashMap（保序）
   └─ 重排后 minScore 没有拦截负分 → 加 minScore=0.6
   → Context Precision 从 0.5 → ~0.8 → 0.9999
第三轮（答案质量）
   ├─ 提示词优化（术语统一/严禁编造/聚焦核心/图片幻觉）
   ├─ 修 Ground Truth（文档升级过时）
   ├─ 换模型（忠诚度低）
   └─ 分层拒答（知识库没有的题）
```

### 6.1.1 指标到动作：13 个案例归成 4 类

```mermaid
flowchart LR
    M["哪个指标低"] --> R1["Context Recall 低<br/>（没召回）"]
    M --> R2["Context Precision 低<br/>（排序乱/噪音）"]
    M --> R3["Faithfulness / Correctness 低<br/>（答错/幻觉）"]
    M --> R4["该拒未拒 / 误报"]

    R1 --> A1["切分：mineru 多级标题→书签XML<br/>分词：IK 索引模板<br/>改写：业务上下文下沉<br/>融合：chunkId 去重"]
    R2 --> A2["保序：HashMap→LinkedHashMap<br/>阈值：minScore=0.6 精筛"]
    R3 --> A3["提示词 4 改<br/>换 RAG 专用模型<br/>修正 Ground Truth"]
    R4 --> A4["分层拒答<br/>自定义 Helpfulness"]
```

> 读法：**指标低 → 落到某类环节 → 只改这一类**，别一次全改（否则不知道是哪处起效）。

### 6.2 逐条拆解

| # | bad case | 现象 | 根因 | 解决 | 效果 |
|---|---|---|---|---|---|
| 1 | 「超级桌面」如何开启 | **Context Recall 0.09**（召回率极低） | (a) mineru 把标题全变 1 级 → 分段粒度粗糙；(b) 中文分词按单字切（IK 没用上）；(c) 改写 query 被污染（硬拼 userId+时间）；(d) RRF 融合乱序重复 | 见下 4 条 | **0.09 → 0.727** |
| 2 | ↑ 的成因 1 | 标题全 1 级 | mineru 默认不支持多级标题（官方方案用字号判断，效果不好） | **用 PDF 书签（XML）重建标题层级**：解析 XML 得「标题→INDENT」，把 md 里的一级标题替换成对应级数；没命中的降级为正文（跳过代码块） | 多级标题恢复 |
| 3 | ↑ 的成因 2 | 明明相关的内容召不回 | ES 里装了 IK 分词器但**没用上**，中文按单字切（每个汉字一个 token） | 建组件模板（ik_max_word/ik_smart）+ 索引模板 + **重建索引** | 中文分词生效 |
| 4 | ↑ 的成因 3 | 向量召回偏移、BM25 打分异常 | 改写结果被硬拼 `"我的用户Id是: <用户ID>, 现在是: <时间>"` → embedding 被噪声拉偏；BM25 命中「用户」等噪声词 | **职责下沉**：QueryTransformer 输出回归纯净；只有 **SQL 检索器**才在调用前拼业务上下文 | Query 回归语义层 |
| 5 | ↑ 的成因 4 | 同一 chunk 在结果里重复 + 排序乱序 | langchain4j 的 RRF 用 `Map<Content, Double>` 累加，但 **Content 没重写 equals/hashCode** → 同一个 chunk 被当作两个 key | 建一个 Content 子类（**按 chunkId 重写 equals/hashCode**）+ 定制 RRF（入参收窄为它，强制包装）+ 检索器结果按 score 兜底降序 | 去重 + 正确排序 |
| 6 | 同一问题——**上下文准确率低**（0.5） | 召回率上来了，准确率掉到 0.5 | **引用补全用 `Collectors.toMap` 三参默认返回 HashMap → 无序**，把 Reranker 的相关度顺序打乱（RAGAS 的 Context Precision 对顺序敏感） | 改 **四参 `LinkedHashMap::new`** | **0.5 → ~0.8** |
| 7 | ↑ 的成因 2 | 有些 rerankScore 是 **-1.03**（负分）也被留下 | 只设了 `maxResults(5)`，**没有 `minScore`** —— 精排只用了一半（知道谁更相关，但不知道谁「差到不该用」） | 加 **`minScore(0.6)`**；配合 ES KNN 的 minScore=0.5 → 形成「**粗筛→精排→精筛**」三段漏斗 | **0.8 → 0.9999** |
| 8 | 答案准确率低 | 编造图片 URL、答非所问（小贴士发散） | 提示词用「上下文」语义模糊；「允许通用知识补充」给了幻觉空间；分段太大 | **系统提示词 4 改**：①「上下文」→「参考资料」；②「允许补充」→「**严禁编造**」；③ 聚焦核心、禁止发散；④ **图片幻觉防治**（无真实图片 URL 禁生成 Markdown 图片） | 答案正确性提升 |
| 9 | 壁纸 / 迎宾 / ETC（车载功能） | 召回率低、答案准确率低 | **Ground Truth 本身错了**（系统升级 → 旧答案过时；官方回答与文档不一致） | **改 Ground Truth**（按最新文档重写）——另外还讲了 GT 失真的 4 类原因：人工标注偏差 / 答案随时间变化 / 模型幻觉 / 数据污染 | 答案正确率 **0.59 → 0.83** |
| 10 | 车载记录仪视频怎么调出来 | **Faithfulness < 0.6**（忠诚度低） | 模型幻觉：编造了文档里没有的文件路径结构（如 `/DCIM/xxx/...`） | **RAG 生成环节换专用模型**（新建 `ragChatModel`，与意图/改写等通用模型**解耦**；temperature 0.2、关 thinking） | 忠诚度回到 1 |
| 11 | 怎么给语音助手改名字 | 五个指标全低（precision 0 / recall 0 / faithfulness 0） | **知识库里根本没有这个信息**（文档没有提到该语音助手的自定义功能） | **分层拒答**（见 6.3）——拒答率替代其它指标；再人工识别拒答问题、**补充知识** | 该拒的就拒 |
| 12 | 「记录仪视频支持直接发手机吗」 | 召回率 0.667 | **GT 里多了一句「某分享方式」**——原文根本没提；Context Recall 是「拆声明→逐条对上下文」，这多出的一句直接拉低分 | **删掉 GT 里原文没有的内容** | recall 0.667 → **1.0** |
| 13 | 自定义指标 | answer_relevancy 误报 | 切题≠有用 | 自定义 **Answer Helpfulness**（1–10 级） | 误报率 **-60%+** |

### 6.3 分层拒答：把「该说不」做成结构

**优化前**：拒答指令散落在提示词各处，只有两条笼统规则 → 模型分不清「完全无关」和「领域内但资料不足」→ **该拒时不拒，不该拒时全拒**。

**优化后**：统一引入 **`## 拒答规则（优先级从高到低）`** 的结构化分级：

| 优先级 | 规则 | 处理 |
|---|---|---|
| 1（最高） | 完全无关问题 | 直接拒答 + 声明服务范围 |
| 2 | 需实时确认/人工介入 | 引导到正式渠道 |
| 3 | 领域相关但**参考资料无覆盖** | 坦诚告知无资料 + 引导渠道 |
| 4 | 参考资料**仅部分覆盖** | 回答有据部分 + 补充引导 |
| 5（最低） | 严禁编造兜底 | 宁可拒答不可杜撰 |

> 每个场景（售前/投诉/维保/技术支持）**拒答话术按业务定制**。
> **重要**：拒答的问题不再评召回率/准确率，**改看「拒答率」**；再把拒答的问题捞出来，确认「真缺资料 → 补知识库」。

### 6.4 一个贯穿的教训：先怀疑评测基准，再怀疑系统

> **「当答案准确率低时，除了怀疑 RAG 系统，还要怀疑 Ground Truth。」**

- Ground Truth 失真的 4 个来源：**人工标注的固有偏差**、**答案随时间变化**（产品升级）、**模型幻觉**（AI 生成 GT 时）、**数据污染**；
- 判别方法：翻原文逐句对照（比如某功能开通路径，文档写的是「设置 > 连接 > 某菜单」，GT 里写的是另一条）；或者像 #12 那样发现「GT 里有原文没有的话」。

---

## 七、评测体系的落地：一张闭环图

```mermaid
flowchart TB
    subgraph PREP["准备"]
        A1["知识文档"] --> A2["RAGAS TestsetGenerator<br/>或 线上真实对话/工单"]
        A2 --> A3["人工抽检修正<br/>(Ground Truth)"]
        A3 --> A4["评测集 CSV<br/>问题 + reference"]
    end
    subgraph GEN["生成四件套"]
        A4 --> B1["DatasetController /dataset/generate<br/>复用 RAG 主流程"]
        B1 --> B2["AI 回答 + 检索到的参考资料"]
    end
    subgraph EVAL["评测"]
        B2 --> C1["eval.py<br/>5 指标并发"]
        C1 --> C2["evaluation_results.csv"]
        C2 --> C3["看分数：哪个指标低？"]
    end
    subgraph FIX["bad case 定位"]
        C3 --> D1["召回/排序问题 → 切分/分词/改写/RRF/minScore"]
        C3 --> D2["忠实度低 → 提示词/模型"]
        C3 --> D3["该拒未拒 → 分层拒答"]
        C3 --> D4["疑似基准问题 → 核 Ground Truth"]
    end
    D1 --> C1
    D2 --> C1
    D3 --> C1
    D4 --> C1
```

**支撑这套闭环的评测工程细节**：

- **稳定**：temperature=0 + seed=42 + 多次取平均 + 扩大测试集；
- **快**：asyncio 并发 + 单条内指标并行 + 关 thinking + 全局复用客户端；
- **可控成本**：max_tokens 开够、尽量少调（多次评估有成本）；
- **评测是「可回归」的**：同一份评测集反复跑，**分数要能对比**.

---

## 八、可直接抄走的「评测建设清单」

| # | 要点 |
|---|---|
| 1 | 先建评测集再谈优化——**没有评测，优化就是盲调** |
| 2 | 评测集优先用**线上真实问题**，并**刻意保留「无答案」的题**测拒答 |
| 3 | **Ground Truth 必须人工抽检**；怀疑 GT 本身（过时/多写/漏写） |
| 4 | 指标选 **RAGAS 五件套**起步；**Context Precision 对顺序敏感**，别在中间破坏顺序 |
| 5 | 裁判模型 `temperature=0 + seed=42`，多次评估取平均 |
| 6 | 指标有偏差就**自建业务指标**（如 Helpfulness） |
| 7 | 评测要看「**哪个环节坏**」——检索层的分数 vs 生成层的分数要分开看 |
| 8 | 拒答也要评（**拒答率**），拒答的问题转人工补充知识库 |
| 9 | 优化要**单点验证**：改一处 → 重跑 → 看分数是否真的提升（如 0.09→0.73、0.5→0.8→0.9999） |
| 10 | 换模型是「兜底手段」——先排查 prompt、切分、检索，再换生成模型 |

---

## 附：与本项目已有文档的对应

| 本文主题 | 对应文档 |
|---|---|
| RRF 融合、去重键 | `09-精准召回专题.md`（融合成败在去重键） |
| minScore 阈值分层 | `09-精准召回专题.md`（召回 0.5 / 精排 0.6 的分层） |
| 查询改写、职责边界 | `06-核心技术总结-问题驱动版.md`、`10-各阶段提示词纲要.md` |
| 分层拒答 | `07-AI建设思路-本项目专项.md` |
| MinerU 多级标题 | `11/12-MinerU…`（外部解析器的局限） |
