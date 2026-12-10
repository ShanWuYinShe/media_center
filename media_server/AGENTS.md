# Media Center Media Server

 本目录（`media_server/`）是 `media_center` 仓库的普通子目录，非独立仓库；部署编排在本仓库 `deploy/` 内自洽（`media.chaoset.com`）。与 workwork 的部署关系见根 [AGENTS.md](../AGENTS.md)。

`media_center` 的合规公开视频聚合后端：Go HTTP 服务，以目录服务为主（catalog SQLite 为 system of record）；`youtube` provider 的搜索/解析走受控实时通道（见 `youtube.go`）。

API 契约见 `API.md`。

## 构建 & 测试

本地提交前只跑秒级检查（与根 `AGENTS.md` 的「CI 门禁与本地验证分工」一致）：

```bash
go build ./...        # 编译
go vet ./...          # 静态检查
gofmt -l .            # 格式检查（列出不合规文件）
```

全量单测由 CI 执行（`go test -race -count=1 ./...`，见 `.github/workflows/ci.yml`），本地不跑。

HTTP 服务监听 `PORT`（容器内默认 8787）。

## catalog 与内容审核（详见 skill media-server-catalog）

分类数据模型、导入与审核流程、youtube 实时搜索受控例外见 skill media-server-catalog。

## 架构

- `main.go`：启动、服务装配、路由与 JSON 响应包络
- `youtube.go`：youtube provider 实时通道（客户端/搜索/解析 handler）；`youtube_formats.go`：格式选择；`youtube_cache.go`：resolve 内存缓存与单飞；`resolve_disk_cache.go`：resolve 成功结果持久缓存（独立 SQLite，跨重启/发布存活）
- `handlers.go`：目录/凭证/搜索/合集等公开 handler，以及分页/时长参数解析
- `catalog.go`：SQLite 核心（schema/连接/视频元数据/导入），纯 modernc.org/sqlite 无 cgo；`catalog_reopen.go`：目录原子状态与启动失败后的后台退避重开
- `catalog_browse.go`：目录浏览与搜索查询；`catalog_review.go`：审校/计数/删除；`catalog_collections.go`：合集；`catalog_consolidate.go`：分P合并
- `catalog_serve.go`：CatalogVideo → VideoSummary 转换
- `config.go`：环境变量配置加载
- `internal_api.go`：`/internal/*` 管理接口（import/overview/items/review/delete/export）；`internal_collections.go`：合集批量写入
- `review.go`：交互式审校命令（`-catalog-review`）
- `app_update.go`：Android TV App 更新发布检查与 APK 下载
- `types.go`：类型定义（VideoSummary、ProviderInfo、PublicCategory 等）
- `preferred_ips.go`：Cloudflare 优选 IP 候选池（后台拉公共源 + 种子兜底，`GET /api/preferred-ips` 下发；测速由客户端做）
- `bilibili_search.go`：B 站**全站**实时搜索（WBI 签名代理官方接口，`GET /api/providers/bilibili/search`；结果不写 catalog，要求 X-App-Token；失败计数经 `/health` 的 `bilibiliSearch` 块暴露，用于发现 B 站风控升级/接口改版）
- `youtube_thumb.go`：YouTube 缩略图代理（国内直连 i.ytimg.com 不可达；`GET /api/providers/youtube/thumb/{id}/{quality}.jpg`，搜索结果封面 URL 自动改写，公开无鉴权 + LRU 缓存）
- `youtube_stream.go`：YouTube 播放流中转（国内直连 googlevideo.com 不可达；resolve 时直链登记随机 token 并改写播放地址，`GET /api/providers/youtube/stream/{token}` 透传字节；绕过 API 超时包裹，token TTL 6h）

## 路由

对外规范前缀是 `/api/v1`（独立站约定，`main.go` 入口把 `/api/v1/x` 归一为 `/api/x`）；
下表按内部路由书写，旧 `/api/*` 为过渡期废弃别名，行为与 `/api/v1/*` 完全一致（过渡期兼容，目标收敛为 404，见用户级 `web-service-conventions`「前缀收敛」；新接口不再新增旧前缀）。

| 方法 | 路径 | 功能 |
|------|------|------|
| GET | `/health` | 健康检查(容器 healthcheck 与内网探活用;响应含 `cache` 命中/上游耗时计数;catalog 故障原因 `catalogError` 仅限回环来源回显,其余来源只给状态) |
| GET | `/healthz` | 存活探针(独立站约定,无鉴权,nginx /healthz 直达) |
| GET | `/api/health` | 健康检查公网兼容别名(`main.go` 直接路由到同一 handler,不依赖 nginx rewrite;排障可直接 curl) |
| GET | `/api/providers` | 有哪些视频源 |
| GET | `/api/providers/{provider}/bootstrap` | 首页启动聚合(providers + 该源分类，一次 RTT) |
| GET | `/api/providers/{provider}/categories` | 某源的分类 |
| GET | `/api/providers/{provider}/categories/{catId}/videos` | 某分类视频列表(分页；可选 `minDurationSeconds`/`maxDurationSeconds` 时长筛选)；youtube 分类映射为实时 ytsearch，需 `X-App-Token`、仅第 1 页 |
| GET | `/api/providers/{provider}/videos/{id}/collection` | 某视频所在合集的已审核剧集队列(自动连播用) |
| GET | `/api/search?q=&provider=` | approved 目录关键词搜索(分页,限流 30/min/IP,并发满载 503) |
| GET | `/api/providers/credentials` | Provider 凭证下发(需 X-App-Token,限流 30/min/IP) |
| GET | `/api/providers/bilibili/search?q=&page=` | B 站全站实时搜索(需 X-App-Token,限流 20/min/IP;结果不写 catalog) |
| GET | `/api/providers/youtube/search?q=` | YouTube 实时搜索(需 X-App-Token,限流 12/min/IP) |
| GET | `/api/providers/youtube/resolve?id=` | YouTube 播放解析(需 X-App-Token,限流 20/min/IP) |
| GET | `/api/providers/youtube/thumb/{id}/{quality}.jpg` | YouTube 缩略图代理(公开无鉴权,限流 150/min/IP;hq/sd/maxres 缺失自动回退;LRU + 长缓存) |
| GET | `/api/providers/youtube/stream/{token}` | YouTube 播放流中转(公开但 token 不可猜测,由 resolve 改写下发;绕过 API 超时;Range 透传) |
| GET | `/api/preferred-ips` | Cloudflare 优选 IP 候选池(公开、无鉴权;客户端自测速排序,见 `preferred_ips.go`) |
| GET | `/api/app/update?versionCode=N&variant=` | App 更新检查(variant: normal/legacy) |
| GET | `/api/app/download?variant=` | App APK 下载 |
| POST | `/api/crash/report` | App 崩溃上报(限流 10/min/IP) |
| POST | `/internal/catalog/*` | 管理接口(需 X-Internal-Token;独立站部署不对公网暴露,经宿主机调用;`/internal/catalog/collections` 写入合集快照) |
