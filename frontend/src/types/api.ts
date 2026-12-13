export interface ApiEnvelope<T> {
  code?: number | string
  message?: string
  data?: T | null
  error?: { code?: string; message?: string } | null
}

export interface ServiceDependency {
  status?: string
}

export interface Readiness {
  status?: string
  dependencies?: {
    database?: ServiceDependency
    redis?: ServiceDependency
  }
}

export interface Cluster {
  connected?: boolean
  current_context?: string | null
  server_version?: string | null
  node_count?: number
  ready_node_count?: number
  name?: string
  context?: string | null
  version?: string | null
}

export interface NodeTaint {
  key: string
  value?: string | null
  effect: string
  time_added?: string | null
}

export interface NodeTaintsInfo {
  name: string
  taints: NodeTaint[]
}

export interface NodeRecord {
  name: string
  status?: string
  roles?: string[]
  kubelet_version?: string | null
  cpu_capacity?: string | number
  cpu_allocatable?: string | number
  memory_capacity?: string | number
  memory_allocatable?: string | number
  pod_capacity?: string | number
  pod_allocatable?: string | number
  capacity?: Record<string, string>
  allocatable?: Record<string, string>
  labels?: Record<string, string>
}

export interface ContainerRecord {
  name: string
  image?: string
  state?: string
  restart_count?: number
  ready?: boolean
}

export interface PodRecord {
  name: string
  namespace: string
  node_name?: string | null
  phase?: string | null
  pod_ip?: string | null
  created_at?: string | null
  containers?: ContainerRecord[]
}

export interface Page<T> {
  items: T[]
  continue_token?: string | null
  limit?: number
}

export interface DashboardData {
  readiness: Readiness | null
  cluster: Cluster | null
  nodes: NodeRecord[]
  pods: PodRecord[]
  errors: Partial<Record<'readiness' | 'cluster' | 'nodes' | 'pods', string>>
}

export interface DeploymentMetadata {
  name: string
  namespace: string
  uid?: string
  labels?: Record<string, string>
  creation_timestamp?: string | null
  [key: string]: unknown
}

export interface DeploymentContainer {
  name: string
  image?: string | null
  ports?: number[]
  resources?: { requests?: Record<string, string>; limits?: Record<string, string>; [key: string]: unknown }
}

export interface NodeSelectorRequirement {
  key: string
  operator: 'In' | 'NotIn' | 'Exists' | 'DoesNotExist' | 'Gt' | 'Lt'
  values: string[]
}

export interface NodeSelectorTerm {
  match_expressions: NodeSelectorRequirement[]
  match_fields?: NodeSelectorRequirement[]
}

export interface PreferredNodeSelectorTerm {
  weight: number
  preference: NodeSelectorTerm
}

export interface NodeAffinity {
  required?: NodeSelectorTerm[] | null
  preferred?: PreferredNodeSelectorTerm[]
}

export interface Toleration {
  key: string
  operator: 'Equal' | 'Exists'
  value: string
  effect: '' | 'NoSchedule' | 'PreferNoSchedule' | 'NoExecute'
  toleration_seconds?: number | null
}

export interface Scheduling {
  node_selector: Record<string, string>
  node_affinity?: NodeAffinity | null
  tolerations: Toleration[]
}

export interface DeploymentPodTemplate {
  labels?: Record<string, string>
  containers?: DeploymentContainer[]
  scheduling?: Scheduling
}

export interface DeploymentRecord {
  metadata?: DeploymentMetadata
  resource_version?: string
  name?: string
  namespace?: string
  labels?: Record<string, string>
  created_at?: string | null
  updated_replicas?: number
  spec?: { replicas?: number; selector?: Record<string, unknown>; pod_template?: DeploymentPodTemplate; [key: string]: unknown }
  status?: { replicas?: number; ready_replicas?: number; available_replicas?: number; conditions?: Array<Record<string, unknown>>; [key: string]: unknown }
  uid?: string
  replicas?: number
  ready_replicas?: number
  available_replicas?: number
  selector?: Record<string, unknown>
  pod_template?: DeploymentPodTemplate
  container_info?: DeploymentContainer[]
  containers?: DeploymentContainer[]
  resources?: { requests?: Record<string, string>; limits?: Record<string, string>; [key: string]: unknown }
  conditions?: Array<Record<string, unknown>>
  image?: string | null
  container_name?: string | null
  container_port?: number | null
  [key: string]: unknown
}

export interface DeploymentCreatePayload {
  namespace: string
  name: string
  replicas: number
  container_name: string
  image: string
  container_port?: number
  labels?: Record<string, string>
  requests?: Record<string, string>
  limits?: Record<string, string>
  scheduling?: Scheduling
}

export interface DeploymentUpdatePayload {
  resource_version: string
  replicas?: number
  image?: string
  requests?: Record<string, string>
  limits?: Record<string, string>
  scheduling?: Scheduling
}

export interface AuditRecord {
  id: number | string
  operation: string
  resource_type: string
  resource_name: string
  namespace: string
  operator?: string | null
  status: string
  request_payload?: Record<string, unknown> | null
  error_type?: string | null
  error_message?: string | null
  finished_at?: string | null
  created_at?: string | null
  [key: string]: unknown
}

export interface AuditPage {
  items: AuditRecord[]
  total: number
  page: number
  page_size: number
}

export interface TrackingCondition {
  status: string
  reason?: string | null
  message?: string | null
  last_transition_time?: string | null
}

export interface TrackingTaint {
  key: string
  value?: string | null
  effect: string
}

export interface TrackingNode {
  name: string
  ready: boolean
  schedulable: boolean
  allocatable: Record<string, string>
  taints: TrackingTaint[]
}

export interface TrackingEvent {
  uid: string
  type: string
  reason: string
  message: string
  first_timestamp?: string | null
  last_timestamp?: string | null
  count: number
  source: string
}

export interface TrackingDiagnosis {
  code: string
  severity: string
  title: string
  message: string
  evidence: string[]
}

export interface TrackingContainer {
  name: string
  image: string
  state: string
  restart_count: number
  ready: boolean
  waiting_reason?: string | null
  waiting_message?: string | null
}

export interface TrackingPod {
  name: string
  namespace: string
  uid: string
  replica_set_name: string
  phase: string
  scheduled_condition?: TrackingCondition | null
  node_name?: string | null
  created_at?: string | null
  start_time?: string | null
  deletion_timestamp?: string | null
  containers: TrackingContainer[]
  node?: TrackingNode | null
  events: TrackingEvent[]
  diagnoses: TrackingDiagnosis[]
}

export interface TrackingReplicaSet {
  name: string
  uid: string
  created_at?: string | null
  deletion_timestamp?: string | null
  desired_replicas: number
  current_replicas: number
  ready_replicas: number
  available_replicas: number
  pods: TrackingPod[]
}

export interface DeploymentTracking {
  name: string
  namespace: string
  uid: string
  observed_at: string
  desired_replicas: number
  current_replicas: number
  ready_replicas: number
  available_replicas: number
  replica_sets: TrackingReplicaSet[]
}
