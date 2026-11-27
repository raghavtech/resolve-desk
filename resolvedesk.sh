#!/usr/bin/env bash
#
# Starts, stops and inspects ResolveDesk.
#
#   ./resolvedesk.sh start | stop | restart | status | logs [-f] [lines]
#
# Optional environment variables:
#   RESOLVEDESK_PORT       port to listen on (default 8484)
#   RESOLVEDESK_DATA_DIR   index, settings, models and logs (default ~/.resolvedesk)
#   JAVA_OPTS            extra JVM options, such as -Xmx12g

set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="$ROOT/target/resolvedesk.jar"
PORT="${RESOLVEDESK_PORT:-8484}"
DATA_DIR="${RESOLVEDESK_DATA_DIR:-$HOME/.resolvedesk}"
PID_FILE="$DATA_DIR/resolvedesk.pid"
LOG_FILE="$DATA_DIR/logs/resolvedesk.log"
STATUS_URL="http://127.0.0.1:$PORT/api/status"
START_TIMEOUT=60
# Longer than the 30 seconds the app allows an ingest to stop and save its progress.
STOP_TIMEOUT=45
MAX_LOG_BYTES=$((10 * 1024 * 1024))

# Prints the PID only if the recorded process really is this app, since the OS can reuse a stale PID.
running_pid() {
  [ -f "$PID_FILE" ] || return 1
  local pid
  pid="$(cat "$PID_FILE" 2>/dev/null)"
  [ -n "$pid" ] || return 1
  case "$(ps -o command= -p "$pid" 2>/dev/null)" in
    *resolvedesk.jar*) echo "$pid" ;;
    *) return 1 ;;
  esac
}

json_string() { sed -nE "s/.*\"$2\":\"([^\"]*)\".*/\1/p" <<<"$1" | head -n 1; }
# Greedy matching would find the last occurrence, and "chunks" also appears later under "ingest".
json_first_number() { grep -oE "\"$2\":[0-9]+" <<<"$1" | head -n 1 | cut -d: -f2; }

start() {
  local pid
  if pid="$(running_pid)"; then
    echo "ResolveDesk is already running (PID $pid) at http://localhost:$PORT"
    return 0
  fi
  if [ ! -f "$JAR" ]; then
    echo "Can't find $JAR. Build it first: mvn package -DskipTests" >&2
    return 1
  fi
  if ! command -v java >/dev/null 2>&1; then
    echo "Can't find java. ResolveDesk needs Java 17 or newer." >&2
    return 1
  fi
  if command -v lsof >/dev/null 2>&1 && lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >/dev/null 2>&1; then
    echo "Port $PORT is already in use. Stop that program, or choose another port: RESOLVEDESK_PORT=9000 $0 start" >&2
    return 1
  fi

  mkdir -p "$(dirname "$LOG_FILE")"
  if [ -f "$LOG_FILE" ] && [ "$(wc -c <"$LOG_FILE")" -gt "$MAX_LOG_BYTES" ]; then
    mv "$LOG_FILE" "$LOG_FILE.1"
  fi

  # shellcheck disable=SC2086  # JAVA_OPTS is meant to split into separate options.
  nohup java ${JAVA_OPTS:-} -jar "$JAR" --server.port="$PORT" --resolvedesk.data-dir="$DATA_DIR" >>"$LOG_FILE" 2>&1 &
  pid=$!
  echo "$pid" >"$PID_FILE"

  printf 'Starting ResolveDesk'
  local waited=0
  while [ "$waited" -lt "$START_TIMEOUT" ]; do
    if ! kill -0 "$pid" 2>/dev/null; then
      echo
      rm -f "$PID_FILE"
      echo "ResolveDesk exited during startup. Last log lines:" >&2
      tail -n 20 "$LOG_FILE" >&2
      return 1
    fi
    if curl -fsS -m 2 "$STATUS_URL" >/dev/null 2>&1; then
      echo
      echo "ResolveDesk is running (PID $pid) at http://localhost:$PORT"
      return 0
    fi
    printf '.'
    sleep 1
    waited=$((waited + 1))
  done
  echo
  echo "ResolveDesk hasn't answered after ${START_TIMEOUT}s but is still running (PID $pid). Check: $0 logs" >&2
  return 1
}

stop() {
  local pid
  if ! pid="$(running_pid)"; then
    rm -f "$PID_FILE"
    echo "ResolveDesk is not running"
    return 0
  fi
  kill "$pid"
  printf 'Stopping ResolveDesk'
  local waited=0
  while kill -0 "$pid" 2>/dev/null; do
    if [ "$waited" -ge "$STOP_TIMEOUT" ]; then
      echo
      echo "It didn't stop within ${STOP_TIMEOUT}s, so forcing it. The index stays intact, and the next scan redoes any unsaved work."
      kill -9 "$pid" 2>/dev/null
      break
    fi
    printf '.'
    sleep 1
    waited=$((waited + 1))
  done
  rm -f "$PID_FILE"
  echo
  echo "ResolveDesk stopped"
}

status() {
  local pid
  if ! pid="$(running_pid)"; then
    echo "ResolveDesk is not running"
    # 3 is the conventional exit code for "not running".
    return 3
  fi
  echo "ResolveDesk is running"
  echo "  PID:     $pid"
  echo "  Uptime:  $(ps -o etime= -p "$pid" | tr -d ' ')"
  echo "  URL:     http://localhost:$PORT"
  echo "  Data:    $DATA_DIR"
  echo "  Logs:    $LOG_FILE"

  local body
  if ! body="$(curl -fsS -m 10 "$STATUS_URL" 2>/dev/null)"; then
    echo "  The process is up, but it isn't answering on port $PORT. It may still be starting. Check: $0 logs"
    return 1
  fi
  if grep -q '"reachable":true' <<<"$body"; then
    echo "  Ollama:  reachable"
  else
    echo "  Ollama:  NOT reachable"
  fi
  echo "  Index:   $(json_first_number "$body" files) files, $(json_first_number "$body" chunks) chunks"
  echo "  Ingest:  $(json_string "$body" state)"
  if grep -q '"reindexRequired":true' <<<"$body"; then
    echo "  Note:    index settings have changed, and a reindex is needed to apply them"
  fi
}

logs() {
  local follow=0 lines=100 arg
  for arg in "$@"; do
    case "$arg" in
      -f|--follow) follow=1 ;;
      *[!0-9]*|'') echo "Usage: $0 logs [-f] [lines]" >&2; return 2 ;;
      *) lines="$arg" ;;
    esac
  done
  if [ ! -f "$LOG_FILE" ]; then
    echo "No log file yet at $LOG_FILE"
    return 0
  fi
  if [ "$follow" -eq 1 ]; then
    exec tail -n "$lines" -f "$LOG_FILE"
  else
    tail -n "$lines" "$LOG_FILE"
  fi
}

usage() {
  echo "Usage: $0 {start|stop|restart|status|logs [-f] [lines]}" >&2
  return 2
}

command="${1:-}"
[ $# -gt 0 ] && shift
# The Call IT voice service (local speech-to-text and text-to-speech) runs alongside when it's installed.
VOICE="$ROOT/voice/voice.sh"
voice() {
  if [ -x "$VOICE" ] && [ -x "$ROOT/voice/.venv/bin/python" ]; then "$VOICE" "$1"; fi
}

case "$command" in
  start) start && voice start ;;
  stop) voice stop; stop ;;
  restart) stop && start && voice start ;;
  status) status; voice status ;;
  logs) logs "$@" ;;
  *) usage ;;
esac
