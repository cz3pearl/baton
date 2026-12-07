#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

if [[ -z "${JAVA_HOME:-}" && -d "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home" ]]; then
  export JAVA_HOME="/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home"
fi

export PATH="${JAVA_HOME:+${JAVA_HOME}/bin:}/opt/maven/apache-maven-3.9.11/bin:/opt/homebrew/bin:/usr/local/bin:${PATH}"

EXTRA_MVN_ARGS=()
AGENT_JAR="$(ls "${HOME}/.m2/repository/net/bytebuddy/byte-buddy-agent"/*/*.jar 2>/dev/null | grep -v sources | grep -v javadoc | tail -n 1 || true)"
if [[ -z "${AGENT_JAR}" && -d "/Users/miao/.m2/repository/net/bytebuddy/byte-buddy-agent" ]]; then
  AGENT_JAR="$(ls /Users/miao/.m2/repository/net/bytebuddy/byte-buddy-agent/*/*.jar 2>/dev/null | grep -v sources | grep -v javadoc | tail -n 1 || true)"
fi
if [[ -n "${AGENT_JAR}" ]]; then
  EXTRA_MVN_ARGS+=("-DargLine=-javaagent:${AGENT_JAR} -XX:+EnableDynamicAgentLoading")
fi

echo "==> [1/2] 运行后端全部单元与集成测试 (mvn test)..."
mvn -f "${ROOT_DIR}/server/pom.xml" test "${EXTRA_MVN_ARGS[@]}"

echo "==> [2/2] 运行页面自动冒烟测试 (tag: ui-smoke)..."
mvn -f "${ROOT_DIR}/server/pom.xml" test -Dgroups=ui-smoke -Dsurefire.excludedGroups= "${EXTRA_MVN_ARGS[@]}"

echo "==> 全部检查通过（后端全部测试 + 页面自动冒烟测试）。"
