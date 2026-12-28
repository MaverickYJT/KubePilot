package k8s

import (
	"bytes"
	"context"
	"encoding/json"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/resource"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
)

type DeploymentListParams struct {
	Namespace     string
	Name          string
	LabelSelector string
}

func (s *Service) ListDeployments(ctx context.Context, p DeploymentListParams) (*DeploymentListResponse, error) {
	opts := metav1.ListOptions{LabelSelector: p.LabelSelector}
	if p.Name != "" {
		opts.FieldSelector = "metadata.name=" + p.Name
	}
	var (
		list *appsv1.DeploymentList
		err  error
	)
	if p.Namespace != "" {
		list, err = s.Clientset.AppsV1().Deployments(p.Namespace).List(ctx, opts)
	} else {
		list, err = s.Clientset.AppsV1().Deployments("").List(ctx, opts)
	}
	if err != nil {
		return nil, err
	}
	items := make([]DeploymentSummary, 0, len(list.Items))
	for i := range list.Items {
		items = append(items, deploymentSummary(&list.Items[i]))
	}
	return &DeploymentListResponse{Items: items}, nil
}

func (s *Service) GetDeployment(ctx context.Context, namespace, name string) (*DeploymentInfo, error) {
	d, err := s.Clientset.AppsV1().Deployments(namespace).Get(ctx, name, metav1.GetOptions{})
	if err != nil {
		return nil, err
	}
	info := deploymentInfo(d)
	return &info, nil
}

func (s *Service) CreateDeployment(ctx context.Context, req DeploymentCreateRequest) (*DeploymentInfo, error) {
	replicas := int32(1)
	if req.Replicas != nil {
		replicas = *req.Replicas
	}
	requests, err := toResourceList(req.Requests)
	if err != nil {
		return nil, ErrInvalid("invalid requests quantity: " + err.Error())
	}
	limits, err := toResourceList(req.Limits)
	if err != nil {
		return nil, ErrInvalid("invalid limits quantity: " + err.Error())
	}

	labels := stringMap(req.Labels)
	labels["app"] = req.Name

	var ports []corev1.ContainerPort
	if req.ContainerPort != nil {
		ports = []corev1.ContainerPort{{ContainerPort: *req.ContainerPort}}
	}
	nodeSelector, affinity, tolerations := schedulingToPodSpec(req.Scheduling)

	dep := &appsv1.Deployment{
		ObjectMeta: metav1.ObjectMeta{
			Name:      req.Name,
			Namespace: req.Namespace,
			Labels:    labels,
		},
		Spec: appsv1.DeploymentSpec{
			Replicas: &replicas,
			Strategy: appsv1.DeploymentStrategy{Type: appsv1.RollingUpdateDeploymentStrategyType},
			Selector: &metav1.LabelSelector{MatchLabels: map[string]string{"app": req.Name}},
			Template: corev1.PodTemplateSpec{
				ObjectMeta: metav1.ObjectMeta{Labels: map[string]string{"app": req.Name}},
				Spec: corev1.PodSpec{
					Containers: []corev1.Container{
						{
							Name:  req.ContainerName,
							Image: req.Image,
							Ports: ports,
							Resources: corev1.ResourceRequirements{
								Requests: requests,
								Limits:   limits,
							},
						},
					},
					NodeSelector: nodeSelector,
					Affinity:     affinity,
					Tolerations:  tolerations,
				},
			},
		},
	}
	created, err := s.Clientset.AppsV1().Deployments(req.Namespace).Create(ctx, dep, metav1.CreateOptions{})
	if err != nil {
		return nil, err
	}
	info := deploymentInfo(created)
	return &info, nil
}

func (s *Service) DeleteDeployment(ctx context.Context, namespace, name string) error {
	return s.Clientset.AppsV1().Deployments(namespace).Delete(ctx, name, metav1.DeleteOptions{})
}

func (s *Service) PatchDeployment(ctx context.Context, namespace, name string, body []byte) (*DeploymentInfo, error) {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(body, &raw); err != nil || raw == nil {
		return nil, ErrInvalid("invalid JSON body")
	}
	rvRaw, ok := raw["resource_version"]
	if !ok {
		return nil, ErrInvalid("resource_version is required")
	}
	var rv string
	if err := json.Unmarshal(rvRaw, &rv); err != nil {
		return nil, ErrInvalid("resource_version must be a string")
	}

	current, err := s.Clientset.AppsV1().Deployments(namespace).Get(ctx, name, metav1.GetOptions{})
	if err != nil {
		return nil, err
	}
	if rv != current.ResourceVersion {
		return nil, ErrConflict()
	}

	specPatch := map[string]any{}
	if v, ok := raw["replicas"]; ok {
		specPatch["replicas"] = decodeRaw(v)
	}

	_, hasImage := raw["image"]
	reqRaw, hasRequests := raw["requests"]
	limRaw, hasLimits := raw["limits"]
	podSpecPatch := map[string]any{}

	if hasImage || hasRequests || hasLimits {
		if len(current.Spec.Template.Spec.Containers) == 0 {
			return nil, ErrInvalid("deployment has no containers")
		}
		container := current.Spec.Template.Spec.Containers[0]
		containerPatch := map[string]any{"name": container.Name}
		if hasImage {
			containerPatch["image"] = decodeRaw(raw["image"])
		}
		if hasRequests || hasLimits {
			resourcesPatch := map[string]any{}
			if hasRequests {
				resourcesPatch["requests"] = mapOrNil(decodeRaw(reqRaw))
			}
			if hasLimits {
				resourcesPatch["limits"] = mapOrNil(decodeRaw(limRaw))
			}
			containerPatch["resources"] = resourcesPatch
		}
		podSpecPatch["containers"] = []any{containerPatch}
	}

	if schedRaw, ok := raw["scheduling"]; ok {
		schedPatch, err := schedulingPatchFromRaw(schedRaw)
		if err != nil {
			return nil, err
		}
		for k, v := range schedPatch {
			podSpecPatch[k] = v
		}
	}

	if len(podSpecPatch) > 0 {
		specPatch["template"] = map[string]any{"spec": podSpecPatch}
	}
	patch := map[string]any{
		"metadata": map[string]any{"resourceVersion": rv},
		"spec":     specPatch,
	}
	patchBytes, err := json.Marshal(patch)
	if err != nil {
		return nil, ErrInvalid("failed to encode patch")
	}

	updated, err := s.Clientset.AppsV1().Deployments(namespace).Patch(ctx, name, types.StrategicMergePatchType, patchBytes, metav1.PatchOptions{})
	if err != nil {
		return nil, err
	}
	info := deploymentInfo(updated)
	return &info, nil
}

func schedulingPatchFromRaw(raw json.RawMessage) (map[string]any, error) {
	if string(bytes.TrimSpace(raw)) == "null" {
		return map[string]any{
			"nodeSelector": nil,
			"affinity":     map[string]any{"nodeAffinity": nil},
			"tolerations":  []any{},
		}, nil
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(raw, &fields); err != nil || fields == nil {
		return nil, ErrInvalid("invalid scheduling field")
	}
	patch := map[string]any{}
	if nsRaw, ok := fields["node_selector"]; ok {
		patch["nodeSelector"] = mapOrNil(decodeRaw(nsRaw))
	}
	if tolRaw, ok := fields["tolerations"]; ok {
		var tols []struct {
			Key               *string `json:"key"`
			Operator          *string `json:"operator"`
			Value             *string `json:"value"`
			Effect            *string `json:"effect"`
			TolerationSeconds *int64  `json:"toleration_seconds"`
		}
		if err := json.Unmarshal(tolRaw, &tols); err != nil {
			return nil, ErrInvalid("invalid tolerations")
		}
		// tolerations 在 PodSpec 中无 patchStrategy，属于原子列表：直接传列表即整体替换，
		// 不能塞入 {"$patch":"replace"} 元素（会被 K8s 当作 Toleration 字段校验而 422）。
		list := make([]any, 0, len(tols))
		for _, t := range tols {
			m := map[string]any{
				"key":      strDefault(t.Key, ""),
				"operator": strDefault(t.Operator, "Equal"),
			}
			if t.Value != nil {
				m["value"] = *t.Value
			}
			if t.Effect != nil && *t.Effect != "" {
				m["effect"] = *t.Effect
			}
			if t.TolerationSeconds != nil {
				m["tolerationSeconds"] = *t.TolerationSeconds
			}
			list = append(list, m)
		}
		patch["tolerations"] = list
	}
	if affRaw, ok := fields["node_affinity"]; ok {
		if string(bytes.TrimSpace(affRaw)) == "null" {
			patch["affinity"] = map[string]any{"nodeAffinity": nil}
		} else {
			var affFields map[string]json.RawMessage
			if err := json.Unmarshal(affRaw, &affFields); err != nil || affFields == nil {
				return nil, ErrInvalid("invalid node_affinity")
			}
			if len(affFields) == 0 {
				patch["affinity"] = map[string]any{"nodeAffinity": nil}
			} else {
				naPatch := map[string]any{}
				if reqRaw, ok := affFields["required"]; ok {
					if string(bytes.TrimSpace(reqRaw)) == "null" {
						naPatch["requiredDuringSchedulingIgnoredDuringExecution"] = nil
					} else {
						var terms []NodeSelectorTerm
						if err := json.Unmarshal(reqRaw, &terms); err != nil {
							return nil, ErrInvalid("invalid required node affinity")
						}
						if len(terms) == 0 {
							naPatch["requiredDuringSchedulingIgnoredDuringExecution"] = nil
						} else {
							termPatches := make([]any, 0, len(terms))
							for _, t := range terms {
								termPatches = append(termPatches, termPatchMap(t))
							}
							naPatch["requiredDuringSchedulingIgnoredDuringExecution"] = map[string]any{"nodeSelectorTerms": termPatches}
						}
					}
				}
				if prefRaw, ok := affFields["preferred"]; ok {
					prefs := []PreferredNodeSelectorTerm{}
					if string(bytes.TrimSpace(prefRaw)) != "null" {
						if err := json.Unmarshal(prefRaw, &prefs); err != nil {
							return nil, ErrInvalid("invalid preferred node affinity")
						}
					}
					prefPatches := make([]any, 0, len(prefs))
					for _, p := range prefs {
						prefPatches = append(prefPatches, map[string]any{"weight": p.Weight, "preference": termPatchMap(p.Preference)})
					}
					naPatch["preferredDuringSchedulingIgnoredDuringExecution"] = prefPatches
				}
				patch["affinity"] = map[string]any{"nodeAffinity": naPatch}
			}
		}
	}
	return patch, nil
}

func termPatchMap(t NodeSelectorTerm) map[string]any {
	var me any
	if len(t.MatchExpressions) > 0 {
		arr := make([]any, 0, len(t.MatchExpressions))
		for _, r := range t.MatchExpressions {
			arr = append(arr, reqPatchMap(r))
		}
		me = arr
	}
	var mf any
	if len(t.MatchFields) > 0 {
		arr := make([]any, 0, len(t.MatchFields))
		for _, r := range t.MatchFields {
			arr = append(arr, reqPatchMap(r))
		}
		mf = arr
	}
	return map[string]any{"matchExpressions": me, "matchFields": mf}
}

func reqPatchMap(r NodeSelectorRequirement) map[string]any {
	var values any
	if len(r.Values) > 0 {
		values = r.Values
	}
	return map[string]any{"key": r.Key, "operator": r.Operator, "values": values}
}

func decodeRaw(raw json.RawMessage) any {
	var v any
	_ = json.Unmarshal(raw, &v)
	return v
}

func mapOrNil(v any) any {
	if m, ok := v.(map[string]any); ok && len(m) == 0 {
		return nil
	}
	return v
}

func strDefault(s *string, def string) string {
	if s == nil {
		return def
	}
	return *s
}

func toResourceList(m map[string]string) (corev1.ResourceList, error) {
	if len(m) == 0 {
		return nil, nil
	}
	out := make(corev1.ResourceList, len(m))
	for k, v := range m {
		q, err := resource.ParseQuantity(v)
		if err != nil {
			return nil, err
		}
		out[corev1.ResourceName(k)] = q
	}
	return out, nil
}
