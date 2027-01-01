import axios from 'axios'
import type { ApiEnvelope } from '../types/api'
import type { Dict, EventCollectorStatus, EventSummary } from '../types/observability'
import { http, unwrap } from './http'
import { cleanParams, toPage } from './observability'
import { triggerDownload } from '../utils/observability'

const enc = (value: string | number) => encodeURIComponent(String(value))

export async function fetchEvents(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>('/events', { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function fetchEventDetail(id: number) {
  const { data } = await http.get<ApiEnvelope<Dict>>(`/events/${enc(id)}`)
  return unwrap(data)
}

export async function fetchEventSummary(params: Record<string, unknown> = {}): Promise<EventSummary> {
  const { data } = await http.get<ApiEnvelope<EventSummary>>('/events/summary', { params: cleanParams(params) })
  return unwrap(data)
}

export async function fetchEventRetention() {
  const { data } = await http.get<ApiEnvelope<any>>('/events/retention')
  return unwrap(data)
}

export async function fetchEventCategories() {
  const { data } = await http.get<ApiEnvelope<any>>('/events/categories')
  return unwrap(data)
}

export async function updateEventRetention(body: Dict) {
  const { data } = await http.put<ApiEnvelope<any>>('/events/retention', body)
  return unwrap(data)
}

export async function cleanupEventRetention() {
  const { data } = await http.post<ApiEnvelope<Dict>>('/events/retention/cleanup', {})
  return unwrap(data)
}

export async function fetchEventCollectorStatus(): Promise<EventCollectorStatus> {
  const { data } = await http.get<ApiEnvelope<EventCollectorStatus>>('/events/collector/status')
  return unwrap(data)
}

export async function syncEvents() {
  const { data } = await http.post<ApiEnvelope<EventCollectorStatus>>('/events/collector/sync', {}, { timeout: 60000 })
  return unwrap(data)
}

export async function resyncEvents() {
  const { data } = await http.post<ApiEnvelope<EventCollectorStatus>>('/events/collector/resync', {}, { timeout: 90000 })
  return unwrap(data)
}

export async function exportEvents(format: 'csv' | 'json', params: Record<string, unknown>): Promise<string> {
  try {
    const response = await http.get('/events/export', {
      params: { ...cleanParams(params), format },
      responseType: 'blob',
      timeout: 90000,
    })
    const blob = response.data as Blob
    const disposition = String(response.headers?.['content-disposition'] || '')
    const match = disposition.match(/filename\*?=(?:UTF-8'')?"?([^";]+)"?/i)
    const fallback = `k8s-events.${format}`
    const filename = match ? decodeURIComponent(match[1].trim()) : fallback
    triggerDownload(blob, filename)
    return filename
  } catch (reason) {
    if (axios.isAxiosError(reason) && reason.response?.data instanceof Blob) {
      try {
        const text = await (reason.response.data as Blob).text()
        const parsed = JSON.parse(text)
        const message = parsed.message || parsed.error?.message
        if (message) throw new Error(message)
      } catch (inner) {
        if (inner instanceof Error && inner.message && !inner.message.startsWith('Unexpected')) throw inner
      }
    }
    throw reason
  }
}

export async function fetchAlertRules(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<unknown>>('/event-alerts/rules', { params: cleanParams(params) })
  return toPage(unwrap(data))
}

export async function createAlertRule(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>('/event-alerts/rules', body)
  return unwrap(data)
}

export async function updateAlertRule(id: number, body: Dict) {
  const { data } = await http.put<ApiEnvelope<Dict>>(`/event-alerts/rules/${enc(id)}`, body)
  return unwrap(data)
}

export async function deleteAlertRule(id: number) {
  const { data } = await http.delete<ApiEnvelope<any>>(`/event-alerts/rules/${enc(id)}`)
  return unwrap(data)
}

export async function enableAlertRule(id: number, enabled: boolean) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`/event-alerts/rules/${enc(id)}/enable`, { enabled })
  return unwrap(data)
}

export async function silenceAlertRule(id: number, durationSeconds: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`/event-alerts/rules/${enc(id)}/silence`, { duration_seconds: durationSeconds })
  return unwrap(data)
}

export async function testAlertRule(body: Dict) {
  const { data } = await http.post<ApiEnvelope<Dict>>('/event-alerts/rules/test', body)
  return unwrap(data)
}

export async function fetchAlerts(params: Record<string, unknown> = {}) {
  const { data } = await http.get<ApiEnvelope<any>>('/event-alerts/alerts', { params: cleanParams(params) })
  const raw = unwrap(data)
  const page = toPage(raw)
  const summary = raw?.summary || raw?.data?.summary || page.summary
  return { ...page, summary }
}

export async function fetchAlertDetail(id: number) {
  const { data } = await http.get<ApiEnvelope<any>>(`/event-alerts/alerts/${enc(id)}`)
  return unwrap(data)
}

export async function ackAlert(id: number, operator?: string) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`/event-alerts/alerts/${enc(id)}/ack`, operator ? { operator } : {})
  return unwrap(data)
}

export async function resolveAlert(id: number) {
  const { data } = await http.post<ApiEnvelope<Dict>>(`/event-alerts/alerts/${enc(id)}/resolve`, {})
  return unwrap(data)
}

export async function evaluateAlerts() {
  const { data } = await http.post<ApiEnvelope<Dict>>('/event-alerts/evaluate', {})
  return unwrap(data)
}
