#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

SERVER_PORT="${SERVER_PORT:-8080}"
PID_FILE="${ROOT_DIR}/logs/baton.pid"

TARGET_PIDS=""

append_unique_pid() {
  local pid="$1"
  case " ${TARGET_PIDS} " in
    *" ${pid} "*) ;;
    *) TARGET_PIDS="${TARGET_PIDS:+${TARGET_PIDS} }${pid}" ;;
  esac
}

add_pid_if_baton() {
  local pid="$1"
  [[ -z "${pid}" ]] && return 0
  if ! kill -0 "${pid}" 2>/dev/null; then
    return 0
  fi
  local cmd
  cmd="$(ps -ww -p "${pid}" -o command= 2>/dev/null || true)"
  if [[ "${cmd}" == *"baton-0.0.1-SNAPSHOT.jar"* || "${cmd}" == *"me.mzj.baton.BatonApplication"* || "${cmd}" == *"server/pom.xml"*"spring-boot:run"* ]]; then
    append_unique_pid "${pid}"

    local ppid pcmd
    ppid="$(ps -p "${pid}" -o ppid= 2>/dev/null | tr -d '[:space:]' || true)"
    if [[ -n "${ppid}" && "${ppid}" != "1" ]]; then
      pcmd="$(ps -ww -p "${ppid}" -o command= 2>/dev/null || true)"
      if [[ "${pcmd}" == *"server/pom.xml"*"spring-boot:run"* ]]; then
        append_unique_pid "${ppid}"
      fi
    fi
  fi
}

if [[ -f "${PID_FILE}" ]]; then
  FILE_PID="$(tr -d '[:space:]' <"${PID_FILE}" 2>/dev/null || true)"
  add_pid_if_baton "${FILE_PID}"
fi

PORT_PIDS="$(lsof -tiTCP:"${SERVER_PORT}" -sTCP:LISTEN 2>/dev/null || true)"
if [[ -n "${PORT_PIDS}" ]]; then
  while IFS= read -r pid; do
    add_pid_if_baton "${pid}"
  done <<<"${PORT_PIDS}"
fi

if [[ -z "${TARGET_PIDS}" ]]; then
  if [[ -z "${PORT_PIDS}" ]]; then
    rm -f "${PID_FILE}"
  fi
  echo "Baton 当前未运行。"
  exit 0
fi

echo "正在优雅停止 Baton 服务 (PID: ${TARGET_PIDS})..."
# shellcheck disable=SC2086
kill ${TARGET_PIDS} 2>/dev/null || true

MAX_WAIT_TICKS="${STOP_TIMEOUT_TICKS:-70}"
for ((i = 1; i <= MAX_WAIT_TICKS; i++)); do
  STILL_ALIVE=0
  for pid in ${TARGET_PIDS}; do
    if kill -0 "${pid}" 2>/dev/null; then
      STILL_ALIVE=1
      break
    fi
  done
  if [[ ${STILL_ALIVE} -eq 0 ]]; then
    rm -f "${PID_FILE}"
    echo "Baton 已停止。"
    exit 0
  fi
  sleep 0.5
done

echo "等待优雅退出超时，正在强制终止残留进程..."
for pid in ${TARGET_PIDS}; do
  if kill -0 "${pid}" 2>/dev/null; then
    kill -9 "${pid}" 2>/dev/null || true
  fi
done

rm -f "${PID_FILE}"
echo "Baton 已强制停止。"
