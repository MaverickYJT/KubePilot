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
