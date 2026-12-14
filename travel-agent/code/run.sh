#!/bin/sh
set -eu
umask 077
cd "$(dirname "$0")"

# Maven is only needed for the first build or after editing the sources.
jar=target/travel-desk.jar
if [ ! -f "$jar" ] || [ -n "$(find src pom.xml -type f -newer "$jar" -print -quit)" ]; then
  maven=$(command -v mvn || true)
  if [ -z "$maven" ]; then
    for candidate in "/Applications/IntelliJ IDEA CE.app" "/Applications/IntelliJ IDEA.app"; do
      bundled="$candidate/Contents/plugins/maven/lib/maven3/bin/mvn"
      if [ -x "$bundled" ]; then
        maven=$bundled
        break
      fi
    done
  fi
  if [ -z "$maven" ]; then
    echo '构建需要 JDK 21 和 Maven 3.9，请检查安装或使用 IntelliJ IDEA 打开 pom.xml。' >&2
    exit 1
  fi
  "$maven" -B -ntp package
fi
if [ -f .qdrant.env ]; then
  if [ -z "${TRAVEL_QDRANT_KEY:-}" ]; then
    TRAVEL_QDRANT_KEY=$(sed -n 's/^TRAVEL_QDRANT_KEY=//p' .qdrant.env)
    export TRAVEL_QDRANT_KEY
  fi
  export VECTOR_BACKEND="${VECTOR_BACKEND:-qdrant}"
fi
echo "行知 · 启动后请访问 http://127.0.0.1:${PORT:-8787}/"
exec java -jar "$jar"
