#!/bin/sh
# Start a dedicated local Qdrant and optionally launch the file-backed app with BGE.
set -eu
cd "$(dirname "$0")"
umask 077
case "${1:-start}" in
  start|db|stop) ;;
  *) echo '用法：./travel-agent/code/run-search.sh [start|db|stop]' >&2; exit 1 ;;
esac

if [ ! -e .qdrant.env ]; then
  if [ "${1:-start}" = stop ]; then
    echo '缺少 .qdrant.env，请检查 Qdrant 配置。' >&2
    exit 1
  fi
  key=$(openssl rand -hex 24)
  (set -C; printf 'TRAVEL_QDRANT_KEY=%s\n' "$key" > .qdrant.env)
fi
TRAVEL_QDRANT_KEY=$(sed -n 's/^TRAVEL_QDRANT_KEY=//p' .qdrant.env)
export TRAVEL_QDRANT_KEY
if [ "${1:-start}" = stop ]; then
  exec docker compose -f compose-qdrant.yaml stop
fi
docker compose -f compose-qdrant.yaml up -d
python3 - <<'PY'
import json, os, time
from http.client import HTTPConnection, HTTPException

port = int(os.environ.get("TRAVEL_QDRANT_PORT", "16333"))
for _ in range(30):
    connection = HTTPConnection("127.0.0.1", port, timeout=1)
    try:
        connection.request("GET", "/collections", headers={"api-key": os.environ["TRAVEL_QDRANT_KEY"]})
        with connection.getresponse() as response:
            if response.status == 200 and json.load(response).get("status") == "ok":
                print("Qdrant 已就绪，端口", port)
                break
    except (OSError, ValueError, HTTPException):
        pass
    finally:
        connection.close()
    time.sleep(1)
else:
    raise SystemExit("Qdrant 未就绪，请检查端口、密钥或容器日志。")
PY
if [ "${1:-start}" = db ]; then exit 0; fi
if [ -z "${RERANK_DIR:-}" ] && [ "${RERANK_ENABLED:-true}" = true ]; then
  python3 download-reranker.py
fi
if [ "${OLLAMA_MODEL:-qwen3.5:9b}" = qwen3.5:9b ] && [ -z "${CHAT_TOKENIZER:-}" ] && [ ! -f models/qwen3.5-9b/tokenizer.json ]; then
  python3 download-reranker.py --chat-tokenizer || echo '分词器安装失败，改为估算文本长度。' >&2
fi
export VECTOR_BACKEND=qdrant
exec ./run.sh
