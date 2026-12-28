export interface MetricValue {
  value: number | null
  unit: 'cores' | 'bytes' | 'count'
  sample_time: string | null
}

export interface Sample {
  timestamp: string
  value: number
}

export interface ClusterOverview {
  node_count: number
  ready_node_count: number
  cpu_capacity: MetricValue
  cpu_allocatable: MetricValue
  cpu_usage: MetricValue
  memory_capacity: MetricValue
  memory_allocatable: MetricValue
  memory_usage: MetricValue
  pod_count: number | null
  running_pod_count: number | null
  pending_pod_count: number | null
}

export interface NodeMonitoring {
  node_name: string
  cpu_usage: MetricValue
  cpu_capacity: MetricValue
  cpu_allocatable: MetricValue
  memory_usage: MetricValue
  memory_capacity: MetricValue
  memory_allocatable: MetricValue
  cpu_history: Sample[]
  memory_history: Sample[]
}

export interface ContainerUsage {
  container_name: string
  cpu_usage: MetricValue
  memory_usage: MetricValue
  cpu_requests: number | null
  cpu_limits: number | null
  memory_requests: number | null
  memory_limits: number | null
}

export interface PodMonitoring {
  namespace: string
  pod_name: string
  phase: string | null
  terminated: boolean
  cpu_usage: MetricValue
  memory_usage: MetricValue
  containers: ContainerUsage[]
  restart_count: number
  sample_time: string | null
}

export interface DeploymentPodUsage {
  pod_name: string
  phase: string
  cpu_usage: MetricValue
  memory_usage: MetricValue
}

export interface DeploymentMonitoring {
  namespace: string
  deployment_name: string
  desired_replicas: number
  current_replicas: number
  ready_replicas: number
  available_replicas: number
  cpu_usage: MetricValue
  memory_usage: MetricValue
  pods: DeploymentPodUsage[]
  cpu_history: Sample[]
  memory_history: Sample[]
}

export interface HistoryResult {
  metric: string
  unit: 'cores' | 'bytes'
  start: string
  end: string
  step_seconds: number
  samples: Sample[]
}

export type MetricType = 'node_cpu' | 'node_memory' | 'pod_cpu' | 'pod_memory' | 'deployment_cpu' | 'deployment_memory'
export type MonitoringRange = '1h' | '6h' | '24h' | '7d'

export interface HistoryFilters {
  metric: MetricType
  range: MonitoringRange
  node?: string
  namespace?: string
  pod?: string
  deployment?: string
  start?: string
  end?: string
}
