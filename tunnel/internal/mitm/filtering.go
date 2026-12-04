package mitm

import (
	"net/http"
	"strings"
)

func serveFilteringAsset(req *http.Request, blockers ...adBlockChecker) *http.Response {
	var blocker adBlockChecker
	if len(blockers) > 0 {
		blocker = blockers[0]
	}
	path := req.URL.Path
	if !filteringEnabled(blocker) && (strings.HasSuffix(path, ".css") || strings.HasSuffix(path, ".js")) {
		return &http.Response{
			StatusCode: http.StatusNoContent, ProtoMajor: 1, ProtoMinor: 1,
			Header:        http.Header{"Access-Control-Allow-Origin": {"*"}, "Cache-Control": {"no-store"}},
			ContentLength: 0, Request: req,
		}
	}
	return ServeLocalAsset(req)
}
