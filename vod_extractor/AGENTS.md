# Media Center VOD Extractor

 本目录（`vod_extractor/`）是 `media_center` 仓库的普通子目录，非独立仓库；部署编排在本仓库 `deploy/` 内自洽。与 workwork 的部署关系见根 [AGENTS.md](../AGENTS.md)。

内部点播解析服务：Python stdlib HTTP server + yt-dlp。设计上在 Docker `backend` 网络中供 `media_server` 内网调用（不暴露公网端口；nginx 不接该网络，不得直达本服务）。

`media_server` 的 youtube 实时通道调用本服务：`POST /search`（yt-dlp `ytsearch` 实时搜索，无 Data API 配额）与 `POST /extract`（播放直链解析）；`GET /health` 供 compose 健康检查。调用方经 `MEDIA_SERVER_VOD_EXTRACTOR_URL` 寻址（compose 内 `http://vod_extractor:8790`）。

## 部署硬前提（服务器）

YouTube 对数据中心 IP 的**播放解析**触发 "Sign in to confirm you're not a bot"。两个端点的实际影响不同（复核：分别调用 `POST /search` 与 `POST /extract`）：

- **解析（`POST /extract`）**：必须放置 YouTube cookies（Netscape 格式）到 `deploy/data/vod/youtube-cookies.txt`（容器只读挂载为 `/config/youtube-cookies.txt`），否则一律 502 `bot_check`。
- **解析依赖链**：除 cookies 外还需要 ① Deno + `yt-dlp-ejs` 求解签名/n challenge（镜像已内置）；② `bgutil-ytdlp-pot-provider` + 独立 `bgutil_pot` 容器提供 PO Token（compose 已内置，`VOD_EXTRACTOR_EXTRACTOR_ARGS` 必须含 `youtubepot-bgutilhttp:base_url=http://bgutil_pot:4416`；该变量按 `;` 拆分为多个独立 `--extractor-args`，各命名空间互不影响，缺这段会退回 127.0.0.1、格式列表只剩 360P）；③ 768M 内存（256M 会被 Deno 求解 OOM kill）。三者缺一都会出现“无格式/ page needs to be reloaded”。cookies 只读挂载，extractor 每次执行复制到容器内可写临时文件供 yt-dlp 回写。
- **搜索（`POST /search`）**：走 yt-dlp 的 `ytsearch` flat 列表页，**不触发该风控**，无 cookies 时仍可用（复核：无 cookies 时 `POST /search` 返回 200；`GET /health` 的 `failures.counts` 中 `bot_check` 不增长）。注意这只代表搜索可用，不代表解析可用。

排查 bot_check 的实测口径：

- **先分清是「单个视频被墙」还是「会话/出口被墙」**：同一 cookies 在同一时间窗内，个别视频（如 dQw4w9WgXcQ）可解析、其余多个视频 2–4s 内即 bot_check，属视频维度 + 会话级风控叠加，**不是 cookies 文件损坏**。用 3–5 个不同视频交叉验证再下结论。
- **会话被墙时的恢复路径（无需手工导出）**：在任一已登录 YouTube 的机器上，用 yt-dlp 直接从浏览器 cookie 库导出——`yt-dlp --cookies-from-browser firefox --cookies /tmp/yt-cookies.txt --skip-download <任意视频>`（Firefox/Safari 的 cookie 库不加密，可直接读取；Chrome 在 macOS 上需要钥匙串授权，会弹系统对话框）。导出后核对关键字段存在（`grep -c 'LOGIN_INFO\|SAPISID'`，只看计数不打印值），`scp` 上传到服务器，用 `sudo install -o <原属主> -g <原组> -m 640 /tmp/yt-cookies.txt data/vod/youtube-cookies.txt` 覆盖（先 `cp -p` 备份）；容器只读挂载、每次请求复制，**无需重启**。验收：`/health` 的 `age_seconds` 归零 + 用 3 个此前 bot_check 的视频交叉调 `/extract` 全部返回 options。注：浏览器导出的 jar 含多域（约 40KB），yt-dlp 回写时会裁剪到 YouTube 域，属正常。
- **恢复旧 cookies 备份无法恢复解析**：实测同一出口 IP 下，当前文件与完整备份在 5 视频 × 7 配置矩阵中逐格结果一致；会话被墙时备份同样被墙。只有**浏览器重新导出全新 cookies**（必须含 `LOGIN_INFO`/SAPISID 类字段，仅 `make cookies-refresh` 回写会话 token 不改变登录态）才有机会恢复。
- **不要用显式单 `player_client` 救急**：实测 `youtube:player_client=web/tv/mweb/web_safari` 均为 0/5 成功，而默认客户端集为 1/5——显式单客户端会砍掉多客户端兜底，比现状更差。
- **`--extractor-args` 单 flag 只承载一个命名空间**（已修为按 `;` 拆分成多个 flag）：把 `youtubepot-bgutilhttp:...;youtube:player_client=...` 写在一个 flag 里时，第二段会被嵌进第一个 extractor 的字典而**静默失效**；排查时先确认配置真的生效（容器内解析 args 或看 `_configuration_arg('player_client', ie_key='youtube')`）。
- **yt-dlp 版本影响格式完整性但不改变 bot_check 成功率**：2026.10.26 的 ejs 0.8.0 在 Deno 2.7.4 上 JS 求解失败会丢格式（如 muxed 360P），升级到 2026.12.06（ejs 0.9.0）后求解零警告；bot_check 仍由会话/IP 决定。

复核命令（在部署服务器上，令牌与 cookies 均不落日志）：

```bash
# 解析健康与失败分类（看 failures_window，不看累计值）
docker exec media_center-vod_extractor-1 sh -c 'wget -qO- http://127.0.0.1:$PORT/health'

# 真实解析（容器内引用令牌，不打印）
docker exec media_center-media_server-1 sh -c \
  'wget -qO- --timeout=90 --header "X-App-Token: $MEDIA_SERVER_APP_API_TOKEN" \
   "http://127.0.0.1:8787/api/v1/providers/youtube/resolve?id=<videoId>"'

# 交叉验证用视频：至少 3 个不同 ID，避免把“单个视频被墙”误判成会话失效
```

cookies 会话可服务器侧自续期，无需浏览器：`cd deploy && make cookies-refresh`（用现有 cookies 以同款 extractor-args 完成一次真实解析，yt-dlp 把 YouTube 回发的新 token 写回 cookie 文件，原子替换并保留原属主/权限；仅当刷新解析本身报 `bot_check`——会话彻底失效——才需浏览器重新导出）。`GET /health` 返回 `cookies` 字段（present/readable/age_seconds）供外部监控告警，`failures.counts` 按分类累计（cookies 缺失时 `bot_check` 会持续增长，分类匹配已兼容 yt-dlp 输出的 Unicode 撇号 U+2019）；另有近 5 分钟窗口 `failures_window`、实时并发 `active`(in_flight/waiting) 与成功信号 `successes`(total/last_at) —— 告警应看窗口值（累计总量无法区分"仍在失败"与"已恢复"）。

## 约束

- 不暴露公网端口。
- 运行 yt-dlp 时必须使用参数数组，不使用 shell。
- 只接受 HTTP/HTTPS URL。
- 响应体和请求体都需要限制大小，避免解析器输出失控。