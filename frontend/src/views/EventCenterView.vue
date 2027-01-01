<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import EventsPanel from '../components/f3/EventsPanel.vue'
import AlertsPanel from '../components/f3/AlertsPanel.vue'

const route = useRoute()
const router = useRouter()
const activeTab = computed(() => route.path === '/alerts' ? 'alerts' : 'events')
const visitedEvents = ref(activeTab.value === 'events')
const visitedAlerts = ref(activeTab.value === 'alerts')

watch(activeTab, (value) => {
  if (value === 'events') visitedEvents.value = true
  else visitedAlerts.value = true
})

function switchTab(name: string | number) {
  const target = name === 'alerts' ? '/alerts' : '/events'
  if (route.path !== target) router.push(target)
}

function openAlerts(query: Record<string, any>) {
  router.push({ path: '/alerts', query })
}
</script>

<template>
  <div class="page-heading">
    <div>
      <div class="eyebrow">EVENTS & ALERTS / OPERATIONS</div>
      <h1>{{ activeTab === 'alerts' ? '告警管理' : '事件中心' }} <span class="heading-period">F3</span></h1>
      <p class="page-subtitle">Kubernetes 事件实时汇聚、多维检索与受控导出、分类保留策略与告警规则闭环。</p>
    </div>
  </div>

  <section class="obs-tabs">
    <el-tabs :model-value="activeTab" @update:model-value="switchTab">
      <el-tab-pane label="集群事件" name="events">
        <EventsPanel v-if="visitedEvents" v-show="activeTab === 'events'" :active="activeTab === 'events'" :route-query="route.query" @open-alerts="openAlerts" />
      </el-tab-pane>
      <el-tab-pane label="告警管理" name="alerts">
        <AlertsPanel v-if="visitedAlerts" v-show="activeTab === 'alerts'" :active="activeTab === 'alerts'" :route-query="activeTab === 'alerts' ? route.query : {}" />
      </el-tab-pane>
    </el-tabs>
  </section>
</template>
