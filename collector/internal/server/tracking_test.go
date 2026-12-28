package server

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/resource"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	k8stesting "k8s.io/client-go/testing"
)

func ownerRef(uid string, controller bool) metav1.OwnerReference {
	c := controller
	return metav1.OwnerReference{APIVersion: "apps/v1", Kind: "ReplicaSet", Name: "owner-" + uid, UID: types.UID(uid), Controller: &c}
}

func TestTrackingSnapshot(t *testing.T) {
	ns := "kubepilot"
	now := time.Date(2026, 4, 1, 12, 0, 0, 0, time.UTC)
	dep := &appsv1.Deployment{
		ObjectMeta: metav1.ObjectMeta{Name: "web", Namespace: ns, UID: types.UID("dep-uid"), CreationTimestamp: metav1.Time{Time: now.Add(-time.Hour)}},
		Spec:       appsv1.DeploymentSpec{Replicas: ptrI32(2)},
		Status:     appsv1.DeploymentStatus{Replicas: 2, ReadyReplicas: 1, AvailableReplicas: 1},
	}
	// RS owned by deployment via controller=true (with a non-controller owner ref first)
	rs1 := &appsv1.ReplicaSet{
		ObjectMeta: metav1.ObjectMeta{
			Name: "web-rs-new", Namespace: ns, UID: types.UID("rs1-uid"),
			CreationTimestamp: metav1.Time{Time: now.Add(-5 * time.Minute)},
			OwnerReferences: []metav1.OwnerReference{
				{APIVersion: "v1", Kind: "Service", Name: "svc", UID: "svc-uid", Controller: boolPtr(false)},
				{APIVersion: "apps/v1", Kind: "Deployment", Name: "web", UID: "dep-uid", Controller: boolPtr(true)},
			},
		},
		Spec: appsv1.ReplicaSetSpec{
			Replicas: ptrI32(2),
			Selector: &metav1.LabelSelector{
				MatchLabels: map[string]string{"app": "web"},
				MatchExpressions: []metav1.LabelSelectorRequirement{
					{Key: "tier", Operator: metav1.LabelSelectorOpIn, Values: []string{"backend"}},
				},
			},
		},
		Status: appsv1.ReplicaSetStatus{Replicas: 2, ReadyReplicas: 1, AvailableReplicas: 1, FullyLabeledReplicas: 2},
	}
	rsOld := &appsv1.ReplicaSet{
		ObjectMeta: metav1.ObjectMeta{
			Name: "web-rs-old", Namespace: ns, UID: types.UID("rs2-uid"),
			CreationTimestamp: metav1.Time{Time: now.Add(-30 * time.Minute)},
			OwnerReferences:   []metav1.OwnerReference{ownerRef("dep-uid", true)},
		},
		Spec: appsv1.ReplicaSetSpec{
			Replicas: ptrI32(0),
			Selector: &metav1.LabelSelector{MatchLabels: map[string]string{"app": "web", "old": "true"}},
		},
		Status: appsv1.ReplicaSetStatus{},
	}
	rsOtherDep := &appsv1.ReplicaSet{
		ObjectMeta: metav1.ObjectMeta{
			Name: "other-rs", Namespace: ns, UID: types.UID("rs3-uid"),
			OwnerReferences: []metav1.OwnerReference{ownerRef("other-dep-uid", true)},
		},
		Spec: appsv1.ReplicaSetSpec{Selector: &metav1.LabelSelector{MatchLabels: map[string]string{"app": "web"}}},
	}
	// Non-controller owner ref for dep-uid should NOT match
	rsNonController := &appsv1.ReplicaSet{
		ObjectMeta: metav1.ObjectMeta{
			Name: "non-ctrl-rs", Namespace: ns, UID: types.UID("rs4-uid"),
			OwnerReferences: []metav1.OwnerReference{ownerRef("dep-uid", false)},
		},
		Spec: appsv1.ReplicaSetSpec{Selector: &metav1.LabelSelector{MatchLabels: map[string]string{"app": "web"}}},
	}

	// Bound pod with affinity & toleration
	pod1 := &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{
			Name: "web-pod-1", Namespace: ns, UID: types.UID("pod1-uid"),
			Labels:            map[string]string{"app": "web", "tier": "backend"},
			CreationTimestamp: metav1.Time{Time: now.Add(-4 * time.Minute)},
			OwnerReferences:   []metav1.OwnerReference{ownerRef("rs1-uid", true)},
		},
		Spec: corev1.PodSpec{
			NodeName:     "node1",
			NodeSelector: map[string]string{"disk": "ssd"},
			Affinity: &corev1.Affinity{
				NodeAffinity: &corev1.NodeAffinity{
					RequiredDuringSchedulingIgnoredDuringExecution: &corev1.NodeSelector{
						NodeSelectorTerms: []corev1.NodeSelectorTerm{
							{
								MatchExpressions: []corev1.NodeSelectorRequirement{{Key: "zone", Operator: corev1.NodeSelectorOpIn, Values: []string{"z1"}}},
								MatchFields:      []corev1.NodeSelectorRequirement{{Key: "metadata.name", Operator: corev1.NodeSelectorOpNotIn, Values: []string{"bad"}}},
							},
						},
					},
				},
			},
			Containers: []corev1.Container{
				{Name: "main", Image: "nginx:1", Resources: corev1.ResourceRequirements{Requests: corev1.ResourceList{corev1.ResourceCPU: resource.MustParse("100m")}}},
			},
		},
		Status: corev1.PodStatus{
			Phase:     corev1.PodRunning,
			StartTime: &metav1.Time{Time: now.Add(-3 * time.Minute)},
			ContainerStatuses: []corev1.ContainerStatus{
				{Name: "main", RestartCount: 1, Ready: true, State: corev1.ContainerState{Running: &corev1.ContainerStateRunning{StartedAt: metav1.Time{Time: now.Add(-3 * time.Minute)}}}},
			},
			Conditions: []corev1.PodCondition{{Type: corev1.PodScheduled, Status: corev1.ConditionTrue, LastTransitionTime: metav1.Time{Time: now.Add(-3 * time.Minute)}}},
		},
	}

	// Unscheduled pending pod with waiting container
	pod2 := &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{
			Name: "web-pod-2", Namespace: ns, UID: types.UID("pod2-uid"),
			Labels:            map[string]string{"app": "web", "tier": "backend"},
			CreationTimestamp: metav1.Time{Time: now.Add(-2 * time.Minute)},
			OwnerReferences:   []metav1.OwnerReference{ownerRef("rs1-uid", true)},
		},
		Spec: corev1.PodSpec{
			Tolerations: []corev1.Toleration{{Key: "dedicated", Operator: corev1.TolerationOpEqual, Value: "gpu", Effect: corev1.TaintEffectNoSchedule}},
			Containers: []corev1.Container{
				{
					Name:  "main",
					Image: "nginx:missing",
					Resources: corev1.ResourceRequirements{
						Requests: corev1.ResourceList{corev1.ResourceCPU: resource.MustParse("500m"), corev1.ResourceMemory: resource.MustParse("128Mi")},
					},
				},
			},
		},
		Status: corev1.PodStatus{
			Phase: corev1.PodPending,
			ContainerStatuses: []corev1.ContainerStatus{
				{Name: "main", State: corev1.ContainerState{Waiting: &corev1.ContainerStateWaiting{Reason: "ErrImagePull", Message: "pull failed"}}},
			},
			Conditions: []corev1.PodCondition{
				{Type: corev1.PodScheduled, Status: corev1.ConditionFalse, Reason: "Unschedulable", Message: "0/2 nodes are available", LastTransitionTime: metav1.Time{Time: now}},
			},
		},
	}

	// Rogue pod matching labels but owned by a different RS
	podRogue := &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{
			Name: "rogue-pod", Namespace: ns, UID: types.UID("rogue-uid"),
			Labels:          map[string]string{"app": "web", "tier": "backend"},
			OwnerReferences: []metav1.OwnerReference{ownerRef("rs3-uid", true)},
		},
	}

	podOld := &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{
			Name: "web-old-pod", Namespace: ns, UID: types.UID("pod-old-uid"),
			Labels:          map[string]string{"app": "web", "old": "true"},
			OwnerReferences: []metav1.OwnerReference{ownerRef("rs2-uid", true)},
		},
		Spec: corev1.PodSpec{NodeName: "node2"},
	}

	node1 := &corev1.Node{
		ObjectMeta: metav1.ObjectMeta{Name: "node1", Labels: map[string]string{"disk": "ssd", "zone": "z1"}},
		Spec: corev1.NodeSpec{
			Taints: []corev1.Taint{{Key: "dedicated", Value: "gpu", Effect: corev1.TaintEffectNoSchedule}},
		},
		Status: corev1.NodeStatus{
			Conditions:  []corev1.NodeCondition{{Type: corev1.NodeReady, Status: corev1.ConditionTrue}},
			Allocatable: corev1.ResourceList{corev1.ResourceCPU: resource.MustParse("4")},
		},
	}
	node2 := &corev1.Node{
		ObjectMeta: metav1.ObjectMeta{Name: "node2"},
		Spec:       corev1.NodeSpec{Unschedulable: true},
		Status: corev1.NodeStatus{
			Conditions:  []corev1.NodeCondition{{Type: corev1.NodeReady, Status: corev1.ConditionFalse}},
			Allocatable: corev1.ResourceList{corev1.ResourceCPU: resource.MustParse("2")},
		},
	}

	t1 := metav1.Time{Time: now.Add(-90 * time.Second)}
	t2 := metav1.NewMicroTime(now.Add(-60 * time.Second))
	t3 := metav1.Time{Time: now.Add(-30 * time.Second)}
	events := []runtime.Object{
		&corev1.Event{
			ObjectMeta:     metav1.ObjectMeta{Name: "ev-a", Namespace: ns, UID: types.UID("ev-a-uid")},
			InvolvedObject: corev1.ObjectReference{UID: types.UID("pod2-uid")},
			Reason:         "FailedScheduling", Message: "0/2 nodes are available", Type: "Warning",
			ReportingController: "default-scheduler",
			FirstTimestamp:      t1, LastTimestamp: t3, Count: 4,
		},
		&corev1.Event{
			ObjectMeta:     metav1.ObjectMeta{Name: "ev-b", Namespace: ns, UID: types.UID("ev-b-uid")},
			InvolvedObject: corev1.ObjectReference{UID: types.UID("pod2-uid")},
			Reason:         "EarlierEvent", Message: "earlier", Type: "Normal",
			Source: corev1.EventSource{Component: "kubelet"},
			Series: &corev1.EventSeries{Count: 7, LastObservedTime: t2},
		},
		// Same fieldSelector returns everything in fake tracker; Python filters involvedObject.uid client-side too.
		&corev1.Event{
			ObjectMeta:     metav1.ObjectMeta{Name: "ev-other", Namespace: ns, UID: types.UID("ev-other-uid")},
			InvolvedObject: corev1.ObjectReference{UID: types.UID("other-pod-uid")},
			Reason:         "Unrelated", Type: "Normal",
		},
	}

	objs := []runtime.Object{dep, rs1, rsOld, rsOtherDep, rsNonController, pod1, pod2, podRogue, podOld, node1, node2}
	objs = append(objs, events...)
	cs := fakeClientSet(objs...)
	h, _ := newTestServer(t, cs, nil, "")

	rec := doReq(h, http.MethodGet, "/internal/v1/deployments/kubepilot/web/tracking-snapshot", "")
	if rec.Code != 200 {
		t.Fatalf("tracking-snapshot status=%d body=%s", rec.Code, rec.Body.String())
	}
	m := decodeMap(t, rec)

	// Deployment
	depObj := m["deployment"].(map[string]any)
	if depObj["uid"] != "dep-uid" || depObj["replicas"] != float64(2) || depObj["current_replicas"] != float64(2) || depObj["ready_replicas"] != float64(1) || depObj["available_replicas"] != float64(1) {
		t.Fatalf("deployment block mismatch: %v", depObj)
	}

	// Pods without RS must be [] not null
	if arr, ok := m["pods_without_replicaset"].([]any); !ok || len(arr) != 0 {
		t.Fatalf("pods_without_replicaset must be [], got %v", m["pods_without_replicaset"])
	}

	// All nodes included
	nodes := m["nodes"].([]any)
	if len(nodes) != 2 {
		t.Fatalf("expected 2 candidate nodes, got %d", len(nodes))
	}

	// ReplicaSets: only rs1 and rsOld (rsOtherDep and non-controller excluded), sorted by created_at desc -> rs1 first
	rss := m["replica_sets"].([]any)
	if len(rss) != 2 {
		t.Fatalf("expected 2 replica sets, got %d (%s)", len(rss), rec.Body.String())
	}
	rsNew := rss[0].(map[string]any)
	rsO := rss[1].(map[string]any)
	if rsNew["name"] != "web-rs-new" || rsO["name"] != "web-rs-old" {
		t.Fatalf("replica sets order/filter wrong: %s", rssToStr(rss))
	}
	if rsNew["replicas"] != float64(2) || rsNew["current_replicas"] != float64(2) || rsNew["fully_labeled_replicas"] != float64(2) {
		t.Fatalf("rs1 replica fields mismatch: %v", rsNew)
	}
	if rsNew["deletion_timestamp"] != nil {
		t.Fatalf("rs1 deletion_timestamp should be null: %v", rsNew["deletion_timestamp"])
	}

	// RS1 pods: pod1 and pod2, rogue-pod excluded
	pods := rsNew["pods"].([]any)
	if len(pods) != 2 {
		t.Fatalf("expected 2 owned pods in rs1, got %d (rogue pod leak?)", len(pods))
	}
	byName := map[string]map[string]any{}
	for _, p := range pods {
		pm := p.(map[string]any)
		byName[pm["name"].(string)] = pm
	}
	p1 := byName["web-pod-1"]
	p2 := byName["web-pod-2"]
	if p1 == nil || p2 == nil {
		t.Fatalf("expected web-pod-1 and web-pod-2, got keys %v", keysOf2(byName))
	}

	// Pod 1 checks
	if p1["replica_set_name"] != "web-rs-new" || p1["node_name"] != "node1" || p1["phase"] != "Running" || p1["start_time"] == nil || p1["deletion_timestamp"] != nil {
		t.Fatalf("pod1 basic fields mismatch: %v", p1)
	}
	p1Node := p1["node"].(map[string]any)
	if p1Node["name"] != "node1" || p1Node["ready"] != true || p1Node["schedulable"] != true {
		t.Fatalf("pod1 bound node candidate mismatch: %v", p1Node)
	}
	if p1["controller_uid"] != "rs1-uid" || len(p1["owner_uids"].([]any)) != 1 {
		t.Fatalf("pod1 owner fields mismatch: %v", p1)
	}
	p1Terms := p1["node_affinity_required_terms"].([]any)
	if len(p1Terms) != 1 {
		t.Fatalf("pod1 required terms mismatch: %v", p1["node_affinity_required_terms"])
	}
	term0 := p1Terms[0].(map[string]any)
	me0 := term0["match_expressions"].([]any)[0].(map[string]any)
	mf0 := term0["match_fields"].([]any)[0].(map[string]any)
	if me0["key"] != "zone" || mf0["key"] != "metadata.name" {
		t.Fatalf("pod1 required term content mismatch: %v", term0)
	}
	p1c0 := p1["containers"].([]any)[0].(map[string]any)
	if p1c0["state"] != "running" || p1c0["restart_count"] != float64(1) || p1c0["ready"] != true || p1c0["requests"].(map[string]any)["cpu"] != "100m" {
		t.Fatalf("pod1 container mismatch: %v", p1c0)
	}
	if p1["scheduled_condition"].(map[string]any)["status"] != "True" {
		t.Fatalf("pod1 scheduled_condition mismatch: %v", p1["scheduled_condition"])
	}

	// Pod 2 checks
	if p2["node_name"] != nil || p2["node"] != nil || p2["phase"] != "Pending" {
		t.Fatalf("pod2 unscheduled fields mismatch: %v", p2)
	}
	if p2["node_affinity_required_terms"] != nil {
		t.Fatalf("pod2 node_affinity_required_terms must be null, got %v", p2["node_affinity_required_terms"])
	}
	sc := p2["scheduled_condition"].(map[string]any)
	if sc["status"] != "False" || sc["reason"] != "Unschedulable" || sc["last_transition_time"] == nil {
		t.Fatalf("pod2 scheduled_condition mismatch: %v", sc)
	}
	p2c0 := p2["containers"].([]any)[0].(map[string]any)
	if p2c0["state"] != "waiting" || p2c0["waiting_reason"] != "ErrImagePull" || p2c0["waiting_message"] != "pull failed" || p2c0["ready"] != false {
		t.Fatalf("pod2 container waiting mismatch: %v", p2c0)
	}
	if p2c0["requests"].(map[string]any)["cpu"] != "500m" || p2c0["requests"].(map[string]any)["memory"] != "128Mi" {
		t.Fatalf("pod2 container requests mismatch: %v", p2c0)
	}
	p2tol := p2["tolerations"].([]any)[0].(map[string]any)
	if p2tol["key"] != "dedicated" || p2tol["effect"] != "NoSchedule" || p2tol["toleration_seconds"] != nil {
		t.Fatalf("pod2 tolerations mismatch: %v", p2tol)
	}

	// Events for pod2: ev-a (last_timestamp t3, count 4) before ev-b (series lastObserved t2, count 7); ev-other filtered out.
	evs := p2["events"].([]any)
	if len(evs) != 2 {
		t.Fatalf("expected 2 events for pod2, got %d: %s", len(evs), rec.Body.String())
	}
	evA := evs[0].(map[string]any)
	evB := evs[1].(map[string]any)
	if evA["reason"] != "FailedScheduling" || evA["count"] != float64(4) || evA["source"] != "default-scheduler" || evA["last_timestamp"] != "2026-04-01T11:59:30Z" || evA["first_timestamp"] != "2026-04-01T11:58:30Z" {
		t.Fatalf("evA mismatch: %v", evA)
	}
	if evB["count"] != float64(7) || evB["last_timestamp"] != "2026-04-01T11:59:00Z" || evB["source"] != "kubelet" {
		t.Fatalf("evB mismatch: %v", evB)
	}

	// Verify events list query used involvedObject.uid field selector and limit=200
	evListActions := findActions(cs, "list", "events")
	if len(evListActions) != 3 {
		t.Fatalf("expected 3 events list calls (one per owned pod across all RS), got %d", len(evListActions))
	}
	seenUIDSelectors := map[string]bool{}
	for _, a := range evListActions {
		fields := a.(k8stesting.ListAction).GetListRestrictions().Fields.String()
		opts := a.(interface{ GetListOptions() metav1.ListOptions }).GetListOptions()
		if opts.Limit != 200 || !strings.HasPrefix(fields, "involvedObject.uid=") {
			t.Fatalf("events list must use involvedObject.uid=<uid> field selector and limit=200, got fields=%s limit=%d", fields, opts.Limit)
		}
		seenUIDSelectors[fields] = true
	}
	if !seenUIDSelectors["involvedObject.uid=pod1-uid"] || !seenUIDSelectors["involvedObject.uid=pod2-uid"] {
		t.Fatalf("expected uid selectors for pod1 and pod2, got %v", seenUIDSelectors)
	}

	// NodeCandidate taints have exact {key, value, effect}
	candNode1 := findNodeCandidate(t, nodes, "node1")
	taint0 := candNode1["taints"].([]any)[0].(map[string]any)
	if len(taint0) != 3 || taint0["value"] != "gpu" || taint0["effect"] != "NoSchedule" {
		t.Fatalf("NodeCandidate taint shape mismatch: %v", taint0)
	}

	// PodSnapshot events empty array when none -> []
	podsOld := rsO["pods"].([]any)
	if len(podsOld) != 1 {
		t.Fatalf("expected 1 pod in old rs, got %d", len(podsOld))
	}
	assertRawEqual(t, mustMarshal(t, podsOld[0].(map[string]any)["events"]), `[]`)

	// Tracking snapshot for deployment in different namespace (404 if no deployment) -> 404 error
	rec404 := doReq(h, http.MethodGet, "/internal/v1/deployments/kubepilot/missing/tracking-snapshot", "")
	if rec404.Code != 404 {
		t.Fatalf("missing deployment tracking-snapshot status = %d, want 404", rec404.Code)
	}
}

func ptrI32(v int32) *int32 { return &v }

func rssToStr(rss []any) string {
	b, _ := json.Marshal(rss)
	return string(b)
}

func keysOf2(m map[string]map[string]any) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	return keys
}

func findNodeCandidate(t *testing.T, nodes []any, name string) map[string]any {
	t.Helper()
	for _, n := range nodes {
		m := n.(map[string]any)
		if m["name"] == name {
			return m
		}
	}
	t.Fatalf("node candidate %q not found", name)
	return nil
}
