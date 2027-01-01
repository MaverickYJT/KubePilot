import type { PageResult } from '../types/observability'

export function cleanParams(source: Record<string, unknown>): Record<string, unknown> {
  const result: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(source || {})) {
    if (value === undefined || value === null || value === '') continue
    if (Array.isArray(value) && !value.length) continue
    result[key] = value
  }
  return result
}

export function extractList<T = any>(data: any): T[] {
  if (Array.isArray(data)) return data
  if (data && typeof data === 'object') {
    if (Array.isArray(data.items)) return data.items
    if (Array.isArray(data.list)) return data.list
    if (Array.isArray(data.records)) return data.records
  }
  return []
}

export function toPage<T = any>(data: any): PageResult<T> {
  const items = extractList<T>(data)
  if (Array.isArray(data)) return { items, total: items.length, page: 1, page_size: items.length || 20 }
  const total = Number(data?.total ?? items.length)
  return {
    items,
    total: Number.isFinite(total) ? total : items.length,
    page: Number(data?.page ?? 1),
    page_size: Number(data?.page_size ?? (items.length || 20)),
    summary: data && typeof data.summary === 'object' && data.summary ? data.summary : undefined,
  }
}
