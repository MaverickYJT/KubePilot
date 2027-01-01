<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { useClusterStore } from '../stores/cluster'
import StatusPill from '../components/StatusPill.vue'

const store = useClusterStore()
const namespace = ref('')
const phase = ref('')
const runFilter = () => store.loadPods({ namespace: namespace.value || undefined, phase: phase.value || undefined })
onMounted(runFilter)
watch([namespace, phase], runFilter)
const createdAt = (value?: string | null) => value ? new Date(value).toLocaleString('zh-CN', { dateStyle: 'medium', timeStyle: 'short' }) : '—'
const containerSummary = (pod: { containers?: { name: string; image?: string; state?: string; restart_count?: number; ready?: boolean }[] }) => {
  const containers = pod.containers ?? []
  if (!containers.length) return '—'
  return `${containers.filter((container) => container.ready).length}/${containers.length} 就绪 · ${containers.reduce((sum, container) => sum + (container.restart_count ?? 0), 0)} 次重启`
}
</script>

<template>
  <div class="page-heading"><div><div class="eyebrow">WORKLOADS / PODS</div><h1>工作负载 <span class="heading-period">Pods</span></h1><p class="page-subtitle">跨命名空间检索 Pod，追踪运行阶段与调度位置。</p></div><el-button class="refresh-button" :loading="store.loading.pods" @click="runFilter"><el-icon><Refresh /></el-icon>刷新数据</el-button></div>
  <section class="panel table-panel"><div class="filter-bar"><div class="filter-title"><div class="eyebrow">LIVE KUBERNETES RESOURCES</div><h2>Pod 列表</h2></div><div class="filters"><el-select v-model="namespace" clearable filterable allow-create default-first-option placeholder="所有命名空间" class="filter-select" /><el-select v-model="phase" clearable placeholder="所有状态" class="filter-select"><el-option label="Running" value="Running" /><el-option label="Pending" value="Pending" /><el-option label="Succeeded" value="Succeeded" /><el-option label="Failed" value="Failed" /><el-option label="Unknown" value="Unknown" /></el-select></div></div><el-alert v-if="store.errors.pods" :title="`Pod 数据不可用：${store.errors.pods}`" type="error" :closable="false" show-icon class="table-alert" /><el-table v-loading="store.loading.pods" :data="store.pods" row-key="name" empty-text="暂无符合条件的 Pod" class="data-table"><el-table-column label="Pod 名称" min-width="230"><template #default="{ row }"><div class="pod-name-cell"><span class="pod-glyph">⠿</span><div><b>{{ row.name }}</b><small>{{ row.pod_ip || 'IP 未分配' }}</small></div></div></template></el-table-column><el-table-column prop="namespace" label="命名空间" min-width="145"><template #default="{ row }"><span class="namespace-tag">{{ row.namespace }}</span></template></el-table-column><el-table-column label="阶段" width="130"><template #default="{ row }"><StatusPill :value="row.phase" /></template></el-table-column><el-table-column label="所在节点" min-width="170"><template #default="{ row }"><span class="muted-cell">{{ row.node_name || '未调度' }}</span></template></el-table-column><el-table-column label="容器镜像" min-width="250"><template #default="{ row }"><div v-if="row.containers?.length" class="container-image-list"><div v-for="container in row.containers" :key="container.name"><b>{{ container.name }}</b><code>{{ container.image || '镜像未知' }}</code></div></div><span v-else class="muted-cell">—</span></template></el-table-column><el-table-column label="就绪 / 重启数" min-width="145"><template #default="{ row }"><span class="muted-cell">{{ containerSummary(row) }}</span></template></el-table-column><el-table-column label="创建时间" min-width="175"><template #default="{ row }"><span class="muted-cell">{{ createdAt(row.created_at) }}</span></template></el-table-column><el-table-column label="操作" width="135" fixed="right"><template #default="{ row }"><RouterLink class="link-action" :to="{ path: '/events', query: { namespace: row.namespace, pod_name: row.name } }">事件</RouterLink><span class="link-sep">·</span><RouterLink class="link-action" :to="{ path: '/service-discovery', query: { namespace: row.namespace, pod_name: row.name } }">画像</RouterLink></template></el-table-column></el-table><div class="table-footer"><span>数据来源：Kubernetes Pods API</span><span>{{ store.pods.length }} 个 Pod <i class="live-dot" /></span></div></section>
</template>
