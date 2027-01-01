<script setup lang="ts">
import { onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Download, Refresh, Search } from '@element-plus/icons-vue'
import {
  cleanupEventRetention,
  exportEvents,
  fetchEventCollectorStatus,
  fetchEventDetail,
  fetchEventRetention,
  fetchEventSummary,
  fetchEvents,
  resyncEvents,
  syncEvents,
  updateEventRetention,
} from '../../api/f3'
import { errorMessage } from '../../api/http'
import { extractList } from '../../api/observability'
import type { Dict, EventCollectorStatus, EventRetentionItem, EventSummary, K8sEventItem } from '../../types/observability'
import { EVENT_CATEGORIES, categoryLabel, confirmAction, formatTime, prettyJson, statusTagType } from '../../utils/observability'
import EventTrendChart from './EventTrendChart.vue'

const props = withDefaults(defineProps<{ routeQuery: Record<string, any>; active?: boolean }>(), { active: true })
const emit = defineEmits<{ 'open-alerts': [query: Record<string, any>] }>()

const filters = reactive({
  preset: '24h',
  timeRange: [] as Date[],
  namespace: '',
  type: '',
  category: '',
  reason: '',
  reason_regex: '',
  keyword: '',
  involved_kind: '',
  involved_name: '',
  pod_name: '',
  workload_name: '',
  node_name: '',
})

const rows = ref<K8sEventItem[]>([])
const total = ref(0)
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)

const summary = ref<EventSummary | null>(null)
const status = ref<EventCollectorStatus | null>(null)
const statusLoading = ref(false)
const syncing = ref(false)
const autoRefresh = ref(true)
const exporting = ref('')

const retentionVisible = ref(false)
const retentionLoading = ref(false)
const retentionSaving = ref(false)
const retentionItems = ref<EventRetentionItem[]>([])
const defaultDays = ref(365)

const detailVisible = ref(false)
const detailLoading = ref(false)
const detail = ref<K8sEventItem | null>(null)

let timer: ReturnType<typeof setInterval> | null = null

function buildTimeParams(): Record<string, unknown> {
  const now = Date.now()
  const presetMs: Record<string, number> = {
    '15m': 15 * 60 * 1000,
    '1h': 3600 * 1000,
    '6h': 6 * 3600 * 1000,
    '24h': 24 * 3600 * 1000,
    '7d': 7 * 24 * 3600 * 1000,
  }
  if (filters.preset === 'all') return {}
  if (filters.preset === 'custom') {
    if (filters.timeRange && filters.timeRange.length === 2) {
      return { start: new Date(filters.timeRange[0]).toISOString(), end: new Date(filters.timeRange[1]).toISOString() }
    }
    return {}
  }
  const span = presetMs[filters.preset] || presetMs['24h']
  return { start: new Date(now - span).toISOString(), end: new Date(now).toISOString() }
}

function filterParams() {
  return {
    namespace: filters.namespace || undefined,
    type: filters.type || undefined,
    category: filters.category || undefined,
    reason: filters.reason || undefined,
    reason_regex: filters.reason_regex || undefined,
    keyword: filters.keyword || undefined,
    involved_kind: filters.involved_kind || undefined,
    involved_name: filters.involved_name || undefined,
    pod_name: filters.pod_name || undefined,
    workload_name: filters.workload_name || undefined,
    node_name: filters.node_name || undefined,
    ...buildTimeParams(),
  }
}

async function loadStatus() {
  try {
    status.value = await fetchEventCollectorStatus()
  } catch { /* keep last known status */ }
}

async function loadSummary() {
  try {
    summary.value = await fetchEventSummary(filterParams())
  } catch { /* non-blocking */ }
}

async function loadEvents(quiet = false) {
  if (!quiet) loading.value = true
  try {
    const res = await fetchEvents({ ...filterParams(), page: page.value, page_size: pageSize.value })
    rows.value = res.items || []
    total.value = res.total || 0
  } catch (reason) {
    if (!quiet) ElMessage.error(`加载事件失败：${errorMessage(reason)}`)
  } finally {
    if (!quiet) loading.value = false
  }
}

async function loadAll(quiet = false) {
  await Promise.all([loadEvents(quiet), loadSummary(), loadStatus()])
}

function search() {
  page.value = 1
  loadAll()
}

function reset() {
  Object.assign(filters, {
    preset: '24h',
    timeRange: [],
    namespace: '',
    type: '',
    category: '',
    reason: '',
    reason_regex: '',
    keyword: '',
    involved_kind: '',
    involved_name: '',
    pod_name: '',
    workload_name: '',
    node_name: '',
  })
  search()
}

function applyRouteQuery(query: Record<string, any>) {
  const keys = ['namespace', 'type', 'reason', 'reason_regex', 'category', 'keyword', 'involved_kind', 'involved_name', 'pod_name', 'workload_name', 'node_name'] as const
  for (const k of keys) {
    if (query[k] !== undefined && query[k] !== null) (filters as Dict)[k] = String(query[k])
  }
  if (query.start || query.end) {
    filters.preset = 'custom'
    const start = query.start ? new Date(String(query.start)) : new Date(Date.now() - 86400000)
    const end = query.end ? new Date(String(query.end)) : new Date()
    if (!Number.isNaN(start.getTime()) && !Number.isNaN(end.getTime())) filters.timeRange = [start, end]
  }
  page.value = 1
  loadAll()
}

watch(() => props.routeQuery, (q) => { if (q) applyRouteQuery(q) }, { immediate: true })

function manageTimer() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
  if (props.active && autoRefresh.value) {
    timer = setInterval(() => {
      if (props.active) loadAll(true)
    }, 5000)
  }
}

watch(() => props.active, manageTimer)
watch(autoRefresh, manageTimer)

onMounted(manageTimer)
onBeforeUnmount(() => { if (timer) clearInterval(timer) })

async function doSync() {
  syncing.value = true
  try {
    await syncEvents()
    ElMessage.success('事件增量同步完成')
    await loadAll(true)
  } catch (reason) {
    ElMessage.error(`同步失败：${errorMessage(reason)}`)
  } finally {
    syncing.value = false
  }
}

async function doResync() {
  if (!(await confirmAction('确认触发全量对账（reset=true）？将从当前集群重新拉取现存事件并按 event_uid 幂等更新。', '全量对账'))) return
  syncing.value = true
  try {
    await resyncEvents()
    ElMessage.success('全量对账完成')
    await loadAll(true)
  } catch (reason) {
    ElMessage.error(`全量对账失败：${errorMessage(reason)}`)
  } finally {
    syncing.value = false
  }
}

async function doExport(format: 'csv' | 'json') {
  exporting.value = format
  try {
    const filename = await exportEvents(format, filterParams())
    ElMessage.success(`已导出：${filename}`)
  } catch (reason) {
    ElMessage.error(`导出失败：${errorMessage(reason)}`)
  } finally {
    exporting.value = ''
  }
}

async function openRetention() {
  retentionVisible.value = true
  retentionLoading.value = true
  try {
    const raw = await fetchEventRetention()
    retentionItems.value = extractList<EventRetentionItem>(raw).map((item) => ({ ...item, retention_days: Number(item.retention_days || 365) }))
    defaultDays.value = Number(raw?.default_retention_days || retentionItems.value[0]?.retention_days || 365)
  } catch (reason) {
    ElMessage.error(`加载保留策略失败：${errorMessage(reason)}`)
  } finally {
    retentionLoading.value = false
  }
}

async function saveRetention() {
  retentionSaving.value = true
  try {
    await updateEventRetention({
      category: 'default',
      retention_days: defaultDays.value,
      items: retentionItems.value.map((item) => ({ category: item.category, retention_days: Number(item.retention_days) })),
    })
    ElMessage.success('保留策略已保存')
    retentionVisible.value = false
  } catch (reason) {
    ElMessage.error(`保存失败：${errorMessage(reason)}`)
  } finally {
    retentionSaving.value = false
  }
}

async function runCleanup() {
  if (!(await confirmAction('确认立即按保留策略清理过期事件？此操作将删除超出保留天数的历史事件。', '清理过期事件'))) return
  try {
    const res = await cleanupEventRetention()
    ElMessage.success(`已清理 ${res.deleted_total ?? 0} 条过期事件`)
    await loadAll(true)
  } catch (reason) {
    ElMessage.error(`清理失败：${errorMessage(reason)}`)
  }
}

async function openDetail(row: K8sEventItem) {
  detailVisible.value = true
  detailLoading.value = true
  detail.value = row
  try {
    detail.value = (await fetchEventDetail(row.id)) as unknown as K8sEventItem
  } catch {
    // fallback to row
  } finally {
    detailLoading.value = false
  }
}

function relatedAlerts() {
  if (!detail.value) return
  emit('open-alerts', { keyword: detail.value.reason || '' })
  detailVisible.value = false
}

const watchConnected = () => {
  const v = status.value?.checkpoint?.watch_connected ?? status.value?.collector?.watch_connected
  if (v === true) return { text: '已连接', type: 'success' as const }
  if (v === false) return { text: '未连接', type: 'warning' as const }
  return { text: '未知', type: 'info' as const }
}
</script>

<template>
  <div>
    <div class="obs-status-strip">
      <span>实时 Watch：<el-tag size="small" :type="watchConnected().type">{{ watchConnected().text }}</el-tag></span>
      <span>游标：<b class="obs-mono">{{ status?.checkpoint?.cursor || '—' }}</b></span>
      <span>库内事件：<b>{{ status?.database?.total ?? '—' }}</b></span>
      <span>同步延迟：<b>{{ status?.lag_ms !== undefined && status?.lag_ms !== null ? `${status.lag_ms} ms` : '—' }}</b></span>
      <span>最近同步：<b>{{ formatTime(status?.checkpoint?.last_sync_at) }}</b></span>
      <el-tag v-if="status?.syncing || syncing" size="small" type="warning">同步中</el-tag>
      <div style="margin-left:auto;display:flex;gap:8px;align-items:center">
        <span class="obs-muted">自动刷新</span>
        <el-switch v-model="autoRefresh" size="small" />
        <el-button size="small" :loading="syncing" @click="doSync">立即同步</el-button>
        <el-button size="small" :loading="syncing" @click="doResync">全量对账</el-button>
      </div>
    </div>
    <div v-if="status?.checkpoint?.last_error" style="margin-bottom:10px">
      <el-alert :title="`采集游标告警：${status.checkpoint.last_error}`" type="warning" :closable="false" show-icon />
    </div>

    <div class="obs-filter">
      <el-select v-model="filters.preset" style="width:135px" @change="search">
        <el-option label="最近 15 分钟" value="15m" />
        <el-option label="最近 1 小时" value="1h" />
        <el-option label="最近 6 小时" value="6h" />
        <el-option label="最近 24 小时" value="24h" />
        <el-option label="最近 7 天" value="7d" />
        <el-option label="全部时间" value="all" />
        <el-option label="自定义时间" value="custom" />
      </el-select>
      <el-date-picker
        v-if="filters.preset === 'custom'"
        v-model="filters.timeRange"
        type="datetimerange"
        range-separator="至"
        start-placeholder="开始时间"
        end-placeholder="结束时间"
        style="width:330px"
      />
      <el-input v-model="filters.namespace" clearable placeholder="命名空间" @keyup.enter="search" />
      <el-select v-model="filters.type" clearable placeholder="事件级别" @change="search">
        <el-option label="Normal" value="Normal" /><el-option label="Warning" value="Warning" />
      </el-select>
      <el-select v-model="filters.category" clearable placeholder="事件分类" @change="search">
        <el-option v-for="item in EVENT_CATEGORIES" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <el-input v-model="filters.reason" clearable placeholder="Reason 精确" @keyup.enter="search" />
      <el-input v-model="filters.reason_regex" clearable placeholder="Reason 正则" @keyup.enter="search" />
      <el-input v-model="filters.keyword" clearable placeholder="全文关键词" class="wide" @keyup.enter="search" />
      <el-input v-model="filters.involved_kind" clearable placeholder="对象类型 如 Pod" style="width:140px" @keyup.enter="search" />
      <el-input v-model="filters.involved_name" clearable placeholder="对象名称" @keyup.enter="search" />
      <el-input v-model="filters.pod_name" clearable placeholder="Pod 名称" @keyup.enter="search" />
      <el-input v-model="filters.workload_name" clearable placeholder="工作负载名称" @keyup.enter="search" />
      <el-input v-model="filters.node_name" clearable placeholder="节点名称" @keyup.enter="search" />
      <el-button type="primary" :loading="loading" @click="search"><el-icon><Search /></el-icon>查询</el-button>
      <el-button @click="reset">重置</el-button>
    </div>

    <div class="obs-kpis">
      <div class="obs-kpi"><small>事件总数（范围内）</small><b>{{ summary?.total ?? 0 }}</b></div>
      <div class="obs-kpi"><small>Warning 告警事件</small><b style="color:#c45656">{{ summary?.warning_count ?? 0 }}</b></div>
      <div class="obs-kpi"><small>Normal 正常事件</small><b style="color:#27815f">{{ summary?.normal_count ?? 0 }}</b></div>
      <div class="obs-kpi"><small>当前检索结果</small><b>{{ total }}</b></div>
    </div>

    <div class="event-analysis">
      <div>
        <div class="obs-section-title" style="margin-top:0">事件趋势</div>
        <EventTrendChart :trend="summary?.trend || []" />
      </div>
      <div>
        <div class="obs-section-title" style="margin-top:0">高频 Reason Top 10（点击筛选）</div>
        <div class="obs-tag-list" style="margin-top:12px">
          <el-tag
            v-for="item in (summary?.by_reason || []).slice(0, 10)"
            :key="String(item.name)"
            size="small"
            effect="plain"
            class="obs-clickable"
            @click="filters.reason = String(item.name); search()"
          >{{ item.name }} ({{ item.value }})</el-tag>
          <span v-if="!(summary?.by_reason || []).length" class="obs-muted">暂无数据</span>
        </div>
      </div>
    </div>

    <div class="obs-toolbar">
      <div class="obs-toolbar-left">
        <el-button type="primary" plain :loading="exporting === 'csv'" @click="doExport('csv')"><el-icon><Download /></el-icon>导出 CSV</el-button>
        <el-button plain :loading="exporting === 'json'" @click="doExport('json')"><el-icon><Download /></el-icon>导出 JSON</el-button>
        <span class="obs-muted">单次上限 10000 条，导出记录审计</span>
      </div>
      <div class="obs-toolbar-right">
        <el-button @click="openRetention">保留策略</el-button>
        <el-button :loading="loading" @click="loadAll()"><el-icon><Refresh /></el-icon>刷新</el-button>
      </div>
    </div>

    <el-table v-loading="loading" :data="rows" class="data-table" size="small" @row-click="openDetail">
      <el-table-column label="最后发生时间" width="160">
        <template #default="{ row }">{{ formatTime(row.last_time || row.event_time || row.first_time) }}</template>
      </el-table-column>
      <el-table-column label="级别" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="row.type === 'Warning' ? 'danger' : 'success'">{{ row.type }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="分类" width="105">
        <template #default="{ row }">{{ categoryLabel(row.category) }}</template>
      </el-table-column>
      <el-table-column prop="reason" label="Reason" min-width="140" show-overflow-tooltip>
        <template #default="{ row }"><span class="obs-code-cell">{{ row.reason }}</span></template>
      </el-table-column>
      <el-table-column label="涉及对象" min-width="175">
        <template #default="{ row }">
          <div class="obs-cell-stack">
            <span>{{ row.involved_kind }}/{{ row.involved_name }}</span>
            <small v-if="row.workload_name && row.workload_name !== row.involved_name">工作负载：{{ row.workload_name }}</small>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="命名空间" width="120">
        <template #default="{ row }"><span class="namespace-tag">{{ row.namespace }}</span></template>
      </el-table-column>
      <el-table-column prop="count" label="次数" width="70" />
      <el-table-column prop="message" label="事件详情" min-width="290" show-overflow-tooltip />
      <el-table-column label="操作" width="75" fixed="right">
        <template #default="{ row }"><el-button link type="primary" size="small" @click.stop="openDetail(row)">详情</el-button></template>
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
        @change="loadEvents()"
      />
    </div>

    <el-drawer v-model="detailVisible" title="事件详情" size="680px">
      <div v-loading="detailLoading">
        <template v-if="detail">
          <el-descriptions :column="2" border size="small">
            <el-descriptions-item label="类型">{{ detail.type }}</el-descriptions-item>
            <el-descriptions-item label="分类">{{ categoryLabel(detail.category) }}</el-descriptions-item>
            <el-descriptions-item label="Reason">{{ detail.reason }}</el-descriptions-item>
            <el-descriptions-item label="发生次数">{{ detail.count }}</el-descriptions-item>
            <el-descriptions-item label="命名空间">{{ detail.namespace }}</el-descriptions-item>
            <el-descriptions-item label="来源组件">{{ detail.source_component || '—' }}</el-descriptions-item>
            <el-descriptions-item label="涉及对象">{{ detail.involved_kind }}/{{ detail.involved_name }}</el-descriptions-item>
            <el-descriptions-item label="节点">{{ detail.node_name || '—' }}</el-descriptions-item>
            <el-descriptions-item label="首次时间">{{ formatTime(detail.first_time) }}</el-descriptions-item>
            <el-descriptions-item label="最后时间">{{ formatTime(detail.last_time) }}</el-descriptions-item>
          </el-descriptions>
          <div class="obs-section-title">Message</div>
          <div style="font-size:12px;line-height:1.6;color:#38483f">{{ detail.message }}</div>
          <div class="obs-section-title">Labels</div>
          <div class="obs-tag-list">
            <el-tag v-for="(v, k) in detail.labels || {}" :key="k" size="small" type="info">{{ k }}={{ v }}</el-tag>
          </div>
          <div class="obs-section-title">原始 K8s Event (raw)</div>
          <pre class="obs-json" style="max-height:420px">{{ prettyJson(detail.raw || (detail as Dict).raw_json || {}) }}</pre>
          <div style="display:flex;justify-content:flex-end">
            <el-button type="primary" plain @click="relatedAlerts">查看相关告警</el-button>
          </div>
        </template>
      </div>
    </el-drawer>

    <el-dialog v-model="retentionVisible" title="事件分类保留策略" width="600px">
      <div v-loading="retentionLoading">
        <div class="obs-toolbar" style="padding-top:0">
          <span>默认保留天数</span>
          <el-input-number v-model="defaultDays" :min="1" :max="3650" />
        </div>
        <el-table :data="retentionItems" class="data-table" size="small">
          <el-table-column label="事件分类" min-width="170">
            <template #default="{ row }">{{ row.label || categoryLabel(row.category) }} <small class="obs-muted">({{ row.category }})</small></template>
          </el-table-column>
          <el-table-column label="保留天数（1-3650）" width="190">
            <template #default="{ row }"><el-input-number v-model="row.retention_days" :min="1" :max="3650" size="small" /></template>
          </el-table-column>
        </el-table>
      </div>
      <template #footer>
        <el-button type="danger" plain @click="runCleanup">立即清理过期事件</el-button>
        <el-button @click="retentionVisible = false">关闭</el-button>
        <el-button type="primary" :loading="retentionSaving" @click="saveRetention">保存策略</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.event-analysis {
  display: grid;
  grid-template-columns: 2fr 1fr;
  gap: 18px;
  margin-bottom: 8px;
}
@media (max-width: 1000px) {
  .event-analysis { grid-template-columns: 1fr; }
}
</style>
