# MinerU 文档解析框架分析：know-engine 是怎么用它的

> 本文分析知识引擎项目中用于**文档转换/解析**的开源框架 **MinerU**（`github.com/opendatalab/MinerU`）——
> 它在项目里的位置、怎么被调用、用的是什么版本/模式，以及 MinerU 框架本身的设计与取舍。

---

## 一、MinerU 是什么

**一句话**：一个开源的**文档解析器**——把 PDF / Word / 图片等**复杂文档**转换成 **LLM 可用的 Markdown / 结构化 JSON**。

| 项 | 内容 |
|---|---|
| 出品 | OpenDataLab（上海人工智能实验室） |
| 热度 | ~85k stars，文档解析领域最主流的开源选择之一 |
| 定位 | 明确不是 RAG / 向量库 / 对话应用——**只做「文档 → 结构化文本」这一段** |
| 核心价值 | 处理 OCR 文本、表格、公式、图片、复杂版面的文档 |
| 技术路线 | 视觉语言模型（VLM）路线；MinerU2.5 是「解耦的视觉语言模型高分辨率文档解析」 |

**支持格式**：PDF（含扫描件）、图片、Word、PowerPoint、Excel、EPUB、HTML、CSV 等。
**不处理纯文本**（`.txt/.md/.rst/.tex`）——建议直接读。

**核心流程（4.x）**：

```mermaid
flowchart LR
    A[输入 PDF/Word/图片] --> B[Doclib 识别/索引]
    B --> C[选质量分层<br/>flash/basic/standard/advanced]
    C --> D[模型引擎解析<br/>ONNX/PyTorch/vLLM]
    D --> E[缓存 → 返回<br/>content + 定位符 + next_request]
    E --> F[可选续读/块级读取]
```

**输出**：Markdown（主）、结构化 JSON、图片（页面/块）、稳定定位符（`doc:{id}/tier:{t}/page:{p}/block:{b}`）。

---

## 二、know-engine 是怎么用 MinerU 的

### 2.1 定位：它是「文档 → Markdown」的转换器

在 know-engine 的文档入库链路里，MinerU 的位置很明确：

```mermaid
flowchart LR
    U[上传文档] --> P{文件类型}
    P -->|PDF / Word| M["<b>MinerU</b><br/>转成 Markdown"]
    P -->|Excel / CSV| X[ExcelSplitter<br/>按行切]
    P -->|Markdown| D[直接用]
    M --> S[切分 → 向量化 → 入库]
    X --> S
    D --> S
```

- `PdfProcessServiceImpl` 和 `WordProcessServiceImpl` 都继承 `MinerUProcessBaseServiceImpl`
- 它们唯一的区别是 `supports()` 判定的文件类型（PDF vs DOC）

### 2.2 调用方式：HTTP 调一个「MinerU 服务」

项目**不是把 MinerU 当 Python 库嵌进来**，而是**把它当独立的 HTTP 服务**去调：

| 配置项 | 值 | 说明 |
|---|---|---|
| `file.parse.api.url` | `http://<主机>:8000` | MinerU 服务地址（示例配置指向一个 IP，**需自行部署替换**） |
| `connectTimeout` | 30s | 连接超时 |
| `responseTimeout` | 300s | 响应超时（5 分钟）——文档解析可能很慢 |

请求是 `POST {url}/file_parse`，multipart 传文件，参数包括：

| 参数 | 值 | 含义 |
|---|---|---|
| `backend` | **`pipeline`** | 用 MinerU 的 **pipeline（非 VLM）后端** |
| `response_format_zip` | `false` / `true` | 返回 JSON 还是 ZIP |
| `return_images` | `false` / `true` | 是否返回图片 |
| `return_model_output` / `return_middle_json` | `false` | 不返回模型原始输出/中间 JSON |

> ⚠️ **这里有个关键点**：`backend=pipeline` 是 **MinerU 1.x/2.x 的「pipeline 模式」**（传统流水线：版面检测 → OCR → 表格识别 → 公式识别）。而 MinerU 4.x 已经**把架构重写**——不再用 `backend=pipeline|vlm` 这套双后端术语，改成「质量分层（flash/basic/standard/advanced）+ 引擎（ONNX/PyTorch/vLLM）」两个维度。  
> **也就是说：know-engine 对接的是 MinerU 的旧版 API（`/file_parse` + `backend=pipeline`），不是 4.x 的新接口（`mineru parse` / Doclib 服务）。**

### 2.3 两条处理路径

`MinerUProcessBaseServiceImpl` 里有两个方法：

| 方法 | 拿什么 | 用在哪 |
|---|---|---|
| `processDocumentToMarkdown()` | JSON（`md_content`） | 只要文本、不要图 |
| `processDocumentToZip()` | ZIP（含 Markdown + 图片） | **这是主流程**（`processDocument()` 直接走 ZIP） |

**主流程（ZIP 模式）**：

```
① 状态置为 CONVERTING
② 调用 MinerU /file_parse（response_format_zip=true, return_images=true）
③ 拿到 ZIP → 解压到临时目录
④ 找出 md 文件 + 图片文件
⑤ 每张图片上传到 MinIO，建「本地文件名 → MinIO URL」映射
⑥ 替换 md 里的图片地址为 MinIO 地址；**调用多模态模型给图片生成描述**，写进 alt 文本
⑦ 处理后的 md 上传 MinIO
⑧ 状态置为 CONVERTED
```

### 2.4 几个值得注意的实现细节

**① 图片用多模态模型补「图注」**
`processMarkdownImages` 把 `![](xxx.png)` 的 alt 改成「模型生成的图片描述」：
- 用 **qwen3-vl-plus**（视觉模型）描述图片内容；
- prompt 要求「直接输出纯文本描述，不要多余说明、不要换行符」；
- **图片 URL 必须是公网可访问，或模型能访问 MinIO 内网**——否则模型读不到图。

这一步的意义：**让图片也能被文本检索命中**。否则图片在文档里只是占位符，搜不到。

**② 文件名加 hashCode 避免中文乱码**
`docTitle = document.getDocTitle() + document.getDocTitle().hashCode()` —— 给文件名拼一段哈希，规避中文文件名在 multipart/服务端传输的编码问题。

**③ 状态机联动**
转换前 `CONVERTING` → 成功 `CONVERTED` → 失败回滚 `UPLOADED`。

**④ 超时 5 分钟 + 失败回滚**
说明解析耗时可能很长（尤其大文档、扫描件）。

**⑤ 用 `finally` 关闭输入流**，避免资源泄露。

**⑥ 图片 Content-Type 按扩展名推断**（png/jpg/gif/webp/bmp → 对应 MIME）。

---

## 三、MinerU 框架本身的设计要点（值得学的）

### 3.1 定位清晰：只做「文档 → Markdown」，不做 RAG

MinerU 的 README 明确说：**「MinerU is not a RAG framework, vector database, or chat-with-doc application.」**

它把「复杂文档解析」这一件事做到极致，把「切片、向量、检索、问答」留给下游（就像 know-engine 里切片用的是自己的切分器，MinerU 只负责「转换」这一环）。

> **这是分层清晰**：MinerU 是「文档转换」层的工具，不是「知识库」品牌。

### 3.2 质量分层（Tier）：按需在「质量/速度」间取舍

MinerU 4.x 把「解析质量」做成四档：

| 档 | 质量 | 速度 | 适用 |
|---|---|---|---|
| `flash` | 最低 | 最快 | 索引/预览，**不作默认阅读质量** |
| `basic` | 基础 | 中 | 私密阅读、低配设备 |
| `standard` | 标准 | 合适硬件下接近 basic | **默认档** |
| `advanced` | 最高 | 最慢 | 难文档、追极致 |

**标准与高级共用同一套模型/硬件，advanced 只是投入更多推理计算。**

> 这种「按质量分档」是工业级文档解析的常见做法——**不是「一个模型通吃」**。

### 3.3 引擎可插拔：ONNX / PyTorch / llama.cpp / vLLM

| 引擎 | 特点 | 最低内存 |
|---|---|---|
| ONNX Runtime | CPU 可跑 | 2GB |
| PyTorch | GPU/MPS | 8GB |
| llama.cpp | 推理加速 | 8GB |
| vLLM/LMDeploy/MLX | 高吞吐 | 16GB + GPU |

**纯 CPU 也能跑**（base 包内置 ONNX，最低 2GB）——这是它普及率高的关键。

### 3.4 面向 Agent 的「渐进式读取」与稳定定位符

4.x 的一个很有想法的设计：
- **不把长文档整篇灌进上下文**——默认只读首页窗口（1-10 页），用 `next_request` 续读；
- 返回**稳定定位符** `doc:{id}/tier:{t}/page:{p}/block:{b}`，可引用、可续读；
- 支持**块级图像导出**用于「视觉核验」。

### 3.5 隐私优先：默认本地，不静默上云

- 默认完全本地解析；
- 只有显式 `--remote` 才上传云端；
- 本地失败**不会静默回退到远程**（反向允许）；
- 遥测默认开启但可关（`mineru telemetry disable`）。

### 3.6 结构化错误码（Agent 按 code 分支）

```json
{"error": {"code": "quality_tier_unavailable", "retryable": false, "user_action": "..."}}
```

**错误码而不是错误文本**——让调用方（Agent）能按 `code` 分支处理，而不是去解析 message。

---

## 四、know-engine 用 MinerU 的取舍分析

| 取舍点 | 现状 | 评价 |
|---|---|---|
| **旧 API（pipeline）vs 新 API（4.x）** | 用 `backend=pipeline` + `/file_parse` | **这是老版接口**；MinerU 4.x 架构已重写（tier/引擎），如果升级需改对接方式 |
| **HTTP 服务 vs 本地库** | 当作独立 HTTP 服务调用 | 解耦（不强依赖 Python）✅；但**依赖外部服务可用性**（机器挂了整个入库链中断） |
| **只取 markdown + 图片** | `return_images=true`，`return_model_output=false` | 只要「能给 LLM 读的」最小产物 ✅ |
| **图片补描述** | 用视觉模型给图片生成 alt 文本 | **让图片可被检索** ✅；但**图片 URL 需公网/内网可达**，是个部署约束 |
| **超时 5 分钟** | 大文档可能解析很久 | 合理；但**同步调用会占线程**，高并发有风险 |
| **文件名加 hashCode** | 规避中文乱码 | 一个务实的 workaround |
| **失败回滚到 UPLOADED** | 状态机联动 | 可以重试 |

**一句话**：know-engine 把 MinerU 当作**「文档 → Markdown（含图片描述）」的现成转换黑盒**，通过 HTTP 解耦接入；用 `pipeline` 老后端省去了 VLM 部署的复杂度，代价是**没享受到 4.x 的质量分层/多引擎能力**。

---

## 五、如果继续优化可以做什么

1. **升级对接 MinerU 4.x**：改用到 `mineru parse`（Doclib 服务）或 `mineru-kit parse`（无状态），用**质量分层**按文档难度自动选 `standard`/`advanced`；用**定位符**做引用溯源（正好和你已有的 `[REFERENCE]` 结合）。
2. **改用异步任务 + 轮询/回调**（MinerU 4.x 有 `ensure_parse` + `get_parse` 异步提交 + 轮询），避免同步 5 分钟占线程。
3. **用 MinerU 的表格结构输出**：4.3/4.4 专门改进了表格结构恢复、跨行合并——比 current 方案下自己解析表格更稳。
4. **图片描述可考虑用多模态模型批量离线跑**（而不是每张图同步调一次模型），减少入库时延。

---

## 六、总结

- **MinerU 是文档解析领域的「标准化基础设施」**——一句话：复杂的 PDF/Office/图片 → LLM 可读的 Markdown/JSON；
- 在 know-engine 里，它是**入库链的「格式转换」这一环**，用 HTTP 服务解耦接入（`/file_parse`，`backend=pipeline`）；
- 项目对它的**二次加工**很有想法：**图片上传 MinIO + 视觉模型生成图注**，让图片也能被检索命中；
- 但它对接的是 **MinerU 的旧版 pipeline API**——如果用 4.x 新架构（质量分层 + 定位符 + 异步），还能拿到更多好处。
