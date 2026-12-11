package main

import (
	"crypto/rand"
	"encoding/hex"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

// youtube_stream.go — YouTube 播放流中转。
//
// **为什么需要**:国内不仅 i.ytimg.com(封面)不可达，googlevideo.com(播放流)
// 同样不可达(DNS 被污染 + TLS 失败)。resolve 成功返回的 googlevideo 直链
// 在电视上无法直接拉流,播放仍会失败。
//
// **方案**:resolve 时把每个直链注册进内存映射(随机 token → googlevideo URL,
// TTL 6h 与直链时效一致),PlaybackOption.URL/AudioURL 改写为本服务的
// /api/providers/youtube/stream/{token};播放器拉流时由服务端代取并透传
// 字节。关键点:googlevideo 直链与签发时 IP 绑定——resolve 和取流都发生在
// 服务端(同一出口 IP),所以代取始终有效;客户端从头到尾不接触 googlevideo。
//
// **缓存一致性**:改写只发生在响应 App 的最后一刻(resolve 内存/磁盘缓存
// 里存的仍是原始直链),磁盘缓存跨重启后仍可用;重启后旧 token 失效,
// App 重新 resolve 即拿到新 token(客户端本来也要在直链过期后重新解析)。
// 同一直链重复 resolve 命中同一 token(按 upstream 去重),不会把正在播放的
// 条目挤出容量;lookup 命中会提到 LRU 头部,真正按最近使用淘汰。
//
// **超时与流式**:该路径绕过 apiTimeoutHandler(75s 会砍断长视频),
// 与 /api/app/download 同一豁免机制;上游按请求 ctx 流式转发,客户端
// 断开即取消,不做整体超时。http.Client 不设 Timeout(它会覆盖整个响应体),
// 连接/首包超时交给 Transport。
//
// **鉴权**:token 为 16 字节随机数(32 hex,不可猜测),且只能映射到某个
// 已通过 X-App-Token resolve 出来的直链——拿到 token 等价于已经拿到过
// resolve 结果,故端点本身不再验 token(播放器数据源不附带令牌)。
const (
	// 直链有效期 YouTube 约 6 小时;token 与之同寿命。
	youtubeStreamTokenTTL = 6 * time.Hour
	// token 映射容量上限:LRU 淘汰,防止无界增长。每条 ~2KB(URL),
	// 512 条 ~1MB,远在容器内存预算内。
	youtubeStreamMaxEntries = 512
	// 连接与首响应头的超时:字节流转发不受它约束(否则长视频会被砍断)。
	youtubeStreamDialTimeout = 30 * time.Second
	// 空闲连接回收:拉流是长连接,但不能让空闲连接无限期占用 fd。
	youtubeStreamIdleConnTimeout = 90 * time.Second
	youtubeStreamMaxIdleConns    = 16
	// 每 IP 同时进行的拉流上限。流是长连接(实测单请求可占 60~600s):正常播放
	// 占视频+音轨两路,切清晰度/续播时旧连接要过几秒才真正断开,叠加预取/重试
	// 很容易瞬时有 4~6 路并存——上限 4 会在切档时误伤(实测 legacy 切档被 429
	// 打断四次)。取 8:足够覆盖单机峰值,同时仍把 token 泄漏时的单 IP 带宽代理
	// 并发压住(端点本身仍保持不验 App-Token)。
	youtubeStreamMaxPerIP = 8
)

// streamEntry 是一条 token → googlevideo 直链映射。
type streamEntry struct {
	upstream  string
	expiresAt time.Time
	addedAt   time.Time
}

// youtubeStreamProxy 管理直链映射并执行流式转发。
type youtubeStreamProxy struct {
	client *http.Client

	mu         sync.Mutex
	entries    map[string]streamEntry
	order      []string          // LRU 顺序,头部最近使用、尾部最久未用
	byUpstream map[string]string // upstream URL → token,同一直链重复 resolve 复用同一 token

	// ipMu 保护每 IP 在途拉流计数(归零即删除条目,表体积随活跃 IP 有界)。
	ipMu     sync.Mutex
	ipActive map[string]int
}

func newYouTubeStreamProxy() *youtubeStreamProxy {
	return &youtubeStreamProxy{
		client: &http.Client{
			// 对外拉流跟随重定向时只许 https 公网目标(见 upstream_redirect.go)。
			CheckRedirect: publicRedirectPolicy,
			Transport: &http.Transport{
				DialContext: (&net.Dialer{Timeout: youtubeStreamDialTimeout}).DialContext,
				// 首响应头超时:连接建立但上游不吐头的兜底。
				ResponseHeaderTimeout: youtubeStreamDialTimeout,
				TLSHandshakeTimeout:   youtubeStreamDialTimeout,
				IdleConnTimeout:       youtubeStreamIdleConnTimeout,
				MaxIdleConns:          youtubeStreamMaxIdleConns,
				MaxIdleConnsPerHost:   4,
			},
		},
		entries:    make(map[string]streamEntry),
		byUpstream: make(map[string]string),
		ipActive:   make(map[string]int),
	}
}

// acquireIP 登记一路在途拉流;该 IP 已达上限时返回 false。
func (p *youtubeStreamProxy) acquireIP(ip string) bool {
	p.ipMu.Lock()
	defer p.ipMu.Unlock()
	if p.ipActive == nil {
		p.ipActive = make(map[string]int)
	}
	if p.ipActive[ip] >= youtubeStreamMaxPerIP {
		return false
	}
	p.ipActive[ip]++
	return true
}

// releaseIP 注销一路在途拉流;计数归零时删条目,保持表体积有界。
func (p *youtubeStreamProxy) releaseIP(ip string) {
	p.ipMu.Lock()
	defer p.ipMu.Unlock()
	if n := p.ipActive[ip]; n <= 1 {
		delete(p.ipActive, ip)
	} else {
		p.ipActive[ip] = n - 1
	}
}

// register 登记一条直链并返回代理 token(upstream 为空时返回空串)。
// 同一 upstream 再次登记时复用既有 token 并续期(不新增条目),避免每次 resolve
// 缓存命中都为一组相同选项生成新 token、把正在播放的条目挤出容量。
func (p *youtubeStreamProxy) register(upstream string) string {
	if upstream == "" {
		return ""
	}
	now := time.Now()
	p.mu.Lock()
	defer p.mu.Unlock()
	if token, ok := p.byUpstream[upstream]; ok {
		if e, ok := p.entries[token]; ok && now.Before(e.expiresAt) {
			e.expiresAt = now.Add(youtubeStreamTokenTTL)
			p.entries[token] = e
			p.touchLocked(token)
			return token
		}
		// 反查表里的 token 已过期/被淘汰:当作未登记,下面重新生成。
		p.removeLocked(token)
		delete(p.byUpstream, upstream)
	}
	raw := make([]byte, 16)
	if _, err := rand.Read(raw); err != nil {
		// crypto/rand 失败极罕见;降级为不上代理(保留原始直链,与旧行为一致)。
		return ""
	}
	token := hex.EncodeToString(raw)
	p.evictLocked(now)
	p.entries[token] = streamEntry{
		upstream:  upstream,
		expiresAt: now.Add(youtubeStreamTokenTTL),
		addedAt:   now,
	}
	p.byUpstream[upstream] = token
	p.order = append([]string{token}, p.order...)
	return token
}

// evictLocked 清掉过期项,并在容量满时淘汰最久未用的条目(调用方持锁)。
func (p *youtubeStreamProxy) evictLocked(now time.Time) {
	kept := p.order[:0]
	for _, id := range p.order {
		if e, ok := p.entries[id]; ok && now.Before(e.expiresAt) {
			kept = append(kept, id)
		} else {
			p.removeLocked(id)
		}
	}
	p.order = kept
	for len(p.order) >= youtubeStreamMaxEntries {
		oldest := p.order[len(p.order)-1]
		p.order = p.order[:len(p.order)-1]
		p.removeLocked(oldest)
	}
}

// removeLocked 删除单个 token 及其 upstream 反查(调用方持锁)。反查表只在
// 仍指向该 token 时才删,避免误删同一 upstream 已换发的新 token。
func (p *youtubeStreamProxy) removeLocked(token string) {
	if e, ok := p.entries[token]; ok {
		if cur, ok := p.byUpstream[e.upstream]; ok && cur == token {
			delete(p.byUpstream, e.upstream)
		}
	}
	delete(p.entries, token)
}

// touchLocked 把 token 移到 LRU 头部(调用方持锁)。
func (p *youtubeStreamProxy) touchLocked(token string) {
	for i, id := range p.order {
		if id == token {
			copy(p.order[1:i+1], p.order[:i])
			p.order[0] = token
			return
		}
	}
}

// lookup 返回 token 对应的直链;不存在/已过期返回空串。命中即视为一次使用,
// 把 token 提到 LRU 头部:正在播放的视频不会被后续 resolve 淘汰。
func (p *youtubeStreamProxy) lookup(token string) string {
	if token == "" {
		return ""
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	entry, ok := p.entries[token]
	if !ok {
		return ""
	}
	if time.Now().After(entry.expiresAt) {
		for i, id := range p.order {
			if id == token {
				p.order = append(p.order[:i:i], p.order[i+1:]...)
				break
			}
		}
		p.removeLocked(token)
		return ""
	}
	p.touchLocked(token)
	return entry.upstream
}

// serve 透传一次播放流请求:转发 Range,流式回传字节。
// 客户端断开会通过 r.Context() 取消上游请求,无 goroutine 泄漏。
func (p *youtubeStreamProxy) serve(w http.ResponseWriter, r *http.Request, token string) {
	// 每 IP 并发上限:token 是 bearer 形态(泄漏即可拉流),上限把单 IP 的
	// 带宽放大压住;计数覆盖整个流式转发周期,结束/失败均归还。
	ip := clientIPFromRequest(r)
	if !p.acquireIP(ip) {
		w.Header().Set("Retry-After", "10")
		writeErrorEnvelope(w, &apiError{Status: http.StatusTooManyRequests, Code: "RATE_LIMITED", Message: "播放流请求过于频繁,请稍后再试。"})
		return
	}
	defer p.releaseIP(ip)
	upstream := p.lookup(token)
	if upstream == "" {
		writeErrorEnvelope(w, &apiError{Status: http.StatusNotFound, Code: "STREAM_UNAVAILABLE", Message: "播放流不存在或已过期。"})
		return
	}
	req, err := http.NewRequestWithContext(r.Context(), http.MethodGet, upstream, nil)
	if err != nil {
		writeErrorEnvelope(w, &apiError{Status: http.StatusInternalServerError, Code: "INTERNAL_ERROR", Message: "服务端内部错误。"})
		return
	}
	// Range 是播放器拖动/续播的关键,原样透传。
	if rangeHeader := r.Header.Get("Range"); rangeHeader != "" {
		req.Header.Set("Range", rangeHeader)
	}
	req.Header.Set("User-Agent", bilibiliUserAgent)

	resp, err := p.client.Do(req)
	if err != nil {
		// 客户端断开导致的取消不写响应(连接已关闭)。
		if r.Context().Err() != nil {
			return
		}
		writeErrorEnvelope(w, &apiError{Status: http.StatusBadGateway, Code: "UPSTREAM_ERROR", Message: "上游拉流失败。"})
		return
	}
	defer resp.Body.Close()

	// 透传播放器需要的响应头。
	for _, name := range []string{"Content-Type", "Content-Length", "Content-Range", "Accept-Ranges"} {
		if value := resp.Header.Get(name); value != "" {
			w.Header().Set(name, value)
		}
	}
	w.Header().Set("Cache-Control", "no-store")
	// 保留上游状态码(200 全量 / 206 区间 / 上游 403 直链过期)。
	w.WriteHeader(resp.StatusCode)

	// 分块写出并主动 Flush:长视频流不能整包缓冲。
	buf := make([]byte, 64<<10)
	flusher, _ := w.(http.Flusher)
	for {
		n, readErr := resp.Body.Read(buf)
		if n > 0 {
			if _, writeErr := w.Write(buf[:n]); writeErr != nil {
				return
			}
			if flusher != nil {
				flusher.Flush()
			}
		}
		if readErr != nil {
			// 上游 EOF 是正常结束;其他读错中断即可,播放器会按 Range 重试。
			return
		}
	}
}

// rewriteForProxy 把 resolve 结果里的直链改写为代理 token 地址。
//
//   - HLS(m3u8)的分片地址也在 googlevideo 上且每段不同,逐段代理超出
//     本端点职责:代理模式下跳过 HLS 选项,保留可直连代理的直链选项。
//     全部为 HLS 时保持原样(反正无法播放,行为与改写前一致)。
//   - availableQualities 与 options 一一对应,同步过滤被丢弃的档位。
//   - 未配置公网基址(本地开发/未启用代理)时原样返回。
func (s *mediaServer) rewriteForProxy(result PlaybackResultResponse) PlaybackResultResponse {
	if s.yt == nil || s.yt.publicBase == "" || s.youtubeStream == nil {
		return result
	}
	rewritten := make([]PlaybackOptionResponse, 0, len(result.Options))
	keptQN := make(map[int]struct{}, len(result.Options))
	for _, opt := range result.Options {
		if strings.Contains(strings.ToLower(opt.MimeType), "mpegurl") {
			continue
		}
		if token := s.youtubeStream.register(opt.URL); token != "" {
			opt.URL = s.yt.publicBase + "/providers/youtube/stream/" + token
		}
		if opt.AudioURL != "" {
			if token := s.youtubeStream.register(opt.AudioURL); token != "" {
				opt.AudioURL = s.yt.publicBase + "/providers/youtube/stream/" + token
			}
		}
		rewritten = append(rewritten, opt)
		keptQN[opt.QN] = struct{}{}
	}
	if len(rewritten) == 0 {
		return result
	}
	qualities := make([]QualityOptionResponse, 0, len(result.AvailableQualities))
	for _, q := range result.AvailableQualities {
		if _, ok := keptQN[q.QN]; ok {
			qualities = append(qualities, q)
		}
	}
	result.Options = rewritten
	result.AvailableQualities = qualities
	return result
}

// handleYouTubeStream 实现 GET /api/providers/youtube/stream/{token}
// (由 ServeHTTP 直接分发以绕过 apiTimeoutHandler,见 main.go)。
func (s *mediaServer) handleYouTubeStream(w http.ResponseWriter, r *http.Request, token string) {
	if s.youtubeStream == nil {
		writeErrorEnvelope(w, &apiError{Status: http.StatusServiceUnavailable, Code: "NOT_CONFIGURED", Message: "服务端未启用播放流中转。"})
		return
	}
	s.youtubeStream.serve(w, r, token)
}
