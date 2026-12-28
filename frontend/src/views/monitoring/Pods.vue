<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { fetchPods } from '../../api/kubernetes'
import { fetchPodMonitoring } from '../../api/monitoring'
import type { PodRecord } from '../../types/api'
import type { PodMonitoring } from '../../types/monitoring'

interface PodMetricsState {
  monitoring: PodMonitoring | null
  loading: boolean
  error: string
}

const pods = ref<PodRecord[]>([])
const metrics = ref<Record<string, PodMetricsState>>({})
const loading = ref(false)
const error = ref('')
const search = ref('')
let requestId = 0
let disposed = false

const keyFor = (pod: PodRecord) => `${pod.namespace}/${pod.name}`
const filteredPods = computed(() => {
  const query = search.value.trim().toLowerCase()
  if (!query) return pods.value
  return pods.value.filter((pod) => `${pod.namespace} ${pod.name} ${pod.phase ?? ''}`.toLowerCase().includes(query))
})
const errorMessage = (reason: unknown) => reason instanceof Error ? reason.message : String(reason)
const formatCores = (value?: number | null) => value === null || value === undefined || !Number.isFinite(value) ? '—' : `${Number(value.toFixed(3))} cores`
const formatBytes = (value?: number | null) => {
  if (value === null || value === undefined || !Number.isFinite(value)) return '—'
  if (value >= 1024 ** 3) return `${(value / 1024 ** 3).toFixed(2)} GiB`
  if (value >= 1024 ** 2) return `${(value / 1024 ** 2).toFixed(1)} MiB`
  if (value >= 1024) return `${(value / 1024).toFixed(1)} KiB`
  return `${Number(value.toFixed(0))} B`
}
const total = (values: Array<number | null>) => {
  if (!values.length || values.some((value) => value === null || !Number.isFinite(value))) return null
  return values.reduce<number>((sum, value) => sum + (value ?? 0), 0)
}
const podUsage = (pod: PodRecord, metric: 'cpu_usage' | 'memory_usage') => {
  const state = metrics.value[keyFor(pod)]
  if (state?.loading) return '加载中…'
  if (state?.error) return '获取失败'
  if (!state?.monitoring) return '—'
  if (state.monitoring.terminated) return '已终止'
  const value = state.monitoring[metric]?.value
  return metric === 'cpu_usage' ? formatCores(value) : formatBytes(value)
}
const podRequests = (pod: PodRecord, metric: 'cpu_requests' | 'cpu_limits' | 'memory_requests' | 'memory_limits') => {
  const state = metrics.value[keyFor(pod)]
  if (state?.loading) return '加载中…'
  if (state?.error) return '获取失败'
  if (!state?.monitoring) return '—'
  const value = total(state.monitoring.containers.map((container) => container[metric]))
  return metric.startsWith('cpu') ? formatCores(value) : formatBytes(value)
}

async function loadPods() {
  const currentRequest = ++requestId
  loading.value = true
  error.value = ''
  pods.value = []
  metrics.value = {}
  try {
    const result = await fetchPods({ limit: 500 })
    if (disposed || currentRequest !== requestId) return
    pods.value = result.items
    const nextMetrics: Record<string, PodMetricsState> = {}
    result.items.forEach((pod) => { nextMetrics[keyFor(pod)] = { monitoring: null, loading: true, error: '' } })
    metrics.value = nextMetrics
    loading.value = false
    for (let index = 0; index < result.items.length && currentRequest === requestId && !disposed; index += 5) {
      const batch = result.items.slice(index, index + 5)
      await Promise.all(batch.map(async (pod) => {
        const key = keyFor(pod)
        try {
          const monitoring = await fetchPodMonitoring(pod.namespace, pod.name)
          if (!disposed && currentRequest === requestId) metrics.value[key] = { monitoring, loading: false, error: '' }
        } catch (reason) {
          if (!disposed && currentRequest === requestId) metrics.value[key] = { monitoring: null, loading: false, error: errorMessage(reason) }
        }
      }))
    }
  } catch (reason) {
    if (!disposed && currentRequest === requestId) error.value = errorMessage(reason)
  } finally {
    if (!disposed && currentRequest === requestId) loading.value = false
  }
}

onMounted(loadPods)
onBeforeUnmount(() => {
  disposed = true
  requestId += 1
})
</script>

<template>
  <div class="page-heading">
    <div>
      <div class="eyebrow">WORKLOADS / POD MONITORING</div>
      <h1>Pod 监控 <span class="heading-period">{{ pods.length }} 个</span></h1>
      <p class="page-subtitle">查看 Pod 当前资源使用量与容器 requests、limits 配置。</p>
    </div>
    <el-button class="refresh-button" :loading="loading" @click="loadPods"><el-icon><Refresh /></el-icon>刷新 Pods</el-button>
  </div>

  <section class="panel table-panel">
    <div class="filter-bar">
      <div class="filter-title"><div class="eyebrow">KUBERNETES / RESOURCE USAGE</div><h2>Pod 资源列表</h2></div>
      <div class="filters"><el-input v-model="search" clearable placeholder="搜索 namespace / name / phase" class="filter-select" /></div>
    </div>
    <el-alert v-if="error" :title="`Pod 列表不可用：${error}`" type="error" :closable="false" show-icon class="table-alert" />
    <el-table v-loading="loading" :data="filteredPods" :row-key="keyFor" empty-text="暂无符合条件的 Pod" class="data-table">
      <el-table-column label="Pod 名称" min-width="220">
        <template #default="{ row }">
          <div class="pod-name-cell"><span class="pod-glyph">⠿</span><div><RouterLink class="text-link pod-monitor-link" :to="`/monitoring/pods/${encodeURIComponent(row.namespace)}/${encodeURIComponent(row.name)}`">{{ row.name }}</RouterLink><small>{{ row.namespace }}</small></div></div>
        </template>
      </el-table-column>
      <el-table-column label="命名空间" min-width="130"><template #default="{ row }"><span class="namespace-tag">{{ row.namespace }}</span></template></el-table-column>
      <el-table-column label="阶段" width="115"><template #default="{ row }"><span class="muted-cell">{{ row.phase || '未知' }}</span></template></el-table-column>
      <el-table-column label="所在节点" min-width="150"><template #default="{ row }"><span class="muted-cell">{{ row.node_name || '未调度' }}</span></template></el-table-column>
      <el-table-column label="CPU 使用" min-width="130"><template #default="{ row }"><span class="resource-value">{{ podUsage(row, 'cpu_usage') }}</span></template></el-table-column>
      <el-table-column label="内存使用" min-width="130"><template #default="{ row }"><span class="resource-value">{{ podUsage(row, 'memory_usage') }}</span></template></el-table-column>
      <el-table-column label="CPU requests / limits" min-width="180"><template #default="{ row }"><span class="resource-value">{{ podRequests(row, 'cpu_requests') }} / {{ podRequests(row, 'cpu_limits') }}</span></template></el-table-column>
      <el-table-column label="内存 requests / limits" min-width="200"><template #default="{ row }"><span class="resource-value">{{ podRequests(row, 'memory_requests') }} / {{ podRequests(row, 'memory_limits') }}</span></template></el-table-column>
      <el-table-column label="监控状态" min-width="150"><template #default="{ row }"><span v-if="metrics[keyFor(row)]?.loading" class="muted-cell">读取监控数据…</span><span v-else-if="metrics[keyFor(row)]?.error" class="inline-error">{{ metrics[keyFor(row)]?.error }}</span><span v-else-if="metrics[keyFor(row)]?.monitoring?.terminated" class="muted-cell">已终止</span><span v-else-if="metrics[keyFor(row)]?.monitoring" class="muted-cell">{{ metrics[keyFor(row)]?.monitoring?.sample_time ? new Date(metrics[keyFor(row)]!.monitoring!.sample_time!).toLocaleTimeString('zh-CN') : '采样时间未知' }}</span><span v-else class="muted-cell">无监控数据</span></template></el-table-column>
    </el-table>
    <div class="table-footer"><span>数据来源：Kubernetes Pods 与 Pod Monitoring API</span><span>显示 {{ filteredPods.length }} / {{ pods.length }} 个 Pod</span></div>
  </section>
</template>

<style scoped>
.pod-monitor-link { margin: 0; font-size: 10px; font-weight: 600; }
.pod-name-cell small { display: block; margin-top: 4px; color: #a0aaa3; font-size: 8px; }
.resource-value { white-space: nowrap; }
</style>
