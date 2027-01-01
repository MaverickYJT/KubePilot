<script setup lang="ts">
import { ref } from 'vue'
import { useRoute } from 'vue-router'
import ProfilesPanel from '../components/f2/ProfilesPanel.vue'
import DiscoveryRulesPanel from '../components/f2/DiscoveryRulesPanel.vue'
import DiscoveryTasksPanel from '../components/f2/DiscoveryTasksPanel.vue'
import CmdbPanel from '../components/f2/CmdbPanel.vue'
import StrategyPanel from '../components/f2/StrategyPanel.vue'

const route = useRoute()
const validTabs = new Set(['profiles', 'rules', 'tasks', 'cmdb', 'strategies'])
const activeTab = ref(validTabs.has(String(route.query.tab)) ? String(route.query.tab) : 'profiles')
</script>

<template>
  <div class="page-heading">
    <div>
      <div class="eyebrow">SERVICE DISCOVERY / GOVERNANCE</div>
      <h1>服务发现 <span class="heading-period">F2</span></h1>
      <p class="page-subtitle">容器内安全发现与画像、本地 CMDB 模型、监控策略映射与 Pod 监控绑定。</p>
    </div>
  </div>

  <section class="obs-tabs">
    <el-tabs v-model="activeTab">
      <el-tab-pane label="服务画像" name="profiles">
        <ProfilesPanel :initial-namespace="String(route.query.namespace || '')" :initial-pod="String(route.query.pod_name || '')" @open-tasks="activeTab = 'tasks'" />
      </el-tab-pane>
      <el-tab-pane label="发现规则" name="rules" lazy><DiscoveryRulesPanel /></el-tab-pane>
      <el-tab-pane label="发现任务" name="tasks" lazy><DiscoveryTasksPanel /></el-tab-pane>
      <el-tab-pane label="CMDB 模型" name="cmdb" lazy><CmdbPanel /></el-tab-pane>
      <el-tab-pane label="策略模板与绑定" name="strategies" lazy><StrategyPanel /></el-tab-pane>
    </el-tabs>
  </section>
</template>
