# LLM Engineering in Action

真实企业级 AI 系统的技术拆解 + 大模型微调全流程。不讨论"AI 能做什么"，只讨论**怎么让它在大规模业务里稳定工作**。

| 系列 | 系统类型 | 核心看点 |
|---|---|---|
| [差旅 Agent](travel-agent/README.md) | 多 Agent 协作 | 子 Agent 即 Tool、四层意图路由、跨线程上下文 |
| [知识引擎](know-engine/README.md) | 三源 RAG | Text2SQL / Text2Cypher、父子分段、异构结果聚合 |
| [大模型微调](fine-tuning/README.md) | 微调全流程 | 预训练/SFT/对齐、LoRA/QLoRA、环境踩坑、训练指标、vLLM、规则+LLM 评测 |
| [优秀 AI 项目分析](ai-projects-analysis/README.md) | 开源项目源码剖析 | Orca 编排 · Multica 协作 · Mem0 记忆 · RAG 排序融合借鉴 |
| [AgentScope Java](agentscope/README.md) | 阿里开源的多智能体框架（Java 版） | ReAct 主循环 · 三层记忆 · 六级上下文压缩 · Hook · 工具/MCP/RAG/Skill |

> 怎么学一个框架（可复用的打法）→ [学习方法论](学习方法论.md)

前两个是**真实企业级系统**的拆解（12 篇 Markdown、34 张架构图）；第三个是**大模型微调**全流程（5 篇：原理→方法→环境→训练→部署评测）；第四个是**优秀开源项目**的源码级分析与可复用借鉴清单（5 篇 Markdown）。全部纯文本，无构建步骤。

---

## 怎么看

### 在代码托管平台

直接点开对应 `.md` 文件，Gitee / GitHub 会自动渲染 Markdown 与内嵌的 SVG 图。

**入门路径**：[`travel-agent/00-总览.md`](travel-agent/00-总览.md) → [`know-engine/00-背景.md`](know-engine/00-背景.md)

### 在本地

任意 Markdown 阅读器都可以：Typora、Obsidian、VS Code（内置预览 `⌘⇧V`）、MacDown。

```bash
# VS Code 打开整个目录，逐篇预览
code .

# 或 Typora 直接打开单篇
open -a Typora travel-agent/00-总览.md
```

### 本地运行差旅工作区

[行知 · 差旅工作区](travel-agent/code/WORKSPACE.md)是根据两组文章独立编写的 Java 21 教学示例。按[启动指南](travel-agent/code/README.md#启动)准备环境后，在仓库根目录运行 `./travel-agent/code/run-all.sh`，打开[本地工作区](http://127.0.0.1:8787/) 并创建首个管理员账号。阅读原文无需启动应用。

试着问“请查本月订单，再查杭州办公室附近的协议酒店”，可以看到任务拆解、订单查询和图谱检索。订单、审批、预订和报价均为本机演示数据。混合召回、BGE 重排、三级缓存与 P0～P3 Token 治理的验证步骤见[检索与用量说明](travel-agent/code/README.md)。

### 导出 PDF / Word

Markdown 本身是纯文本，需要 PDF 时用编辑器的导出功能：

- **Typora**：文件 → 导出 → PDF / Word / HTML
- **VS Code**：安装 `Markdown PDF` 插件，右键「Export (pdf)」
- **Pandoc**：`pandoc 00-总览.md -o 00-总览.pdf`

---

## 目录结构

```
.
├── README.md               ← 本文件
├── travel-agent/           ← 差旅 Agent 系列（文档 + code/ 教学实现）
│   ├── README.md           系列导航
│   ├── 00-总览.md          业务背景 · 技术栈 · 总体架构图 · 接手须知
│   ├── 01-架构.md          三条边界：模块 / 能力 / 安全
│   ├── 02-流程.md          ReAct 循环 · 四层意图路由
│   ├── 03-时序.md          请求时序 · 跨线程上下文传导
│   ├── 04-方法论.md        Token 治理 · 熔断降级 · 三层记忆
│   ├── 05-总结.md          12 条经验 · 5 个坑 · 8 周复刻路径
│   ├── assets/             17 张 SVG 架构图
│   └── code/               可选的本地教学示例（Java 21 实现，见 code/README.md）
├── know-engine/            ← 知识引擎系列
│   ├── README.md           系列导航
│   ├── 00-背景.md          业务背景 · 技术栈 · 总体架构 · 两条链路
│   ├── 01-架构.md          五层职责与三条边界
│   ├── 02-检索.md          检索链六阶段 · 三源路由 · Hybrid 聚合
│   ├── 03-入库.md          入库链四阶段 · 三类切片难点
│   ├── 04-设计.md          八个工程手法
│   ├── 05-总结.md          10 条经验 · 5 个坑 · 8 周复刻路径
│   ├── 06~12              核心技术 / AI 建设 / 精准召回 / 提示词 / MinerU
│   ├── 13-RAG评测-*.md     RAG 评测体系（13-1/13-2/13-3）
│   ├── 14-RAG评测怎么做.md  评测操作手册（一页纸）
│   └── assets/             17 张 SVG 架构图
├── fine-tuning/            ← 大模型微调系列
│   ├── README.md           系列导航
│   ├── 00-微调全景.md      全流程一张图 + 13 篇地图
│   ├── 01-为什么微调与微调方法.md  预训练/SFT/对齐 · LoRA/QLoRA
│   ├── 02-环境-框架-数据.md  服务器/显存 · 框架选型 · 环境踩坑 · 数据格式
│   ├── 03-训练与指标解读.md  两轮训练实操 · 参数逐项 · Loss/过拟合
│   └── 04-部署与评测.md    vLLM · 规则评测 · LLM-as-Judge · Rubric
├── agentscope/            ← AgentScope Java 系列
└── ai-projects-analysis/   ← 优秀 AI 项目分析系列
    ├── README.md           系列导航
    ├── orca/               Orca 并行 Agent IDE
    │   ├── 架构深度分析/   五层解耦 · 四大支柱 · AI 补短 · 评测
    │   └── 多agent编排/    8 难题 · 派发 · DAG · 设计哲学 · 评测闭环
    ├── multica/            团队协作平台（含 Orca vs Multica 对比）
    └── mem0/               AI 记忆层 + RAG 排序融合借鉴
```

各系列**完全独立**，可以单独拷走某一个目录使用。

---

## 阅读路线

不同角色可以直接跳转：

| 你的目的 | 路线 |
|---|---|
| **快速了解两个系统** | 两个系列的 `00` 篇 |
| **架构师 / 技术评审** | 00 篇总体架构图 → 01 篇分层 → 04 篇关键设计 |
| **要做技术分享** | 00 篇总览 → 05 篇（经验与坑，可直接用） |
| **要从零做类似系统** | 05 篇「复刻路径」，有按周拆分的实施顺序和验收标准 |
| **想借鉴开源 AI 项目** | [ai-projects-analysis](ai-projects-analysis/README.md)：Orca 编排 · Multica 协作 · Mem0 记忆 |
| **要做 RAG 知识库** | Mem0 深度分析第 4 节 → [RAG 排序融合借鉴清单](ai-projects-analysis/mem0/RAG与知识库排序-借鉴Mem0.md) |
| **想微调一个模型** | [大模型微调](fine-tuning/README.md)：00 全景 → 01 原理方法 → 02 环境数据 → 03 训练指标 → 04 部署评测 |
| **只看结论** | 每篇的「本篇小结」+ 05 篇 |

---

## 关于图

前两个系列共 34 张**手绘 SVG**，存放在各系列的 `assets/` 下，由 Markdown 以相对路径引用：

```markdown
![图 2-1 ReAct 循环](assets/travel-agent-02-fig1.svg)
```

用法：

- **矢量无损**：任意缩放不失真，适配高 DPI 屏幕与打印
- **可二次编辑**：用 draw.io / Figma / Illustrator「导入 SVG」后可改
- **可换格式**：需要 PNG 时用 `rsvg-convert -o fig.png fig.svg`，或浏览器截图
- **无外部依赖**：不依赖图床、CDN，clone 下来就能看

图的设计原则是**能照着实现**：每张都标注了数据流向、输入输出、或决策条件，不是示意性插图。

---

## 说明

这些笔记基于对真实项目源码的阅读整理：

- 文中代码均为**讲解性质的节选与简化**，不代表完整实现
- 前两个系列涉及的原始项目声明为非开源，本仓库不提供原项目源码；`travel-agent/code/` 中的教学示例为独立实现
- `ai-projects-analysis/` 分析的是**公开开源项目**（Orca / Multica / Mem0），可对照源码验证
- 图与文字如用于分享，请保留各篇末尾的说明，并注意控制传播范围

---

## License

文档内容采用 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/deed.zh) 协议：可自由分享和改编，需署名、非商业用途、相同方式共享。
