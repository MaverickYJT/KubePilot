import type { ApiEnvelope, AuditPage, AuditRecord, DeploymentCreatePayload, DeploymentRecord, DeploymentTracking, DeploymentUpdatePayload, NodeTaintsInfo } from '../types/api'
import { http, unwrap } from './http'

export async function fetchDeployments(filters: { namespace?: string; name?: string; label_selector?: string } = {}): Promise<DeploymentRecord[]> {
  const params: Record<string, string> = {}
  if (filters.namespace) params.namespace = filters.namespace
  if (filters.name) params.name = filters.name
  if (filters.label_selector) params.label_selector = filters.label_selector
  const { data } = await http.get<ApiEnvelope<{ items: DeploymentRecord[] }>>('/deployments', { params })
  return unwrap(data).items
}

const deploymentPath = (namespace: string, name: string) => `/deployments/${encodeURIComponent(namespace)}/${encodeURIComponent(name)}`

export async function fetchNodeTaints(name: string): Promise<NodeTaintsInfo> {
  const { data } = await http.get<ApiEnvelope<NodeTaintsInfo>>(`/nodes/${encodeURIComponent(name)}/taints`)
  return unwrap(data)
}

export async function fetchDeployment(name: string, namespace: string): Promise<DeploymentRecord> {
  const { data } = await http.get<ApiEnvelope<DeploymentRecord>>(deploymentPath(namespace, name))
  return unwrap(data)
}

export async function fetchDeploymentTracking(name: string, namespace: string): Promise<DeploymentTracking> {
  const { data } = await http.get<ApiEnvelope<DeploymentTracking>>(`${deploymentPath(namespace, name)}/tracking`)
  return unwrap(data)
}

const newRequestId = (): string => globalThis.crypto.randomUUID()

export async function createDeployment(payload: DeploymentCreatePayload, requestId?: string): Promise<DeploymentRecord> {
  const { data } = await http.post<ApiEnvelope<DeploymentRecord>>('/deployments', payload, { headers: { 'Idempotency-Key': requestId || newRequestId() } })
  return unwrap(data)
}

export async function updateDeployment(name: string, namespace: string, payload: DeploymentUpdatePayload, requestId?: string): Promise<DeploymentRecord> {
  const { data } = await http.patch<ApiEnvelope<DeploymentRecord>>(deploymentPath(namespace, name), payload, { headers: { 'Idempotency-Key': requestId || newRequestId() } })
  return unwrap(data)
}

export async function deleteDeployment(name: string, namespace: string, requestId?: string): Promise<void> {
  const { data } = await http.delete<ApiEnvelope<{ deleted: boolean }>>(deploymentPath(namespace, name), { headers: { 'Idempotency-Key': requestId || newRequestId() } })
  unwrap(data)
}

export async function fetchAudits(filters: {
  namespace?: string
  resource_type?: string
  resource_name?: string
  operation?: string
  status?: string
  start_time?: string
  end_time?: string
  page: number
  page_size: number
}): Promise<AuditPage> {
  const params: Record<string, string | number> = { page: filters.page, page_size: filters.page_size }
  if (filters.namespace) params.namespace = filters.namespace
  if (filters.resource_type) params.resource_type = filters.resource_type
  if (filters.resource_name) params.resource_name = filters.resource_name
  if (filters.operation) params.operation = filters.operation
  if (filters.status) params.status = filters.status
  if (filters.start_time) params.start_time = filters.start_time
  if (filters.end_time) params.end_time = filters.end_time
  const { data } = await http.get<ApiEnvelope<AuditPage>>('/audits', { params })
  return unwrap(data)
}
