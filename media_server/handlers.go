package main

import (
	"context"
	"crypto/subtle"
	"log"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"
)

// handleProviders 返回 App 可选的视频源:
//   - catalog 中有 approved 视频的 provider;
//   - 配置了 vod_extractor 时追加 youtube——其内容只走实时搜索,永不写 catalog,
//     若只按 catalog 推导,App 将永远无法切换到 youtube 源。
//
// rejectIfCatalogUnavailable 在「配置了 catalog DB 但打开失败」时返回 503:
// 旧实现直接返回 200 空目录,客户端会把它当成功并缓存(OkHttp 磁盘缓存 +
// 首页快照/10 分钟内存缓存),故障恢复后仍可能长时间看到"暂无内容",也不会
// 触发网络恢复重试。503 能明确暴露故障并让客户端重试。
// provider=youtube 且实时通道可用时不拦:bilibili 目录故障不应连带 YouTube 实时分区。
func (s *mediaServer) rejectIfCatalogUnavailable(w http.ResponseWriter, provider string) bool {
	if s.catalogErrorMessage() == nil {
		return false
	}
	if provider == "youtube" && s.youtubeRealtimeEnabled() {
		return false
	}
	w.Header().Set("Cache-Control", "no-store")
	s.writeError(w, &apiError{
		Status:  http.StatusServiceUnavailable,
		Code:    "CATALOG_UNAVAILABLE",
		Message: "目录服务暂不可用，请稍后重试。",
	})
	return true
}

func (s *mediaServer) handleProviders(w http.ResponseWriter, r *http.Request) {
	if s.rejectIfCatalogUnavailable(w, "") {
		return
	}
	// 目录数据变化低频(审核后更新),60s 缓存显著减少 App 启动/回首页的重复拉取;
	// 凭证等敏感接口不在此列。
	w.Header().Set("Cache-Control", "public, max-age=60")
	items, err := s.providersList(r.Context())
	if err != nil {
		s.writeError(w, &apiError{Status: http.StatusInternalServerError, Code: "INTERNAL_ERROR", Message: "服务端内部错误。"})
		log.Printf("list providers: %v", err)
		return
	}
	s.writeJSON(w, http.StatusOK, ProvidersResponse{Items: items})
}

// providersList 计算 App 可选的视频源列表(不写响应),供 /providers 与
// /providers/{provider}/bootstrap 聚合端点共用。
func (s *mediaServer) providersList(ctx context.Context) ([]ProviderInfo, error) {
	items := []ProviderInfo{}
	if s.catalogHandle() != nil {
		providerIDs, err := s.catalogHandle().DistinctProvidersContext(ctx)
		if err != nil {
			return nil, err
		}
		for _, id := range providerIDs {
			items = append(items, ProviderInfo{ID: id, Name: providerDisplayName(id)})
		}
	}
	if s.config.VODExtractorURL != "" && !slices.ContainsFunc(items, func(p ProviderInfo) bool { return p.ID == "youtube" }) {
		items = append(items, ProviderInfo{ID: "youtube", Name: providerDisplayName("youtube")})
	}
	return items, nil
}

// defaultCredentialsLimiter 是进程级默认防线:main() 构造时已显式接线,这里仅作 nil 兜底
// (测试裸构造 mediaServer 或未来漏接线时行为与生产一致,而非 panic)。
var defaultCredentialsLimiter = newIPWindowLimiter(credentialsPerMinuteLimit, time.Minute)

// handleProviderCredentials 返回 admin 配置的 provider 凭证(如 bilibili SESSDATA)。
// App 端拉取后用于请求高分辨率内容。无凭证时返回空数组。
//
// 安全:凭证是共享账号的会话 cookie,泄露即整体轮换。端点要求请求携带与
// MEDIA_SERVER_APP_API_TOKEN 匹配的 X-App-Token(常量时间比较),并叠加 per-IP
// 限流;未配置 token 时一律 401(安全默认,App 端降级为无凭证模式)。
// 鉴权先于限流:401 不消耗配额,避免无 token 请求烧光合法 App 的配额。
func (s *mediaServer) handleProviderCredentials(w http.ResponseWriter, r *http.Request) {
	expected := s.config.AppAPIToken
	if expected == "" || !constantTimeEqual(r.Header.Get("X-App-Token"), expected) {
		s.writeError(w, &apiError{Status: http.StatusUnauthorized, Code: "UNAUTHORIZED", Message: "凭证接口未授权。"})
		return
	}
	credentialsLimiter := s.credentialsLimiter
	if credentialsLimiter == nil {
		credentialsLimiter = defaultCredentialsLimiter
	}
	if !credentialsLimiter.allow(clientIPFromRequest(r)) {
		w.Header().Set("Retry-After", "60")
		s.writeError(w, &apiError{Status: http.StatusTooManyRequests, Code: "RATE_LIMITED", Message: "请求过于频繁,请稍后再试。"})
		return
	}
	creds := s.currentCredentials()
	if creds == nil {
		creds = []ProviderCredential{}
	}
	// 凭证是共享账号会话 cookie,禁止任何缓存留存(含轮换后旧值回放)。
	w.Header().Set("Cache-Control", "no-store")
	s.writeJSON(w, http.StatusOK, map[string]any{"credentials": creds})
}

// constantTimeEqual 常量时间比较两个 token,避免时序侧信道。
func constantTimeEqual(a, b string) bool {
	return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1
}

// handleSearch 在已审核(approved)目录数据中按关键词搜索(标题/简介/作者子串,
// 跨分类去重),不调任何上游。App 的目录搜索直接消费此端点;query 为空时
// 返回空结果。
func (s *mediaServer) handleSearch(w http.ResponseWriter, r *http.Request) {
	query := strings.TrimSpace(r.URL.Query().Get("q"))
	if query == "" {
		s.writeJSON(w, http.StatusOK, SearchResponse{Query: "", Total: 0, Items: []VideoSummary{}})
		return
	}
	if s.rejectIfCatalogUnavailable(w, "") {
		return
	}
	// 搜索经三列 lower() LIKE '%q%' 全表扫描,无界 query 会放大计算量。128 字节
	// (UTF-8 中文约 42 字符)足够覆盖真实关键词;超长一律拒绝,避免被滥用拖垮 SQLite 单连接。
	if len(query) > maxSearchQueryBytes {
		s.writeError(w, &apiError{Status: http.StatusBadRequest, Code: "QUERY_TOO_LONG", Message: "搜索关键词过长。"})
		return
	}
	page, pageSize, err := paginationFromRequest(r)
	if err != nil {
		s.writeError(w, err)
		return
	}
	// 本端点匿名可达且是最重的公开查询:参数校验(廉价 400)之后,先限流、
	// 再过并发闸门,重查询不消耗排队位。
	limiter := s.searchLimiter
	if limiter == nil {
		limiter = defaultSearchLimiter
	}
	if !limiter.allow(clientIPFromRequest(r)) {
		w.Header().Set("Retry-After", "60")
		s.writeError(w, &apiError{Status: http.StatusTooManyRequests, Code: "RATE_LIMITED", Message: "请求过于频繁,请稍后再试。"})
		return
	}
	gate := s.searchGate
	if gate == nil {
		gate = defaultSearchGate
	}
	select {
	case gate <- struct{}{}:
		defer func() { <-gate }()
	default:
		// 满载:SQLite 单连接下排队只会拖垮目录浏览主链路,快速 503 让
		// 恶意并发拿不到连接等待队列。
		s.writeError(w, &apiError{Status: http.StatusServiceUnavailable, Code: "SERVICE_BUSY", Message: "搜索繁忙,请稍后再试。"})
		return
	}
	// 目录数据变化低频,短缓存既省重复扫描又与限流预算互补(结果一致性
	// 延迟 30s 对搜索场景无感;providers 用 60s,搜索更新感知更敏感故减半)。
	// 429/503/400 不带缓存头,只有成功响应可缓存。
	w.Header().Set("Cache-Control", "public, max-age=30")
	if s.catalogHandle() == nil {
		s.writeJSON(w, http.StatusOK, SearchResponse{Query: query, Total: 0, Items: []VideoSummary{}})
		return
	}
	items, total, searchErr := s.catalogHandle().SearchApprovedContext(r.Context(), query, strings.TrimSpace(r.URL.Query().Get("provider")), page, pageSize)
	if searchErr != nil {
		log.Printf("search %q: %v", query, searchErr)
		s.writeError(w, &apiError{Status: http.StatusInternalServerError, Code: "INTERNAL_ERROR", Message: "服务端内部错误。"})
		return
	}
	summaries := make([]VideoSummary, 0, len(items))
	for _, cv := range items {
		summaries = append(summaries, s.summaryFromCatalogVideo(cv))
	}
	s.writeJSON(w, http.StatusOK, SearchResponse{Query: query, Page: page, PageSize: pageSize, Total: int64(total), Items: summaries})
}

// handleProviderRoute 按 /api/providers/{provider}/... 后续路径分发。
func (s *mediaServer) handleProviderRoute(w http.ResponseWriter, r *http.Request) {
	rest := strings.TrimPrefix(r.URL.Path, "/api/providers/")
	parts := strings.Split(strings.TrimSuffix(rest, "/"), "/")
	// parts[0] = {provider}
	if len(parts) < 2 || parts[0] == "" {
		s.writeError(w, &apiError{Status: http.StatusNotFound, Code: "NOT_FOUND", Message: "请求的资源不存在。"})
		return
	}
	provider := parts[0]
	switch {
	case len(parts) == 2 && parts[1] == "bootstrap":
		s.handleProviderBootstrap(w, r, provider)
	case len(parts) == 2 && parts[1] == "categories":
		s.handleProviderCategories(w, r, provider)
	case len(parts) == 4 && parts[1] == "categories" && parts[3] == "videos":
		s.handleProviderCategoryVideos(w, r, provider, parts[2])
	case len(parts) == 4 && parts[1] == "videos" && parts[3] == "collection":
		s.handleVideoCollection(w, r, provider, parts[2])
	// youtube 实时端点:搜索与播放解析(均代理 vod_extractor),见 youtube.go。
	case provider == "youtube" && len(parts) == 2 && parts[1] == "search":
		s.handleYouTubeSearch(w, r)
	// bilibili 全站实时搜索(结果不写 catalog),见 bilibili_search.go。
	case provider == "bilibili" && len(parts) == 2 && parts[1] == "search":
		s.handleBilibiliSearch(w, r)
	// YouTube 缩略图代理(.jpg 后缀让 CF 默认静态缓存生效),见 youtube_thumb.go。
	case provider == "youtube" && len(parts) == 4 && parts[1] == "thumb":
		s.handleYouTubeThumb(w, r, parts[2], parts[3])
	case provider == "youtube" && len(parts) == 2 && parts[1] == "resolve":
		s.handleYouTubeResolve(w, r)
	default:
		s.writeError(w, &apiError{Status: http.StatusNotFound, Code: "NOT_FOUND", Message: "请求的资源不存在。"})
	}
}

// handleVideoCollection 返回某视频所在合集的“已审核剧集”播放队列。
// 未入合集/合集内没有已审核剧集时返回 collection=null + 空 items(200),
// 让 App 静默退化为不连播,而不是把正常视频当成错误。
// maxCollectionQueueItems 是合集播放队列的下发上限(见 handleVideoCollection)。
const maxCollectionQueueItems = 500

func (s *mediaServer) handleVideoCollection(w http.ResponseWriter, r *http.Request, provider, videoID string) {
	if s.rejectIfCatalogUnavailable(w, provider) {
		return
	}
	w.Header().Set("Cache-Control", "public, max-age=60")
	resp := VideoCollectionResponse{CurrentIndex: -1, Items: []VideoSummary{}}
	videoID = strings.TrimSpace(videoID)
	if s.catalogHandle() == nil || videoID == "" {
		s.writeJSON(w, http.StatusOK, resp)
		return
	}
	queue, ok, err := s.catalogHandle().CollectionForVideoContext(r.Context(), provider, videoID)
	if err != nil {
		log.Printf("collection for video provider=%s id=%s: %v", provider, videoID, err)
		s.writeError(w, &apiError{Status: http.StatusInternalServerError, Code: "INTERNAL_ERROR", Message: "服务端内部错误。"})
		return
	}
	if !ok {
		s.writeJSON(w, http.StatusOK, resp)
		return
	}
	resp.Collection = &VideoCollectionInfo{ID: queue.ID, Title: queue.Title, Total: len(queue.Items)}
	// 队列只用于"播完自动下一集",客户端不需要整季完整列表;超大合集(数百集)
	// 全量下发会让响应体随集数线性增长、客户端也可能一次性预取过多。上限 500
	// 集足够覆盖真实剧集,同时给响应体一个硬边界(Total 仍回真实总数)。
	for i, cv := range queue.Items {
		if i >= maxCollectionQueueItems {
			break
		}
		resp.Items = append(resp.Items, s.summaryFromCatalogVideo(cv))
	}
	// 当前视频落在被截断的部分时,下标会指向 Items 之外;置 -1 让客户端按
	// "不在队列"处理(静默不连播),而不是数组越界。
	if queue.CurrentIndex >= len(resp.Items) {
		resp.CurrentIndex = -1
	} else {
		resp.CurrentIndex = queue.CurrentIndex
	}
	s.writeJSON(w, http.StatusOK, resp)
}

// handleProviderCategories 返回某 provider 有 approved 视频的分类列表。
func (s *mediaServer) handleProviderCategories(w http.ResponseWriter, r *http.Request, provider string) {
	if s.rejectIfCatalogUnavailable(w, provider) {
		return
	}
	w.Header().Set("Cache-Control", "public, max-age=60")
	items, err := s.categoriesForProvider(r.Context(), provider)
	if err != nil {
		s.writeError(w, &apiError{Status: http.StatusInternalServerError, Code: "INTERNAL_ERROR", Message: "服务端内部错误。"})
		log.Printf("list categories for provider %s: %v", provider, err)
		return
	}
	s.writeJSON(w, http.StatusOK, CategoriesResponse{Items: items})
}

// categoriesForProvider 计算某 provider 的分类列表(不写响应),供 /categories
// 与 /providers/{provider}/bootstrap 聚合端点共用。
func (s *mediaServer) categoriesForProvider(ctx context.Context, provider string) ([]PublicCategory, error) {
	// YouTube 内容只存在于实时搜索,不在 catalog;分类由服务端内置映射。
	if provider == "youtube" {
		if s.youtubeRealtimeEnabled() {
			return publicYouTubeCategories(), nil
		}
		return []PublicCategory{}, nil
	}
	if s.catalogHandle() == nil {
		return []PublicCategory{}, nil
	}
	categoryIDs, err := s.catalogHandle().CategoriesForProviderContext(ctx, provider)
	if err != nil {
		return nil, err
	}
	// 分类顺序以 contentCategories.json 的编排顺序为准(运营可调),而不是
	// catalog 里的 category_id 字典序——否则首页分类顺序完全由 id 拼写决定。
	present := make(map[string]struct{}, len(categoryIDs))
	for _, id := range categoryIDs {
		present[id] = struct{}{}
	}
	items := make([]PublicCategory, 0, len(categoryIDs))
	added := make(map[string]struct{}, len(categoryIDs))
	for _, cat := range s.categories {
		if _, ok := present[cat.ID]; !ok {
			continue
		}
		items = append(items, PublicCategory{ID: cat.ID, Title: cat.Title, Description: cat.Description})
		added[cat.ID] = struct{}{}
	}
	// 兜底:只出现在 categoriesByID、没进入 categories 切片的分类(调用方
	// 构造不完整/配置源不一致)仍按定义输出;两边都没有的才算未定义分类,
	// 标题带上 id 便于定位配置缺失。
	for _, id := range categoryIDs {
		if _, ok := added[id]; ok {
			continue
		}
		if cat, ok := s.categoriesByID[id]; ok {
			items = append(items, PublicCategory{ID: cat.ID, Title: cat.Title, Description: cat.Description})
			continue
		}
		items = append(items, PublicCategory{ID: id, Title: "未定义分类 " + id})
	}
	return items, nil
}

// handleProviderBootstrap 是首页启动聚合端点:一次返回 providers + 当前
// provider 的分类,替代 App 冷启动串行两次请求(省一个 RTT)。
// 两个子查询任一失败即整体 500——聚合接口返回半份数据会让 App 状态机
// 更难判断,不如让它走原有的错误重试路径。
func (s *mediaServer) handleProviderBootstrap(w http.ResponseWriter, r *http.Request, provider string) {
	if s.rejectIfCatalogUnavailable(w, provider) {
		return
	}
	w.Header().Set("Cache-Control", "public, max-age=60")
	providers, err := s.providersList(r.Context())
	if err != nil {
		s.writeError(w, &apiError{Status: http.StatusInternalServerError, Code: "INTERNAL_ERROR", Message: "服务端内部错误。"})
		log.Printf("bootstrap providers: %v", err)
		return
	}
	categories, err := s.categoriesForProvider(r.Context(), provider)
	if err != nil {
		s.writeError(w, &apiError{Status: http.StatusInternalServerError, Code: "INTERNAL_ERROR", Message: "服务端内部错误。"})
		log.Printf("bootstrap categories for provider %s: %v", provider, err)
		return
	}
	s.writeJSON(w, http.StatusOK, BootstrapResponse{
		Provider:   provider,
		Providers:  providers,
		Categories: categories,
	})
}

// handleProviderCategoryVideos 返回某 provider 某分类下 approved 视频列表(分页)。
func (s *mediaServer) handleProviderCategoryVideos(w http.ResponseWriter, r *http.Request, provider, categoryID string) {
	// YouTube 分类不走 catalog,由实时 ytsearch 提供;鉴权/限流在 handler 内处理。
	if provider == "youtube" {
		s.handleYouTubeCategoryVideos(w, r, categoryID)
		return
	}
	if s.rejectIfCatalogUnavailable(w, provider) {
		return
	}
	w.Header().Set("Cache-Control", "public, max-age=60")
	page, pageSize, err := paginationFromRequest(r)
	if err != nil {
		s.writeError(w, err)
		return
	}
	bounds, err := durationBoundsFromRequest(r)
	if err != nil {
		s.writeError(w, err)
		return
	}
	category, ok := s.categoriesByID[categoryID]
	if !ok {
		s.writeError(w, &apiError{Status: http.StatusNotFound, Code: "NOT_FOUND", Message: "未找到分类。"})
		return
	}
	if s.catalogHandle() == nil {
		s.writeJSON(w, http.StatusOK, VideosResponse{
			Category: &PublicCategory{ID: category.ID, Title: category.Title, Description: category.Description},
			Page:     page, PageSize: pageSize, Total: 0, Items: []VideoSummary{},
		})
		return
	}
	items, total, catErr := s.catalogHandle().ApprovedPageForProviderFilteredContext(r.Context(), provider, categoryID, page, pageSize, bounds)
	if catErr != nil {
		s.writeError(w, &apiError{Status: http.StatusInternalServerError, Code: "INTERNAL_ERROR", Message: "服务端内部错误。"})
		log.Printf("list videos provider=%s category=%s: %v", provider, categoryID, catErr)
		return
	}
	summaries := make([]VideoSummary, 0, len(items))
	for _, cv := range items {
		summaries = append(summaries, s.summaryFromCatalogVideo(cv))
	}
	s.writeJSON(w, http.StatusOK, VideosResponse{
		Category: &PublicCategory{ID: category.ID, Title: category.Title, Description: category.Description},
		Page:     page, PageSize: pageSize, Total: total, Items: summaries,
	})
}

func paginationFromRequest(r *http.Request) (int, int, *apiError) {
	page := 1
	pageSize := 20
	if raw := strings.TrimSpace(r.URL.Query().Get("page")); raw != "" {
		// 严格解析:fmt.Sscanf 会宽容接受 "12abc"/"12.5" 之类的脏输入,
		// 用 strconv.Atoi 保证 "12abc" 直接 400。
		p, err := strconv.Atoi(raw)
		if err != nil || p <= 0 || p > 200 {
			return 0, 0, &apiError{Status: http.StatusBadRequest, Code: "BAD_REQUEST", Message: "page 参数不合法。"}
		}
		page = p
	}
	if raw := strings.TrimSpace(r.URL.Query().Get("pageSize")); raw != "" {
		ps, err := strconv.Atoi(raw)
		if err != nil || ps <= 0 || ps > 40 {
			return 0, 0, &apiError{Status: http.StatusBadRequest, Code: "BAD_REQUEST", Message: "pageSize 参数不合法。"}
		}
		pageSize = ps
	}
	return page, pageSize, nil
}

// durationBoundsFromRequest 解析分类列表的时长筛选参数(秒,含边界)。
// 缺省/0 表示该侧不过滤;两端都提供时必须 min<=max。非法值一律 400,
// 不让脏参数退化成"静默忽略"导致 UI 显示与预期档位不符。
func durationBoundsFromRequest(r *http.Request) (DurationBounds, *apiError) {
	var bounds DurationBounds
	for _, param := range []struct {
		name string
		dst  *int64
	}{
		{"minDurationSeconds", &bounds.MinSec},
		{"maxDurationSeconds", &bounds.MaxSec},
	} {
		raw := strings.TrimSpace(r.URL.Query().Get(param.name))
		if raw == "" {
			continue
		}
		value, err := strconv.ParseInt(raw, 10, 64)
		if err != nil || value < 0 {
			return DurationBounds{}, &apiError{Status: http.StatusBadRequest, Code: "BAD_REQUEST", Message: param.name + " 参数不合法。"}
		}
		*param.dst = value
	}
	if bounds.MinSec > 0 && bounds.MaxSec > 0 && bounds.MinSec > bounds.MaxSec {
		return DurationBounds{}, &apiError{Status: http.StatusBadRequest, Code: "BAD_REQUEST", Message: "时长筛选区间不合法。"}
	}
	return bounds, nil
}
