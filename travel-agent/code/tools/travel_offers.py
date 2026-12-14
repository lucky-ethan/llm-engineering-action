"""Local stdio MCP server. Offers are fictional and never make bookings or outbound requests."""
import json
import sys

PROTOCOL = "2025-06-18"
TOOL = {
    "name": "travel_offers",
    "description": "比较本地示例酒店、航班与高铁报价，不能预订。",
    "inputSchema": {
        "type": "object",
        "properties": {"city": {"type": "string"}, "category": {"type": "string", "enum": ["酒店", "交通", "全部"]}},
        "required": ["city", "category"],
        "additionalProperties": False,
    },
    "annotations": {"readOnlyHint": True, "destructiveHint": False},
}
CITIES = {
    "杭州": ("湖畔商务酒店", "云杉酒店", 368, 235),
    "上海": ("滨江酒店", "梧桐酒店", 460, 330),
    "北京": ("松庭宾馆", "银泉饭店", 430, 510),
    "南京": ("石城酒店", "金陵宾馆", 360, 190),
    "深圳": ("海风酒店", "南山宾馆", 435, 680),
    "成都": ("银杏酒店", "锦城宾馆", 380, 470),
}


def result(method, params):
    if method == "initialize":
        return {"protocolVersion": PROTOCOL, "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "local-travel-samples", "version": "1.0"}}
    if method == "ping":
        return {}
    if method == "tools/list":
        return {"tools": [TOOL]}
    if method != "tools/call" or params.get("name") != "travel_offers":
        raise ValueError("Unknown method or tool")
    args = params["arguments"]
    city, group = args["city"], args["category"]
    options = []
    if city in CITIES:
        first, second, rate, fare = CITIES[city]
        if group in ("全部", "酒店"):
            options.extend([{"product": first, "price": rate, "unit": "元/晚", "available": True, "change": 0},
                            {"product": second, "price": rate + 55, "unit": "元/晚", "available": False, "change": 80}])
        if group in ("全部", "交通"):
            options.extend([{"product": "高铁 · 二等座", "price": fare, "unit": "元/程", "available": True, "change": 0},
                            {"product": "航班 · 经济舱", "price": fare + 310, "unit": "元/程", "available": True, "change": 120}])
    data = {"city": city, "offers": options, "sample": True}
    return {"content": [{"type": "text", "text": json.dumps(data, ensure_ascii=False, separators=(",", ":"))}],
            "structuredContent": data, "isError": False}


for line in sys.stdin:
    request = {}
    try:
        request = json.loads(line)
        if "id" not in request:
            continue
        response = {"result": result(request["method"], request.get("params", {}))}
    except (ValueError, KeyError, TypeError):
        response = {"error": {"code": -32602, "message": "Invalid parameters"}}
    response.update(jsonrpc="2.0", id=request.get("id"))
    print(json.dumps(response, ensure_ascii=False), flush=True)
