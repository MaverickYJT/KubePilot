<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { fetchNodes } from '../../api/kubernetes'
import { fetchNodeMonitoring } from '../../api/monitoring'
import StatusPill from '../../components/StatusPill.vue'
import type { NodeRecord } from '../../types/api'
import type { MetricValue, NodeMonitoring } from '../../types/monitoring'

interface NodeMetricsState {
  monitoring: NodeMonitoring | null
  loading: boolean
  error: string
}

const nodes = ref<NodeRecord[]>([])
const loading = ref(false)
const error = ref('')
const search = ref('')
const metrics = ref<Record<string, NodeMetricsState>>({})
let requestId = 0
let disposed = false

const filteredNodes = computed(() => {
  const query = search.value.trim().toLowerCase()
  if (!query) return nodes.value
  return nodes.value.filter((node) => node.name.toLowerCase().includes(query))
})

const errorMessage = (reason: unknown) => reason instanceof Error ? reason.message : String(reason)
const formatMetric = (metric?: MetricValue | null) => {
  const value = metric?.value
  if (!metric || value === null || value === undefined || !Number.isFinite(value)) return '—'
  if (metric.unit === 'cores') return `${Number(value.toFixed(3))} cores`
  if (metric.unit === 'bytes') {
    if (value >= 1024 ** 3) return `${(value / 1024 ** 3).toFixed(2)} GiB`
    if (value >= 1024 ** 2) return `${(value / 1024 ** 2).toFixed(1)} MiB`
    if (value >= 1024) return `${(value / 1024).toFixed(1)} KiB`
    return `${Number(value.toFixed(0))} B`
  }
  return String(value)
}

async function loadNodes() {
  const currentRequest = ++requestId
  loading.value = true
  error.value = ''
  nodes.value = []
  metrics.value = {}
  try {
    const result = await fetchNodes()
    if (disposed || currentRequest !== requestId) return
    nodes.value = result
    const nextMetrics: Record<string, NodeMetricsState> = {}
    result.forEach((node) => {
      nextMetrics[node.name] = { monitoring: null, loading: true, error: '' }
    })
    metrics.value = nextMetrics
    loading.value = false
    for (let index = 0; index < result.length && currentRequest === requestId && !disposed; index += 4) {
      const batch = result.slice(index, index + 4)
      await Promise.all(batch.map(async (node) => {
        try {
          const monitoring = await fetchNodeMonitoring(node.name)
          if (!disposed && currentRequest === requestId) metrics.value[node.name] = { monitoring, loading: false, error: '' }
        } catch (reason) {
          if (!disposed && currentRequest === requestId) metrics.value[node.name] = { monitoring: null, loading: false, error: errorMessage(reason) }
        }
      }))
    }
  } catch (reason) {
    if (!disposed && currentRequest === requestId) error.value = errorMessage(reason)
  } finally {
    if (!disposed && currentRequest === requestId) loading.value = false
  }
}

onMounted(loadNodes)
onBeforeUnmount(() => {
  disposed = true
  requestId += 1
})
</script>

<template>
  <div class="page-heading">
    <div>
      <div class="eyebrow">INFRASTRUCTURE / NODE MONITORING</div>
      <h1>节点监控 <span class="heading-period">{{ nodes.length }} 台</span></h1>
      <p class="page-subtitle">查看节点就绪状态，以及 CPU 与内存容量、可分配量和当前使用量。</p>
    </div>
    <el-button class="refresh-button" :loading="loading" @click="loadNodes"><el-icon><Refresh /></el-icon>刷新节点</el-button>
  </div>

  <section class="panel table-panel">
    <div class="filter-bar">
      <div class="filter-title">
        <div class="eyebrow">KUBERNETES / COMPUTE</div>
        <h2>节点资源</h2>
      </div>
      <div class="filters">
        <el-input v-model="search" clearable placeholder="搜索节点名称" class="filter-select" />
      </div>
    </div>
    <el-alert v-if="error" :title="`节点数据不可用：${error}`" type="error" :closable="false" show-icon class="table-alert" />
    <el-table v-loading="loading" :data="filteredNodes" row-key="name" empty-text="暂无符合条件的节点" class="data-table">
      <el-table-column label="节点名称" min-width="190">
        <template #default="{ row }">
          <RouterLink class="text-link" :to="`/monitoring/nodes/${encodeURIComponent(row.name)}`">{{ row.name }}</RouterLink>
          <div class="muted-cell">{{ row.kubelet_version || '版本未知' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="125">
        <template #default="{ row }"><StatusPill :value="row.status" /></template>
      </el-table-column>
      <el-table-column label="CPU 容量" min-width="135">
        <template #default="{ row }"><span v-if="metrics[row.name]?.loading" class="muted-cell">加载中…</span><span v-else>{{ formatMetric(metrics[row.name]?.monitoring?.cpu_capacity) }}</span></template>
      </el-table-column>
      <el-table-column label="CPU 可分配" min-width="135">
        <template #default="{ row }"><span v-if="metrics[row.name]?.loading" class="muted-cell">加载中…</span><span v-else>{{ formatMetric(metrics[row.name]?.monitoring?.cpu_allocatable) }}</span></template>
      </el-table-column>
      <el-table-column label="CPU 使用量" min-width="135">
        <template #default="{ row }"><span v-if="metrics[row.name]?.loading" class="muted-cell">加载中…</span><span v-else>{{ formatMetric(metrics[row.name]?.monitoring?.cpu_usage) }}</span></template>
      </el-table-column>
      <el-table-column label="内存容量" min-width="135">
        <template #default="{ row }"><span v-if="metrics[row.name]?.loading" class="muted-cell">加载中…</span><span v-else>{{ formatMetric(metrics[row.name]?.monitoring?.memory_capacity) }}</span></template>
      </el-table-column>
      <el-table-column label="内存可分配" min-width="145">
        <template #default="{ row }"><span v-if="metrics[row.name]?.loading" class="muted-cell">加载中…</span><span v-else>{{ formatMetric(metrics[row.name]?.monitoring?.memory_allocatable) }}</span></template>
      </el-table-column>
      <el-table-column label="内存使用量" min-width="145">
        <template #default="{ row }"><span v-if="metrics[row.name]?.loading" class="muted-cell">加载中…</span><span v-else>{{ formatMetric(metrics[row.name]?.monitoring?.memory_usage) }}</span></template>
      </el-table-column>
      <el-table-column label="监控状态" min-width="190">
        <template #default="{ row }">
          <span v-if="metrics[row.name]?.loading" class="muted-cell">获取当前监控数据…</span>
          <span v-else-if="metrics[row.name]?.error" class="inline-error">{{ metrics[row.name]?.error }}</span>
          <span v-else-if="!metrics[row.name]?.monitoring" class="muted-cell">当前无监控数据</span>
          <span v-else class="muted-cell">{{ metrics[row.name]?.monitoring?.cpu_usage.sample_time ? new Date(metrics[row.name]!.monitoring!.cpu_usage.sample_time!).toLocaleTimeString('zh-CN') : '采样时间未知' }}</span>
        </template>
      </el-table-column>
    </el-table>
    <div class="table-footer"><span>当前使用量来自节点监控 API</span><span>显示 {{ filteredNodes.length }} / {{ nodes.length }} 个节点</span></div>
  </section>
</template>
