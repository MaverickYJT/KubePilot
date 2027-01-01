<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import {
  fetchBindingDiff,
  fetchTemplateBindings,
  fetchTemplateSyncRuns,
  reconcileTemplates,
  rollbackBinding,
  syncBinding,
  unbindTemplate,
} from '../../api/f1'
import { errorMessage } from '../../api/http'
import type { Dict, TemplateBinding } from '../../types/observability'
import { COMPONENT_TYPES, confirmAction, formatTime, prettyJson, statusTagType } from '../../utils/observability'

const bindings = ref<TemplateBinding[]>([])
const loading = ref(false)
const reconciling = ref(false)

const syncRuns = ref<Dict[]>([])
const runsLoading = ref(false)
const runsFilter = reactive({ component_type: '' })

const diffVisible = ref(false)
const diffLoading = ref(false)
const diffTitle = ref('')
const diffData = ref<any>(null)

const rollbackVisible = ref(false)
const rollbackSaving = ref(false)
const rollbackRow = ref<TemplateBinding | null>(null)
const rollbackTemplateId = ref<number | undefined>(undefined)

const dryRunVisible = ref(false)
const dryRunResult = ref<any>(null)
const busyId = ref<number | null>(null)

const digestState = (row: TemplateBinding) => {
  if (!row.expected_digest || !row.applied_digest) return { label: '未比对', type: 'info' as const }
  return row.expected_digest === row.applied_digest
    ? { label: '一致', type: 'success' as const }
    : { label: '漂移', type: 'warning' as const }
}

async function loadBindings() {
  loading.value = true
  try {
    const res = await fetchTemplateBindings()
    bindings.value = res.items || []
  } catch (reason) {
    ElMessage.error(`加载绑定失败：${errorMessage(reason)}`)
  } finally {
    loading.value = false
  }
}

async function loadSyncRuns() {
  runsLoading.value = true
  try {
    const res = await fetchTemplateSyncRuns({ component_type: runsFilter.component_type || undefined, limit: 50 })
    syncRuns.value = res.items || []
  } catch (reason) {
    ElMessage.error(`加载同步记录失败：${errorMessage(reason)}`)
  } finally {
    runsLoading.value = false
  }
}

async function reload() {
  await Promise.all([loadBindings(), loadSyncRuns()])
}

async function runReconcile() {
  reconciling.value = true
  try {
    const res = await reconcileTemplates()
    ElMessage.success(`全量对账完成：${JSON.stringify(res)}`)
    await reload()
  } catch (reason) {
    ElMessage.error(`对账失败：${errorMessage(reason)}`)
  } finally {
    reconciling.value = false
  }
}

async function showDiff(row: TemplateBinding) {
  diffVisible.value = true
  diffLoading.value = true
  diffTitle.value = `配置差异 · ${row.component_type} (${row.template_key} v${row.template_version})`
  diffData.value = null
  try {
    diffData.value = await fetchBindingDiff(row.id)
  } catch (reason) {
    ElMessage.error(`获取差异失败：${errorMessage(reason)}`)
  } finally {
    diffLoading.value = false
  }
}

function diffItems(data: any): any[] {
  if (Array.isArray(data)) return data
  if (Array.isArray(data?.items)) return data.items
  if (Array.isArray(data?.diffs)) return data.diffs
  if (Array.isArray(data?.changes)) return data.changes
  return []
}

async function doSync(row: TemplateBinding, dryRun: boolean) {
  busyId.value = row.id
  try {
    const res = await syncBinding(row.id, dryRun)
    if (dryRun) {
      dryRunResult.value = res
      dryRunVisible.value = true
    } else {
      ElMessage.success('同步执行完成')
      await reload()
    }
  } catch (reason) {
    ElMessage.error(`${dryRun ? '试算' : '同步'}失败：${errorMessage(reason)}`)
  } finally {
    busyId.value = null
  }
}

function openRollback(row: TemplateBinding) {
  rollbackRow.value = row
  rollbackTemplateId.value = undefined
  rollbackVisible.value = true
}

async function submitRollback() {
  if (!rollbackRow.value) return
  rollbackSaving.value = true
  try {
    await rollbackBinding(rollbackRow.value.id, rollbackTemplateId.value || undefined)
    ElMessage.success('回滚完成')
    rollbackVisible.value = false
    await reload()
  } catch (reason) {
    ElMessage.error(`回滚失败：${errorMessage(reason)}`)
  } finally {
    rollbackSaving.value = false
  }
}

async function doUnbind(row: TemplateBinding) {
  if (!(await confirmAction(`确认解绑 ${row.component_type}？对应托管采集资源将被清理，自动对账不再恢复。`, '解绑确认'))) return
  try {
    await unbindTemplate(row.id)
    ElMessage.success('已解绑')
    await reload()
  } catch (reason) {
    ElMessage.error(`解绑失败：${errorMessage(reason)}`)
  }
}

defineExpose({ reload })
onMounted(reload)
</script>

<template>
  <div>
    <div class="obs-toolbar">
      <div class="obs-toolbar-left">
        <el-button type="primary" :loading="reconciling" @click="runReconcile">立即全量对账</el-button>
        <span class="obs-muted">系统也会按周期自动检测漂移并修复托管采集资源</span>
      </div>
      <div class="obs-toolbar-right">
        <el-button :loading="loading" @click="reload"><el-icon><Refresh /></el-icon>刷新</el-button>
      </div>
    </div>

    <el-table v-loading="loading" :data="bindings" class="data-table" size="small">
      <el-table-column label="组件类型" width="165">
        <template #default="{ row }"><b>{{ row.component_type }}</b></template>
      </el-table-column>
      <el-table-column label="绑定模板" min-width="185">
        <template #default="{ row }">
          <div class="obs-cell-stack">
            <span class="obs-code-cell">{{ row.template_key || '—' }}</span>
            <small>版本 v{{ row.template_version }}</small>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="105">
        <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag></template>
      </el-table-column>
      <el-table-column label="健康状态" width="105">
        <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.health_status)">{{ row.health_status || '—' }}</el-tag></template>
      </el-table-column>
      <el-table-column label="配置摘要" width="100">
        <template #default="{ row }"><el-tag size="small" :type="digestState(row).type">{{ digestState(row).label }}</el-tag></template>
      </el-table-column>
      <el-table-column label="对账次数" width="85">
        <template #default="{ row }">{{ row.reconcile_count ?? 0 }}</template>
      </el-table-column>
      <el-table-column label="最近同步 / 心跳" min-width="175">
        <template #default="{ row }">
          <div class="obs-cell-stack">
            <span>{{ formatTime(row.last_sync_at) }}</span>
            <small>心跳：{{ formatTime(row.heartbeat_at) }}</small>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="最近错误" min-width="150" show-overflow-tooltip>
        <template #default="{ row }"><span :style="row.last_error ? 'color:#c45656' : ''">{{ row.last_error || '—' }}</span></template>
      </el-table-column>
      <el-table-column label="操作" width="275" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="showDiff(row)">差异</el-button>
          <el-button link type="success" size="small" :loading="busyId === row.id" @click="doSync(row, false)">同步</el-button>
          <el-button link size="small" :loading="busyId === row.id" @click="doSync(row, true)">试算</el-button>
          <el-button link type="warning" size="small" @click="openRollback(row)">回滚</el-button>
          <el-button link type="danger" size="small" @click="doUnbind(row)">解绑</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div class="obs-subhead">
      <h3>同步记录</h3>
      <div class="obs-toolbar-right">
        <el-select v-model="runsFilter.component_type" clearable placeholder="全部组件" size="small" style="width:180px" @change="loadSyncRuns">
          <el-option v-for="item in COMPONENT_TYPES" :key="item.value" :label="item.label" :value="item.value" />
        </el-select>
        <el-button size="small" :loading="runsLoading" @click="loadSyncRuns">刷新记录</el-button>
      </div>
    </div>
    <el-table v-loading="runsLoading" :data="syncRuns" class="data-table" size="small" max-height="360">
      <el-table-column prop="component_type" label="组件类型" width="175" />
      <el-table-column prop="trigger_type" label="触发方式" width="130">
        <template #default="{ row }">{{ row.trigger_type || row.trigger || '—' }}</template>
      </el-table-column>
      <el-table-column label="结果" width="110">
        <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.status)">{{ row.status }}</el-tag></template>
      </el-table-column>
      <el-table-column label="开始时间" min-width="170">
        <template #default="{ row }">{{ formatTime(row.started_at) }}</template>
      </el-table-column>
      <el-table-column label="结束时间" min-width="170">
        <template #default="{ row }">{{ formatTime(row.finished_at) }}</template>
      </el-table-column>
      <el-table-column label="错误信息" min-width="220" show-overflow-tooltip>
        <template #default="{ row }">{{ row.error_message || row.message || '—' }}</template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="diffVisible" :title="diffTitle" width="840px">
      <div v-loading="diffLoading">
        <template v-if="diffData !== null">
          <el-table v-if="diffItems(diffData).length" :data="diffItems(diffData)" class="data-table" size="small" max-height="420">
            <el-table-column v-for="(_, key) in diffItems(diffData)[0]" :key="key" :prop="key" :label="String(key)" min-width="150" show-overflow-tooltip />
          </el-table>
          <pre v-else class="obs-json" style="max-height:460px">{{ prettyJson(diffData) }}</pre>
        </template>
      </div>
    </el-dialog>

    <el-dialog v-model="dryRunVisible" title="同步试算（Dry-Run）结果" width="780px">
      <pre class="obs-json" style="max-height:480px">{{ prettyJson(dryRunResult) }}</pre>
    </el-dialog>

    <el-dialog v-model="rollbackVisible" title="回滚采集模板绑定" width="520px">
      <el-alert type="warning" :closable="false" show-icon style="margin-bottom:12px"
        :title="rollbackRow?.previous_template_id ? `不填写目标模板 ID 时将默认回滚到上一绑定模板 (#${rollbackRow.previous_template_id})` : '未记录上一模板 ID，请指定要回滚到的已发布模板 ID'" />
      <el-form label-width="110px">
        <el-form-item label="目标模板 ID">
          <el-input-number v-model="rollbackTemplateId" :min="1" placeholder="可选" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="rollbackVisible = false">取消</el-button>
        <el-button type="primary" :loading="rollbackSaving" @click="submitRollback">确认回滚</el-button>
      </template>
    </el-dialog>
  </div>
</template>
