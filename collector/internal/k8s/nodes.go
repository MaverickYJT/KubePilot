package k8s

import (
	"context"

	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

func (s *Service) Cluster(ctx context.Context) (*ClusterInfo, error) {
	nodes, err := s.Clientset.CoreV1().Nodes().List(ctx, metav1.ListOptions{})
	if err != nil {
		return nil, err
	}
	ready := 0
	for i := range nodes.Items {
		if nodeReadyAny(&nodes.Items[i]) {
			ready++
		}
	}
	version := "unknown"
	if s.Discovery != nil {
		v, err := s.Discovery.ServerVersion()
		if err != nil {
			return nil, err
		}
		if v != nil && v.GitVersion != "" {
			version = v.GitVersion
		}
	}
	var currentContext *string
	if s.CurrentContext != "" {
		v := s.CurrentContext
		currentContext = &v
	}
	return &ClusterInfo{
		Connected:      true,
		CurrentContext: currentContext,
		ServerVersion:  version,
		NodeCount:      len(nodes.Items),
		ReadyNodeCount: ready,
	}, nil
}

func (s *Service) ListNodes(ctx context.Context) ([]NodeInfo, error) {
	nodes, err := s.Clientset.CoreV1().Nodes().List(ctx, metav1.ListOptions{})
	if err != nil {
		return nil, err
	}
	out := make([]NodeInfo, 0, len(nodes.Items))
	for i := range nodes.Items {
		out = append(out, nodeToInfo(&nodes.Items[i]))
	}
	return out, nil
}

func (s *Service) GetNodeTaints(ctx context.Context, name string) (*NodeTaintsInfo, error) {
	node, err := s.Clientset.CoreV1().Nodes().Get(ctx, name, metav1.GetOptions{})
	if err != nil {
		return nil, err
	}
	taints := make([]TaintInfo, 0, len(node.Spec.Taints))
	for _, t := range node.Spec.Taints {
		var added *string
		if t.TimeAdded != nil {
			added = timePtr(*t.TimeAdded)
		}
		taints = append(taints, TaintInfo{
			Key:       t.Key,
			Value:     t.Value,
			Effect:    string(t.Effect),
			TimeAdded: added,
		})
	}
	return &NodeTaintsInfo{Name: node.Name, Taints: taints}, nil
}

func (s *Service) GetNodeSnapshot(ctx context.Context, name string) (*NodeSnapshot, error) {
	node, err := s.Clientset.CoreV1().Nodes().Get(ctx, name, metav1.GetOptions{})
	if err != nil {
		return nil, err
	}
	snap := nodeToSnapshot(node)
	return &snap, nil
}

func (s *Service) GetOverviewSnapshot(ctx context.Context) (*OverviewSnapshot, error) {
	nodes, err := s.Clientset.CoreV1().Nodes().List(ctx, metav1.ListOptions{})
	if err != nil {
		return nil, err
	}
	pods, err := s.Clientset.CoreV1().Pods("").List(ctx, metav1.ListOptions{})
	if err != nil {
		return nil, err
	}
	snaps := make([]NodeSnapshot, 0, len(nodes.Items))
	for i := range nodes.Items {
		snaps = append(snaps, nodeToSnapshot(&nodes.Items[i]))
	}
	running, pending := 0, 0
	for i := range pods.Items {
		switch pods.Items[i].Status.Phase {
		case corev1.PodRunning:
			running++
		case corev1.PodPending:
			pending++
		}
	}
	return &OverviewSnapshot{
		Nodes:           snaps,
		PodCount:        len(pods.Items),
		RunningPodCount: running,
		PendingPodCount: pending,
	}, nil
}
