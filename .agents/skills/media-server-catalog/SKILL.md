---
name: media-server-catalog
description: media_server catalog 分类数据与审核体系。触发：改分类数据模型、候选导入与审核流程、分类浏览与搜索、youtube 实时通道时加载。
---

# media_server catalog 与内容审核

## 分类数据与审核流程

- **分类数据（catalog，system-of-record）**：SQLite，由 `catalog.go` 用纯 Go 的 `modernc.org/sqlite`（无需 cgo）落地维护；分类浏览只读该库的 `approved` 数据（见 `catalog_serve.go` 与 `catalog.go` 的 `SearchApproved`）；没有 `approved` 数据时返回空列表 / 空搜索结果。
- **内容分类**：`media_server/src/contentCategories.json`（仓库内默认样例）；线上由部署侧 `deploy/data/generated/contentCategories.json` 注入（编辑后 `make restart media_server`）。
- **候选不提交仓库**：候选（外部 / AI 收集汇总）是中间状态，不纳入版本管理；最终数据以 catalog.db（system-of-record）为准，可通过 `/internal/catalog/export` 导出（部署侧 `make backup` 一键导出到宿主 `backups/`，见 deploy/README.md「备份与监控」）。导出是**逐条流式写出**的 JSON（`EachMember` 回调 + `json.Encoder`，绕过 `apiTimeoutHandler` 整体缓冲），不要改回「全量切片 → 转换切片 → `json.Marshal`」——64M 容器导出数万条会 OOM。各分类的收集格式与审核标准见 `media_server/CATEGORY_CURATION_GUIDE.md`。
- **审核流程**：外部收集候选 → 导入 pending → 人工 + AI 审核 → 上线 approved。候选经 `/internal/catalog/import` 导入为 `pending`（重复导入只新增，绝不覆盖已有审核决定）；由人工 + AI 模型审核 approve / reject，可选 `pinned` / `rank`（经 `/internal/catalog/*`，也可用 `-catalog-review` 交互命令或任意 SQLite 工具）；客户端的分类浏览与搜索只命中该库 `approved` 清单（顺序 `pinned` > `rank` > `score`）。
- **审核是唯一的质量关口**：聚合视频未经审核普遍标题与内容不符、大量无法播放，相关性、可播放性等筛选一律交给 admin 的人工 + AI 审核。**youtube 实时搜索是这个原则的受控例外**：`/api/providers/youtube/search` 经 vod_extractor 用 yt-dlp ytsearch 实时搜索（无 Data API 配额），只为 App 即时展示/播放，结果不写 catalog、不进分类列表，审核关卡不被绕过。
- **youtube 分类**：`/providers/youtube/categories` 返回服务端内置 6 类（音乐/科技/游戏/纪录片/电影/学习）；`/providers/youtube/categories/{id}/videos` 把分类映射为一次实时 ytsearch（需 `X-App-Token`，与搜索共用 12/min/IP，仅第 1 页）。不新增 catalog 数据、不绕过审核。
- **只存原始数据**：catalog 只存上游原始字段（缩略图为原始地址）。

## 数据库与环境变量

- **数据库文件不提交仓库**：catalog 库写到 `MEDIA_SERVER_CATALOG_DB`（默认 `data/catalog.db`，含 `-wal`/`-shm` 旁文件，已 gitignore）；线上由部署侧 compose 的 `media_data` 卷持久化（`MEDIA_SERVER_CATALOG_DB=/app/data/catalog.db`，见 `deploy/docker-compose.yml`）。
- `MEDIA_SERVER_CATALOG_DB` 置空则关闭 catalog，分类浏览与搜索返回空。

## 浏览查询口径

- 分类顺序：`/providers/{p}/categories` 按 `contentCategories.json` 的编排顺序输出（运营可调），catalog 中未定义的分类排在末尾并标"未定义分类 <id>"。
- 分P过滤：`_p<数字>` 后缀只在 `provider='bilibili'` 时视为分P并隐藏/合并；其他 provider（如 YouTube 合法 ID `abcdefgh_p1`）原样可见。
- 时长筛选：分类视频端点支持 `minDurationSeconds` / `maxDurationSeconds`（秒，含边界），计数与列表共用同一 WHERE；非法值 400。启用筛选时 `duration_sec` 为空的视频被排除。
- 索引（`catalog.go` `ensureSchema` 现查 `CREATE INDEX IF NOT EXISTS`）：`category_members` 上 5 个——`(category_id,status)`、`(provider,category_id,status)`、`(provider,status)`、`(provider,native_id,status)`（分P聚合/查找）、`(status,provider,category_id,native_id)`（覆盖 `DISTINCT provider` / `DISTINCT category_id` 元数据查询，免回表）。
- **连接池与事务**：`SetMaxOpenConns(max(4, NumCPU))` + `SetMaxIdleConns(4)`，DSN 带 `_txlock=immediate`。modernc.org/sqlite 每个 `sql.DB` 连接是独立 SQLite 句柄、无驱动级全局串行，WAL 原生支持多读单写；**不要改回 `SetMaxOpenConns(1)`**（会把全部公开读串行化）。`_txlock=immediate` 让写事务开始即取写锁，避免 DEFERRED 先读后写在 WAL 下报 `SQLITE_BUSY_SNAPSHOT`（`busy_timeout` 对其不生效）；该参数由 modernc `sqlite.go` 的 `openV2` 查询参数处理支持（`grep -n _txlock $(go list -m -f '{{.Dir}}' modernc.org/sqlite)/sqlite.go`）。
- **CLI 子命令取目录走 `catalogHandle()`**：生产路径只写原子槽 `catalogPtr`（`setCatalogReady`），`server.catalog` 字段仅测试直接构造时赋值——`-catalog-review`/`-catalog-consolidate` 若读 `server.catalog` 必定 nil。后台重开循环在入口拷贝退避序列，不读包级变量。

## 可播放性巡检（上架后）

审核关卡只保证**上架时**可播放（CATEGORY_CURATION_GUIDE「可播放性」）；B 站视频上架后被 UP 主删除/隐藏时，catalog 里的 approved 数据不会自动失效，App 点开就表现为"加载失败"（`view 失败(-404)` / `62002 稿件不可见`）。

- **巡检脚本**：`scripts/check-bilibili-catalog.py`（在可访问 B 站的开发机跑；服务器 IP 会被 B 站风控）。
  - `--category movies` 限定分类、`--limit N` 每分类随机抽样（`--seed` 复现）、`--output` 落 JSON 报告；默认只报告不下架。
  - 失效判定口径：`-404`（视频不存在）= gone；`62002/62012`（稿件不可见/审核中）= invisible；`-352/-412/-403/429` 是风控，不算条目失效（脚本会暂停 30s，连续 3 次中止，避免误下架）。
  - 分P条目（`bvid_pN`）按主 bvid 校验；报告里保留原始 videoId 供下架。
  - 所有请求统一带 UA：Cloudflare 对无 UA 的 urllib 请求直接 403（公开分类接口也会），改脚本时不要去掉 `request_headers`。
- **下架**：用 `/internal/catalog/review` 软 reject（`status=rejected`，可人工重新 approve），**不要硬删**（`/internal/catalog/delete` 只用于确需彻底移除的成员）。
  - `/internal/*` 不对公网暴露（nginx 直接 404）：`--apply` 只能在能直达 media_server 的地方执行（服务器上 `docker compose exec -T media_server wget` 或本机 SSH 隧道到容器 8787）。
  - 操作前先备份（部署侧 `make backup`，见 deploy/README.md）。
- 频率：发版前走查伴随跑一次；用户反馈"某类视频打不开"时先跑它定位是数据问题还是解析链路问题。

## 探针与错误口径

- `/health`（容器内）回 `catalogError` 原文（可能含 DB 路径）；公网可达的 `/healthz` 与 `/api/health` 只回 `catalog: "error"`，不带原因。`/healthz` 的 `appUpdate` 块按清单 mtime/size 缓存，不每次读文件。
- 限流「缓存命中不扣配额」对所有带缓存的端点一致（youtube search/category/resolve、缩略图 LRU、B 站搜索快照）；429 统一带 `Retry-After: 60`。
- 错误体统一 `{"error":{"code","message"}}` 包络（缩略图/流中转也走 `writeErrorEnvelope`）。

## YouTube 解析（App 播放链路）

- 1080P+ 常见形态是"纯视频 DASH 轨 + 纯音频轨"：`/providers/youtube/resolve` 的 option 会带 `audioUrl`/`audioMimeType`，App 端 `PlaybackMediaSourceFactory` 读 MediaItem extras 后用 `MergingMediaSource` 合流（MediaController 不能直接传 MediaSource）。
- 每档高度只留一条候选：H.264 > VP9 > AV1，其次帧率，再优先合一 progressive/HLS，最后码率；没有音轨的纯视频格式直接丢弃（不能返回无声视频）。
- resolve 结果进程内缓存（成功 15min / 失败 5min），同 videoID 在途请求用单飞合并；负缓存判定必须用 failure 标志，不能看 reason 是否为空。
- 流中转 token 表按 **upstream URL 去重 + 真 LRU**：同一直链重复 resolve（含缓存命中）复用同一 token，`lookup` 命中提到头部；不要退回「每次 resolve 都 `rand.Read` 新 token」的 FIFO——512 上限约 32 个视频后会把正在播放的 token 淘汰成 404。
- 缓存预热器（`youtube_snapshot_cache.go`）必须先过熔断器 `allow`，不允许就跳过本轮；熔断 half-open 只放行 1 个在途探测。

## 合集与自动连播

- 合集表：`collections` + `collection_members`（provider/collection_id/native_id/position），只存分组关系，不新增视频、不改审核状态。
- 写入：`POST /internal/catalog/collections` 全量替换某 provider 的合集快照（内部令牌）；公开接口 `GET /providers/{p}/videos/{id}/collection` 只返回其中 `approved` 剧集，按合集列表顺序，`currentIndex=-1` 表示当前视频不在队列。
- 采集：`scripts/sync-bilibili-collections.py` 从 B 站 `view.ugc_season` 提取有序剧集；服务器 IP 被 B 站风控，脚本在可访问 B 站的开发机运行，经 SSH 隧道写内部接口。发现一个合集后会跳过其剧集，减少请求；`--dry-run/--output/--limit` 便于调试。
- 删除/替换：合集写入是事务内全量替换；`DeleteMember` 删除孤儿视频时同步清理 collection_members。
