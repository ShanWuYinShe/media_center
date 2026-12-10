#!/usr/bin/env bash
# 版本钉一致性检查：deploy/versions.env 是部署版本唯一来源，但几处 Dockerfile 的
# ARG 默认值与 ci.yml 的 setup-go/setup-python 版本是人工同步的副本（裸 docker
# build 会落到这些默认值，漂移时静默装入旧版）。本脚本逐项比对，不一致退出 1。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

FAILURES=0

# 从 versions.env 读取 KEY 的值（纯文本解析，不执行文件内容）
env_value() {
  local key="$1" value
  value="$(grep -E "^${key}=" "${REPO_ROOT}/deploy/versions.env" | head -n 1 | cut -d= -f2- || true)"
  printf '%s' "${value}"
}

# 从 Dockerfile 读取 ARG KEY 的默认值，无匹配时输出空
dockerfile_arg() {
  local file="$1" key="$2" value
  value="$(grep -E "^ARG ${key}=" "${REPO_ROOT}/${file}" 2>/dev/null | head -n 1 | cut -d= -f2- || true)"
  printf '%s' "${value}"
}

# 从 ci.yml 读取某 key 的版本值（去掉引号与空白，如 go-version: '1.26.11'）
ci_version() {
  local key="$1" value
  value="$(grep -E "^[[:space:]]*${key}:" "${REPO_ROOT}/.github/workflows/ci.yml" | head -n 1 | cut -d: -f2- | sed -E "s/['\"]//g; s/[[:space:]]//g" || true)"
  printf '%s' "${value}"
}

check() {
  # check <显示名> <期望值 versions.env> <实际值 副本>
  local name="$1" expected="$2" actual="$3"
  if [ -z "${expected}" ]; then
    echo "FAIL ${name}: deploy/versions.env 中缺失/为空，无法比对" >&2
    FAILURES=$((FAILURES + 1))
    return
  fi
  if [ "${expected}" = "${actual}" ]; then
    echo "OK   ${name} = ${actual}"
  else
    echo "FAIL ${name}: versions.env=${expected}，副本=${actual:-<缺失>}（请同步；版本唯一来源为 deploy/versions.env）" >&2
    FAILURES=$((FAILURES + 1))
  fi
}

check "GO_VERSION (media_server/Dockerfile)" \
  "$(env_value GO_VERSION)" "$(dockerfile_arg media_server/Dockerfile GO_VERSION)"
check "ALPINE_VERSION (media_server/Dockerfile)" \
  "$(env_value ALPINE_VERSION)" "$(dockerfile_arg media_server/Dockerfile ALPINE_VERSION)"
check "PYTHON_VERSION (vod_extractor/Dockerfile)" \
  "$(env_value PYTHON_VERSION)" "$(dockerfile_arg vod_extractor/Dockerfile PYTHON_VERSION)"
check "YT_DLP_VERSION (vod_extractor/Dockerfile)" \
  "$(env_value YT_DLP_VERSION)" "$(dockerfile_arg vod_extractor/Dockerfile YT_DLP_VERSION)"
check "DENO_VERSION (vod_extractor/Dockerfile)" \
  "$(env_value DENO_VERSION)" "$(dockerfile_arg vod_extractor/Dockerfile DENO_VERSION)"
check "BGUTIL_POT_VERSION (vod_extractor/Dockerfile)" \
  "$(env_value BGUTIL_POT_VERSION)" "$(dockerfile_arg vod_extractor/Dockerfile BGUTIL_POT_VERSION)"
check "NGINX_VERSION (deploy/nginx/Dockerfile)" \
  "$(env_value NGINX_VERSION)" "$(dockerfile_arg deploy/nginx/Dockerfile NGINX_VERSION)"
check "GO_VERSION (ci.yml setup-go)" \
  "$(env_value GO_VERSION)" "$(ci_version go-version)"
check "PYTHON_VERSION (ci.yml setup-python)" \
  "$(env_value PYTHON_VERSION)" "$(ci_version python-version)"

if [ "${FAILURES}" -gt 0 ]; then
  echo "版本钉不一致共 ${FAILURES} 项（见上）" >&2
  exit 1
fi
echo "版本钉一致性检查全部通过"
