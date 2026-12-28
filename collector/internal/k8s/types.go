package k8s

type ClusterInfo struct {
	Connected      bool    `json:"connected"`
	CurrentContext *string `json:"current_context"`
	ServerVersion  string  `json:"server_version"`
	NodeCount      int     `json:"node_count"`
	ReadyNodeCount int     `json:"ready_node_count"`
}

type NodeInfo struct {
	Name              string            `json:"name"`
	Status            string            `json:"status"`
	Roles             []string          `json:"roles"`
	KubeletVersion    *string           `json:"kubelet_version"`
	CPUCapacity       *string           `json:"cpu_capacity"`
	CPUAllocatable    *string           `json:"cpu_allocatable"`
	MemoryCapacity    *string           `json:"memory_capacity"`
	MemoryAllocatable *string           `json:"memory_allocatable"`
	PodCapacity       *string           `json:"pod_capacity"`
	PodAllocatable    *string           `json:"pod_allocatable"`
	Labels            map[string]string `json:"labels"`
	Capacity          map[string]string `json:"capacity"`
	Allocatable       map[string]string `json:"allocatable"`
}

type TaintInfo struct {
	Key       string  `json:"key"`
	Value     string  `json:"value"`
	Effect    string  `json:"effect"`
	TimeAdded *string `json:"time_added"`
}

type NodeTaintsInfo struct {
	Name   string      `json:"name"`
	Taints []TaintInfo `json:"taints"`
}

type TaintSimple struct {
	Key    string `json:"key"`
	Value  string `json:"value"`
	Effect string `json:"effect"`
}

type ConditionBrief struct {
	Type   string `json:"type"`
	Status string `json:"status"`
}

type NodeSnapshot struct {
	Name        string            `json:"name"`
	Ready       bool              `json:"ready"`
	Schedulable bool              `json:"schedulable"`
	Labels      map[string]string `json:"labels"`
	Capacity    map[string]string `json:"capacity"`
	Allocatable map[string]string `json:"allocatable"`
	Taints      []TaintSimple     `json:"taints"`
	Conditions  []ConditionBrief  `json:"conditions"`
}

type OverviewSnapshot struct {
	Nodes           []NodeSnapshot `json:"nodes"`
	PodCount        int            `json:"pod_count"`
	RunningPodCount int            `json:"running_pod_count"`
	PendingPodCount int            `json:"pending_pod_count"`
}

type ContainerInfo struct {
	Name         string  `json:"name"`
	Image        string  `json:"image"`
	State        *string `json:"state"`
	RestartCount int32   `json:"restart_count"`
	Ready        bool    `json:"ready"`
}

type PodInfo struct {
	Name       string          `json:"name"`
	Namespace  string          `json:"namespace"`
	NodeName   *string         `json:"node_name"`
	Phase      *string         `json:"phase"`
	PodIP      *string         `json:"pod_ip"`
	CreatedAt  *string         `json:"created_at"`
	Containers []ContainerInfo `json:"containers"`
}

type PodListResponse struct {
	Items         []PodInfo `json:"items"`
	Limit         int       `json:"limit"`
	ContinueToken *string   `json:"continue_token"`
}

type ResourceRequirements struct {
	Requests map[string]string `json:"requests"`
	Limits   map[string]string `json:"limits"`
}

type PodResourceContainer struct {
	Name     string            `json:"name"`
	Requests map[string]string `json:"requests"`
	Limits   map[string]string `json:"limits"`
}

type PodResourceSnapshot struct {
	Namespace    string                 `json:"namespace"`
	PodName      string                 `json:"pod_name"`
	Phase        string                 `json:"phase"`
	RestartCount int32                  `json:"restart_count"`
	Containers   []PodResourceContainer `json:"containers"`
}

type DeploymentCondition struct {
	Type               string  `json:"type"`
	Status             string  `json:"status"`
	LastUpdateTime     *string `json:"last_update_time"`
	LastTransitionTime *string `json:"last_transition_time"`
	Reason             string  `json:"reason"`
	Message            string  `json:"message"`
}

type DeploymentSummary struct {
	Name              string                `json:"name"`
	Namespace         string                `json:"namespace"`
	UID               *string               `json:"uid"`
	Replicas          int32                 `json:"replicas"`
	ReadyReplicas     int32                 `json:"ready_replicas"`
	AvailableReplicas int32                 `json:"available_replicas"`
	UpdatedReplicas   int32                 `json:"updated_replicas"`
	Image             *string               `json:"image"`
	CreatedAt         *string               `json:"created_at"`
	Labels            map[string]string     `json:"labels"`
	Selector          map[string]string     `json:"selector"`
	Conditions        []DeploymentCondition `json:"conditions"`
}

type DeploymentListResponse struct {
	Items []DeploymentSummary `json:"items"`
}

type DeploymentContainerInfo struct {
	Name      string               `json:"name"`
	Image     string               `json:"image"`
	Ports     []int32              `json:"ports"`
	Resources ResourceRequirements `json:"resources"`
}

type Scheduling struct {
	NodeSelector map[string]string `json:"node_selector"`
	NodeAffinity *NodeAffinity     `json:"node_affinity"`
	Tolerations  []Toleration      `json:"tolerations"`
}

type NodeAffinity struct {
	Required  []NodeSelectorTerm          `json:"required"`
	Preferred []PreferredNodeSelectorTerm `json:"preferred"`
}

type NodeSelectorTerm struct {
	MatchExpressions []NodeSelectorRequirement `json:"match_expressions"`
	MatchFields      []NodeSelectorRequirement `json:"match_fields"`
}

type NodeSelectorRequirement struct {
	Key      string   `json:"key"`
	Operator string   `json:"operator"`
	Values   []string `json:"values"`
}

type PreferredNodeSelectorTerm struct {
	Weight     int32            `json:"weight"`
	Preference NodeSelectorTerm `json:"preference"`
}

type Toleration struct {
	Key               string `json:"key"`
	Operator          string `json:"operator"`
	Value             string `json:"value"`
	Effect            string `json:"effect"`
	TolerationSeconds *int64 `json:"toleration_seconds"`
}

type PodTemplateInfo struct {
	Labels     map[string]string         `json:"labels"`
	Containers []DeploymentContainerInfo `json:"containers"`
	Scheduling Scheduling                `json:"scheduling"`
}

type DeploymentMetadataInfo struct {
	Name      string            `json:"name"`
	Namespace string            `json:"namespace"`
	UID       *string           `json:"uid"`
	CreatedAt *string           `json:"created_at"`
	Labels    map[string]string `json:"labels"`
}

type DeploymentSpecInfo struct {
	Replicas    int32             `json:"replicas"`
	Selector    map[string]string `json:"selector"`
	PodTemplate PodTemplateInfo   `json:"pod_template"`
}

type DeploymentStatusInfo struct {
	Replicas          int32                 `json:"replicas"`
	ReadyReplicas     int32                 `json:"ready_replicas"`
	AvailableReplicas int32                 `json:"available_replicas"`
	UpdatedReplicas   int32                 `json:"updated_replicas"`
	Conditions        []DeploymentCondition `json:"conditions"`
}

type DeploymentInfo struct {
	Metadata        DeploymentMetadataInfo    `json:"metadata"`
	ResourceVersion string                    `json:"resource_version"`
	Spec            DeploymentSpecInfo        `json:"spec"`
	Status          DeploymentStatusInfo      `json:"status"`
	Replicas        int32                     `json:"replicas"`
	Selector        map[string]string         `json:"selector"`
	PodTemplate     PodTemplateInfo           `json:"pod_template"`
	ContainerInfo   []DeploymentContainerInfo `json:"container_info"`
	Resources       ResourceRequirements      `json:"resources"`
	Conditions      []DeploymentCondition     `json:"conditions"`
}

type DeploymentCreateRequest struct {
	Name          string            `json:"name"`
	Namespace     string            `json:"namespace"`
	Replicas      *int32            `json:"replicas"`
	ContainerName string            `json:"container_name"`
	Image         string            `json:"image"`
	ContainerPort *int32            `json:"container_port"`
	Labels        map[string]string `json:"labels"`
	Requests      map[string]string `json:"requests"`
	Limits        map[string]string `json:"limits"`
	Scheduling    *Scheduling       `json:"scheduling"`
}

type TrackingDeployment struct {
	Name              string `json:"name"`
	Namespace         string `json:"namespace"`
	UID               string `json:"uid"`
	Replicas          int32  `json:"replicas"`
	DesiredReplicas   int32  `json:"desired_replicas"`
	CurrentReplicas   int32  `json:"current_replicas"`
	ReadyReplicas     int32  `json:"ready_replicas"`
	AvailableReplicas int32  `json:"available_replicas"`
}

type TrackingReplicaSet struct {
	Name                 string        `json:"name"`
	Namespace            string        `json:"namespace"`
	UID                  string        `json:"uid"`
	CreatedAt            *string       `json:"created_at"`
	DeletionTimestamp    *string       `json:"deletion_timestamp"`
	Replicas             int32         `json:"replicas"`
	DesiredReplicas      int32         `json:"desired_replicas"`
	CurrentReplicas      int32         `json:"current_replicas"`
	ReadyReplicas        int32         `json:"ready_replicas"`
	AvailableReplicas    int32         `json:"available_replicas"`
	FullyLabeledReplicas int32         `json:"fully_labeled_replicas"`
	Pods                 []TrackingPod `json:"pods"`
}

type NodeCandidate struct {
	Name        string            `json:"name"`
	Ready       bool              `json:"ready"`
	Schedulable bool              `json:"schedulable"`
	Labels      map[string]string `json:"labels"`
	Allocatable map[string]string `json:"allocatable"`
	Taints      []TaintSimple     `json:"taints"`
}

type ScheduledCondition struct {
	Status             string  `json:"status"`
	Reason             string  `json:"reason"`
	Message            string  `json:"message"`
	LastTransitionTime *string `json:"last_transition_time"`
}

type TrackingContainer struct {
	Name           string            `json:"name"`
	Image          string            `json:"image"`
	State          *string           `json:"state"`
	WaitingReason  *string           `json:"waiting_reason"`
	WaitingMessage *string           `json:"waiting_message"`
	RestartCount   int32             `json:"restart_count"`
	Ready          bool              `json:"ready"`
	Requests       map[string]string `json:"requests"`
}

type PodCondition struct {
	Type               string  `json:"type"`
	Status             string  `json:"status"`
	Reason             string  `json:"reason"`
	Message            string  `json:"message"`
	LastTransitionTime *string `json:"last_transition_time"`
}

type TrackingEvent struct {
	Reason         string  `json:"reason"`
	Type           string  `json:"type"`
	Message        string  `json:"message"`
	UID            string  `json:"uid"`
	FirstTimestamp *string `json:"first_timestamp"`
	LastTimestamp  *string `json:"last_timestamp"`
	Count          int32   `json:"count"`
	Source         *string `json:"source"`
}

type TrackingPod struct {
	Name                      string              `json:"name"`
	Namespace                 string              `json:"namespace"`
	UID                       string              `json:"uid"`
	ReplicaSetName            string              `json:"replica_set_name"`
	Phase                     string              `json:"phase"`
	NodeName                  *string             `json:"node_name"`
	CreatedAt                 *string             `json:"created_at"`
	StartTime                 *string             `json:"start_time"`
	DeletionTimestamp         *string             `json:"deletion_timestamp"`
	Labels                    map[string]string   `json:"labels"`
	OwnerUIDs                 []string            `json:"owner_uids"`
	ControllerUID             *string             `json:"controller_uid"`
	ScheduledCondition        *ScheduledCondition `json:"scheduled_condition"`
	Node                      *NodeCandidate      `json:"node"`
	Containers                []TrackingContainer `json:"containers"`
	Conditions                []PodCondition      `json:"conditions"`
	NodeSelector              map[string]string   `json:"node_selector"`
	NodeAffinityRequiredTerms []NodeSelectorTerm  `json:"node_affinity_required_terms"`
	Tolerations               []Toleration        `json:"tolerations"`
	Events                    []TrackingEvent     `json:"events"`
}

type TrackingSnapshot struct {
	Deployment            TrackingDeployment   `json:"deployment"`
	ReplicaSets           []TrackingReplicaSet `json:"replica_sets"`
	Nodes                 []NodeCandidate      `json:"nodes"`
	PodsWithoutReplicaSet []TrackingPod        `json:"pods_without_replicaset"`
}
