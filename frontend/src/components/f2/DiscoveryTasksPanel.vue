<script setup lang="ts">
import { onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
import { createDiscoveryTask, fetchDiscoveryTask, fetchDiscoveryTasks, retryDiscoveryTask } from '../../api/f2'
import { errorMessage } from '../../api/http'
import type { Dict, DiscoveryTask } from '../../types/observability'
import { formatTime, prettyJson, statusTagType } from '../../utils/observability'

const statusFilter = ref('')
const rows = ref<DiscoveryTask[]>([])
const total = ref(0)
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)

const createVisible = ref(false)
const createSaving = ref(false)
const createForm = reactive({ namespace: '', label_selector: '', pod_uid: '', rule_key: '', force: false })
const idempotencyKey = ref('')

const detailVisible = ref(false)
const detailLoading = ref(false)
const detail = ref<DiscoveryTask | null>(null)
const detailItems = ref<Dict[]>([])

let timer: ReturnType<typeof setInterval> | null = null

function genKey() {
  return typeof crypto !== 'undefined' && crypto.randomUUID ? crypto.randomUUID() : `kp-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
}

async function load(quiet = false) {
  if (!quiet) loading.value = true
  try {
    const res = await fetchDiscoveryTasks({ status: statusFilter.value || undefined, page: page.value, page_size: pageSize.value })
    rows.value = res.items || []
    total.value = res.total || 0
  } catch (reason) {
    if (!quiet) ElMessage.error(`加载发现任务失败：${errorMessage(reason)}`)
  } finally {
    if (!quiet) loading.value = false
  }
}

function openCreate() {
  Object.assign(createForm, { namespace: '', label_selector: '', pod_uid: '', rule_key: '', force: false })
  idempotencyKey.value = genKey()
  createVisible.value = true
}

async function submitCreate() {
  createSaving.value = true
  try {
    const body: Dict = { force: createForm.force }
    if (createForm.namespace.trim()) body.namespace = createForm.namespace.trim()
    if (createForm.label_selector.trim()) body.label_selector = createForm.label_selector.trim()
    if (createForm.pod_uid.trim()) body.pod_uid = createForm.pod_uid.trim()
    if (createForm.rule_key.trim()) body.rule_key = createForm.rule_key.trim()
    const task = await createDiscoveryTask(body, idempotencyKey.value)
    ElMessage.success(`任务已创建 #${task.id}（状态 ${task.status}）`)
    createVisible.value = false
    await load()
  } catch (reason) {
    ElMessage.error(`创建任务失败：${errorMessage(reason)}`)
  } finally {
    createSaving.value = false
  }
}

async function openDetail(row: DiscoveryTask) {
  detailVisible.value = true
  detailLoading.value = true
  try {
    const res = await fetchDiscoveryTask(row.id)
    detail.value = res as unknown as DiscoveryTask
    detailItems.value = res.items || []
  } catch (reason) {
    detail.value = row
    detailItems.value = []
    ElMessage.error(`加载任务详情失败：${errorMessage(reason)}`)
  } finally {
    detailLoading.value = false
  }
}

async function retry(row: DiscoveryTask) {
  try {
    const res = await retryDiscoveryTask(row.id)
    ElMessage.success(`已触发重试${res.id ? `，任务 #${res.id}` : ''}`)
    await load()
  } catch (reason) {
    ElMessage.error(`重试失败：${errorMessage(reason)}`)
  }
}

function scopeText(row: DiscoveryTask) {
  const scope = row.scope || {}
  if (scope.pod_uid) return `Pod UID: ${String(scope.pod_uid).slice(0, 12)}…`
  if (scope.namespace && scope.label_selector) return `${scope.namespace} / ${scope.label_selector}`
  if (scope.namespace) return `命名空间 ${scope.namespace}`
  if (scope.label_selector) return `Selector: ${scope.label_selector}`
  return '全集群'
}

function canRetry(row: DiscoveryTask) {
  return Number(row.failed_count || 0) > 0 || ['FAILED', 'PARTIAL_FAILED'].includes(row.status)
}

timer = setInterval(() => {
  if (rows.value.some((item) => ['PENDING', 'RUNNING'].includes(item.status))) load(true)
}, 3000)

onMounted(() => load())
onBeforeUnmount(() => { if (timer) clearInterval(timer) })
</script>

<template>
  <div>
    <div class="obs-toolbar">
      <div class="obs-toolbar-left">
        <el-select v-model="statusFilter" clearable placeholder="全部状态" style="width:190px" @change="page = 1; load()">
          <el-option v-for="s in ['PENDING', 'RUNNING', 'SUCCESS', 'PARTIAL_FAILED', 'FAILED', 'CANCELLED']" :key="s" :label="s" :value="s" />
        </el-select>
        <span class="obs-muted">支持 Idempotency-Key 幂等去重与失败项重试；执行中的任务每 3 秒自动刷新</span>
      </div>
      <div class="obs-toolbar-right">
        <el-button type="primary" plain @click="openCreate"><el-icon><Plus /></el-icon>手动触发任务</el-button>
        <el-button :loading="loading" @click="load()"><el-icon><Refresh /></el-icon>刷新</el-button>
      </div>
    </div>

    <el-table v-loading="loading" :data="rows" class="data-table" size="small">
      <el-table-column prop="id" label="ID" width="70" />
      <el-table-column prop="task_type" label="类型" width="120" />
      <el-table-column label="状态" width="135">
        <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag></template>
      </el-table-column>
      <el-table-column label="任务范围" min-width="185" show-overflow-tooltip>
        <template #default="{ row }">{{ scopeText(row) }}</template>
      </el-table-column>
      <el-table-column label="执行统计" min-width="235">
        <template #default="{ row }">
          <div class="obs-mono" style="line-height:1.6">
            共 {{ row.total_count ?? 0 }} · 成功 {{ row.succeeded_count ?? 0 }} · 跳过 {{ row.skipped_count ?? 0 }}
            <br />
            <span :style="row.failed_count ? 'color:#c45656' : ''">失败 {{ row.failed_count ?? 0 }}</span>
            · 未识别 {{ row.undiscoverable_count ?? 0 }} · 重试 {{ row.retry_count ?? 0 }}
          </div>
        </template>
      </el-table-column>
      <el-table-column label="错误摘要" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">{{ row.error_summary || '—' }}</template>
      </el-table-column>
      <el-table-column label="创建时间" min-width="160">
        <template #default="{ row }">{{ formatTime(row.created_at) }}</template>
      </el-table-column>
      <el-table-column label="完成时间" min-width="160">
        <template #default="{ row }">{{ formatTime(row.finished_at) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="130" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="openDetail(row)">详情</el-button>
          <el-button v-if="canRetry(row)" link type="warning" size="small" @click="retry(row)">重试</el-button>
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
        @current-change="load()"
      />
    </div>

    <el-dialog v-model="createVisible" title="手动触发发现任务" width="600px">
      <el-form label-width="130px" label-position="left">
        <el-form-item label="命名空间"><el-input v-model="createForm.namespace" placeholder="留空表示全集群" /></el-form-item>
        <el-form-item label="Label Selector"><el-input v-model="createForm.label_selector" placeholder="如 app=my-app" /></el-form-item>
        <el-form-item label="指定 Pod UID"><el-input v-model="createForm.pod_uid" placeholder="可选" /></el-form-item>
        <el-form-item label="指定规则标识"><el-input v-model="createForm.rule_key" placeholder="可选，默认按优先级匹配已发布规则" /></el-form-item>
        <el-form-item label="强制重新发现"><el-switch v-model="createForm.force" /></el-form-item>
        <el-form-item label="Idempotency-Key">
          <el-input :model-value="idempotencyKey" readonly />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="createSaving" @click="submitCreate">创建并异步执行</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="detailVisible" :title="`发现任务详情 #${detail?.id || ''}`" size="780px">
      <div v-loading="detailLoading">
        <template v-if="detail">
          <el-descriptions :column="2" border size="small">
            <el-descriptions-item label="状态">{{ detail.status }}</el-descriptions-item>
            <el-descriptions-item label="类型">{{ detail.task_type }}</el-descriptions-item>
            <el-descriptions-item label="创建时间">{{ formatTime(detail.created_at) }}</el-descriptions-item>
            <el-descriptions-item label="开始时间">{{ formatTime(detail.started_at) }}</el-descriptions-item>
            <el-descriptions-item label="完成时间">{{ formatTime(detail.finished_at) }}</el-descriptions-item>
            <el-descriptions-item label="重试次数">{{ detail.retry_count ?? 0 }}</el-descriptions-item>
          </el-descriptions>
          <div class="obs-section-title">任务范围 scope</div>
          <pre class="obs-json">{{ prettyJson(detail.scope || {}) }}</pre>
          <div class="obs-section-title">任务明细 items（{{ detailItems.length }}）</div>
          <el-table :data="detailItems" class="data-table" size="small" max-height="480">
            <el-table-column prop="namespace" label="命名空间" width="115" show-overflow-tooltip />
            <el-table-column prop="pod_name" label="Pod" min-width="165" show-overflow-tooltip />
            <el-table-column label="规则" width="145">
              <template #default="{ row }">{{ row.rule_key || '—' }}<small v-if="row.rule_version"> v{{ row.rule_version }}</small></template>
            </el-table-column>
            <el-table-column label="状态" width="125">
              <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag></template>
            </el-table-column>
            <el-table-column prop="attempt" label="尝试" width="65" />
            <el-table-column prop="profile_id" label="画像 ID" width="80" />
            <el-table-column prop="error_message" label="错误信息" min-width="180" show-overflow-tooltip />
          </el-table>
        </template>
      </div>
    </el-drawer>
  </div>
</template>
