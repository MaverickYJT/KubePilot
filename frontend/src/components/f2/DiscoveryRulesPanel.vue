<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus, Refresh, Upload } from '@element-plus/icons-vue'
import {
  archiveDiscoveryRule,
  createDiscoveryRule,
  createDiscoveryRuleDraft,
  exportDiscoveryRule,
  fetchDiscoveryRules,
  importDiscoveryRule,
  previewDiscoveryRule,
  publishDiscoveryRule,
  testDiscoveryRule,
  updateDiscoveryRule,
} from '../../api/f2'
import { errorMessage } from '../../api/http'
import type { Dict, DiscoveryRule } from '../../types/observability'
import { confirmAction, downloadJson, parseJsonInput, prettyJson, shortDigest, statusTagType } from '../../utils/observability'

const filters = reactive({ app_type: '', status: '', enabled: '' as string | boolean })
const rows = ref<DiscoveryRule[]>([])
const total = ref(0)
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)

const editVisible = ref(false)
const editSaving = ref(false)
const editingId = ref<number | null>(null)
const editForm = reactive({
  rule_key: '',
  name: '',
  app_type: 'JAVA',
  component_type: 'custom',
  priority: 100,
  enabled: true,
  match_conditions_text: '{}',
  probes_text: '[]',
  metadata_mapping_text: '{}',
  fallback_text: '{}',
})

const importVisible = ref(false)
const importText = ref('')
const importSaving = ref(false)

const previewVisible = ref(false)
const previewLoading = ref(false)
const previewData = ref<Dict | null>(null)

const testVisible = ref(false)
const testLoading = ref(false)
const testRuleRow = ref<DiscoveryRule | null>(null)
const testForm = reactive({ namespace: '', pod_name: '', sample_text: '' })
const testResult = ref<Dict | null>(null)

function rulePayload(row: DiscoveryRule): Dict {
  return {
    rule_key: row.rule_key,
    name: row.name,
    app_type: row.app_type,
    component_type: row.component_type,
    priority: row.priority,
    enabled: row.enabled,
    match_conditions: row.match_conditions || {},
    probes: Array.isArray(row.probes) ? row.probes : [],
    metadata_mapping: row.metadata_mapping || {},
    fallback: row.fallback || {},
  }
}

async function load() {
  loading.value = true
  try {
    const res = await fetchDiscoveryRules({
      app_type: filters.app_type || undefined,
      status: filters.status || undefined,
      enabled: filters.enabled === '' ? undefined : filters.enabled,
      page: page.value,
      page_size: pageSize.value,
    })
    rows.value = res.items || []
    total.value = res.total || 0
  } catch (reason) {
    ElMessage.error(`加载发现规则失败：${errorMessage(reason)}`)
  } finally {
    loading.value = false
  }
}

function search() {
  page.value = 1
  load()
}

function openCreate() {
  editingId.value = null
  Object.assign(editForm, {
    rule_key: '',
    name: '',
    app_type: 'JAVA',
    component_type: 'custom',
    priority: 100,
    enabled: true,
    match_conditions_text: '{}',
    probes_text: '[]',
    metadata_mapping_text: '{}',
    fallback_text: '{}',
  })
  editVisible.value = true
}

function openEdit(row: DiscoveryRule) {
  editingId.value = row.id
  Object.assign(editForm, {
    rule_key: row.rule_key,
    name: row.name,
    app_type: row.app_type,
    component_type: row.component_type || 'custom',
    priority: Number(row.priority ?? 100),
    enabled: row.enabled !== false,
    match_conditions_text: prettyJson(row.match_conditions || {}),
    probes_text: prettyJson(Array.isArray(row.probes) ? row.probes : []),
    metadata_mapping_text: prettyJson(row.metadata_mapping || {}),
    fallback_text: prettyJson(row.fallback || {}),
  })
  editVisible.value = true
}

async function saveRule(publish: boolean) {
  if (!editForm.name.trim() || !editForm.app_type.trim()) {
    ElMessage.warning('请填写规则名称和应用类型')
    return
  }
  if (!editingId.value && !editForm.rule_key.trim()) {
    ElMessage.warning('请填写规则标识 rule_key')
    return
  }
  editSaving.value = true
  try {
    const body: Dict = {
      rule_key: editForm.rule_key.trim() || undefined,
      name: editForm.name.trim(),
      app_type: editForm.app_type.trim(),
      component_type: editForm.component_type || 'custom',
      priority: editForm.priority,
      enabled: editForm.enabled,
      match_conditions: parseJsonInput<Dict>(editForm.match_conditions_text, '匹配条件', {}),
      probes: parseJsonInput<Dict[]>(editForm.probes_text, '探测脚本列表', []),
      metadata_mapping: parseJsonInput<Dict>(editForm.metadata_mapping_text, '元数据映射', {}),
      fallback: parseJsonInput<Dict>(editForm.fallback_text, '兜底策略', {}),
    }
    let id = editingId.value
    if (id) {
      await updateDiscoveryRule(id, body)
    } else {
      const created = await createDiscoveryRule(body)
      id = Number(created.id)
    }
    if (publish && id) {
      await publishDiscoveryRule(id)
      ElMessage.success('规则已保存并发布')
    } else {
      ElMessage.success('规则草稿已保存')
    }
    editVisible.value = false
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    editSaving.value = false
  }
}

async function newDraft(row: DiscoveryRule) {
  try {
    const draft = await createDiscoveryRuleDraft(row.id, {})
    ElMessage.success(`已创建草稿版本 v${draft.version ?? ''}`)
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function publishRow(row: DiscoveryRule) {
  if (!(await confirmAction(`确认发布发现规则 ${row.rule_key} v${row.version}？发布后将严格校验脚本白名单并用于发现任务。`, '发布规则'))) return
  try {
    await publishDiscoveryRule(row.id)
    ElMessage.success('规则已发布')
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function archiveRow(row: DiscoveryRule) {
  if (!(await confirmAction(`确认归档规则 ${row.rule_key} v${row.version}？归档后停用且不再匹配。`, '归档规则'))) return
  try {
    await archiveDiscoveryRule(row.id)
    ElMessage.success('规则已归档')
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function exportRow(row: DiscoveryRule) {
  try {
    const data = await exportDiscoveryRule(row.id)
    downloadJson(data, `${row.rule_key}-v${row.version}.json`)
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  }
}

async function submitImport() {
  importSaving.value = true
  try {
    const parsed = parseJsonInput(importText.value, '导入规则 JSON')
    await importDiscoveryRule(parsed)
    ElMessage.success('规则导入成功')
    importVisible.value = false
    importText.value = ''
    await load()
  } catch (reason) {
    ElMessage.error(errorMessage(reason))
  } finally {
    importSaving.value = false
  }
}

async function openPreview(row: DiscoveryRule) {
  previewVisible.value = true
  previewLoading.value = true
  previewData.value = null
  try {
    previewData.value = await previewDiscoveryRule(rulePayload(row))
  } catch (reason) {
    ElMessage.error(`预览失败：${errorMessage(reason)}`)
  } finally {
    previewLoading.value = false
  }
}

function openTest(row: DiscoveryRule) {
  testRuleRow.value = row
  testForm.namespace = ''
  testForm.pod_name = ''
  testForm.sample_text = ''
  testResult.value = null
  testVisible.value = true
}

async function runTest() {
  if (!testRuleRow.value) return
  testLoading.value = true
  try {
    const body: Dict = { rule_id: testRuleRow.value.id }
    if (testForm.namespace.trim()) body.namespace = testForm.namespace.trim()
    if (testForm.pod_name.trim()) body.pod_name = testForm.pod_name.trim()
    if (testForm.sample_text.trim()) body.sample = parseJsonInput(testForm.sample_text, '样本数据')
    testResult.value = await testDiscoveryRule(body)
  } catch (reason) {
    ElMessage.error(`测试失败：${errorMessage(reason)}`)
  } finally {
    testLoading.value = false
  }
}

onMounted(load)
</script>

<template>
  <div>
    <div class="obs-filter">
      <el-select v-model="filters.app_type" clearable filterable allow-create placeholder="应用类型" @change="search">
        <el-option v-for="item in ['JAVA', 'SPRING', 'TOMCAT', 'TONGWEB', 'THS', 'UNKNOWN']" :key="item" :label="item" :value="item" />
      </el-select>
      <el-select v-model="filters.status" clearable placeholder="全部状态" @change="search">
        <el-option label="草稿 DRAFT" value="DRAFT" />
        <el-option label="已发布 PUBLISHED" value="PUBLISHED" />
        <el-option label="已归档 ARCHIVED" value="ARCHIVED" />
      </el-select>
      <el-select v-model="filters.enabled" clearable placeholder="启用状态" @change="search">
        <el-option label="已启用" :value="true" />
        <el-option label="已停用" :value="false" />
      </el-select>
      <el-button type="primary" @click="search">查询</el-button>
      <div style="flex:1"></div>
      <el-button type="primary" plain @click="openCreate"><el-icon><Plus /></el-icon>新建规则</el-button>
      <el-button @click="importVisible = true"><el-icon><Upload /></el-icon>导入规则</el-button>
      <el-button :loading="loading" @click="load"><el-icon><Refresh /></el-icon>刷新</el-button>
    </div>

    <el-table v-loading="loading" :data="rows" class="data-table" size="small">
      <el-table-column label="规则标识" min-width="185">
        <template #default="{ row }">
          <div class="obs-cell-stack">
            <span class="obs-code-cell">{{ row.rule_key }}</span>
            <small>v{{ row.version }}</small>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="name" label="名称" min-width="155" show-overflow-tooltip />
      <el-table-column prop="app_type" label="应用类型" width="105" />
      <el-table-column prop="component_type" label="组件类型" width="115" show-overflow-tooltip />
      <el-table-column prop="priority" label="优先级" width="80" />
      <el-table-column label="来源" width="75">
        <template #default="{ row }"><el-tag v-if="row.builtin" size="small" type="info">内置</el-tag><span v-else class="obs-muted">自定义</span></template>
      </el-table-column>
      <el-table-column label="启用" width="80">
        <template #default="{ row }"><el-tag size="small" :type="row.enabled ? 'success' : 'info'">{{ row.enabled ? '启用' : '停用' }}</el-tag></template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag></template>
      </el-table-column>
      <el-table-column label="Digest" width="100">
        <template #default="{ row }"><span class="obs-mono">{{ shortDigest(row.digest) }}</span></template>
      </el-table-column>
      <el-table-column label="操作" width="335" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="openPreview(row)">预览</el-button>
          <el-button link type="success" size="small" @click="openTest(row)">测试</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="success" size="small" @click="publishRow(row)">发布</el-button>
          <el-button link size="small" @click="newDraft(row)">草稿版本</el-button>
          <el-button link size="small" @click="exportRow(row)">导出</el-button>
          <el-button v-if="row.status !== 'ARCHIVED'" link type="warning" size="small" @click="archiveRow(row)">归档</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div class="obs-pagination">
      <el-pagination v-model:current-page="page" :total="total" layout="total, prev, pager, next" background @current-change="load" />
    </div>

    <el-dialog v-model="editVisible" :title="editingId ? '编辑发现规则草稿' : '新建发现规则'" width="820px" destroy-on-close>
      <el-form label-width="120px" label-position="left">
        <div class="obs-two-col">
          <el-form-item label="规则标识" required>
            <el-input v-model="editForm.rule_key" :disabled="Boolean(editingId)" placeholder="如 springboot-custom" />
          </el-form-item>
          <el-form-item label="规则名称" required><el-input v-model="editForm.name" /></el-form-item>
          <el-form-item label="应用类型" required>
            <el-select v-model="editForm.app_type" filterable allow-create>
              <el-option v-for="item in ['JAVA', 'SPRING', 'TOMCAT', 'TONGWEB', 'THS']" :key="item" :label="item" :value="item" />
            </el-select>
          </el-form-item>
          <el-form-item label="组件类型"><el-input v-model="editForm.component_type" placeholder="custom" /></el-form-item>
          <el-form-item label="优先级"><el-input-number v-model="editForm.priority" :min="0" :max="10000" /></el-form-item>
          <el-form-item label="启用"><el-switch v-model="editForm.enabled" /></el-form-item>
        </div>
        <el-form-item label="匹配条件 JSON">
          <el-input v-model="editForm.match_conditions_text" type="textarea" :rows="4" placeholder='{"image_regex":"tongweb","namespaces":[]}' />
        </el-form-item>
        <el-form-item label="只读探测 JSON">
          <el-input v-model="editForm.probes_text" type="textarea" :rows="5" placeholder='[{"name":"ps","script":"ps -eo args","parser_type":"plain","mapping":{}}]' />
        </el-form-item>
        <el-form-item label="元数据映射 JSON">
          <el-input v-model="editForm.metadata_mapping_text" type="textarea" :rows="4" placeholder='{"version":{"regex":"..."}}' />
        </el-form-item>
        <el-form-item label="兜底策略 JSON">
          <el-input v-model="editForm.fallback_text" type="textarea" :rows="3" placeholder='{"framework":"..."}' />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button :loading="editSaving" @click="saveRule(false)">保存草稿</el-button>
        <el-button v-if="!editingId || true" type="primary" :loading="editSaving" @click="saveRule(true)">保存并发布</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="importVisible" title="导入发现规则 JSON" width="680px">
      <el-input v-model="importText" type="textarea" :rows="12" placeholder="粘贴导出的规则 JSON" />
      <template #footer>
        <el-button @click="importVisible = false">取消</el-button>
        <el-button type="primary" :loading="importSaving" @click="submitImport">导入</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="previewVisible" title="规则预览与白名单预检" width="820px">
      <div v-loading="previewLoading">
        <template v-if="previewData">
          <div class="obs-tag-list" style="margin-bottom:10px">
            <el-tag :type="previewData.valid ? 'success' : 'danger'">{{ previewData.valid ? '校验通过' : '校验失败' }}</el-tag>
          </div>
          <el-alert v-for="(err, i) in previewData.errors || []" :key="`e-${i}`" :title="String(err)" type="error" :closable="false" style="margin-bottom:6px" />
          <el-alert v-for="(warn, i) in previewData.warnings || []" :key="`w-${i}`" :title="String(warn)" type="warning" :closable="false" style="margin-bottom:6px" />
          <div class="obs-section-title">白名单脚本解析结果</div>
          <el-table :data="previewData.matched_script_argv || []" class="data-table" size="small">
            <el-table-column prop="name" label="探测名称" width="160" />
            <el-table-column label="解析后 argv" min-width="320">
              <template #default="{ row }"><span class="obs-mono">{{ JSON.stringify(row.command || row.argv || []) }}</span></template>
            </el-table-column>
          </el-table>
          <div class="obs-section-title">规范化规则</div>
          <pre class="obs-json" style="max-height:280px">{{ prettyJson(previewData.normalized_rule || previewData) }}</pre>
        </template>
      </div>
    </el-dialog>

    <el-dialog v-model="testVisible" :title="`规则测试 · ${testRuleRow?.rule_key || ''}`" width="840px">
      <el-form label-width="100px" label-position="left">
        <div class="obs-two-col">
          <el-form-item label="目标命名空间"><el-input v-model="testForm.namespace" placeholder="可选，真实 Pod 测试时填写" /></el-form-item>
          <el-form-item label="目标 Pod 名"><el-input v-model="testForm.pod_name" placeholder="可选" /></el-form-item>
        </div>
        <el-form-item label="离线样本 JSON">
          <el-input v-model="testForm.sample_text" type="textarea" :rows="3" placeholder='{"stdout":"...","metadata":{"image":"..."}}（留空则对目标 Pod 执行真实只读探测）' />
        </el-form-item>
      </el-form>
      <el-button type="primary" :loading="testLoading" @click="runTest">执行测试</el-button>
      <template v-if="testResult">
        <div class="obs-section-title">测试结果</div>
        <div class="obs-tag-list" style="margin-bottom:10px">
          <el-tag :type="testResult.matched ? 'success' : 'warning'">{{ testResult.matched ? '命中规则' : '未命中' }}</el-tag>
          <el-tag v-if="testResult.match_reason" type="info">{{ testResult.match_reason }}</el-tag>
          <el-tag v-if="testResult.fallback_used" type="warning">使用了元数据兜底</el-tag>
        </div>
        <el-table :data="testResult.probe_results || []" class="data-table" size="small" max-height="220">
          <el-table-column prop="name" label="探测项" width="130" />
          <el-table-column prop="status" label="状态" width="105" />
          <el-table-column label="耗时" width="90">
            <template #default="{ row }">{{ row.duration_ms ?? '—' }}ms</template>
          </el-table-column>
          <el-table-column label="提取字段" min-width="240">
            <template #default="{ row }"><span class="obs-mono">{{ JSON.stringify(row.fields || {}) }}</span></template>
          </el-table-column>
        </el-table>
        <div class="obs-section-title">生成画像 profile</div>
        <pre class="obs-json">{{ prettyJson(testResult.profile || {}) }}</pre>
      </template>
    </el-dialog>
  </div>
</template>
