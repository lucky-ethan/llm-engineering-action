"""Read-only comparison against the bundled, fictional travel policy. Python 3 stdlib only."""

import argparse
import hashlib
import json
import sys
import urllib.error
import urllib.request
from pathlib import Path

from desk_client import authenticated_client


# Expected parent numbers in example.md. Empty sets denote out-of-domain questions.
CASES = [
    ("上海酒店住宿上限是多少？", {2}),
    ("在魔都住一宿最多能花几块钱？", {2}),
    ("公干时，伙食费一天能领多少钱？", {3}),
    ("去外地干活，午饭一天能领多少钱？", {3}),
    ("乘坐动车应该选几等车厢？", {4}),
    ("坐动车能买哪个席别？", {4}),
    ("回公司后，票据最迟啥时候交？", {5}),
    ("酒店发票和住宿明细", {5}),
    ("报销流程是什么？", {5}),
    ("餐费一天能领多少？", {3}),
    ("杭州酒店住宿标准", {2}),
    ("申领费用要准备哪些材料？", {5}),
    ("三餐都安排了还有饭钱吗？", {3}),
    ("临时改签要跟谁说明原因？", {4}),
    ("酒店订贵了，事前要拿到什么批准？", {2, 5}),
    ("出差回来多久必须提交单子？", {5}),
    ("地球和火星相距多远？", set()),
    ("白垩纪恐龙", set()),
    ("怎么安装 Python", set()),
    ("如何烤面包？", set()),
]
# Hand-picked rank changes, kept separate from the original regression set.
# The final example asks for prior written approval (parent 2), not reimbursement paperwork (5).
RANK_CASES = [
    ("订了超过标准的上海酒店，报销时要附上什么？", {5}),
    ("出差回到上海后，住宿报销要交哪些材料？", {5}),
    ("差旅管理办法要求动车买哪种票？", {4}),
    ("酒店超出了预算要提前取得什么许可？", {2}),
]


def main():
    parser = argparse.ArgumentParser(description="在本地示例制度上比较召回和 BGE 重排，不写入文档。")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--require-rerank", action="store_true", help="缺少重排模型时退出")
    parser.add_argument("--require-qdrant", action="store_true", help="未使用 Qdrant 时退出")
    args = parser.parse_args()
    base = f"http://127.0.0.1:{args.port}/api/"
    client = authenticated_client(args.port)

    def request(path, payload=None):
        req = urllib.request.Request(base + path)
        if payload is not None:
            req.add_header("Content-Type", "application/json")
            req.data = json.dumps(payload).encode()
        with client.open(req, timeout=45) as response:
            return json.load(response)

    example = Path(__file__).parent / "src/main/resources/static/example.md"
    version = hashlib.sha256(example.read_bytes()).hexdigest()
    sample = next((d for d in request("documents") if d["version"] == version), None)
    if not sample:
        sys.exit("当前知识库没有与示例相同的文档。可在检索预览中添加示例制度，或上传 travel-agent/code/src/main/resources/static/example.md。")
    index = request("knowledge/index")
    backend = index["database"]["backend"]
    if args.require_qdrant and backend != "qdrant":
        sys.exit("当前应用未配置 Qdrant。")
    print(f'文件 {sample["name"]}    向量模型 {index["model"]}    向量后端 {backend}')
    modes = {"BM25": ("bm25", False), "Vector": ("vector", False), "Hybrid": ("hybrid", False)}
    if index["reranker"]["available"]:
        modes["Hybrid+BGE"] = ("hybrid", True)
    elif args.require_rerank:
        sys.exit("未安装重排模型。")
    else:
        print("未安装 BGE，跳过重排对照。")

    def parents_for(question, mode, rerank):
        result = request("knowledge/search", {
            "query": question, "retrievalMode": mode, "documentId": sample["id"], "limit": 3, "rerank": rerank,
        })
        trace = result["trace"]
        recall = trace["recall"]
        if recall["used"] != mode:
            sys.exit(f'{mode} 不可用，停止对照。{recall["warning"]}')
        if mode != "bm25" and recall["vectorBackend"] != backend:
            sys.exit(f'向量后端发生变更，停止对照。{recall["databaseWarning"]}')
        if trace["rerank"]["requested"] != rerank or trace["rerank"]["warning"]:
            sys.exit(f'重排设置未生效，停止对照。{trace["rerank"]["warning"]}')
        if trace["matches"] and trace["rerank"]["applied"] != rerank:
            sys.exit("重排执行情况与请求不符。")
        if trace["missing"] or any(m["version"] != version for m in trace["matches"]):
            sys.exit("示例原文缺失或已被替换，请重新运行。")
        return list(dict.fromkeys(m["parent"] for m in trace["matches"]))

    def compare(cases, methods):
        print("预期父段    " + "".join(f"{label:<12}" for label in methods) + "问题")
        scores = {label: [0, 0, 0] for label in methods}
        for question, targets in cases:
            row = ["/".join(map(str, sorted(targets))) or "-"]
            for label, (mode, rerank) in methods.items():
                parents = parents_for(question, mode, rerank)
                row.append(",".join(map(str, parents)) or "-")
                if targets:
                    scores[label][0] += int(bool(parents) and parents[0] in targets)
                    scores[label][1] += int(bool(targets.intersection(parents)))
                else:
                    scores[label][2] += int(not parents)
            print("".join(f"{v:<12}" for v in row) + question)
        count = sum(bool(targets) for _, targets in cases)
        for label, (first, three, none) in scores.items():
            extra = f"   无关问题返回空 {none}/{len(cases)-count}" if count < len(cases) else ""
            print(f"{label:12}首条命中 {first}/{count}   前三命中 {three}/{count}{extra}")

    compare(CASES, modes)
    if "Hybrid+BGE" in modes:
        print("\n另列 4 道挑选的名次变化示例，含重排退步案例，不计入主评测。")
        compare(RANK_CASES, {k: v for k, v in modes.items() if v[0] == "hybrid"})


if __name__ == "__main__":
    try:
        main()
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
        sys.exit(f"无法完成检索对照，请检查本机应用与端口。{exc}")
