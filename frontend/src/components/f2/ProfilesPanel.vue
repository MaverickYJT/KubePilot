<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh, Search } from '@element-plus/icons-vue'
import {
  fetchProfile,
  fetchProfiles,
  fetchStrategyTemplates,
  queryPodMetrics,
  rediscoverProfile,
  scanServices,
  syncProfilesCmdb,
} from '../../api/f2'
import { errorMessage } from '../../api/http'
import type { Dict, MetricQueryResult, ServiceProfile } from '../../types/observability'
import { asArray, asObject, labelSummary, prettyJson, statusTagType } from '../../utils/observability'
import MetricChart from '../monitoring/MetricChart.vue'

const props = withDefaults(defineProps<{ initialNamespace?: string; initialPod?: string }>(), { initialNamespace: '', initialPod: '' })
const emit = defineEmits<{ 'open-tasks': [] }>()

const appTypeOptions = ['JAVA', 'SPRING', 'TOMCAT', 'TONGWEB', 'THS', 'UNKNOWN']

const filters = reactive({
  namespace: '',
  app_type: '',
  discovery_status: '',
  workload_name: '',
  pod_name: '',
  keyword: '',
})
const rows = ref<ServiceProfile[]>([])
const total = ref(0)
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)
const busyAction = ref(false)

const detailVisible = ref(false)
const detailLoading = ref(false)
const detail = ref<ServiceProfile | null>(null)

const metricVisible = ref(false)
const metricProfile = ref<ServiceProfile | null>(null)
const metricCodes = ref<Array<{ code: string; title: string; unit?: string }>>([])
const metricCode = ref('')
const metricRange = ref('instant')
const metricLoading = ref(false)
const metricError = ref('')
const metricResult = ref<MetricQueryResult | null>(null)
let strategyOptionsLoaded = false

const mappedSeries = computed(() =>
  (metricResult.value?.series || []).map((s) => ({
    name: s.name || labelSummary(s.labels) || s.labels?.pod || 'series',
    labels: s.labels,
    samples: s.samples,
  })),
)

async function load() {
  loading.value = true
  try {
    const res = await fetchProfiles({
      ...filters,
      page: page.value,
      page_size: pageSize.value,
    })
    rows.value = res.items || []
    total.value = res.total || 0
  } catch (reason) {
    ElMessage.error(`加载服务画像失败：${errorMessage(reason)}`)
  } finally {
    loading.value = false
  }
}

function search() {
  page.value = 1
  load()
}

function reset() {
  Object.assign(filters, { namespace: '', app_type: '', discovery_status: '', workload_name: '', pod_name: '', keyword: '' })
  search()
}

watch(
  () => [props.initialNamespace, props.initialPod],
  ([ns, pod]) => {
    filters.namespace = String(ns || '')
    filters.pod_name = String(pod || '')
    page.value = 1
    load()
  },
)

onMounted(load)

async function runScan() {
  busyAction.value = true
  try {
    const res = await scanServices({})
    ElMessage.success(`已触发全集群扫描任务 #${res.id ?? ''}`)
    emit('open-tasks')
  } catch (reason) {
    ElMessage.error(`触发扫描失败：${errorMessage(reason)}`)
  } finally {
    busyAction.value = false
  }
}

async function syncCmdbAll() {
  busyAction.value = true
  try {
    const res = await syncProfilesCmdb()
    ElMessage.success(`画像同步 CMDB 完成：${JSON.stringify(res)}`)
    await load()
  } catch (reason) {
    ElMessage.error(`同步 CMDB 失败：${errorMessage(reason)}`)
  } finally {
    busyAction.value = false
  }
}

async function openDetail(row: ServiceProfile) {
  detailVisible.value = true
  detailLoading.value = true
  detail.value = row
  try {
    detail.value = (await fetchProfile(row.id)) as unknown as ServiceProfile
  } catch {
    // fallback to row
  } finally {
    detailLoading.value = false
  }
}

async function doRediscover(row: ServiceProfile) {
  try {
    const res = await rediscoverProfile(row.id)
    ElMessage.success(`已提交重发现任务 #${res.id ?? res.task_id ?? ''}`)
  } catch (reason) {
    ElMessage.error(`重发现失败：${errorMessage(reason)}`)
  }
}

async function ensureMetricCodes() {
  if (strategyOptionsLoaded) return
  strategyOptionsLoaded = true
  try {
    const res = await fetchStrategyTemplates({ status: 'PUBLISHED' })
    const seen = new Map<string, { code: string; title: string; unit?: string }>()
    for (const tpl of res.items || []) {
      for (const def of asArray<Dict>(tpl.metric_definitions)) {
        const code = String(def.code || '')
        if (code && !seen.has(code)) seen.set(code, { code, title: def.title || code, unit: def.unit })
      }
    }
    metricCodes.value = Array.from(seen.values())
  } catch {
    strategyOptionsLoaded = false
  }
}

async function openMetrics(row: ServiceProfile) {
  metricProfile.value = row
  metricResult.value = null
  metricError.value = ''
  metricCode.value = ''
  metricRange.value = 'instant'
  metricVisible.value = true
  await ensureMetricCodes()
  if (metricCodes.value.length) metricCode.value = metricCodes.value[0].code
}

async function runPodMetricQuery() {
  if (!metricProfile.value || !metricCode.value) return
  metricLoading.value = true
  metricError.value = ''
  try {
    metricResult.value = await queryPodMetrics({
      namespace: metricProfile.value.namespace,
      pod_name: metricProfile.value.pod_name,
      pod_uid: metricProfile.value.pod_uid,
      metric_code: metricCode.value,
      range: metricRange.value,
    })
  } catch (reason) {
    metricResult.value = null
    metricError.value = errorMessage(reason)
  } finally {
    metricLoading.value = false
  }
}

const profilePorts = computed(() => asArray<Dict>(detail.value?.ports))
const evidenceText = computed(() => prettyJson(detail.value?.evidence || {}))
</script>

<template>
  <div>
    <div class="obs-filter">
      <el-input v-model="filters.namespace" clearable placeholder="命名空间" @keyup.enter="search" />
      <el-select v-model="filters.app_type" clearable filterable allow-create placeholder="应用类型" @change="search">
        <el-option v-for="item in appTypeOptions" :key="item" :label="item" :value="item" />
      </el-select>
      <el-select v-model="filters.discovery_status" clearable placeholder="发现状态" @change="search">
        <el-option label="已识别 DISCOVERED" value="DISCOVERED" />
        <el-option label="无法识别 UNDISCOVERABLE" value="UNDISCOVERABLE" />
      </el-select>
      <el-input v-model="filters.workload_name" clearable placeholder="工作负载名称" @keyup.enter="search" />
      <el-input v-model="filters.pod_name" clearable placeholder="Pod 名称" @keyup.enter="search" />
      <el-input v-model="filters.keyword" clearable placeholder="关键词（镜像/框架/版本）" class="wide" @keyup.enter="search" />
      <el-button type="primary" :loading="loading" @click="search"><el-icon><Search /></el-icon>查询</el-button>
      <el-button @click="reset">重置</el-button>
    </div>
    <div class="obs-toolbar">
      <div class="obs-toolbar-left">
        <el-button type="primary" plain :loading="busyAction" @click="runScan">触发全集群扫描</el-button>
        <el-button :loading="busyAction" @click="syncCmdbAll">同步 CMDB</el-button>
        <span class="obs-muted">画像由安全白名单只读探测与元数据兜底生成；自动发现会增量识别新 Pod 与变更</span>
      </div>
      <div class="obs-toolbar-right">
        <el-button :loading="loading" @click="load"><el-icon><Refresh /></el-icon>刷新</el-button>
      </div>
    </div>

    <el-table v-loading="loading" :data="rows" class="data-table" size="small">
      <el-table-column label="Pod / 命名空间" min-width="215">
        <template #default="{ row }">
          <div class="obs-cell-stack">
            <span style="font-weight:600;color:#33483b">{{ row.pod_name }}</span>
            <small><span class="namespace-tag">{{ row.namespace }}</span></small>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="工作负载" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">{{ row.workload_kind || '—' }}/{{ row.workload_name || '—' }}</template>
      </el-table-column>
      <el-table-column label="应用类型" width="115">
        <template #default="{ row }">
          <el-tag size="small" :type="row.app_type === 'UNKNOWN' ? 'info' : 'primary'">{{ row.app_type }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="framework" label="框架" width="120" show-overflow-tooltip>
        <template #default="{ row }">{{ row.framework || '—' }}</template>
      </el-table-column>
      <el-table-column prop="version" label="版本" width="105" show-overflow-tooltip>
        <template #default="{ row }">{{ row.version || '—' }}</template>
      </el-table-column>
      <el-table-column prop="jvm_version" label="JVM" width="100" show-overflow-tooltip>
        <template #default="{ row }">{{ row.jvm_version || '—' }}</template>
      </el-table-column>
      <el-table-column label="管理端口 / 路径" min-width="140">
        <template #default="{ row }">
          <span class="obs-mono">{{ row.management_port || '—' }}{{ row.management_port ? row.metrics_path || '/metrics' : '' }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="confidence" label="置信度" width="85">
        <template #default="{ row }">{{ row.confidence || '—' }}</template>
      </el-table-column>
      <el-table-column label="发现状态" width="130">
        <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.discovery_status)">{{ row.discovery_status }}</el-tag></template>
      </el-table-column>
      <el-table-column label="CMDB 同步" width="105">
        <template #default="{ row }"><el-tag size="small" type="info">{{ row.cmdb_sync_status || '—' }}</el-tag></template>
      </el-table-column>
      <el-table-column label="操作" width="185" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="openDetail(row)">详情</el-button>
          <el-button link size="small" @click="doRediscover(row)">重发现</el-button>
          <el-button link type="success" size="small" @click="openMetrics(row)">指标</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div class="obs-pagination">
      <el-pagination
        v-model:current-page="page"
        v-model:page-size="pageSize"
        :total="total"
        :page-sizes="[20, 50, 100]"
        layout="total, sizes, prev, pager, next"
        background
        @change="load"
      />
    </div>

    <el-drawer v-model="detailVisible" title="服务画像详情" size="640px">
      <div v-loading="detailLoading">
        <template v-if="detail">
          <el-descriptions :column="2" border size="small">
            <el-descriptions-item label="Pod">{{ detail.pod_name }}</el-descriptions-item>
            <el-descriptions-item label="命名空间">{{ detail.namespace }}</el-descriptions-item>
            <el-descriptions-item label="Pod UID"><span class="obs-mono">{{ detail.pod_uid }}</span></el-descriptions-item>
            <el-descriptions-item label="节点">{{ detail.node_name || '—' }}</el-descriptions-item>
            <el-descriptions-item label="工作负载">{{ detail.workload_kind }}/{{ detail.workload_name }}</el-descriptions-item>
            <el-descriptions-item label="应用类型">{{ detail.app_type }}</el-descriptions-item>
            <el-descriptions-item label="框架">{{ detail.framework || '—' }}</el-descriptions-item>
            <el-descriptions-item label="版本">{{ detail.version || '—' }}</el-descriptions-item>
            <el-descriptions-item label="JVM 版本">{{ detail.jvm_version || '—' }}</el-descriptions-item>
            <el-descriptions-item label="管理端口">{{ detail.management_port || '—' }} {{ detail.metrics_path || '' }}</el-descriptions-item>
            <el-descriptions-item label="画像版本">{{ detail.profile_version ?? '—' }}</el-descriptions-item>
            <el-descriptions-item label="发现状态">{{ detail.discovery_status }}</el-descriptions-item>
          </el-descriptions>
          <div class="obs-section-title">容器镜像</div>
          <div class="obs-mono">{{ detail.image || '—' }}</div>
          <div class="obs-section-title">JVM 参数（敏感值已脱敏）</div>
          <pre class="obs-json">{{ detail.jvm_args || '—' }}</pre>
          <div class="obs-section-title">端口信息</div>
          <pre v-if="profilePorts.length" class="obs-json">{{ prettyJson(profilePorts) }}</pre>
          <div v-else class="obs-muted">暂无端口信息</div>
          <div class="obs-section-title">Labels</div>
          <div class="obs-tag-list">
            <el-tag v-for="(value, key) in asObject(detail.labels)" :key="key" size="small" type="info">{{ key }}={{ value }}</el-tag>
          </div>
          <div class="obs-section-title">识别证据 evidence</div>
          <pre class="obs-json">{{ evidenceText }}</pre>
        </template>
      </div>
    </el-drawer>

    <el-dialog v-model="metricVisible" :title="`Pod 指标查询 · ${metricProfile?.namespace || ''}/${metricProfile?.pod_name || ''}`" width="920px">
      <el-alert type="info" :closable="false" show-icon style="margin-bottom:12px"
        title="目标 Pod 需在管理端口暴露对应指标（例如已挂载 Java Agent / Micrometer 并绑定 PodMonitor 被抓取），否则将返回空序列。" />
      <div class="obs-filter" style="padding-top:0">
        <el-select v-model="metricCode" filterable allow-create default-first-option placeholder="选择或输入指标编码" class="wide" style="width:340px">
          <el-option v-for="item in metricCodes" :key="item.code" :label="`${item.code} · ${item.title}`" :value="item.code" />
        </el-select>
        <el-select v-model="metricRange" style="width:145px">
          <el-option label="实时 (instant)" value="instant" />
          <el-option label="最近 1 小时" value="1h" />
          <el-option label="最近 6 小时" value="6h" />
          <el-option label="最近 24 小时" value="24h" />
        </el-select>
        <el-button type="primary" :loading="metricLoading" :disabled="!metricCode" @click="runPodMetricQuery">查询指标</el-button>
      </div>
      <MetricChart
        :title="metricResult?.title || metricCode || 'Pod 指标'"
        :series="mappedSeries"
        :unit="metricResult?.unit || 'count'"
        :loading="metricLoading"
        :error="metricError"
        :range-label="metricRange === 'instant' ? 'INSTANT / PROMETHEUS' : `${metricRange.toUpperCase()} / PROMETHEUS`"
      />
    </el-dialog>
  </div>
</template>
