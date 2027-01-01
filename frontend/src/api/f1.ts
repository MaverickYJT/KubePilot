import type { ApiEnvelope } from '../types/api'
import type {
  ComponentInstance,
  ComponentListResponse,
  Dict,
  MetricCodeListResponse,
  MetricQueryResult,
  PrometheusStatus,
  TemplatePreview,
} from '../types/observability'
import { http, unwrap } from './http'
import { cleanParams, toPage } from './observability'

const enc = (value: string | number) => encodeURIComponent(String(value))
const base = '/metric-governance'
const comp = '/component-monitoring'

export async function fetchComponents(): Promise<ComponentListResponse> {
  const { data } = await http.get<ApiEnvelope<ComponentListResponse>>(`${comp}/components`)
  return unwrap(data)
}

export async function fetchComponentInstances(componentType: string): Promise<ComponentInstance[]> {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${comp}/components/${enc(componentType)}/instances`)
  return toPage<ComponentInstance>(unwrap(data)).items
}

export async function queryComponentMetrics(params: Record<string, unknown>): Promise<MetricQueryResult> {
  const { data } = await http.get<ApiEnvelope<MetricQueryResult>>(`${comp}/metrics/query`, { params: cleanParams(params) })
  return unwrap(data)
}

export async function fetchPrometheusStatus(): Promise<PrometheusStatus> {
  const { data } = await http.get<ApiEnvelope<PrometheusStatus>>(`${comp}/prometheus/status`)
  return unwrap(data)
}

export async function fetchMetricCodes(params: Record<string, unknown> = {}): Promise<MetricCodeListResponse> {
  const { data } = await http.get<ApiEnvelope<MetricCodeListResponse>>(`${base}/metric-codes`, { params: cleanParams(params) })
  const raw = unwrap(data)
  return { items: raw?.items || [], total: raw?.total ?? (raw?.items?.length || 0), families: raw?.families || [] }
}

export async function fetchMetricMappings(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${base}/mappings`, { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function createMetricMapping(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/mappings`, body)
  return unwrap(data)
}

export async function updateMetricMapping(id: number, body: Dict) {
  const { data } = await http.put<ApiEnvelope<Dict>>(`${base}/mappings/${enc(id)}`, body)
  return unwrap(data)
}

export async function publishMetricMapping(id: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/mappings/${enc(id)}/publish`, {})
  return unwrap(data)
}

export async function archiveMetricMapping(id: number) {
  const { data } = await http.delete<ApiEnvelope<Dict>>(`${base}/mappings/${enc(id)}`)
  return unwrap(data)
}

export async function testMetricMapping(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/mappings/test`, body)
  return unwrap(data)
}

export async function fetchMetricTemplates(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${base}/templates`, { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function fetchMetricTemplate(id: number) {
  const { data } = await http.get<ApiEnvelope<Dict>>(`${base}/templates/${enc(id)}`)
  return unwrap(data)
}

export async function createMetricTemplate(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/templates`, body)
  return unwrap(data)
}

export async function updateMetricTemplate(id: number, body: Dict) {
  const { data } = await http.put<ApiEnvelope<Dict>>(`${base}/templates/${enc(id)}`, body)
  return unwrap(data)
}

export async function createMetricTemplateDraft(id: number, body: Dict = {}) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/templates/${enc(id)}/drafts`, body)
  return unwrap(data)
}

export async function publishMetricTemplate(id: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/templates/${enc(id)}/publish`, {})
  return unwrap(data)
}

export async function previewMetricTemplate(body: Dict): Promise<TemplatePreview> {
  const { data } = await http.post<ApiEnvelope<TemplatePreview>>(`${base}/templates/preview`, body)
  return unwrap(data)
}

export async function previewMetricTemplateById(id: number): Promise<TemplatePreview> {
  const { data } = await http.get<ApiEnvelope<TemplatePreview>>(`${base}/templates/${enc(id)}/preview`)
  return unwrap(data)
}

export async function exportMetricTemplate(id: number) {
  const { data } = await http.get<ApiEnvelope<Dict>>(`${base}/templates/${enc(id)}/export`)
  return unwrap(data)
}

export async function importMetricTemplate(body: any) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/templates/import`, body)
  return unwrap(data)
}

export async function bindMetricTemplate(id: number, body: Dict = {}) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/templates/${enc(id)}/bind`, body)
  return unwrap(data)
}

export async function fetchTemplateBindings() {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${base}/bindings`)
  return toPage(unwrap(data))
}

export async function fetchBindingDiff(id: number) {
  const { data } = await http.get<ApiEnvelope<any>>(`${base}/bindings/${enc(id)}/diff`)
  return unwrap(data)
}

export async function syncBinding(id: number, dryRun = false) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/bindings/${enc(id)}/sync`, { dry_run: dryRun })
  return unwrap(data)
}

export async function rollbackBinding(id: number, templateId?: number) {
  const body: Dict = {}
  if (templateId) body.template_id = templateId
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/bindings/${enc(id)}/rollback`, body)
  return unwrap(data)
}

export async function unbindTemplate(id: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`${base}/bindings/${enc(id)}/unbind`, {})
  return unwrap(data)
}

export async function reconcileTemplates() {
  const { data } = await http.post<ApiEnvelope<any>>(`${base}/reconcile`, {})
  return unwrap(data)
}

export async function fetchTemplateSyncRuns(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>(`${base}/sync-runs`, { params: cleanParams(params) })
  return toPage(unwrap(data))
}
