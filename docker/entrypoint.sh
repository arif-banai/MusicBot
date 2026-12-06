#!/bin/sh
set -eu

JAR="/app/app.jar"

if [ ! -f "$JAR" ]; then
  echo "[ERROR] JAR file not found at /app/app.jar"
  exit 1
fi

# Staged updates (web dashboard "Update" button): the bot downloads and verifies a newer jar into
# updates/app.jar inside the data volume, then exits so the container restarts into it.
#  - updates/booting is written here and removed by the bot once Discord is ready. If it is still there
#    at the next start, the staged jar never came up, so it is set aside and the built-in jar is used.
#  - A staged jar older than the jar in the image (e.g. after pulling a newer image) is ignored.
STAGED="updates/app.jar"
if [ -f "$STAGED" ]; then
  if [ -f "updates/booting" ]; then
    echo "[WARN] Previous staged update never finished starting; rolling back to the built-in jar"
    mv -f "$STAGED" "updates/failed.jar"
    rm -f "updates/booting"
  elif [ "$STAGED" -nt "$JAR" ]; then
    touch "updates/booting"
    JAR="$STAGED"
  else
    echo "[INFO] Ignoring staged update older than the image's jar"
  fi
fi
export JMUSICBOT_UPDATER=1
export JMUSICBOT_JAR="$JAR"

echo "[INFO] ========================================"
echo "[INFO] JMusicBot Containerized"
echo "[INFO] ========================================"
echo "[INFO] Selected jar: $JAR"
echo "[INFO] Working directory: $(pwd)"
if [ -f "config.txt" ]; then
  echo "[INFO] config.txt: Found (existing)"
else
  echo "[INFO] config.txt: Not found (a starter one will be created)"
fi
# Report whether the env settings are present, never their values
for var in DISCORD_TOKEN DISCORD_OWNER; do
  eval "val=\${$var:-}"
  if [ -n "$(printf '%s' "$val" | tr -d '[:space:]')" ]; then
    echo "[INFO] $var: set"
  else
    echo "[INFO] $var: not set"
  fi
done
echo "[INFO] ========================================"

# Default JVM options for optimal audio performance (ZGC with sub-ms pauses)
# Set JAVA_OPTS to override; add -Xms/-Xmx for heap limits if desired
: "${JAVA_OPTS:=-XX:+UseZGC -XX:+AlwaysPreTouch}"

# Build argv
set -- java -Dnogui=true --enable-native-access=ALL-UNNAMED

# Append JAVA_OPTS (either default or user-provided)
if [ -n "${JAVA_OPTS:-}" ]; then
  # shellcheck disable=SC2086
  set -- "$@" $JAVA_OPTS
fi

set -- "$@" -jar "$JAR"

exec "$@"
