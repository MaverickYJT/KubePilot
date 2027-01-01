<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus, Refresh, Upload } from '@element-plus/icons-vue'
import {
  createStrategyMapping,
  createStrategyTemplate,
  createStrategyTemplateDraft,
  deleteStrategyMapping,
  enableStrategyMapping,
  exportStrategyTemplate,
  fetchStrategyBindings,
  fetchStrategyMappings,
  fetchStrategyTemplates,
  importStrategyTemplate,
  publishStrategyTemplate,
  reconcileStrategyBindings,
  syncStrategyBinding,
  unbindStrategyBinding,
  updateStrategyMapping,
  updateStrategyTemplate,
  upgradeStrategyBindings,
} from '../../api/f2'
import { errorMessage } from '../../api/http'
import type { Dict, StrategyBinding, StrategyMapping, StrategyTemplate } from '../../types/observability'
import { asArray, confirmAction, downloadJson, parseJsonInput, prettyJson, shortDigest, statusTagType } from '../../utils/observability'

const innerTab = ref('templates')

// --- Templates ---
const tplFilters = reactive({ component_type: '', status: '' })
const templates = ref<StrategyTemplate[]>([])
const allTemplates = ref<StrategyTemplate[]>([])
const tplTotal = ref(0)
const tplLoading = ref(false)
const tplPage = ref(1)

const tplEditVisible = ref(false)
const tplEditSaving = ref(false)
const tplEditingId = ref<number | null>(null)
const tplForm = reactive({
  template_key: '',
  name: '',
  component_type: '*',
  scrape_text: '{}',
  alert_text: '{}',
  metrics_text: '[]',
})

const tplImportVisible = ref(false)
const tplImportText = ref('')
const tplImportSaving = ref(false)

const tplDetailVisible = ref(false)
const tplDetailRow = ref<StrategyTemplate | null>(null)

async function loadTemplates() {
  tplLoading.value = true
  try {
    const res = await fetchStrategyTemplates({
      component_type: tplFilters.component_type || undefined,
      status: tplFilters.status || undefined,
      page: tplPage.value,
      page_size: 20,
    })
    templates.value = res.items || []
    tplTotal.value = res.total || 0
  } catch (reason) {
    ElMessage.error(`加载策略模板失败：${errorMessage(reason)}`)
  } finally {
    tplLoading.value = false
  }
}

async function loadAllTemplates() {
  try {
    const res = await fetchStrategyTemplates({})
    allTemplates.value = res.items || []
  } catch { /* optional */ }
}

const templateNameById = computed(() => {
  const map: Record<number, string> = {}
  for (const t of allTemplates.value) map[t.id] = `${t.name || t.template_key} (v${t.version})`
  return map
})

function openTplCreate() {
  tplEditingId.value = null
  Object.assign(tplForm, { template_key: '', name: '', component_type: '*', scrape_text: '{}', alert_text: '{}', metrics_text: '[]' })
  tplEditVisible.value = true
}

function openTplEdit(row: StrategyTemplate) {
  tplEditingId.value = row.id
  Object.assign(tplForm, {
    template_key: row.template_key,
    name: row.name,
    component_type: row.component_type || '*',
    scrape_text: prettyJson(row.scrape_config || {}),
    alert_text: prettyJson(row.alert_config || {}),
    metrics_text: prettyJson(asArray(row.metric_definitions)),
  })
  tplEditVisible.value = true
}

async function saveTpl(publish: boolean) {
  if (!tplForm.name.trim()) {
    ElMessage.warning('请填写模板名称')
    return
  }
  if (!tplEditingId.value && !tplForm.template_key.trim()) {
    ElMessage.warning('请填写模板标识')
    return
  }
  tplEditSaving.value = true
  try {
    const body: Dict = {
      template_key: tplForm.template_key.trim() || undefined,
      name: tplForm.name.trim(),
      component_type: tplForm.component_type || '*',
      scrape_config: parseJsonInput<Dict>(tplForm.scrape_text, '采集配置', {}),
      alert_config: parseJsonInput<Dict>(tplForm.alert_text, '告警配置', {}),
      metric_definitions: parseJsonInput<Dict[]>(tplForm.metrics_text, '指标定义', []),
    }
    let id = tplEditingId.value
    if (id) await updateStrategyTemplate(id, body)
    else id = Number((await createStrategyTemplate(body)).id)
    if (publish && id) await publishStrategyTemplate(id)
    ElMessage.success(publish ? '模板已保存并发布' : '模板草稿已保存')
    tplEditVisible.value = false
    await Promise.all([loadTemplates(), loadAllTemplates()])
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    tplEditSaving.value = false
  }
}

async function newTplDraft(row: StrategyTemplate) {
  try {
    const d = await createStrategyTemplateDraft(row.id, {})
    ElMessage.success(`已创建草稿版本 v${d.version ?? ''}`)
    await loadTemplates()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function publishTpl(row: StrategyTemplate) {
  if (!(await confirmAction(`确认发布策略模板 ${row.template_key} v${row.version}？`, '发布策略模板'))) return
  try {
    await publishStrategyTemplate(row.id)
    ElMessage.success('模板已发布')
    await Promise.all([loadTemplates(), loadAllTemplates()])
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function exportTpl(row: StrategyTemplate) {
  try {
    const data = await exportStrategyTemplate(row.id)
    downloadJson(data, `${row.template_key}-v${row.version}.json`)
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function submitTplImport() {
  tplImportSaving.value = true
  try {
    await importStrategyTemplate(parseJsonInput(tplImportText.value, '导入模板 JSON'))
    ElMessage.success('模板导入成功')
    tplImportVisible.value = false
    tplImportText.value = ''
    await loadTemplates()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    tplImportSaving.value = false
  }
}

// --- Mappings ---
const mappings = ref<StrategyMapping[]>([])
const mapLoading = ref(false)
const mapEditVisible = ref(false)
const mapEditSaving = ref(false)
const mapEditingId = ref<number | null>(null)
const mapForm = reactive({
  mapping_key: '',
  name: '',
  app_type: '',
  framework_regex: '',
  version_regex: '',
  priority: 100,
  enabled: true,
  strategy_template_id: undefined as number | undefined,
  params_text: '{}',
})

async function loadMappings() {
  mapLoading.value = true
  try {
    const res = await fetchStrategyMappings({})
    mappings.value = res.items || []
  } catch (reason) {
    ElMessage.error(`加载策略映射失败：${errorMessage(reason)}`)
  } finally {
    mapLoading.value = false
  }
}

function openMapCreate() {
  mapEditingId.value = null
  Object.assign(mapForm, {
    mapping_key: '',
    name: '',
    app_type: '',
    framework_regex: '',
    version_regex: '',
    priority: 100,
    enabled: true,
    strategy_template_id: undefined,
    params_text: '{}',
  })
  mapEditVisible.value = true
}

function openMapEdit(row: StrategyMapping) {
  mapEditingId.value = row.id
  Object.assign(mapForm, {
    mapping_key: row.mapping_key,
    name: row.name,
    app_type: row.app_type,
    framework_regex: row.framework_regex || '',
    version_regex: row.version_regex || '',
    priority: Number(row.priority ?? 100),
    enabled: row.enabled !== false,
    strategy_template_id: row.strategy_template_id,
    params_text: prettyJson(row.params || {}),
  })
  mapEditVisible.value = true
}

async function saveMap() {
  if (!mapForm.mapping_key.trim() || !mapForm.name.trim() || !mapForm.strategy_template_id) {
    ElMessage.warning('请填写映射标识、名称并选择策略模板')
    return
  }
  mapEditSaving.value = true
  try {
    const body: Dict = {
      mapping_key: mapForm.mapping_key.trim(),
      name: mapForm.name.trim(),
      app_type: mapForm.app_type.trim() || '*',
      framework_regex: mapForm.framework_regex || undefined,
      version_regex: mapForm.version_regex || undefined,
      priority: mapForm.priority,
      enabled: mapForm.enabled,
      strategy_template_id: mapForm.strategy_template_id,
      params: parseJsonInput<Dict>(mapForm.params_text, '映射参数', {}),
    }
    if (mapEditingId.value) await updateStrategyMapping(mapEditingId.value, body)
    else await createStrategyMapping(body)
    ElMessage.success('策略映射已保存（仅影响新绑定或显式升级）')
    mapEditVisible.value = false
    await loadMappings()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    mapEditSaving.value = false
  }
}

async function toggleMap(row: StrategyMapping, val: string | number | boolean) {
  try {
    await enableStrategyMapping(row.id, Boolean(val))
    await loadMappings()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
    await loadMappings()
  }
}

async function removeMap(row: StrategyMapping) {
  if (!(await confirmAction(`确认删除策略映射 ${row.mapping_key}？`, '删除映射'))) return
  try {
    await deleteStrategyMapping(row.id)
    ElMessage.success('映射已删除')
    await loadMappings()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

// --- Bindings ---
const bindFilters = reactive({ namespace: '', status: '', pod_name: '' })
const bindings = ref<StrategyBinding[]>([])
const bindTotal = ref(0)
const bindLoading = ref(false)
const bindPage = ref(1)
const reconciling = ref(false)

const upgradeVisible = ref(false)
const upgradeSaving = ref(false)
const upgradeForm = reactive({ namespace: '', app_type: '', strategy_template_id: undefined as number | undefined })

const specVisible = ref(false)
const specRow = ref<StrategyBinding | null>(null)

const publishedTemplates = computed(() => allTemplates.value.filter((t) => t.status === 'PUBLISHED'))

const digestState = (row: StrategyBinding) => {
  if (!row.desired_digest || !row.applied_digest) return { label: '未比对', type: 'info' as const }
  return row.desired_digest === row.applied_digest
    ? { label: '一致', type: 'success' as const }
    : { label: '漂移', type: 'warning' as const }
}

async function loadBindings() {
  bindLoading.value = true
  try {
    const res = await fetchStrategyBindings({ ...bindFilters, page: bindPage.value, page_size: 20 })
    bindings.value = res.items || []
    bindTotal.value = res.total || 0
  } catch (reason) {
    ElMessage.error(`加载绑定失败：${errorMessage(reason)}`)
  } finally {
    bindLoading.value = false
  }
}

async function runReconcile() {
  reconciling.value = true
  try {
    const res = await reconcileStrategyBindings({ namespace: bindFilters.namespace || undefined })
    ElMessage.success(`对账完成：新建 ${res.created ?? 0}，更新 ${res.updated ?? 0}，未变 ${res.unchanged ?? 0}，清理 ${res.deleted ?? 0}，失败 ${res.failed ?? 0}`)
    await loadBindings()
  } catch (reason) {
    ElMessage.error(`对账失败：${errorMessage(reason)}`)
  } finally {
    reconciling.value = false
  }
}

async function submitUpgrade() {
  if (!upgradeForm.strategy_template_id) {
    ElMessage.warning('请选择要升级到的已发布策略模板')
    return
  }
  upgradeSaving.value = true
  try {
    const res = await upgradeStrategyBindings({
      namespace: upgradeForm.namespace || undefined,
      app_type: upgradeForm.app_type || undefined,
      strategy_template_id: upgradeForm.strategy_template_id,
    })
    ElMessage.success(`显式升级完成：${JSON.stringify(res)}`)
    upgradeVisible.value = false
    await loadBindings()
  } catch (reason) {
    ElMessage.error(`升级失败：${errorMessage(reason)}`)
  } finally {
    upgradeSaving.value = false
  }
}

async function syncOne(row: StrategyBinding) {
  try {
    await syncStrategyBinding(row.id)
    ElMessage.success('已同步该绑定')
    await loadBindings()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function unbindOne(row: StrategyBinding) {
  if (!(await confirmAction(`确认解绑 ${row.namespace}/${row.pod_name} 的监控？对应 PodMonitor 将被清理（下次对账若画像仍匹配会重新绑定）。`, '解绑确认'))) return
  try {
    await unbindStrategyBinding(row.id)
    ElMessage.success('已解绑')
    await loadBindings()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

function handleTabChange(name: string | number) {
  if (name === 'templates') loadTemplates()
  if (name === 'mappings') { loadMappings(); loadAllTemplates() }
  if (name === 'bindings') loadBindings()
}

onMounted(() => {
  loadTemplates()
  loadAllTemplates()
})
</script>

<template>
  <div>
    <el-tabs v-model="innerTab" @tab-change="handleTabChange">
      <el-tab-pane label="策略模板" name="templates">
        <div class="obs-filter">
          <el-input v-model="tplFilters.component_type" clearable placeholder="组件类型（* / JAVA 等）" @keyup.enter="loadTemplates" />
          <el-select v-model="tplFilters.status" clearable placeholder="全部状态" @change="loadTemplates">
            <el-option label="草稿 DRAFT" value="DRAFT" />
            <el-option label="已发布 PUBLISHED" value="PUBLISHED" />
          </el-select>
          <el-button type="primary" @click="loadTemplates">查询</el-button>
          <div style="flex:1"></div>
          <el-button type="primary" plain @click="openTplCreate"><el-icon><Plus /></el-icon>新建模板</el-button>
          <el-button @click="tplImportVisible = true"><el-icon><Upload /></el-icon>导入模板</el-button>
          <el-button :loading="tplLoading" @click="loadTemplates"><el-icon><Refresh /></el-icon>刷新</el-button>
        </div>
        <el-table v-loading="tplLoading" :data="templates" class="data-table" size="small">
          <el-table-column label="模板标识" min-width="170">
            <template #default="{ row }">
              <div class="obs-cell-stack"><span class="obs-code-cell">{{ row.template_key }}</span><small>v{{ row.version }}</small></div>
            </template>
          </el-table-column>
          <el-table-column prop="name" label="名称" min-width="155" show-overflow-tooltip />
          <el-table-column prop="component_type" label="组件类型" width="115" />
          <el-table-column label="指标定义数" width="95">
            <template #default="{ row }">{{ asArray(row.metric_definitions).length }}</template>
          </el-table-column>
          <el-table-column label="状态" width="110">
            <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag></template>
          </el-table-column>
          <el-table-column label="来源" width="75">
            <template #default="{ row }"><el-tag v-if="row.builtin" size="small" type="info">内置</el-tag><span v-else class="obs-muted">自定义</span></template>
          </el-table-column>
          <el-table-column label="Digest" width="100">
            <template #default="{ row }"><span class="obs-mono">{{ shortDigest(row.digest) }}</span></template>
          </el-table-column>
          <el-table-column label="操作" width="305" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="tplDetailRow = row; tplDetailVisible = true">详情</el-button>
              <el-button v-if="row.status === 'DRAFT'" link type="primary" size="small" @click="openTplEdit(row)">编辑</el-button>
              <el-button v-if="row.status === 'DRAFT'" link type="success" size="small" @click="publishTpl(row)">发布</el-button>
              <el-button link size="small" @click="newTplDraft(row)">草稿版本</el-button>
              <el-button link size="small" @click="exportTpl(row)">导出</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="obs-pagination">
          <el-pagination v-model:current-page="tplPage" :total="tplTotal" layout="total, prev, pager, next" background @current-change="loadTemplates" />
        </div>
      </el-tab-pane>

      <el-tab-pane label="策略映射" name="mappings" lazy>
        <div class="obs-toolbar">
          <span class="obs-muted">按 app_type + 框架/版本正则与优先级匹配策略模板；修改映射不会自动改动已存在绑定版本</span>
          <div class="obs-toolbar-right">
            <el-button type="primary" plain @click="openMapCreate"><el-icon><Plus /></el-icon>新建映射</el-button>
            <el-button :loading="mapLoading" @click="loadMappings"><el-icon><Refresh /></el-icon>刷新</el-button>
          </div>
        </div>
        <el-table v-loading="mapLoading" :data="mappings" class="data-table" size="small">
          <el-table-column prop="mapping_key" label="映射标识" min-width="155">
            <template #default="{ row }"><span class="obs-code-cell">{{ row.mapping_key }}</span></template>
          </el-table-column>
          <el-table-column prop="name" label="名称" min-width="135" show-overflow-tooltip />
          <el-table-column prop="app_type" label="应用类型" width="95" />
          <el-table-column prop="framework_regex" label="框架正则" min-width="130" show-overflow-tooltip>
            <template #default="{ row }">{{ row.framework_regex || '—' }}</template>
          </el-table-column>
          <el-table-column prop="version_regex" label="版本正则" min-width="110" show-overflow-tooltip>
            <template #default="{ row }">{{ row.version_regex || '—' }}</template>
          </el-table-column>
          <el-table-column prop="priority" label="优先级" width="80" />
          <el-table-column label="策略模板" min-width="175" show-overflow-tooltip>
            <template #default="{ row }">{{ templateNameById[row.strategy_template_id] || `#${row.strategy_template_id}` }}</template>
          </el-table-column>
          <el-table-column label="启用" width="80">
            <template #default="{ row }">
              <el-switch :model-value="row.enabled" size="small" @change="toggleMap(row, $event)" />
            </template>
          </el-table-column>
          <el-table-column label="操作" width="130" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="openMapEdit(row)">编辑</el-button>
              <el-button link type="danger" size="small" @click="removeMap(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="Pod 监控绑定" name="bindings" lazy>
        <div class="obs-filter">
          <el-input v-model="bindFilters.namespace" clearable placeholder="命名空间" @keyup.enter="loadBindings" />
          <el-input v-model="bindFilters.status" clearable placeholder="状态（BOUND/ERROR 等）" @keyup.enter="loadBindings" />
          <el-input v-model="bindFilters.pod_name" clearable placeholder="Pod 名称" @keyup.enter="loadBindings" />
          <el-button type="primary" @click="bindPage = 1; loadBindings()">查询</el-button>
          <div style="flex:1"></div>
          <el-button type="primary" plain :loading="reconciling" @click="runReconcile">立即对账</el-button>
          <el-button @click="upgradeVisible = true">显式升级</el-button>
          <el-button :loading="bindLoading" @click="loadBindings"><el-icon><Refresh /></el-icon>刷新</el-button>
        </div>
        <el-table v-loading="bindLoading" :data="bindings" class="data-table" size="small">
          <el-table-column label="Pod" min-width="200">
            <template #default="{ row }">
              <div class="obs-cell-stack">
                <b>{{ row.pod_name }}</b>
                <small><span class="namespace-tag">{{ row.namespace }}</span></small>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="绑定策略版本" min-width="165">
            <template #default="{ row }">{{ row.strategy_template_key || '—' }} <span class="obs-muted">v{{ row.strategy_version }}</span></template>
          </el-table-column>
          <el-table-column prop="monitor_name" label="PodMonitor 名称" min-width="220">
            <template #default="{ row }"><span class="obs-mono">{{ row.monitor_name }}</span></template>
          </el-table-column>
          <el-table-column label="状态" width="105">
            <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag></template>
          </el-table-column>
          <el-table-column label="摘要" width="90">
            <template #default="{ row }"><el-tag size="small" :type="digestState(row).type">{{ digestState(row).label }}</el-tag></template>
          </el-table-column>
          <el-table-column label="CMDB 同步" width="105">
            <template #default="{ row }"><el-tag size="small" type="info">{{ row.cmdb_sync_status || '—' }}</el-tag></template>
          </el-table-column>
          <el-table-column label="最近错误" min-width="150" show-overflow-tooltip>
            <template #default="{ row }">{{ row.last_error || '—' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="165" fixed="right">
            <template #default="{ row }">
              <el-button link type="success" size="small" @click="syncOne(row)">同步</el-button>
              <el-button link size="small" @click="specRow = row; specVisible = true">配置</el-button>
              <el-button link type="danger" size="small" @click="unbindOne(row)">解绑</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="obs-pagination">
          <el-pagination v-model:current-page="bindPage" :total="bindTotal" layout="total, prev, pager, next" background @current-change="loadBindings" />
        </div>
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="tplEditVisible" :title="tplEditingId ? '编辑策略模板草稿' : '新建策略模板'" width="800px" destroy-on-close>
      <el-form label-width="120px" label-position="left">
        <div class="obs-two-col">
          <el-form-item label="模板标识" required><el-input v-model="tplForm.template_key" :disabled="Boolean(tplEditingId)" /></el-form-item>
          <el-form-item label="模板名称" required><el-input v-model="tplForm.name" /></el-form-item>
          <el-form-item label="组件类型"><el-input v-model="tplForm.component_type" placeholder="*" /></el-form-item>
        </div>
        <el-form-item label="采集配置 JSON">
          <el-input v-model="tplForm.scrape_text" type="textarea" :rows="3" placeholder='{"path":"/metrics","port":8080,"interval":"30s","timeout":"10s","scheme":"http"}' />
        </el-form-item>
        <el-form-item label="指标定义 JSON">
          <el-input v-model="tplForm.metrics_text" type="textarea" :rows="6" placeholder='[{"code":"jvm_memory_used","title":"JVM 内存","unit":"bytes","promql_template":"sum(jvm_memory_used_bytes{selector})"}]' />
        </el-form-item>
        <el-form-item label="告警配置 JSON">
          <el-input v-model="tplForm.alert_text" type="textarea" :rows="3" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="tplEditVisible = false">取消</el-button>
        <el-button :loading="tplEditSaving" @click="saveTpl(false)">保存草稿</el-button>
        <el-button type="primary" :loading="tplEditSaving" @click="saveTpl(true)">保存并发布</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="tplImportVisible" title="导入策略模板 JSON" width="680px">
      <el-input v-model="tplImportText" type="textarea" :rows="12" />
      <template #footer>
        <el-button @click="tplImportVisible = false">取消</el-button>
        <el-button type="primary" :loading="tplImportSaving" @click="submitTplImport">导入</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="tplDetailVisible" :title="`策略模板详情 · ${tplDetailRow?.template_key || ''}`" size="680px">
      <template v-if="tplDetailRow">
        <div class="obs-section-title">指标定义 metric_definitions</div>
        <el-table :data="asArray(tplDetailRow.metric_definitions)" class="data-table" size="small" max-height="320">
          <el-table-column prop="code" label="编码" width="155" />
          <el-table-column prop="title" label="名称" width="120" />
          <el-table-column prop="unit" label="单位" width="80" />
          <el-table-column prop="promql_template" label="PromQL 模板" min-width="260" show-overflow-tooltip />
        </el-table>
        <div class="obs-section-title">采集配置 scrape_config</div>
        <pre class="obs-json">{{ prettyJson(tplDetailRow.scrape_config || {}) }}</pre>
        <div class="obs-section-title">告警配置 alert_config</div>
        <pre class="obs-json">{{ prettyJson(tplDetailRow.alert_config || {}) }}</pre>
      </template>
    </el-drawer>

    <el-dialog v-model="mapEditVisible" :title="mapEditingId ? '编辑策略映射' : '新建策略映射'" width="620px" destroy-on-close>
      <el-form label-width="120px" label-position="left">
        <div class="obs-two-col">
          <el-form-item label="映射标识" required><el-input v-model="mapForm.mapping_key" :disabled="Boolean(mapEditingId)" /></el-form-item>
          <el-form-item label="名称" required><el-input v-model="mapForm.name" /></el-form-item>
          <el-form-item label="应用类型"><el-input v-model="mapForm.app_type" placeholder="如 SPRING / JAVA" /></el-form-item>
          <el-form-item label="优先级"><el-input-number v-model="mapForm.priority" :min="0" :max="10000" /></el-form-item>
          <el-form-item label="框架正则"><el-input v-model="mapForm.framework_regex" placeholder="如 spring-boot" /></el-form-item>
          <el-form-item label="版本正则"><el-input v-model="mapForm.version_regex" placeholder="如 ^3\." /></el-form-item>
        </div>
        <el-form-item label="策略模板" required>
          <el-select v-model="mapForm.strategy_template_id" filterable style="width:100%">
            <el-option
              v-for="t in allTemplates"
              :key="t.id"
              :label="`${t.name} (${t.template_key} v${t.version}, ${t.status})`"
              :value="t.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="启用"><el-switch v-model="mapForm.enabled" /></el-form-item>
        <el-form-item label="参数 JSON"><el-input v-model="mapForm.params_text" type="textarea" :rows="3" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="mapEditVisible = false">取消</el-button>
        <el-button type="primary" :loading="mapEditSaving" @click="saveMap">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="upgradeVisible" title="显式升级策略绑定" width="540px">
      <el-alert type="info" :closable="false" show-icon style="margin-bottom:12px" title="仅对匹配条件的现有绑定升级策略模板版本，不影响未匹配的绑定。" />
      <el-form label-width="120px" label-position="left">
        <el-form-item label="命名空间"><el-input v-model="upgradeForm.namespace" placeholder="可选，留空为全部" /></el-form-item>
        <el-form-item label="应用类型"><el-input v-model="upgradeForm.app_type" placeholder="可选，如 SPRING" /></el-form-item>
        <el-form-item label="目标策略模板" required>
          <el-select v-model="upgradeForm.strategy_template_id" style="width:100%">
            <el-option v-for="t in publishedTemplates" :key="t.id" :label="`${t.name} (${t.template_key} v${t.version})`" :value="t.id" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="upgradeVisible = false">取消</el-button>
        <el-button type="primary" :loading="upgradeSaving" @click="submitUpgrade">确认升级</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="specVisible" title="PodMonitor 渲染配置快照" width="760px">
      <pre class="obs-json" style="max-height:520px">{{ prettyJson(specRow?.rendered_spec || {}) }}</pre>
    </el-dialog>
  </div>
</template>
