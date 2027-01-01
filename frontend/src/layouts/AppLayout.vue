<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import { useClusterStore } from '../stores/cluster'
import StatusPill from '../components/StatusPill.vue'

const route = useRoute()
const store = useClusterStore()
const title = computed(() => String(route.meta.title ?? '总览'))
const dependencyStatus = (name: 'database' | 'redis') => store.readiness?.dependencies?.[name]?.status
onMounted(() => store.loadOverview())
</script>

<template>
  <div class="console-shell">
    <aside class="sidebar">
      <RouterLink class="brand" to="/">
        <span class="brand-mark"><span /><span /><span /></span>
        <span class="brand-word">kube<span>pilot</span></span>
      </RouterLink>
      <div class="sidebar-caption">WORKSPACE</div>
      <div class="workspace-switch"><span class="workspace-icon">K</span><span><b>集群控制台</b><small>默认工作空间</small></span><span class="switch-chevron">⌄</span></div>
      <div class="sidebar-caption nav-caption">资源管理</div>
      <nav class="main-nav">
        <RouterLink to="/" class="nav-link"><span class="nav-icon">◫</span><span>集群总览</span><span v-if="$route.name === 'overview'" class="nav-current" /></RouterLink>
        <RouterLink to="/nodes" class="nav-link"><span class="nav-icon">▦</span><span>节点</span><span class="nav-count">{{ store.nodes.length || '—' }}</span></RouterLink>
        <RouterLink to="/pods" class="nav-link"><span class="nav-icon">⠿</span><span>Pods</span></RouterLink>
        <RouterLink to="/deployments" class="nav-link"><span class="nav-icon">▤</span><span>部署管理</span></RouterLink>
        <RouterLink to="/monitoring" class="nav-link nav-exact"><span class="nav-icon">⌁</span><span>监控概览</span></RouterLink>
        <RouterLink to="/monitoring/nodes" class="nav-link"><span class="nav-icon">◌</span><span>节点监控</span></RouterLink>
        <RouterLink to="/monitoring/pods" class="nav-link"><span class="nav-icon">⌘</span><span>Pod 监控</span></RouterLink>
        <RouterLink to="/monitoring/deployments" class="nav-link"><span class="nav-icon">▥</span><span>Deployment 监控</span></RouterLink>
        <RouterLink to="/monitoring/components" class="nav-link"><span class="nav-icon">⌬</span><span>控制面监控</span></RouterLink>
        <RouterLink to="/service-discovery" class="nav-link"><span class="nav-icon">◎</span><span>服务发现</span></RouterLink>
        <RouterLink to="/events" class="nav-link"><span class="nav-icon">≋</span><span>集群事件</span></RouterLink>
        <RouterLink to="/alerts" class="nav-link"><span class="nav-icon">△</span><span>告警管理</span></RouterLink>
        <RouterLink to="/audits" class="nav-link"><span class="nav-icon">↳</span><span>操作审计</span></RouterLink>
      </nav>
      <div class="sidebar-bottom">
        <div class="sidebar-health"><div class="health-heading"><span>平台服务</span><span class="live-dot" /></div><div class="health-row"><span>数据库</span><StatusPill :value="dependencyStatus('database')" /></div><div class="health-row"><span>Redis</span><StatusPill :value="dependencyStatus('redis')" /></div></div>
        <div class="account-row"><div class="avatar">K</div><div><b>KubePilot</b><small>集群运维员</small></div><span class="account-more">···</span></div>
      </div>
    </aside>
    <main class="main-area">
      <header class="topbar"><div class="breadcrumb"><span>工作空间</span><b>/</b><strong>{{ title }}</strong></div><div class="topbar-right"><span class="environment-tag"><i /> Kubernetes</span><span class="topbar-divider" /><span class="topbar-date">集群运行状态</span><StatusPill :value="store.cluster?.connected" :label="store.cluster?.connected === true ? '已连接' : store.cluster?.connected === false ? '未连接' : '未知'" /></div></header>
      <section class="page-content"><RouterView /></section>
    </main>
  </div>
</template>
