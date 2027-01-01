import type { ApiEnvelope } from '../types/api'
import type { Dict, MetricQueryResult } from '../types/observability'
import { http, isNotFound, unwrap } from './http'
import { cleanParams, toPage } from './observability'

const enc = (value: string | number) => encodeURIComponent(String(value))
const sd = '/service-discovery'
const ms = '/monitor-strategies'

export async function fetchDiscoveryRules(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${sd}/rules`, { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function fetchDiscoveryRule(id: number) {
  const { data } = await http.get<ApiEnvelope<Dict>>(`${sd}/rules/${enc(id)}`)
  return unwrap(data)
}

export async function createDiscoveryRule(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${sd}/rules`, body)
  return unwrap(data)
}

export async function updateDiscoveryRule(id: number, body: Dict) {
  const { data } = await http.put<ApiEnvelope<Dict>>(`${sd}/rules/${enc(id)}`, body)
  return unwrap(data)
}

export async function createDiscoveryRuleDraft(id: number, body: Dict = {}) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${sd}/rules/${enc(id)}/drafts`, body)
  return unwrap(data)
}

export async function publishDiscoveryRule(id: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${sd}/rules/${enc(id)}/publish`, {})
  return unwrap(data)
}

export async function archiveDiscoveryRule(id: number) {
  const { data } = await http.delete<ApiEnvelope<Dict>>(`${sd}/rules/${enc(id)}`)
  return unwrap(data)
}

export async function exportDiscoveryRule(id: number) {
  const { data } = await http.get<ApiEnvelope<Dict>>(`${sd}/rules/${enc(id)}/export`)
  return unwrap(data)
}

export async function importDiscoveryRule(body: any) {
  const { data } = await http.post<ApiEnvelope<any>>(`${sd}/rules/import`, body)
  return unwrap(data)
}

export async function previewDiscoveryRule(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${sd}/rules/preview`, body, { timeout: 60000 })
  return unwrap(data)
}

export async function testDiscoveryRule(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${sd}/rules/test`, body, { timeout: 90000 })
  return unwrap(data)
}

export async function createDiscoveryTask(body: Dict = {}, idempotencyKey?: string) {
  const headers: Dict = {}
  if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey
  const { data } = await http.post<ApiEnvelope<Dict>>(`${sd}/tasks`, body, { headers })
  return unwrap(data)
}

export async function scanServices(body: Dict = {}) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${sd}/scan`, body)
  return unwrap(data)
}

export async function fetchDiscoveryTasks(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${sd}/tasks`, { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function fetchDiscoveryTask(id: number) {
  const { data } = await http.get<ApiEnvelope<Dict>>(`${sd}/tasks/${enc(id)}`)
  return unwrap(data)
}

export async function retryDiscoveryTask(id: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${sd}/tasks/${enc(id)}/retry`, {})
  return unwrap(data)
}

export async function fetchProfiles(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${sd}/profiles`, { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function fetchProfile(id: number) {
  const { data } = await http.get<ApiEnvelope<Dict>>(`${sd}/profiles/${enc(id)}`)
  return unwrap(data)
}

export async function rediscoverProfile(id: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${sd}/profiles/${enc(id)}/rediscover`, {})
  return unwrap(data)
}

export async function syncProfilesCmdb() {
  const { data } = await http.post<ApiEnvelope<any>>(`${sd}/profiles/sync-cmdb`, {})
  return unwrap(data)
}

export async function fetchCmdbRecords(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${sd}/cmdb`, { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function updateCmdbRecord(id: number, body: Dict) {
  const { data } = await http.put<ApiEnvelope<Dict>>(`${sd}/cmdb/${enc(id)}`, body)
  return unwrap(data)
}

export async function syncCmdb() {
  const { data } = await http.post<ApiEnvelope<any>>(`${sd}/cmdb/sync`, {})
  return unwrap(data)
}

export async function fetchStrategyTemplates(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${ms}/templates`, { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function createStrategyTemplate(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${ms}/templates`, body)
  return unwrap(data)
}

export async function updateStrategyTemplate(id: number, body: Dict) {
  const { data } = await http.put<ApiEnvelope<Dict>>(`${ms}/templates/${enc(id)}`, body)
  return unwrap(data)
}

export async function createStrategyTemplateDraft(id: number, body: Dict = {}) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${ms}/templates/${enc(id)}/drafts`, body)
  return unwrap(data)
}

export async function publishStrategyTemplate(id: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${ms}/templates/${enc(id)}/publish`, {})
  return unwrap(data)
}

export async function exportStrategyTemplate(id: number) {
  const { data } = await http.get<ApiEnvelope<Dict>>(`${ms}/templates/${enc(id)}/export`)
  return unwrap(data)
}

export async function importStrategyTemplate(body: any) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${ms}/templates/import`, body)
  return unwrap(data)
}

export async function fetchStrategyMappings(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${ms}/mappings`, { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function createStrategyMapping(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${ms}/mappings`, body)
  return unwrap(data)
}

export async function updateStrategyMapping(id: number, body: Dict) {
  const { data } = await http.put<ApiEnvelope<Dict>>(`${ms}/mappings/${enc(id)}`, body)
  return unwrap(data)
}

export async function deleteStrategyMapping(id: number) {
  const { data } = await http.delete<ApiEnvelope<any>>(`${ms}/mappings/${enc(id)}`)
  return unwrap(data)
}

export async function enableStrategyMapping(id: number, enabled: boolean) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${ms}/mappings/${enc(id)}/enable`, { enabled })
  return unwrap(data)
}

export async function fetchStrategyBindings(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${ms}/bindings`, { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function syncStrategyBinding(id: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${ms}/bindings/${enc(id)}/sync`, {})
  return unwrap(data)
}

export async function unbindStrategyBinding(id: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${ms}/bindings/${enc(id)}/unbind`, {})
  return unwrap(data)
}

export async function reconcileStrategyBindings(body: Dict = {}) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${ms}/bindings/reconcile`, body, { timeout: 90000 })
  return unwrap(data)
}

export async function upgradeStrategyBindings(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${ms}/bindings/upgrade`, body, { timeout: 90000 })
  return unwrap(data)
}

export async function queryPodMetrics(params: Record<string, unknown>): Promise<MetricQueryResult> {
  const paths = [`${ms}/pod-metrics/query`, '/pod-metrics/query', `${sd}/pod-metrics/query`]
  let lastError: unknown
  for (const path of paths) {
    try {
      const { data } = await http.get<ApiEnvelope<MetricQueryResult>>(path, { params: cleanParams(params), timeout: 45000 })
      return unwrap(data)
    } catch (reason) {
      lastError = reason
      if (!isNotFound(reason)) throw reason
    }
  }
  throw lastError
}
