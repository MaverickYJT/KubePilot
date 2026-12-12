import type { ApiEnvelope, Cluster, NodeRecord, Page, PodRecord, Readiness } from '../types/api'
import { http, unwrap } from './http'

export async function fetchReadiness(): Promise<Readiness> {
  const { data } = await http.get<ApiEnvelope<Readiness>>('/health/ready')
  return unwrap(data)
}

export async function fetchCluster(): Promise<Cluster> {
  const { data } = await http.get<ApiEnvelope<Cluster>>('/kubernetes/cluster')
  return unwrap(data)
}

export async function fetchNodes(): Promise<NodeRecord[]> {
  const { data } = await http.get<ApiEnvelope<NodeRecord[] | { items: NodeRecord[] }>>('/kubernetes/nodes')
  const payload = unwrap(data)
  return Array.isArray(payload) ? payload : payload.items
}

export async function fetchPods(filters: { namespace?: string; phase?: string; limit?: number; continueToken?: string } = {}): Promise<Page<PodRecord>> {
  const params: Record<string, string | number> = { limit: filters.limit ?? 100 }
  if (filters.namespace) params.namespace = filters.namespace
  if (filters.phase) params.phase = filters.phase
  if (filters.continueToken) params.continue_token = filters.continueToken
  const { data } = await http.get<ApiEnvelope<Page<PodRecord> | PodRecord[]>>('/kubernetes/pods', { params })
  const payload = unwrap(data)
  return Array.isArray(payload) ? { items: payload } : payload
}
