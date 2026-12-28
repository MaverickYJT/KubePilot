import type { ApiEnvelope } from '../types/api'
import type { ClusterOverview, DeploymentMonitoring, HistoryFilters, HistoryResult, MonitoringRange, NodeMonitoring, PodMonitoring, Sample } from '../types/monitoring'
import { http, unwrap } from './http'

const path = (value: string) => encodeURIComponent(value)

export async function fetchMonitoringOverview(): Promise<ClusterOverview> {
  const { data } = await http.get<ApiEnvelope<ClusterOverview>>('/monitoring/cluster/overview')
  return unwrap(data)
}

export async function fetchNodeMonitoring(node: string): Promise<NodeMonitoring> {
  const { data } = await http.get<ApiEnvelope<NodeMonitoring>>(`/monitoring/nodes/${path(node)}`)
  return unwrap(data)
}

export async function fetchPodMonitoring(namespace: string, pod: string): Promise<PodMonitoring> {
  const { data } = await http.get<ApiEnvelope<PodMonitoring>>(`/monitoring/pods/${path(namespace)}/${path(pod)}`)
  return unwrap(data)
}

export async function fetchDeploymentMonitoring(namespace: string, deployment: string): Promise<DeploymentMonitoring> {
  const { data } = await http.get<ApiEnvelope<DeploymentMonitoring>>(`/monitoring/deployments/${path(namespace)}/${path(deployment)}`)
  return unwrap(data)
}

export function historyStep(range: MonitoringRange): number {
  const seconds = { '1h': 3600, '6h': 21600, '24h': 86400, '7d': 604800 }[range]
  return Math.min(3600, Math.max(30, Math.ceil(seconds / 9999 / 30) * 30))
}

export async function fetchMonitoringHistory(filters: HistoryFilters): Promise<HistoryResult> {
  const seconds = { '1h': 3600, '6h': 21600, '24h': 86400, '7d': 604800 }[filters.range]
  const end = filters.end ? new Date(filters.end) : new Date()
  const start = filters.start ? new Date(filters.start) : new Date(end.getTime() - seconds * 1000)
  const params: Record<string, string | number> = {
    metric: filters.metric,
    start: start.toISOString(),
    end: end.toISOString(),
    step: historyStep(filters.range),
  }
  if (filters.node) params.node = filters.node
  if (filters.namespace) params.namespace = filters.namespace
  if (filters.pod) params.pod = filters.pod
  if (filters.deployment) params.deployment = filters.deployment
  const { data } = await http.get<ApiEnvelope<HistoryResult>>('/monitoring/query', { params })
  return unwrap(data)
}

export function normalizeSamples(samples: Sample[] | null | undefined): Sample[] {
  if (!Array.isArray(samples)) return []
  return samples.flatMap((sample) => {
    if (!sample || typeof sample !== 'object' || sample.value === null || sample.value === undefined || !sample.timestamp) return []
    const timestamp = new Date(sample.timestamp).getTime()
    const value = Number(sample.value)
    return Number.isFinite(timestamp) && Number.isFinite(value) ? [{ timestamp: new Date(timestamp).toISOString(), value }] : []
  })
}
