package mitm

import (
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

type toggleBlocker struct {
	fakeBlocker
	disabled atomic.Bool
}

type filteringDialProbe struct {
	toggleBlocker
	dials atomic.Int32
}

func (b *filteringDialProbe) DialProxy(net.IP, int) (net.Conn, bool, error) {
	b.dials.Add(1)
	return nil, true, io.EOF
}

func TestDisabledFilteringKeepsVirtualDNSGuard(t *testing.T) {
	for _, dst := range []string{"198.18.0.1", "fd00::1", "8.8.8.8"} {
		t.Run(dst, func(t *testing.T) {
			b := &filteringDialProbe{}
			b.disabled.Store(true)
			h := NewMitmTcpHandler(nil, NewMitmFilter(), b, nil, nil)
			_, done := runHandler(t, h, net.ParseIP(dst), 853)
			waitClosed(t, done)
			want := int32(0)
			if dst == "8.8.8.8" {
				want = 1
			}
			if b.dials.Load() != want {
				t.Fatalf("outbound dials=%d, want %d", b.dials.Load(), want)
			}
		})
	}
}

func (b *toggleBlocker) IsFilteringEnabled() bool { return !b.disabled.Load() }

func TestRelayFilteringChangesOnExistingConnection(t *testing.T) {
	b := &toggleBlocker{}
	filter := NewMitmFilter()
	filter.SetAdPathPatterns([]string{"/pagead"})
	h := newRelayHarness(t, "site.example", filter, b, func(*http.Request) string { return htmlResp })
	h.send("GET / HTTP/1.1\r\nHost: site.example\r\n\r\n")
	_, body := h.read(t)
	if !strings.Contains(body, injectionTags) {
		t.Fatal("enabled HTML not injected")
	}
	<-h.seen
	b.disabled.Store(true)
	h.send("GET /pagead?utm_source=x HTTP/1.1\r\nHost: site.example\r\nAccept-Encoding: br\r\nX-Client-Data: test\r\n\r\n")
	resp, body := h.read(t)
	if resp.StatusCode != 200 || strings.Contains(body, injectionTags) {
		t.Fatalf("disabled response filtered: %d %q", resp.StatusCode, body)
	}
	up := <-h.seen
	if up.req.URL.RawQuery != "utm_source=x" || up.req.Header.Get("X-Client-Data") != "test" || up.req.Header.Get("Accept-Encoding") != "br" {
		t.Fatalf("disabled request altered: %v", up.req)
	}
	b.disabled.Store(false)
	h.send("GET /pagead HTTP/1.1\r\nHost: site.example\r\n\r\n")
	resp, _ = h.read(t)
	if resp.StatusCode != 204 {
		t.Fatalf("reenabled path not blocked: %d", resp.StatusCode)
	}
}

func TestDisabledLocalFilteringAssets(t *testing.T) {
	b := &toggleBlocker{}
	b.disabled.Store(true)
	for _, path := range []string{"/cosmetic.css", "/cs-site.example.css", "/scriptlets.js", "/sl-site.example.js"} {
		resp := serveFilteringAsset(httptest.NewRequest("GET", "https://local.pwhs.app"+path, nil), b)
		if resp.StatusCode != http.StatusNoContent || resp.ContentLength != 0 {
			t.Fatalf("disabled local asset %s: %v", path, resp)
		}
	}
}
