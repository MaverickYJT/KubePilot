import { ElMessageBox } from 'element-plus'
import type { Dict } from '../types/observability'

export async function confirmAction(message: string, title = '操作确认'): Promise<boolean> {
  try {
    await ElMessageBox.confirm(message, title, {
      type: 'warning',
      confirmButtonText: '确认',
      cancelButtonText: '取消',
    })
    return true
  } catch {
    return false
  }
}

export const COMPONENT_TYPES = [
  { value: 'kube-apiserver', label: 'kube-apiserver' },
  { value: 'etcd', label: 'etcd' },
  { value: 'kube-scheduler', label: 'kube-scheduler' },
  { value: 'kube-controller-manager', label: 'kube-controller-manager' },
  { value: 'coredns', label: 'CoreDNS' },
]

export const EVENT_CATEGORIES = [
  { value: 'scheduling', label: '调度' },
  { value: 'lifecycle', label: '生命周期' },
  { value: 'health', label: '健康与异常' },
  { value: 'network', label: '网络' },
  { value: 'storage', label: '存储' },
  { value: 'security', label: '安全权限' },
  { value: 'workload', label: '工作负载' },
  { value: 'node', label: '节点' },
  { value: 'other', label: '其他' },
]

export function categoryLabel(value?: string): string {
  return EVENT_CATEGORIES.find((item) => item.value === value)?.label || value || '其他'
}

export function componentLabel(value?: string): string {
  return COMPONENT_TYPES.find((item) => item.value === value)?.label || value || '—'
}

export function formatTime(value?: string | number | null): string {
  if (value === undefined || value === null || value === '' || value === 0) return '—'
  const date = typeof value === 'number' ? new Date(value < 1e12 ? value * 1000 : value) : new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  return date.toLocaleString('zh-CN', { hour12: false })
}

export function formatClock(value?: string | number | null): string {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  return date.toLocaleTimeString('zh-CN', { hour12: false })
}

export function shortDigest(value?: string | null): string {
  return value ? value.slice(0, 10) : '—'
}

export function prettyJson(value: unknown): string {
  if (value === undefined || value === null || value === '') return '{}'
  if (typeof value === 'string') {
    try { return JSON.stringify(JSON.parse(value), null, 2) } catch { return value }
  }
  try { return JSON.stringify(value, null, 2) } catch { return String(value) }
}

export function asObject(value: unknown): Dict {
  if (value && typeof value === 'object' && !Array.isArray(value)) return value as Dict
  if (typeof value === 'string' && value.trim()) {
    try {
      const parsed = JSON.parse(value)
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) return parsed
    } catch { /* ignore malformed json */ }
  }
  return {}
}

export function asArray<T = any>(value: unknown): T[] {
  if (Array.isArray(value)) return value
  if (typeof value === 'string' && value.trim()) {
    try {
      const parsed = JSON.parse(value)
      if (Array.isArray(parsed)) return parsed
    } catch { /* ignore */ }
  }
  return []
}

export function parseJsonInput<T = unknown>(text: string, label: string, fallback?: T): T {
  const trimmed = text.trim()
  if (!trimmed) {
    if (fallback !== undefined) return fallback
    throw new Error(`${label}不能为空`)
  }
  try {
    return JSON.parse(trimmed) as T
  } catch {
    throw new Error(`${label}不是合法的 JSON`)
  }
}

export function downloadJson(data: unknown, filename: string) {
  const blob = new Blob([prettyJson(data)], { type: 'application/json;charset=utf-8' })
  triggerDownload(blob, filename)
}

export function triggerDownload(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = filename
  document.body.appendChild(anchor)
  anchor.click()
  document.body.removeChild(anchor)
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

export function statusTagType(status?: string | null): 'success' | 'warning' | 'info' | 'danger' | 'primary' {
  const value = String(status ?? '').toUpperCase()
  if (['HEALTHY', 'PUBLISHED', 'SUCCESS', 'SYNCED', 'BOUND', 'DISCOVERED', 'LOCAL', 'SENT', 'RECOVERED', 'UP', 'READY', 'OK', 'ACTIVE'].includes(value)) return 'success'
  if (['DOWN', 'FAILED', 'ERROR', 'FIRING', 'CRITICAL', 'UNHEALTHY'].includes(value)) return 'danger'
  if (['DRAFT', 'PENDING', 'DEGRADED', 'PARTIAL_FAILED', 'WARNING', 'UNDISCOVERABLE', 'SUPPRESSED', 'DRIFT', 'DRIFTED', 'RETRYING', 'WARN'].includes(value)) return 'warning'
  return 'info'
}

export function severityTagType(severity?: string): 'success' | 'warning' | 'info' | 'danger' {
  const value = String(severity ?? '').toLowerCase()
  if (value === 'critical' || value === 'error') return 'danger'
  if (value === 'warning' || value === 'warn') return 'warning'
  return 'info'
}

export function labelSummary(labels?: Record<string, unknown>): string {
  if (!labels) return ''
  const keys = Object.keys(labels).filter((k) => k !== '__name__').slice(0, 3)
  return keys.map((k) => `${k}=${labels[k]}`).join(', ')
}

export function csvList(text: string): string[] {
  return text.split(/[,，\s]+/).map((item) => item.trim()).filter(Boolean)
}
