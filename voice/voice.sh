#!/bin/sh
# Starts and stops the ResolveDesk voice service (local speech-to-text and text-to-speech for Call IT).
#   ./voice/voice.sh start | stop | status
# First time: python3 -m venv voice/.venv && voice/.venv/bin/pip install faster-whisper piper-tts
#             voice/.venv/bin/python -m piper.download_voices en_US-lessac-medium --data-dir voice/models
DIR="$(cd "$(dirname "$0")" && pwd)"
PID_FILE="$DIR/voice.pid"
LOG="$DIR/voice.log"
running() { [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; }
case "$1" in
  start)
    if running; then echo "Voice service is already running (PID $(cat "$PID_FILE"))"; exit 0; fi
    nohup "$DIR/.venv/bin/python" "$DIR/voice_service.py" >"$LOG" 2>&1 &
    echo $! >"$PID_FILE"
    printf 'Starting the voice service'
    for i in $(seq 1 120); do
      if curl -sf http://127.0.0.1:${VOICE_PORT:-8485}/health >/dev/null 2>&1; then echo; echo "Voice service is running on 127.0.0.1:${VOICE_PORT:-8485}"; exit 0; fi
      if ! running; then echo; echo "It stopped. See $LOG"; exit 1; fi
      printf '.'; sleep 1
    done
    echo; echo "Still loading; see $LOG" ;;
  stop)
    if running; then kill "$(cat "$PID_FILE")"; rm -f "$PID_FILE"; echo "Voice service stopped"; else echo "Voice service is not running"; fi ;;
  status)
    if running; then echo "Voice service is running (PID $(cat "$PID_FILE"))"; curl -s http://127.0.0.1:${VOICE_PORT:-8485}/health; echo; else echo "Voice service is not running"; fi ;;
  *) echo "Usage: $0 start|stop|status"; exit 2 ;;
esac
