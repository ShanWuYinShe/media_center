package main

import (
	"net/http"
	"testing"
)

func TestPublicRedirectPolicy(t *testing.T) {
	req := func(u string) *http.Request {
		r, err := http.NewRequest(http.MethodGet, u, nil)
		if err != nil {
			t.Fatalf("new request %s: %v", u, err)
		}
		return r
	}
	via := func(n int) []*http.Request {
		out := make([]*http.Request, n)
		for i := range out {
			out[i] = req("https://i.ytimg.com/vi/x/hqdefault.jpg")
		}
		return out
	}
	if err := publicRedirectPolicy(req("https://i.ytimg.com/vi/x/hqdefault.jpg"), via(0)); err != nil {
		t.Fatalf("https public host should be allowed: %v", err)
	}
	if err := publicRedirectPolicy(req("https://example.com/next"), via(2)); err != nil {
		t.Fatalf("second hop https public should be allowed: %v", err)
	}
	for _, bad := range []string{
		"http://example.com/next",
		"https://127.0.0.1/admin",
		"https://10.0.0.5/latest/meta-data/",
		"https://192.168.1.1:8787/internal/overview",
		"https://[::1]/x",
		"https://169.254.169.254/latest/meta-data/",
	} {
		if err := publicRedirectPolicy(req(bad), via(0)); err == nil {
			t.Fatalf("redirect to %s should be rejected", bad)
		}
	}
	if err := publicRedirectPolicy(req("https://example.com/next"), via(3)); err == nil {
		t.Fatal("more than 3 redirects should be rejected")
	}
}
