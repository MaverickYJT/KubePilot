<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { fetchDeploymentMonitoring, fetchMonitoringHistory } from '../../api/monitoring'
import MetricCard from '../../components/monitoring/MetricCard.vue'
import MetricChart from '../../components/monitoring/MetricChart.vue'
import TimeRangeSelector from '../../components/monitoring/TimeRangeSelector.vue'
import type { DeploymentMonitoring, MonitoringRange, Sample } from '../../types/monitoring'

const route = useRoute()
const routeParam = (value: string | string[] | undefined) => Array.isArray(value) ? value[0] ?? '' : value ?? ''
const namespace = computed(() => routeParam(route.params.namespace))
const deploymentName = computed(() => routeParam(route.params.deploymentName))
const range = ref<MonitoringRange>('1h')
const monitoring = ref<DeploymentMonitoring | null>(null)
const monitoringLoading = ref(false)
const monitoringError = ref('')
const cpuSamples = ref<Sample[] | null>(null)
const memorySamples = ref<Sample[] | null>(null)
const cpuLoading = ref(false)
const memoryLoading = ref(false)
const cpuError = ref('')
const memoryError = ref('')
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
const usage = (value: number | null | undefined, unit: 'cores' | 'bytes') => unit === 'cores' ? formatCores(value) : formatBytes(value)

async function loadMonitoring(namespaceValue: string, deploymentValue: string) {
  const currentRequest = ++monitoringRequestId
  monitoring.value = null
  monitoringError.value = ''
  monitoringLoading.value = true
  try {
    const result = await fetchDeploymentMonitoring(namespaceValue, deploymentValue)
    if (!disposed && currentRequest === monitoringRequestId) monitoring.value = result
  } catch (reason) {
    if (!disposed && currentRequest === monitoringRequestId) monitoringError.value = errorMessage(reason)
  } finally {
    if (!disposed && currentRequest === monitoringRequestId) monitoringLoading.value = false
  }
}

async function loadHistory(namespaceValue: string, deploymentValue: string, selectedRange: MonitoringRange) {
  const currentRequest = ++historyRequestId
  cpuSamples.value = null
  memorySamples.value = null
  cpuError.value = ''
  memoryError.value = ''
  cpuLoading.value = true
  memoryLoading.value = true
  const results = await Promise.allSettled([
    fetchMonitoringHistory({ metric: 'deployment_cpu', range: selectedRange, namespace: namespaceValue, deployment: deploymentValue }),
    fetchMonitoringHistory({ metric: 'deployment_memory', range: selectedRange, namespace: namespaceValue, deployment: deploymentValue }),
  ])
  if (disposed || currentRequest !== historyRequestId) return
  const [cpuResult, memoryResult] = results
  if (cpuResult.status === 'fulfilled') cpuSamples.value = cpuResult.value.samples
  else cpuError.value = errorMessage(cpuResult.reason)
  if (memoryResult.status === 'fulfilled') memorySamples.value = memoryResult.value.samples
  else memoryError.value = errorMessage(memoryResult.reason)
  cpuLoading.value = false
  memoryLoading.value = false
}

watch([namespace, deploymentName], ([namespaceValue, deploymentValue]) => {
  if (!namespaceValue || !deploymentValue) return
  loadMonitoring(namespaceValue, deploymentValue)
  loadHistory(namespaceValue, deploymentValue, range.value)
}, { immediate: true })
watch(range, (selectedRange) => {
  if (namespace.value && deploymentName.value) loadHistory(namespace.value, deploymentName.value, selectedRange)
})
onBeforeUnmount(() => {
  disposed = true
  monitoringRequestId += 1
  historyRequestId += 1
})
</script>

<template>
  <div class="page-heading">
    <div><div class="eyebrow">MONITORING / DEPLOYMENT DETAIL</div><h1>{{ deploymentName || 'Deployment' }} <span class="heading-period">实时监控</span></h1><p class="page-subtitle"><span class="namespace-tag">{{ namespace || '命名空间未知' }}</span> 当前副本、资源用量与历史趋势。</p></div>
    <div class="heading-actions"><RouterLink class="text-link" to="/deployments">部署管理</RouterLink><RouterLink class="text-link tracking-link" :to="{ name: 'deployment-tracking', params: { namespace, name: deploymentName } }">跟踪诊断</RouterLink></div>
  </div>

  <el-alert v-if="monitoringError" :title="`Deployment 当前监控数据不可用：${monitoringError}`" type="error" :closable="false" show-icon class="table-alert" />
  <el-skeleton v-if="monitoringLoading" :rows="3" animated />
  <el-empty v-else-if="!monitoring && !monitoringError" description="暂无 Deployment 监控数据" />
  <template v-else-if="monitoring">
    <section class="replica-panel panel">
      <div class="current-heading"><div><div class="eyebrow">CURRENT / REPLICA STATUS</div><h2>副本状态与当前用量</h2></div><span class="sample-time">{{ monitoring.cpu_usage.sample_time ? `采样于 ${new Date(monitoring.cpu_usage.sample_time).toLocaleString('zh-CN')}` : '采样时间未知' }}</span></div>
      <div class="replica-counts"><div><small>期望副本</small><strong>{{ monitoring.desired_replicas }}</strong></div><div><small>当前副本</small><strong>{{ monitoring.current_replicas }}</strong></div><div><small>就绪副本</small><strong>{{ monitoring.ready_replicas }}</strong></div><div><small>可用副本</small><strong>{{ monitoring.available_replicas }}</strong></div></div>
      <div class="usage-grid"><MetricCard label="CPU Usage" :metric="monitoring.cpu_usage" unit="cores" tone="green" /><MetricCard label="Memory Usage" :metric="monitoring.memory_usage" unit="bytes" tone="blue" /></div>
    </section>

    <section class="panel pods-panel">
      <div class="panel-header"><div><div class="eyebrow">PODS / BACKEND MONITORING</div><h2>Pod 用量明细</h2></div><span class="panel-caption">{{ monitoring.pods.length }} PODS</span></div>
      <el-empty v-if="!monitoring.pods.length" description="暂无 Pod 监控数据" :image-size="64" />
      <el-table v-else :data="monitoring.pods" row-key="pod_name" empty-text="暂无 Pod 监控数据" class="data-table">
        <el-table-column label="Pod 名称" min-width="220"><template #default="{ row }"><div class="pod-name-cell"><span class="pod-glyph">⠿</span><b>{{ row.pod_name }}</b></div></template></el-table-column>
        <el-table-column prop="phase" label="状态" min-width="125"><template #default="{ row }"><span class="phase-label">{{ row.phase || '未知' }}</span></template></el-table-column>
        <el-table-column label="CPU Usage" min-width="150"><template #default="{ row }">{{ usage(row.cpu_usage?.value, 'cores') }}</template></el-table-column>
        <el-table-column label="Memory Usage" min-width="155"><template #default="{ row }">{{ usage(row.memory_usage?.value, 'bytes') }}</template></el-table-column>
      </el-table>
    </section>
  </template>

  <section class="panel history-panel">
    <div class="panel-header"><div><div class="eyebrow">HISTORY / PROMETHEUS QUERY</div><h2>历史趋势</h2></div><TimeRangeSelector v-model="range" /></div>
    <div class="history-grid">
      <MetricChart title="CPU 使用量" :samples="cpuSamples" unit="cores" :loading="cpuLoading" :error="cpuError" :range-label="rangeLabel" />
      <MetricChart title="内存使用量" :samples="memorySamples" unit="bytes" :loading="memoryLoading" :error="memoryError" :range-label="rangeLabel" />
    </div>
  </section>
</template>

<style scoped>
.heading-actions{display:flex;align-items:center;gap:15px}
.heading-actions .text-link{margin:0}
.tracking-link{white-space:nowrap}
.replica-panel,.pods-panel{margin-bottom:14px}
.current-heading{display:flex;justify-content:space-between;align-items:flex-start;gap:16px;margin-bottom:16px}
.current-heading h2,.history-panel h2,.pods-panel h2{font-size:13px;margin:5px 0 0;font-weight:600}
.sample-time,.panel-caption{font:8px var(--mono);color:#9aa49d;margin-top:8px}
.replica-counts{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));border-top:1px solid #edf0ed;border-bottom:1px solid #edf0ed}
.replica-counts>div{display:grid;gap:7px;padding:13px 10px;border-left:1px solid #edf0ed}
.replica-counts>div:first-child{border-left:0;padding-left:0}
.replica-counts small{font-size:9px;color:#929e96}
.replica-counts strong{font:17px var(--mono);color:#40554a}
.usage-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px;margin-top:13px}
.usage-grid :deep(.monitor-metric){min-height:100px}
.pod-name-cell{display:flex;align-items:center;gap:8px;min-width:0}
.pod-name-cell b{font-size:9px;font-weight:500;overflow-wrap:anywhere}
.pod-glyph{width:24px;height:24px;border-radius:6px;background:#f5f1e7;color:#9a8450;display:grid;place-items:center;flex-shrink:0}
.phase-label{font-size:9px;color:#66806f;background:#f1f5f1;padding:4px 7px;border-radius:4px}
.history-panel{padding-bottom:18px}
.history-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:13px;margin-top:13px}
.history-grid :deep(.monitor-chart-panel){min-width:0}
@media(max-width:720px){.history-grid,.usage-grid{grid-template-columns:1fr}.replica-counts{grid-template-columns:repeat(2,minmax(0,1fr))}.replica-counts>div:nth-child(3){border-left:0;padding-left:0}.replica-counts>div:nth-child(n+3){border-top:1px solid #edf0ed}.current-heading{flex-direction:column}}
@media(max-width:500px){.heading-actions{gap:8px;flex-direction:column;align-items:flex-end}.replica-counts strong{font-size:14px}}
</style>
