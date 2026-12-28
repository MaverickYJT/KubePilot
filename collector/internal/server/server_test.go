package server

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	corev1 "k8s.io/api/core/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/api/resource"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/runtime/schema"
	"k8s.io/apimachinery/pkg/version"
	"k8s.io/client-go/discovery/fake"
	"k8s.io/client-go/kubernetes"
	k8stesting "k8s.io/client-go/testing"
	"k8s.io/client-go/tools/clientcmd"
	"k8s.io/client-go/tools/clientcmd/api"

	"kubepilot/collector/internal/config"
	"kubepilot/collector/internal/k8s"
)

func boolPtr(b bool) *bool { return &b }

func newTestServer(t *testing.T, cs kubernetes.Interface, disc *fake.FakeDiscovery, currentContext string) (http.Handler, *k8s.Service) {
	t.Helper()
	if disc == nil {
		disc = &fake.FakeDiscovery{Fake: &k8stesting.Fake{}, FakedServerVersion: &version.Info{GitVersion: "v1.31.4"}}
	}
	svc := k8s.NewService(cs, disc, currentContext)
	h := NewHandler(ProviderFunc(func(ctx context.Context) (*k8s.Service, error) {
		return svc, nil
	}))
	return h, svc
}

func doReq(h http.Handler, method, target string, body string) *httptest.ResponseRecorder {
	var reader *strings.Reader
	if body == "" {
		reader = strings.NewReader("")
	} else {
		reader = strings.NewReader(body)
	}
	req := httptest.NewRequest(method, target, reader)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func decodeMap(t *testing.T, rec *httptest.ResponseRecorder) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &m); err != nil {
		t.Fatalf("response is not JSON object: %v body=%s", err, rec.Body.String())
	}
	return m
}

func assertJSONEqual(t *testing.T, got []byte, want string) {
	t.Helper()
	var g, w any
	if err := json.Unmarshal(got, &g); err != nil {
		t.Fatalf("unmarshal got: %v (%s)", err, string(got))
	}
	if err := json.Unmarshal([]byte(want), &w); err != nil {
		t.Fatalf("unmarshal want: %v (%s)", err, want)
	}
	gb, _ := json.Marshal(g)
	wb, _ := json.Marshal(w)
	if string(gb) != string(wb) {
		t.Fatalf("JSON mismatch\n got: %s\nwant: %s", gb, wb)
	}
}

func TestHealthzAndInitFailure(t *testing.T) {
	failProvider := ProviderFunc(func(ctx context.Context) (*k8s.Service, error) {
		return nil, errors.New("kubeconfig not found")
	})
	h := NewHandler(failProvider)

	for _, path := range []string{"/healthz", "/internal/v1/healthz"} {
		rec := doReq(h, http.MethodGet, path, "")
		if rec.Code != 200 {
			t.Fatalf("%s status = %d, want 200", path, rec.Code)
		}
		assertJSONEqual(t, rec.Body.Bytes(), `{"status":"ok"}`)
	}

	for _, path := range []string{"/internal/v1/nodes", "/internal/v1/cluster", "/internal/v1/deployments"} {
		rec := doReq(h, http.MethodGet, path, "")
		if rec.Code != http.StatusServiceUnavailable {
			t.Fatalf("%s status = %d, want 503", path, rec.Code)
		}
		assertJSONEqual(t, rec.Body.Bytes(), `{"code":"kubernetes_unavailable","status_code":503,"outcome_unknown":false}`)
	}

	// Real provider with nonexistent explicit kubeconfig file must fail init and yield 503.
	dir := t.TempDir()
	provider := k8s.NewProvider(config.Config{Kubeconfig: dir + "/missing-kubeconfig"})
	h2 := NewHandler(provider)
	rec := doReq(h2, http.MethodGet, "/internal/v1/nodes", "")
	if rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("real provider init failure status = %d, want 503", rec.Code)
	}
	assertJSONEqual(t, rec.Body.Bytes(), `{"code":"kubernetes_unavailable","status_code":503,"outcome_unknown":false}`)
}

func TestKubeconfigContextResolution(t *testing.T) {
	dir := t.TempDir()
	path := dir + "/config"
	raw := api.Config{
		CurrentContext: "ctx-current",
		Contexts: map[string]*api.Context{
			"ctx-current": {Cluster: "c", AuthInfo: "u"},
			"ctx-alt":     {Cluster: "c", AuthInfo: "u"},
		},
		Clusters: map[string]*api.Cluster{"c": {Server: "https://127.0.0.1:6443"}},
		AuthInfos: map[string]*api.AuthInfo{
			"u": {Token: "test-token"},
		},
	}
	data, err := clientcmd.Write(raw)
	if err != nil {
		t.Fatal(err)
	}
	if err := writeFile(path, data); err != nil {
		t.Fatal(err)
	}

	svc, err := k8s.NewProvider(config.Config{Kubeconfig: path}).Get(context.Background())
	if err != nil {
		t.Fatalf("provider.Get failed: %v", err)
	}
	if svc.CurrentContext != "ctx-current" {
		t.Fatalf("CurrentContext = %q, want ctx-current", svc.CurrentContext)
	}

	svc2, err := k8s.NewProvider(config.Config{Kubeconfig: path, K8SContext: "ctx-alt"}).Get(context.Background())
	if err != nil {
		t.Fatalf("provider.Get with K8SContext failed: %v", err)
	}
	if svc2.CurrentContext != "ctx-alt" {
		t.Fatalf("CurrentContext override = %q, want ctx-alt", svc2.CurrentContext)
	}

	// Reload on kubeconfig content change (different size -> new signature)
	raw.Contexts["ctx-new-longer-name"] = &api.Context{Cluster: "c", AuthInfo: "u"}
	raw.CurrentContext = "ctx-new-longer-name"
	data2, err := clientcmd.Write(raw)
	if err != nil {
		t.Fatal(err)
	}
	if err := writeFile(path, data2); err != nil {
		t.Fatal(err)
	}
	providerReload := k8s.NewProvider(config.Config{Kubeconfig: path})
	svcA, err := providerReload.Get(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	svcB, err := providerReload.Get(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if svcA != svcB {
		t.Fatal("expected cached service when signature unchanged")
	}
	raw.CurrentContext = "ctx-current"
	data3, _ := clientcmd.Write(raw)
	if err := writeFile(path, append(data3, '\n')); err != nil {
		t.Fatal(err)
	}
	svcC, err := providerReload.Get(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if svcC.CurrentContext != "ctx-current" {
		t.Fatalf("expected reloaded context ctx-current after file change, got %q", svcC.CurrentContext)
	}

	// Invalid kubeconfig content -> error
	badPath := dir + "/bad"
	_ = writeFile(badPath, []byte("{{{not-yaml"))
	if _, err := k8s.NewProvider(config.Config{Kubeconfig: badPath}).Get(context.Background()); err == nil {
		t.Fatal("expected error for invalid kubeconfig")
	}
}

func writeFile(path string, data []byte) error {
	return osWriteFile(path, data, 0o600)
}

func TestClusterInfo(t *testing.T) {
	nodes := []runtime.Object{
		&corev1.Node{
			ObjectMeta: metav1.ObjectMeta{Name: "n1"},
			Status:     corev1.NodeStatus{Conditions: []corev1.NodeCondition{{Type: corev1.NodeReady, Status: corev1.ConditionTrue}}},
		},
		&corev1.Node{
			ObjectMeta: metav1.ObjectMeta{Name: "n2"},
			Status:     corev1.NodeStatus{Conditions: []corev1.NodeCondition{{Type: corev1.NodeReady, Status: corev1.ConditionFalse}}},
		},
	}
	cs := fakeClientSet(nodes...)
	disc := &fake.FakeDiscovery{Fake: &k8stesting.Fake{}, FakedServerVersion: &version.Info{GitVersion: "v1.30.2"}}
	h, _ := newTestServer(t, cs, disc, "kind-kubepilot")

	rec := doReq(h, http.MethodGet, "/internal/v1/cluster", "")
	if rec.Code != 200 {
		t.Fatalf("status = %d body=%s", rec.Code, rec.Body.String())
	}
	assertJSONEqual(t, rec.Body.Bytes(), `{"connected":true,"current_context":"kind-kubepilot","server_version":"v1.30.2","node_count":2,"ready_node_count":1}`)

	// Empty context -> null
	h2, _ := newTestServer(t, cs, disc, "")
	m := decodeMap(t, doReq(h2, http.MethodGet, "/internal/v1/cluster", ""))
	if v, exists := m["current_context"]; !exists || v != nil {
		t.Fatalf("current_context = %v (exists=%v), want explicit null", v, exists)
	}

	// ServerVersion error -> mapped as K8s error
	discErr := &fake.FakeDiscovery{Fake: &k8stesting.Fake{}}
	discErr.PrependReactor("get", "version", func(action k8stesting.Action) (bool, runtime.Object, error) {
		return true, nil, apierrors.NewForbidden(schema.GroupResource{Resource: "version"}, "version", errors.New("denied"))
	})
	h3, _ := newTestServer(t, cs, discErr, "")
	rec3 := doReq(h3, http.MethodGet, "/internal/v1/cluster", "")
	if rec3.Code != http.StatusForbidden {
		t.Fatalf("ServerVersion forbidden status = %d, want 403 body=%s", rec3.Code, rec3.Body.String())
	}
	assertJSONEqual(t, rec3.Body.Bytes(), `{"code":"kubernetes_error","status_code":403,"outcome_unknown":false}`)
}

func TestListNodesRolesAndReady(t *testing.T) {
	created := time.Date(2026, 1, 2, 3, 4, 5, 0, time.UTC)
	nodes := []runtime.Object{
		&corev1.Node{
			ObjectMeta: metav1.ObjectMeta{
				Name:   "node-a",
				Labels: map[string]string{"node-role.kubernetes.io/worker": "", "node-role.kubernetes.io/": "x", "node-role.kubernetes.io/control-plane": "", "foo": "bar"},
			},
			Status: corev1.NodeStatus{
				NodeInfo: corev1.NodeSystemInfo{KubeletVersion: "v1.31.4"},
				Conditions: []corev1.NodeCondition{
					{Type: corev1.NodeReady, Status: corev1.ConditionFalse},
					{Type: corev1.NodeReady, Status: corev1.ConditionTrue},
				},
				Capacity: corev1.ResourceList{
					corev1.ResourceCPU:    resource.MustParse("4"),
					corev1.ResourceMemory: resource.MustParse("8Gi"),
					corev1.ResourcePods:   resource.MustParse("110"),
				},
				Allocatable: corev1.ResourceList{
					corev1.ResourceCPU: resource.MustParse("3500m"),
				},
			},
		},
		&corev1.Node{
			ObjectMeta: metav1.ObjectMeta{Name: "node-b"},
			Status: corev1.NodeStatus{
				Conditions: []corev1.NodeCondition{{Type: corev1.NodeReady, Status: corev1.ConditionTrue}},
			},
			Spec: corev1.NodeSpec{
				Taints: []corev1.Taint{
					{Key: "dedicated", Value: "gpu", Effect: corev1.TaintEffectNoSchedule, TimeAdded: &metav1.Time{Time: created}},
					{Key: "empty-val", Effect: corev1.TaintEffectNoExecute},
				},
			},
		},
	}
	// Fix conditions on node-b to Ready=False for status check
	nodes[1].(*corev1.Node).Status.Conditions[0].Status = corev1.ConditionFalse
	cs := fakeClientSet(nodes...)
	h, _ := newTestServer(t, cs, nil, "")

	rec := doReq(h, http.MethodGet, "/internal/v1/nodes", "")
	if rec.Code != 200 {
		t.Fatalf("status=%d body=%s", rec.Code, rec.Body.String())
	}
	var items []map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &items); err != nil {
		t.Fatal(err)
	}
	if len(items) != 2 {
		t.Fatalf("expected 2 nodes, got %d", len(items))
	}
	n0 := items[0]
	// First Ready condition is False -> Python next() -> NotReady
	if n0["status"] != "NotReady" {
		t.Fatalf("node-a status = %v, want NotReady (first Ready condition False)", n0["status"])
	}
	roles := n0["roles"].([]any)
	if len(roles) != 3 || roles[0] != "" || roles[1] != "control-plane" || roles[2] != "worker" {
		t.Fatalf("roles = %v, want [\"\", control-plane, worker]", roles)
	}
	if n0["cpu_capacity"] != "4" || n0["memory_capacity"] != "8Gi" || n0["pod_capacity"] != "110" || n0["cpu_allocatable"] != "3500m" {
		t.Fatalf("quantities mismatch: %v", n0)
	}
	if n0["memory_allocatable"] != nil || n0["pod_allocatable"] != nil {
		t.Fatalf("missing allocatable quantities should be null: %v", n0)
	}

	n1 := items[1]
	if n1["status"] != "NotReady" {
		t.Fatalf("node-b status = %v, want NotReady", n1["status"])
	}
	assertRawEqual(t, mustMarshal(t, n1["roles"]), `[]`)
	assertRawEqual(t, mustMarshal(t, n1["labels"]), `{}`)
	assertRawEqual(t, mustMarshal(t, n1["capacity"]), `{}`)
	if _, ok := n1["kubelet_version"]; !ok || n1["kubelet_version"] != nil {
		t.Fatalf("kubelet_version should be explicit null, got %v", n1["kubelet_version"])
	}

	// Taints endpoint
	recT := doReq(h, http.MethodGet, "/internal/v1/nodes/node-b/taints", "")
	if recT.Code != 200 {
		t.Fatalf("taints status=%d body=%s", recT.Code, recT.Body.String())
	}
	assertJSONEqual(t, recT.Body.Bytes(), `{"name":"node-b","taints":[{"key":"dedicated","value":"gpu","effect":"NoSchedule","time_added":"2026-01-02T03:04:05Z"},{"key":"empty-val","value":"","effect":"NoExecute","time_added":null}]}`)

	// Snapshot endpoint
	recS := doReq(h, http.MethodGet, "/internal/v1/nodes/node-b/snapshot", "")
	if recS.Code != 200 {
		t.Fatalf("snapshot status=%d body=%s", recS.Code, recS.Body.String())
	}
	snap := decodeMap(t, recS)
	if _, ok := snap["taints"].([]any)[0].(map[string]any)["time_added"]; ok {
		t.Fatalf("node snapshot taints must not contain time_added: %s", recS.Body.String())
	}
	if snap["schedulable"] != true || snap["ready"] != false {
		t.Fatalf("unexpected snapshot flags: %s", recS.Body.String())
	}

	// Empty taints -> []
	recEmptyTaints := doReq(h, http.MethodGet, "/internal/v1/nodes/node-a/taints", "")
	assertJSONEqual(t, recEmptyTaints.Body.Bytes(), `{"name":"node-a","taints":[]}`)
}

func TestOverviewAndPodSnapshots(t *testing.T) {
	pods := []runtime.Object{
		&corev1.Pod{ObjectMeta: metav1.ObjectMeta{Name: "p1", Namespace: "ns1"}, Status: corev1.PodStatus{Phase: corev1.PodRunning}},
		&corev1.Pod{ObjectMeta: metav1.ObjectMeta{Name: "p2", Namespace: "ns2"}, Status: corev1.PodStatus{Phase: corev1.PodRunning}},
		&corev1.Pod{ObjectMeta: metav1.ObjectMeta{Name: "p3", Namespace: "ns1"}, Status: corev1.PodStatus{Phase: corev1.PodPending}},
		&corev1.Pod{ObjectMeta: metav1.ObjectMeta{Name: "p4", Namespace: "ns1"}, Status: corev1.PodStatus{Phase: corev1.PodSucceeded}},
	}
	cs := fakeClientSet(pods...)
	h, _ := newTestServer(t, cs, nil, "")

	rec := doReq(h, http.MethodGet, "/internal/v1/cluster/overview-snapshot", "")
	if rec.Code != 200 {
		t.Fatalf("overview status=%d body=%s", rec.Code, rec.Body.String())
	}
	m := decodeMap(t, rec)
	if m["pod_count"] != float64(4) || m["running_pod_count"] != float64(2) || m["pending_pod_count"] != float64(1) {
		t.Fatalf("overview counts mismatch: %s", rec.Body.String())
	}
	if nodes, ok := m["nodes"].([]any); !ok || len(nodes) != 0 {
		t.Fatalf("overview nodes expected [], got %v", m["nodes"])
	}
}

func TestListPodsFieldSelectorAndContainers(t *testing.T) {
	created := time.Date(2026, 3, 1, 10, 0, 0, 0, time.UTC)
	pod := &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{Name: "pod-1", Namespace: "ns-a", CreationTimestamp: metav1.Time{Time: created}},
		Spec: corev1.PodSpec{
			NodeName: "worker-1",
			Containers: []corev1.Container{
				{Name: "running-c", Image: "img:1"},
				{Name: "waiting-c", Image: "img:2"},
				{Name: "term-c", Image: "img:3"},
				{Name: "missing-c", Image: "img:4"},
			},
		},
		Status: corev1.PodStatus{
			Phase: corev1.PodRunning,
			PodIP: "10.0.0.5",
			ContainerStatuses: []corev1.ContainerStatus{
				{Name: "running-c", RestartCount: 3, Ready: true, State: corev1.ContainerState{Running: &corev1.ContainerStateRunning{}}},
				{Name: "waiting-c", RestartCount: 1, Ready: false, State: corev1.ContainerState{Waiting: &corev1.ContainerStateWaiting{Reason: "CrashLoopBackOff"}}},
				{Name: "term-c", RestartCount: 2, Ready: false, State: corev1.ContainerState{Terminated: &corev1.ContainerStateTerminated{ExitCode: 1}}},
			},
		},
	}
	podOtherNS := pod.DeepCopy()
	podOtherNS.Name = "pod-2"
	podOtherNS.Namespace = "ns-b"
	podOtherNS.Spec.NodeName = "worker-2"
	podOtherNS.Status.Phase = corev1.PodPending

	cs := fakeClientSet(pod, podOtherNS)
	var lastListAction k8stesting.Action
	cs.PrependReactor("list", "pods", func(action k8stesting.Action) (bool, runtime.Object, error) {
		lastListAction = action
		return false, nil, nil
	})

	h, _ := newTestServer(t, cs, nil, "")
	rec := doReq(h, http.MethodGet, "/internal/v1/pods?namespace=ns-a&node_name=worker-1&phase=Running&limit=42&continue_token=abc", "")
	if rec.Code != 200 {
		t.Fatalf("pods status=%d body=%s", rec.Code, rec.Body.String())
	}
	la := lastListAction.(k8stesting.ListAction)
	if lastListAction.GetNamespace() != "ns-a" {
		t.Fatalf("namespace = %q, want ns-a", lastListAction.GetNamespace())
	}
	if fs := la.GetListRestrictions().Fields.String(); fs != "spec.nodeName=worker-1,status.phase=Running" {
		t.Fatalf("field selector = %q", fs)
	}
	opts := la.(interface{ GetListOptions() metav1.ListOptions }).GetListOptions()
	if opts.Limit != 42 || opts.Continue != "abc" {
		t.Fatalf("limit/continue not passed to ListOptions: %+v", opts)
	}

	m := decodeMap(t, rec)
	if m["limit"] != float64(42) || m["continue_token"] != nil {
		t.Fatalf("limit/continue_token mismatch: %s", rec.Body.String())
	}
	items := m["items"].([]any)
	if len(items) != 1 {
		t.Fatalf("expected 1 filtered pod, got %d", len(items))
	}
	p0 := items[0].(map[string]any)
	if p0["node_name"] != "worker-1" || p0["phase"] != "Running" || p0["pod_ip"] != "10.0.0.5" || p0["created_at"] != "2026-03-01T10:00:00Z" {
		t.Fatalf("pod fields mismatch: %v", p0)
	}
	containers := p0["containers"].([]any)
	expectedStates := []any{"running", "waiting", "terminated", nil}
	for i, wantState := range expectedStates {
		c := containers[i].(map[string]any)
		if c["state"] != wantState {
			t.Fatalf("container %d state = %v, want %v", i, c["state"], wantState)
		}
	}
	if containers[0].(map[string]any)["restart_count"] != float64(3) || containers[0].(map[string]any)["ready"] != true {
		t.Fatalf("running container status mismatch: %v", containers[0])
	}
	if containers[3].(map[string]any)["restart_count"] != float64(0) || containers[3].(map[string]any)["ready"] != false {
		t.Fatalf("missing status container defaults mismatch: %v", containers[3])
	}

	// All namespaces with default limit and only phase filter
	recAll := doReq(h, http.MethodGet, "/internal/v1/pods?phase=Pending", "")
	mAll := decodeMap(t, recAll)
	if mAll["limit"] != float64(100) {
		t.Fatalf("default limit = %v, want 100", mAll["limit"])
	}
	if got := lastListAction.(k8stesting.ListAction).GetListRestrictions().Fields.String(); got != "status.phase=Pending" {
		t.Fatalf("phase-only field selector = %q", got)
	}
	// Fake object tracker does not apply field selectors; verify it queried all namespaces and passed the selector.
	if lastListAction.GetNamespace() != "" {
		t.Fatalf("expected all-namespaces list, got namespace %q", lastListAction.GetNamespace())
	}
	if len(mAll["items"].([]any)) != 2 {
		t.Fatalf("expected 2 pods returned by fake tracker, got %v", mAll["items"])
	}
}

func TestPodResourceSnapshot(t *testing.T) {
	pod := &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{Name: "web-1", Namespace: "kubepilot"},
		Spec: corev1.PodSpec{
			Containers: []corev1.Container{
				{Name: "b-sidecar", Resources: corev1.ResourceRequirements{Requests: corev1.ResourceList{corev1.ResourceCPU: resource.MustParse("50m")}}},
				{Name: "a-main", Resources: corev1.ResourceRequirements{Requests: corev1.ResourceList{corev1.ResourceCPU: resource.MustParse("100m")}, Limits: corev1.ResourceList{corev1.ResourceMemory: resource.MustParse("256Mi")}}},
			},
		},
		Status: corev1.PodStatus{
			Phase: corev1.PodRunning,
			ContainerStatuses: []corev1.ContainerStatus{
				{Name: "a-main", RestartCount: 2},
				{Name: "b-sidecar", RestartCount: 3},
			},
		},
	}
	cs := fakeClientSet(pod)
	h, _ := newTestServer(t, cs, nil, "")
	rec := doReq(h, http.MethodGet, "/internal/v1/pods/kubepilot/web-1/snapshot", "")
	if rec.Code != 200 {
		t.Fatalf("status=%d body=%s", rec.Code, rec.Body.String())
	}
	assertJSONEqual(t, rec.Body.Bytes(), `{"namespace":"kubepilot","pod_name":"web-1","phase":"Running","restart_count":5,"containers":[{"name":"a-main","requests":{"cpu":"100m"},"limits":{"memory":"256Mi"}},{"name":"b-sidecar","requests":{"cpu":"50m"},"limits":{}}]}`)
}

func TestK8sErrorMapping(t *testing.T) {
	cases := []struct {
		name       string
		err        error
		wantStatus int
		wantBody   string
	}{
		{"notfound", apierrors.NewNotFound(schema.GroupResource{Resource: "nodes"}, "missing"), 404, `{"code":"kubernetes_error","status_code":404,"outcome_unknown":false}`},
		{"forbidden", apierrors.NewForbidden(schema.GroupResource{Resource: "nodes"}, "n1", errors.New("rbac")), 403, `{"code":"kubernetes_error","status_code":403,"outcome_unknown":false}`},
		{"conflict", apierrors.NewConflict(schema.GroupResource{Resource: "deployments"}, "web", errors.New("conflict")), 409, `{"code":"kubernetes_error","status_code":409,"outcome_unknown":false}`},
		{"unauthorized", apierrors.NewUnauthorized("bad token"), 401, `{"code":"kubernetes_error","status_code":401,"outcome_unknown":false}`},
		{"internal500", apierrors.NewInternalError(errors.New("boom")), 500, `{"code":"kubernetes_error","status_code":500,"outcome_unknown":true}`},
		{"status503", &apierrors.StatusError{ErrStatus: metav1.Status{Code: 503}}, 503, `{"code":"kubernetes_error","status_code":503,"outcome_unknown":true}`},
		{"status0code", &apierrors.StatusError{ErrStatus: metav1.Status{Code: 0}}, 502, `{"code":"kubernetes_error","status_code":502,"outcome_unknown":true}`},
		{"network", errors.New("dial tcp 10.0.0.1:6443: connect: connection refused"), 502, `{"code":"kubernetes_error","status_code":502,"outcome_unknown":true}`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cs := fakeClientSet()
			cs.PrependReactor("get", "nodes", func(action k8stesting.Action) (bool, runtime.Object, error) {
				return true, nil, tc.err
			})
			h, _ := newTestServer(t, cs, nil, "")
			rec := doReq(h, http.MethodGet, "/internal/v1/nodes/n1/taints", "")
			if rec.Code != tc.wantStatus {
				t.Fatalf("status = %d, want %d", rec.Code, tc.wantStatus)
			}
			assertJSONEqual(t, rec.Body.Bytes(), tc.wantBody)
		})
	}
}

func TestNotFoundRouteIsJSON(t *testing.T) {
	h, _ := newTestServer(t, fakeClientSet(), nil, "")
	rec := doReq(h, http.MethodGet, "/does-not-exist", "")
	if rec.Code != 404 {
		t.Fatalf("status = %d, want 404", rec.Code)
	}
	assertJSONEqual(t, rec.Body.Bytes(), `{"code":"kubernetes_error","status_code":404,"outcome_unknown":false}`)
}

func fakeClientSet(objs ...runtime.Object) *fakeClientsetType {
	return newFakeClientset(objs...)
}

func mustMarshal(t *testing.T, v any) []byte {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func assertRawEqual(t *testing.T, got []byte, want string) {
	t.Helper()
	var g, w any
	_ = json.Unmarshal(got, &g)
	_ = json.Unmarshal([]byte(want), &w)
	gb, _ := json.Marshal(g)
	wb, _ := json.Marshal(w)
	if string(gb) != string(wb) {
		t.Fatalf("got %s, want %s", gb, want)
	}
}
