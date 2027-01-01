package server

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"time"

	"kubepilot/collector/internal/k8s"
)

func (s *Server) handleObservabilityRoute(w http.ResponseWriter, r *http.Request, rest string) bool {
	path := strings.TrimRight(rest, "/")

	type obsRoute struct {
		method  string
		match   bool
		timeout time.Duration
		fn      func(ctx context.Context, w http.ResponseWriter, r *http.Request, svc *k8s.Service)
	}

	readJSONBody := func(w http.ResponseWriter, r *http.Request, dst any) bool {
		body, err := io.ReadAll(io.LimitReader(r.Body, 8<<20))
		if err != nil {
			writeError(w, http.StatusUnprocessableEntity, "validation_error", false)
			return false
		}
		if err := json.Unmarshal(body, dst); err != nil {
			writeError(w, http.StatusUnprocessableEntity, "validation_error", false)
			return false
		}
		return true
	}

	routes := []obsRoute{
		{http.MethodGet, path == "/observability/component-targets", 15 * time.Second, func(ctx context.Context, w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.GetComponentTargets(ctx)
			respond(w, res, err)
		}},
		{http.MethodGet, path == "/observability/discovery/pods", 15 * time.Second, func(ctx context.Context, w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			q := r.URL.Query()
			res, err := svc.ListDiscoveryPods(ctx, q.Get("namespace"), q.Get("label_selector"))
			respond(w, res, err)
		}},
		{http.MethodPost, path == "/observability/exec", 20 * time.Second, func(ctx context.Context, w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			var req k8s.ExecRequest
			if !readJSONBody(w, r, &req) {
				return
			}
			res, err := svc.ExecInPod(ctx, req)
			respond(w, res, err)
		}},
		{http.MethodPost, path == "/observability/resources/apply", 15 * time.Second, func(ctx context.Context, w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			var req k8s.ApplyResourcesRequest
			if !readJSONBody(w, r, &req) {
				return
			}
			res, err := svc.ApplyManagedResources(ctx, req)
			respond(w, res, err)
		}},
		{http.MethodGet, path == "/observability/resources", 15 * time.Second, func(ctx context.Context, w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			q := r.URL.Query()
			res, err := svc.ListManagedResources(ctx, k8s.ManagedResourceListParams{
				Kind:          q.Get("kind"),
				Namespace:     q.Get("namespace"),
				ComponentType: q.Get("component_type"),
				BindingID:     q.Get("binding_id"),
				LabelSelector: q.Get("label_selector"),
			})
			respond(w, res, err)
		}},
		{http.MethodPost, path == "/observability/resources/delete", 15 * time.Second, func(ctx context.Context, w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			var req k8s.DeleteResourcesRequest
			if !readJSONBody(w, r, &req) {
				return
			}
			res, err := svc.DeleteManagedResources(ctx, req)
			respond(w, res, err)
		}},
		{http.MethodGet, path == "/observability/events", 15 * time.Second, func(ctx context.Context, w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			q := r.URL.Query()
			res, err := svc.GetEvents(ctx, q.Get("cursor"), q.Get("limit"), q.Get("reset"))
			respond(w, res, err)
		}},
	}

	for _, rt := range routes {
		if rt.match && r.Method == rt.method {
			ctx, cancel := context.WithTimeout(r.Context(), rt.timeout)
			defer cancel()
			svc, err := s.provider.Get(ctx)
			if err != nil || svc == nil {
				writeError(w, http.StatusServiceUnavailable, "kubernetes_unavailable", false)
				return true
			}
			rt.fn(ctx, w, r.WithContext(ctx), svc)
			return true
		}
	}
	return false
}
