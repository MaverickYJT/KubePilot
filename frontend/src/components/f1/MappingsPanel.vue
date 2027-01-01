<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus, Refresh, Search } from '@element-plus/icons-vue'
import {
  archiveMetricMapping,
  createMetricMapping,
  fetchMetricCodes,
  fetchMetricMappings,
  publishMetricMapping,
  testMetricMapping,
  updateMetricMapping,
} from '../../api/f1'
import { errorMessage } from '../../api/http'
import type { Dict, MetricMapping } from '../../types/observability'
import { COMPONENT_TYPES, confirmAction, parseJsonInput, prettyJson, shortDigest, statusTagType } from '../../utils/observability'

const filters = reactive({ component_type: '', status: '' })
const rows = ref<MetricMapping[]>([])
const total = ref(0)
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)
const metricCodeOptions = ref<string[]>([])

const editVisible = ref(false)
const editSaving = ref(false)
const editingId = ref<number | null>(null)
const editForm = reactive({
  mapping_key: '',
  component_type: '*',
  target_metric_code: '',
  source_metric: '',
  source_pattern: '',
  promql_template: '',
  unit: '',
  value_multiplier: 1,
  value_offset: 0,
  priority: 100,
  description: '',
  tag_mappings_text: '{}',
  default_labels_text: '{}',
})

const testVisible = ref(false)
const testLoading = ref(false)
const testResult = ref<Dict | null>(null)
const testMode = ref<'id' | 'custom'>('id')
const testForm = reactive({
  mapping_id: undefined as number | undefined,
  mapping_text: '',
  sample_metric: '',
  sample_labels_text: '{}',
  sample_value: 1,
})

async function load() {
  loading.value = true
  try {
    const res = await fetchMetricMappings({
      component_type: filters.component_type || undefined,
      status: filters.status || undefined,
      page: page.value,
      page_size: pageSize.value,
    })
    rows.value = res.items || []
    total.value = res.total || 0
  } catch (reason) {
    ElMessage.error(`加载指标映射失败：${errorMessage(reason)}`)
  } finally {
    loading.value = false
  }
}

async function loadMetricCodes() {
  try {
    const res = await fetchMetricCodes({})
    metricCodeOptions.value = (res.items || []).map((item) => item.code)
  } catch { /* options are optional */ }
}

function search() {
  page.value = 1
  load()
}

function mappingToTestJson(row: MetricMapping) {
  return prettyJson({
    mapping_key: row.mapping_key,
    component_type: row.component_type,
    target_metric_code: row.target_metric_code,
    source_metric: row.source_metric,
    source_pattern: row.source_pattern,
    promql_template: row.promql_template,
    unit: row.unit,
    value_multiplier: row.value_multiplier,
    value_offset: row.value_offset,
    tag_mappings: row.tag_mappings || {},
    default_labels: row.default_labels || {},
  })
}

function openCreate() {
  editingId.value = null
  Object.assign(editForm, {
    mapping_key: '',
    component_type: '*',
    target_metric_code: '',
    source_metric: '',
    source_pattern: '',
    promql_template: '',
    unit: '',
    value_multiplier: 1,
    value_offset: 0,
    priority: 100,
    description: '',
    tag_mappings_text: '{}',
    default_labels_text: '{}',
  })
  editVisible.value = true
}

function openEdit(row: MetricMapping) {
  editingId.value = row.id
  Object.assign(editForm, {
    mapping_key: row.mapping_key,
    component_type: row.component_type || '*',
    target_metric_code: row.target_metric_code || '',
    source_metric: row.source_metric || '',
    source_pattern: row.source_pattern || '',
    promql_template: row.promql_template || '',
    unit: row.unit || '',
    value_multiplier: Number(row.value_multiplier ?? 1),
    value_offset: Number(row.value_offset ?? 0),
    priority: Number(row.priority ?? 100),
    description: row.description || '',
    tag_mappings_text: prettyJson(row.tag_mappings || {}),
    default_labels_text: prettyJson(row.default_labels || {}),
  })
  editVisible.value = true
}

async function saveMapping() {
  if (!editForm.mapping_key.trim() || !editForm.target_metric_code.trim()) {
    ElMessage.warning('请填写映射标识与目标指标码')
    return
  }
  editSaving.value = true
  try {
    const body: Dict = {
      mapping_key: editForm.mapping_key.trim(),
      component_type: editForm.component_type || '*',
      target_metric_code: editForm.target_metric_code,
      source_metric: editForm.source_metric || undefined,
      source_pattern: editForm.source_pattern || undefined,
      promql_template: editForm.promql_template || undefined,
      unit: editForm.unit || undefined,
      value_multiplier: editForm.value_multiplier,
      value_offset: editForm.value_offset,
      priority: editForm.priority,
      description: editForm.description || undefined,
      tag_mappings: parseJsonInput(editForm.tag_mappings_text, '标签映射', {}),
      default_labels: parseJsonInput(editForm.default_labels_text, '默认标签', {}),
    }
    if (editingId.value) {
      await updateMetricMapping(editingId.value, body)
      ElMessage.success('映射已更新')
    } else {
      await createMetricMapping(body)
      ElMessage.success('映射已创建（草稿）')
    }
    editVisible.value = false
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    editSaving.value = false
  }
}

async function publishRow(row: MetricMapping) {
  if (!(await confirmAction(`确认发布映射 ${row.mapping_key} v${row.version}？发布后参与指标查询与模板渲染。`, '发布映射'))) return
  try {
    await publishMetricMapping(row.id)
    ElMessage.success('映射已发布')
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function archiveRow(row: MetricMapping) {
  if (!(await confirmAction(`确认归档映射 ${row.mapping_key} v${row.version}？归档后不再参与新模板映射。`, '归档映射'))) return
  try {
    await archiveMetricMapping(row.id)
    ElMessage.success('映射已归档')
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

function openTest(row?: MetricMapping) {
  testResult.value = null
  if (row) {
    testMode.value = 'id'
    testForm.mapping_id = row.id
    testForm.mapping_text = mappingToTestJson(row)
    testForm.sample_metric = row.source_metric || row.target_metric_code || ''
  } else {
    testMode.value = rows.value.length ? 'id' : 'custom'
    testForm.mapping_id = rows.value[0]?.id
    testForm.mapping_text = rows.value[0] ? mappingToTestJson(rows.value[0]) : '{}'
    testForm.sample_metric = rows.value[0]?.source_metric || rows.value[0]?.target_metric_code || ''
  }
  testForm.sample_labels_text = '{}'
  testForm.sample_value = 1
  testVisible.value = true
}

async function runTest() {
  testLoading.value = true
  try {
    const labels = parseJsonInput(testForm.sample_labels_text, '样本标签', {})
    const body: Dict = {
      sample: {
        metric: testForm.sample_metric || undefined,
        labels,
        value: testForm.sample_value,
      },
    }
    if (testMode.value === 'id') {
      if (!testForm.mapping_id) {
        ElMessage.warning('请选择要测试的映射')
        return
      }
      body.mapping_id = Number(testForm.mapping_id)
    } else {
      body.mapping = parseJsonInput(testForm.mapping_text, '映射配置')
    }
    testResult.value = await testMetricMapping(body)
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    testLoading.value = false
  }
}

onMounted(() => {
  load()
  loadMetricCodes()
})
</script>

<template>
  <div>
    <div class="obs-filter">
      <el-select v-model="filters.component_type" clearable placeholder="全部组件类型" @change="search">
        <el-option label="通用 (*)" value="*" />
        <el-option v-for="item in COMPONENT_TYPES" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <el-select v-model="filters.status" clearable placeholder="全部状态" @change="search">
        <el-option label="草稿 DRAFT" value="DRAFT" />
        <el-option label="已发布 PUBLISHED" value="PUBLISHED" />
        <el-option label="已归档 ARCHIVED" value="ARCHIVED" />
      </el-select>
      <el-button type="primary" :loading="loading" @click="search">查询</el-button>
      <div style="flex:1"></div>
      <el-button type="primary" plain @click="openCreate"><el-icon><Plus /></el-icon>新建映射</el-button>
      <el-button @click="openTest()">映射测试</el-button>
      <el-button :loading="loading" @click="load"><el-icon><Refresh /></el-icon>刷新</el-button>
    </div>

    <el-table v-loading="loading" :data="rows" class="data-table" size="small">
      <el-table-column label="映射标识" min-width="180">
        <template #default="{ row }">
          <div class="obs-cell-stack">
            <span class="obs-code-cell">{{ row.mapping_key }}</span>
            <small>v{{ row.version }} · 优先级 {{ row.priority }}</small>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="component_type" label="组件" width="150" show-overflow-tooltip />
      <el-table-column prop="target_metric_code" label="目标指标码" min-width="175" show-overflow-tooltip>
        <template #default="{ row }"><span class="obs-code-cell">{{ row.target_metric_code }}</span></template>
      </el-table-column>
      <el-table-column label="源指标 / 匹配模式" min-width="180" show-overflow-tooltip>
        <template #default="{ row }">
          <div class="obs-cell-stack">
            <span class="obs-mono">{{ row.source_metric || '—' }}</span>
            <small class="obs-mono">{{ row.source_pattern || '' }}</small>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="unit" label="单位" width="85" />
      <el-table-column label="状态" width="105">
        <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag></template>
      </el-table-column>
      <el-table-column label="Digest" width="105">
        <template #default="{ row }"><span class="obs-mono">{{ shortDigest(row.digest) }}</span></template>
      </el-table-column>
      <el-table-column label="操作" width="265" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="openTest(row)">测试</el-button>
          <el-button v-if="row.status !== 'ARCHIVED'" link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="success" size="small" @click="publishRow(row)">发布</el-button>
          <el-button v-if="row.status !== 'ARCHIVED'" link type="warning" size="small" @click="archiveRow(row)">归档</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div class="obs-pagination">
      <el-pagination
        v-model:current-page="page"
        v-model:page-size="pageSize"
        :total="total"
        layout="total, prev, pager, next"
        background
        @current-change="load"
      />
    </div>

    <el-dialog v-model="editVisible" :title="editingId ? '编辑指标映射（草稿）' : '新建指标映射'" width="780px" destroy-on-close>
      <el-form label-width="120px" label-position="left">
        <div class="obs-two-col">
          <el-form-item label="映射标识" required>
            <el-input v-model="editForm.mapping_key" :disabled="Boolean(editingId)" placeholder="如 apiserver-requests-rate" />
          </el-form-item>
          <el-form-item label="组件类型" required>
            <el-select v-model="editForm.component_type">
              <el-option label="通用 (*)" value="*" />
              <el-option v-for="item in COMPONENT_TYPES" :key="item.value" :label="item.label" :value="item.value" />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item label="目标指标码" required>
          <el-select v-model="editForm.target_metric_code" filterable allow-create default-first-option placeholder="选择或输入标准指标码">
            <el-option v-for="code in metricCodeOptions" :key="code" :label="code" :value="code" />
          </el-select>
        </el-form-item>
        <div class="obs-two-col">
          <el-form-item label="源指标名">
            <el-input v-model="editForm.source_metric" placeholder="如 apiserver_request_total" />
          </el-form-item>
          <el-form-item label="源匹配正则">
            <el-input v-model="editForm.source_pattern" placeholder="可选，匹配 __name__ 正则" />
          </el-form-item>
        </div>
        <el-form-item label="PromQL 模板">
          <el-input v-model="editForm.promql_template" type="textarea" :rows="2" placeholder="支持 {source} / {selector} 占位符，例如 sum by (instance)(rate({source}{selector}[5m]))" />
        </el-form-item>
        <div class="obs-two-col">
          <el-form-item label="单位">
            <el-select v-model="editForm.unit" filterable allow-create clearable placeholder="选择单位">
              <el-option v-for="u in ['count', 'ops/s', 'percent', 'seconds', 'bytes', 'cores', 'ratio']" :key="u" :label="u" :value="u" />
            </el-select>
          </el-form-item>
          <el-form-item label="优先级">
            <el-input-number v-model="editForm.priority" :min="0" :max="10000" />
          </el-form-item>
          <el-form-item label="乘数">
            <el-input-number v-model="editForm.value_multiplier" :step="0.1" />
          </el-form-item>
          <el-form-item label="偏移量">
            <el-input-number v-model="editForm.value_offset" :step="1" />
          </el-form-item>
        </div>
        <el-form-item label="标签映射 JSON">
          <el-input v-model="editForm.tag_mappings_text" type="textarea" :rows="3" placeholder='{"pod":"pod_name"}' />
        </el-form-item>
        <el-form-item label="默认标签 JSON">
          <el-input v-model="editForm.default_labels_text" type="textarea" :rows="2" placeholder='{"job":"kube-apiserver"}' />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="editForm.description" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="editSaving" @click="saveMapping">保存草稿</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="testVisible" title="指标映射测试" width="780px" destroy-on-close>
      <el-radio-group v-model="testMode" style="margin-bottom:12px">
        <el-radio-button value="id">按映射 ID 测试</el-radio-button>
        <el-radio-button value="custom">自定义映射 JSON</el-radio-button>
      </el-radio-group>
      <el-form label-width="110px" label-position="left">
        <el-form-item v-if="testMode === 'id'" label="选择映射" required>
          <el-select v-model="testForm.mapping_id" filterable allow-create placeholder="选择已有映射" style="width:100%">
            <el-option v-for="item in rows" :key="item.id" :label="`${item.mapping_key} v${item.version} (#${item.id}, ${item.status})`" :value="item.id" />
          </el-select>
        </el-form-item>
        <el-form-item v-else label="映射 JSON" required>
          <el-input v-model="testForm.mapping_text" type="textarea" :rows="8" />
        </el-form-item>
        <div class="obs-section-title">模拟输入样本</div>
        <div class="obs-two-col">
          <el-form-item label="样本指标名">
            <el-input v-model="testForm.sample_metric" placeholder="如 apiserver_request_total" />
          </el-form-item>
          <el-form-item label="样本数值">
            <el-input-number v-model="testForm.sample_value" />
          </el-form-item>
        </div>
        <el-form-item label="样本标签">
          <el-input v-model="testForm.sample_labels_text" type="textarea" :rows="3" placeholder='{"code":"200","verb":"GET"}' />
        </el-form-item>
      </el-form>
      <el-button type="primary" :loading="testLoading" @click="runTest"><el-icon><Search /></el-icon>执行测试</el-button>
      <template v-if="testResult">
        <div class="obs-section-title">测试结果</div>
        <div class="obs-tag-list" style="margin-bottom:8px">
          <el-tag :type="testResult.matched ? 'success' : 'warning'">{{ testResult.matched ? '已匹配' : '未匹配' }}</el-tag>
          <el-tag v-if="testResult.target_metric_code" type="info">{{ testResult.target_metric_code }}</el-tag>
          <el-tag v-if="testResult.value !== undefined" type="success">值：{{ testResult.value }} {{ testResult.unit || '' }}</el-tag>
        </div>
        <el-alert v-if="testResult.error" :title="String(testResult.error)" type="error" :closable="false" style="margin-bottom:8px" />
        <div v-if="testResult.promql" class="obs-mono" style="margin-bottom:8px">PromQL：{{ testResult.promql }}</div>
        <pre class="obs-json">{{ prettyJson(testResult) }}</pre>
      </template>
    </el-dialog>
  </div>
</template>
