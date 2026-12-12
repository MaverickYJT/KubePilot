<script setup lang="ts">
import { onMounted } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { useClusterStore } from '../stores/cluster'
import StatusPill from '../components/StatusPill.vue'
import { cpuMillicores, formatCpu, formatMemory, memoryMiB, nodeMetric } from '../utils/resources'

const store = useClusterStore()
const resourcePercent = (value: string | number | undefined, capacity: string | number | undefined, resource: 'cpu' | 'memory' | 'pods') => {
  const amount = resource === 'cpu' ? cpuMillicores(value) : resource === 'memory' ? memoryMiB(value) : Number(value)
  const total = resource === 'cpu' ? cpuMillicores(capacity) : resource === 'memory' ? memoryMiB(capacity) : Number(capacity)
  return total > 0 ? Math.min(100, amount / total * 100) : 0
}
onMounted(() => store.loadNodes())
</script>

<template>
  <div class="page-heading"><div><div class="eyebrow">INFRASTRUCTURE / NODES</div><h1>节点 <span class="heading-period">{{ store.nodes.length }} 台</span></h1><p class="page-subtitle">查看节点健康状态、运行版本与可分配资源。</p></div><el-button class="refresh-button" :loading="store.loading.nodes" @click="store.loadNodes()"><el-icon><Refresh /></el-icon>刷新节点</el-button></div>
  <section class="panel table-panel"><div class="panel-header"><div><div class="eyebrow">KUBERNETES / COMPUTE</div><h2>集群节点</h2></div><span class="panel-caption">{{ store.nodes.length }} NODES</span></div><el-alert v-if="store.errors.nodes" :title="`节点数据不可用：${store.errors.nodes}`" type="error" :closable="false" show-icon class="table-alert" /><el-table v-loading="store.loading.nodes" :data="store.nodes" row-key="name" empty-text="暂无节点数据" class="data-table"><el-table-column label="节点名称" min-width="185"><template #default="{ row }"><div class="node-name-cell"><span class="node-glyph">▦</span><div><b>{{ row.name }}</b><small>{{ row.kubelet_version || '版本未知' }}</small></div></div></template></el-table-column><el-table-column label="状态" width="125"><template #default="{ row }"><StatusPill :value="row.status" /></template></el-table-column><el-table-column label="角色" min-width="145"><template #default="{ row }"><div class="tag-stack"><span v-for="role in row.roles?.length ? row.roles : ['worker']" :key="role" class="soft-tag">{{ role }}</span></div></template></el-table-column><el-table-column label="Labels" min-width="250"><template #default="{ row }"><div v-if="Object.keys(row.labels || {}).length" class="tag-stack"><span v-for="(value, key) in row.labels" :key="key" class="soft-tag">{{ key }}={{ value }}</span></div><span v-else>—</span></template></el-table-column><el-table-column label="CPU 容量 / 可分配" min-width="180"><template #default="{ row }"><div class="resource-value"><b>{{ formatCpu(nodeMetric(row, 'cpu', 'allocatable')) }}</b><span> / {{ formatCpu(nodeMetric(row, 'cpu', 'capacity')) }}</span></div><div class="resource-progress"><i :style="{ width: `${resourcePercent(nodeMetric(row, 'cpu', 'allocatable'), nodeMetric(row, 'cpu', 'capacity'), 'cpu')}%` }" /></div></template></el-table-column><el-table-column label="内存容量 / 可分配" min-width="190"><template #default="{ row }"><div class="resource-value"><b>{{ formatMemory(nodeMetric(row, 'memory', 'allocatable')) }}</b><span> / {{ formatMemory(nodeMetric(row, 'memory', 'capacity')) }}</span></div><div class="resource-progress memory-progress"><i :style="{ width: `${resourcePercent(nodeMetric(row, 'memory', 'allocatable'), nodeMetric(row, 'memory', 'capacity'), 'memory')}%` }" /></div></template></el-table-column><el-table-column label="Pod 配额" width="135"><template #default="{ row }"><div class="resource-value"><b>{{ nodeMetric(row, 'pods', 'allocatable') ?? '—' }}</b><span> / {{ nodeMetric(row, 'pods', 'capacity') ?? '—' }}</span></div></template></el-table-column></el-table><div class="table-footer"><span>数据来源：Kubernetes Nodes API</span><span>共 {{ store.nodes.length }} 个节点</span></div></section>
</template>
