package tunnel

import (
	"context"
	"time"

	"github.com/miekg/dns"
)

type tailnetDNSResolver interface {
	HandlesDNS(string) bool
	ResolveDNS(context.Context, *dns.Msg) (*dns.Msg, error)
}

func (e *Engine) resolveTailnetQuery(req *dns.Msg) (*dns.Msg, bool) {
	mgr := e.tsManager.Load()
	if mgr == nil {
		return nil, false
	}
	return resolveTailnetDNS(mgr, req)
}

func resolveTailnetDNS(backend tailnetDNSResolver, req *dns.Msg) (*dns.Msg, bool) {
	if backend == nil || req == nil {
		return nil, false
	}
	selected := false
	for _, question := range req.Question {
		if backend.HandlesDNS(question.Name) {
			selected = true
			break
		}
	}
	if !selected {
		return nil, false
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	reply, err := backend.ResolveDNS(ctx, req)
	if err != nil || reply == nil {
		reply = new(dns.Msg)
		reply.SetRcode(req, dns.RcodeServerFailure)
	}
	return reply, true
}
