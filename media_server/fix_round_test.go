package main

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// 本文件集中放修复轮新增回归:熔断探测回报(F1)、流每 IP 并发(F4)、
// 缩略图单飞(F5)、extractor token 请求头、日志脱敏与回环判定。

// swapCircuitVars 保存并设置熔断阈值/冷却,leanup 恢复。
func swapCircuitVars(t *testing.T, threshold int, cooldown time.Duration) {
	t.Helper()
	oldThreshold, oldCooldown := youtubeCircuitThreshold, youtubeCircuitCooldown
	youtubeCircuitThreshold, youtubeCircuitCooldown = threshold, cooldown
	t.Cleanup(func() { youtubeCircuitThreshold, youtubeCircuitCooldown = oldThreshold, oldCooldown })
}

// openHalfOpenAfterCooldown 把熔断置为已打开且冷却已过期状态:下个请求即半开探测。
func openHalfOpenAfterCooldown(s *mediaServer) {
	s.youtubeCircuit().recordInfraFailure("bot_check", time.Now().Add(-time.Hour))
}

func TestCategoryBusyClosesCircuitProbe(t *testing.T) {
	swapCircuitVars(t, 1, 50*time.Millisecond)
	oldBackoff := extractorBusyBackoff
	extractorBusyBackoff = time.Millisecond
	t.Cleanup(func() { extractorBusyBackoff = oldBackoff })

	hits := 0
	srv := extractorWithReason(t, http.StatusServiceUnavailable, "busy", &hits)
	s := newYouTubeTestServer(t, srv.URL)
	openHalfOpenAfterCooldown(s)

	rec := getWithToken(t, s, "/api/providers/youtube/categories/youtube-music/videos")
	if rec.Code != http.StatusServiceUnavailable || !strings.Contains(rec.Body.String(), "SERVICE_BUSY") {
		t.Fatalf("category busy = %d body=%s, want 503 SERVICE_BUSY", rec.Code, rec.Body.String())
	}
	if snap := s.youtubeCircuit().snapshot(time.Now()); snap["circuit"] != "closed" {
		t.Fatalf("busy probe must close circuit, snapshot=%#v", snap)
	}
}

func TestCategoryTimeoutReleasesCircuitProbe(t *testing.T) {
	swapCircuitVars(t, 1, 50*time.Millisecond)
	old := youtubeCategoryTimeout
	youtubeCategoryTimeout = 100 * time.Millisecond
	t.Cleanup(func() { youtubeCategoryTimeout = old })

	extractor := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		time.Sleep(600 * time.Millisecond)
		_, _ = w.Write([]byte(`{"_type":"playlist","entries":[]}`))
	}))
	t.Cleanup(extractor.Close)
	s := newYouTubeTestServer(t, extractor.URL)
	openHalfOpenAfterCooldown(s)

	rec := getWithToken(t, s, "/api/providers/youtube/categories/youtube-music/videos")
	if rec.Code != http.StatusServiceUnavailable || !strings.Contains(rec.Body.String(), "CONTENT_PREPARING") {
		t.Fatalf("category timeout = %d body=%s, want 503 CONTENT_PREPARING", rec.Code, rec.Body.String())
	}
	if snap := s.youtubeCircuit().snapshot(time.Now()); snap["circuit"] == "half-open" {
		t.Fatalf("timeout probe must be released, snapshot=%#v", snap)
	}
	if ok, _ := s.youtubeCircuit().allow(time.Now()); !ok {
		t.Fatal("released probe slot should admit a new probe immediately")
	}
}

func TestCategoryContentFailureClosesCircuitProbe(t *testing.T) {
	swapCircuitVars(t, 1, 50*time.Millisecond)
	hits := 0
	srv := extractorWithReason(t, http.StatusBadGateway, "unavailable", &hits)
	s := newYouTubeTestServer(t, srv.URL)
	openHalfOpenAfterCooldown(s)

	rec := getWithToken(t, s, "/api/providers/youtube/categories/youtube-music/videos")
	if rec.Code != http.StatusBadGateway || !strings.Contains(rec.Body.String(), "UPSTREAM_ERROR") {
		t.Fatalf("category content failure = %d body=%s, want 502 UPSTREAM_ERROR", rec.Code, rec.Body.String())
	}
	if snap := s.youtubeCircuit().snapshot(time.Now()); snap["circuit"] != "closed" {
		t.Fatalf("content failure must close circuit, snapshot=%#v", snap)
	}
}

func TestStreamProxyPerIPConcurrencyLimit(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("hello-stream"))
	}))
	defer upstream.Close()

	p := newYouTubeStreamProxy()
	token := p.register(upstream.URL + "/videoplayback")
	if token == "" {
		t.Fatal("register returned empty token")
	}
	probe := httptest.NewRequest(http.MethodGet, "/api/providers/youtube/stream/"+token, nil)
	ip := clientIPFromRequest(probe)
	for i := 0; i < youtubeStreamMaxPerIP; i++ {
		if !p.acquireIP(ip) {
			t.Fatalf("acquire %d should succeed", i+1)
		}
	}
	rec := httptest.NewRecorder()
	p.serve(rec, httptest.NewRequest(http.MethodGet, "/api/providers/youtube/stream/"+token, nil), token)
	if rec.Code != http.StatusTooManyRequests {
		t.Fatalf("over-limit stream = %d, want 429; body=%s", rec.Code, rec.Body.String())
	}
	p.releaseIP(ip)
	rec2 := httptest.NewRecorder()
	p.serve(rec2, httptest.NewRequest(http.MethodGet, "/api/providers/youtube/stream/"+token, nil), token)
	if rec2.Code != http.StatusOK || rec2.Body.String() != "hello-stream" {
		t.Fatalf("after release stream = %d body=%q, want 200", rec2.Code, rec2.Body.String())
	}
}

func TestYouTubeThumbFetchSingleflight(t *testing.T) {
	var hits atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		time.Sleep(80 * time.Millisecond)
		_, _ = w.Write([]byte("JPEGDATA"))
	}))
	defer upstream.Close()

	s := newThumbTestServer(t, upstream)
	proxy := s.youtubeThumb
	const n = 8
	var wg sync.WaitGroup
	oks := make([]bool, n)
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			data, ok := proxy.fetchAndCache(context.Background(), "jNQXAC9IVRw", "hq")
			oks[idx] = ok && string(data) == "JPEGDATA"
		}(i)
	}
	wg.Wait()
	for i, ok := range oks {
		if !ok {
			t.Fatalf("concurrent fetch %d not ok", i)
		}
	}
	if got := hits.Load(); got != 1 {
		t.Fatalf("upstream hits = %d, want 1 (singleflight)", got)
	}
}

func TestYTClientVodExtractorTokenHeader(t *testing.T) {
	var captured atomic.Value
	captured.Store("<unset>")
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		captured.Store(r.Header.Get("X-Vod-Extractor-Token"))
		_, _ = w.Write([]byte(`{"_type":"playlist","entries":[]}`))
	}))
	defer srv.Close()

	withToken := newYTClient(srv.URL)
	withToken.vodExtractorToken = "s3cret-token"
	if _, err := withToken.searchVideos(context.Background(), "hello"); err != nil {
		t.Fatalf("search with token: %v", err)
	}
	if got := captured.Load().(string); got != "s3cret-token" {
		t.Fatalf("X-Vod-Extractor-Token = %q, want s3cret-token", got)
	}

	noToken := newYTClient(srv.URL)
	if _, err := noToken.searchVideos(context.Background(), "hello"); err != nil {
		t.Fatalf("search without token: %v", err)
	}
	if got := captured.Load().(string); got != "" {
		t.Fatalf("empty token must not send header, got %q", got)
	}
}

func TestSanitizeLogPathMasksStreamToken(t *testing.T) {
	got := sanitizeLogPath("/api/v1/providers/youtube/stream/abc123token?x=1")
	want := "/api/v1/providers/youtube/stream/***?x=1"
	if got != want {
		t.Fatalf("sanitize = %q, want %q", got, want)
	}
	plain := "/api/v1/providers/youtube/search?q=hello"
	if sanitizeLogPath(plain) != plain {
		t.Fatalf("non-stream path must be unchanged")
	}
}

func TestIsLoopbackRemote(t *testing.T) {
	local := httptest.NewRequest(http.MethodGet, "/health", nil)
	local.RemoteAddr = "127.0.0.1:8787"
	if !isLoopbackRemote(local) {
		t.Fatal("loopback remote should be true")
	}
	public := httptest.NewRequest(http.MethodGet, "/health", nil)
	public.RemoteAddr = "203.0.113.9:1234"
	if isLoopbackRemote(public) {
		t.Fatal("public remote should be false")
	}
}
