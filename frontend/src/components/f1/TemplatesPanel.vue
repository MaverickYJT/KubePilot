<script setup lang="ts">
import { onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus, Refresh, Upload } from '@element-plus/icons-vue'
import {
  bindMetricTemplate,
  createMetricTemplate,
  createMetricTemplateDraft,
  exportMetricTemplate,
  fetchMetricCodes,
  fetchMetricTemplates,
  importMetricTemplate,
  previewMetricTemplate,
  previewMetricTemplateById,
  publishMetricTemplate,
  updateMetricTemplate,
} from '../../api/f1'
import { cleanParams } from '../../api/observability'
import { errorMessage } from '../../api/http'
import type { Dict, MetricTemplate, TemplatePreview } from '../../types/observability'
import { COMPONENT_TYPES, asArray, confirmAction, downloadJson, parseJsonInput, prettyJson, shortDigest, statusTagType } from '../../utils/observability'

const emit = defineEmits<{ 'go-bindings': [] }>()

const filters = reactive({ component_type: '', status: '' })
const rows = ref<MetricTemplate[]>([])
const total = ref(0)
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)
const metricCodeOptions = ref<string[]>([])

const editVisible = ref(false)
const editSaving = ref(false)
const editingId = ref<number | null>(null)
const editForm = reactive({
  template_key: '',
  component_type: 'kube-apiserver',
  name: '',
  description: '',
  metrics: [] as string[],
  allow_unmapped: false,
  publish: false,
  port: undefined as number | undefined,
  port_name: '',
  scheme: 'http',
  metrics_path: '/metrics',
  interval: '30s',
  timeout: '10s',
  insecure_skip_verify: false,
  server_name: '',
  ca_file: '',
  bearer_token_file: '',
})

const previewVisible = ref(false)
const previewLoading = ref(false)
const previewData = ref<TemplatePreview | null>(null)
const previewRow = ref<MetricTemplate | null>(null)
const previewDryRun = ref(false)

const importVisible = ref(false)
const importText = ref('')
const importSaving = ref(false)

const bindVisible = ref(false)
const bindSaving = ref(false)
const bindRow = ref<MetricTemplate | null>(null)
const bindParamsText = ref('{}')

async function load() {
  loading.value = true
  try {
    const res = await fetchMetricTemplates({
      component_type: filters.component_type || undefined,
      status: filters.status || undefined,
      page: page.value,
      page_size: pageSize.value,
    })
    rows.value = res.items || []
    total.value = res.total || 0
  } catch (reason) {
    ElMessage.error(`加载采集模板失败：${errorMessage(reason)}`)
  } finally {
    loading.value = false
  }
}

async function loadMetricCodes() {
  try {
    const res = await fetchMetricCodes({ component_type: editForm.component_type || undefined })
    metricCodeOptions.value = (res.items || []).map((item) => item.code)
  } catch { /* optional */ }
}

watch(() => editForm.component_type, () => {
  if (editVisible.value) loadMetricCodes()
})

function search() {
  page.value = 1
  load()
}

function metricCount(row: MetricTemplate) {
  const list = asArray(row.metrics)
  return list.length || Number(row.metric_count || 0)
}

function openCreate() {
  editingId.value = null
  Object.assign(editForm, {
    template_key: '',
    component_type: 'kube-apiserver',
    name: '',
    description: '',
    metrics: [],
    allow_unmapped: false,
    publish: false,
    port: undefined,
    port_name: '',
    scheme: 'http',
    metrics_path: '/metrics',
    interval: '30s',
    timeout: '10s',
    insecure_skip_verify: false,
    server_name: '',
    ca_file: '',
    bearer_token_file: '',
  })
  loadMetricCodes()
  editVisible.value = true
}

function openEdit(row: MetricTemplate) {
  editingId.value = row.id
  const params = row.params || {}
  Object.assign(editForm, {
    template_key: row.template_key,
    component_type: row.component_type,
    name: row.name,
    description: row.description || '',
    metrics: asArray<string>(row.metrics),
    allow_unmapped: Boolean(row.allow_unmapped),
    publish: false,
    port: params.port !== undefined ? Number(params.port) : undefined,
    port_name: params.port_name || '',
    scheme: params.scheme || 'http',
    metrics_path: params.metrics_path || '/metrics',
    interval: params.interval || '30s',
    timeout: params.timeout || '10s',
    insecure_skip_verify: Boolean(params.insecure_skip_verify),
    server_name: params.server_name || '',
    ca_file: params.ca_file || '',
    bearer_token_file: params.bearer_token_file || '',
  })
  loadMetricCodes()
  editVisible.value = true
}

async function saveTemplate() {
  if (!editForm.name.trim() || !editForm.metrics.length) {
    ElMessage.warning('请填写模板名称并至少选择一个指标码')
    return
  }
  if (!editingId.value && !editForm.template_key.trim()) {
    ElMessage.warning('请填写模板标识')
    return
  }
  editSaving.value = true
  try {
    const params = cleanParams({
      port: editForm.port,
      port_name: editForm.port_name || undefined,
      scheme: editForm.scheme || undefined,
      metrics_path: editForm.metrics_path || undefined,
      interval: editForm.interval || undefined,
      timeout: editForm.timeout || undefined,
      insecure_skip_verify: editForm.insecure_skip_verify || undefined,
      server_name: editForm.server_name || undefined,
      ca_file: editForm.ca_file || undefined,
      bearer_token_file: editForm.bearer_token_file || undefined,
    })
    const body: Dict = {
      template_key: editForm.template_key.trim() || undefined,
      component_type: editForm.component_type,
      name: editForm.name.trim(),
      description: editForm.description || undefined,
      metrics: editForm.metrics,
      allow_unmapped: editForm.allow_unmapped,
      params,
    }
    if (editingId.value) {
      await updateMetricTemplate(editingId.value, body)
      ElMessage.success('模板草稿已保存')
    } else {
      body.publish = editForm.publish
      await createMetricTemplate(body)
      ElMessage.success(editForm.publish ? '模板已创建并发布' : '模板草稿已创建')
    }
    editVisible.value = false
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    editSaving.value = false
  }
}

async function publishRow(row: MetricTemplate) {
  if (!(await confirmAction(`确认发布采集模板 ${row.template_key} v${row.version}？发布后将冻结配置与摘要。`, '发布模板'))) return
  try {
    await publishMetricTemplate(row.id)
    ElMessage.success('模板已发布')
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function newDraft(row: MetricTemplate) {
  try {
    const draft = await createMetricTemplateDraft(row.id, {})
    ElMessage.success(`已创建草稿版本 v${draft.version ?? ''}`)
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function exportRow(row: MetricTemplate) {
  try {
    const data = await exportMetricTemplate(row.id)
    downloadJson(data, `${row.template_key}-v${row.version}.json`)
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function openPreview(row: MetricTemplate) {
  previewRow.value = row
  previewDryRun.value = false
  previewVisible.value = true
  await runPreview()
}

async function runPreview() {
  if (!previewRow.value) return
  previewLoading.value = true
  try {
    previewData.value = previewDryRun.value
      ? await previewMetricTemplate({ template_id: previewRow.value.id, apply_dry_run: true })
      : await previewMetricTemplateById(previewRow.value.id)
  } catch (reason) {
    ElMessage.error(`预览失败：${errorMessage(reason)}`)
    previewData.value = null
  } finally {
    previewLoading.value = false
  }
}

function openBind(row: MetricTemplate) {
  bindRow.value = row
  bindParamsText.value = '{}'
  bindVisible.value = true
}

async function submitBind() {
  if (!bindRow.value) return
  bindSaving.value = true
  try {
    const paramsOverride = parseJsonInput<Dict>(bindParamsText.value, '参数覆盖', {})
    await bindMetricTemplate(bindRow.value.id, { params_override: paramsOverride })
    ElMessage.success(`模板 ${bindRow.value.template_key} 已下发绑定`)
    bindVisible.value = false
    emit('go-bindings')
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    bindSaving.value = false
  }
}

async function submitImport() {
  importSaving.value = true
  try {
    const parsed = parseJsonInput(importText.value, '导入模板 JSON')
    await importMetricTemplate(parsed)
    ElMessage.success('模板导入成功（草稿）')
    importVisible.value = false
    importText.value = ''
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    importSaving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div>
    <div class="obs-filter">
      <el-select v-model="filters.component_type" clearable placeholder="全部组件类型" @change="search">
        <el-option v-for="item in COMPONENT_TYPES" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <el-select v-model="filters.status" clearable placeholder="全部状态" @change="search">
        <el-option label="草稿 DRAFT" value="DRAFT" />
        <el-option label="已发布 PUBLISHED" value="PUBLISHED" />
      </el-select>
      <el-button type="primary" @click="search">查询</el-button>
      <div style="flex:1"></div>
      <el-button type="primary" plain @click="openCreate"><el-icon><Plus /></el-icon>新建模板</el-button>
      <el-button @click="importVisible = true"><el-icon><Upload /></el-icon>导入模板</el-button>
      <el-button :loading="loading" @click="load"><el-icon><Refresh /></el-icon>刷新</el-button>
    </div>

    <el-table v-loading="loading" :data="rows" class="data-table" size="small">
      <el-table-column label="模板标识" min-width="185">
        <template #default="{ row }">
          <div class="obs-cell-stack">
            <span class="obs-code-cell">{{ row.template_key }}</span>
            <small>v{{ row.version }}</small>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="name" label="名称" min-width="160" show-overflow-tooltip />
      <el-table-column prop="component_type" label="组件类型" width="155" />
      <el-table-column label="指标数" width="80">
        <template #default="{ row }">{{ metricCount(row) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="105">
        <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag></template>
      </el-table-column>
      <el-table-column label="来源" width="80">
        <template #default="{ row }"><el-tag v-if="row.builtin" size="small" type="info">内置</el-tag><span v-else class="obs-muted">自定义</span></template>
      </el-table-column>
      <el-table-column label="Digest" width="105">
        <template #default="{ row }"><span class="obs-mono">{{ shortDigest(row.digest) }}</span></template>
      </el-table-column>
      <el-table-column label="操作" width="340" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="openPreview(row)">预览</el-button>
          <el-button v-if="row.status === 'PUBLISHED'" link type="success" size="small" @click="openBind(row)">绑定下发</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="success" size="small" @click="publishRow(row)">发布</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
          <el-button link type="primary" size="small" @click="newDraft(row)">草稿版本</el-button>
          <el-button link size="small" @click="exportRow(row)">导出</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div class="obs-pagination">
      <el-pagination v-model:current-page="page" :total="total" layout="total, prev, pager, next" background @current-change="load" />
    </div>

    <el-dialog v-model="editVisible" :title="editingId ? '编辑采集模板草稿' : '新建采集模板'" width="780px" destroy-on-close>
      <el-form label-width="125px" label-position="left">
        <div class="obs-two-col">
          <el-form-item label="模板标识" required>
            <el-input v-model="editForm.template_key" :disabled="Boolean(editingId)" placeholder="如 kube-apiserver-standard" />
          </el-form-item>
          <el-form-item label="组件类型" required>
            <el-select v-model="editForm.component_type" :disabled="Boolean(editingId)">
              <el-option v-for="item in COMPONENT_TYPES" :key="item.value" :label="item.label" :value="item.value" />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item label="模板名称" required>
          <el-input v-model="editForm.name" placeholder="如 Kube API Server 标准监控" />
        </el-form-item>
        <el-form-item label="指标码集合" required>
          <el-select v-model="editForm.metrics" multiple filterable allow-create default-first-option placeholder="选择或输入标准指标码" style="width:100%">
            <el-option v-for="code in metricCodeOptions" :key="code" :label="code" :value="code" />
          </el-select>
        </el-form-item>
        <div class="obs-two-col">
          <el-form-item label="允许未映射"><el-switch v-model="editForm.allow_unmapped" /></el-form-item>
          <el-form-item v-if="!editingId" label="创建后直接发布"><el-switch v-model="editForm.publish" /></el-form-item>
        </div>
        <div class="obs-section-title">抓取参数 params（用于渲染 ServiceMonitor / Service）</div>
        <div class="obs-two-col">
          <el-form-item label="端口 port"><el-input-number v-model="editForm.port" :min="1" :max="65535" placeholder="可选" /></el-form-item>
          <el-form-item label="端口名 port_name"><el-input v-model="editForm.port_name" placeholder="如 https / metrics" /></el-form-item>
          <el-form-item label="协议 scheme">
            <el-select v-model="editForm.scheme"><el-option label="http" value="http" /><el-option label="https" value="https" /></el-select>
          </el-form-item>
          <el-form-item label="抓取路径"><el-input v-model="editForm.metrics_path" /></el-form-item>
          <el-form-item label="抓取间隔"><el-input v-model="editForm.interval" placeholder="30s" /></el-form-item>
          <el-form-item label="超时时间"><el-input v-model="editForm.timeout" placeholder="10s" /></el-form-item>
          <el-form-item label="跳过 TLS 校验"><el-switch v-model="editForm.insecure_skip_verify" /></el-form-item>
          <el-form-item label="TLS SNI"><el-input v-model="editForm.server_name" /></el-form-item>
          <el-form-item label="CA 文件"><el-input v-model="editForm.ca_file" placeholder="可选" /></el-form-item>
          <el-form-item label="Token 文件"><el-input v-model="editForm.bearer_token_file" placeholder="可选" /></el-form-item>
        </div>
        <el-form-item label="描述"><el-input v-model="editForm.description" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="editSaving" @click="saveTemplate">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="previewVisible" :title="`模板预览 · ${previewRow?.template_key || ''} v${previewRow?.version || ''}`" width="880px">
      <div class="obs-toolbar">
        <div class="obs-toolbar-left">
          <span>应用 Dry-Run 校验</span>
          <el-switch v-model="previewDryRun" @change="runPreview" />
        </div>
        <el-button size="small" :loading="previewLoading" @click="runPreview"><el-icon><Refresh /></el-icon>刷新预览</el-button>
      </div>
      <div v-loading="previewLoading">
        <template v-if="previewData">
          <div class="obs-tag-list" style="margin-bottom:10px">
            <el-tag :type="previewData.valid ? 'success' : 'danger'">{{ previewData.valid ? '校验通过' : '校验未通过' }}</el-tag>
            <el-tag type="info">digest: {{ shortDigest(previewData.digest) }}</el-tag>
            <el-tag v-if="previewData.uncovered_metrics?.length" type="warning">未覆盖指标：{{ previewData.uncovered_metrics.length }}</el-tag>
          </div>
          <el-alert v-for="(warn, index) in previewData.warnings || []" :key="index" :title="String(warn)" type="warning" :closable="false" show-icon style="margin-bottom:8px" />
          <div class="obs-section-title">指标覆盖情况</div>
          <el-table :data="previewData.coverage || []" class="data-table" size="small" max-height="260">
            <el-table-column prop="metric_code" label="指标码" min-width="170" />
            <el-table-column label="已映射" width="85">
              <template #default="{ row }"><el-tag size="small" :type="row.mapped ? 'success' : 'warning'">{{ row.mapped ? '是' : '否' }}</el-tag></template>
            </el-table-column>
            <el-table-column label="PromQL" min-width="320">
              <template #default="{ row }"><span class="obs-mono" style="white-space:normal">{{ row.promql || '—' }}</span></template>
            </el-table-column>
          </el-table>
          <div v-if="previewData.uncovered_metrics?.length" class="obs-tag-list" style="margin:8px 0">
            <el-tag v-for="code in previewData.uncovered_metrics" :key="code" size="small" type="warning">{{ code }}</el-tag>
          </div>
          <div class="obs-section-title">渲染 K8s 资源（ServiceMonitor / Service）</div>
          <pre class="obs-json" style="max-height:280px">{{ prettyJson(previewData.resources || []) }}</pre>
          <template v-if="previewData.dry_run_results !== undefined">
            <div class="obs-section-title">Dry-Run 应用结果</div>
            <pre class="obs-json">{{ prettyJson(previewData.dry_run_results) }}</pre>
          </template>
        </template>
      </div>
    </el-dialog>

    <el-dialog v-model="bindVisible" :title="`绑定下发 · ${bindRow?.template_key || ''} v${bindRow?.version || ''}`" width="560px">
      <el-alert type="info" :closable="false" show-icon title="下发后将把已发布模板渲染为 monitoring 命名空间下的托管采集资源，并建立自动对账绑定。" style="margin-bottom:12px" />
      <div class="obs-section-title">参数覆盖 params_override（JSON）</div>
      <el-input v-model="bindParamsText" type="textarea" :rows="6" />
      <template #footer>
        <el-button @click="bindVisible = false">取消</el-button>
        <el-button type="primary" :loading="bindSaving" @click="submitBind">确认下发</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="importVisible" title="导入采集模板 JSON" width="680px">
      <el-input v-model="importText" type="textarea" :rows="12" placeholder="粘贴导出的模板 JSON" />
      <template #footer>
        <el-button @click="importVisible = false">取消</el-button>
        <el-button type="primary" :loading="importSaving" @click="submitImport">导入</el-button>
      </template>
    </el-dialog>
  </div>
</template>
