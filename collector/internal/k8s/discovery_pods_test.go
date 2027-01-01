package k8s

import (
	"context"
	"encoding/json"
	"strings"
	"testing"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/util/intstr"
	"k8s.io/client-go/kubernetes/fake"
	"k8s.io/utils/ptr"
)

func TestDiscoveryPodsSnapshot(t *testing.T) {
	created := metav1.NewTime(metav1.Now().UTC().Truncate(1000000000))
	deployUID := "deploy-uid-1"
	rs := &appsv1.ReplicaSet{
		ObjectMeta: metav1.ObjectMeta{
			Name: "web-abc123", Namespace: "app-ns", UID: "rs-uid-1",
			OwnerReferences: []metav1.OwnerReference{{Kind: "Deployment", Name: "web", UID: types.UID(deployUID), Controller: ptr.To(true)}},
		},
	}
	stsUID := "sts-uid"
	pod1 := &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{
			Name: "web-abc123-xyz", Namespace: "app-ns", UID: "pod-uid-1", ResourceVersion: "11",
			Labels:      map[string]string{"app": "web", "tier": "backend"},
			Annotations: map[string]string{"prometheus.io/scrape": "true"},
			CreationTimestamp: created,
			OwnerReferences: []metav1.OwnerReference{
				{Kind: "ReplicaSet", Name: "web-abc123", UID: "rs-uid-1", Controller: ptr.To(true)},
			},
		},
		Spec: corev1.PodSpec{
			NodeName:           "node-1",
			ServiceAccountName: "web-sa",
			Containers: []corev1.Container{
				{
					Name: "app", Image: "registry.example.com/web:1.2",
					Command: []string{"/entrypoint.sh"}, Args: []string{"--port=8080"},
					Ports: []corev1.ContainerPort{{Name: "http", ContainerPort: 8080, Protocol: corev1.ProtocolTCP, HostPort: 18080}},
					Env: []corev1.EnvVar{
						{Name: "APP_ENV", Value: "prod"},
						{Name: "DB_PASSWORD", Value: "super-secret"},
						{Name: "API_TOKEN", Value: "tok"},
						{Name: "MY_SECRET_KEY", Value: "sk"},
						{Name: "CREDENTIAL_ID", Value: "cred"},
						{Name: "AUTH_HEADER", Value: "auth"},
						{Name: "CONFIG_VALUE_FROM", ValueFrom: &corev1.EnvVarSource{SecretKeyRef: &corev1.SecretKeySelector{LocalObjectReference: corev1.LocalObjectReference{Name: "sec"}, Key: "password"}}},
					},
				},
			},
		},
		Status: corev1.PodStatus{
			Phase: corev1.PodRunning, PodIP: "10.1.2.3",
			Conditions: []corev1.PodCondition{{Type: corev1.PodReady, Status: corev1.ConditionTrue}},
			ContainerStatuses: []corev1.ContainerStatus{
				{Name: "app", Ready: true, RestartCount: 2, ImageID: "sha256:abcdef", State: corev1.ContainerState{Running: &corev1.ContainerStateRunning{}}},
			},
		},
	}
	pod2 := &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{
			Name: "sts-pod-0", Namespace: "app-ns", UID: "pod-uid-2", Labels: map[string]string{"app": "sts"},
			OwnerReferences: []metav1.OwnerReference{{Kind: "StatefulSet", Name: "sts-app", UID: types.UID(stsUID), Controller: ptr.To(true)}},
		},
		Spec: corev1.PodSpec{Containers: []corev1.Container{{Name: "c", Image: "img:1"}}},
		Status: corev1.PodStatus{Phase: corev1.PodPending},
	}
	svcWeb := &corev1.Service{
		ObjectMeta: metav1.ObjectMeta{Name: "web-svc", Namespace: "app-ns"},
		Spec: corev1.ServiceSpec{
			Selector:  map[string]string{"app": "web"},
			ClusterIP: "10.96.0.10",
			Ports:     []corev1.ServicePort{{Name: "http", Port: 80, TargetPort: intstr.FromInt(8080)}, {Name: "named", Port: 8080, TargetPort: intstr.FromString("http")}},
		},
	}
	svcHeadless := &corev1.Service{
		ObjectMeta: metav1.ObjectMeta{Name: "web-headless", Namespace: "app-ns"},
		Spec: corev1.ServiceSpec{
			Selector: map[string]string{"app": "web"}, ClusterIP: "None",
			Ports: []corev1.ServicePort{{Name: "http", Port: 8080}},
		},
	}
	svcOtherNS := &corev1.Service{
		ObjectMeta: metav1.ObjectMeta{Name: "web-svc-other", Namespace: "other-ns"},
		Spec: corev1.ServiceSpec{Selector: map[string]string{"app": "web"}},
	}
	svcOtherSelector := &corev1.Service{
		ObjectMeta: metav1.ObjectMeta{Name: "other-svc", Namespace: "app-ns"},
		Spec: corev1.ServiceSpec{Selector: map[string]string{"app": "different"}},
	}
	cs := fake.NewSimpleClientset([]runtime.Object{pod1, pod2, rs, svcWeb, svcHeadless, svcOtherNS, svcOtherSelector}...)
	svc := NewService(cs, nil, "ctx")

	// label_selector filter
	filtered, err := svc.ListDiscoveryPods(context.Background(), "app-ns", "app=web")
	if err != nil {
		t.Fatalf("ListDiscoveryPods failed: %v", err)
	}
	if len(filtered.Items) != 1 {
		t.Fatalf("expected 1 pod with label_selector app=web, got %d", len(filtered.Items))
	}

	full, err := svc.ListDiscoveryPods(context.Background(), "app-ns", "")
	if err != nil {
		t.Fatal(err)
	}
	if len(full.Items) != 2 {
		t.Fatalf("expected 2 pods, got %d", len(full.Items))
	}
	var p1 *DiscoveryPodItem
	for i := range full.Items {
		if full.Items[i].Name == pod1.Name {
			p1 = &full.Items[i]
		}
	}
	if p1 == nil {
		t.Fatal("pod1 missing")
	}
	if p1.WorkloadKind != "Deployment" || p1.WorkloadName != "web" {
		t.Fatalf("workload derivation RS->Deployment failed: %+v", p1)
	}
	if p1.Labels["app"] != "web" || p1.Annotations["prometheus.io/scrape"] != "true" || p1.ServiceAccountName != "web-sa" {
		t.Fatalf("metadata mismatch: %+v", p1)
	}
	if len(p1.OwnerReferences) != 1 || p1.OwnerReferences[0].Kind != "ReplicaSet" {
		t.Fatalf("owner_references mismatch: %+v", p1.OwnerReferences)
	}
	if p1.RestartCount != 2 || !p1.Ready || p1.Phase != "Running" || p1.CreatedAt == "" || p1.PodIP != "10.1.2.3" {
		t.Fatalf("status fields mismatch: %+v", p1)
	}
	c0 := p1.Containers[0]
	if c0.ImageID != "sha256:abcdef" || c0.State != "running" || c0.RestartCount != 2 || !c0.Ready || c0.Ports[0].Port != 8080 || c0.Ports[0].HostPort != 18080 || c0.Ports[0].ContainerPort != 8080 {
		t.Fatalf("container fields mismatch: %+v", c0)
	}

	// env filtering
	envNames := map[string]*string{}
	for _, e := range c0.Env {
		envNames[e.Name] = e.Value
	}
	for _, forbidden := range []string{"DB_PASSWORD", "API_TOKEN", "MY_SECRET_KEY", "CREDENTIAL_ID", "AUTH_HEADER"} {
		if _, ok := envNames[forbidden]; ok {
			t.Fatalf("sensitive env %s leaked", forbidden)
		}
	}
	if v, ok := envNames["APP_ENV"]; !ok || v == nil || *v != "prod" {
		t.Fatalf("APP_ENV missing or wrong: %v", envNames)
	}
	if v, ok := envNames["CONFIG_VALUE_FROM"]; !ok || v != nil {
		t.Fatalf("Secret valueFrom env should exist without value: %v", envNames)
	}
	rawJSON, _ := json.Marshal(c0)
	var rawMap map[string]any
	_ = json.Unmarshal(rawJSON, &rawMap)
	for _, item := range rawMap["env"].([]any) {
		m := item.(map[string]any)
		if m["name"] == "CONFIG_VALUE_FROM" {
			if _, exists := m["value"]; exists {
				t.Fatalf("valueFrom env must omit value key in JSON: %s", rawJSON)
			}
		}
	}

	// services matching
	if len(p1.Services) != 2 {
		t.Fatalf("expected 2 matching services, got %+v", p1.Services)
	}
	svcNames := map[string]bool{}
	for _, s := range p1.Services {
		svcNames[s.Name] = true
		if s.Name == "web-svc" {
			if s.Ports[0].TargetPort != int32(8080) && s.Ports[1].TargetPort != "http" {
				t.Fatalf("target_port types wrong: %+v", s.Ports)
			}
		}
	}
	if !svcNames["web-svc"] || !svcNames["web-headless"] {
		t.Fatalf("missing expected services: %+v", p1.Services)
	}

	// fingerprint stability vs changes
	baseFP := p1.MetadataFingerprint
	if len(baseFP) != 64 {
		t.Fatalf("expected sha256 hex fingerprint, got %q", baseFP)
	}
	clone := pod1.DeepCopy()
	clone.ResourceVersion = "999"
	clone.Status.Phase = corev1.PodSucceeded
	cs2 := fake.NewSimpleClientset([]runtime.Object{clone, rs}...)
	svc2 := NewService(cs2, nil, "ctx")
	r2, _ := svc2.ListDiscoveryPods(context.Background(), "app-ns", "")
	if r2.Items[0].MetadataFingerprint != baseFP {
		t.Fatal("fingerprint should be stable across resourceVersion/phase changes")
	}

	// label change -> fingerprint changes
	clone2 := pod1.DeepCopy()
	clone2.Labels["tier"] = "frontend"
	cs3 := fake.NewSimpleClientset([]runtime.Object{clone2, rs}...)
	r3, _ := NewService(cs3, nil, "ctx").ListDiscoveryPods(context.Background(), "", "")
	if r3.Items[0].MetadataFingerprint == baseFP {
		t.Fatal("fingerprint should change when labels change")
	}

	// secret env value change -> fingerprint must NOT change
	clone3 := pod1.DeepCopy()
	clone3.Spec.Containers[0].Env[1].Value = "different-password"
	cs4 := fake.NewSimpleClientset([]runtime.Object{clone3, rs}...)
	r4, _ := NewService(cs4, nil, "ctx").ListDiscoveryPods(context.Background(), "", "")
	if r4.Items[0].MetadataFingerprint != baseFP {
		t.Fatal("fingerprint must ignore sensitive env values")
	}

	// non-sensitive env change -> fingerprint changes
	clone4 := pod1.DeepCopy()
	clone4.Spec.Containers[0].Env[0].Value = "staging"
	cs5 := fake.NewSimpleClientset([]runtime.Object{clone4, rs}...)
	r5, _ := NewService(cs5, nil, "ctx").ListDiscoveryPods(context.Background(), "", "")
	if r5.Items[0].MetadataFingerprint == baseFP {
		t.Fatal("fingerprint must change on non-sensitive env change")
	}

	// image/command/args change
	clone5 := pod1.DeepCopy()
	clone5.Spec.Containers[0].Args = []string{"--port=9090"}
	cs6 := fake.NewSimpleClientset([]runtime.Object{clone5, rs}...)
	r6, _ := NewService(cs6, nil, "ctx").ListDiscoveryPods(context.Background(), "", "")
	if r6.Items[0].MetadataFingerprint == baseFP {
		t.Fatal("fingerprint must change on args change")
	}

	// second pod StatefulSet workload & pod_ip etc
	for _, it := range full.Items {
		if it.Name == pod2.Name {
			if it.WorkloadKind != "StatefulSet" || it.WorkloadName != "sts-app" {
				t.Fatalf("StatefulSet owner mapping failed: %+v", it)
			}
			if it.Phase != "Pending" || strings.Contains(it.MetadataFingerprint, "!") {
				t.Fatalf("unexpected phase/fingerprint: %+v", it)
			}
		}
	}
}
