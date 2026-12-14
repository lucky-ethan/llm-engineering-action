#!/bin/sh
# Opt-in isolated backend. The default run.sh never needs Docker.
set -eu
cd "$(dirname "$0")"
umask 077
if [ ! -e .stack.env ]; then
  if [ "${1:-start}" = stop ]; then
    echo '缺少 .stack.env，未启动数据库或配置文件已移除。' >&2
    exit 1
  fi
  (set -C
  {
    printf 'TRAVEL_MYSQL_PASSWORD=%s\n' "$(openssl rand -hex 24)"
    printf 'TRAVEL_REDIS_PASSWORD=%s\n' "$(openssl rand -hex 24)"
    printf 'TRAVEL_ROOT_PASSWORD=%s\n' "$(openssl rand -hex 24)"
  } > .stack.env)
fi
# Parse only these values. Never run shell commands from the configuration file.
TRAVEL_MYSQL_PASSWORD=$(sed -n 's/^TRAVEL_MYSQL_PASSWORD=//p' .stack.env)
TRAVEL_REDIS_PASSWORD=$(sed -n 's/^TRAVEL_REDIS_PASSWORD=//p' .stack.env)
TRAVEL_ROOT_PASSWORD=$(sed -n 's/^TRAVEL_ROOT_PASSWORD=//p' .stack.env)
export TRAVEL_MYSQL_PASSWORD TRAVEL_REDIS_PASSWORD TRAVEL_ROOT_PASSWORD
case "${1:-start}" in
  stop) exec docker compose stop ;;
  start) docker compose up -d --wait ;;
  *) echo '用法：./travel-agent/code/run-stack.sh [start|stop]' >&2; exit 1 ;;
esac
unset TRAVEL_ROOT_PASSWORD
export KNOWLEDGE_BACKEND=mysql-redis
export PORT="${PORT:-8788}"
exec ./run.sh
