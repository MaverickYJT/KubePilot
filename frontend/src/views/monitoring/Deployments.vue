<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { fetchDeployments } from '../../api/operations'
import { fetchDeploymentMonitoring } from '../../api/monitoring'
import type { DeploymentRecord } from '../../types/api'
import type { DeploymentMonitoring } from '../../types/monitoring'
import MetricCard from '../../components/monitoring/MetricCard.vue'

type DeploymentRow = { record: DeploymentRecord; monitoring: DeploymentMonitoring | null; error: string }
const rows = ref<DeploymentRow[]>([])
const loading = ref(false)
const error = ref('')
const search = ref('')
let requestId = 0
let disposed = false

const visibleRows = computed(() => {
  const query = search.value.trim().toLocaleLowerCase()
  if (!query) return rows.value
  return rows.value.filter(({ record }) => `${deploymentName(record)} ${deploymentNamespace(record)}`.toLocaleLowerCase().includes(query))
})
const message = (reason: unknown) => reason instanceof Error ? reason.message : String(reason)
const deploymentName = (record: DeploymentRecord) => record.metadata?.name || record.name || ''
const deploymentNamespace = (record: DeploymentRecord) => record.metadata?.namespace || record.namespace || ''
const count = (record: DeploymentRecord, field: 'replicas' | 'ready_replicas' | 'available_replicas') => record[field] ?? record.status?.[field] ?? (field === 'replicas' ? record.spec?.replicas : undefined)
const rowKey = (row: DeploymentRow) => `${deploymentNamespace(row.record)}/${deploymentName(row.record)}`

async function load() {
  const currentRequest = ++requestId
  loading.value = true
  error.value = ''
  rows.value = []
  try {
    const deployments = await fetchDeployments()
    if (disposed || currentRequest !== requestId) return
    const results: DeploymentRow[] = deployments.map((record) => ({ record, monitoring: null, error: '' }))
    rows.value = results
    let cursor = 0
    const worker = async () => {
      while (cursor < results.length) {
        const index = cursor++
        const record = results[index].record
        const namespace = deploymentNamespace(record)
        const name = deploymentName(record)
        if (!namespace || !name) {
          rows.value[index].error = '缺少 metadata.namespace 或 metadata.name'
          continue
        }
        try {
          const monitoring = await fetchDeploymentMonitoring(namespace, name)
          if (!disposed && currentRequest === requestId) rows.value[index].monitoring = monitoring
        } catch (reason) {
          if (!disposed && currentRequest === requestId) rows.value[index].error = message(reason)
        }
      }
    }
    await Promise.all(Array.from({ length: Math.min(5, results.length) }, worker))
  } catch (reason) {
    if (!disposed && currentRequest === requestId) error.value = message(reason)
  } finally {
    if (!disposed && currentRequest === requestId) loading.value = false
  }
}

onMounted(load)
onBeforeUnmount(() => {
  disposed = true
  requestId += 1
})
</script>

<template>
  <div class="page-heading">
    <div><div class="eyebrow">MONITORING / DEPLOYMENTS</div><h1>Deployment 监控 <span class="heading-period">Workloads</span></h1><p class="page-subtitle">按命名空间与 Deployment 查询后端汇总用量及副本状态。</p></div>
    <el-button class="refresh-button" :loading="loading" @click="load"><el-icon><Refresh /></el-icon>刷新数据</el-button>
  </div>

  <section class="panel table-panel monitoring-table">
    <div class="filter-bar">
      <div class="filter-title"><div class="eyebrow">LIVE / KUBERNETES APPS</div><h2>部署资源</h2></div>
      <el-input v-model="search" clearable placeholder="搜索 Deployment 或命名空间" class="deployment-search" />
    </div>
    <el-alert v-if="error" :title="`Deployment 列表加载失败：${error}`" type="error" :closable="false" show-icon class="table-alert" />
    <el-table v-loading="loading" :data="visibleRows" :row-key="rowKey" empty-text="暂无符合条件的 Deployment" class="data-table">
      <el-table-column label="Deployment" min-width="190"><template #default="{ row }"><RouterLink class="deployment-link" :to="`/monitoring/deployments/${encodeURIComponent(deploymentNamespace(row.record))}/${encodeURIComponent(deploymentName(row.record))}`"><b>{{ deploymentName(row.record) || '名称缺失' }}</b><small>{{ deploymentNamespace(row.record) || '命名空间缺失' }}</small></RouterLink></template></el-table-column>
      <el-table-column label="Namespace" min-width="135"><template #default="{ row }"><span class="namespace-tag">{{ deploymentNamespace(row.record) || '—' }}</span></template></el-table-column>
      <el-table-column label="Desired" width="95"><template #default="{ row }">{{ count(row.record, 'replicas') ?? '—' }}</template></el-table-column>
      <el-table-column label="Ready" width="95"><template #default="{ row }">{{ count(row.record, 'ready_replicas') ?? '—' }}</template></el-table-column>
      <el-table-column label="Available" width="105"><template #default="{ row }">{{ count(row.record, 'available_replicas') ?? '—' }}</template></el-table-column>
      <el-table-column label="CPU Usage" min-width="155"><template #default="{ row }"><MetricCard v-if="row.monitoring" label="" :metric="row.monitoring.cpu_usage" unit="cores" /><span v-else-if="row.error" class="row-error" :title="row.error">不可用</span><span v-else class="muted-cell">加载中…</span></template></el-table-column>
      <el-table-column label="Memory Usage" min-width="165"><template #default="{ row }"><MetricCard v-if="row.monitoring" label="" :metric="row.monitoring.memory_usage" unit="bytes" /><span v-else-if="row.error" class="row-error" :title="row.error">不可用</span><span v-else class="muted-cell">加载中…</span></template></el-table-column>
    </el-table>
    <div class="table-footer"><span>用量由 Deployment Monitoring API 返回</span><span>{{ visibleRows.length }} 个 Deployment <i class="live-dot" /></span></div>
  </section>
</template>

<style scoped>
.deployment-search{width:min(310px,45vw)}
.deployment-search :deep(.el-input__wrapper){min-height:32px;box-shadow:0 0 0 1px #e7ece7 inset;border-radius:5px}
.deployment-link{display:grid;gap:4px;color:#315d46;text-decoration:none}
.deployment-link:hover{color:#1f7758}
.deployment-link b{font-size:10px;font-weight:600;overflow-wrap:anywhere}
.deployment-link small{font-size:8px;color:#9aa49d}
.row-error{font-size:9px;color:#b5574a}
.monitoring-table :deep(.monitor-metric){padding:0;background:transparent;border:0;box-shadow:none;min-height:0}
.monitoring-table :deep(.monitor-metric-label){display:none}
.monitoring-table :deep(.monitor-metric strong){font:9px var(--mono);color:#55645a}
.monitoring-table :deep(.monitor-metric small){display:none}
@media(max-width:620px){.deployment-search{width:100%}.filter-bar{align-items:flex-start;flex-direction:column}}
</style>
