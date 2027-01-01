package k8s

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"sort"
	"strings"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/labels"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/kubernetes"
)

type DiscoveryPodOwnerRef struct {
	Kind string `json:"kind"`
	Name string `json:"name"`
	UID  string `json:"uid"`
}

type DiscoveryPodPort struct {
	Name          string `json:"name"`
	Port          int32  `json:"port"`
	ContainerPort int32  `json:"container_port"`
	Protocol      string `json:"protocol"`
	HostPort      int32  `json:"host_port"`
}

type DiscoveryPodEnv struct {
	Name  string  `json:"name"`
	Value *string `json:"value,omitempty"`
}

type DiscoveryPodContainer struct {
	Name         string              `json:"name"`
	Image        string              `json:"image"`
	ImageID      string              `json:"image_id"`
	Command      []string            `json:"command"`
	Args         []string            `json:"args"`
	Ports        []DiscoveryPodPort  `json:"ports"`
	Env          []DiscoveryPodEnv   `json:"env"`
	State        string              `json:"state"`
	Ready        bool                `json:"ready"`
	RestartCount int32               `json:"restart_count"`
}

type DiscoveryServicePort struct {
	Name       string      `json:"name"`
	Port       int32       `json:"port"`
	TargetPort interface{} `json:"target_port"`
}

type DiscoveryServiceRef struct {
	Name      string                 `json:"name"`
	Namespace string                 `json:"namespace"`
	ClusterIP string                 `json:"cluster_ip"`
	Ports     []DiscoveryServicePort `json:"ports"`
}

type DiscoveryPodItem struct {
	UID                string                 `json:"uid"`
	Name               string                 `json:"name"`
	Namespace          string                 `json:"namespace"`
	NodeName           string                 `json:"node_name"`
	PodIP              string                 `json:"pod_ip"`
	Phase              string                 `json:"phase"`
	ResourceVersion    string                 `json:"resource_version"`
	CreatedAt          string                 `json:"created_at"`
	Ready              bool                   `json:"ready"`
	RestartCount       int32                  `json:"restart_count"`
	Labels             map[string]string      `json:"labels"`
	Annotations        map[string]string      `json:"annotations"`
	WorkloadKind       string                 `json:"workload_kind"`
	WorkloadName       string                 `json:"workload_name"`
	ServiceAccountName string                 `json:"service_account_name"`
	OwnerReferences    []DiscoveryPodOwnerRef `json:"owner_references"`
	Containers         []DiscoveryPodContainer `json:"containers"`
	Services           []DiscoveryServiceRef  `json:"services"`
	MetadataFingerprint string                `json:"metadata_fingerprint"`
}

type DiscoveryPodsResponse struct {
	Items           []DiscoveryPodItem `json:"items"`
	ResourceVersion string             `json:"resource_version"`
	CollectedAt     string             `json:"collected_at"`
}

var sensitiveEnvMarkers = []string{"PASSWORD", "SECRET", "TOKEN", "KEY", "CREDENTIAL", "AUTH"}

func isSensitiveEnvName(name string) bool {
	upper := strings.ToUpper(name)
	for _, m := range sensitiveEnvMarkers {
		if strings.Contains(upper, m) {
			return true
		}
	}
	return false
}

func canonicalSHA256(v any) string {
	b, _ := json.Marshal(v)
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:])
}

func nonNilStrings(s []string) []string {
	if s == nil {
		return []string{}
	}
	return s
}

func listAllReplicaSets(ctx context.Context, cs kubernetes.Interface, namespace string) ([]appsv1.ReplicaSet, error) {
	opts := metav1.ListOptions{Limit: 500}
	out := make([]appsv1.ReplicaSet, 0)
	for {
		list, err := cs.AppsV1().ReplicaSets(namespace).List(ctx, opts)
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

func pickOwnerRef(refs []metav1.OwnerReference) *metav1.OwnerReference {
	for i := range refs {
		if refs[i].Controller != nil && *refs[i].Controller {
			return &refs[i]
		}
	}
	if len(refs) > 0 {
		return &refs[0]
	}
	return nil
}

func deriveWorkload(pod *corev1.Pod, rsMap map[string]*appsv1.ReplicaSet) (string, string) {
	owner := pickOwnerRef(pod.OwnerReferences)
	if owner == nil {
		return "", ""
	}
	if owner.Kind == "ReplicaSet" {
		rs := rsMap[pod.Namespace+"/"+owner.Name]
		if rs == nil && owner.UID != "" {
			// fallback lookup by UID handled by caller map key if needed
			rs = rsMap["uid/"+string(owner.UID)]
		}
		if rs != nil {
			if deployOwner := pickOwnerRef(rs.OwnerReferences); deployOwner != nil && deployOwner.Kind == "Deployment" {
				return "Deployment", deployOwner.Name
			}
		}
	}
	return owner.Kind, owner.Name
}

func buildContainerDTOs(pod *corev1.Pod) ([]DiscoveryPodContainer, []containerFingerprint) {
	statusByName := make(map[string]corev1.ContainerStatus, len(pod.Status.ContainerStatuses))
	for _, st := range pod.Status.ContainerStatuses {
		statusByName[st.Name] = st
	}

	containers := make([]DiscoveryPodContainer, 0, len(pod.Spec.Containers))
	fps := make([]containerFingerprint, 0, len(pod.Spec.Containers))
	for _, c := range pod.Spec.Containers {
		st, hasSt := statusByName[c.Name]
		ports := make([]DiscoveryPodPort, 0, len(c.Ports))
		for _, p := range c.Ports {
			proto := string(p.Protocol)
			if proto == "" {
				proto = "TCP"
			}
			ports = append(ports, DiscoveryPodPort{
				Name:          p.Name,
				Port:          p.ContainerPort,
				ContainerPort: p.ContainerPort,
				Protocol:      proto,
				HostPort:      p.HostPort,
			})
		}
		sort.Slice(ports, func(i, j int) bool {
			if ports[i].Port != ports[j].Port {
				return ports[i].Port < ports[j].Port
			}
			return ports[i].Name < ports[j].Name
		})

		env := make([]DiscoveryPodEnv, 0, len(c.Env))
		for _, e := range c.Env {
			if isSensitiveEnvName(e.Name) {
				continue
			}
			entry := DiscoveryPodEnv{Name: e.Name}
			if e.ValueFrom == nil {
				v := e.Value
				entry.Value = &v
			}
			env = append(env, entry)
		}
		sort.Slice(env, func(i, j int) bool { return env[i].Name < env[j].Name })

		state := ""
		var ready bool
		var restartCount int32
		imageID := ""
		if hasSt {
			if s := containerStateName(st.State); s != nil {
				state = *s
			}
			ready = st.Ready
			restartCount = st.RestartCount
			imageID = st.ImageID
		}

		containers = append(containers, DiscoveryPodContainer{
			Name:         c.Name,
			Image:        c.Image,
			ImageID:      imageID,
			Command:      nonNilStrings(c.Command),
			Args:         nonNilStrings(c.Args),
			Ports:        ports,
			Env:          env,
			State:        state,
			Ready:        ready,
			RestartCount: restartCount,
		})
		fps = append(fps, containerFingerprint{
			Name:    c.Name,
			Image:   c.Image,
			ImageID: imageID,
			Command: nonNilStrings(c.Command),
			Args:    nonNilStrings(c.Args),
			Ports:   ports,
			Env:     env,
		})
	}
	sort.Slice(containers, func(i, j int) bool { return containers[i].Name < containers[j].Name })
	sort.Slice(fps, func(i, j int) bool { return fps[i].Name < fps[j].Name })
	return containers, fps
}

type containerFingerprint struct {
	Name    string             `json:"name"`
	Image   string             `json:"image"`
	ImageID string             `json:"image_id"`
	Command []string           `json:"command"`
	Args    []string           `json:"args"`
	Ports   []DiscoveryPodPort `json:"ports"`
	Env     []DiscoveryPodEnv  `json:"env"`
}

func serviceTargetPortValue(p corev1.ServicePort) interface{} {
	tp := p.TargetPort
	if tp.Type == 0 && tp.IntVal == 0 {
		return p.Port
	}
	if tp.Type == 1 {
		return tp.StrVal
	}
	return tp.IntVal
}

func matchingServices(pod *corev1.Pod, svcs []corev1.Service) []DiscoveryServiceRef {
	out := make([]DiscoveryServiceRef, 0)
	if len(pod.Labels) == 0 {
		return out
	}
	for i := range svcs {
		svc := &svcs[i]
		if svc.Namespace != pod.Namespace || len(svc.Spec.Selector) == 0 {
			continue
		}
		sel := labels.SelectorFromSet(labels.Set(svc.Spec.Selector))
		if !sel.Matches(labels.Set(pod.Labels)) {
			continue
		}
		ports := make([]DiscoveryServicePort, 0, len(svc.Spec.Ports))
		for _, p := range svc.Spec.Ports {
			ports = append(ports, DiscoveryServicePort{
				Name:       p.Name,
				Port:       p.Port,
				TargetPort: serviceTargetPortValue(p),
			})
		}
		out = append(out, DiscoveryServiceRef{
			Name:      svc.Name,
			Namespace: svc.Namespace,
			ClusterIP: svc.Spec.ClusterIP,
			Ports:     ports,
		})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out
}

func (s *Service) ListDiscoveryPods(ctx context.Context, namespace, labelSelector string) (*DiscoveryPodsResponse, error) {
	selector, err := labels.Parse(labelSelector)
	if err != nil {
		return nil, &APIError{StatusCode: 422, Code: "validation_error", OutcomeUnknown: false, Message: "invalid label_selector: " + err.Error()}
	}
	opts := metav1.ListOptions{LabelSelector: selector.String(), Limit: 500}
	var (
		pods []corev1.Pod
		rv   string
	)
	for {
		list, err := s.Clientset.CoreV1().Pods(namespace).List(ctx, opts)
		if err != nil {
			return nil, err
		}
		if rv == "" {
			rv = list.ResourceVersion
		}
		pods = append(pods, list.Items...)
		if list.Continue == "" {
			break
		}
		opts.Continue = list.Continue
	}

	rss, err := listAllReplicaSets(ctx, s.Clientset, namespace)
	if err != nil {
		rss = nil
	}
	svcs, err := listAllServices(ctx, s.Clientset, "")
	if err != nil {
		svcs = nil
	}

	rsMap := make(map[string]*appsv1.ReplicaSet, len(rss)*2)
	for i := range rss {
		rs := &rss[i]
		rsMap[rs.Namespace+"/"+rs.Name] = rs
		if rs.UID != "" {
			rsMap["uid/"+string(rs.UID)] = rs
		}
	}

	items := make([]DiscoveryPodItem, 0, len(pods))
	for i := range pods {
		pod := &pods[i]
		owners := make([]DiscoveryPodOwnerRef, 0, len(pod.OwnerReferences))
		for _, o := range pod.OwnerReferences {
			owners = append(owners, DiscoveryPodOwnerRef{Kind: o.Kind, Name: o.Name, UID: string(o.UID)})
		}
		wKind, wName := deriveWorkload(pod, rsMap)
		containers, containerFps := buildContainerDTOs(pod)
		createdAt := ""
		if !pod.CreationTimestamp.IsZero() {
			createdAt = pod.CreationTimestamp.UTC().Format(time.RFC3339)
		}
		var restartCount int32
		for _, st := range pod.Status.ContainerStatuses {
			restartCount += st.RestartCount
		}

		fpInput := map[string]any{
			"workload_kind": wKind,
			"workload_name": wName,
			"labels":        stringMap(pod.Labels),
			"annotations":   stringMap(pod.Annotations),
			"containers":    containerFps,
		}
		sa := pod.Spec.ServiceAccountName
		if sa == "" {
			sa = pod.Spec.DeprecatedServiceAccount
		}

		items = append(items, DiscoveryPodItem{
			UID:                 string(pod.UID),
			Name:                pod.Name,
			Namespace:           pod.Namespace,
			NodeName:            pod.Spec.NodeName,
			PodIP:               pod.Status.PodIP,
			Phase:               string(pod.Status.Phase),
			ResourceVersion:     pod.ResourceVersion,
			CreatedAt:           createdAt,
			Ready:               podReadyStatus(pod),
			RestartCount:        restartCount,
			Labels:              stringMap(pod.Labels),
			Annotations:         stringMap(pod.Annotations),
			WorkloadKind:        wKind,
			WorkloadName:        wName,
			ServiceAccountName:  sa,
			OwnerReferences:     owners,
			Containers:          containers,
			Services:            matchingServices(pod, svcs),
			MetadataFingerprint: canonicalSHA256(fpInput),
		})
	}

	return &DiscoveryPodsResponse{
		Items:           items,
		ResourceVersion: rv,
		CollectedAt:     time.Now().UTC().Format(time.RFC3339),
	}, nil
}
