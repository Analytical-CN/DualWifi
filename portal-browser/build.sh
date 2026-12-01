#!/bin/sh
set -eu
BASE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
DEVKIT=${DEVKIT:-$HOME/Data/devkit}
GRADLE=${GRADLE:-$DEVKIT/gradle/bin/gradle}
JAVA_HOME=${JAVA_HOME:-$DEVKIT/jdk/17}
export JAVA_HOME
PATH=$JAVA_HOME/bin:$PATH
export PATH
if [ ! -x "$GRADLE" ]; then
  echo "Gradle executable not found: $GRADLE" >&2
  exit 1
fi
exec "$GRADLE" -p "$BASE" assembleDebug "$@"
