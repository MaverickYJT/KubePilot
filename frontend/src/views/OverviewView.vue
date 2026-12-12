<script setup lang="ts">
import { computed } from 'vue'
import { Refresh, ArrowRight } from '@element-plus/icons-vue'
import { useClusterStore } from '../stores/cluster'
import StatusPill from '../components/StatusPill.vue'
import ResourceChart from '../components/ResourceChart.vue'
import { cpuMillicores, formatCpu, formatMemory, memoryMiB, nodeMetric } from '../utils/resources'

const store = useClusterStore()
const readyNodes = computed(() => store.nodes.filter((node) => String(node.status ?? '').toLowerCase() === 'ready').length)
const readyCount = computed(() => store.cluster?.ready_node_count ?? (store.nodes.length ? readyNodes.value : undefined))
const nodeCount = computed(() => store.cluster?.node_count ?? (store.nodes.length || undefined))
const podPhases = computed(() => ({
  running: store.pods.filter((pod) => pod.phase?.toLowerCase() === 'running').length,
  pending: store.pods.filter((pod) => pod.phase?.toLowerCase() === 'pending').length,
  failed: store.pods.filter((pod) => pod.phase?.toLowerCase() === 'failed').length,
}))
const dbStatus = computed(() => store.readiness?.dependencies?.database?.status)
const redisStatus = computed(() => store.readiness?.dependencies?.redis?.status)
const readyStatus = computed(() => store.readiness?.status)
const totalCpu = computed(() => store.nodes.reduce((sum, node) => sum + cpuMillicores(nodeMetric(node, 'cpu', 'capacity')) / 1000, 0))
const memoryTotal = computed(() => store.nodes.reduce((sum, node) => sum + memoryMiB(nodeMetric(node, 'memory', 'capacity')) / 1024, 0))
const onRefresh = () => store.loadOverview()
</script>

<template>
  <div class="page-heading"><div><div class="eyebrow">CLUSTER / OVERVIEW</div><h1>集群总览<span class="heading-period">实时监控</span></h1><p class="page-subtitle">集群运行状态、节点资源与工作负载，一屏掌握。</p></div><el-button class="refresh-button" :loading="store.loading.overview" @click="onRefresh"><el-icon><Refresh /></el-icon>刷新数据</el-button></div>
  <div v-if="store.errors.cluster || store.errors.readiness" class="notice-banner"><span class="notice-icon">!</span><div><b>部分状态暂不可用</b><span>{{ store.errors.cluster || store.errors.readiness }}</span></div><StatusPill value="unknown" label="状态未知" /></div>
  <div class="overview-grid">
    <article class="hero-card"><div class="hero-topline"><span class="hero-kicker">ACTIVE CONTEXT</span><span class="hero-mark">⌘</span></div><div class="hero-context">{{ store.cluster?.current_context || store.cluster?.context || store.cluster?.name || '上下文未知' }}</div><div class="hero-meta"><span>集群连接</span><StatusPill :value="store.cluster?.connected" :label="store.cluster?.connected === true ? '运行正常' : store.cluster?.connected === false ? '连接异常' : '未知'" /></div><div class="hero-divider" /><div class="hero-footer"><span>服务端版本</span><strong>{{ store.cluster?.server_version || store.cluster?.version || '—' }}</strong><span>API 就绪</span><StatusPill :value="readyStatus" /></div><div class="hero-orbit orbit-one" /><div class="hero-orbit orbit-two" /></article>
    <article class="metric-card"><div class="metric-label">节点状态 <span class="metric-icon icon-green">▦</span></div><div class="metric-value">{{ readyCount ?? '—' }}<small v-if="nodeCount !== undefined">/ {{ nodeCount }}</small></div><div class="metric-sub"><span class="metric-dot green" />就绪节点<span class="metric-separator">·</span>{{ readyCount === undefined || nodeCount === undefined ? '状态未知' : `${nodeCount - readyCount} 个需关注` }}</div><div class="metric-spark spark-green"><i /><i /><i /><i /><i /><i /><i /><i /><i /></div></article>
    <article class="metric-card"><div class="metric-label">工作负载 <span class="metric-icon icon-amber">⠿</span></div><div class="metric-value">{{ store.errors.pods ? '—' : store.pods.length }}<small>{{ store.errors.pods ? '' : ' pods' }}</small></div><div class="metric-sub"><span class="metric-dot green" />{{ store.errors.pods ? '数据不可用' : `${podPhases.running} 个运行中` }}<span class="metric-separator">·</span>{{ podPhases.pending }} 待调度</div><div class="metric-spark spark-amber"><i /><i /><i /><i /><i /><i /><i /><i /><i /></div></article>
  </div>
  <div class="service-strip"><div class="service-title"><span class="service-led" />平台依赖服务 <small>READY CHECK</small></div><div class="service-cell"><span>数据库</span><StatusPill :value="dbStatus" /></div><div class="service-cell"><span>Redis</span><StatusPill :value="redisStatus" /></div><div class="service-cell"><span>就绪探针</span><StatusPill :value="readyStatus" /></div><div class="service-note">服务状态仅基于后端健康检查响应</div></div>
  <div class="section-grid"><section class="panel resource-panel"><div class="panel-header"><div><div class="eyebrow">CAPACITY / ALLOCATABLE</div><h2>节点资源概览</h2></div><span class="panel-caption">CPU · MEMORY / {{ store.nodes.length }} NODES</span></div><div v-if="store.errors.nodes" class="inline-error">资源数据不可用：{{ store.errors.nodes }}</div><ResourceChart v-else :nodes="store.nodes" /><div class="chart-footnote"><span><i class="legend-square pale" />Capacity</span><span><i class="legend-square deep" />Allocatable</span><span class="chart-source">来源：节点 API</span></div></section>
    <section class="panel node-panel"><div class="panel-header"><div><div class="eyebrow">RECENT ACTIVITY</div><h2>节点状态</h2></div><RouterLink class="text-link" to="/nodes">查看全部 <el-icon><ArrowRight /></el-icon></RouterLink></div><div v-if="store.errors.nodes" class="empty-state">节点数据暂不可用<br /><small>{{ store.errors.nodes }}</small></div><div v-else-if="!store.nodes.length" class="empty-state">{{ store.loading.overview ? '正在获取节点状态…' : '暂无节点数据' }}</div><div v-else class="mini-node-list"><div v-for="node in store.nodes.slice(0, 5)" :key="node.name" class="mini-node"><span class="node-glyph">▦</span><div class="mini-node-info"><b>{{ node.name }}</b><small>{{ node.roles?.join(', ') || 'worker' }} · {{ node.kubelet_version || '版本未知' }}</small></div><div class="node-resource"><span>CPU {{ formatCpu(nodeMetric(node, 'cpu', 'allocatable')) }}</span><span>RAM {{ formatMemory(nodeMetric(node, 'memory', 'allocatable')) }}</span></div><StatusPill :value="node.status" /></div></div><div class="node-summary"><span>集群容量</span><strong>{{ totalCpu ? `${Number(totalCpu.toFixed(1))} vCPU` : '—' }}</strong><span>{{ memoryTotal ? `${Number(memoryTotal.toFixed(0))} GiB 内存` : '—' }}</span></div></section></div>
  <div class="overview-bottom"><span>KUBEPILOT <b>·</b> 集群数据直接来自 Kubernetes API</span><span>状态刷新于当前请求 <i class="live-dot" /></span></div>
</template>
