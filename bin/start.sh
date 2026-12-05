#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

export PATH="${HOME}/.gemini/bin:/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin:/opt/maven/apache-maven-3.9.11/bin:/opt/homebrew/bin:/usr/local/bin:${PATH}"

SERVER_PORT="${SERVER_PORT:-8080}"
LOG_DIR="${ROOT_DIR}/logs"
PID_FILE="${LOG_DIR}/baton.pid"
CONSOLE_LOG="${LOG_DIR}/console.log"
JAR_FILE="${ROOT_DIR}/server/target/baton-0.0.1-SNAPSHOT.jar"

mkdir -p "${LOG_DIR}"

if [[ -f "${PID_FILE}" ]]; then
  EXISTING_PID="$(cat "${PID_FILE}" 2>/dev/null || true)"
  if [[ -n "${EXISTING_PID}" ]] && kill -0 "${EXISTING_PID}" 2>/dev/null; then
    echo "Baton 已在运行中 (PID: ${EXISTING_PID}, Port: ${SERVER_PORT})。"
    exit 0
  fi
  rm -f "${PID_FILE}"
fi

PORT_PIDS="$(lsof -tiTCP:"${SERVER_PORT}" -sTCP:LISTEN 2>/dev/null || true)"
if [[ -n "${PORT_PIDS}" ]]; then
  echo "启动失败：端口 ${SERVER_PORT} 已被进程 (${PORT_PIDS//$'\n'/, }) 占用，请先执行 ./bin/stop.sh 或检查端口冲突。" >&2
  exit 1
fi

echo "正在编译打包 Baton 服务..."
mvn -f "${ROOT_DIR}/server/pom.xml" package -DskipTests -q

if [[ ! -f "${JAR_FILE}" ]]; then
  echo "启动失败：未找到构建产物 ${JAR_FILE}" >&2
  exit 1
fi

echo "正在后台启动 Baton 服务 (Port: ${SERVER_PORT})..."
(
  cd "${ROOT_DIR}"
  nohup java -jar "${JAR_FILE}" --server.port="${SERVER_PORT}" >"${CONSOLE_LOG}" 2>&1 &
  echo $! >"${PID_FILE}"
)

APP_PID="$(cat "${PID_FILE}")"
HEALTH_URL="http://127.0.0.1:${SERVER_PORT}/api/health"
MAX_WAIT_TICKS=60

for ((i = 1; i <= MAX_WAIT_TICKS; i++)); do
  if ! kill -0 "${APP_PID}" 2>/dev/null; then
    echo "启动失败：Baton 进程 (PID: ${APP_PID}) 已意外退出，最近日志如下：" >&2
    tail -n 30 "${CONSOLE_LOG}" >&2 || true
    rm -f "${PID_FILE}"
    exit 1
  fi

  if curl -fsS "${HEALTH_URL}" >/dev/null 2>&1; then
    echo "Baton 启动成功 (PID: ${APP_PID}, 地址: http://localhost:${SERVER_PORT}, 日志: logs/baton.log)"
    exit 0
  fi

  sleep 0.5
done

echo "启动超时：进程 (PID: ${APP_PID}) 已拉起，但 30 秒内 ${HEALTH_URL} 未就绪，请检查 logs/baton.log。" >&2
exit 1
