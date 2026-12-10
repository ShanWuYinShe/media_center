#!/bin/sh
# Fetch Cloudflare IP ranges and generate nginx real-ip include.
# 与 workwork services/nginx 同源（同一维护者）；本站无 cron，容器每次
# 启动时经 /docker-entrypoint.d/20-fetch-cloudflare-ips.sh 刷新一次。
# 纪律：无论拉取/校验/写入哪一步失败，都必须让 OUT 存在且可用——否则
# nginx 因 include 缺失直接起不来（容器 crash-loop）。
set -eu

OUT=/etc/nginx/cloudflare-ips.conf
TMP=$(mktemp /tmp/cf-ips.XXXXXX)
V4=$(mktemp /tmp/cf-v4.XXXXXX)
V6=$(mktemp /tmp/cf-v6.XXXXXX)
RAW4=$(mktemp /tmp/cf-raw4.XXXXXX)
RAW6=$(mktemp /tmp/cf-raw6.XXXXXX)
trap 'rm -f "$TMP" "$V4" "$V6" "$RAW4" "$RAW6"' EXIT

# busybox date 对 -Iseconds 支持不一致，用 POSIX 格式串，失败也不致命。
generated_at() {
  date -u +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || echo unknown
}

write_include() {
  generated_at_value=$1
  {
    echo "# Cloudflare IP ranges — auto-generated at ${generated_at_value}"
    echo "# Cloudflare IPv4"
    while IFS= read -r ip; do
      [ -n "$ip" ] && echo "set_real_ip_from $ip;"
    done < "$V4"
    echo "# Cloudflare IPv6"
    while IFS= read -r ip; do
      [ -n "$ip" ] && echo "set_real_ip_from $ip;"
    done < "$V6"
    echo "real_ip_header CF-Connecting-IP;"
  } > "$TMP" || return 1

  if ! grep -q '^set_real_ip_from ' "$TMP"; then
    echo "generated Cloudflare include has no IP ranges" >&2
    return 1
  fi
  mv "$TMP" "$OUT" || return 1
}

# 只保留合法 IPv4 CIDR 行：先限字符集，再用 awk 校验每段八位组与前缀范围，
# 其余内容（HTML 错误页、注入文本、空行）一律丢弃，绝不进入 nginx 配置。
filter_v4() {
  grep -E '^[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}/[0-9]{1,2}$' "$1" \
    | awk -F'[/.]' 'NF == 5 && $1 <= 255 && $2 <= 255 && $3 <= 255 && $4 <= 255 && $5 <= 32' > "$2" || true
}

filter_v6() {
  grep -E '^[0-9a-fA-F:]+/[0-9]{1,3}$' "$1" \
    | awk -F'/' 'NF == 2 && $2 <= 128' > "$2" || true
}

write_fallback_ranges() {
  cat > "$V4" <<'EOF'
173.245.48.0/20
103.21.244.0/22
103.22.200.0/22
103.31.4.0/22
141.101.64.0/18
108.162.192.0/18
190.93.240.0/20
188.114.96.0/20
197.234.240.0/22
198.41.128.0/17
162.158.0.0/15
104.16.0.0/13
104.24.0.0/14
172.64.0.0/13
131.0.72.0/22
EOF
  cat > "$V6" <<'EOF'
2400:cb00::/32
2606:4700::/32
2803:f800::/32
2405:b500::/32
2405:8100::/32
2a06:98c0::/29
2c0f:f248::/32
EOF
}

fetched=no
if curl -fsSL --proto '=https' --proto-redir '=https' --max-time 20 --connect-timeout 10 \
     https://www.cloudflare.com/ips-v4 -o "$RAW4" &&
   curl -fsSL --proto '=https' --proto-redir '=https' --max-time 20 --connect-timeout 10 \
     https://www.cloudflare.com/ips-v6 -o "$RAW6"; then
  filter_v4 "$RAW4" "$V4"
  filter_v6 "$RAW6" "$V6"
  if [ -s "$V4" ] && [ -s "$V6" ] && write_include "$(generated_at)"; then
    exit 0
  fi
  echo "fetched Cloudflare ranges unusable after validation; falling back" >&2
else
  echo "failed to fetch Cloudflare IP ranges" >&2
fi

# 有可用旧 include 则保留（nginx 用缓存配置启动）。
if [ -s "$OUT" ] && grep -q '^set_real_ip_from ' "$OUT"; then
  echo "keeping existing Cloudflare include" >&2
  exit 0
fi

echo "writing built-in fallback ranges" >&2
write_fallback_ranges
write_include fallback || { echo "error: cannot write fallback include $OUT" >&2; exit 1; }
exit 0
