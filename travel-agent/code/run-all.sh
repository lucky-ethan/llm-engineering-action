#!/bin/sh
# Full local edition. Every service binds loopback or communicates over a private pipe.
set -eu
cd "$(dirname "$0")"
umask 077
case "${1:-start}" in
  start) ;;
  stop)
    ./run-stack.sh stop
    exec ./run-search.sh stop ;;
  *) echo '用法 ./travel-agent/code/run-all.sh [start|stop]' >&2; exit 1 ;;
esac
if [ "${GRAPH_BACKEND:-local}" = local ]; then ./graph/build.sh; fi
./run-search.sh db
if [ -z "${RERANK_DIR:-}" ] && [ "${RERANK_ENABLED:-true}" = true ]; then
  python3 download-reranker.py
fi
if [ "${OLLAMA_MODEL:-qwen3.5:9b}" = qwen3.5:9b ] && [ -z "${CHAT_TOKENIZER:-}" ] && [ ! -f models/qwen3.5-9b/tokenizer.json ]; then
  python3 download-reranker.py --chat-tokenizer || echo '本次使用字符估算。' >&2
fi
export VECTOR_BACKEND=qdrant
export PORT="${PORT:-8787}"
export KNOWLEDGE_DIR="${KNOWLEDGE_DIR:-./data/full}"
exec ./run-stack.sh
