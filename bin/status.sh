#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

SERVER_PORT="${SERVER_PORT:-8080}"
LOG_DIR="${ROOT_DIR}/logs"
PID_FILE="${LOG_DIR}/baton.pid"
APP_LOG="${LOG_DIR}/baton.log"
CONSOLE_LOG="${LOG_DIR}/console.log"
HEALTH_URL="http://127.0.0.1:${SERVER_PORT}/api/health"

# Check whether a PID exists (distinguishes ESRCH "No such process" from EPERM "Operation not permitted")
pid_exists() {
  local pid="$1"
  [[ -z "${pid}" ]] && return 1
  local err=""
  if kill -0 "${pid}" 2>/dev/null; then
    return 0
  fi
  err="$(kill -0 "${pid}" 2>&1 || true)"
  if [[ "${err}" == *"Operation not permitted"* || "${err}" == *"not permitted"* ]]; then
    return 0
  fi
  return 1
}

# Output: "baton" | "other" | "dead"
classify_pid() {
  local pid="$1"
  local port_cmd="${2:-}"
  if ! pid_exists "${pid}"; then
    echo "dead"
    return 0
  fi

  local cmd=""
  if cmd="$(ps -ww -p "${pid}" -o command= 2>/dev/null)" && [[ -n "${cmd}" ]]; then
    if [[ "${cmd}" == *"baton-0.0.1-SNAPSHOT.jar"* || "${cmd}" == *"me.mzj.baton.BatonApplication"* || "${cmd}" == *"server/pom.xml"*"spring-boot:run"* ]]; then
      echo "baton"
    else
      echo "other"
    fi
    return 0
  fi

  # Fallback when ps is restricted (e.g., inside sandbox): combine pidFile / lsof command name
  if [[ -n "${PID_FROM_FILE:-}" && "${pid}" == "${PID_FROM_FILE}" ]]; then
    echo "baton"
  elif [[ "${port_cmd}" == java* ]]; then
    echo "baton"
  else
    echo "other"
  fi
}

PID_FROM_FILE=""
if [[ -f "${PID_FILE}" ]]; then
  PID_FROM_FILE="$(tr -d '[:space:]' <"${PID_FILE}" 2>/dev/null || true)"
fi

LSOF_OUT="$(lsof -nP -iTCP:"${SERVER_PORT}" -sTCP:LISTEN -F pc 2>/dev/null || true)"
ACTIVE_BATON_PIDS=""
OTHER_PORT_PIDS=""

append_csv() {
  local current="$1"
  local item="$2"
  case ", ${current}, " in
    *", ${item}, "*) echo "${current}" ;;
    *) echo "${current:+${current}, }${item}" ;;
  esac
}

if [[ -n "${LSOF_OUT}" ]]; then
  cur_pid=""
  cur_cmd=""
  while IFS= read -r line; do
    case "${line}" in
      p*)
        if [[ -n "${cur_pid}" ]]; then
          if [[ "$(classify_pid "${cur_pid}" "${cur_cmd}")" == "baton" ]]; then
            ACTIVE_BATON_PIDS="$(append_csv "${ACTIVE_BATON_PIDS}" "${cur_pid}")"
          else
            OTHER_PORT_PIDS="$(append_csv "${OTHER_PORT_PIDS}" "${cur_pid}")"
          fi
        fi
        cur_pid="${line#p}"
        cur_cmd=""
        ;;
      c*)
        cur_cmd="${line#c}"
        ;;
    esac
  done <<<"${LSOF_OUT}"
  if [[ -n "${cur_pid}" ]]; then
    if [[ "$(classify_pid "${cur_pid}" "${cur_cmd}")" == "baton" ]]; then
      ACTIVE_BATON_PIDS="$(append_csv "${ACTIVE_BATON_PIDS}" "${cur_pid}")"
    else
      OTHER_PORT_PIDS="$(append_csv "${OTHER_PORT_PIDS}" "${cur_pid}")"
    fi
  fi
fi

PID_FILE_STATE="不存在"
if [[ -f "${PID_FILE}" ]]; then
  case "$(classify_pid "${PID_FROM_FILE}")" in
    baton) PID_FILE_STATE="活跃 (${PID_FROM_FILE})" ;;
    other) PID_FILE_STATE="陈旧/非 Baton 进程 (${PID_FROM_FILE})" ;;
    *)     PID_FILE_STATE="陈旧/进程已退出 (${PID_FROM_FILE:-空})" ;;
  esac
fi

if [[ -z "${ACTIVE_BATON_PIDS}" && -n "${PID_FROM_FILE}" && "$(classify_pid "${PID_FROM_FILE}")" == "baton" ]]; then
  ACTIVE_BATON_PIDS="${PID_FROM_FILE}"
fi

HEALTH_HTTP_CODE="000"
HEALTH_BODY=""
if TMP_RESP="$(curl -sS -m 2 -w $'\n%{http_code}' "${HEALTH_URL}" 2>/dev/null)"; then
  HEALTH_HTTP_CODE="$(tail -n 1 <<<"${TMP_RESP}")"
  HEALTH_BODY="$(sed '$d' <<<"${TMP_RESP}")"
fi

OVERALL_STATE="STOPPED"
EXIT_CODE=1
if [[ -n "${ACTIVE_BATON_PIDS}" ]]; then
  if [[ "${HEALTH_HTTP_CODE}" == "200" ]]; then
    OVERALL_STATE="RUNNING (HEALTHY)"
    EXIT_CODE=0
  else
    OVERALL_STATE="RUNNING (UNHEALTHY / STARTING)"
    EXIT_CODE=1
  fi
elif [[ -n "${OTHER_PORT_PIDS}" ]]; then
  OVERALL_STATE="STOPPED (PORT_OCCUPIED_BY_OTHER: ${OTHER_PORT_PIDS})"
  EXIT_CODE=1
fi

echo "=== Baton 服务状态 ==="
echo "运行状态 : ${OVERALL_STATE}"
echo "监听端口 : ${SERVER_PORT} (http://127.0.0.1:${SERVER_PORT})"
echo "进程 PID : ${ACTIVE_BATON_PIDS:-无} (PID 文件: ${PID_FILE_STATE})"
if [[ "${HEALTH_HTTP_CODE}" != "000" ]]; then
  echo "健康检查 : HTTP ${HEALTH_HTTP_CODE} ${HEALTH_BODY}"
else
  echo "健康检查 : 未响应 (${HEALTH_URL})"
fi
echo "应用日志 : ${APP_LOG} ($( [[ -f "${APP_LOG}" ]] && echo "已生成" || echo "未生成" ))"
echo "启动输出 : ${CONSOLE_LOG} ($( [[ -f "${CONSOLE_LOG}" ]] && echo "已生成" || echo "未生成" ))"

exit "${EXIT_CODE}"
