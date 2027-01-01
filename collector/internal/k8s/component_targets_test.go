package k8s

import (
	"context"
	"net"
	"testing"

	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/client-go/kubernetes/fake"
)

func TestComponentTargetsDiscovery(t *testing.T) {
	mkPod := func(name string, labels map[string]string, ip, phase string, args ...string) *corev1.Pod {
		return &corev1.Pod{
			ObjectMeta: metav1.ObjectMeta{
				Name: name, Namespace: "kube-system", UID: types.UID("uid-" + name), Labels: labels, Annotations: map[string]string{"a": "b"},
			},
			Spec: corev1.PodSpec{
				NodeName:   "node-" + name,
				Containers: []corev1.Container{{Name: "main", Image: "img", Args: args}},
			},
			Status: corev1.PodStatus{
				Phase:   corev1.PodPhase(phase),
				PodIP:   ip,
				HostIP:  "192.168.1.10",
				Conditions: []corev1.PodCondition{{Type: corev1.PodReady, Status: corev1.ConditionTrue}},
			},
		}
	}
	p1 := mkPod("apiserver-1", map[string]string{"component": "kube-apiserver"}, "10.0.0.1", "Running", "--secure-port=6443")
	p1.Name = "kube-apiserver-node1"
	p2 := mkPod("etcd-1", map[string]string{"component": "etcd"}, "10.0.0.2", "Running", "--listen-metrics-urls=http://127.0.0.1:2381")
	p2.Name = "etcd-node1"
	p3 := mkPod("sched-1", map[string]string{"component": "kube-scheduler"}, "10.0.0.3", "Running", "--bind-address=127.0.0.1")
	p3.Name = "kube-scheduler-node1"
	p4 := mkPod("cm-1", nil, "10.0.0.4", "Running")
	p4.Name = "kube-controller-manager-node1"
	p5 := mkPod("dns-1", map[string]string{"k8s-app": "kube-dns"}, "10.0.0.5", "Running")
	p5.Name = "coredns-77f9"
	p6 := mkPod("other", map[string]string{"app": "foo"}, "10.0.0.6", "Running")
	p6.Name = "unrelated-pod"

	svcDNS := &corev1.Service{
		ObjectMeta: metav1.ObjectMeta{Name: "kube-dns", Namespace: "kube-system"},
		Spec: corev1.ServiceSpec{
			Selector: map[string]string{"k8s-app": "kube-dns"},
			Ports:    []corev1.ServicePort{{Name: "metrics", Port: 9153}},
		},
	}
	svcAPI := &corev1.Service{
		ObjectMeta: metav1.ObjectMeta{Name: "kubernetes", Namespace: "default"},
		Spec: corev1.ServiceSpec{
			Ports: []corev1.ServicePort{{Name: "https", Port: 443}},
		},
	}

	cs := fake.NewSimpleClientset([]runtime.Object{p1, p2, p3, p4, p5, p6, svcDNS, svcAPI}...)
	svc := NewService(cs, nil, "ctx-test")
	svc.TCPProbe = func(ctx context.Context, addr string) bool {
		return addr != "10.0.0.4:10257"
	}

	res, err := svc.GetComponentTargets(context.Background())
	if err != nil {
		t.Fatalf("GetComponentTargets failed: %v", err)
	}
	if res.Context != "ctx-test" || res.CollectedAt == "" {
		t.Fatalf("unexpected context/collected_at: %+v", res)
	}
	if len(res.Items) != 5 {
		t.Fatalf("expected 5 component items, got %d", len(res.Items))
	}

	byType := map[string]ComponentTargetItem{}
	for _, it := range res.Items {
		byType[it.ComponentType] = it
	}

	api := byType["kube-apiserver"]
	if api.Port != 6443 || api.Scheme != "https" || api.MetricsPath != "/metrics" || api.Instance != "10.0.0.1:6443" || api.Endpoint != "https://10.0.0.1:6443" {
		t.Fatalf("apiserver target mismatch: %+v", api)
	}
	if api.LoopbackBound || !api.TCPReachable || !api.Ready {
		t.Fatalf("apiserver flags mismatch: %+v", api)
	}
	if api.ServiceName != "kubernetes" || api.ServiceNamespace != "default" || api.ServicePortName != "https" {
		t.Fatalf("apiserver service association mismatch: %+v", api)
	}

	etcd := byType["etcd"]
	if etcd.Port != 2381 || etcd.Scheme != "http" || !etcd.LoopbackBound {
		t.Fatalf("etcd target mismatch: %+v", etcd)
	}

	sched := byType["kube-scheduler"]
	if sched.Port != 10259 || sched.Scheme != "https" || !sched.LoopbackBound {
		t.Fatalf("scheduler target mismatch: %+v", sched)
	}

	cm := byType["kube-controller-manager"]
	if cm.Port != 10257 || cm.Scheme != "https" || cm.TCPReachable || cm.ComponentLabel != "kube-controller-manager" {
		t.Fatalf("controller-manager fallback mismatch: %+v", cm)
	}
	if cm.Annotations["a"] != "b" || cm.Labels == nil {
		t.Fatalf("labels/annotations missing: %+v", cm)
	}

	dns := byType["coredns"]
	if dns.Port != 9153 || dns.Scheme != "http" || dns.ServiceName != "kube-dns" || dns.ServiceNamespace != "kube-system" || dns.ServicePortName != "metrics" {
		t.Fatalf("coredns service association mismatch: %+v", dns)
	}
}

func TestDefaultTCPProbe(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			_ = c.Close()
		}
	}()
	if !defaultTCPProbe(context.Background(), ln.Addr().String()) {
		t.Fatal("expected TCP probe to succeed on listening socket")
	}
	_ = ln.Close()
	if defaultTCPProbe(context.Background(), ln.Addr().String()) {
		t.Fatal("expected TCP probe to fail on closed socket")
	}
}

func TestServiceProviderReplacementClosesOldService(t *testing.T) {
	cs := fake.NewSimpleClientset()
	svc := NewService(cs, nil, "ctx")
	if svc.ctx == nil || svc.ctx.Err() != nil {
		t.Fatal("service context should be alive")
	}
	svc.Close()
	if svc.ctx.Err() != context.Canceled {
		t.Fatalf("expected service context canceled after Close, got %v", svc.ctx.Err())
	}
	svc.Close() // idempotent
}
