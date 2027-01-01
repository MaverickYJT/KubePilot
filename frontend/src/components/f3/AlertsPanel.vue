<script setup lang="ts">
import { onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
import {
  ackAlert,
  createAlertRule,
  deleteAlertRule,
  enableAlertRule,
  evaluateAlerts,
  fetchAlertDetail,
  fetchAlertRules,
  fetchAlerts,
  resolveAlert,
  silenceAlertRule,
  testAlertRule,
  updateAlertRule,
} from '../../api/f3'
import { errorMessage } from '../../api/http'
import type { AlertRule, Dict, EventAlert } from '../../types/observability'
import { EVENT_CATEGORIES, asObject, confirmAction, csvList, formatTime, parseJsonInput, prettyJson, severityTagType, statusTagType } from '../../utils/observability'

const props = withDefaults(defineProps<{ routeQuery: Record<string, any>; active?: boolean }>(), { active: true })

const innerTab = ref('records')

// Records
const recordFilters = reactive({ status: '', severity: '', rule_key: '', keyword: '', acknowledged: '' as string | boolean })
const alerts = ref<EventAlert[]>([])
const alertTotal = ref(0)
const alertSummary = reactive({ firing: 0, recovered: 0, critical: 0, warning: 0, unacked: 0 })
const alertLoading = ref(false)
const alertPage = ref(1)
const alertPageSize = ref(20)

const detailVisible = ref(false)
const detailLoading = ref(false)
const detail = ref<EventAlert | null>(null)

// Rules
const ruleFilters = reactive({ severity: '', enabled: '' as string | boolean, keyword: '' })
const rules = ref<AlertRule[]>([])
const ruleLoading = ref(false)
const evaluating = ref(false)

const ruleEditVisible = ref(false)
const ruleEditSaving = ref(false)
const ruleEditingId = ref<number | null>(null)
const ruleForm = reactive({
  rule_key: '',
  name: '',
  mode: 'SINGLE',
  severity: 'warning',
  enabled: true,
  dedupe_window_seconds: 300,
  target_type: 'local',
  target_url: '',
  target_headers_text: '{}',
  namespaces: '',
  types: ['Warning'] as string[],
  categories: [] as string[],
  reasons: '',
  reason_regex: '',
  message_regex: '',
  involved_kinds: '',
  workload_names: '',
  pod_names: '',
  min_count: 1,
  threshold: 5,
  window_seconds: 300,
  group_by: ['namespace', 'reason'] as string[],
  for_seconds: 0,
  recover_seconds: 30,
})

const silenceVisible = ref(false)
const silenceSaving = ref(false)
const silenceRow = ref<AlertRule | null>(null)
const silenceSeconds = ref(1800)

const testVisible = ref(false)
const testLoading = ref(false)
const testRow = ref<AlertRule | null>(null)
const testSampleText = ref('')
const testResult = ref<Dict | null>(null)

let timer: ReturnType<typeof setInterval> | null = null

async function loadAlerts(quiet = false) {
  if (!quiet) alertLoading.value = true
  try {
    const res = await fetchAlerts({
      status: recordFilters.status || undefined,
      severity: recordFilters.severity || undefined,
      rule_key: recordFilters.rule_key || undefined,
      keyword: recordFilters.keyword || undefined,
      acknowledged: recordFilters.acknowledged === '' ? undefined : recordFilters.acknowledged,
      page: alertPage.value,
      page_size: alertPageSize.value,
    })
    alerts.value = res.items || []
    alertTotal.value = res.total || 0
    const s = res.summary || {}
    Object.assign(alertSummary, {
      firing: Number(s.firing || 0),
      recovered: Number(s.recovered || 0),
      critical: Number(s.critical || 0),
      warning: Number(s.warning || 0),
      unacked: Number(s.unacked || 0),
    })
  } catch (reason) {
    if (!quiet) ElMessage.error(`加载告警记录失败：${errorMessage(reason)}`)
  } finally {
    if (!quiet) alertLoading.value = false
  }
}

async function loadRules(quiet = false) {
  if (!quiet) ruleLoading.value = true
  try {
    const res = await fetchAlertRules({
      severity: ruleFilters.severity || undefined,
      enabled: ruleFilters.enabled === '' ? undefined : ruleFilters.enabled,
      keyword: ruleFilters.keyword || undefined,
    })
    rules.value = res.items || []
  } catch (reason) {
    if (!quiet) ElMessage.error(`加载告警规则失败：${errorMessage(reason)}`)
  } finally {
    if (!quiet) ruleLoading.value = false
  }
}

function applyRouteQuery(query: Record<string, any>) {
  const hasAny = ['keyword', 'rule_key', 'status', 'severity'].some((k) => query[k] !== undefined && query[k] !== null && query[k] !== '')
  if (!hasAny) return
  innerTab.value = 'records'
  if (query.keyword !== undefined) recordFilters.keyword = String(query.keyword || '')
  if (query.rule_key !== undefined) recordFilters.rule_key = String(query.rule_key || '')
  if (query.status !== undefined) recordFilters.status = String(query.status || '')
  if (query.severity !== undefined) recordFilters.severity = String(query.severity || '')
  alertPage.value = 1
  loadAlerts()
}

watch(() => props.routeQuery, (q) => { if (q) applyRouteQuery(q) }, { immediate: true })

function manageTimer() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
  if (props.active) {
    timer = setInterval(() => {
      if (!props.active) return
      if (innerTab.value === 'records') loadAlerts(true)
      else loadRules(true)
    }, 8000)
  }
}

watch(() => props.active, manageTimer)
onMounted(() => {
  loadAlerts()
  loadRules()
  manageTimer()
})
onBeforeUnmount(() => { if (timer) clearInterval(timer) })

async function runEvaluate() {
  evaluating.value = true
  try {
    const res = await evaluateAlerts()
    ElMessage.success(`评估完成：检查规则 ${res.evaluated ?? 0}，触发 ${res.firing ?? 0}，恢复 ${res.recovered ?? 0}，已发送通知 ${res.notifications_sent ?? 0}`)
    await Promise.all([loadAlerts(true), loadRules(true)])
  } catch (reason) {
    ElMessage.error(`评估失败：${errorMessage(reason)}`)
  } finally {
    evaluating.value = false
  }
}

async function openDetail(row: EventAlert) {
  detailVisible.value = true
  detailLoading.value = true
  detail.value = row
  try {
    const raw: any = await fetchAlertDetail(row.id)
    if (raw && raw.alert) {
      detail.value = { ...raw.alert, deliveries: raw.deliveries || [], recent_events: raw.recent_events || [] }
    } else {
      detail.value = raw
    }
  } catch {
    // fallback to row
  } finally {
    detailLoading.value = false
  }
}

async function doAck(row: EventAlert) {
  try {
    await ackAlert(row.id)
    ElMessage.success('告警已确认')
    await loadAlerts(true)
    if (detail.value?.id === row.id) detail.value = { ...detail.value, acknowledged: true }
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function doResolve(row: EventAlert) {
  if (!(await confirmAction('确认手动恢复该告警？恢复后将记录恢复时间并按规则配置发送恢复通知。', '手动恢复'))) return
  try {
    await resolveAlert(row.id)
    ElMessage.success('告警已恢复')
    await loadAlerts(true)
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

function isSilenced(row: AlertRule) {
  const ms = row.silence_until_ms ? Number(row.silence_until_ms) : (row.silence_until ? new Date(row.silence_until).getTime() : 0)
  return ms > Date.now()
}

async function toggleRule(row: AlertRule, val: string | number | boolean) {
  try {
    await enableAlertRule(row.id, Boolean(val))
    await loadRules(true)
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
    await loadRules(true)
  }
}

function openRuleCreate() {
  ruleEditingId.value = null
  Object.assign(ruleForm, {
    rule_key: '', name: '', mode: 'SINGLE', severity: 'warning', enabled: true,
    dedupe_window_seconds: 300, target_type: 'local', target_url: '', target_headers_text: '{}',
    namespaces: '', types: ['Warning'], categories: [], reasons: '', reason_regex: '', message_regex: '',
    involved_kinds: '', workload_names: '', pod_names: '', min_count: 1, threshold: 5, window_seconds: 300,
    group_by: ['namespace', 'reason'], for_seconds: 0, recover_seconds: 30,
  })
  ruleEditVisible.value = true
}

function openRuleEdit(row: AlertRule) {
  ruleEditingId.value = row.id
  const c = asObject(row.conditions)
  Object.assign(ruleForm, {
    rule_key: row.rule_key,
    name: row.name,
    mode: row.mode || 'SINGLE',
    severity: row.severity || 'warning',
    enabled: row.enabled !== false,
    dedupe_window_seconds: Number(row.dedupe_window_seconds ?? 300),
    target_type: row.target_type || 'local',
    target_url: row.target_url || '',
    target_headers_text: prettyJson(asObject(row.target_headers)),
    namespaces: Array.isArray(c.namespaces) ? c.namespaces.join(',') : '',
    types: Array.isArray(c.types) ? c.types : [],
    categories: Array.isArray(c.categories) ? c.categories : [],
    reasons: Array.isArray(c.reasons) ? c.reasons.join(',') : '',
    reason_regex: c.reason_regex || '',
    message_regex: c.message_regex || '',
    involved_kinds: Array.isArray(c.involved_kinds) ? c.involved_kinds.join(',') : '',
    workload_names: Array.isArray(c.workload_names) ? c.workload_names.join(',') : '',
    pod_names: Array.isArray(c.pod_names) ? c.pod_names.join(',') : '',
    min_count: Number(c.min_count ?? 1),
    threshold: Number(c.threshold ?? 5),
    window_seconds: Number(c.window_seconds ?? 300),
    group_by: Array.isArray(c.group_by) && c.group_by.length ? c.group_by : ['namespace', 'reason'],
    for_seconds: Number(c.for_seconds ?? 0),
    recover_seconds: Number(c.recover_seconds ?? 30),
  })
  ruleEditVisible.value = true
}

async function saveRule() {
  if (!ruleForm.name.trim() || (!ruleEditingId.value && !ruleForm.rule_key.trim())) {
    ElMessage.warning('请填写规则标识与名称')
    return
  }
  if (ruleForm.target_type !== 'local' && !ruleForm.target_url.trim()) {
    ElMessage.warning('Alertmanager / Webhook 通知目标必须填写 target_url')
    return
  }
  ruleEditSaving.value = true
  try {
    const conditions: Dict = {
      min_count: ruleForm.min_count,
      threshold: ruleForm.threshold,
      window_seconds: ruleForm.window_seconds,
      recover_seconds: ruleForm.recover_seconds,
      group_by: ruleForm.group_by,
    }
    if (ruleForm.for_seconds > 0) conditions.for_seconds = ruleForm.for_seconds
    const csvFields: Array<[string, string]> = [
      ['namespaces', ruleForm.namespaces], ['reasons', ruleForm.reasons], ['involved_kinds', ruleForm.involved_kinds],
      ['workload_names', ruleForm.workload_names], ['pod_names', ruleForm.pod_names],
    ]
    for (const [key, text] of csvFields) {
      const arr = csvList(text)
      if (arr.length) conditions[key] = arr
    }
    if (ruleForm.types.length) conditions.types = ruleForm.types
    if (ruleForm.categories.length) conditions.categories = ruleForm.categories
    if (ruleForm.reason_regex.trim()) conditions.reason_regex = ruleForm.reason_regex.trim()
    if (ruleForm.message_regex.trim()) conditions.message_regex = ruleForm.message_regex.trim()

    const body: Dict = {
      name: ruleForm.name.trim(),
      mode: ruleForm.mode,
      severity: ruleForm.severity,
      enabled: ruleForm.enabled,
      conditions,
      dedupe_window_seconds: ruleForm.dedupe_window_seconds,
      target_type: ruleForm.target_type,
      target_url: ruleForm.target_type !== 'local' ? ruleForm.target_url.trim() : undefined,
      target_headers: ruleForm.target_type !== 'local' ? parseJsonInput<Dict>(ruleForm.target_headers_text, '请求头', {}) : undefined,
    }
    if (ruleEditingId.value) {
      await updateAlertRule(ruleEditingId.value, body)
    } else {
      body.rule_key = ruleForm.rule_key.trim()
      await createAlertRule(body)
    }
    ElMessage.success('告警规则已保存')
    ruleEditVisible.value = false
    await loadRules()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    ruleEditSaving.value = false
  }
}

async function removeRule(row: AlertRule) {
  if (!(await confirmAction(`确认删除告警规则 ${row.name}？该规则当前 FIRING 的告警将标记为 RECOVERED。`, '删除规则'))) return
  try {
    await deleteAlertRule(row.id)
    ElMessage.success('规则已删除')
    await Promise.all([loadRules(), loadAlerts(true)])
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

function openSilence(row: AlertRule) {
  silenceRow.value = row
  silenceSeconds.value = 1800
  silenceVisible.value = true
}

async function submitSilence() {
  if (!silenceRow.value) return
  silenceSaving.value = true
  try {
    await silenceAlertRule(silenceRow.value.id, silenceSeconds.value)
    ElMessage.success(silenceSeconds.value === 0 ? '已解除静默' : '静默已生效')
    silenceVisible.value = false
    await loadRules(true)
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    silenceSaving.value = false
  }
}

function openTest(row: AlertRule) {
  testRow.value = row
  testSampleText.value = ''
  testResult.value = null
  testVisible.value = true
}

async function runTest() {
  if (!testRow.value) return
  testLoading.value = true
  try {
    const body: Dict = { rule_id: testRow.value.id }
    if (testSampleText.value.trim()) body.sample_event = parseJsonInput(testSampleText.value, '样本事件')
    testResult.value = await testAlertRule(body)
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    testLoading.value = false
  }
}

function conditionsSummary(row: AlertRule) {
  const c = asObject(row.conditions)
  const parts: string[] = []
  if (row.mode === 'COUNT') parts.push(`窗口 ${c.window_seconds ?? 300}s 内次数 >= ${c.threshold ?? 5}`)
  else parts.push(`单事件 min_count>=${c.min_count ?? 1}`)
  if (Array.isArray(c.reasons) && c.reasons.length) parts.push(`reason: ${c.reasons.join(',')}`)
  if (c.reason_regex) parts.push(`regex: ${c.reason_regex}`)
  if (c.message_regex) parts.push(`msg: ${c.message_regex}`)
  return parts.join(' · ')
}
</script>

<template>
  <div>
    <div class="obs-toolbar">
      <div class="obs-toolbar-left">
        <el-button type="primary" :loading="evaluating" @click="runEvaluate">立即评估</el-button>
        <span class="obs-muted">系统每 3 秒自动评估启用规则，支持去重、静默与自动恢复</span>
      </div>
      <div class="obs-toolbar-right">
        <el-button :loading="alertLoading || ruleLoading" @click="innerTab === 'records' ? loadAlerts() : loadRules()">
          <el-icon><Refresh /></el-icon>刷新
        </el-button>
      </div>
    </div>

    <el-tabs v-model="innerTab">
      <el-tab-pane label="告警记录" name="records">
        <div class="obs-kpis">
          <div class="obs-kpi"><small>触发中 FIRING</small><b style="color:#c45656">{{ alertSummary.firing }}</b></div>
          <div class="obs-kpi"><small>已恢复 RECOVERED</small><b style="color:#27815f">{{ alertSummary.recovered }}</b></div>
          <div class="obs-kpi"><small>严重 Critical</small><b style="color:#c45656">{{ alertSummary.critical }}</b></div>
          <div class="obs-kpi"><small>警告 Warning</small><b style="color:#b88230">{{ alertSummary.warning }}</b></div>
          <div class="obs-kpi"><small>未确认 Unacked</small><b>{{ alertSummary.unacked }}</b></div>
        </div>

        <div class="obs-filter">
          <el-select v-model="recordFilters.status" clearable placeholder="全部状态" @change="alertPage = 1; loadAlerts()">
            <el-option label="触发中 FIRING" value="FIRING" /><el-option label="已恢复 RECOVERED" value="RECOVERED" />
          </el-select>
          <el-select v-model="recordFilters.severity" clearable placeholder="全部级别" @change="alertPage = 1; loadAlerts()">
            <el-option label="critical" value="critical" /><el-option label="warning" value="warning" /><el-option label="info" value="info" />
          </el-select>
          <el-input v-model="recordFilters.rule_key" clearable placeholder="规则标识 rule_key" @keyup.enter="loadAlerts" />
          <el-select v-model="recordFilters.acknowledged" clearable placeholder="确认状态" @change="loadAlerts">
            <el-option label="未确认" value="false" /><el-option label="已确认" value="true" />
          </el-select>
          <el-input v-model="recordFilters.keyword" clearable placeholder="关键词" class="wide" @keyup.enter="loadAlerts" />
          <el-button type="primary" :loading="alertLoading" @click="alertPage = 1; loadAlerts()">查询</el-button>
        </div>

        <el-table v-loading="alertLoading" :data="alerts" class="data-table" size="small">
          <el-table-column label="级别" width="90">
            <template #default="{ row }"><el-tag size="small" :type="severityTagType(row.severity)">{{ row.severity }}</el-tag></template>
          </el-table-column>
          <el-table-column label="状态" width="105">
            <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag></template>
          </el-table-column>
          <el-table-column label="规则" min-width="175">
            <template #default="{ row }">
              <div class="obs-cell-stack"><b>{{ row.rule_name || row.rule_key }}</b><small>{{ row.rule_key }}</small></div>
            </template>
          </el-table-column>
          <el-table-column label="标签" min-width="175">
            <template #default="{ row }">
              <div class="obs-tag-list">
                <span v-for="(v, k) in Object.fromEntries(Object.entries(asObject(row.labels)).slice(0, 3))" :key="k" class="soft-tag">{{ k }}={{ v }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="摘要" min-width="210" show-overflow-tooltip>
            <template #default="{ row }">{{ asObject(row.annotations).summary || asObject(row.annotations).description || '—' }}</template>
          </el-table-column>
          <el-table-column prop="occurrence_count" label="次数" width="70" />
          <el-table-column label="通知状态" width="105">
            <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.notification_status)">{{ row.notification_status }}</el-tag></template>
          </el-table-column>
          <el-table-column label="触发时间" width="160">
            <template #default="{ row }">{{ formatTime(row.firing_at || row.last_event_time) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="175" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="openDetail(row)">详情</el-button>
              <el-button v-if="!row.acknowledged" link size="small" @click="doAck(row)">确认</el-button>
              <el-button v-if="row.status === 'FIRING'" link type="success" size="small" @click="doResolve(row)">恢复</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="obs-pagination">
          <el-pagination
            v-model:current-page="alertPage"
            v-model:page-size="alertPageSize"
            :total="alertTotal"
            layout="total, prev, pager, next"
            background
            @change="loadAlerts()"
          />
        </div>
      </el-tab-pane>

      <el-tab-pane label="告警规则" name="rules" lazy>
        <div class="obs-filter">
          <el-select v-model="ruleFilters.severity" clearable placeholder="级别" @change="loadRules">
            <el-option label="critical" value="critical" /><el-option label="warning" value="warning" /><el-option label="info" value="info" />
          </el-select>
          <el-select v-model="ruleFilters.enabled" clearable placeholder="启用状态" @change="loadRules">
            <el-option label="已启用" value="true" /><el-option label="已停用" value="false" />
          </el-select>
          <el-input v-model="ruleFilters.keyword" clearable placeholder="名称 / 标识" @keyup.enter="loadRules" />
          <el-button type="primary" @click="loadRules">查询</el-button>
          <div style="flex:1"></div>
          <el-button type="primary" plain @click="openRuleCreate"><el-icon><Plus /></el-icon>新建规则</el-button>
          <el-button :loading="ruleLoading" @click="loadRules"><el-icon><Refresh /></el-icon>刷新</el-button>
        </div>

        <el-table v-loading="ruleLoading" :data="rules" class="data-table" size="small">
          <el-table-column label="规则名称" min-width="200">
            <template #default="{ row }">
              <div class="obs-cell-stack">
                <span><b>{{ row.name }}</b> <el-tag v-if="row.builtin" size="small" type="info">内置</el-tag></span>
                <small class="obs-code-cell">{{ row.rule_key }}</small>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="模式" width="95">
            <template #default="{ row }"><el-tag size="small" :type="row.mode === 'COUNT' ? 'primary' : 'info'">{{ row.mode }}</el-tag></template>
          </el-table-column>
          <el-table-column label="级别" width="90">
            <template #default="{ row }"><el-tag size="small" :type="severityTagType(row.severity)">{{ row.severity }}</el-tag></template>
          </el-table-column>
          <el-table-column label="启用" width="75">
            <template #default="{ row }"><el-switch :model-value="row.enabled" size="small" @change="toggleRule(row, $event)" /></template>
          </el-table-column>
          <el-table-column label="触发条件" min-width="265" show-overflow-tooltip>
            <template #default="{ row }">{{ conditionsSummary(row) }}</template>
          </el-table-column>
          <el-table-column label="通知目标" min-width="155" show-overflow-tooltip>
            <template #default="{ row }">
              <div class="obs-cell-stack"><el-tag size="small" type="info">{{ row.target_type }}</el-tag><small v-if="row.target_url">{{ row.target_url }}</small></div>
            </template>
          </el-table-column>
          <el-table-column label="静默状态" width="100">
            <template #default="{ row }"><el-tag v-if="isSilenced(row)" size="small" type="warning">静默中</el-tag><span v-else class="obs-muted">—</span></template>
          </el-table-column>
          <el-table-column label="操作" width="225" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="openTest(row)">测试</el-button>
              <el-button link type="warning" size="small" @click="openSilence(row)">静默</el-button>
              <el-button link size="small" @click="openRuleEdit(row)">编辑</el-button>
              <el-button link type="danger" size="small" @click="removeRule(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <el-drawer v-model="detailVisible" title="告警详情" size="700px">
      <div v-loading="detailLoading">
        <template v-if="detail">
          <el-descriptions :column="2" border size="small">
            <el-descriptions-item label="规则">{{ detail.rule_name }}</el-descriptions-item>
            <el-descriptions-item label="状态">{{ detail.status }}</el-descriptions-item>
            <el-descriptions-item label="级别">{{ detail.severity }}</el-descriptions-item>
            <el-descriptions-item label="已确认">{{ detail.acknowledged ? `是 (${detail.acknowledged_by || 'operator'})` : '否' }}</el-descriptions-item>
            <el-descriptions-item label="触发时间">{{ formatTime(detail.firing_at) }}</el-descriptions-item>
            <el-descriptions-item label="恢复时间">{{ formatTime(detail.resolved_at) }}</el-descriptions-item>
            <el-descriptions-item label="通知状态">{{ detail.notification_status }}</el-descriptions-item>
            <el-descriptions-item label="出现次数">{{ detail.occurrence_count }}</el-descriptions-item>
          </el-descriptions>
          <div v-if="detail.notify_error" style="margin-top:10px">
            <el-alert :title="`通知错误：${detail.notify_error}`" type="error" :closable="false" />
          </div>
          <div class="obs-section-title">Labels</div>
          <pre class="obs-json">{{ prettyJson(detail.labels) }}</pre>
          <div class="obs-section-title">Annotations</div>
          <pre class="obs-json">{{ prettyJson(detail.annotations) }}</pre>
          <div class="obs-section-title">通知投递记录 deliveries</div>
          <el-table :data="detail.deliveries || []" class="data-table" size="small" max-height="220">
            <el-table-column prop="target_type" label="类型" width="100" />
            <el-table-column prop="target_url" label="目标" min-width="170" show-overflow-tooltip />
            <el-table-column label="结果" width="80">
              <template #default="{ row }"><el-tag size="small" :type="row.ok ? 'success' : 'danger'">{{ row.ok ? '成功' : '失败' }}</el-tag></template>
            </el-table-column>
            <el-table-column prop="status_code" label="HTTP" width="75" />
            <el-table-column prop="error" label="错误" min-width="160" show-overflow-tooltip />
          </el-table>
          <div class="obs-section-title">关联最近事件 recent_events</div>
          <el-table :data="detail.recent_events || []" class="data-table" size="small" max-height="220">
            <el-table-column prop="namespace" label="命名空间" width="110" />
            <el-table-column prop="reason" label="Reason" width="135" />
            <el-table-column prop="involved_name" label="对象" width="145" show-overflow-tooltip />
            <el-table-column prop="message" label="消息" min-width="220" show-overflow-tooltip />
          </el-table>
        </template>
      </div>
    </el-drawer>

    <el-dialog v-model="ruleEditVisible" :title="ruleEditingId ? '编辑告警规则' : '新建告警规则'" width="820px" destroy-on-close>
      <el-form label-width="125px" label-position="left">
        <div class="obs-two-col">
          <el-form-item label="规则标识" required><el-input v-model="ruleForm.rule_key" :disabled="Boolean(ruleEditingId)" placeholder="如 custom-oom" /></el-form-item>
          <el-form-item label="规则名称" required><el-input v-model="ruleForm.name" /></el-form-item>
          <el-form-item label="模式">
            <el-select v-model="ruleForm.mode">
              <el-option label="SINGLE（单事件触发）" value="SINGLE" />
              <el-option label="COUNT（窗口计数阈值）" value="COUNT" />
            </el-select>
          </el-form-item>
          <el-form-item label="严重级别">
            <el-select v-model="ruleForm.severity">
              <el-option label="critical" value="critical" /><el-option label="warning" value="warning" /><el-option label="info" value="info" />
            </el-select>
          </el-form-item>
          <el-form-item label="启用"><el-switch v-model="ruleForm.enabled" /></el-form-item>
          <el-form-item label="去重窗口(秒)"><el-input-number v-model="ruleForm.dedupe_window_seconds" :min="0" :max="86400" /></el-form-item>
        </div>

        <div class="obs-section-title">匹配条件 conditions</div>
        <div class="obs-two-col">
          <el-form-item label="命名空间"><el-input v-model="ruleForm.namespaces" placeholder="逗号分隔，空为不限" /></el-form-item>
          <el-form-item label="事件类型">
            <el-select v-model="ruleForm.types" multiple placeholder="类型">
              <el-option label="Normal" value="Normal" /><el-option label="Warning" value="Warning" />
            </el-select>
          </el-form-item>
          <el-form-item label="事件分类">
            <el-select v-model="ruleForm.categories" multiple placeholder="全部">
              <el-option v-for="c in EVENT_CATEGORIES" :key="c.value" :label="c.label" :value="c.value" />
            </el-select>
          </el-form-item>
          <el-form-item label="Reason 列表"><el-input v-model="ruleForm.reasons" placeholder="逗号分隔，如 BackOff,Killing" /></el-form-item>
          <el-form-item label="Reason 正则"><el-input v-model="ruleForm.reason_regex" placeholder="如 OOM|OutOfMemory" /></el-form-item>
          <el-form-item label="Message 正则"><el-input v-model="ruleForm.message_regex" /></el-form-item>
          <el-form-item label="对象 Kind"><el-input v-model="ruleForm.involved_kinds" placeholder="逗号分隔，如 Pod,Node" /></el-form-item>
          <el-form-item label="工作负载"><el-input v-model="ruleForm.workload_names" placeholder="逗号分隔" /></el-form-item>
          <el-form-item label="Pod 名称"><el-input v-model="ruleForm.pod_names" placeholder="逗号分隔" /></el-form-item>
          <el-form-item label="分组维度 group_by">
            <el-select v-model="ruleForm.group_by" multiple placeholder="group_by">
              <el-option v-for="g in ['namespace', 'reason', 'involved_kind', 'involved_name', 'pod_name', 'workload_name', 'node_name', 'category']" :key="g" :label="g" :value="g" />
            </el-select>
          </el-form-item>
          <el-form-item label="最小匹配条数"><el-input-number v-model="ruleForm.min_count" :min="1" :max="100000" /></el-form-item>
          <el-form-item label="计数阈值 threshold"><el-input-number v-model="ruleForm.threshold" :min="1" :max="100000" /></el-form-item>
          <el-form-item label="统计窗口(秒)"><el-input-number v-model="ruleForm.window_seconds" :min="30" :max="86400" /></el-form-item>
          <el-form-item label="持续时长 for(秒)"><el-input-number v-model="ruleForm.for_seconds" :min="0" :max="86400" /></el-form-item>
          <el-form-item label="恢复等待(秒)"><el-input-number v-model="ruleForm.recover_seconds" :min="0" :max="86400" /></el-form-item>
        </div>

        <div class="obs-section-title">通知渠道</div>
        <div class="obs-two-col">
          <el-form-item label="目标类型">
            <el-select v-model="ruleForm.target_type">
              <el-option label="本地告警中心 local" value="local" />
              <el-option label="Alertmanager" value="alertmanager" />
              <el-option label="Webhook" value="webhook" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="ruleForm.target_type !== 'local'" label="目标 URL" required>
            <el-input v-model="ruleForm.target_url" placeholder="http://alertmanager:9093 或 https://..." />
          </el-form-item>
        </div>
        <el-form-item v-if="ruleForm.target_type !== 'local'" label="请求头 JSON">
          <el-input v-model="ruleForm.target_headers_text" type="textarea" :rows="3" placeholder='{"Content-Type":"application/json"}' />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="ruleEditVisible = false">取消</el-button>
        <el-button type="primary" :loading="ruleEditSaving" @click="saveRule">保存规则</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="silenceVisible" :title="`静默规则 · ${silenceRow?.name || ''}`" width="450px">
      <el-select v-model="silenceSeconds" style="width:100%">
        <el-option label="解除静默（立即恢复通知）" :value="0" />
        <el-option label="静默 30 分钟" :value="1800" />
        <el-option label="静默 1 小时" :value="3600" />
        <el-option label="静默 2 小时" :value="7200" />
        <el-option label="静默 24 小时" :value="86400" />
      </el-select>
      <template #footer>
        <el-button @click="silenceVisible = false">取消</el-button>
        <el-button type="primary" :loading="silenceSaving" @click="submitSilence">确认</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="testVisible" :title="`测试规则 · ${testRow?.name || ''}`" width="780px">
      <div class="obs-section-title" style="margin-top:0">离线样本事件（可选，留空则查库统计窗口内事件）</div>
      <el-input v-model="testSampleText" type="textarea" :rows="4" placeholder='{"namespace":"default","type":"Warning","reason":"OOMKilling","message":"Out of memory","involved_kind":"Pod"}' />
      <el-button type="primary" :loading="testLoading" style="margin-bottom:12px" @click="runTest">执行测试</el-button>
      <template v-if="testResult">
        <div class="obs-tag-list" style="margin-bottom:10px">
          <el-tag :type="testResult.valid ? 'success' : 'danger'">{{ testResult.valid ? '规则有效' : '规则无效' }}</el-tag>
          <el-tag type="info">匹配分组：{{ testResult.matched_count ?? (testResult.groups || []).length }}</el-tag>
          <el-tag :type="testResult.would_fire ? 'danger' : 'info'">{{ testResult.would_fire ? '满足触发条件' : '暂不触发' }}</el-tag>
        </div>
        <el-table :data="testResult.groups || []" class="data-table" size="small" max-height="220">
          <el-table-column prop="group_key" label="分组键" min-width="180" show-overflow-tooltip />
          <el-table-column prop="match_count" label="匹配条数" width="100" />
          <el-table-column label="分组标签" min-width="200">
            <template #default="{ row }"><span class="obs-mono">{{ JSON.stringify(row.labels || {}) }}</span></template>
          </el-table-column>
        </el-table>
        <div class="obs-section-title">通知载荷预览</div>
        <pre class="obs-json">{{ prettyJson(testResult.target_preview || {}) }}</pre>
      </template>
    </el-dialog>
  </div>
</template>
