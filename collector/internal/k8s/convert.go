package k8s

import (
	"sort"
	"strings"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

func strPtrIfNonEmpty(s string) *string {
	if s == "" {
		return nil
	}
	v := s
	return &v
}

func timePtr(t metav1.Time) *string {
	if t.IsZero() {
		return nil
	}
	s := t.UTC().Format(time.RFC3339Nano)
	return &s
}

func stringMap(m map[string]string) map[string]string {
	out := make(map[string]string, len(m))
	for k, v := range m {
		out[k] = v
	}
	return out
}

func resourceListMap(rl corev1.ResourceList) map[string]string {
	out := make(map[string]string, len(rl))
	for k, v := range rl {
		out[string(k)] = v.String()
	}
	return out
}

func quantityPtr(rl corev1.ResourceList, key corev1.ResourceName) *string {
	q, ok := rl[key]
	if !ok {
		return nil
	}
	s := q.String()
	return &s
}

func nodeReadyAny(node *corev1.Node) bool {
	for _, c := range node.Status.Conditions {
		if c.Type == corev1.NodeReady && c.Status == corev1.ConditionTrue {
			return true
		}
	}
	return false
}

func nodeReadyFirst(node *corev1.Node) bool {
	for _, c := range node.Status.Conditions {
		if c.Type == corev1.NodeReady {
			return c.Status == corev1.ConditionTrue
		}
	}
	return false
}

func nodeToInfo(node *corev1.Node) NodeInfo {
	roles := make([]string, 0)
	for k := range node.Labels {
		if strings.HasPrefix(k, "node-role.kubernetes.io/") {
			roles = append(roles, strings.TrimPrefix(k, "node-role.kubernetes.io/"))
		}
	}
	sort.Strings(roles)

	status := "NotReady"
	if nodeReadyFirst(node) {
		status = "Ready"
	}

	return NodeInfo{
		Name:              node.Name,
		Status:            status,
		Roles:             roles,
		KubeletVersion:    strPtrIfNonEmpty(node.Status.NodeInfo.KubeletVersion),
		CPUCapacity:       quantityPtr(node.Status.Capacity, corev1.ResourceCPU),
		CPUAllocatable:    quantityPtr(node.Status.Allocatable, corev1.ResourceCPU),
		MemoryCapacity:    quantityPtr(node.Status.Capacity, corev1.ResourceMemory),
		MemoryAllocatable: quantityPtr(node.Status.Allocatable, corev1.ResourceMemory),
		PodCapacity:       quantityPtr(node.Status.Capacity, corev1.ResourcePods),
		PodAllocatable:    quantityPtr(node.Status.Allocatable, corev1.ResourcePods),
		Labels:            stringMap(node.Labels),
		Capacity:          resourceListMap(node.Status.Capacity),
		Allocatable:       resourceListMap(node.Status.Allocatable),
	}
}

func nodeToSnapshot(node *corev1.Node) NodeSnapshot {
	taints := make([]TaintSimple, 0, len(node.Spec.Taints))
	for _, t := range node.Spec.Taints {
		taints = append(taints, TaintSimple{Key: t.Key, Value: t.Value, Effect: string(t.Effect)})
	}
	conditions := make([]ConditionBrief, 0, len(node.Status.Conditions))
	for _, c := range node.Status.Conditions {
		conditions = append(conditions, ConditionBrief{Type: string(c.Type), Status: string(c.Status)})
	}
	return NodeSnapshot{
		Name:        node.Name,
		Ready:       nodeReadyAny(node),
		Schedulable: !node.Spec.Unschedulable,
		Labels:      stringMap(node.Labels),
		Capacity:    resourceListMap(node.Status.Capacity),
		Allocatable: resourceListMap(node.Status.Allocatable),
		Taints:      taints,
		Conditions:  conditions,
	}
}

func nodeToCandidate(node *corev1.Node) NodeCandidate {
	taints := make([]TaintSimple, 0, len(node.Spec.Taints))
	for _, t := range node.Spec.Taints {
		taints = append(taints, TaintSimple{Key: t.Key, Value: t.Value, Effect: string(t.Effect)})
	}
	return NodeCandidate{
		Name:        node.Name,
		Ready:       nodeReadyAny(node),
		Schedulable: !node.Spec.Unschedulable,
		Labels:      stringMap(node.Labels),
		Allocatable: resourceListMap(node.Status.Allocatable),
		Taints:      taints,
	}
}

func containerStateName(state corev1.ContainerState) *string {
	switch {
	case state.Waiting != nil:
		s := "waiting"
		return &s
	case state.Running != nil:
		s := "running"
		return &s
	case state.Terminated != nil:
		s := "terminated"
		return &s
	default:
		return nil
	}
}

func deploymentConditions(conditions []appsv1.DeploymentCondition) []DeploymentCondition {
	out := make([]DeploymentCondition, 0, len(conditions))
	for _, c := range conditions {
		out = append(out, DeploymentCondition{
			Type:               string(c.Type),
			Status:             string(c.Status),
			LastUpdateTime:     timePtr(c.LastUpdateTime),
			LastTransitionTime: timePtr(c.LastTransitionTime),
			Reason:             c.Reason,
			Message:            c.Message,
		})
	}
	return out
}

func deploymentSelector(d *appsv1.Deployment) map[string]string {
	if d.Spec.Selector == nil {
		return map[string]string{}
	}
	return stringMap(d.Spec.Selector.MatchLabels)
}

func deploymentSummary(d *appsv1.Deployment) DeploymentSummary {
	var image *string
	containers := d.Spec.Template.Spec.Containers
	if len(containers) > 0 {
		img := containers[0].Image
		image = &img
	}
	var replicas int32
	if d.Spec.Replicas != nil {
		replicas = *d.Spec.Replicas
	}
	return DeploymentSummary{
		Name:              d.Name,
		Namespace:         d.Namespace,
		UID:               strPtrIfNonEmpty(string(d.UID)),
		Replicas:          replicas,
		ReadyReplicas:     d.Status.ReadyReplicas,
		AvailableReplicas: d.Status.AvailableReplicas,
		UpdatedReplicas:   d.Status.UpdatedReplicas,
		Image:             image,
		CreatedAt:         timePtr(d.CreationTimestamp),
		Labels:            stringMap(d.Labels),
		Selector:          deploymentSelector(d),
		Conditions:        deploymentConditions(d.Status.Conditions),
	}
}

func deploymentInfo(d *appsv1.Deployment) DeploymentInfo {
	template := podTemplateInfo(&d.Spec.Template)
	selector := deploymentSelector(d)
	conditions := deploymentConditions(d.Status.Conditions)
	var replicas int32
	if d.Spec.Replicas != nil {
		replicas = *d.Spec.Replicas
	}
	resources := ResourceRequirements{Requests: map[string]string{}, Limits: map[string]string{}}
	if len(template.Containers) > 0 {
		resources = template.Containers[0].Resources
	}
	return DeploymentInfo{
		Metadata: DeploymentMetadataInfo{
			Name:      d.Name,
			Namespace: d.Namespace,
			UID:       strPtrIfNonEmpty(string(d.UID)),
			CreatedAt: timePtr(d.CreationTimestamp),
			Labels:    stringMap(d.Labels),
		},
		ResourceVersion: d.ResourceVersion,
		Spec: DeploymentSpecInfo{
			Replicas:    replicas,
			Selector:    selector,
			PodTemplate: template,
		},
		Status: DeploymentStatusInfo{
			Replicas:          d.Status.Replicas,
			ReadyReplicas:     d.Status.ReadyReplicas,
			AvailableReplicas: d.Status.AvailableReplicas,
			UpdatedReplicas:   d.Status.UpdatedReplicas,
			Conditions:        conditions,
		},
		Replicas:      replicas,
		Selector:      selector,
		PodTemplate:   template,
		ContainerInfo: template.Containers,
		Resources:     resources,
		Conditions:    conditions,
	}
}

func podTemplateInfo(t *corev1.PodTemplateSpec) PodTemplateInfo {
	labels := map[string]string{}
	containers := make([]DeploymentContainerInfo, 0)
	scheduling := schedulingFromPodSpec(nil)
	if t != nil {
		labels = stringMap(t.Labels)
		for _, c := range t.Spec.Containers {
			ports := make([]int32, 0, len(c.Ports))
			for _, p := range c.Ports {
				ports = append(ports, p.ContainerPort)
			}
			containers = append(containers, DeploymentContainerInfo{
				Name:  c.Name,
				Image: c.Image,
				Ports: ports,
				Resources: ResourceRequirements{
					Requests: resourceListMap(c.Resources.Requests),
					Limits:   resourceListMap(c.Resources.Limits),
				},
			})
		}
		scheduling = schedulingFromPodSpec(&t.Spec)
	}
	return PodTemplateInfo{
		Labels:     labels,
		Containers: containers,
		Scheduling: scheduling,
	}
}
