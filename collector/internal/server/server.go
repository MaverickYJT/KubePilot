package server

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"strings"

	apierrors "k8s.io/apimachinery/pkg/api/errors"

	"kubepilot/collector/internal/k8s"
)

type ServiceProvider interface {
	Get(ctx context.Context) (*k8s.Service, error)
}

type ProviderFunc func(ctx context.Context) (*k8s.Service, error)

func (f ProviderFunc) Get(ctx context.Context) (*k8s.Service, error) {
	return f(ctx)
}

type Server struct {
	provider ServiceProvider
}

func NewHandler(provider ServiceProvider) http.Handler {
	return &Server{provider: provider}
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	switch {
	case r.URL.Path == "/healthz" || r.URL.Path == "/internal/v1/healthz":
		s.handleHealth(w, r)
	case strings.HasPrefix(r.URL.Path, "/internal/v1/"):
		s.handleInternal(w, r)
	default:
		writeError(w, http.StatusNotFound, "kubernetes_error", false)
	}
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeError(w, http.StatusNotFound, "kubernetes_error", false)
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

func (s *Server) handleInternal(w http.ResponseWriter, r *http.Request) {
	rest := strings.TrimPrefix(r.URL.Path, "/internal/v1")
	if rest == "/healthz" {
		s.handleHealth(w, r)
		return
	}
	if strings.HasPrefix(rest, "/observability") {
		if s.handleObservabilityRoute(w, r, rest) {
			return
		}
	}
	trimmed := strings.Trim(rest, "/")
	if trimmed == "" {
		writeError(w, http.StatusNotFound, "kubernetes_error", false)
		return
	}
	segs := strings.Split(trimmed, "/")

	type route struct {
		method string
		match  bool
		fn     func(w http.ResponseWriter, r *http.Request, svc *k8s.Service)
	}

	q := r.URL.Query()
	routes := []route{
		{http.MethodGet, len(segs) == 1 && segs[0] == "cluster", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.Cluster(r.Context())
			respond(w, res, err)
		}},
		{http.MethodGet, len(segs) == 2 && segs[0] == "cluster" && segs[1] == "overview-snapshot", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.GetOverviewSnapshot(r.Context())
			respond(w, res, err)
		}},
		{http.MethodGet, len(segs) == 1 && segs[0] == "nodes", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.ListNodes(r.Context())
			respond(w, res, err)
		}},
		{http.MethodGet, len(segs) == 3 && segs[0] == "nodes" && segs[2] == "taints", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.GetNodeTaints(r.Context(), segs[1])
			respond(w, res, err)
		}},
		{http.MethodGet, len(segs) == 3 && segs[0] == "nodes" && segs[2] == "snapshot", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.GetNodeSnapshot(r.Context(), segs[1])
			respond(w, res, err)
		}},
		{http.MethodGet, len(segs) == 1 && segs[0] == "pods", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.ListPods(r.Context(), k8s.PodListParams{
				Namespace:     q.Get("namespace"),
				NodeName:      q.Get("node_name"),
				Phase:         q.Get("phase"),
				Limit:         k8s.ParseLimit(q.Get("limit")),
				ContinueToken: q.Get("continue_token"),
			})
			respond(w, res, err)
		}},
		{http.MethodGet, len(segs) == 4 && segs[0] == "pods" && segs[3] == "snapshot", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.GetPodResourceSnapshot(r.Context(), segs[1], segs[2])
			respond(w, res, err)
		}},
		{http.MethodGet, len(segs) == 1 && segs[0] == "deployments", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.ListDeployments(r.Context(), k8s.DeploymentListParams{
				Namespace:     q.Get("namespace"),
				Name:          q.Get("name"),
				LabelSelector: q.Get("label_selector"),
			})
			respond(w, res, err)
		}},
		{http.MethodPost, len(segs) == 1 && segs[0] == "deployments", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			body, err := io.ReadAll(io.LimitReader(r.Body, 4<<20))
			if err != nil {
				writeError(w, http.StatusUnprocessableEntity, "kubernetes_error", false)
				return
			}
			var req *k8s.DeploymentCreateRequest
			if err := json.Unmarshal(body, &req); err != nil || req == nil {
				writeError(w, http.StatusUnprocessableEntity, "kubernetes_error", false)
				return
			}
			res, err := svc.CreateDeployment(r.Context(), *req)
			respond(w, res, err)
		}},
		{http.MethodGet, len(segs) == 3 && segs[0] == "deployments", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.GetDeployment(r.Context(), segs[1], segs[2])
			respond(w, res, err)
		}},
		{http.MethodPatch, len(segs) == 3 && segs[0] == "deployments", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			body, err := io.ReadAll(io.LimitReader(r.Body, 4<<20))
			if err != nil {
				writeError(w, http.StatusUnprocessableEntity, "kubernetes_error", false)
				return
			}
			res, err := svc.PatchDeployment(r.Context(), segs[1], segs[2], body)
			respond(w, res, err)
		}},
		{http.MethodDelete, len(segs) == 3 && segs[0] == "deployments", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			if err := svc.DeleteDeployment(r.Context(), segs[1], segs[2]); err != nil {
				writeServiceError(w, err)
				return
			}
			writeJSON(w, http.StatusOK, map[string]bool{"deleted": true})
		}},
		{http.MethodGet, len(segs) == 4 && segs[0] == "deployments" && segs[3] == "tracking-snapshot", func(w http.ResponseWriter, r *http.Request, svc *k8s.Service) {
			res, err := svc.GetTrackingSnapshot(r.Context(), segs[1], segs[2])
			respond(w, res, err)
		}},
	}

	for _, rt := range routes {
		if rt.match && r.Method == rt.method {
			svc, err := s.provider.Get(r.Context())
			if err != nil || svc == nil {
				writeError(w, http.StatusServiceUnavailable, "kubernetes_unavailable", false)
				return
			}
			rt.fn(w, r, svc)
			return
		}
	}
	writeError(w, http.StatusNotFound, "kubernetes_error", false)
}

func respond(w http.ResponseWriter, v any, err error) {
	if err != nil {
		writeServiceError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, v)
}

func writeServiceError(w http.ResponseWriter, err error) {
	log.Printf("kubernetes service error: %v", err)
	var apiErr *k8s.APIError
	if errors.As(err, &apiErr) {
		code := apiErr.Code
		if code == "" {
			code = "kubernetes_error"
		}
		writeError(w, apiErr.StatusCode, code, apiErr.OutcomeUnknown)
		return
	}
	var statusErr apierrors.APIStatus
	if errors.As(err, &statusErr) {
		code := int(statusErr.Status().Code)
		if code < 400 || code > 599 {
			code = http.StatusBadGateway
		}
		writeError(w, code, "kubernetes_error", code >= 500)
		return
	}
	writeError(w, http.StatusBadGateway, "kubernetes_error", true)
}

func writeError(w http.ResponseWriter, status int, code string, outcomeUnknown bool) {
	writeJSON(w, status, map[string]any{
		"code":            code,
		"status_code":     status,
		"outcome_unknown": outcomeUnknown,
	})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
