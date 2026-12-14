# 行知 · 本地差旅助手

Spring Boot 3.5 和 Java 21 提供对话、差旅预算和带出处的文档问答。知识库用 BM25 和向量查找子段，按 RRF 合并排名，可接入独立的 Qdrant 向量数据库和本机 BGE 重排模型。排序完成后回溯父段，经三级缓存读取原文。检索预览无需调用聊天模型。

[八阶段工作区指南](WORKSPACE.md)介绍账号、会话记忆、意图路由、多步骤任务、Hooks、MCP、订单、图谱、资料共享和监控。订单、报价、图谱和流程均使用本机演示数据，不会出票或扣款。

## 启动

先准备 JDK 21、Maven 3.9 和本机 Ollama。首次构建需要访问 Maven Central。macOS 脚本也会查找 IntelliJ IDEA 自带的 Maven。

```bash
ollama list
# 只需下载尚未安装的模型
ollama pull qwen3-embedding:0.6b
ollama pull qwen3.5:9b
```

在仓库根目录选择一种方式启动，随后打开 [本地应用](http://127.0.0.1:8787/)。首次打开时创建管理员。后续可在登录页注册普通成员。每个数据源单独管理账号。`run.sh` 与 `run-search.sh` 共用本地文件和 H2，`run-stack.sh` 与 `run-all.sh` 共用 MySQL 和 Redis。请每个数据源只运行一个应用进程。

| 入口 | 适用场景 |
|---|---|
| `./travel-agent/code/run-all.sh` | 完整工作区。启动本机 MySQL、Redis、Qdrant，校验 BGE 和分词器，构建 Neo4j 子进程，按需连接 MCP。需 Docker Compose v2、Python 3 和 openssl |
| `./travel-agent/code/run-search.sh` | 启动独立 Qdrant，安装并校验 BGE，启动 Java 应用。另需运行中的 Docker、Compose v2、Python 3 和 openssl |
| `./travel-agent/code/run.sh` | 不启动容器、不下载模型。首次使用时用进程内向量检索，已有 `.qdrant.env` 时连接那个本机 Qdrant。已安装 BGE 时默认启用 |
| `VECTOR_BACKEND=local RERANK_ENABLED=false ./travel-agent/code/run.sh` | 使用本地精确余弦检索，默认关闭重排，适合对照实验 |

第一次运行 [检索启动脚本](run-search.sh)会拉取 [Qdrant](https://qdrant.tech/documentation/quickstart/) 镜像，下载约 283 MiB 的[量化 ONNX 权重及分词器](https://huggingface.co/onnx-community/bge-reranker-base-ONNX)。默认聊天模型还会使用约 12 MiB 的 [Qwen3.5-9B 分词器](https://huggingface.co/Qwen/Qwen3.5-9B/tree/c202236235762e1c871ad0ccb60c8ee5ba337b9a)估算文本长度。[下载器](download-reranker.py)固定版本并逐文件核对 SHA-256，验证成功后才替换文件。模型放在 `travel-agent/code/models/`，不会打进 JAR。应用在本机完成推理，文档和问题不会发送到模型下载站。

先用 Ctrl+C 停止 Java 应用，Qdrant 仍可独立运行。下列命令分别用于管理容器和单独安装模型。

```bash
./travel-agent/code/run-all.sh stop          # 停止完整工作区的容器，保留数据卷
./travel-agent/code/run-search.sh stop       # 停止 Qdrant，保留数据卷
./travel-agent/code/run-search.sh db         # 只启动 Qdrant
python3 travel-agent/code/download-reranker.py  # 只安装或校验 BGE
python3 travel-agent/code/download-reranker.py --chat-tokenizer  # 只安装或校验聊天分词器
```

右上角显示聊天模型状态。「检索预览」展示向量索引与重排状态，展开来源可以查看每路排名。聊天模型离线时仍可检索，明确的预算计算也可离线使用。

脚本会在源码变更后重新打包。用 Ctrl+C 停止服务，再重新构建。也可以在 `travel-agent/code/` 下运行 `mvn package` 和 `java -jar target/travel-desk.jar`，或者让 IntelliJ IDEA 导入 `travel-agent/code/pom.xml`，将工作目录设为 `travel-agent/code/` 并启动 `TravelDesk.main`。

## Token 用量与治理

点击右上角「Token 用量」（手机上是柱状图图标）查看当前对话和本次服务运行以来的用量。管理员可以查看全局合计，普通成员只看到本账号的用量。每条回答下方点开用量，可以逐次查看模型、输入、输出、缓存读取、首字时间和生成速度。在「当前对话的治理设置」中可独立切换 P1～P3，设置从下一轮开始生效。P0 始终生效。

### 如何读懂计数

- [用量统计](src/main/java/local/assistant/TokenUsage.java)读取 [Ollama 的实际用量字段](https://docs.ollama.com/api/usage)。一次聊天请求只记最后一帧。总量为输入 `prompt_eval_count` 加输出 `eval_count`。缓存读取 `prompt_eval_cached_count` 已含在输入中，命中后仍计入上下文长度。缺少计数或中途断开时，单次显示未报告，合计只统计已知值。
- 对话生成合计包含意图分类、初次调用、工具返回后的续答及自动摘要。摘要单列为其中一项。查询向量和后台文档索引分别记账。BM25、Qdrant 和本机 BGE 重排不会调用聊天模型。完整参数的预算由本地程序直接算，聊天用量为 0。
- 各段的「前 → 后」用 [PromptSizer](src/main/java/local/assistant/PromptSizer.java)按纯文本估算，不含聊天模板、工具定义、重复调用和生成开销。缺少匹配的分词器或换用其他模型时标为字符估算。要判断是否节省 Token，请对照相同输入下的实际用量。
- [持久化账本](src/main/java/local/assistant/Ledger.java)按账号、会话和模型记录计数与耗时，不存问题正文。工作台中可查看累计用量和近 7 天趋势。会话表另存原始对话、引用和任务。重启只重置进程内统计。删除对话会解除账本与会话的关联，保留账号累计。浏览器中断后，已发生的模型调用仍会记账。

### P0～P3 在哪里生效

对应[差旅助手的方法论](../travel-agent/04-方法论.md)和[推理前处理](../travel-agent/02-流程.md)。治理只更改发给模型的副本，页面保留原始对话和引用。

| 优先级 | 做法 | 如何验证 |
|---|---|---|
| P0 前缀缓存 | [ContextPlan](src/main/java/local/assistant/ContextPlan.java)将固定指令放在第一条 system 消息，北京时间独立放在第二条，并固定工具字段顺序。复用由 Ollama 决定 | 重复相同问题，比较输入及其中缓存读取量。该数值包含模型复用的所有前缀，无法单独归因为静态指令 |
| P1 指南折叠 | 行程规划首次载入[内置指南](src/main/resources/skills/itinerary/SKILL.md)，后续用占位提示替换正文。可通过 `load_trip_guide` 工具重新读取 | 先问“请规划杭州出差行程”，再追问“留出午休时间”，最后发送“重新加载行程指南”。观察首次载入、已折叠、已重载 |
| P2 工具结果精简 | [ToolResults](src/main/java/local/assistant/ToolResults.java)只向模型传递引用编号、文件和原文。重复长内容可指向首次出现的编号，未缩短则保留原样。递归清理空值，保留 `0`、`false`，仅在内容等价时移除重复的 `structuredContent` | 在仅查知识库模式查询示例制度中的住宿报销材料，比较开关前后用量和原始引用。比价由本机 [MCP 服务](tools/travel_offers.py)返回，可展开比价卡与用量详情检查原始字段及压缩量 |
| P3 历史摘要 | [HistoryReducer](src/main/java/local/assistant/HistoryReducer.java)在历史估算超过阈值、且旧消息足够长时，额外调用一次本机聊天模型。保留最近两轮原文，短对话至少保留最近一轮。另附识别出的金额、日期、否定条件等用户原话 | 选择 512 Token 演示阈值，多轮交流后续问早期的限制。展开摘要查看原话和摘要开销，下一轮留意复用状态 |

P3 默认阈值为 2400，按历史消息正文估算。新进入可摘要范围的消息至少需要 `min(256, 阈值 / 2)` 个 Token，避免反复摘要短句。过长时先只用用户消息和已有摘要。若摘要截断、增加未出现的数字、未缩短内容或调用失败，则继续使用已有上下文。摘要仍有信息损失风险，关键事项请核对原话。仅查知识库模式跳过指南、历史回答和摘要。同一范围的短追问可用上一个问题补全，回答只采用本轮检索原文。

聊天窗口为 8192 Token，预留回答和模板空间。超限时带提示地保留识别出的限制与最近对话。若连当前问题、工具资料和必要上下文都放不下，本轮提示缩小范围。关闭 P3 也受窗口上限约束。

### 用相同输入做对照

先启动应用和本机模型，完成本机注册。评测脚本提示输入账号和密码。非交互运行可通过环境设置 `TRAVEL_USER`、`TRAVEL_PASSWORD`。推荐使用普通测试账号，避免已有偏好影响比较。在仓库根目录运行以下命令会产生实际用量，保留知识库原样。

```bash
python3 travel-agent/code/evaluate-tokens.py --port 8787
```

[对照脚本](evaluate-tokens.py)复测相同前缀，比较指南全文与折叠、工具结果原文与精简，以及未压缩、首次摘要和复用摘要三种历史。P2 使用与内置示例 SHA-256 一致的文档，缺少示例时明确跳过。首次摘要会有额外开销，可能要多轮复用才有净收益。模型输出、缓存和压缩效果会随本机状态和输入变化。

## 对比关键词、向量、混合召回与重排

1. 在「检索预览」里点「试试语义检索」。空知识库会显示「添加示例制度并检索」，点击后会保存[虚构的差旅管理办法](src/main/resources/static/example.md)。
2. 保持“在魔都住一宿最多能花几块钱？”不变，依次切换「关键词」「向量」「混合召回」。每次切换都会重查当前文档。原文写的是“上海”和“酒店住宿”，这个问法没有匹配的双字词，向量仍可找回第 2 个父段。
3. 改问“上海酒店住宿上限是多少？”。展开第一条引用，可以看到两路各自的排名和分数。当两路都排第 1，融合分数为 `1/61 + 1/61 ≈ 0.03279`。
4. 重开「检索预览」，点「试试 BGE 重排」。问题是“订了超过标准的上海酒店，报销时要附上什么？”。切换「BGE 重排」会重查同一句话。在原版示例和默认模型下，混合召回先返回住宿限额，重排把包含“事前审批记录”的报销流程从第 2 提到第 1。示例按钮优先使用已有同名文档，修改过的文件可能得到不同结果。
5. 点「带入对话」并发送。对话保留文档范围、召回方式和重排选项，回答下方可以展开检索详情。打开「仅查知识库」也可手动切换。自动对话调用知识库工具时使用混合召回和服务端默认的重排设置。

### 从子段到答案

| 步骤 | 实现 |
|---|---|
| 建立索引 | [分段与索引](src/main/java/local/assistant/KnowledgeBase.java)将标题路径拼到子段前。上传、替换或启动时先建立 BM25，再在后台按每批 12 个子段生成向量。父段只用于上下文回溯 |
| 关键词 | 对选定范围内的中文相邻双字和英文单词计算 BM25，过滤没有匹配词的子段 |
| 向量 | [嵌入客户端](src/main/java/local/assistant/EmbeddingModel.java)通过本机 [Ollama 嵌入接口](https://docs.ollama.com/api/embed)使用 [Qwen3 Embedding 0.6B](https://ollama.com/library/qwen3-embedding:0.6b)。按 [Qwen 的查询格式](https://huggingface.co/Qwen/Qwen3-Embedding-0.6B)只给问题加检索指令。实测每条向量为 1024 维 |
| 向量召回 | [向量索引](src/main/java/local/assistant/VectorIndex.java)归一化向量。配置 Qdrant 后由[数据库适配器](src/main/java/local/assistant/QdrantIndex.java)先限定知识库、文档版本，再查余弦近邻。本地模式计算精确点积。只取正相似度，阈值取配置下限与本轮最高相似度的 80% 中较大者 |
| 排名融合 | [HybridRanker](src/main/java/local/assistant/HybridRanker.java)按[原文第 7 节](../know-engine/04-设计.md)实现 RRF。每路保留前 `max(24, 5 × limit)` 个候选，排名从 1 开始。每个子段累加其所在各路的 `1 / (60 + 排名)`。只有单路入选且分数相同时优先展示向量结果，双路同分保持 BM25 顺序 |
| 重排 | [Reranker](src/main/java/local/assistant/Reranker.java)从当前候选中取前 12 个子段，分别与问题组成文本对，交给 [BGE-Reranker-Base](https://huggingface.co/BAAI/bge-reranker-base) 打分。按原始分数降序，同分保持召回顺序。窗口之外的候选留在原位，未打分。纯 BM25 和纯向量也可单独开关重排 |
| 回溯与生成 | 按最终名次读取父段，再做父段去重和数量限制。每个父段只交给模型一次，同一父段中的命中子段可分别高亮。检索预览在生成回答前结束 |

BM25 和向量各自排名，RRF 把名次转换为分数。BGE 的原始输出是 logit，可以是负数，仅用于比较同一问题的候选。三者的数值不能直接相加，也不能解释成答案正确的概率。切换文档范围可能同时改变两路排名和余弦阈值。

### Qdrant 同步与故障恢复

- [独立容器](compose-qdrant.yaml)只向本机发布 `127.0.0.1:16333`。专用卷保存向量。首次启动用 openssl 生成密钥，写入仅当前用户可读的 `travel-agent/code/.qdrant.env`。密钥、模型、上传文件和构建目录均已被 Git 忽略。
- 每个文件目录或 MySQL 实例使用独立集合，集合名由存储位置摘要和维度组成。每个点保存一个子段向量，附带知识库摘要、文档 ID、向量版本摘要和子段偏移。原文、文件名和问题文本不写入 Qdrant。向量仍属于敏感数据，请限制卷和密钥的访问。
- 启动时检查旧索引，向量版本包含文档内容、嵌入模型和分段版本。缺失的点按每批最多 48 条幂等写入。覆盖和删除会淘汰旧版本。检索使用[带版本过滤的查询](https://api.qdrant.tech/api-reference/search/query-points)，并校验命中点的 ID 与偏移。回溯父段前再次核对版本，避免读到并发替换的文档。
- Qdrant 不可用、同步等待超过 2 秒或选定范围内点数不完整时，使用相同模型的本地矩阵做精确检索。同步或查询失败后约 15 秒自动重试，再次检索也会触发恢复。向量在本地和 Qdrant 各有一份，便于这个单机示例恢复服务。仍应按下文给出的知识库容量限制使用。
- Ollama 嵌入不可用时，混合模式回退到 BM25，纯向量模式报告不可用。BGE 失败则保留原召回顺序。上述情况会在检索详情中显示具体原因。

[ONNX 推理](src/main/java/local/assistant/OnnxReranker.java)参考[知识引擎设计第 4 节](../know-engine/04-设计.md)，在 JVM 中复用一个 CPU 会话。使用 INT8 权重，每批最多 4 对，文本对加特殊标记后最多 512 个 token。默认启用且模型存在时，应用启动后在后台校验文件、加载并预热。若刚启动就查询，首个请求可能需要等待几秒。模型资源放在外部目录，替换后需重启应用。

### 用示例做回归对照

启动应用并保留原版示例制度，在仓库根目录执行以下命令。脚本只需 Python 3 标准库，使用检索接口，不生成答案或修改文档。数据库版可加 `--port 8788`。

```bash
python3 travel-agent/code/evaluate-retrieval.py
# 两项都必须生效，缺少服务或发生回退时退出
python3 travel-agent/code/evaluate-retrieval.py --require-qdrant --require-rerank
```

[对照脚本](evaluate-retrieval.py)按内容摘要选中示例制度，列出每道题返回的父段编号。16 条有答案的问题统计预期章节是否排在首位和前三位，另有 4 条无关问题检查空结果。发生降级时脚本会停止，避免把关键词回退计入向量成绩。这些问题包含用于选择阈值的样例，不能用来推断其他知识库的准确率。

以下是 Qwen3 Embedding 0.6B、Qdrant、余弦下限 0.40 和示例制度的本机实测。前 3 行显式关闭重排。安装 BGE 后，脚本会再用相同的 20 个问题测试重排，统计返回的原文位置。

| 检索方式 | 首条命中 | 前三条命中 | 无关问题返回空 |
|---|---:|---:|---:|
| BM25 | 7/16 | 8/16 | 4/4 |
| 向量 | 15/16 | 16/16 | 4/4 |
| RRF 混合召回 | 16/16 | 16/16 | 4/4 |
| RRF + BGE | 16/16 | 16/16 | 4/4 |

另列 4 道特意挑选的名次变化题，混合召回首条命中 1/4，加 BGE 后为 3/4，两组前三条都命中 4/4。例如“酒店超出了预算要提前取得什么许可？”原先首条是含“书面批准”的住宿标准，重排后变成了报销流程。重排可能退步，也无法补回候选中没有的条款。

## 一分钟验证三级缓存

1. 在右上角点「检索预览」。手机上点放大镜。
2. 点「添加示例并检索」。系统将[星桥会务手册](src/main/resources/static/meeting-example.md)保存到当前知识库，检索“星桥会务”。已存在同名文档时直接使用现有文件。
3. 首次查询命中 2 个子段，二者指向同一个父段。打开原文切换子段按钮，高亮区域会随之改变。
4. 30 秒内点「再次检索」，比较三项读取次数。共享缓存的过期时间从写入时开始计算。
5. 将问题改成“签到地点在哪，返程接驳车在哪里集合？”，点「带入对话」后发送。回答应能同时引用松影厅和西门花坛旁。点击编号核对原文，也可展开检索详情。

| 示例查询 | L1 同次复用 | L2 跨次命中 | L3 读取原文 | 最终来源 |
|---|---:|---:|---:|---:|
| 首次，缓存为空 | 1 | 0 | 1 | 1 |
| 30 秒内再次查询 | 1 | 1 | 0 | 1 |
| 过期后重新查询 | 1 | 0 | 1 | 1 |

这些是示例在无其他查询干扰时的预期计数，页面使用每次检索的实际数据。普通短文可能只有一个子段，这时 L1 命中 0 次。计时包含查询向量生成、等待索引、检索、重排与上下文回溯，不含聊天生成。

### 三级缓存用在哪一步

缓存位于**子段检索之后、拼接模型上下文之前**，对应 [知识引擎的父子分段回溯](../know-engine/02-检索.md) 和 [三级缓存设计](../know-engine/04-设计.md)。即使两次提问措辞不同，只要命中同一版本的同一个父段，就可以复用它的原文。每次仍会重新计算检索分数，生成回答时也会重新调用模型。

| 执行顺序 | 代码入口 | 做了什么 |
|---|---|---|
| 1 | [KnowledgeBase.retrieve](src/main/java/local/assistant/KnowledgeBase.java#L259) | 限定文档范围，完成召回、融合和可选的 BGE 重排，核对文档版本并创建本轮独立的 L1 |
| 2 | [KnowledgeBase.expand](src/main/java/local/assistant/KnowledgeBase.java#L306) | 按子段最终排名回查父段，保留每个命中子段的位置 |
| 3 | [ParentCache.Lookup.read](src/main/java/local/assistant/ParentCache.java#L104) | 先查 L1，再查 L2。都未命中时读取 L3，回填 L2 和 L1 |
| 4 | [FileSegments.read](src/main/java/local/assistant/SegmentStore.java#L110) 或 [JdbcSegments.read](src/main/java/local/assistant/JdbcSegments.java#L111) | 仅在需要读取 L3 时访问本地文件或 MySQL 的父段表 |
| 5 | [Assistant.retrieve](src/main/java/local/assistant/Assistant.java) | 发送检索统计和去重后的引用，将父段原文作为模型回答依据。检索预览直接返回结果，跳过模型 |

因此示例第一次检索的实际读取顺序是 `L3 → L1`，第二次是 `L2 → L1`。页面的三栏按层级排列，栏内数字表示次数。展开原文，按子段按钮即可查看每次回溯取自哪一层。

## 数据与检索

- 从侧栏点击文件可限定检索范围。在工作台的导入任务或可用资料中点「带入对话」，即可仅查该文件。点输入框上方文件名旁的 × 可恢复全部文档，再点「仅查知识库」可恢复自动对话。仅查知识库时只把本轮问题与检索结果发送给模型，避免旧版内容进入回答。
- 支持 UTF-8 的 `.md` 和 `.txt`，以及 PDF、Excel 和 CSV。原文件最多 10 MiB，纯文本和提取后的正文每份最多 1 MiB、4096 个子段，整个知识库共 50 份、8 MiB、16384 个子段。网页上传同名文件会要求确认。覆盖与删除校验内容版本，同步请求遇到版本冲突返回 412，后台任务在导入列表中提示失败。
- [分段器](src/main/java/local/assistant/Segments.java)按 Markdown 标题划分章节，保留上级标题。父段正文最多 1500 个 UTF-16 单元，子段目标 480，窗口通常重叠 64。优先在换行或句末断开，避免切开字符对。长度在父段上限内的代码围栏整体保留，超大代码块仍可能分段。
- [检索器](src/main/java/local/assistant/KnowledgeBase.java)只对子段建立检索索引，完整父段已包含同组兄弟内容。聊天最多取三个父段。仅用关键词时，单个汉字和同义改写可能漏检。
- [向量文件](src/main/java/local/assistant/VectorData.java)保存归一化的子段浮点向量和校验信息。本地版保存在文档目录下的隐藏文件 `.vectors-<文档ID>.bin`，MySQL 版保存在 `knowledge_vector` 表。重启时验证模型名、模型摘要、文档 ID、内容版本、分段规则版本、子段数量和校验和。索引损坏或模型变化时自动重建，原文仍可用于关键词检索。删除或覆盖文档时旧向量失效，不持久化问题向量。
- 向量化期间可先按关键词检索。需要向量时，应用最多等待索引任务 6 秒，超时后混合模式暂用 BM25，后台继续建索引。查询向量计算另有请求超时。只使用范围内所有文档均已完成的索引，避免偏向先完成的文件。预览的索引进度只统计账号可访问的范围，检索本身遵守所选范围。
- [缓存](src/main/java/local/assistant/ParentCache.java)存放父段原文。L1 每次检索新建 HashMap，L2 有效期 30 秒，L3 是持久化数据源。相同父段的并发冷读取在当前进程内合并。原文缺失时短暂缓存空值，读写异常不会当作空值。Redis 故障时直接回查 MySQL，界面提示降级。
- 缓存键包含分段版本、文件名摘要、内容 SHA-256 和父段编号。同名覆盖后切换版本并清理旧键，删除文档后不再检索其索引。已展示的引用随对应账号的对话保存，直到删除该会话。
- 本地模式将可检索文本保存在 `travel-agent/code/data/`，新上传的资料使用内部文件名，账号与原文件名映射保存在 `.workspace/`。重启时重建关键词索引。使用网页或接口更新文件，手工修改目录后需要重启应用。首次创建目录时会写入一份虚构的差旅管理办法。

## 可选的 Redis + MySQL 模式

| 模式 | L1 | L2 | L3 | 入口 |
|---|---|---|---|---|
| 默认 | HashMap | 有界内存，最多 512 项 | 本地 UTF-8 文件 | [8787](http://127.0.0.1:8787/) |
| Docker Compose | HashMap | Redis | MySQL 8.4 | [8788](http://127.0.0.1:8788/) |

安装并启动 Docker 和 Compose v2，再运行以下脚本。需要系统提供 `openssl` 生成本机密码。

```bash
./travel-agent/code/run-stack.sh
```

脚本首次运行生成仅当前用户可读的 `travel-agent/code/.stack.env`，启动 [MySQL 与 Redis](compose.yaml)，就绪后启动应用。SQL 模式使用独立知识库，首次空库会写入示例制度。已有文件库中的个人资料不会自动复制。MySQL 将可检索文本与父段保存到 `travel_document` 和 `knowledge_segment`，覆盖在同一事务内执行。重启应用时从文档重建本进程的子段索引。使用单个应用进程管理同一知识库，多进程索引同步未实现。

要让 SQL 版也使用 Qdrant 和 BGE，先执行 `./travel-agent/code/run-search.sh db` 和 `python3 travel-agent/code/download-reranker.py`，再运行 `./travel-agent/code/run-stack.sh`。文件库与 SQL 库可以连接同一个 Qdrant 服务，各自独立建索引。

先用 Ctrl+C 停应用，再执行 `./travel-agent/code/run-stack.sh stop` 停止容器。MySQL 的命名卷会保留数据，请一并保留 `.stack.env`，不要将其提交到 Git 或对外分享。两个服务只向本机回环地址发布端口。

| 环境变量 | 默认值 | 用途 |
|---|---|---|
| `PORT` | `8787` 或 `8788` | 应用端口，绑定 127.0.0.1 |
| `OLLAMA_PORT` | `11434` | 本机模型服务 |
| `OLLAMA_MODEL` | `qwen3.5:9b` | 聊天模型名 |
| `CHAT_TOKENIZER` | `./models/qwen3.5-9b/tokenizer.json` | 指向与默认聊天模型匹配、通过 SHA-256 校验的分词器。修改后重启 |
| `TOKEN_SUMMARY_THRESHOLD` | `2400` | 自动摘要的默认历史长度阈值，支持 256～4800，单轮请求可覆盖 |
| `OLLAMA_EMBED_MODEL` | `qwen3-embedding:0.6b` | 本地嵌入模型，支持 1 到 4096 维。更换后重新检查阈值 |
| `VECTOR_MIN_SCORE` | `0.40` | 余弦相似度下限，可设为 0 到 1 |
| `VECTOR_BACKEND` | `local` | 可选 `qdrant`。使用启动脚本且有 `.qdrant.env` 时默认选择 Qdrant |
| `TRAVEL_QDRANT_PORT` | `16333` | 本机 Qdrant HTTP 端口。调整端口时保持容器和应用环境变量一致 |
| `TRAVEL_QDRANT_KEY` | 空 | 连接已有 Qdrant 时由环境提供，配套脚本从 `.qdrant.env` 读取。直接运行 JAR 或 IDEA 不会自动读文件 |
| `RERANK_DIR` | `./models/bge-reranker-base` | 指向含有指定版本的 `model_int8.onnx` 和 `tokenizer.json` 的目录 |
| `RERANK_ENABLED` | `true` | 安装模型后默认预热并重排。设为 `false` 时可在页面或单次请求中显式开启 |
| `KNOWLEDGE_DIR` | `./data` | 文件与本地图谱根目录，相对 travel-agent/code 解析。完整入口默认使用 `./data/full` |
| `KNOWLEDGE_BACKEND` | `local` | `run-stack.sh` 设置为 `mysql-redis` |
| `TRAVEL_MYSQL_PORT` | `13306` | 本机 MySQL 端口，库名和用户均为 traveldesk |
| `TRAVEL_REDIS_PORT` | `16379` | 本机 Redis 端口 |

使用现有本机服务时，设置 `KNOWLEDGE_BACKEND=mysql-redis`、`TRAVEL_MYSQL_PASSWORD`、`TRAVEL_REDIS_PASSWORD` 和对应端口，再运行 `./travel-agent/code/run.sh`。请为应用提供独立的空库并授予该库的建表与读写权限。

## 调用与测试

先在浏览器注册。以下示例从仓库根目录进入 `travel-agent/code/` 后运行，按提示输入账号和密码。完整接口和会话用法见[工作区接口](WORKSPACE.md#接口与验证)。

```bash
cd travel-agent/code
python3 -c '
import json, urllib.request, desk_client
base = "http://127.0.0.1:8787/api/"
client = desk_client.authenticated_client(8787)
def post(path, body):
    return client.open(urllib.request.Request(base+path, data=json.dumps(body).encode(),
                       headers={"Content-Type":"application/json"}), timeout=180)
with post("knowledge/search", {"query":"超标住宿报销要附什么？","retrievalMode":"hybrid","rerank":True}) as result:
    print(json.load(result)["hits"])
with post("chat", {"message":"上海酒店住宿上限是多少？","mode":"knowledge"}) as stream:
    for line in stream:
        if line.startswith(b"data: "):
            print(json.loads(line[6:]))
'
```

| 接口 | 说明 |
|---|---|
| `GET /api/status` | 检查 Ollama 模型是否可用 |
| `GET /api/usage` | 从 `since` 起的累计用量，含对话 `chat`、其中摘要 `summaries`、查询向量 `embeddings` 和文档向量 `indexing` |
| `GET /api/knowledge/index` | 向量模型与建索引进度、`database` 的后端、同步状态及已同步子段数，`reranker` 的文件可用性、加载情况、默认开关和错误提示 |
| `GET /api/documents` | 当前可见的文档 ID、名称、版本、字节数、父段数、子段数、所有者与共享范围 |
| `POST /api/documents` | multipart 字段 `file`，请求头 `X-Requested-With: TravelDesk`。仅新建可加 `If-None-Match: *`，覆盖可加 `If-Match: "<version>"` |
| `DELETE /api/documents/{id}` | 删除指定文档，支持带引号的 `If-Match` 内容版本 |
| `POST /api/knowledge/search` | 接收 `query`、可选的 `documentId`、`retrievalMode`、`rerank` 和 `limit`（1–8）。返回去重后的 `hits` 和本次检索的 `trace` |
| `POST /api/chat` | 接收 `message`、`mode` 和 `history`，可传 `governance`、`memo`、`retrievalMode`、`rerank`，知识库模式可传 `documentId`。持久会话传 `conversationId` 与 `revision`。SSE 事件包括 session、route、plan、progress、memory、card、retrieval、sources、token、budget、memo、usage、error、done |

下例用于不带 `conversationId` 的单次请求。聊天示例中的治理参数均可省略。新对话从 `skillLoaded: false` 开始。若成功加载过指南，下次请求设为 `true`。单次强制重载可传 `reloadSkill: true`。

```json
{
  "message": "我想去杭州出差，请帮我规划行程。",
  "mode": "auto",
  "history": [],
  "governance": {
    "foldSkills": true, "compactTools": true, "autoSummary": true,
    "threshold": 2400, "skillLoaded": false, "reloadSkill": false
  }
}
```

每轮 `usage.value` 包含本轮 `chat`、`embeddings`、逐次 `calls` 与 `governance`。其中 `incomplete` 是计数不完整的调用数，`failed` 是未正常完成的调用数。检索预览的查询向量用量也可从 `trace.embeddingUsage` 核对。

新建或更新摘要时，服务通过 `memo` 事件返回 `covered`、`text` 和 `fingerprint`。下轮将事件的整个 `value` 放进请求顶层 `memo`，保留 `history` 原文并在末尾追加新消息。服务器按保存在本机工作区的密钥校验摘要与前 `covered` 条原文的签名。篡改或历史前缀变化都会使它失效。未返回新摘要时可继续发送原有摘要。

单次 `history` 最多 64 条、合计 96000 个字符。只接收 `user` 和 `assistant`，单条分别限 1500 和 8192 个字符。使用持久化会话时，浏览器只发送本轮消息、会话 ID、版本和设置。服务器重建历史，超限时优先使用已有摘要与最近的消息。

检索和聊天接口的 `retrievalMode` 均支持 `hybrid`（默认）、`bm25` 和 `vector`。在检索响应的 `trace.recall` 或 SSE 的 `retrieval` 事件内的 `value.recall` 中，`requested` 表示请求方式，`used` 表示实际使用方式，`none` 表示纯向量检索不可用。降级原因见 `warning`。两路候选数在父段去重前统计，`matches` 只列出返回的父段所对应的命中子段。每个子段带有两路排名、BM25 分数、余弦值和 RRF 分数，未入选的路返回 `null`。

两个接口都可传布尔值 `rerank`，省略时跟随服务端默认设置。以下字段可核对本次执行结果。

| 字段 | 含义 |
|---|---|
| `recall.vectorBackend` | 实际使用的 `qdrant`、`local` 或未进行向量检索的 `none`。数据库回退原因见 `recall.databaseWarning` |
| `rerank` | `requested` 表示请求重排，`applied` 表示确实打分。还包含模型名、重排的子段数量 `count`、耗时 `micros` 和失败原因 `warning`。没有候选时不调用模型 |
| `matches[]` | `originalRank` 和 `finalRank` 是去重前的子段名次。原召回分保留在 `score`，重排分见 `rerankScore`，未经重排则为 `null` |

在 `travel-agent/code/` 下执行 `mvn test`。测试使用临时目录、内存 H2 和回环随机端口上的模拟服务，无需启动真实数据库或模型。预算用例可点击「算预算」体验，3 天 2 晚、往返 1100 元、酒店每晚 420 元、每天补贴 100 元，合计 2240 元。

这是多账号本机教学实现。业务内容按明文保存，账号密码进行加盐派生。请保护数据目录、容器卷与密钥，不要公开服务。Text2SQL 与 Text2Cypher 使用受限业务模板，范围和运行条件详见[工作区指南](WORKSPACE.md)。
