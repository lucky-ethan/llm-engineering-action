"""Compare real, local Ollama usage on identical inputs. Does not change the knowledge base."""

import argparse
import hashlib
import json
import sys
import urllib.error
import urllib.request
from pathlib import Path

from desk_client import authenticated_client


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def pair(question, answer):
    return [{"role": "user", "content": question}, {"role": "assistant", "content": answer}]


def main():
    parser = argparse.ArgumentParser(description="实测 P0–P3 用量，仅使用本机服务和虚构示例。")
    parser.add_argument("--port", type=int, default=8787)
    args = parser.parse_args()
    base = f"http://127.0.0.1:{args.port}/api/"
    client = authenticated_client(args.port)

    def request(path, payload=None):
        req = urllib.request.Request(base + path)
        if payload is not None:
            req.data = json.dumps(payload).encode()
            req.add_header("Content-Type", "application/json")
        with client.open(req, timeout=180) as res:
            if path == "chat":
                return [json.loads(row[6:]) for row in res if row.startswith(b"data: ")]
            return json.load(res)

    def run(label, question, **options):
        rows = request("chat", {"message": question, **options})
        events = {row["type"]: row["value"] for row in rows}
        require("error" not in events, label + " " + str(events.get("error", "")))
        require(events.get("done") and "usage" in events, "服务未提供本轮用量，请检查版本。")
        usage = events["usage"]
        chat = usage["chat"]
        require(chat["calls"] and not chat["incomplete"], "请检查本机 Ollama 能否上报用量。")
        calls = [c for c in usage["calls"] if c["stage"] in ("chat", "summary", "followup", "route")]
        require(chat["totalTokens"] == sum(c["inputTokens"] + c["outputTokens"] for c in calls),
                "逐次用量与本轮合计不一致。")
        cache = str(chat["cachedTokens"]) if chat["cacheReports"] == chat["calls"] else "未完整报告"
        cost = sum(c["inputTokens"] + c["outputTokens"] for c in calls if c["stage"] == "summary")
        policy = usage["governance"]
        changes = [f'{c["before"]}→{c["after"]}' for c in (policy["skill"], policy["tools"], policy["history"])
                   if c["before"] != c["after"]]
        vector = usage["embeddings"]
        embedding = "未完整报告" if vector["incomplete"] else vector["inputTokens"]
        print(f'{label}    输入 {chat["inputTokens"]}    输出 {chat["outputTokens"]}    合计 {chat["totalTokens"]}'
              f'    其中缓存 {cache}    其中摘要 {cost}    向量 {embedding}    文本 {" ".join(changes) or "不变"}',
              flush=True)
        for warning in policy["warnings"]:
            print("  提示", warning)
        events["answer"] = "".join(row["value"] for row in rows if row["type"] == "token")
        return events

    def policy(event, key):
        return event["usage"]["governance"][key]["action"]

    def compare(before, after):
        def inputs(event):
            return sum(c["inputTokens"] for c in event["usage"]["calls"] if c["stage"] in ("chat", "followup"))
        print(f"  回答调用的输入差值（关闭减开启） {inputs(before) - inputs(after):+d} Token")

    status = request("status")
    require(status["ready"], status["message"])
    print("本机模型", status["model"], "。合计含摘要，缓存读取已包含在输入中。文本列按片段估算。")
    start = "请帮我规划一次杭州出差行程。现在只回复“已了解”。"
    first = run("P0 初次请求", start)
    repeated = run("P0 相同请求", start)
    require(policy(first, "skill") == "loaded" and repeated["usage"]["governance"]["stablePrefix"],
            "未启用静态前缀或未加载指南。")
    print("  片段估算器", first["usage"]["governance"]["estimator"])
    history = pair(start, first["answer"])
    question = "请只回复“收到”两个字。"
    raw = run("P1 保留全文", question, history=history, governance={"skillLoaded": True, "foldSkills": False})
    folded = run("P1 折叠指南", question, history=history, governance={"skillLoaded": True})
    require(policy(raw, "skill") == "retained" and policy(folded, "skill") == "folded", "指南状态不符。")
    compare(raw, folded)

    example = Path(__file__).parent / "src/main/resources/static/example.md"
    version = hashlib.sha256(example.read_bytes()).hexdigest()
    doc = next((d for d in request("documents") if d["version"] == version), None)
    if doc:
        scope = {"mode": "knowledge", "documentId": doc["id"], "retrievalMode": "hybrid"}
        question = "订了超过标准的上海酒店，报销时要附上什么？请简要回答。"
        raw = run("P2 完整结果", question, **scope, governance={"compactTools": False})
        compact = run("P2 精简结果", question, **scope, governance={"compactTools": True})
        require(raw.get("sources") and raw["sources"] == compact.get("sources"), "两组引用不同，无法比较。")
        require(policy(raw, "tools") == "disabled" and policy(compact, "tools") in ("compacted", "unchanged"),
                "工具结果状态不符。")
        compare(raw, compact)
    else:
        print("P2 跳过，当前知识库没有与示例制度完全一致的版本。")

    history = (pair("去杭州开会，住宿每晚必须低于 480 元，不能乘飞机。",
                    "会安排动车。" + "沿途安排与游览建议只供选择，请依据当天情况决定是否采纳。" * 40)
               + pair("我喜欢看湖。", "可以沿湖步行。") + pair("记得午休。", "好的。")
               + pair("换一个角度。", "还可以先开会再步行。"))
    question = "请只复述我提到的住宿价格上限和不接受的交通方式，30字以内。"
    raw = run("P3 完整历史", question, history=history, governance={"autoSummary": False})
    created = run("P3 生成摘要", question, history=history, governance={"threshold": 512})
    require(policy(created, "history") == "created" and "memo" in created, "摘要未被采用，请查看提示。")
    memo = created["memo"]
    require("480 元" in memo["text"] and "不能乘飞机" in memo["text"], "未保留约束原文。")
    reused = run("P3 复用摘要", question, history=history, memo=memo, governance={"threshold": 512})
    require(policy(reused, "history") == "reused" and
            not any(c["stage"] == "summary" for c in reused["usage"]["calls"]), "未复用已有摘要。")
    compare(raw, reused)
    print("  复用后的回答", reused["answer"][:150])
    print("计数已经纳入服务累计。缓存是否命中、回答长度与压缩率取决于模型和输入。")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, urllib.error.URLError) as exc:
        sys.exit(f"验证未完成，{exc}")
