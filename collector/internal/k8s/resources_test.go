package k8s

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/apis/meta/v1/unstructured"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/runtime/schema"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/client-go/dynamic"
	dynamicfake "k8s.io/client-go/dynamic/fake"
	"k8s.io/client-go/rest"
	k8stesting "k8s.io/client-go/testing"
)

var (
	testGVRSVC = schema.GroupVersionResource{Group: "monitoring.coreos.com", Version: "v1", Resource: "servicemonitors"}
	testGVRPM  = schema.GroupVersionResource{Group: "monitoring.coreos.com", Version: "v1", Resource: "podmonitors"}
	testGVRService = schema.GroupVersionResource{Group: "", Version: "v1", Resource: "services"}
)

func newTestDynamicFake(objs ...runtime.Object) *dynamicfake.FakeDynamicClient {
	s := runtime.NewScheme()
	kinds := []schema.GroupVersionKind{
		{Group: "monitoring.coreos.com", Version: "v1", Kind: "ServiceMonitor"},
		{Group: "monitoring.coreos.com", Version: "v1", Kind: "PodMonitor"},
		{Group: "", Version: "v1", Kind: "Service"},
	}
	for _, gvk := range kinds {
		s.AddKnownTypeWithName(gvk, &unstructured.Unstructured{})
		s.AddKnownTypeWithName(gvk.GroupVersion().WithKind(gvk.Kind+"List"), &unstructured.UnstructuredList{})
	}
	listKinds := map[schema.GroupVersionResource]string{
		testGVRSVC:     "ServiceMonitorList",
		testGVRPM:      "PodMonitorList",
		testGVRService: "ServiceList",
	}
	return dynamicfake.NewSimpleDynamicClientWithCustomListKinds(s, listKinds, objs...)
}

func makeUnstructured(apiVersion, kind, ns, name string, labels map[string]string, spec map[string]any) *unstructured.Unstructured {
	meta := map[string]any{
		"name":      name,
		"namespace": ns,
	}
	if labels != nil {
		l := map[string]any{}
		for k, v := range labels {
			l[k] = v
		}
		meta["labels"] = l
	}
	obj := map[string]any{
		"apiVersion": apiVersion,
		"kind":       kind,
		"metadata":   meta,
	}
	if spec != nil {
		obj["spec"] = spec
	}
	b, err := json.Marshal(obj)
	if err != nil {
		panic(err)
	}
	u := &unstructured.Unstructured{}
	if err := json.Unmarshal(b, u); err != nil {
		panic(err)
	}
	return u
}

func makeMonitor(kind, ns, name string, labels map[string]string, interval string) *unstructured.Unstructured {
	if labels == nil {
		labels = map[string]string{}
	}
	return makeUnstructured("monitoring.coreos.com/v1", kind, ns, name, labels, map[string]any{
		"endpoints": []any{map[string]any{"port": "http", "interval": interval}},
	})
}

func makeManagedMonitor(kind, ns, name, interval string) *unstructured.Unstructured {
	return makeMonitor(kind, ns, name, map[string]string{"app.kubernetes.io/managed-by": "kubepilot"}, interval)
}

func countActions(actions []k8stesting.Action, verb, resource string) int {
	n := 0
	for _, a := range actions {
		if a.GetVerb() == verb && (resource == "" || a.GetResource().Resource == resource) {
			n++
		}
	}
	return n
}

func TestResourcesApplyCreateUnchangedUpdate(t *testing.T) {
	dyn := newTestDynamicFake()
	svc := NewService(nil, nil, "ctx")
	svc.DynamicClient = dyn
	ctx := context.Background()

	// create three kinds
	sm := makeMonitor("ServiceMonitor", "monitoring", "sm-1", map[string]string{"kubepilot.io/component-type": "kube-apiserver"}, "30s")
	pm := makeMonitor("PodMonitor", "monitoring", "pm-1", nil, "15s")
	s := makeUnstructured("v1", "Service", "kube-system", "kubepilot-etcd-metrics", map[string]string{"app.kubernetes.io/managed-by": "kubepilot"}, map[string]any{
		"selector": map[string]any{"component": "etcd"},
		"ports":    []any{map[string]any{"name": "http-metrics", "port": 2381, "targetPort": 2381}},
	})
	res, err := svc.ApplyManagedResources(ctx, ApplyResourcesRequest{Resources: []*unstructured.Unstructured{sm, pm, s}})
	if err != nil {
		t.Fatalf("apply create failed: %v", err)
	}
	if res.AppliedCount != 3 || res.UnchangedCount != 0 || res.DryRun {
		t.Fatalf("unexpected counts: %+v", res)
	}
	for _, r := range res.Results {
		if r.Action != "created" || !r.Applied {
			t.Fatalf("expected created result, got %+v", r)
		}
	}
	gotSM, err := dyn.Resource(testGVRSVC).Namespace("monitoring").Get(ctx, "sm-1", metav1.GetOptions{})
	if err != nil {
		t.Fatal(err)
	}
	if gotSM.GetLabels()[managedByLabelKey] != "kubepilot" {
		t.Fatalf("managed-by label not enforced: %+v", gotSM.GetLabels())
	}
	digest := gotSM.GetLabels()[configDigestLabel]
	if len(digest) != 32 {
		t.Fatalf("expected 32-char sha256 digest label for k8s label limit, got %q", digest)
	}
	if ann := gotSM.GetAnnotations()[configDigestLabel]; len(ann) != 64 {
		t.Fatalf("expected full sha256 digest annotation, got %q", ann)
	}
	if res.Results[0].Digest != digest {
		t.Fatalf("result digest mismatch: %q vs %q", res.Results[0].Digest, digest)
	}
	gotPM, _ := dyn.Resource(testGVRPM).Namespace("monitoring").Get(ctx, "pm-1", metav1.GetOptions{})
	if gotPM.GetLabels()[managedByLabelKey] != "kubepilot" {
		t.Fatal("PodMonitor managed-by not force-written")
	}

	// Force known resourceVersion in tracker to verify unchanged does not update RV
	smCur, _ := dyn.Resource(testGVRSVC).Namespace("monitoring").Get(ctx, "sm-1", metav1.GetOptions{})
	smCur.SetResourceVersion("555")
	if _, err := dyn.Resource(testGVRSVC).Namespace("monitoring").Update(ctx, smCur, metav1.UpdateOptions{}); err != nil {
		t.Fatal(err)
	}
	dyn.ClearActions()

	// re-apply same spec & labels (without config-digest pre-set: computed digest is same!)
	sm2 := makeMonitor("ServiceMonitor", "monitoring", "sm-1", map[string]string{"kubepilot.io/component-type": "kube-apiserver"}, "30s")
	res2, err := svc.ApplyManagedResources(ctx, ApplyResourcesRequest{Resources: []*unstructured.Unstructured{sm2}})
	if err != nil {
		t.Fatal(err)
	}
	if res2.UnchangedCount != 1 || res2.AppliedCount != 0 || res2.Results[0].Action != "unchanged" || res2.Results[0].Applied {
		t.Fatalf("expected unchanged, got %+v", res2.Results[0])
	}
	if res2.Results[0].ResourceVersion != "555" {
		t.Fatalf("unchanged resourceVersion should be preserved as 555, got %q", res2.Results[0].ResourceVersion)
	}
	if countActions(dyn.Actions(), "update", "") != 0 {
		t.Fatal("unchanged apply must not issue Update")
	}

	// update spec change -> updated with resourceVersion preserved
	sm3 := makeMonitor("ServiceMonitor", "monitoring", "sm-1", map[string]string{"kubepilot.io/component-type": "kube-apiserver"}, "60s")
	res3, err := svc.ApplyManagedResources(ctx, ApplyResourcesRequest{Resources: []*unstructured.Unstructured{sm3}})
	if err != nil {
		t.Fatal(err)
	}
	if res3.AppliedCount != 1 || res3.Results[0].Action != "updated" {
		t.Fatalf("expected updated, got %+v", res3)
	}
	if res3.Results[0].ResourceVersion != "555" {
		t.Fatalf("update must preserve resourceVersion, got %+v", res3.Results[0])
	}
	gotAfter, _ := dyn.Resource(testGVRSVC).Namespace("monitoring").Get(ctx, "sm-1", metav1.GetOptions{})
	if gotAfter.GetResourceVersion() != "555" {
		t.Fatalf("tracker resourceVersion changed: %q", gotAfter.GetResourceVersion())
	}
	if gotAfter.GetLabels()[configDigestLabel] == digest {
		t.Fatal("digest label should change when spec changes")
	}

	// pre-set non-empty digest label is respected
	sm4 := makeMonitor("ServiceMonitor", "monitoring", "sm-1", map[string]string{
		"kubepilot.io/component-type": "kube-apiserver",
		"kubepilot.io/config-digest":  "precomputed-digest",
	}, "60s")
	res4, err := svc.ApplyManagedResources(ctx, ApplyResourcesRequest{Resources: []*unstructured.Unstructured{sm4}})
	if err != nil {
		t.Fatal(err)
	}
	if res4.Results[0].Digest != "precomputed-digest" || res4.Results[0].Action != "updated" {
		t.Fatalf("precomputed digest handling mismatch: %+v", res4.Results[0])
	}
}

func TestResourcesApplyRejectionsAndBatchAtomicity(t *testing.T) {
	unmanagedSM := makeMonitor("ServiceMonitor", "monitoring", "user-sm", nil, "30s")
	kubeDNS := makeUnstructured("v1", "Service", "kube-system", "kube-dns", map[string]string{"k8s-app": "kube-dns"}, map[string]any{
		"clusterIP": "10.96.0.10",
	})
	k8sAPI := makeUnstructured("v1", "Service", "default", "kubernetes", map[string]string{"component": "apiserver"}, map[string]any{
		"ports": []any{map[string]any{"name": "https", "port": 443}},
	})
	dyn := newTestDynamicFake(unmanagedSM, kubeDNS, k8sAPI)
	svc := NewService(nil, nil, "ctx")
	svc.DynamicClient = dyn
	ctx := context.Background()

	cases := []struct {
		name       string
		res        []*unstructured.Unstructured
		wantStatus int
		wantCode   string
	}{
		{"overwrite non-managed monitor", []*unstructured.Unstructured{makeMonitor("ServiceMonitor", "monitoring", "user-sm", map[string]string{"app.kubernetes.io/managed-by": "kubepilot"}, "99s")}, 403, "forbidden"},
		{"overwrite kube-dns", []*unstructured.Unstructured{makeUnstructured("v1", "Service", "kube-system", "kube-dns", map[string]string{"app.kubernetes.io/managed-by": "kubepilot"}, map[string]any{"clusterIP": "10.96.0.10"})}, 403, "forbidden"},
		{"overwrite default kubernetes", []*unstructured.Unstructured{makeUnstructured("v1", "Service", "default", "kubernetes", map[string]string{"app.kubernetes.io/managed-by": "kubepilot"}, map[string]any{"clusterIP": "10.96.0.1"})}, 403, "forbidden"},
		{"create Service without managed-by", []*unstructured.Unstructured{makeUnstructured("v1", "Service", "kube-system", "custom-svc", nil, map[string]any{})}, 403, "forbidden"},
		{"monitor in kube-system", []*unstructured.Unstructured{makeMonitor("ServiceMonitor", "kube-system", "x", nil, "30s")}, 422, "validation_error"},
		{"monitor in kube-public", []*unstructured.Unstructured{makeMonitor("PodMonitor", "kube-public", "x", nil, "30s")}, 422, "validation_error"},
		{"monitor in kube-node-lease", []*unstructured.Unstructured{makeMonitor("ServiceMonitor", "kube-node-lease", "x", nil, "30s")}, 422, "validation_error"},
		{"monitor empty namespace", []*unstructured.Unstructured{makeMonitor("ServiceMonitor", "", "x", nil, "30s")}, 422, "validation_error"},
		{"unsupported kind", []*unstructured.Unstructured{makeUnstructured("apps/v1", "Deployment", "monitoring", "d1", nil, map[string]any{})}, 422, "validation_error"},
		{"wrong apiVersion", []*unstructured.Unstructured{makeUnstructured("monitoring.coreos.com/v1beta1", "ServiceMonitor", "monitoring", "smx", nil, map[string]any{})}, 422, "validation_error"},
		{"batch valid then forbidden is atomic", []*unstructured.Unstructured{
			makeManagedMonitor("ServiceMonitor", "monitoring", "would-be-created", "30s"),
			makeMonitor("ServiceMonitor", "monitoring", "user-sm", nil, "99s"),
		}, 403, "forbidden"},
		{"batch valid then kube-dns is atomic", []*unstructured.Unstructured{
			makeManagedMonitor("PodMonitor", "monitoring", "would-be-created-pm", "30s"),
			makeUnstructured("v1", "Service", "kube-system", "kube-dns", map[string]string{"app.kubernetes.io/managed-by": "kubepilot"}, map[string]any{"clusterIP": "10.96.0.10"}),
		}, 403, "forbidden"},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			dyn.ClearActions()
			_, err := svc.ApplyManagedResources(ctx, ApplyResourcesRequest{Resources: tc.res})
			assertAPIErrorCode(t, err, tc.wantStatus, tc.wantCode)
			if countActions(dyn.Actions(), "create", "") != 0 || countActions(dyn.Actions(), "update", "") != 0 || countActions(dyn.Actions(), "delete", "") != 0 {
				t.Fatalf("rejected batch must not perform any write actions, got %v", dyn.Actions())
			}
			if _, gerr := dyn.Resource(testGVRSVC).Namespace("monitoring").Get(ctx, "would-be-created", metav1.GetOptions{}); gerr == nil {
				t.Fatal("would-be-created should not exist after rejected batch")
			}
			if _, gerr := dyn.Resource(testGVRPM).Namespace("monitoring").Get(ctx, "would-be-created-pm", metav1.GetOptions{}); gerr == nil {
				t.Fatal("would-be-created-pm should not exist after rejected batch")
			}
		})
	}

	// verify original non-managed resources untouched
	userCur, _ := dyn.Resource(testGVRSVC).Namespace("monitoring").Get(ctx, "user-sm", metav1.GetOptions{})
	if userCur.GetLabels()[managedByLabelKey] != "" {
		t.Fatal("unmanaged monitor labels must remain untouched")
	}
}

func TestResourcesDryRunDoesNotMutateTrackerAndSendsDryRunAll(t *testing.T) {
	existing := makeManagedMonitor("ServiceMonitor", "monitoring", "sm-dry", "30s")
	existing.SetResourceVersion("42")
	existing.SetUID("uid-42")
	dyn := newTestDynamicFake(existing)
	svc := NewService(nil, nil, "ctx")
	svc.DynamicClient = dyn

	// dynamicfake drops CreateOptions/UpdateOptions in v0.31.4, so intercept via test-scoped flag to simulate API dry-run behavior.
	var dryRunActive int32
	dyn.PrependReactor("create", "*", func(action k8stesting.Action) (bool, runtime.Object, error) {
		if atomic.LoadInt32(&dryRunActive) == 0 {
			return false, nil, nil
		}
		obj := action.(k8stesting.CreateAction).GetObject().DeepCopyObject().(*unstructured.Unstructured)
		obj.SetUID("dry-uid")
		obj.SetResourceVersion("dry-rv")
		return true, obj, nil
	})
	dyn.PrependReactor("update", "*", func(action k8stesting.Action) (bool, runtime.Object, error) {
		if atomic.LoadInt32(&dryRunActive) == 0 {
			return false, nil, nil
		}
		obj := action.(k8stesting.UpdateAction).GetObject().DeepCopyObject().(*unstructured.Unstructured)
		obj.SetResourceVersion("dry-rv-43")
		return true, obj, nil
	})

	atomic.StoreInt32(&dryRunActive, 1)
	ctx := context.Background()

	// dry-run update
	updObj := makeManagedMonitor("ServiceMonitor", "monitoring", "sm-dry", "120s")
	res, err := svc.ApplyManagedResources(ctx, ApplyResourcesRequest{Resources: []*unstructured.Unstructured{updObj}, DryRun: true})
	if err != nil {
		t.Fatal(err)
	}
	if !res.DryRun || res.Results[0].Action != "updated" || res.AppliedCount != 1 {
		t.Fatalf("dry-run update predicted result mismatch: %+v", res)
	}

	// dry-run create
	createObj := makeManagedMonitor("PodMonitor", "monitoring", "pm-dry-new", "10s")
	res2, err := svc.ApplyManagedResources(ctx, ApplyResourcesRequest{Resources: []*unstructured.Unstructured{createObj}, DryRun: true})
	if err != nil {
		t.Fatal(err)
	}
	if res2.Results[0].Action != "created" {
		t.Fatalf("dry-run create predicted result mismatch: %+v", res2.Results[0])
	}

	// tracker unchanged
	atomic.StoreInt32(&dryRunActive, 0)
	stillOld, err := dyn.Resource(testGVRSVC).Namespace("monitoring").Get(ctx, "sm-dry", metav1.GetOptions{})
	if err != nil {
		t.Fatal(err)
	}
	if stillOld.GetResourceVersion() != "42" {
		t.Fatalf("dry-run mutated tracker resourceVersion: %q", stillOld.GetResourceVersion())
	}
	specStr := nestedSpecJSON(stillOld.Object)
	if !strings.Contains(specStr, "30s") {
		t.Fatalf("dry-run mutated tracker spec: %s", specStr)
	}
	if _, err := dyn.Resource(testGVRPM).Namespace("monitoring").Get(ctx, "pm-dry-new", metav1.GetOptions{}); err == nil {
		t.Fatal("dry-run create must not persist object in tracker")
	}

	// Verify DryRunAll query parameter actually sent to real HTTP API (since fake drops opts).
	var dryRunQueries []string
	var methods []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		methods = append(methods, r.Method)
		dryRunQueries = append(dryRunQueries, r.URL.Query().Get("dryRun"))
		w.Header().Set("Content-Type", "application/json")
		if r.Method == http.MethodGet {
			w.WriteHeader(404)
			_, _ = w.Write([]byte(`{"apiVersion":"v1","kind":"Status","metadata":{},"status":"Failure","reason":"NotFound","code":404}`))
			return
		}
		_, _ = w.Write([]byte(`{"apiVersion":"monitoring.coreos.com/v1","kind":"ServiceMonitor","metadata":{"name":"sm-http","namespace":"monitoring","uid":"u1","resourceVersion":"1","labels":{"app.kubernetes.io/managed-by":"kubepilot"}},"spec":{"endpoints":[{"port":"http"}]}}`))
	}))
	defer srv.Close()

	restCfg := &rest.Config{Host: srv.URL, TLSClientConfig: rest.TLSClientConfig{Insecure: true}}
	dynHTTP, err := dynamic.NewForConfig(restCfg)
	if err != nil {
		t.Fatal(err)
	}
	svcHTTP := NewService(nil, nil, "ctx")
	svcHTTP.DynamicClient = dynHTTP

	_, err = svcHTTP.ApplyManagedResources(ctx, ApplyResourcesRequest{
		Resources: []*unstructured.Unstructured{makeManagedMonitor("ServiceMonitor", "monitoring", "sm-http", "30s")},
		DryRun:    true,
	})
	if err != nil {
		t.Fatalf("http dry-run apply failed: %v", err)
	}
	_, err = svcHTTP.ApplyManagedResources(ctx, ApplyResourcesRequest{
		Resources: []*unstructured.Unstructured{makeManagedMonitor("ServiceMonitor", "monitoring", "sm-http", "30s")},
		DryRun:    false,
	})
	if err != nil {
		t.Fatalf("http non-dry apply failed: %v", err)
	}
	if len(methods) != 4 || methods[1] != http.MethodPost || methods[3] != http.MethodPost {
		t.Fatalf("unexpected HTTP sequence: %v", methods)
	}
	if dryRunQueries[1] != "All" || dryRunQueries[3] != "" {
		t.Fatalf("expected dryRun=All on dry_run and empty otherwise, got %v", dryRunQueries)
	}
}

func TestResourcesListFiltersAndPagination(t *testing.T) {
	sm1 := makeManagedMonitor("ServiceMonitor", "monitoring", "sm-a", "30s")
	sm1.SetLabels(map[string]string{
		"app.kubernetes.io/managed-by": "kubepilot",
		"kubepilot.io/component-type":  "kube-apiserver",
		"kubepilot.io/binding-id":      "b1",
	})
	sm2 := makeManagedMonitor("ServiceMonitor", "monitoring", "sm-b", "30s")
	sm2.SetLabels(map[string]string{
		"app.kubernetes.io/managed-by": "kubepilot",
		"kubepilot.io/component-type":  "etcd",
		"kubepilot.io/binding-id":      "b2",
	})
	unmanagedSM := makeMonitor("ServiceMonitor", "monitoring", "sm-unmanaged", map[string]string{"app.kubernetes.io/managed-by": "other"}, "30s")
	pm1 := makeManagedMonitor("PodMonitor", "monitoring", "pm-a", "30s")
	pm1.SetLabels(map[string]string{
		"app.kubernetes.io/managed-by": "kubepilot",
		"kubepilot.io/component-type":  "kube-apiserver",
		"kubepilot.io/binding-id":      "b1",
	})
	dyn := newTestDynamicFake(sm1, sm2, unmanagedSM, pm1)
	svc := NewService(nil, nil, "ctx")
	svc.DynamicClient = dyn
	ctx := context.Background()

	all, err := svc.ListManagedResources(ctx, ManagedResourceListParams{})
	if err != nil {
		t.Fatal(err)
	}
	if all.Count != 3 || len(all.Items) != 3 {
		t.Fatalf("expected 3 managed items only, got %+v", all)
	}

	filtered, err := svc.ListManagedResources(ctx, ManagedResourceListParams{Kind: "ServiceMonitor", Namespace: "monitoring", ComponentType: "kube-apiserver", BindingID: "b1"})
	if err != nil {
		t.Fatal(err)
	}
	if filtered.Count != 1 || filtered.Items[0].GetName() != "sm-a" {
		t.Fatalf("filter mismatch: %+v", filtered)
	}
	none, err := svc.ListManagedResources(ctx, ManagedResourceListParams{Kind: "ServiceMonitor", BindingID: "nonexistent"})
	if err != nil {
		t.Fatal(err)
	}
	b, _ := json.Marshal(none)
	if none.Count != 0 || !strings.Contains(string(b), `"items":[]`) {
		t.Fatalf("empty result must serialize items as []: %s", b)
	}

	if _, err := svc.ListManagedResources(ctx, ManagedResourceListParams{Kind: "Deployment"}); err == nil {
		t.Fatal("unsupported kind filter must be rejected")
	}
	if _, err := svc.ListManagedResources(ctx, ManagedResourceListParams{ComponentType: "bad,value"}); err == nil {
		t.Fatal("invalid component_type label value must be rejected")
	}
	if _, err := svc.ListManagedResources(ctx, ManagedResourceListParams{LabelSelector: "!!!invalid"}); err == nil {
		t.Fatal("invalid label_selector syntax must be rejected")
	}

	// pagination via continue tokens
	pageCalls := 0
	dyn2 := newTestDynamicFake()
	dyn2.PrependReactor("list", "services", func(action k8stesting.Action) (bool, runtime.Object, error) {
		pageCalls++
		_ = action
		list := &unstructured.UnstructuredList{}
		list.SetAPIVersion("v1")
		list.SetKind("ServiceList")
		if pageCalls == 1 {
			list.SetContinue("tok-page-2")
			item := makeUnstructured("v1", "Service", "monitoring", "s1", map[string]string{"app.kubernetes.io/managed-by": "kubepilot"}, map[string]any{})
			list.Items = append(list.Items, *item)
		} else if pageCalls == 2 {
			item := makeUnstructured("v1", "Service", "monitoring", "s2", map[string]string{"app.kubernetes.io/managed-by": "kubepilot"}, map[string]any{})
			list.Items = append(list.Items, *item)
		}
		return true, list, nil
	})
	svc2 := NewService(nil, nil, "ctx")
	svc2.DynamicClient = dyn2
	paged, err := svc2.ListManagedResources(ctx, ManagedResourceListParams{Kind: "Service"})
	if err != nil {
		t.Fatal(err)
	}
	if pageCalls != 2 || paged.Count != 2 {
		t.Fatalf("expected 2 pages fetched and 2 items, calls=%d count=%d", pageCalls, paged.Count)
	}
}

func TestResourcesDeleteBatchAuthorizationAndPreconditions(t *testing.T) {
	m1 := makeManagedMonitor("ServiceMonitor", "monitoring", "m1", "30s")
	m1.SetUID("uid-m1")
	m2 := makeManagedMonitor("PodMonitor", "monitoring", "m2", "30s")
	m2.SetUID("uid-m2")
	unmanaged := makeMonitor("ServiceMonitor", "monitoring", "other-mon", nil, "30s")
	unmanaged.SetUID("uid-other")

	dyn := newTestDynamicFake(m1, m2, unmanaged)
	svc := NewService(nil, nil, "ctx")
	svc.DynamicClient = dyn

	var deleteTargets []string
	dyn.PrependReactor("delete", "*", func(action k8stesting.Action) (bool, runtime.Object, error) {
		deleteTargets = append(deleteTargets, action.(k8stesting.DeleteAction).GetName())
		return false, nil, nil
	})

	ctx := context.Background()

	// 1. batch with one non-managed item -> whole batch 403, nothing deleted
	_, err := svc.DeleteManagedResources(ctx, DeleteResourcesRequest{
		Items: []DeleteResourceRef{
			{Kind: "ServiceMonitor", Namespace: "monitoring", Name: "m1"},
			{Kind: "Service", Namespace: "default", Name: "nonexistent"},
			{Kind: "ServiceMonitor", Namespace: "monitoring", Name: "other-mon"},
		},
	})
	assertAPIErrorCode(t, err, 403, "forbidden")
	if countActions(dyn.Actions(), "delete", "") != 0 {
		t.Fatal("no Delete must be issued when batch authorization fails")
	}
	if _, err := dyn.Resource(testGVRSVC).Namespace("monitoring").Get(ctx, "m1", metav1.GetOptions{}); err != nil {
		t.Fatal("m1 must still exist after rejected batch delete")
	}

	// 2. invalid input counts
	_, err = svc.DeleteManagedResources(ctx, DeleteResourcesRequest{})
	assertAPIErrorCode(t, err, 422, "validation_error")
	many := make([]DeleteResourceRef, 101)
	for i := range many {
		many[i] = DeleteResourceRef{Kind: "ServiceMonitor", Namespace: "monitoring", Name: "x"}
	}
	_, err = svc.DeleteManagedResources(ctx, DeleteResourcesRequest{Items: many})
	assertAPIErrorCode(t, err, 422, "validation_error")

	// 3. valid delete + idempotent not found, with UID precondition
	res, err := svc.DeleteManagedResources(ctx, DeleteResourcesRequest{
		Items: []DeleteResourceRef{
			{Kind: "ServiceMonitor", Namespace: "monitoring", Name: "m1"},
			{Kind: "PodMonitor", Namespace: "monitoring", Name: "missing-pm"},
			{Kind: "PodMonitor", Namespace: "monitoring", Name: "m2"},
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	if res.DeletedCount != 2 || len(res.Results) != 3 {
		t.Fatalf("unexpected delete result counts: %+v", res)
	}
	if !res.Results[0].Deleted || res.Results[0].NotFound || res.Results[1].Deleted || !res.Results[1].NotFound || !res.Results[2].Deleted {
		t.Fatalf("unexpected per-item delete flags: %+v", res.Results)
	}
	// client-go v0.31 fake dynamic client drops DeleteOptions via NewDeleteAction; verify
	// exact DeleteOptions builder used by DeleteManagedResources plus delete targets.
	if len(deleteTargets) != 2 || deleteTargets[0] != "m1" || deleteTargets[1] != "m2" {
		t.Fatalf("unexpected delete targets: %v", deleteTargets)
	}
	for _, uid := range []types.UID{"uid-m1", "uid-m2"} {
		opts := deleteOptionsWithUID(uid)
		if opts.Preconditions == nil || opts.Preconditions.UID == nil || *opts.Preconditions.UID != uid {
			t.Fatalf("UID precondition missing for %s: %+v", uid, opts)
		}
	}
	if opts := deleteOptionsWithUID(""); opts.Preconditions != nil {
		t.Fatalf("expected nil preconditions for empty UID: %+v", opts)
	}
}
