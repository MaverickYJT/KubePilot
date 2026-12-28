<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { fetchMonitoringHistory, fetchPodMonitoring } from '../../api/monitoring'
import MetricChart from '../../components/monitoring/MetricChart.vue'
import TimeRangeSelector from '../../components/monitoring/TimeRangeSelector.vue'
import type { ContainerUsage, MonitoringRange, PodMonitoring, Sample } from '../../types/monitoring'

const route = useRoute()
const namespace = computed(() => {
  const value = route.params.namespace
  return Array.isArray(value) ? value[0] ?? '' : value ?? ''
})
const podName = computed(() => {
  const value = route.params.podName
  return Array.isArray(value) ? value[0] ?? '' : value ?? ''
})
const range = ref<MonitoringRange>('1h')
const monitoring = ref<PodMonitoring | null>(null)
const monitoringLoading = ref(false)
const monitoringError = ref('')
const cpuSamples = ref<Sample[] | null>(null)
const memorySamples = ref<Sample[] | null>(null)
const cpuHistoryLoading = ref(false)
const memoryHistoryLoading = ref(false)
const cpuHistoryError = ref('')
const memoryHistoryError = ref('')
let monitoringRequestId = 0
let historyRequestId = 0
let disposed = false

const errorMessage = (reason: unknown) => reason instanceof Error ? reason.message : String(reason)
const rangeLabel = computed(() => ({ '1h': '过去 1 小时', '6h': '过去 6 小时', '24h': '过去 24 小时', '7d': '过去 7 天' }[range.value]))
const formatCores = (value?: number | null) => value === null || value === undefined || !Number.isFinite(value) ? '无数据' : `${Number(value.toFixed(3))} cores`
const formatBytes = (value?: number | null) => {
  if (value === null || value === undefined || !Number.isFinite(value)) return '无数据'
  if (value >= 1024 ** 3) return `${(value / 1024 ** 3).toFixed(2)} GiB`
  if (value >= 1024 ** 2) return `${(value / 1024 ** 2).toFixed(1)} MiB`
  if (value >= 1024) return `${(value / 1024).toFixed(1)} KiB`
  return `${Number(value.toFixed(0))} B`
}
const usage = (container: ContainerUsage, metric: 'cpu_usage' | 'memory_usage') => {
  if (monitoring.value?.terminated) return '已终止'
  const value = container[metric]?.value
  return metric === 'cpu_usage' ? formatCores(value) : formatBytes(value)
}
const requestLimit = (value: number | null, unit: 'cores' | 'bytes') => unit === 'cores' ? formatCores(value) : formatBytes(value)

async function loadMonitoring(namespaceValue: string, podValue: string) {
  const currentRequest = ++monitoringRequestId
  monitoring.value = null
  monitoringError.value = ''
  monitoringLoading.value = true
  try {
    const result = await fetchPodMonitoring(namespaceValue, podValue)
    if (!disposed && currentRequest === monitoringRequestId) monitoring.value = result
  } catch (reason) {
    if (!disposed && currentRequest === monitoringRequestId) monitoringError.value = errorMessage(reason)
  } finally {
    if (!disposed && currentRequest === monitoringRequestId) monitoringLoading.value = false
  }
}

async function loadHistory(namespaceValue: string, podValue: string, selectedRange: MonitoringRange) {
  const currentRequest = ++historyRequestId
  cpuSamples.value = null
  memorySamples.value = null
  cpuHistoryError.value = ''
  memoryHistoryError.value = ''
  cpuHistoryLoading.value = true
  memoryHistoryLoading.value = true
  const results = await Promise.allSettled([
    fetchMonitoringHistory({ metric: 'pod_cpu', range: selectedRange, namespace: namespaceValue, pod: podValue }),
    fetchMonitoringHistory({ metric: 'pod_memory', range: selectedRange, namespace: namespaceValue, pod: podValue }),
  ])
  if (disposed || currentRequest !== historyRequestId) return
  const [cpuResult, memoryResult] = results
  if (cpuResult.status === 'fulfilled') cpuSamples.value = cpuResult.value.samples
  else cpuHistoryError.value = errorMessage(cpuResult.reason)
  if (memoryResult.status === 'fulfilled') memorySamples.value = memoryResult.value.samples
  else memoryHistoryError.value = errorMessage(memoryResult.reason)
  cpuHistoryLoading.value = false
  memoryHistoryLoading.value = false
}

watch([namespace, podName], ([namespaceValue, podValue]) => {
  if (!namespaceValue || !podValue) return
  loadMonitoring(namespaceValue, podValue)
  loadHistory(namespaceValue, podValue, range.value)
}, { immediate: true })
watch(range, (selectedRange) => {
  if (namespace.value && podName.value) loadHistory(namespace.value, podName.value, selectedRange)
})
onBeforeUnmount(() => {
  disposed = true
  monitoringRequestId += 1
  historyRequestId += 1
})
</script>

<template>
  <div class="page-heading">
    <div>
      <div class="eyebrow">WORKLOADS / POD DETAIL</div>
      <h1>{{ podName || 'Pod' }} <span class="heading-period">实时监控</span></h1>
      <p class="page-subtitle"><span class="namespace-tag">{{ namespace || '命名空间未知' }}</span> 当前资源使用、容器配置与历史趋势。</p>
    </div>
    <RouterLink class="text-link back-link" to="/monitoring/pods">返回 Pod 列表</RouterLink>
  </div>

  <el-alert v-if="monitoringError" :title="`Pod 当前监控数据不可用：${monitoringError}`" type="error" :closable="false" show-icon class="table-alert" />
  <el-skeleton v-if="monitoringLoading" :rows="3" animated />
  <el-empty v-else-if="!monitoring && !monitoringError" description="暂无 Pod 监控数据" />
  <section v-else-if="monitoring" class="panel pod-current-panel">
    <div class="current-heading">
      <div><div class="eyebrow">CURRENT / POD STATUS</div><h2>当前状态与容器资源</h2></div>
      <div class="pod-status"><span class="phase-label">{{ monitoring.phase || '未知阶段' }}</span><span v-if="monitoring.terminated" class="terminated-label">已终止</span><span class="restart-count">重启 {{ monitoring.restart_count }} 次</span></div>
    </div>
    <el-empty v-if="!monitoring.containers.length" description="暂无容器监控数据" :image-size="64" />
    <el-table v-else :data="monitoring.containers" row-key="container_name" empty-text="暂无容器监控数据" class="data-table">
      <el-table-column prop="container_name" label="容器" min-width="170" />
      <el-table-column label="CPU 使用" min-width="145"><template #default="{ row }">{{ usage(row, 'cpu_usage') }}</template></el-table-column>
      <el-table-column label="CPU requests" min-width="140"><template #default="{ row }">{{ requestLimit(row.cpu_requests, 'cores') }}</template></el-table-column>
      <el-table-column label="CPU limits" min-width="140"><template #default="{ row }">{{ requestLimit(row.cpu_limits, 'cores') }}</template></el-table-column>
      <el-table-column label="内存使用" min-width="145"><template #default="{ row }">{{ usage(row, 'memory_usage') }}</template></el-table-column>
      <el-table-column label="内存 requests" min-width="145"><template #default="{ row }">{{ requestLimit(row.memory_requests, 'bytes') }}</template></el-table-column>
      <el-table-column label="内存 limits" min-width="145"><template #default="{ row }">{{ requestLimit(row.memory_limits, 'bytes') }}</template></el-table-column>
    </el-table>
    <div class="table-footer"><span>当前监控数据</span><span>{{ monitoring.sample_time ? `采样于 ${new Date(monitoring.sample_time).toLocaleString('zh-CN')}` : '采样时间未知' }}</span></div>
  </section>

  <section class="panel history-panel">
    <div class="panel-header">
      <div><div class="eyebrow">HISTORY / PROMETHEUS QUERY</div><h2>历史趋势</h2></div>
      <TimeRangeSelector v-model="range" />
    </div>
    <div class="history-grid">
      <MetricChart title="CPU 使用量" :samples="cpuSamples" unit="cores" :loading="cpuHistoryLoading" :error="cpuHistoryError" :range-label="rangeLabel" />
      <MetricChart title="内存使用量" :samples="memorySamples" unit="bytes" :loading="memoryHistoryLoading" :error="memoryHistoryError" :range-label="rangeLabel" />
    </div>
  </section>
</template>

<style scoped>
.pod-current-panel { margin-bottom: 14px; }
.current-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 17px; }
.current-heading h2, .history-panel h2 { font-size: 13px; margin: 5px 0 0; font-weight: 600; }
.pod-status { display: flex; align-items: center; gap: 8px; }
.phase-label, .terminated-label, .restart-count { padding: 5px 8px; border-radius: 5px; background: #f1f5f1; color: #64746a; font-size: 9px; white-space: nowrap; }
.terminated-label { background: #fff0ee; color: #b5574a; }
.restart-count { font-family: var(--mono); }
.history-panel { padding-bottom: 18px; }
.history-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 13px; margin-top: 13px; }
.history-grid :deep(.monitor-chart-panel) { min-width: 0; }
.back-link { margin: 0; }
@media (max-width: 720px) {
  .history-grid { grid-template-columns: 1fr; }
  .current-heading { flex-direction: column; }
}
</style>
