package k8s

import (
	"context"
	"sort"
	"strings"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

func controllerOwnerUID(meta metav1.Object) string {
	for _, owner := range meta.GetOwnerReferences() {
		if owner.Controller != nil && *owner.Controller {
			return string(owner.UID)
		}
	}
	return ""
}

func labelSelectorString(selector *metav1.LabelSelector) string {
	if selector == nil {
		return ""
	}
	parts := make([]string, 0)
	keys := make([]string, 0, len(selector.MatchLabels))
	for k := range selector.MatchLabels {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		parts = append(parts, k+"="+selector.MatchLabels[k])
	}
	for _, item := range selector.MatchExpressions {
		values := strings.Join(item.Values, ",")
		switch item.Operator {
		case metav1.LabelSelectorOpIn:
			parts = append(parts, item.Key+" in ("+values+")")
		case metav1.LabelSelectorOpNotIn:
			parts = append(parts, item.Key+" notin ("+values+")")
		case metav1.LabelSelectorOpExists:
			parts = append(parts, item.Key)
		case metav1.LabelSelectorOpDoesNotExist:
			parts = append(parts, "!"+item.Key)
		}
	}
	return strings.Join(parts, ",")
}

func (s *Service) GetTrackingSnapshot(ctx context.Context, namespace, name string) (*TrackingSnapshot, error) {
	deployment, err := s.Clientset.AppsV1().Deployments(namespace).Get(ctx, name, metav1.GetOptions{})
	if err != nil {
		return nil, err
	}
	rsList, err := s.Clientset.AppsV1().ReplicaSets(namespace).List(ctx, metav1.ListOptions{})
	if err != nil {
		return nil, err
	}
	nodeList, err := s.Clientset.CoreV1().Nodes().List(ctx, metav1.ListOptions{})
	if err != nil {
		return nil, err
	}

	nodes := make([]NodeCandidate, 0, len(nodeList.Items))
	nodeByName := make(map[string]*corev1.Node, len(nodeList.Items))
	for i := range nodeList.Items {
		node := &nodeList.Items[i]
		nodes = append(nodes, nodeToCandidate(node))
		nodeByName[node.Name] = node
	}

	deploymentUID := string(deployment.UID)
	replicaSets := make([]*appsv1.ReplicaSet, 0)
	for i := range rsList.Items {
		rs := &rsList.Items[i]
		if deploymentUID != "" && controllerOwnerUID(rs) == deploymentUID {
			replicaSets = append(replicaSets, rs)
		}
	}

	podsByRS := make(map[string][]*corev1.Pod, len(replicaSets))
	seenPodUIDs := make(map[string]bool)
	for _, rs := range replicaSets {
		rsUID := string(rs.UID)
		if rsUID == "" {
			continue
		}
		selector := labelSelectorString(rs.Spec.Selector)
		if selector == "" {
			continue
		}
		podList, err := s.Clientset.CoreV1().Pods(namespace).List(ctx, metav1.ListOptions{LabelSelector: selector})
		if err != nil {
			return nil, err
		}
		for i := range podList.Items {
			pod := &podList.Items[i]
			uid := string(pod.UID)
			if controllerOwnerUID(pod) == rsUID && uid != "" && !seenPodUIDs[uid] {
				podsByRS[rsUID] = append(podsByRS[rsUID], pod)
				seenPodUIDs[uid] = true
			}
		}
	}

	sort.SliceStable(replicaSets, func(i, j int) bool {
		ti, tj := replicaSets[i].CreationTimestamp, replicaSets[j].CreationTimestamp
		if ti.Equal(&tj) {
			return replicaSets[i].Name > replicaSets[j].Name
		}
		return ti.After(tj.Time)
	})

	trackedSets := make([]TrackingReplicaSet, 0, len(replicaSets))
	for _, rs := range replicaSets {
		rsUID := string(rs.UID)
		owned := podsByRS[rsUID]
		trackedPods := make([]TrackingPod, 0, len(owned))
		for _, pod := range owned {
			tp, err := s.buildTrackingPod(ctx, namespace, pod, rs.Name, nodeByName)
			if err != nil {
				return nil, err
			}
			trackedPods = append(trackedPods, tp)
		}
		specReplicas := int32(0)
		if rs.Spec.Replicas != nil {
			specReplicas = *rs.Spec.Replicas
		}
		trackedSets = append(trackedSets, TrackingReplicaSet{
			Name:                 rs.Name,
			Namespace:            rs.Namespace,
			UID:                  rsUID,
			CreatedAt:            timePtr(rs.CreationTimestamp),
			DeletionTimestamp:    timePtrPtr(rs.DeletionTimestamp),
			Replicas:             specReplicas,
			DesiredReplicas:      specReplicas,
			CurrentReplicas:      rs.Status.Replicas,
			ReadyReplicas:        rs.Status.ReadyReplicas,
			AvailableReplicas:    rs.Status.AvailableReplicas,
			FullyLabeledReplicas: rs.Status.FullyLabeledReplicas,
			Pods:                 trackedPods,
		})
	}

	var depSpecReplicas int32
	if deployment.Spec.Replicas != nil {
		depSpecReplicas = *deployment.Spec.Replicas
	}
	return &TrackingSnapshot{
		Deployment: TrackingDeployment{
			Name:              deployment.Name,
			Namespace:         deployment.Namespace,
			UID:               deploymentUID,
			Replicas:          depSpecReplicas,
			DesiredReplicas:   depSpecReplicas,
			CurrentReplicas:   deployment.Status.Replicas,
			ReadyReplicas:     deployment.Status.ReadyReplicas,
			AvailableReplicas: deployment.Status.AvailableReplicas,
		},
		ReplicaSets:           trackedSets,
		Nodes:                 nodes,
		PodsWithoutReplicaSet: []TrackingPod{},
	}, nil
}

func (s *Service) buildTrackingPod(ctx context.Context, namespace string, pod *corev1.Pod, rsName string, nodeByName map[string]*corev1.Node) (TrackingPod, error) {
	events := make([]corev1.Event, 0)
	if pod.UID != "" {
		eventList, err := s.Clientset.CoreV1().Events(namespace).List(ctx, metav1.ListOptions{
			FieldSelector: "involvedObject.uid=" + string(pod.UID),
			Limit:         200,
		})
		if err != nil {
			return TrackingPod{}, err
		}
		for i := range eventList.Items {
			e := &eventList.Items[i]
			if string(e.InvolvedObject.UID) == string(pod.UID) {
				events = append(events, *e)
			}
		}
	}
	sort.SliceStable(events, func(i, j int) bool {
		return lastSortKey(&events[i]) > lastSortKey(&events[j])
	})
	return buildTrackingPodData(pod, rsName, nodeByName, events), nil
}

func buildTrackingPodData(pod *corev1.Pod, rsName string, nodeByName map[string]*corev1.Node, events []corev1.Event) TrackingPod {
	statusByName := make(map[string]corev1.ContainerStatus, len(pod.Status.ContainerStatuses))
	for _, st := range pod.Status.ContainerStatuses {
		statusByName[st.Name] = st
	}
	containers := make([]TrackingContainer, 0, len(pod.Spec.Containers))
	for _, c := range pod.Spec.Containers {
		tc := TrackingContainer{
			Name:     c.Name,
			Image:    c.Image,
			Requests: resourceListMap(c.Resources.Requests),
		}
		if st, ok := statusByName[c.Name]; ok {
			tc.State = containerStateName(st.State)
			tc.RestartCount = st.RestartCount
			tc.Ready = st.Ready
			if st.State.Waiting != nil {
				reason := st.State.Waiting.Reason
				msg := st.State.Waiting.Message
				tc.WaitingReason = &reason
				tc.WaitingMessage = &msg
			}
		}
		containers = append(containers, tc)
	}

	conditions := make([]PodCondition, 0, len(pod.Status.Conditions))
	var scheduled *ScheduledCondition
	for _, c := range pod.Status.Conditions {
		conditions = append(conditions, PodCondition{
			Type:               string(c.Type),
			Status:             string(c.Status),
			Reason:             c.Reason,
			Message:            c.Message,
			LastTransitionTime: timePtr(c.LastTransitionTime),
		})
		if c.Type == corev1.PodScheduled && scheduled == nil {
			scheduled = &ScheduledCondition{
				Status:             string(c.Status),
				Reason:             c.Reason,
				Message:            c.Message,
				LastTransitionTime: timePtr(c.LastTransitionTime),
			}
		}
	}

	ownerUIDs := make([]string, 0, len(pod.OwnerReferences))
	var controllerUID *string
	for _, owner := range pod.OwnerReferences {
		ownerUIDs = append(ownerUIDs, string(owner.UID))
		if owner.Controller != nil && *owner.Controller && controllerUID == nil {
			uid := string(owner.UID)
			controllerUID = &uid
		}
	}

	phase := string(pod.Status.Phase)
	if phase == "" {
		phase = "Unknown"
	}

	var nodeCand *NodeCandidate
	if pod.Spec.NodeName != "" {
		if n, ok := nodeByName[pod.Spec.NodeName]; ok {
			cand := nodeToCandidate(n)
			nodeCand = &cand
		}
	}

	serializedEvents := make([]TrackingEvent, 0, len(events))
	for i := range events {
		serializedEvents = append(serializedEvents, serializeEvent(&events[i]))
	}

	var requiredTerms []NodeSelectorTerm
	if pod.Spec.Affinity != nil && pod.Spec.Affinity.NodeAffinity != nil && pod.Spec.Affinity.NodeAffinity.RequiredDuringSchedulingIgnoredDuringExecution != nil {
		terms := pod.Spec.Affinity.NodeAffinity.RequiredDuringSchedulingIgnoredDuringExecution.NodeSelectorTerms
		requiredTerms = make([]NodeSelectorTerm, 0, len(terms))
		for _, t := range terms {
			requiredTerms = append(requiredTerms, termFromCore(t))
		}
	}

	return TrackingPod{
		Name:                      pod.Name,
		Namespace:                 pod.Namespace,
		UID:                       string(pod.UID),
		ReplicaSetName:            rsName,
		Phase:                     phase,
		NodeName:                  strPtrIfNonEmpty(pod.Spec.NodeName),
		CreatedAt:                 timePtr(pod.CreationTimestamp),
		StartTime:                 timePtrPtr(pod.Status.StartTime),
		DeletionTimestamp:         timePtrPtr(pod.DeletionTimestamp),
		Labels:                    stringMap(pod.Labels),
		OwnerUIDs:                 ownerUIDs,
		ControllerUID:             controllerUID,
		ScheduledCondition:        scheduled,
		Node:                      nodeCand,
		Containers:                containers,
		Conditions:                conditions,
		NodeSelector:              stringMap(pod.Spec.NodeSelector),
		NodeAffinityRequiredTerms: requiredTerms,
		Tolerations:               tolerationsFromCore(pod.Spec.Tolerations),
		Events:                    serializedEvents[:min(len(serializedEvents), 100)],
	}
}

func serializeEvent(e *corev1.Event) TrackingEvent {
	first, last := eventTimes(e)
	count := int32(1)
	if e.Series != nil && e.Series.Count != 0 {
		count = e.Series.Count
	} else if e.Count != 0 {
		count = e.Count
	}
	source := e.ReportingController
	if source == "" {
		source = e.Source.Component
	}
	return TrackingEvent{
		Reason:         e.Reason,
		Type:           e.Type,
		Message:        e.Message,
		UID:            string(e.UID),
		FirstTimestamp: formatTimePtr(first),
		LastTimestamp:  formatTimePtr(last),
		Count:          count,
		Source:         strPtrIfNonEmpty(source),
	}
}

func eventTimes(e *corev1.Event) (*time.Time, *time.Time) {
	var last *time.Time
	if e.Series != nil && !e.Series.LastObservedTime.IsZero() {
		t := e.Series.LastObservedTime.UTC()
		last = &t
	} else if !e.EventTime.IsZero() {
		t := e.EventTime.UTC()
		last = &t
	} else if !e.LastTimestamp.IsZero() {
		t := e.LastTimestamp.UTC()
		last = &t
	}

	var first *time.Time
	if !e.FirstTimestamp.IsZero() {
		t := e.FirstTimestamp.UTC()
		first = &t
	} else if !e.EventTime.IsZero() {
		t := e.EventTime.UTC()
		first = &t
	} else if last != nil {
		t := *last
		first = &t
	}
	return first, last
}

func lastSortKey(e *corev1.Event) float64 {
	_, last := eventTimes(e)
	if last == nil {
		return 0
	}
	return float64(last.UnixNano())
}

func formatTimePtr(t *time.Time) *string {
	if t == nil {
		return nil
	}
	s := t.UTC().Format(time.RFC3339Nano)
	return &s
}

func timePtrPtr(t *metav1.Time) *string {
	if t == nil {
		return nil
	}
	return timePtr(*t)
}
