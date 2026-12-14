#!/bin/sh
set -eu
cd "$(dirname "$0")"
if [ -f target/classes/desk/graph/GraphWorker.class ] && [ -d target/dependency ] &&
   [ -z "$(find src pom.xml -type f -newer target/classes/desk/graph/GraphWorker.class -print -quit)" ]; then exit 0; fi
maven=$(command -v mvn || true)
if [ -z "$maven" ]; then
  for candidate in "/Applications/IntelliJ IDEA CE.app" "/Applications/IntelliJ IDEA.app"; do
    bundled="$candidate/Contents/plugins/maven/lib/maven3/bin/mvn"
    if [ -x "$bundled" ]; then maven=$bundled; break; fi
  done
fi
if [ -z "$maven" ]; then echo '需要 Maven 3.9 和 JDK 21' >&2; exit 1; fi
exec "$maven" -B -ntp process-classes
