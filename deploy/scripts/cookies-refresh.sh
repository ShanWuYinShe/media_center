#!/usr/bin/env bash
# 刷新 YouTube cookies 会话：用**现有 cookies** 以与 vod_extractor 完全相同的
# extractor-args 完成一次真实解析，yt-dlp 会把 YouTube 回发的新会话 token 写回
# cookie 文件；成功后原子替换原文件（保留原属主/权限）。无需浏览器重新导出——
# 只有当 cookies 彻底失效（全部探针视频刷新解析均失败）时才需要人工导出。
#
# 用法: scripts/cookies-refresh.sh [视频URL]
#   不带参数时按探针候选列表顺序尝试，任一成功即可（见下方 PROBE_IDS）；带参数时只试该视频。
#   需在 deploy/ 目录的宿主机上执行（make cookies-refresh）。
set -euo pipefail
cd "$(dirname "$0")/.."
# .env 的值可能含分号（多个 extractor 命名空间以 ; 分隔），直接 source 会被 bash 当成
# 命令分隔符执行；只按行提取所需变量原文，不做 shell 求值。
VOD_EXTRACTOR_EXTRACTOR_ARGS="$(grep -E '^VOD_EXTRACTOR_EXTRACTOR_ARGS=' .env 2>/dev/null | head -1 | cut -d= -f2- || true)"
# .env 未设置该变量时，回落到与 docker-compose.yml 中 VOD_EXTRACTOR_EXTRACTOR_ARGS
# 默认值相同的字符串；修改默认值时两处必须同步。历史的 youtube:player_client=web
# 段已移除（旧实现下该段不生效；显式单客户端实测成功率更低，见部署记录）。
if [ -z "${VOD_EXTRACTOR_EXTRACTOR_ARGS:-}" ]; then
  VOD_EXTRACTOR_EXTRACTOR_ARGS='youtubepot-bgutilhttp:base_url=http://bgutil_pot:4416'
fi

SUDO=""; [ "$(id -u)" -ne 0 ] && SUDO="sudo"

# 探针视频候选（仅作探针用途、均为热门稳定视频，可替换）：单个视频可能因地区/版权/
# 年龄限制等视频维度原因被 YouTube 以 bot_check 拒绝，那不代表 cookies 失效，故按
# 顺序尝试多个候选，任一解析成功且返回非空 formats 即判定 cookies 有效。
PROBE_IDS=(dQw4w9WgXcQ aqz-KE-bpKQ 9bZkp7q19f0)
if [ -n "${1:-}" ]; then
  PROBES=("${1}")
else
  PROBES=()
  for PROBE_ID in "${PROBE_IDS[@]}"; do
    PROBES+=("https://www.youtube.com/watch?v=${PROBE_ID}")
  done
fi
COOKIE="data/vod/youtube-cookies.txt"
TMP="data/vod/cookies-refresh.tmp"
ERR="$(mktemp)"
JSON_TMP="$(mktemp)"
# 退出时必清理临时副本与探针 JSON（含失败路径），避免 cookies 副本长期残留
trap 'rm -f "${TMP}" "${ERR}" "${JSON_TMP}"' EXIT

[ -f "$COOKIE" ] || { echo "cookies 不存在: $COOKIE"; exit 1; }
OWNER="$(stat -c %u:%g "$COOKIE")"
MODE="$(stat -c %a "$COOKIE")"
CID="$(docker compose --env-file versions.env --env-file .env ps -q vod_extractor)"
[ -n "$CID" ] || { echo "vod_extractor 容器未运行"; exit 1; }
NET="$(docker inspect "$CID" --format '{{range $k,$_ := .NetworkSettings.Networks}}{{$k}}{{end}}')"
IMG="$(docker inspect "$CID" --format '{{.Config.Image}}')"
# cookie 文件常带受限属主/权限（如 640 非本用户），读取需提权
$SUDO cp "$COOKIE" "$TMP"
$SUDO chown "$(id -u):$(id -g)" "$TMP"
chmod 600 "$TMP"

ARGS=()
if [ -n "${VOD_EXTRACTOR_EXTRACTOR_ARGS:-}" ]; then
  # 与 vod_extractor/server.py 一致:按 ";" 拆分,每段一个 --extractor-args
  # (单个 flag 只能承载一个命名空间,多段拼进一个 flag 时后面的段不生效);
  # 空段/纯空白段跳过,段首尾空白去除。
  _remaining="${VOD_EXTRACTOR_EXTRACTOR_ARGS}"
  while [ -n "${_remaining}" ]; do
    case "${_remaining}" in
      *';'*)
        _part="${_remaining%%;*}"
        _remaining="${_remaining#*;}"
        ;;
      *)
        _part="${_remaining}"
        _remaining=""
        ;;
    esac
    _part="$(printf '%s' "${_part}" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//')"
    [ -n "${_part}" ] || continue
    ARGS+=(--extractor-args "${_part}")
  done
  unset _remaining _part
fi

# 用 GNU timeout 给每次探针解析设 120s 上限（防挂死）；macOS 无 GNU timeout 时
# 用 gtimeout，再没有则不加超时直接跑（本脚本实际在 Linux 部署服务器上执行），不引入新依赖。
TIMEOUT_PREFIX=()
if command -v timeout >/dev/null 2>&1; then
  TIMEOUT_PREFIX=(timeout 120)
elif command -v gtimeout >/dev/null 2>&1; then
  TIMEOUT_PREFIX=(gtimeout 120)
fi

# 成功判定：解析 exit 0 且 JSON 含非空 formats 数组（仅看 exit code 不足以证明 cookies 有效）
probe_has_formats() {
  if command -v python3 >/dev/null 2>&1; then
    python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); f=d.get("formats") if isinstance(d,dict) else None; sys.exit(0 if isinstance(f,list) and f else 1)' "${JSON_TMP}" 2>/dev/null
  else
    # 无 python3 时回落 grep：去掉换行后匹配 "formats":[{（空数组 [] 不算成功）
    tr -d '\n\r' < "${JSON_TMP}" | grep -Eq '"formats"[[:space:]]*:[[:space:]]*\[[[:space:]]*\{'
  fi
}

SUCCESS_ID=""
LAST_ID=""
LAST_REASON=""
for URL in "${PROBES[@]}"; do
  echo "刷新中（探针）: ${URL}"
  : > "${JSON_TMP}"
  : > "${ERR}"
  if ${TIMEOUT_PREFIX[@]+"${TIMEOUT_PREFIX[@]}"} docker run --rm --user 0:0 --network "$NET" -v "$(pwd)/data/vod":/work -w /work \
    "$IMG" yt-dlp --cookies /work/cookies-refresh.tmp --no-warnings \
    ${ARGS[@]+"${ARGS[@]}"} --dump-single-json --no-playlist "$URL" \
    >"${JSON_TMP}" 2>"${ERR}"; then
    probe_rc=0
  else
    probe_rc=$?
  fi
  LAST_ID="${URL}"
  if [ "${probe_rc}" -eq 0 ] && probe_has_formats; then
    SUCCESS_ID="${URL}"
    break
  fi
  if [ "${probe_rc}" -eq 0 ]; then
    LAST_REASON="exit 0 但 JSON 无非空 formats"
  else
    LAST_REASON="exit ${probe_rc}"
  fi
  echo "警告: 探针 ${URL} 不可用（${LAST_REASON}），尝试下一个候选（可能是单个视频问题，非 cookies 本身失效）"
  rm -f "${JSON_TMP}"
  : > "${JSON_TMP}"
done
if [ -z "${SUCCESS_ID:-}" ]; then
  echo "刷新失败: 所有候选探针均失败（最后一个 ${LAST_ID}: ${LAST_REASON}），cookies 可能已彻底失效，需浏览器重新导出:"
  tail -5 "${ERR}"
  exit 1
fi
echo "探针成功: ${SUCCESS_ID}"
rm -f "${JSON_TMP}"

# 回写前先留时间戳备份（属主/权限与原文件一致），刷新写坏时可回滚
BACKUP="data/vod/cookies.bak.$(date +%Y%m%d-%H%M%S).txt"
$SUDO install -o "${OWNER%%:*}" -g "${OWNER##*:}" -m "$MODE" "$COOKIE" "$BACKUP"
$SUDO install -o "${OWNER%%:*}" -g "${OWNER##*:}" -m "$MODE" "$TMP" "$COOKIE"
echo "cookies 已刷新并回写: $COOKIE (属主/权限保持 ${OWNER} ${MODE})；原文件备份在 ${BACKUP}"
echo '验证: cd deploy && make ps，并用 /health 的 cookies/age_seconds/解析成功率确认。'
