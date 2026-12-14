# 行知 · 八阶段工作区

[差旅 Agent](../travel-agent/) 和 [知识引擎](../know-engine/) 的本机实践。网页、后端、模型调用与数据库均在本机运行。订单、报价、公司制度、办公点、合作酒店、车站与时间均为示例。提交申请、审批、预订和报销只更新演示数据库。

## 启动与停止

准备 JDK 21、Maven 3.9、Python 3、openssl、运行中的 Docker（含 Compose v2）和本机 Ollama。在仓库根目录执行以下命令。已有模型可跳过对应的 `pull`。

```bash
ollama list
ollama pull qwen3.5:9b
ollama pull qwen3-embedding:0.6b
./travel-agent/code/run-all.sh
```

1. 打开 [http://127.0.0.1:8787/](http://127.0.0.1:8787/)，首次访问创建管理员。账号可用 2～32 个汉字、英文字母、数字或 `_.-`，密码 8～128 个字符。无预设密码或邮件找回功能。
2. 左栏「工作台」提供差旅订单、长期偏好、资料与导入、用量趋势和账号权限。管理员另有「运行状态」。在不同浏览器配置文件或无痕窗口中注册普通成员，可验证协作与隔离。
3. 在首页点「订单与图谱」，再点发送。展开「任务进度」和两张结果卡中的参数化查询。首次图谱查询会启动本机 Neo4j，首次复合意图分类还可能需要载入 Ollama 模型。
4. 在终端按 Ctrl+C 停止 Java 应用和归它管理的子进程。若还要停止 Docker 服务，执行 `./travel-agent/code/run-all.sh stop`。容器数据卷会保留。若其他入口也在使用同一 Qdrant，请先协调停机。

首次运行需联网获取 Java 依赖、镜像和本机模型文件。启动脚本会检查本地权重和分词器。日常模型推理、检索、订单和图谱查询均走本机。启动入口、命中率对照、三级缓存与 P0～P3 治理见[检索及用量说明](README.md)。

| 运行入口 | 文档及业务数据 | 向量、重排和图谱 |
|---|---|---|
| [run-all.sh](run-all.sh) | 8787，MySQL、Redis。图谱在 `data/full/.neo4j` | Qdrant、BGE、独立 Neo4j 进程、Python stdio MCP |
| [run-stack.sh](run-stack.sh) | 默认 8788，使用上面同一 MySQL 库和 Redis | 使用已有配置。需要本地图谱时先执行 `./travel-agent/code/graph/build.sh` |
| [run-search.sh](run-search.sh) | 8787，文件库、`data/.workspace` 中的 H2 | Qdrant、BGE。若已构建则可启动本地图谱 |
| [run.sh](run.sh) | 8787，同一文件库和 H2 | 可离线使用已有组件。可设置 `VECTOR_BACKEND=local` 只用精确余弦向量 |

文件库与 MySQL 各自有账号和资料。切换入口不会迁移账号和私人数据。第一次打开旧文件库时，已有普通文件由该库的首个管理员接管，只有与内置示例内容完全一致的文档默认全员共享。首次创建空的完整工作区时会添加内置示例。每个知识库只运行一个应用实例。备份时保留文件、`.workspace`、图谱目录、MySQL 卷、`.stack.env` 和 `.qdrant.env`，并限制读取权限。

## 八阶段验收

| 阶段 | 在页面上操作 | 应观察到的结果 |
|---|---|---|
| 1 · 会话和三层记忆 | 说“记住我不坐红眼航班”，新建对话后问“按照我的偏好规划杭州一天的出差行程”。刷新页面，再从最近对话打开 | 原会话可恢复。新对话的长期偏好中有交通要求。工作台支持修改和删除 |
| 2 · 意图路由与改写 | 先问“上海酒店住宿上限是多少”，再问“那杭州呢？” | 展开识别详情，检索问题补全为杭州酒店住宿上限。内置制度分别为 500 元、400 元。模型生成时仍须核对引用 |
| 3 · 多步骤协作 | 说“查我的订单，再算出差三天两晚预算”。刷新后补充“往返高铁 1100 元，酒店每晚 420 元，每日补贴 100 元” | 保留已完成的订单查询，从预算步骤继续，合计 2240 元。也可在刷新后点「继续任务」重试未完成的步骤 |
| 4 · Hooks、工具和熔断 | 问“帮我比较上海的酒店价格和高铁票价”。管理员查看「运行状态」 | MCP 返回本地示例报价，含 0 元和暂不可选的产品。可查看分步耗时、失败计数、处理开关及重试时间 |
| 5 · Text2SQL 与多源结果 | 问“查询我的本月订单，同时查询上海酒店住宿标准” | 展示个人订单、金额合计、参数化 SQL，与带出处的制度回答。新账号初始本月两笔合计 695 元，全部三笔合计 1675 元，跨月或变更后随记录变化 |
| 6 · 多格式导入 | 上传 PDF、Excel 或 CSV，选择可见范围和表格模式，点「开始导入」。关闭工作台后继续聊天，再回到导入列表 | 后台任务显示进度、尝试次数及失败提示。已入库的文档可带入对话，引用可定位到页、表或行 |
| 7 · Text2Cypher | 问“杭州办公室的协议酒店和附近的车站有哪些？” | Neo4j 中查询办公点到酒店和车站的关系，返回两家示例酒店、一个车站，以及参数化 Cypher |
| 8 · 多账号和监控 | 将两个账号设为同一部门，共享一个文档，再撤回权限。查看「工作台 → 用量趋势」，给有记录的对话设置预算 | 成员可见范围按请求更新，私有会话、偏好和订单保持隔离。已达预算的对话暂停新请求，调整或填 0 可继续 |

### 订单流程

在工作台输入城市、类型、金额、日期，确认后创建申请。管理员能在待办看到申请人和本次申请，批准或驳回。批准后由申请人确认模拟预订，再提交报销，管理员完成报销。未审批、已批准和已预订的本人记录可取消。重复或过期的操作会返回冲突。聊天中的办理请求展示指引和适用记录，实际改动由页面按钮确认。演示管理员可处理自己的申请。

### 会话、意图和执行

- [会话管理](src/main/java/local/assistant/Conversations.java)以数据库记录为准。工作记忆包括当前步骤、工具观察和草案，会话记忆包括历史消息、摘要与任务本，长期记忆由[偏好库](src/main/java/local/assistant/Preferences.java)按账号保存。MySQL 版另用 Redis 暂存带版本的会话快照，缓存失效可回源。这个缓存与知识库父段的三级缓存、模型的 P0 前缀复用各自独立。
- “记住……”和表单保存可立即按类别更新。另有可关闭的重复偏好记忆，默认开启。系统只在本人持久会话中统计简短独立的第一人称出行陈述，如“我不坐红眼航班”或“我常坐国航”。在最近 128 条已完成的短消息中有两次相同陈述，第三次会保存并提示。这个规则只覆盖内置的交通、座位和住宿常用说法，不覆盖已有类别。关闭后再打开或删除一项偏好会重置此前的重复计数。每账号最多 32 条，单条 350 字符，最多取 5 条供规划参考。模型不可用时仍可按类别匹配。删除偏好后，不再为新任务主动召回该条，已存的聊天原文仍保留。
- [路由器](src/main/java/local/assistant/IntentRouter.java)用 L0 识别复合请求后转 L3，单意图按 L1 规则、L2 向量样例、L3 本机模型依次处理。L2 默认最低余弦 0.73，领先其他类别至少 0.035。L3 用 [Ollama 结构化输出](https://docs.ollama.com/capabilities/structured-outputs)和[容错解析](src/main/java/local/assistant/StructuredOutput.java)限定任务类型。分类失败保留确定的规则结果，必要时回到通用对话。仅查知识库会固定走资料检索，跳过跨会话偏好、历史回答与办理工具。
- [主 Agent](src/main/java/local/assistant/MasterAgent.java)注册偏好、订单、图谱、制度、比价、预算、规划、申请、审批、预订、报销和对话 12 个任务处理器。明确任务直接执行，生成过程中可根据模型的结构化调用继续选取只读工具。每个工具一轮只消费一次，推理循环最多 8 次。客户端看到的是步骤和结果。
- 多步骤任务在每步前后写入任务本，包含原目标、状态、已完成的说明、当前步骤和待补充项。连发、并发编辑通过会话版本和执行租约拦截。进程异常退出后，运行中的租约最长约 390 秒过期，之后可以打开原会话继续。新任务会替换当前任务本，先前的结果卡仍在历史中。


### 结果来源和降级

| 来源 | 执行方式 | 无数据或发生故障 |
|---|---|---|
| 文档 | 先根据所有者、部门及共享范围确定版本集合，再执行 BM25、向量、RRF、BGE 和父段回溯。检索预览和对话用同一套可见范围 | Qdrant 不可用时可用本地矩阵，向量服务离线时混合模式可用 BM25，重排失败保留原顺序 |
| [个人订单](src/main/java/local/assistant/Trips.java) | 只读 Text2SQL 编译器从订单编号、城市、类型、状态、相对日期和金额排序生成固定模板。使用当前登录账号及绑定参数，先统计总数与总额，展示至多 12 条明细 | 无匹配时明确显示为空。数据库故障不让模型根据公开文档推断本人订单 |
| [图谱](src/main/java/local/assistant/OfficeGraph.java) | Text2Cypher 将城市、办公点、协议酒店或交通站点映射为 `HAS_OFFICE`、`PARTNER` 和 `CONNECTED`。支持按时间找最近或最快。城市与名称作为参数绑定 | 没有城市或实体时提示补充。没有关系时返回空。执行失败时明确标明降级，可改查文档 |
| [示例比价](src/main/java/local/assistant/McpOffers.java) | 使用 [MCP stdio](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)，按[握手流程](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle)和[工具接口](https://modelcontextprotocol.io/specification/2025-06-18/server/tools)发现并调用 `travel_offers`。默认实现为[本机 Python 程序](tools/travel_offers.py) | 不提供真实价格或余票。单项失败可重试，组合任务中显示不可用并继续其余步骤 |

SQL 和 Cypher 只处理上述业务字段与关系，未覆盖的条件可能无法识别。应用不会执行用户或模型提供的任意查询语句。文档进入 RRF 与 BGE 排序。结构化数据单独成卡，保留查询模板与来源。规划任务可将这些卡片中的事实作为依据。示例图谱及报价覆盖杭州、上海、北京、深圳、成都和南京。

[Hooks](src/main/java/local/assistant/HookBus.java) 覆盖调用前、推理前后和工具执行前后。管理员的变更从下一轮开始生效。关闭进度推送仍保存任务本，关闭偏好召回仍可主动查看和编辑。开关不会停用账号校验、文档权限、预算限制或持久化记账。按工具分别维护[熔断状态](src/main/java/local/assistant/ToolGuard.java)，连续 3 次调用故障后等待 30 秒，随后一次只放行一个恢复探测。空结果与参数待补充不计为故障。

### 导入边界

- [解析器](src/main/java/local/assistant/DocumentParser.java)支持 UTF-8 Markdown、TXT、CSV，有文本层的 PDF（最多 180 页）及 XLS/XLSX。PDF 以页标记，扫描件须自行先做 OCR。Excel 忽略隐藏工作表和隐藏行，使用公式缓存值，不执行宏或公式。未提供密码解密。
- 表格首个有效行作表头，每条数据行独立保留上下文。`pairs` 把每列转成“列名为值”，`html` 生成转义的行级表格文本。最多 3000 条数据行，128 列，单行转换后 1450 字符，防止行被截断。原文件至多 10 MiB，纯文本及转换后的正文至多 1 MiB。每个知识库的总限额见[数据与检索](README.md#数据与检索)。
- [导入队列](src/main/java/local/assistant/ImportJobs.java)入库后返回任务号。原始二进制只在排队、解析和重试时暂存。写入成功或终止失败时清除，长期保留用于检索的文本、来源与版本。请自行保留原文件。单账号最多 10 个待处理任务。临时写入异常最多尝试 3 次，格式错误和版本冲突直接反馈。异常停止后任务租约最长约 180 秒过期。关键词索引先就绪，向量可在后台继续构建。
- 同名替换只作用于自己的文件。默认仅本人可见，可改成同部门或全员。部门由管理员分配，跟随文档所有者当前的部门。移除共享不会抹去他人此前已经取得并保存的回答和引用。

## 本机配置

| 设置 | 默认值与说明 |
|---|---|
| `OLLAMA_HELPER_MODEL` | 默认与聊天模型相同。可配置另一款本机模型负责 L3 和摘要 |
| `INTENT_MIN_SCORE` | 默认 `0.73`，范围 0～1。更换嵌入模型后需要重新评估 |
| `TRAVEL_MCP_SERVER` | 默认 `./tools/travel_offers.py`，设 `off` 关闭。只使用受信任、实现相同协议和工具的 Python 文件 |
| `GRAPH_BACKEND` | `local` 启动独立的 Neo4j JVM，`off` 禁用，`bolt` 连接本机独立实例 |
| `GRAPH_HOME` | 默认 `./graph`。通过 [graph/build.sh](graph/build.sh) 构建 [Neo4j 子进程](graph/src/main/java/desk/graph/GraphWorker.java) |
| `NEO4J_PORT`、`NEO4J_USER`、`NEO4J_PASSWORD` | Bolt 模式默认使用 `127.0.0.1:17687`、`neo4j` 和必填密码。只用于专用演示库 |
| `PORT`、`TRAVEL_MYSQL_PORT`、`TRAVEL_REDIS_PORT`、`TRAVEL_QDRANT_PORT` | 完整入口分别为 8787、13306、16379、16333，均只绑定本机 |

默认本地图谱通过私有管道读写，独立 JVM 避免与主应用的数据库驱动混用。可选 Bolt 入口使用 [Neo4j Java Driver](https://neo4j.com/docs/java-manual/current/query-simple/)。两种模式首次查询都会创建或更新标记为 `travel-demo-v1` 的虚构节点和关系，请勿把 Bolt 模式连到真实业务库。

[账号实现](src/main/java/local/assistant/Accounts.java)使用随机盐和 PBKDF2-HMAC-SHA256（60 万次，见 [OWASP 密码存储建议](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html)）。登录票据以摘要存储，浏览器使用 HttpOnly、SameSite=Strict Cookie，期限 14 天。权限以服务端身份为准。应用只支持本机同源访问，同一台电脑上的其他使用者也能在本地注册。不要将其暴露到公网。业务内容、资料、索引和配置密钥没有额外的磁盘加密，不应导入敏感资料。


## 接口与验证

`GET /api/status`、`GET /api/auth/me` 和认证入口可用于首次访问。其余业务接口都需要登录 Cookie。脚本可复用 [desk_client.py](desk_client.py) 的登录函数。它仅连接回环地址，凭据和 Cookie 保存在当前进程，退出时尝试注销。以下例子读取当前账号的状态。

```bash
cd travel-agent/code
python3 -c 'import json,desk_client; c=desk_client.authenticated_client(8787); print(json.load(c.open("http://127.0.0.1:8787/api/insights"))["total"])'
```

| 路径（前缀 `/api`） | 方法及主要字段 |
|---|---|
| `/auth/me`、`/auth/register`、`/auth/login`、`/auth/logout` | GET 当前身份和 `firstRun`。POST 注册、登录传 `name`、`password`。POST 注销当前票据 |
| `/sessions`、`/sessions/{id}` | GET 列表或详情，POST 新建，PUT 更新 `title` 或 `budget`，DELETE 删除会话与任务。服务端返回 `revision` |
| `/chat` | POST JSON。持久对话传 `message`、`conversationId` 和上次返回的 `revision`。SSE 的 `session` 给出新版本。缺少 `conversationId` 时执行单次请求，仍记录模型用量 |
| `/memories`、`/memories/{id}` | GET 偏好、POST `category` 和 `text` 保存、DELETE 删除本人偏好 |
| `/memories/learning` | GET 或 PUT `enabled`，按账号关闭或开启重复出行偏好记忆 |
| `/trips`、`/trips?review=true`、`/trips/{id}/actions` | GET 本人订单或管理员待办。POST 新增传 `city`、`kind`、`amount`、`date` 和可选 `note`。POST 动作传 `action`，支持 `approve`、`reject`、`book`、`cancel`、`reimburse`、`settle` |
| `/imports`、`/imports/{id}` | POST multipart 传 `file`、`layout`、`visibility` 及 `X-Requested-With: TravelDesk`，返回 202。覆盖时传带引号的 `If-Match` 内容版本。GET 查看最近任务和单个进度 |
| `/documents/{id}/visibility` | 所有者 PUT `visibility`，取 `private`、`department` 或 `all` |
| `/usage`、`/insights` | GET 本次服务运行累计，或本人持久化账本及近七天趋势。管理员可加 `/insights?system=true` 查看全局 |
| `/admin/users`、`/admin/users/{id}/department` | 管理员 GET 成员，PUT `department` 调整归属。空串取消部门 |
| `/ops`、`/ops/hooks/{id}`、`/ops/tools/{name}/reset` | 管理员 GET 状态，PUT `enabled` 开关，POST 清除对应工具的熔断记录 |

SSE 按事件类型交付。`route` 展示识别层级、改写和降级原因，`plan` 展示任务进度，`card` 返回结构化事实，`memory` 展示采用的偏好。`retrieval`、`sources` 对应文档检索，`budget` 对应人民币预算。`usage` 是模型用量，`error` 表示业务错误，`done` 仅表示流已结束。客户端要同时检查错误事件。行程草案附 `notice` 事件。规划流按句检查部分常见的无依据时长与车次编号，仍可能遗漏或误判，建议核对实际班次和路线。资料接口和治理参数见[调用与测试](README.md#调用与测试)。

对话预算以模型上报的对话累计 Token 为准，含分类、自动摘要和工具续答。缓存读取计入输入。向量另计，后台索引计入全局。预算在开始下一轮前检查，当前轮可能超过阈值。未报告的用量不作估算。删除会话保留账号累计。服务重启后全局运行计数和分步耗时重新开始，历史账本、任务本、用户偏好、Hook 配置和熔断状态保留。

### 回归命令

在 `travel-agent/code/` 下执行。前两项为本地构建，首次需要 Maven 下载依赖。Java 测试使用临时目录、H2 与本机模拟接口。两个 Python 脚本需已启动的应用及登录账号，会产生本机模型用量。

```bash
mvn test
./graph/build.sh
python3 evaluate-retrieval.py --port 8787 --require-qdrant --require-rerank
python3 evaluate-tokens.py --port 8787
```

[工作区测试](src/test/java/local/assistant/WorkspaceApiTest.java)覆盖跨账号隔离、共享变更、会话重启、续算、熔断、导入和额度。[路由测试](src/test/java/local/assistant/IntentRouterTest.java)覆盖分类、参数拆分和降级。[解析测试](src/test/java/local/assistant/DocumentParserTest.java)使用实际的 PDF 和 Excel 字节。前述八阶段验收表可用于完整启动后的手工复核。


## 本机验收记录

2026-12-14 在隔离工作区使用本机 `qwen3.5:9b`、`qwen3-embedding:0.6b`、MySQL、Redis、Qdrant、BGE 和 Neo4j 执行。打包构建包含 95 个通过的 Java 测试。Chrome 覆盖管理员、普通成员、资料导入、模拟审批至报销、刷新续算及窄屏布局。以下结果只代表这组示例。

- 三源问题“查本月订单，同时查上海酒店住宿上限和杭州办公室的协议酒店”返回新账号的 2 笔 695 元、示例制度每晚 500 元、图谱的 2 条关系。图谱的本地进程和独立 Bolt 连接都完成了实际查询。
- 同一份 CSV 在授权前查不到，加入匹配部门后可在混合检索中命中，撤回共享后再次查不到。新账号无法读取另一个账号的对话或审批接口。
- 同一账号的三个持久会话分别输入“我不坐红眼航班”，第三次保存，第四个新会话的规划请求返回了该条偏好。重启服务后原有对话、偏好与累计模型用量仍在。

最后一轮 `evaluate-tokens.py` 的实测如下，向量另计。回答长度随生成变化，纯输入节省量与整轮总量可能方向相反。

| 对照 | 回答调用输入 Token | 本轮聊天合计 Token | 说明 |
|---|---:|---:|---|
| P0 初次 → 重复 | 1126 → 1126 | 1129 → 1129 | 第二次读取缓存 1122，输入长度不变 |
| P1 指南全文 → 折叠 | 1054 → 785 | 1056 → 787 | 回答输入少 269 |
| P2 完整 → 精简 | 508 → 499 | 534 → 547 | 输入少 9，输出从 26 增至 48 |
| P3 原文 → 复用摘要 | 1609 → 1031 | 1622 → 1045 | 首次创建摘要的整轮合计 1938，其中摘要调用 893 |
