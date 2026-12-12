import type { NodeRecord } from '../types/api'

export function nodeMetric(node: NodeRecord, metric: 'cpu' | 'memory' | 'pods', kind: 'capacity' | 'allocatable'): string | number | undefined {
  const flat = node[`${metric}_${kind}` as keyof NodeRecord]
  if (typeof flat === 'string' || typeof flat === 'number') return flat
  return node[kind]?.[metric === 'cpu' ? 'cpu' : metric === 'memory' ? 'memory' : 'pods']
}

export function cpuMillicores(value?: string | number): number {
  if (value === undefined || value === null) return 0
  const text = String(value)
  if (text.endsWith('m')) return Number.parseFloat(text) || 0
  return (Number.parseFloat(text) || 0) * 1000
}

export function memoryMiB(value?: string | number): number {
  if (value === undefined || value === null) return 0
  const text = String(value)
  const numeric = Number.parseFloat(text) || 0
  if (text.endsWith('Ki')) return numeric / 1024
  if (text.endsWith('Mi')) return numeric
  if (text.endsWith('Gi')) return numeric * 1024
  if (text.endsWith('Ti')) return numeric * 1024 * 1024
  if (text.endsWith('K')) return numeric * 1000 / 1024 / 1024
  if (text.endsWith('M')) return numeric * 1000 * 1000 / 1024 / 1024
  if (text.endsWith('G')) return numeric * 1000 * 1000 * 1000 / 1024 / 1024
  if (text.endsWith('T')) return numeric * 1000 ** 4 / 1024 / 1024
  return numeric / 1024 / 1024
}

export function formatCpu(value?: string | number): string {
  if (value === undefined || value === null || value === '') return '—'
  const cores = cpuMillicores(value) / 1000
  return cores < 1 ? `${cpuMillicores(value)}m` : `${Number(cores.toFixed(2))} 核`
}

export function formatMemory(value?: string | number): string {
  if (value === undefined || value === null || value === '') return '—'
  const mib = memoryMiB(value)
  if (mib >= 1024) return `${Number((mib / 1024).toFixed(1))} GiB`
  return `${Number(mib.toFixed(0))} MiB`
}
