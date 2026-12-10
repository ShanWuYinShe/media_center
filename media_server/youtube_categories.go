package main

import (
	"context"
	"errors"
	"log"
	"net/http"
	"strings"
	"time"
)

// youtubeCategory 是 YouTube 实时源的内置分类:YouTube 内容不落 catalog,
// 分类由服务端把稳定的搜索词映射成实时 ytsearch,App 仍按统一目录接口消费。
type youtubeCategory struct {
	ID          string
	Title       string
	Description string
	Query       string
}

var defaultYouTubeCategories = []youtubeCategory{
	{ID: "youtube-music", Title: "音乐", Description: "音乐、现场与歌单", Query: "音乐 现场 歌单"},
	{ID: "youtube-tech", Title: "科技", Description: "数码评测与科技资讯", Query: "科技 数码 评测"},
	{ID: "youtube-gaming", Title: "游戏", Description: "游戏实况与赛事", Query: "游戏 实况 解说"},
	{ID: "youtube-documentary", Title: "纪录片", Description: "纪录片与人文历史", Query: "纪录片 人文 历史"},
	{ID: "youtube-movies", Title: "电影", Description: "电影剪辑与完整片段", Query: "电影 完整版 片段"},
	{ID: "youtube-learning", Title: "学习", Description: "课程、讲座与知识", Query: "学习 课程 讲座"},
}

func youtubeCategoryByID(id string) (youtubeCategory, bool) {
	for _, category := range defaultYouTubeCategories {
		if category.ID == id {
			return category, true
		}
	}
	return youtubeCategory{}, false
}

func (s *mediaServer) youtubeRealtimeEnabled() bool {
	return s.yt != nil && strings.TrimSpace(s.yt.vodExtractorURL) != ""
}

// youtubeCategoryTimeout 是 YouTube 分类端点的服务端预算,必须短于两端 App
// 目录客户端的 15s 读超时:冷缓存时 ytsearch 可能数十秒,若服务端慢到 35s
// 才返回,客户端会先报「网络错误」,而 extractor 进程仍在跑并占槽。
// 做成变量便于测试缩短。
var youtubeCategoryTimeout = 12 * time.Second

func publicYouTubeCategories() []PublicCategory {
	items := make([]PublicCategory, 0, len(defaultYouTubeCategories))
	for _, category := range defaultYouTubeCategories {
		items = append(items, PublicCategory{
			ID:          category.ID,
			Title:       category.Title,
			Description: category.Description,
		})
	}
	return items
}

// handleYouTubeCategoryVideos 把 YouTube 分类映射为一次实时 ytsearch。
// 与 /providers/youtube/search 共用鉴权与限流:分类浏览同样是 yt-dlp 上游调用。
func (s *mediaServer) handleYouTubeCategoryVideos(w http.ResponseWriter, r *http.Request, categoryID string) {
	category, ok := youtubeCategoryByID(categoryID)
	if !ok {
		s.writeError(w, &apiError{Status: http.StatusNotFound, Code: "NOT_FOUND", Message: "未找到分类。"})
		return
	}
	if !s.requireAppToken(w, r) {
		return
	}
	if !s.youtubeRealtimeEnabled() {
		s.writeError(w, &apiError{Status: http.StatusServiceUnavailable, Code: "NOT_CONFIGURED", Message: "服务端未启用视频解析服务,搜索不可用。"})
		return
	}
	page, pageSize, pageErr := paginationFromRequest(r)
	if pageErr != nil {
		s.writeError(w, pageErr)
		return
	}
	public := PublicCategory{ID: category.ID, Title: category.Title, Description: category.Description}
	// ytsearch 是单页实时结果,没有可靠的翻页令牌;第 2 页起返回空页,
	// 让客户端按 total=len(items) 正常终止,而不是重复第一页。
	if page > 1 {
		s.writeJSON(w, http.StatusOK, VideosResponse{
			Category: &public, Page: page, PageSize: pageSize, Total: 0, Items: []VideoSummary{},
		})
		return
	}
	// 同搜索:缓存命中是内存操作,不消耗 per-IP 配额;只有真正打 yt-dlp 的
	// 未命中请求才计数。旧顺序下连点同一个分类也会被"搜索过于频繁"拦住。
	// 两个分支的 pageSize 都回显本次实际返回条数:ytsearch 单页条数由上游决定、
	// 固定不超过请求值,回显请求值会让客户端按不存在的条数算分页。
	if items, ok := s.peekYouTubeCategory(category); ok {
		s.cacheStats.categoryHits.Add(1)
		w.Header().Set("Cache-Control", "public, max-age=60")
		s.writeJSON(w, http.StatusOK, VideosResponse{
			Category: &public,
			Page:     1,
			PageSize: len(items),
			Total:    len(items),
			Items:    items,
		})
		return
	}
	if ok, retryAfter := s.youtubeCircuit().allow(time.Now()); !ok {
		s.writeYouTubeCircuitOpen(w, retryAfter, "UPSTREAM_UNAVAILABLE", "YouTube 服务暂不可用，请稍后重试。")
		return
	}
	searchLimiter := s.youtubeSearchLimiter
	if searchLimiter == nil {
		searchLimiter = defaultYouTubeSearchLimiter
	}
	if !searchLimiter.allow(clientIPFromRequest(r)) {
		s.youtubeCircuit().releaseProbe()
		w.Header().Set("Retry-After", "60")
		s.writeError(w, &apiError{Status: http.StatusTooManyRequests, Code: "RATE_LIMITED", Message: "分类加载过于频繁，请稍后再试。"})
		return
	}
	// 超时即回 503 CONTENT_PREPARING + Retry-After:请求方不必干等到客户端
	// 15s 读超时报网络错误;后台单飞仍会跑完并填充缓存,稍后重试直接命中。
	ctx, cancel := context.WithTimeout(r.Context(), youtubeCategoryTimeout)
	defer cancel()
	items, err := s.cachedYouTubeCategory(ctx, category)
	if err != nil {
		log.Printf("youtube category %s search %q: %v", category.ID, category.Query, err)
		switch {
		case errors.Is(err, context.Canceled) && r.Context().Err() != nil:
			// 请求方自己断开(切分类/退出),不是上游故障:不写响应、不记熔断。
			return
		case isExtractorBusy(err):
			// 繁忙说明 extractor 可达:与搜索/解析路径一致记成功,归还半开探测名额,
			// 否则探测名额会被占满至超时(90s)拖住全站实时通道。
			s.youtubeCircuit().recordSuccess()
			s.writeYouTubeBusy(w)
		case errors.Is(err, context.DeadlineExceeded):
			// 本端点 12s 预算耗尽只是本地等待超时,上游单飞仍在后台续跑:
			// 不记成功也不记失败,仅归还半开探测名额,让下一请求立即重新探测。
			s.youtubeCircuit().releaseProbe()
			w.Header().Set("Retry-After", "5")
			s.writeError(w, &apiError{Status: http.StatusServiceUnavailable, Code: "CONTENT_PREPARING", Message: "内容准备中，请稍后重试。"})
		case classifyYouTubeFailure(err) == youtubeFailureInfra:
			s.youtubeCircuit().recordInfraFailure(youtubeFailureLabel(err), time.Now())
			s.writeYouTubeUnavailable(w, "UPSTREAM_UNAVAILABLE", "YouTube 服务暂不可用，请稍后重试。")
		default:
			// 内容类失败说明 extractor 已完整跑完并给出判定(可达),
			// 与搜索路径一致记成功以关闭半开探测。
			s.youtubeCircuit().recordSuccess()
			s.writeError(w, &apiError{Status: http.StatusBadGateway, Code: "UPSTREAM_ERROR", Message: "YouTube 搜索暂不可用,请稍后再试。"})
		}
		return
	}
	s.youtubeCircuit().recordSuccess()
	w.Header().Set("Cache-Control", "public, max-age=60")
	s.writeJSON(w, http.StatusOK, VideosResponse{
		Category: &public,
		Page:     1,
		PageSize: len(items),
		Total:    len(items),
		Items:    items,
	})
}
