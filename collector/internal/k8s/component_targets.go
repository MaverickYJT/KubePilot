package k8s

import (
	"context"
	"fmt"
	"net"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/kubernetes"
)

type ComponentTargetItem struct {
	ComponentType      string            `json:"component_type"`
	ComponentLabel     string            `json:"component_label"`
	UID                string            `json:"uid"`
	PodName            string            `json:"pod_name"`
	Namespace          string            `json:"namespace"`
	NodeName           string            `json:"node_name"`
	PodIP              string            `json:"pod_ip"`
	HostIP             string            `json:"host_ip"`
	Instance           string            `json:"instance"`
	Endpoint           string            `json:"endpoint"`
	Scheme             string            `json:"scheme"`
	Port               int32             `json:"port"`
	MetricsPath        string            `json:"metrics_path"`
	Ready              bool              `json:"ready"`
	Phase              string            `json:"phase"`
	LoopbackBound      bool              `json:"loopback_bound"`
	TCPReachable       bool              `json:"tcp_reachable"`
	Labels             map[string]string `json:"labels"`
	Annotations        map[string]string `json:"annotations"`
	ServiceName        string            `json:"service_name"`
	ServiceNamespace   string            `json:"service_namespace"`
	ServicePortName    string            `json:"service_port_name"`
	Notes              []string          `json:"notes"`
}

type ComponentTargetsResponse struct {
	Context     string                `json:"context"`
	CollectedAt string                `json:"collected_at"`
	Items       []ComponentTargetItem `json:"items"`
}

type componentSpec struct {
	componentType string
	scheme        string
	port          int32
}

var componentSpecs = map[string]componentSpec{
	"kube-apiserver":           {componentType: "kube-apiserver", scheme: "https", port: 6443},
	"etcd":                     {componentType: "etcd", scheme: "http", port: 2381},
	"kube-scheduler":           {componentType: "kube-scheduler", scheme: "https", port: 10259},
	"kube-controller-manager":  {componentType: "kube-controller-manager", scheme: "https", port: 10257},
	"coredns":                  {componentType: "coredns", scheme: "http", port: 9153},
}

func classifyComponentPod(pod *corev1.Pod) (componentSpec, string, bool) {
	componentLabel := ""
	if v := pod.Labels["component"]; v != "" {
		componentLabel = v
		if spec, ok := componentSpecs[v]; ok {
			return spec, componentLabel, true
		}
	}
	if v := pod.Labels["k8s-app"]; v == "kube-dns" || v == "coredns" {
		componentLabel = v
		return componentSpecs["coredns"], componentLabel, true
	}
	name := pod.Name
	switch {
	case strings.HasPrefix(name, "kube-apiserver"):
		return componentSpecs["kube-apiserver"], "kube-apiserver", true
	case strings.HasPrefix(name, "etcd"):
		return componentSpecs["etcd"], "etcd", true
	case strings.HasPrefix(name, "kube-scheduler"):
		return componentSpecs["kube-scheduler"], "kube-scheduler", true
	case strings.HasPrefix(name, "kube-controller-manager"):
		return componentSpecs["kube-controller-manager"], "kube-controller-manager", true
	case strings.HasPrefix(name, "coredns"), strings.HasPrefix(name, "kube-dns"):
		if componentLabel == "" {
			componentLabel = "kube-dns"
		}
		return componentSpecs["coredns"], componentLabel, true
	}
	return componentSpec{}, "", false
}

func detectLoopbackBound(pod *corev1.Pod) bool {
	isLoopbackAddr := func(addr string) bool {
		addr = strings.TrimSpace(addr)
		addr = strings.Trim(addr, `"'`)
		return addr == "127.0.0.1" || addr == "::1" || addr == "localhost"
	}
	checkArgs := func(args []string) bool {
		for i, arg := range args {
			arg = strings.TrimSpace(arg)
			if strings.HasPrefix(arg, "--bind-address=") {
				if isLoopbackAddr(strings.TrimPrefix(arg, "--bind-address=")) {
					return true
				}
			} else if arg == "--bind-address" && i+1 < len(args) {
				if isLoopbackAddr(args[i+1]) {
					return true
				}
			}
			if strings.HasPrefix(arg, "--listen-metrics-urls=") {
				val := strings.TrimPrefix(arg, "--listen-metrics-urls=")
				for _, u := range strings.Split(val, ",") {
					u = strings.TrimSpace(strings.Trim(u, `"'`))
					if strings.HasPrefix(u, "http://127.0.0.1") || strings.HasPrefix(u, "https://127.0.0.1") ||
						strings.HasPrefix(u, "http://[::1]") || strings.HasPrefix(u, "http://localhost") ||
						strings.HasPrefix(u, "https://localhost") {
						return true
					}
				}
			} else if arg == "--listen-metrics-urls" && i+1 < len(args) {
				val := args[i+1]
				if strings.Contains(val, "://127.0.0.1") || strings.Contains(val, "://[::1]") || strings.Contains(val, "://localhost") {
					return true
				}
			}
		}
		return false
	}
	for _, c := range pod.Spec.Containers {
		combined := append(append([]string{}, c.Command...), c.Args...)
		if checkArgs(combined) {
			return true
		}
	}
	return false
}

func defaultTCPProbe(ctx context.Context, address string) bool {
	d := net.Dialer{Timeout: 350 * time.Millisecond}
	conn, err := d.DialContext(ctx, "tcp", address)
	if err != nil {
		return false
	}
	_ = conn.Close()
	return true
}

func podReadyStatus(pod *corev1.Pod) bool {
	for _, c := range pod.Status.Conditions {
		if c.Type == corev1.PodReady {
			return c.Status == corev1.ConditionTrue
		}
	}
	return pod.Status.Phase == corev1.PodRunning
}

func (s *Service) GetComponentTargets(ctx context.Context) (*ComponentTargetsResponse, error) {
	pods, err := listAllPods(ctx, s.Clientset, "kube-system", metav1.ListOptions{})
	if err != nil {
		return nil, err
	}
	svcs, svcErr := listAllServices(ctx, s.Clientset, "")
	if svcErr != nil {
		svcs = nil
	}

	findService := func(ns, name string) *corev1.Service {
		for i := range svcs {
			if svcs[i].Namespace == ns && svcs[i].Name == name {
				return &svcs[i]
			}
		}
		return nil
	}
	servicePortName := func(svc *corev1.Service, port int32) string {
		if svc == nil {
			return ""
		}
		for _, p := range svc.Spec.Ports {
			if p.Port == port {
				return p.Name
			}
		}
		for _, p := range svc.Spec.Ports {
			if strings.Contains(strings.ToLower(p.Name), "metric") {
				return p.Name
			}
		}
		if len(svc.Spec.Ports) > 0 {
			return svc.Spec.Ports[0].Name
		}
		return ""
	}
	matchServiceSelector := func(svc *corev1.Service, labels map[string]string) bool {
		if len(svc.Spec.Selector) == 0 || len(labels) == 0 {
			return false
		}
		for k, v := range svc.Spec.Selector {
			if lv, ok := labels[k]; !ok || lv != v {
				return false
			}
		}
		return true
	}

	probe := s.TCPProbe
	if probe == nil {
		probe = defaultTCPProbe
	}

	type targetJob struct {
		item ComponentTargetItem
		addr string
	}
	jobs := make([]targetJob, 0)
	for i := range pods {
		pod := &pods[i]
		spec, compLabel, ok := classifyComponentPod(pod)
		if !ok {
			continue
		}
		ip := pod.Status.PodIP
		instance := ""
		endpoint := ""
		addr := ""
		if ip != "" {
			addr = net.JoinHostPort(ip, strconv.Itoa(int(spec.port)))
			instance = addr
			endpoint = spec.scheme + "://" + addr
		}
		loopback := detectLoopbackBound(pod)
		notes := []string{}
		if loopback {
			notes = append(notes, "metrics endpoint bound to loopback")
		}

		item := ComponentTargetItem{
			ComponentType:   spec.componentType,
			ComponentLabel:  compLabel,
			UID:             string(pod.UID),
			PodName:         pod.Name,
			Namespace:       pod.Namespace,
			NodeName:        pod.Spec.NodeName,
			PodIP:           ip,
			HostIP:          pod.Status.HostIP,
			Instance:        instance,
			Endpoint:        endpoint,
			Scheme:          spec.scheme,
			Port:            spec.port,
			MetricsPath:     "/metrics",
			Ready:           podReadyStatus(pod),
			Phase:           string(pod.Status.Phase),
			LoopbackBound:   loopback,
			Labels:          stringMap(pod.Labels),
			Annotations:     stringMap(pod.Annotations),
			Notes:           notes,
		}

		var svc *corev1.Service
		switch spec.componentType {
		case "coredns":
			svc = findService("kube-system", "kube-dns")
		case "kube-apiserver":
			svc = findService("default", "kubernetes")
			if svc == nil {
				svc = findService("kube-system", "kubernetes")
			}
		}
		if svc == nil {
			for j := range svcs {
				cand := &svcs[j]
				if cand.Namespace != pod.Namespace {
					continue
				}
				if matchServiceSelector(cand, pod.Labels) {
					for _, p := range cand.Spec.Ports {
						if p.Port == spec.port || (p.TargetPort.IntVal == spec.port && p.TargetPort.Type == 0) {
							svc = cand
							break
						}
					}
				}
				if svc != nil {
					break
				}
			}
		}
		if svc != nil {
			item.ServiceName = svc.Name
			item.ServiceNamespace = svc.Namespace
			item.ServicePortName = servicePortName(svc, spec.port)
		}
		jobs = append(jobs, targetJob{item: item, addr: addr})
	}

	items := make([]ComponentTargetItem, len(jobs))
	var wg sync.WaitGroup
	sem := make(chan struct{}, 16)
	for i := range jobs {
		wg.Add(1)
		go func(i int, j targetJob) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()
			item := j.item
			if j.addr != "" {
				pctx, cancel := context.WithTimeout(ctx, 600*time.Millisecond)
				item.TCPReachable = probe(pctx, j.addr)
				cancel()
			}
			if !item.TCPReachable {
				item.Notes = append(item.Notes, fmt.Sprintf("tcp probe to %s unreachable", j.addr))
			}
			items[i] = item
		}(i, jobs[i])
	}
	wg.Wait()

	sort.Slice(items, func(i, j int) bool {
		if items[i].ComponentType != items[j].ComponentType {
			return items[i].ComponentType < items[j].ComponentType
		}
		return items[i].PodName < items[j].PodName
	})

	return &ComponentTargetsResponse{
		Context:     s.CurrentContext,
		CollectedAt: time.Now().UTC().Format(time.RFC3339),
		Items:       items,
	}, nil
}

func listAllPods(ctx context.Context, cs kubernetes.Interface, namespace string, opts metav1.ListOptions) ([]corev1.Pod, error) {
	if opts.Limit == 0 {
		opts.Limit = 500
	}
	out := make([]corev1.Pod, 0)
	for {
		list, err := cs.CoreV1().Pods(namespace).List(ctx, opts)
		if err != nil {
			return nil, err
		}
		out = append(out, list.Items...)
		if list.Continue == "" {
			break
		}
		opts.Continue = list.Continue
	}
	return out, nil
}

func listAllServices(ctx context.Context, cs kubernetes.Interface, namespace string) ([]corev1.Service, error) {
	opts := metav1.ListOptions{Limit: 500}
	out := make([]corev1.Service, 0)
	for {
		list, err := cs.CoreV1().Services(namespace).List(ctx, opts)
		if err != nil {
			return nil, err
		}
		out = append(out, list.Items...)
		if list.Continue == "" {
			break
		}
		opts.Continue = list.Continue
	}
	return out, nil
}
