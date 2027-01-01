<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh, Search } from '@element-plus/icons-vue'
import { fetchComponents, fetchComponentInstances, fetchMetricCodes, queryComponentMetrics } from '../../api/f1'
import { errorMessage } from '../../api/http'
import type { ComponentInstance, ComponentSummaryItem, MetricCode, MetricQueryResult, MetricSeries } from '../../types/observability'
import { labelSummary, statusTagType } from '../../utils/observability'
import MetricChart from '../monitoring/MetricChart.vue'

const components = ref<ComponentSummaryItem[]>([])
const compLoading = ref(false)
const compError = ref('')
const selectedType = ref('kube-apiserver')

const instances = ref<ComponentInstance[]>([])
const instLoading = ref(false)
const instError = ref('')

const codes = ref<MetricCode[]>([])
const codesLoading = ref(false)
const selectedCode = ref('')
const range = ref('instant')
const instanceFilter = ref('')

const metricResult = ref<MetricQueryResult | null>(null)
const metricLoading = ref(false)
const metricError = ref('')

const healthLabel: Record<string, string> = { healthy: '健康', degraded: '降级', down: '异常', unknown: '未知' }
const healthType = (value?: string) => value === 'healthy' ? 'success' : value === 'degraded' ? 'warning' : value === 'down' ? 'danger' : 'info'
const upTagType = (value?: boolean | null) => value === true ? 'success' : value === false ? 'danger' : 'info'
const upLabel = (value?: boolean | null) => value === true ? '正常' : value === false ? '不可达' : '未知'

const selectedComponent = computed(() => components.value.find((item) => item.component_type === selectedType.value))
const instanceOptions = computed(() => Array.from(new Set(instances.value.map((item) => item.instance).filter((v): v is string => Boolean(v)))))
const mappedSeries = computed(() =>
  (metricResult.value?.series || []).map((s: MetricSeries) => ({
    name: s.name || labelSummary(s.labels) || 'series',
    labels: s.labels,
    samples: s.samples,
  })),
)
const rangeLabel = computed(() => range.value === 'instant' ? 'INSTANT / PROMETHEUS' : `${range.value.toUpperCase()} / PROMETHEUS`)
const showLoopbackHint = computed(() => {
  const count = Number(selectedComponent.value?.loopback_count || 0)
  return count > 0 || instances.value.some((item) => item.loopback_bound)
})

async function loadComponents() {
  compLoading.value = true
  compError.value = ''
  try {
    const res = await fetchComponents()
    components.value = res.items || []
    if (!components.value.some((item) => item.component_type === selectedType.value)) {
      selectedType.value = components.value[0]?.component_type || 'kube-apiserver'
    }
  } catch (reason) {
    compError.value = errorMessage(reason)
  } finally {
    compLoading.value = false
  }
}

async function loadInstances() {
  if (!selectedType.value) return
  instLoading.value = true
  instError.value = ''
  try {
    instances.value = await fetchComponentInstances(selectedType.value)
  } catch (reason) {
    instances.value = []
    instError.value = errorMessage(reason)
  } finally {
    instLoading.value = false
  }
}

async function loadCodes() {
  if (!selectedType.value) return
  codesLoading.value = true
  try {
    const res = await fetchMetricCodes({ component_type: selectedType.value })
    codes.value = res.items || []
    if (!codes.value.some((item) => item.code === selectedCode.value)) {
      selectedCode.value = codes.value[0]?.code || ''
    }
  } catch (reason) {
    codes.value = []
    ElMessage.error(`加载指标码失败：${errorMessage(reason)}`)
  } finally {
    codesLoading.value = false
  }
}

async function runQuery() {
  if (!selectedType.value || !selectedCode.value) {
    metricResult.value = null
    return
  }
  metricLoading.value = true
  metricError.value = ''
  try {
    metricResult.value = await queryComponentMetrics({
      component_type: selectedType.value,
      metric_code: selectedCode.value,
      instance: instanceFilter.value || undefined,
      range: range.value,
      ...(range.value === 'instant' ? { instant: true } : {}),
    })
  } catch (reason) {
    metricResult.value = null
    metricError.value = errorMessage(reason)
  } finally {
    metricLoading.value = false
  }
}

watch(selectedType, async () => {
  instanceFilter.value = ''
  metricResult.value = null
  await Promise.all([loadInstances(), loadCodes()])
  await runQuery()
})

onMounted(loadComponents)
</script>

<template>
  <div v-loading="compLoading">
    <el-alert v-if="compError" :title="compError" type="error" :closable="false" show-icon class="table-alert" />
    <div class="comp-grid">
      <div
        v-for="item in components"
        :key="item.component_type"
        class="comp-card"
        :class="{ active: item.component_type === selectedType }"
        @click="selectedType = item.component_type"
      >
        <div class="comp-card-head">
          <b>{{ item.name || item.component_type }}</b>
          <el-tag size="small" :type="healthType(item.health_status)">{{ healthLabel[item.health_status] || item.health_status }}</el-tag>
        </div>
        <div class="comp-card-stats">
          <span>就绪实例 <b>{{ item.ready_count }}/{{ item.instance_count }}</b></span>
          <span>抓取 UP <b>{{ item.target_up_count }}/{{ item.target_total_count }}</b></span>
        </div>
        <div v-if="item.loopback_count" class="comp-card-note">本机回环绑定 {{ item.loopback_count }} 个（集群外不可直接抓取）</div>
        <div v-else-if="item.description" class="comp-card-note">{{ item.description }}</div>
      </div>
    </div>
    <div v-if="!components.length && !compLoading && !compError" class="obs-muted" style="padding:12px 0">暂无控制面组件数据</div>

    <div class="obs-subhead">
      <h3>组件实例 <span class="obs-muted">（{{ selectedComponent?.name || selectedType }}）</span></h3>
      <el-button size="small" :loading="instLoading" @click="loadInstances(); loadComponents()">
        <el-icon><Refresh /></el-icon>刷新实例
      </el-button>
    </div>
    <el-alert v-if="instError" :title="instError" type="error" :closable="false" show-icon class="table-alert" />
    <el-table v-loading="instLoading" :data="instances" class="data-table" size="small">
      <el-table-column prop="instance" label="实例地址" min-width="145">
        <template #default="{ row }"><span class="obs-code-cell">{{ row.instance || row.endpoint || '—' }}</span></template>
      </el-table-column>
      <el-table-column label="Pod" min-width="210">
        <template #default="{ row }">
          <div class="obs-cell-stack">
            <span>{{ row.pod_name }}</span>
            <small><span class="namespace-tag">{{ row.namespace }}</span></small>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="endpoint" label="Endpoint" min-width="160" show-overflow-tooltip>
        <template #default="{ row }"><span class="obs-mono">{{ row.endpoint || '—' }}</span></template>
      </el-table-column>
      <el-table-column prop="node_name" label="节点" min-width="130" show-overflow-tooltip />
      <el-table-column label="就绪" width="80">
        <template #default="{ row }"><el-tag size="small" :type="row.ready ? 'success' : 'warning'">{{ row.ready ? '就绪' : '未就绪' }}</el-tag></template>
      </el-table-column>
      <el-table-column label="Prom UP" width="95">
        <template #default="{ row }"><el-tag size="small" :type="upTagType(row.up)">{{ upLabel(row.up) }}</el-tag></template>
      </el-table-column>
      <el-table-column label="回环绑定" width="90">
        <template #default="{ row }"><el-tag size="small" :type="row.loopback_bound ? 'warning' : 'info'">{{ row.loopback_bound ? '是' : '否' }}</el-tag></template>
      </el-table-column>
      <el-table-column label="说明" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">{{ row.notes || (row.loopback_bound ? '监听 127.0.0.1，仅节点本地可达' : row.service_name ? `关联 Service：${row.service_name}` : '—') }}</template>
      </el-table-column>
    </el-table>

    <div class="obs-subhead">
      <h3>指标浏览器</h3>
      <span class="obs-muted">指标通过已发布映射生成 PromQL 查询 Prometheus</span>
    </div>
    <div class="obs-filter">
      <el-select v-model="selectedCode" filterable class="wide" placeholder="选择指标码" :loading="codesLoading" @change="runQuery">
        <el-option v-for="item in codes" :key="item.code" :label="`${item.code} · ${item.name}`" :value="item.code" />
      </el-select>
      <el-select v-model="range" style="width:130px" @change="runQuery">
        <el-option label="实时 (instant)" value="instant" />
        <el-option label="最近 1 小时" value="1h" />
        <el-option label="最近 6 小时" value="6h" />
        <el-option label="最近 24 小时" value="24h" />
      </el-select>
      <el-select v-model="instanceFilter" filterable allow-create clearable placeholder="全部实例（可指定）" class="wide" @change="runQuery">
        <el-option v-for="item in instanceOptions" :key="item" :label="item" :value="item" />
      </el-select>
      <el-button type="primary" :loading="metricLoading" :disabled="!selectedCode" @click="runQuery">
        <el-icon><Search /></el-icon>查询指标
      </el-button>
      <el-tag v-if="metricResult?.unit" size="small" type="info">单位：{{ metricResult.unit }}</el-tag>
    </div>
    <el-alert
      v-if="!metricLoading && !metricError && selectedCode && !mappedSeries.length"
      type="info"
      :closable="false"
      show-icon
      title="当前条件下未查询到指标序列"
      description="请确认已在「采集模板」发布并绑定该组件模板、Prometheus 抓取目标为 UP。若组件监听 127.0.0.1 回环地址（如 kind 默认的 scheduler / controller-manager / etcd），Prometheus 无法跨 Pod 网络抓取；也可尝试切换「实时」或选择其他实例/指标。"
      style="margin-bottom:12px"
    />
    <MetricChart
      :title="metricResult?.title || selectedCode || '指标趋势'"
      :series="mappedSeries"
      :unit="metricResult?.unit || 'count'"
      :loading="metricLoading"
      :error="metricError"
      :range-label="rangeLabel"
    />
  </div>
</template>

<style scoped>
.comp-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(190px, 1fr));
  gap: 12px;
  margin-bottom: 8px;
}
.comp-card {
  background: #fff;
  border: 1px solid #e9ede8;
  border-radius: 9px;
  padding: 14px 15px;
  cursor: pointer;
  transition: border-color 0.15s, box-shadow 0.15s;
}
.comp-card:hover {
  border-color: #9ec9b1;
}
.comp-card.active {
  border-color: #27815f;
  box-shadow: 0 0 0 1px #27815f inset;
  background: #fbfefc;
}
.comp-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.comp-card-head b {
  font-size: 12px;
  color: #26372d;
}
.comp-card-stats {
  display: flex;
  gap: 14px;
  margin-top: 12px;
  font-size: 11px;
  color: #7a877f;
}
.comp-card-stats b {
  color: #233129;
  font-family: var(--mono);
}
.comp-card-note {
  margin-top: 9px;
  font-size: 10px;
  color: #96a29a;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
