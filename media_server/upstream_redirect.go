package main

import (
	"fmt"
	"net"
	"net/http"
)

// publicRedirectPolicy 是所有对外上游客户端共用的重定向策略(纵深防御):
// 只允许跳向 https 公网地址,最多跟随 3 跳,并拒绝字面量私网/回环/链路本地/未指定 IP
// 的目标 host,防止上游被劫持或误配时以 302 把服务端引向内网地址、再把响应回传给客户端。
// 本地开发用的假上游(httptest/127.0.0.1)不应给对外客户端开启此策略,故各客户端按需挂载。
// 内网 vod_extractor 客户端除外(其本身就是内网 http 服务,不走此策略)。
func publicRedirectPolicy(req *http.Request, via []*http.Request) error {
	if len(via) >= 3 {
		return fmt.Errorf("stopped after 3 redirects")
	}
	if req.URL.Scheme != "https" {
		return fmt.Errorf("redirect to non-https scheme %q", req.URL.Scheme)
	}
	host := req.URL.Hostname()
	if ip := net.ParseIP(host); ip != nil && (ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() || ip.IsUnspecified()) {
		return fmt.Errorf("redirect to non-public IP %s", host)
	}
	return nil
}
