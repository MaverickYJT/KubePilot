package k8s

import (
	"context"
	"sort"
	"strconv"
	"strings"

	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

type PodListParams struct {
	Namespace     string
	NodeName      string
	Phase         string
	Limit         int
	ContinueToken string
}

func (s *Service) ListPods(ctx context.Context, p PodListParams) (*PodListResponse, error) {
	limit := p.Limit
	if limit <= 0 {
		limit = 100
	}
	selectors := make([]string, 0, 2)
	if p.NodeName != "" {
		selectors = append(selectors, "spec.nodeName="+p.NodeName)
	}
	if p.Phase != "" {
		selectors = append(selectors, "status.phase="+p.Phase)
	}
	opts := metav1.ListOptions{
		FieldSelector: strings.Join(selectors, ","),
		Limit:         int64(limit),
		Continue:      p.ContinueToken,
	}

	var (
		list *corev1.PodList
		err  error
	)
	if p.Namespace != "" {
		list, err = s.Clientset.CoreV1().Pods(p.Namespace).List(ctx, opts)
	} else {
		list, err = s.Clientset.CoreV1().Pods("").List(ctx, opts)
	}
	if err != nil {
		return nil, err
	}

	items := make([]PodInfo, 0, len(list.Items))
	for i := range list.Items {
		pod := &list.Items[i]
		containers := make([]ContainerInfo, 0, len(pod.Spec.Containers))
		for _, c := range pod.Spec.Containers {
			var st *corev1.ContainerStatus
			for j := range pod.Status.ContainerStatuses {
				if pod.Status.ContainerStatuses[j].Name == c.Name {
					st = &pod.Status.ContainerStatuses[j]
					break
				}
			}
			info := ContainerInfo{Name: c.Name, Image: c.Image}
			if st != nil {
				info.State = containerStateName(st.State)
				info.RestartCount = st.RestartCount
				info.Ready = st.Ready
			}
			containers = append(containers, info)
		}
		items = append(items, PodInfo{
			Name:       pod.Name,
			Namespace:  pod.Namespace,
			NodeName:   strPtrIfNonEmpty(pod.Spec.NodeName),
			Phase:      strPtrIfNonEmpty(string(pod.Status.Phase)),
			PodIP:      strPtrIfNonEmpty(pod.Status.PodIP),
			CreatedAt:  timePtr(pod.CreationTimestamp),
			Containers: containers,
		})
	}

	return &PodListResponse{
		Items:         items,
		Limit:         limit,
		ContinueToken: strPtrIfNonEmpty(list.Continue),
	}, nil
}

func ParseLimit(raw string) int {
	if raw == "" {
		return 100
	}
	n, err := strconv.Atoi(raw)
	if err != nil || n <= 0 {
		return 100
	}
	return n
}

func (s *Service) GetPodResourceSnapshot(ctx context.Context, namespace, name string) (*PodResourceSnapshot, error) {
	pod, err := s.Clientset.CoreV1().Pods(namespace).Get(ctx, name, metav1.GetOptions{})
	if err != nil {
		return nil, err
	}
	var restartCount int32
	for _, st := range pod.Status.ContainerStatuses {
		restartCount += st.RestartCount
	}
	containers := make([]PodResourceContainer, 0, len(pod.Spec.Containers))
	for _, c := range pod.Spec.Containers {
		containers = append(containers, PodResourceContainer{
			Name:     c.Name,
			Requests: resourceListMap(c.Resources.Requests),
			Limits:   resourceListMap(c.Resources.Limits),
		})
	}
	sort.Slice(containers, func(i, j int) bool { return containers[i].Name < containers[j].Name })
	return &PodResourceSnapshot{
		Namespace:    pod.Namespace,
		PodName:      pod.Name,
		Phase:        string(pod.Status.Phase),
		RestartCount: restartCount,
		Containers:   containers,
	}, nil
}
