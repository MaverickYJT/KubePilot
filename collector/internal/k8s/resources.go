package k8s

import (
	"context"
	"encoding/json"
	"strings"

	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/apis/meta/v1/unstructured"
	"k8s.io/apimachinery/pkg/labels"
	"k8s.io/apimachinery/pkg/runtime/schema"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/util/validation"
	"k8s.io/client-go/dynamic"
)

const (
	managedByLabelKey   = "app.kubernetes.io/managed-by"
	managedByLabelValue = "kubepilot"
	configDigestLabel   = "kubepilot.io/config-digest"
)

type ApplyResourcesRequest struct {
	Resources []*unstructured.Unstructured `json:"resources"`
	DryRun    bool                         `json:"dry_run"`
}

type ApplyResourceResult struct {
	Kind               string `json:"kind"`
	APIVersion         string `json:"api_version"`
	Namespace          string `json:"namespace"`
	Name               string `json:"name"`
	Action             string `json:"action"`
	Applied            bool   `json:"applied"`
	Digest             string `json:"digest"`
	UID                string `json:"uid"`
	ResourceVersion    string `json:"resource_version"`
	Generation         int64  `json:"generation"`
	ObservedGeneration int64  `json:"observed_generation"`
}

type ApplyResourcesResponse struct {
	Results        []ApplyResourceResult `json:"results"`
	DryRun         bool                  `json:"dry_run"`
	AppliedCount   int                   `json:"applied_count"`
	UnchangedCount int                   `json:"unchanged_count"`
}

type ManagedResourceListParams struct {
	Kind          string
	Namespace     string
	ComponentType string
	BindingID     string
	LabelSelector string
}

type ManagedResourceListResponse struct {
	Items []*unstructured.Unstructured `json:"items"`
	Count int                          `json:"count"`
}

type DeleteResourceRef struct {
	Kind      string `json:"kind"`
	Namespace string `json:"namespace"`
	Name      string `json:"name"`
}

type DeleteResourcesRequest struct {
	Items []DeleteResourceRef `json:"items"`
}

type DeleteResourceResult struct {
	Kind      string `json:"kind"`
	Namespace string `json:"namespace"`
	Name      string `json:"name"`
	Deleted   bool   `json:"deleted"`
	NotFound  bool   `json:"not_found"`
}

type DeleteResourcesResponse struct {
	Results      []DeleteResourceResult `json:"results"`
	DeletedCount int                    `json:"deleted_count"`
}

func resourceGVR(kind string) (schema.GroupVersionResource, string, bool) {
	switch kind {
	case "ServiceMonitor":
		return schema.GroupVersionResource{Group: "monitoring.coreos.com", Version: "v1", Resource: "servicemonitors"}, "monitoring.coreos.com/v1", true
	case "PodMonitor":
		return schema.GroupVersionResource{Group: "monitoring.coreos.com", Version: "v1", Resource: "podmonitors"}, "monitoring.coreos.com/v1", true
	case "Service":
		return schema.GroupVersionResource{Group: "", Version: "v1", Resource: "services"}, "v1", true
	}
	return schema.GroupVersionResource{}, "", false
}

func (s *Service) dynamic() (dynamic.Interface, error) {
	if s.DynamicClient != nil {
		return s.DynamicClient, nil
	}
	if s.RESTConfig != nil {
		return dynamic.NewForConfig(s.RESTConfig)
	}
	return nil, &APIError{StatusCode: 503, Code: "kubernetes_unavailable", OutcomeUnknown: false, Message: "dynamic client is not configured"}
}

func forbiddenResourceError(msg string) *APIError {
	return &APIError{StatusCode: 403, Code: "forbidden", OutcomeUnknown: false, Message: msg}
}

func isBuiltinService(namespace, name string) bool {
	return (namespace == "default" && name == "kubernetes") || name == "kube-dns"
}

func isForbiddenMonitorNamespace(ns string) bool {
	switch ns {
	case "", "kube-system", "kube-public", "kube-node-lease":
		return true
	}
	return false
}

func nestedSpecJSON(obj map[string]any) string {
	spec, found, err := unstructured.NestedFieldNoCopy(obj, "spec")
	if err != nil || !found {
		return "null"
	}
	b, err := json.Marshal(spec)
	if err != nil {
		return "null"
	}
	return string(b)
}

func labelsAndAnnotationsMatch(cur, desired *unstructured.Unstructured) bool {
	curLabels := cur.GetLabels()
	desLabels := desired.GetLabels()
	for k, v := range desLabels {
		if cv, ok := curLabels[k]; !ok || cv != v {
			return false
		}
	}
	for k, v := range curLabels {
		if strings.HasPrefix(k, "kubepilot.io/") {
			if dv, ok := desLabels[k]; !ok || dv != v {
				return false
			}
		}
	}
	curAnn := cur.GetAnnotations()
	desAnn := desired.GetAnnotations()
	for k, v := range desAnn {
		if cv, ok := curAnn[k]; !ok || cv != v {
			return false
		}
	}
	return true
}

func observedGeneration(u *unstructured.Unstructured) int64 {
	v, found, err := unstructured.NestedInt64(u.Object, "status", "observedGeneration")
	if err != nil || !found {
		return 0
	}
	return v
}

type applyCandidate struct {
	desired *unstructured.Unstructured
	current *unstructured.Unstructured
	gvr     schema.GroupVersionResource
}

func (s *Service) ApplyManagedResources(ctx context.Context, req ApplyResourcesRequest) (*ApplyResourcesResponse, error) {
	if len(req.Resources) == 0 {
		return nil, validationError("resources must not be empty")
	}
	dyn, err := s.dynamic()
	if err != nil {
		return nil, err
	}

	// Phase 1: validate the whole batch (kind, apiVersion, name, namespace, ownership) before any write.
	candidates := make([]applyCandidate, 0, len(req.Resources))
	for _, raw := range req.Resources {
		if raw == nil || raw.Object == nil {
			return nil, validationError("resource must be a JSON object")
		}
		rawBytes, mErr := json.Marshal(raw.Object)
		if mErr != nil {
			return nil, validationError("resource must be JSON serializable")
		}
		obj := &unstructured.Unstructured{}
		if uErr := json.Unmarshal(rawBytes, obj); uErr != nil {
			return nil, validationError("invalid resource object")
		}
		kind := obj.GetKind()
		gvr, expectedAPI, ok := resourceGVR(kind)
		if !ok {
			return nil, validationError("unsupported kind: " + kind)
		}
		if obj.GetAPIVersion() != expectedAPI {
			return nil, validationError("apiVersion must be " + expectedAPI + " for kind " + kind)
		}
		name := obj.GetName()
		namespace := obj.GetNamespace()
		if name == "" {
			return nil, validationError("metadata.name is required")
		}
		if errs := validation.IsDNS1123Subdomain(name); len(errs) > 0 {
			return nil, validationError("invalid metadata.name: " + strings.Join(errs, "; "))
		}

		if kind == "Service" {
			if obj.GetLabels()[managedByLabelKey] != managedByLabelValue {
				return nil, forbiddenResourceError("Service must carry label " + managedByLabelKey + "=" + managedByLabelValue)
			}
			if isBuiltinService(namespace, name) {
				return nil, forbiddenResourceError("builtin Service cannot be modified")
			}
		} else {
			if isForbiddenMonitorNamespace(namespace) {
				return nil, validationError("monitor namespace is forbidden: " + namespace)
			}
		}

		existing, getErr := dyn.Resource(gvr).Namespace(namespace).Get(ctx, name, metav1.GetOptions{})
		if getErr != nil && !apierrors.IsNotFound(getErr) {
			return nil, getErr
		}
		if getErr == nil {
			if existing.GetLabels()[managedByLabelKey] != managedByLabelValue {
				return nil, forbiddenResourceError("refuse to overwrite non-managed resource " + kind + "/" + namespace + "/" + name)
			}
		} else {
			existing = nil
		}
		candidates = append(candidates, applyCandidate{desired: obj, current: existing, gvr: gvr})
	}

	// Phase 2: execute apply.
	dryRunValues := []string(nil)
	if req.DryRun {
		dryRunValues = []string{metav1.DryRunAll}
	}

	results := make([]ApplyResourceResult, 0, len(candidates))
	appliedCount := 0
	unchangedCount := 0

	for i := range candidates {
		cand := candidates[i]
		obj := cand.desired
		labelsMap := obj.GetLabels()
		if labelsMap == nil {
			labelsMap = map[string]string{}
		}
		labelsMap[managedByLabelKey] = managedByLabelValue
		specRaw, _, _ := unstructured.NestedFieldNoCopy(obj.Object, "spec")
		fullDigest := canonicalSHA256(specRaw)
		if labelsMap[configDigestLabel] == "" {
			labelsMap[configDigestLabel] = fullDigest[:32]
		} else if len(labelsMap[configDigestLabel]) > 63 {
			v := labelsMap[configDigestLabel]
			labelsMap[configDigestLabel] = v[:32]
		}
		obj.SetLabels(labelsMap)
		annMap := obj.GetAnnotations()
		if annMap == nil {
			annMap = map[string]string{}
		}
		if annMap[configDigestLabel] == "" {
			annMap[configDigestLabel] = fullDigest
			obj.SetAnnotations(annMap)
		}
		digest := labelsMap[configDigestLabel]

		baseRes := ApplyResourceResult{
			Kind:       obj.GetKind(),
			APIVersion: obj.GetAPIVersion(),
			Namespace:  obj.GetNamespace(),
			Name:       obj.GetName(),
			Digest:     digest,
		}

		if cand.current == nil {
			created, err := dyn.Resource(cand.gvr).Namespace(obj.GetNamespace()).Create(ctx, obj, metav1.CreateOptions{DryRun: dryRunValues})
			if err != nil {
				return nil, err
			}
			baseRes.Action = "created"
			baseRes.Applied = true
			baseRes.UID = string(created.GetUID())
			if baseRes.UID == "" {
				baseRes.UID = string(obj.GetUID())
			}
			baseRes.ResourceVersion = created.GetResourceVersion()
			if baseRes.ResourceVersion == "" {
				baseRes.ResourceVersion = obj.GetResourceVersion()
			}
			baseRes.Generation = created.GetGeneration()
			if baseRes.Generation == 0 {
				baseRes.Generation = obj.GetGeneration()
			}
			baseRes.ObservedGeneration = observedGeneration(created)
			appliedCount++
		} else if nestedSpecJSON(cand.current.Object) == nestedSpecJSON(obj.Object) && labelsAndAnnotationsMatch(cand.current, obj) {
			baseRes.Action = "unchanged"
			baseRes.Applied = false
			baseRes.UID = string(cand.current.GetUID())
			baseRes.ResourceVersion = cand.current.GetResourceVersion()
			baseRes.Generation = cand.current.GetGeneration()
			baseRes.ObservedGeneration = observedGeneration(cand.current)
			unchangedCount++
		} else {
			toUpdate := obj.DeepCopy()
			toUpdate.SetResourceVersion(cand.current.GetResourceVersion())
			toUpdate.SetUID(cand.current.GetUID())
			updated, err := dyn.Resource(cand.gvr).Namespace(obj.GetNamespace()).Update(ctx, toUpdate, metav1.UpdateOptions{DryRun: dryRunValues})
			if err != nil {
				return nil, err
			}
			baseRes.Action = "updated"
			baseRes.Applied = true
			baseRes.UID = string(updated.GetUID())
			if baseRes.UID == "" {
				baseRes.UID = string(toUpdate.GetUID())
			}
			baseRes.ResourceVersion = updated.GetResourceVersion()
			if baseRes.ResourceVersion == "" {
				baseRes.ResourceVersion = toUpdate.GetResourceVersion()
			}
			baseRes.Generation = updated.GetGeneration()
			if baseRes.Generation == 0 {
				baseRes.Generation = toUpdate.GetGeneration()
			}
			baseRes.ObservedGeneration = observedGeneration(updated)
			appliedCount++
		}
		results = append(results, baseRes)
	}

	return &ApplyResourcesResponse{
		Results:        results,
		DryRun:         req.DryRun,
		AppliedCount:   appliedCount,
		UnchangedCount: unchangedCount,
	}, nil
}

func parseManagedKinds(kindParam string) ([]string, error) {
	if strings.TrimSpace(kindParam) == "" {
		return []string{"ServiceMonitor", "PodMonitor", "Service"}, nil
	}
	parts := strings.Split(kindParam, ",")
	seen := make(map[string]bool)
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		k := strings.TrimSpace(p)
		if k == "" {
			continue
		}
		if _, _, ok := resourceGVR(k); !ok {
			return nil, validationError("unsupported kind: " + k)
		}
		if !seen[k] {
			seen[k] = true
			out = append(out, k)
		}
	}
	if len(out) == 0 {
		return nil, validationError("kind must not be empty")
	}
	return out, nil
}

func (s *Service) ListManagedResources(ctx context.Context, params ManagedResourceListParams) (*ManagedResourceListResponse, error) {
	kinds, err := parseManagedKinds(params.Kind)
	if err != nil {
		return nil, err
	}

	parts := []string{managedByLabelKey + "=" + managedByLabelValue}
	if params.ComponentType != "" {
		if errs := validation.IsValidLabelValue(params.ComponentType); len(errs) > 0 {
			return nil, validationError("invalid component_type: " + strings.Join(errs, "; "))
		}
		parts = append(parts, "kubepilot.io/component-type="+params.ComponentType)
	}
	if params.BindingID != "" {
		if errs := validation.IsValidLabelValue(params.BindingID); len(errs) > 0 {
			return nil, validationError("invalid binding_id: " + strings.Join(errs, "; "))
		}
		parts = append(parts, "kubepilot.io/binding-id="+params.BindingID)
	}
	if params.LabelSelector != "" {
		sel, err := labels.Parse(params.LabelSelector)
		if err != nil {
			return nil, validationError("invalid label_selector: " + err.Error())
		}
		if str := sel.String(); str != "" {
			parts = append(parts, str)
		}
	}
	selectorStr := strings.Join(parts, ",")
	selector, err := labels.Parse(selectorStr)
	if err != nil {
		return nil, validationError("invalid label selector: " + err.Error())
	}

	dyn, err := s.dynamic()
	if err != nil {
		return nil, err
	}

	items := make([]*unstructured.Unstructured, 0)
	for _, kind := range kinds {
		gvr, _, _ := resourceGVR(kind)
		opts := metav1.ListOptions{LabelSelector: selectorStr, Limit: 500}
		for {
			list, err := dyn.Resource(gvr).Namespace(params.Namespace).List(ctx, opts)
			if err != nil {
				return nil, err
			}
			for i := range list.Items {
				item := list.Items[i].DeepCopy()
				if selector.Matches(labels.Set(item.GetLabels())) {
					items = append(items, item)
				}
			}
			if list.GetContinue() == "" {
				break
			}
			opts.Continue = list.GetContinue()
		}
	}

	return &ManagedResourceListResponse{
		Items: items,
		Count: len(items),
	}, nil
}

func (s *Service) DeleteManagedResources(ctx context.Context, req DeleteResourcesRequest) (*DeleteResourcesResponse, error) {
	if len(req.Items) < 1 || len(req.Items) > 100 {
		return nil, validationError("items must contain 1..100 entries")
	}
	dyn, err := s.dynamic()
	if err != nil {
		return nil, err
	}

	type deleteEntry struct {
		ref    DeleteResourceRef
		gvr    schema.GroupVersionResource
		uid    types.UID
		exists bool
	}
	entries := make([]deleteEntry, 0, len(req.Items))

	// Phase 1: verify ownership of every existing object before deleting anything.
	for _, ref := range req.Items {
		gvr, _, ok := resourceGVR(ref.Kind)
		if !ok {
			return nil, validationError("unsupported kind: " + ref.Kind)
		}
		if ref.Namespace == "" || ref.Name == "" {
			return nil, validationError("namespace and name are required")
		}
		obj, getErr := dyn.Resource(gvr).Namespace(ref.Namespace).Get(ctx, ref.Name, metav1.GetOptions{})
		if getErr != nil {
			if apierrors.IsNotFound(getErr) {
				entries = append(entries, deleteEntry{ref: ref, gvr: gvr, exists: false})
				continue
			}
			return nil, getErr
		}
		if obj.GetLabels()[managedByLabelKey] != managedByLabelValue || (ref.Kind == "Service" && isBuiltinService(ref.Namespace, ref.Name)) {
			return nil, forbiddenResourceError("refuse to delete non-managed resource " + ref.Kind + "/" + ref.Namespace + "/" + ref.Name)
		}
		entries = append(entries, deleteEntry{ref: ref, gvr: gvr, uid: obj.GetUID(), exists: true})
	}

	results := make([]DeleteResourceResult, 0, len(entries))
	deletedCount := 0
	for _, e := range entries {
		res := DeleteResourceResult{Kind: e.ref.Kind, Namespace: e.ref.Namespace, Name: e.ref.Name}
		if !e.exists {
			res.Deleted = false
			res.NotFound = true
			results = append(results, res)
			continue
		}
		delOpts := deleteOptionsWithUID(e.uid)
		err := dyn.Resource(e.gvr).Namespace(e.ref.Namespace).Delete(ctx, e.ref.Name, delOpts)
		if err != nil {
			if apierrors.IsNotFound(err) {
				res.Deleted = false
				res.NotFound = true
				results = append(results, res)
				continue
			}
			return nil, err
		}
		res.Deleted = true
		res.NotFound = false
		deletedCount++
		results = append(results, res)
	}

	return &DeleteResourcesResponse{
		Results:      results,
		DeletedCount: deletedCount,
	}, nil
}

func deleteOptionsWithUID(uid types.UID) metav1.DeleteOptions {
	delOpts := metav1.DeleteOptions{}
	if uid != "" {
		uidCopy := uid
		delOpts.Preconditions = &metav1.Preconditions{UID: &uidCopy}
	}
	return delOpts
}
