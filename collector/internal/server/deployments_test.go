package server

import (
	"context"
	"net/http"
	"testing"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/resource"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	k8stesting "k8s.io/client-go/testing"
)

func baseDeployment() *appsv1.Deployment {
	replicas := int32(2)
	ts := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	return &appsv1.Deployment{
		ObjectMeta: metav1.ObjectMeta{
			Name:              "web",
			Namespace:         "kubepilot",
			UID:               types.UID("dep-uid-1"),
			ResourceVersion:   "42",
			CreationTimestamp: metav1.Time{Time: ts},
			Labels:            map[string]string{"app": "web", "team": "core"},
		},
		Spec: appsv1.DeploymentSpec{
			Replicas: &replicas,
			Selector: &metav1.LabelSelector{MatchLabels: map[string]string{"app": "web"}},
			Template: corev1.PodTemplateSpec{
				ObjectMeta: metav1.ObjectMeta{Labels: map[string]string{"app": "web"}},
				Spec: corev1.PodSpec{
					Containers: []corev1.Container{
						{
							Name:  "web",
							Image: "nginx:1",
							Ports: []corev1.ContainerPort{{ContainerPort: 8080}},
							Resources: corev1.ResourceRequirements{
								Requests: corev1.ResourceList{corev1.ResourceCPU: resource.MustParse("100m")},
								Limits:   corev1.ResourceList{corev1.ResourceCPU: resource.MustParse("500m")},
							},
						},
						{Name: "sidecar", Image: "side:1"},
					},
					NodeSelector: map[string]string{"disk": "ssd"},
					Tolerations: []corev1.Toleration{
						{Key: "dedicated", Operator: corev1.TolerationOpEqual, Value: "gpu", Effect: corev1.TaintEffectNoExecute},
					},
				},
			},
		},
		Status: appsv1.DeploymentStatus{
			Replicas:          2,
			ReadyReplicas:     1,
			AvailableReplicas: 1,
			UpdatedReplicas:   2,
			Conditions: []appsv1.DeploymentCondition{
				{Type: appsv1.DeploymentAvailable, Status: corev1.ConditionTrue, Reason: "MinimumReplicasAvailable", Message: "ok"},
			},
		},
	}
}

func TestDeploymentGetAndList(t *testing.T) {
	dep := baseDeployment()
	cs := fakeClientSet(dep)
	h, _ := newTestServer(t, cs, nil, "")

	rec := doReq(h, http.MethodGet, "/internal/v1/deployments/kubepilot/web", "")
	if rec.Code != 200 {
		t.Fatalf("status=%d body=%s", rec.Code, rec.Body.String())
	}
	m := decodeMap(t, rec)
	wantKeys := []string{"metadata", "resource_version", "spec", "status", "replicas", "selector", "pod_template", "container_info", "resources", "conditions"}
	// Prompt lists 10 top-level fields (metadata, resource_version, spec, status, replicas, selector, pod_template, container_info, resources, conditions)
	if len(m) != len(wantKeys) {
		t.Fatalf("DeploymentInfo top-level keys count = %d (%v), want %d", len(m), keysOf(m), len(wantKeys))
	}
	for _, k := range wantKeys {
		if _, ok := m[k]; !ok {
			t.Fatalf("missing top-level key %q", k)
		}
	}
	if m["resource_version"] != "42" || m["replicas"] != float64(2) {
		t.Fatalf("unexpected rv/replicas: %v", m)
	}
	pt := m["pod_template"].(map[string]any)
	sched := pt["scheduling"].(map[string]any)
	if sched["node_affinity"] != nil {
		t.Fatalf("node_affinity should be null: %v", sched)
	}
	tols := sched["tolerations"].([]any)
	if len(tols) != 1 || tols[0].(map[string]any)["toleration_seconds"] != nil {
		t.Fatalf("tolerations mismatch: %v", tols)
	}
	// Default toleration from K8s defaults: here explicit Equal. Check operator and fields exist
	if _, ok := tols[0].(map[string]any)["toleration_seconds"]; !ok {
		t.Fatal("toleration_seconds key missing")
	}
	resources := m["resources"].(map[string]any)
	if resources["requests"].(map[string]any)["cpu"] != "100m" {
		t.Fatalf("resources mismatch: %v", resources)
	}
	// container_info has 2 containers, ports int array
	ci := m["container_info"].([]any)
	if len(ci) != 2 || ci[1].(map[string]any)["ports"].([]any) == nil || len(ci[1].(map[string]any)["ports"].([]any)) != 0 {
		t.Fatalf("container_info ports mismatch: %v", ci)
	}

	// List with selectors
	recList := doReq(h, http.MethodGet, "/internal/v1/deployments?namespace=kubepilot&name=web&label_selector=team%3Dcore", "")
	if recList.Code != 200 {
		t.Fatalf("list status=%d body=%s", recList.Code, recList.Body.String())
	}
	listActions := findActions(cs, "list", "deployments")
	la := listActions[len(listActions)-1].(k8stesting.ListAction)
	if got := la.GetListRestrictions().Fields.String(); got != "metadata.name=web" {
		t.Fatalf("field selector = %q", got)
	}
	if got := la.GetListRestrictions().Labels.String(); got != "team=core" {
		t.Fatalf("label selector = %q", got)
	}
	lm := decodeMap(t, recList)
	if len(lm["items"].([]any)) != 1 {
		t.Fatalf("items mismatch: %s", recList.Body.String())
	}
	summary := lm["items"].([]any)[0].(map[string]any)
	if summary["image"] != "nginx:1" || summary["uid"] != "dep-uid-1" || summary["created_at"] != "2026-01-01T00:00:00Z" {
		t.Fatalf("summary mismatch: %v", summary)
	}
	cond := summary["conditions"].([]any)[0].(map[string]any)
	if cond["last_update_time"] != nil || cond["reason"] != "MinimumReplicasAvailable" {
		t.Fatalf("condition mismatch: %v", cond)
	}

	// Empty list -> items: [] (not null)
	csEmpty := fakeClientSet()
	hEmpty, _ := newTestServer(t, csEmpty, nil, "")
	recEmpty := doReq(hEmpty, http.MethodGet, "/internal/v1/deployments?namespace=other", "")
	assertJSONEqual(t, recEmpty.Body.Bytes(), `{"items":[]}`)
}

func TestCreateDeploymentBody(t *testing.T) {
	cs := fakeClientSet()
	h, _ := newTestServer(t, cs, nil, "")

	body := `{
		"name": "ml-svc",
		"namespace": "kubepilot",
		"container_name": "main",
		"image": "registry.example.com/ml:1.0",
		"container_port": 8000,
		"labels": {"team": "ml", "app": "will-be-overridden"},
		"requests": {"cpu": "250m"},
		"limits": {},
		"scheduling": {
			"node_selector": {"disk": "ssd"},
			"node_affinity": {
				"required": [{"match_expressions": [{"key": "zone", "operator": "In", "values": ["z1"]}], "match_fields": []}],
				"preferred": [{"weight": 50, "preference": {"match_expressions": [{"key": "zone", "operator": "Exists", "values": []}]}}]
			},
			"tolerations": [{"key": "", "operator": "Exists", "value": "", "effect": "NoSchedule"}]
		}
	}`
	rec := doReq(h, http.MethodPost, "/internal/v1/deployments", body)
	if rec.Code != 200 {
		t.Fatalf("create status=%d body=%s", rec.Code, rec.Body.String())
	}

	created, err := cs.AppsV1().Deployments("kubepilot").Get(context.Background(), "ml-svc", metav1.GetOptions{})
	if err != nil {
		t.Fatalf("get created deployment: %v", err)
	}
	if created.Labels["app"] != "ml-svc" || created.Labels["team"] != "ml" {
		t.Fatalf("metadata labels = %v", created.Labels)
	}
	if len(created.Spec.Template.Labels) != 1 || created.Spec.Template.Labels["app"] != "ml-svc" {
		t.Fatalf("template labels must only be app=name: %v", created.Spec.Template.Labels)
	}
	if created.Spec.Selector.MatchLabels["app"] != "ml-svc" {
		t.Fatalf("selector = %v", created.Spec.Selector.MatchLabels)
	}
	if created.Spec.Strategy.Type != appsv1.RollingUpdateDeploymentStrategyType {
		t.Fatalf("strategy = %v", created.Spec.Strategy.Type)
	}
	if created.Spec.Replicas == nil || *created.Spec.Replicas != 1 {
		t.Fatalf("default replicas should be 1, got %v", created.Spec.Replicas)
	}
	c := created.Spec.Template.Spec.Containers[0]
	if len(c.Ports) != 1 || c.Ports[0].ContainerPort != 8000 {
		t.Fatalf("container ports = %v", c.Ports)
	}
	cpuReq := c.Resources.Requests[corev1.ResourceCPU]
	if cpuReq.String() != "250m" || c.Resources.Limits != nil {
		t.Fatalf("resources = %+v (limits must be nil for empty map)", c.Resources)
	}
	ps := created.Spec.Template.Spec
	if ps.NodeSelector["disk"] != "ssd" {
		t.Fatalf("node selector = %v", ps.NodeSelector)
	}
	if ps.Affinity == nil || ps.Affinity.NodeAffinity == nil {
		t.Fatalf("affinity missing: %+v", ps.Affinity)
	}
	na := ps.Affinity.NodeAffinity
	if na.RequiredDuringSchedulingIgnoredDuringExecution == nil || len(na.RequiredDuringSchedulingIgnoredDuringExecution.NodeSelectorTerms) != 1 {
		t.Fatalf("required affinity = %+v", na.RequiredDuringSchedulingIgnoredDuringExecution)
	}
	reqTerm := na.RequiredDuringSchedulingIgnoredDuringExecution.NodeSelectorTerms[0]
	if reqTerm.MatchFields != nil || reqTerm.MatchExpressions[0].Values[0] != "z1" {
		t.Fatalf("term conversion mismatch: %+v", reqTerm)
	}
	if len(na.PreferredDuringSchedulingIgnoredDuringExecution) != 1 || na.PreferredDuringSchedulingIgnoredDuringExecution[0].Preference.MatchExpressions[0].Values != nil {
		t.Fatalf("preferred affinity mismatch: %+v", na.PreferredDuringSchedulingIgnoredDuringExecution)
	}
	if len(ps.Tolerations) != 1 || ps.Tolerations[0].Key != "" || ps.Tolerations[0].Operator != corev1.TolerationOpExists {
		t.Fatalf("tolerations conversion mismatch: %+v", ps.Tolerations)
	}

	m := decodeMap(t, rec)
	if m["metadata"].(map[string]any)["labels"].(map[string]any)["team"] != "ml" {
		t.Fatalf("response metadata labels: %v", m["metadata"])
	}
	if m["pod_template"].(map[string]any)["labels"].(map[string]any)["team"] != nil {
		t.Fatal("response template labels must not include team")
	}
	if m["pod_template"].(map[string]any)["scheduling"].(map[string]any)["tolerations"].([]any)[0].(map[string]any)["key"] != "" {
		t.Fatal("response toleration key should be empty string")
	}

	// container_port nil -> Ports empty slice in response and nil in spec
	bodyNoPort := `{"name":"np","namespace":"kubepilot","container_name":"c","image":"nginx:1","container_port":null}`
	recNP := doReq(h, http.MethodPost, "/internal/v1/deployments", bodyNoPort)
	if recNP.Code != 200 {
		t.Fatalf("create no-port failed: %s", recNP.Body.String())
	}
	depNP, _ := cs.AppsV1().Deployments("kubepilot").Get(context.Background(), "np", metav1.GetOptions{})
	if depNP.Spec.Template.Spec.Containers[0].Ports != nil {
		t.Fatalf("ports should be nil, got %v", depNP.Spec.Template.Spec.Containers[0].Ports)
	}
	schedNP := decodeMap(t, recNP)["pod_template"].(map[string]any)["scheduling"].(map[string]any)
	assertRawEqual(t, mustMarshal(t, schedNP["node_selector"]), `{}`)
	assertRawEqual(t, mustMarshal(t, schedNP["tolerations"]), `[]`)

	// Invalid JSON -> 422
	recBad := doReq(h, http.MethodPost, "/internal/v1/deployments", `{bad`)
	if recBad.Code != http.StatusUnprocessableEntity {
		t.Fatalf("bad create JSON status = %d, want 422", recBad.Code)
	}
	assertJSONEqual(t, recBad.Body.Bytes(), `{"code":"kubernetes_error","status_code":422,"outcome_unknown":false}`)
}

func TestPatchDeploymentConflictAndExplicitFields(t *testing.T) {
	cs := fakeClientSet(baseDeployment())
	h, _ := newTestServer(t, cs, nil, "")

	// Conflict: wrong resource_version -> 409 and zero Patch calls
	recConflict := doReq(h, http.MethodPatch, "/internal/v1/deployments/kubepilot/web", `{"resource_version":"41","image":"nginx:2"}`)
	if recConflict.Code != http.StatusConflict {
		t.Fatalf("conflict status = %d, want 409 body=%s", recConflict.Code, recConflict.Body.String())
	}
	assertJSONEqual(t, recConflict.Body.Bytes(), `{"code":"kubernetes_error","status_code":409,"outcome_unknown":false}`)
	for _, a := range cs.Actions() {
		if a.GetVerb() == "patch" {
			t.Fatalf("Patch must not be called on conflict; actions=%v", cs.Actions())
		}
	}

	// Explicit fields: image + requests={} only; limits and sidecar untouched
	rec := doReq(h, http.MethodPatch, "/internal/v1/deployments/kubepilot/web", `{"resource_version":"42","image":"nginx:2","requests":{}}`)
	if rec.Code != 200 {
		t.Fatalf("patch status=%d body=%s", rec.Code, rec.Body.String())
	}
	patchActions := findActions(cs, "patch", "deployments")
	if len(patchActions) != 1 {
		t.Fatalf("expected 1 patch call, got %d", len(patchActions))
	}
	pa := patchActions[0].(k8stesting.PatchAction)
	if pa.GetPatchType() != types.StrategicMergePatchType {
		t.Fatalf("patch type = %v, want StrategicMergePatchType", pa.GetPatchType())
	}
	assertJSONEqual(t, pa.GetPatch(), `{"metadata":{"resourceVersion":"42"},"spec":{"template":{"spec":{"containers":[{"name":"web","image":"nginx:2","resources":{"requests":null}}]}}}}`)

	updated, _ := cs.AppsV1().Deployments("kubepilot").Get(context.Background(), "web", metav1.GetOptions{})
	if updated.Spec.Template.Spec.Containers[0].Image != "nginx:2" {
		t.Fatalf("fake patch image not applied: %s", updated.Spec.Template.Spec.Containers[0].Image)
	}
	if len(updated.Spec.Template.Spec.Containers[0].Resources.Requests) != 0 || updated.Spec.Template.Spec.Containers[0].Resources.Limits == nil {
		t.Fatalf("requests should be cleared and limits preserved: %+v", updated.Spec.Template.Spec.Containers[0].Resources)
	}

	// Replicas only -> spec only has replicas
	patchActionsBefore := len(findActions(cs, "patch", "deployments"))
	recRep := doReq(h, http.MethodPatch, "/internal/v1/deployments/kubepilot/web", `{"resource_version":"42","replicas":5}`)
	if recRep.Code != 200 {
		t.Fatalf("replicas patch failed: %s", recRep.Body.String())
	}
	paRep := findActions(cs, "patch", "deployments")[patchActionsBefore].(k8stesting.PatchAction)
	assertJSONEqual(t, paRep.GetPatch(), `{"metadata":{"resourceVersion":"42"},"spec":{"replicas":5}}`)

	// Unknown keys ignored (model_fields_set only handles known keys)
	recUnk := doReq(h, http.MethodPatch, "/internal/v1/deployments/kubepilot/web", `{"resource_version":"42","labels":{"x":"y"},"container_name":"evil"}`)
	if recUnk.Code != 200 {
		t.Fatalf("unknown fields patch failed: %s", recUnk.Body.String())
	}
	paUnk := findActions(cs, "patch", "deployments")[patchActionsBefore+1].(k8stesting.PatchAction)
	assertJSONEqual(t, paUnk.GetPatch(), `{"metadata":{"resourceVersion":"42"},"spec":{}}`)
}

func TestPatchDeploymentScheduling(t *testing.T) {
	cases := []struct {
		name        string
		schedJSON   string
		wantSpecSub string
	}{
		{
			name:        "null scheduling resets",
			schedJSON:   `null`,
			wantSpecSub: `"template":{"spec":{"affinity":{"nodeAffinity":null},"nodeSelector":null,"tolerations":[]}}`,
		},
		{
			name:        "empty object touches nothing",
			schedJSON:   `{}`,
			wantSpecSub: ``,
		},
		{
			name:        "node_selector empty map -> nil",
			schedJSON:   `{"node_selector":{}}`,
			wantSpecSub: `"template":{"spec":{"nodeSelector":null}}`,
		},
		{
			name:        "tolerations replace and raw strings",
			schedJSON:   `{"tolerations":[{"key":"dedicated","value":"gpu","effect":"NoSchedule"},{"operator":"Exists","effect":"NoExecute","toleration_seconds":30}]}`,
			wantSpecSub: `"template":{"spec":{"tolerations":[{"effect":"NoSchedule","key":"dedicated","operator":"Equal","value":"gpu"},{"effect":"NoExecute","key":"","operator":"Exists","tolerationSeconds":30}]}}`,
		},
		{
			name:        "node_affinity empty object",
			schedJSON:   `{"node_affinity":{}}`,
			wantSpecSub: `"template":{"spec":{"affinity":{"nodeAffinity":null}}}`,
		},
		{
			name:        "node_affinity null",
			schedJSON:   `{"node_affinity":null}`,
			wantSpecSub: `"template":{"spec":{"affinity":{"nodeAffinity":null}}}`,
		},
		{
			name:        "required and preferred empty arrays",
			schedJSON:   `{"node_affinity":{"required":[],"preferred":[]}}`,
			wantSpecSub: `"template":{"spec":{"affinity":{"nodeAffinity":{"preferredDuringSchedulingIgnoredDuringExecution":[],"requiredDuringSchedulingIgnoredDuringExecution":null}}}}`,
		},
		{
			name:        "required non-empty and preferred absent",
			schedJSON:   `{"node_affinity":{"required":[{"match_expressions":[{"key":"zone","operator":"In","values":["a"]}]}]}}`,
			wantSpecSub: `"template":{"spec":{"affinity":{"nodeAffinity":{"requiredDuringSchedulingIgnoredDuringExecution":{"nodeSelectorTerms":[{"matchExpressions":[{"key":"zone","operator":"In","values":["a"]}],"matchFields":null}]}}}}}`,
		},
		{
			name:        "node_affinity only weight preference term with nil values",
			schedJSON:   `{"node_affinity":{"preferred":[{"weight":10,"preference":{"match_fields":[{"key":"metadata.name","operator":"In","values":["n1"]}]}}]}}`,
			wantSpecSub: `"template":{"spec":{"affinity":{"nodeAffinity":{"preferredDuringSchedulingIgnoredDuringExecution":[{"preference":{"matchExpressions":null,"matchFields":[{"key":"metadata.name","operator":"In","values":["n1"]}]},"weight":10}]}}}}`,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cs := fakeClientSet(baseDeployment())
			h, _ := newTestServer(t, cs, nil, "")
			body := `{"resource_version":"42","scheduling":` + tc.schedJSON + `}`
			rec := doReq(h, http.MethodPatch, "/internal/v1/deployments/kubepilot/web", body)
			if rec.Code != 200 {
				t.Fatalf("status=%d body=%s", rec.Code, rec.Body.String())
			}
			pas := findActions(cs, "patch", "deployments")
			if len(pas) != 1 {
				t.Fatalf("expected 1 patch, got %d", len(pas))
			}
			rawPatch := string(pas[0].(k8stesting.PatchAction).GetPatch())
			want := `{"metadata":{"resourceVersion":"42"},"spec":{` + tc.wantSpecSub + `}}`
			assertJSONEqual(t, []byte(rawPatch), want)
		})
	}
}

func TestPatchDeploymentEdgeCases(t *testing.T) {
	// Bad JSON -> 422
	cs := fakeClientSet(baseDeployment())
	h, _ := newTestServer(t, cs, nil, "")
	recBad := doReq(h, http.MethodPatch, "/internal/v1/deployments/kubepilot/web", `{"resource_version":`)
	if recBad.Code != 422 {
		t.Fatalf("bad patch json status = %d, want 422", recBad.Code)
	}
	assertJSONEqual(t, recBad.Body.Bytes(), `{"code":"kubernetes_error","status_code":422,"outcome_unknown":false}`)

	// Deployment with no containers -> 422 without patch call
	noCont := baseDeployment()
	noCont.Spec.Template.Spec.Containers = nil
	cs2 := fakeClientSet(noCont)
	h2, _ := newTestServer(t, cs2, nil, "")
	recNoCont := doReq(h2, http.MethodPatch, "/internal/v1/deployments/kubepilot/web", `{"resource_version":"42","image":"x:1"}`)
	if recNoCont.Code != 422 {
		t.Fatalf("no-container patch status = %d, want 422 body=%s", recNoCont.Code, recNoCont.Body.String())
	}
	assertJSONEqual(t, recNoCont.Body.Bytes(), `{"code":"kubernetes_error","status_code":422,"outcome_unknown":false}`)
	if len(findActions(cs2, "patch", "deployments")) != 0 {
		t.Fatal("patch must not be invoked when deployment has no containers")
	}
}

func TestDeleteDeployment(t *testing.T) {
	cs := fakeClientSet(baseDeployment())
	h, _ := newTestServer(t, cs, nil, "")
	rec := doReq(h, http.MethodDelete, "/internal/v1/deployments/kubepilot/web", "")
	if rec.Code != 200 {
		t.Fatalf("delete status=%d body=%s", rec.Code, rec.Body.String())
	}
	assertJSONEqual(t, rec.Body.Bytes(), `{"deleted":true}`)

	rec404 := doReq(h, http.MethodDelete, "/internal/v1/deployments/kubepilot/missing", "")
	if rec404.Code != 404 {
		t.Fatalf("delete missing status=%d, want 404", rec404.Code)
	}
	assertJSONEqual(t, rec404.Body.Bytes(), `{"code":"kubernetes_error","status_code":404,"outcome_unknown":false}`)
}

func findActions(cs *fakeClientsetType, verb, resource string) []k8stesting.Action {
	out := make([]k8stesting.Action, 0)
	for _, a := range cs.Actions() {
		if a.GetVerb() == verb && a.GetResource().Resource == resource {
			out = append(out, a)
		}
	}
	return out
}

func keysOf(m map[string]any) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	return keys
}
