<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { fetchPrometheusStatus } from '../../api/f1'
import { errorMessage } from '../../api/http'
import type { PrometheusStatus } from '../../types/observability'
import ComponentOverviewPanel from '../../components/f1/ComponentOverviewPanel.vue'
import MetricCodesPanel from '../../components/f1/MetricCodesPanel.vue'
import MappingsPanel from '../../components/f1/MappingsPanel.vue'
import TemplatesPanel from '../../components/f1/TemplatesPanel.vue'
import BindingsPanel from '../../components/f1/BindingsPanel.vue'

const activeTab = ref('overview')
const promStatus = ref<PrometheusStatus | null>(null)
const promLoading = ref(false)
const promError = ref('')
const bindingsPanelRef = ref<InstanceType<typeof BindingsPanel> | null>(null)

async function loadPromStatus() {
  promLoading.value = true
  promError.value = ''
  try {
    promStatus.value = await fetchPrometheusStatus()
  } catch (reason) {
    promError.value = errorMessage(reason)
  } finally {
    promLoading.value = false
  }
}

function openBindings() {
  activeTab.value = 'bindings'
  nextTick(() => bindingsPanelRef.value?.reload())
}

onMounted(loadPromStatus)
</script>

<template>
  <div class="page-heading">
    <div>
      <div class="eyebrow">CONTROL PLANE / OBSERVABILITY</div>
      <h1>控制面监控 <span class="heading-period">F1</span></h1>
      <p class="page-subtitle">控制面组件健康与实例发现、标准指标码治理、采集模板版本与下发对账。</p>
    </div>
    <el-button class="refresh-button" :loading="promLoading" @click="loadPromStatus"><el-icon><Refresh /></el-icon>刷新状态</el-button>
  </div>

  <div class="obs-status-strip">
    <span>Prometheus：<el-tag size="small" :type="promStatus?.reachable ? 'success' : promError ? 'danger' : 'info'">{{ promStatus?.reachable ? '已连接' : promError ? '异常' : '检测中' }}</el-tag></span>
    <span>全部抓取目标：<b>{{ promStatus ? `${promStatus.targets_up ?? 0}/${promStatus.targets_total ?? 0}` : '—' }}</b></span>
    <span>控制面目标 UP：<b>{{ promStatus ? `${promStatus.component_targets_up ?? 0}/${promStatus.component_targets_total ?? 0}` : '—' }}</b></span>
    <span v-if="promStatus?.targets_down" class="obs-muted">Down：{{ promStatus.targets_down }}</span>
    <span v-if="promError" style="color:#c45656">{{ promError }}</span>
  </div>

  <section class="obs-tabs">
    <el-tabs v-model="activeTab">
      <el-tab-pane label="组件概览与指标" name="overview"><ComponentOverviewPanel /></el-tab-pane>
      <el-tab-pane label="标准指标码" name="codes" lazy><MetricCodesPanel /></el-tab-pane>
      <el-tab-pane label="指标映射" name="mappings" lazy><MappingsPanel /></el-tab-pane>
      <el-tab-pane label="采集模板" name="templates" lazy><TemplatesPanel @go-bindings="openBindings" /></el-tab-pane>
      <el-tab-pane label="下发绑定与对账" name="bindings" lazy><BindingsPanel ref="bindingsPanelRef" /></el-tab-pane>
    </el-tabs>
  </section>
</template>
