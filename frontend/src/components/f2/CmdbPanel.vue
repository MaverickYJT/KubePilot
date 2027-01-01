<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh, Search } from '@element-plus/icons-vue'
import { fetchCmdbRecords, syncCmdb, updateCmdbRecord } from '../../api/f2'
import { errorMessage } from '../../api/http'
import type { CmdbRecord } from '../../types/observability'
import { asArray, formatTime, statusTagType } from '../../utils/observability'

const filters = reactive({ namespace: '', app_type: '', keyword: '' })
const rows = ref<CmdbRecord[]>([])
const total = ref(0)
const loading = ref(false)
const syncing = ref(false)
const page = ref(1)
const pageSize = ref(20)

const editVisible = ref(false)
const editSaving = ref(false)
const editRow = ref<CmdbRecord | null>(null)
const editForm = reactive({ app_type: '', framework: '', module_type: '' })

async function load() {
  loading.value = true
  try {
    const res = await fetchCmdbRecords({ ...filters, page: page.value, page_size: pageSize.value })
    rows.value = res.items || []
    total.value = res.total || 0
  } catch (reason) {
    ElMessage.error(`加载 CMDB 记录失败：${errorMessage(reason)}`)
  } finally {
    loading.value = false
  }
}

function search() {
  page.value = 1
  load()
}

async function retrySync() {
  syncing.value = true
  try {
    const res = await syncCmdb()
    ElMessage.success(`CMDB 同步完成：${JSON.stringify(res)}`)
    await load()
  } catch (reason) {
    ElMessage.error(`CMDB 同步失败：${errorMessage(reason)}`)
  } finally {
    syncing.value = false
  }
}

function openEdit(row: CmdbRecord) {
  editRow.value = row
  editForm.app_type = row.app_type || ''
  editForm.framework = row.framework || ''
  editForm.module_type = row.module_type || ''
  editVisible.value = true
}

async function saveEdit() {
  if (!editRow.value) return
  editSaving.value = true
  try {
    await updateCmdbRecord(editRow.value.id, {
      app_type: editForm.app_type || undefined,
      framework: editForm.framework || undefined,
      module_type: editForm.module_type || undefined,
    })
    ElMessage.success('CMDB 记录已更新（version+1），已回写关联服务画像并驱动监控策略重新对账')
    editVisible.value = false
    await load()
  } catch (reason) {
    ElMessage.error(`保存失败：${errorMessage(reason)}`)
  } finally {
    editSaving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div>
    <div class="obs-filter">
      <el-input v-model="filters.namespace" clearable placeholder="命名空间" @keyup.enter="search" />
      <el-select v-model="filters.app_type" clearable filterable allow-create placeholder="应用类型" @change="search">
        <el-option v-for="item in ['JAVA', 'SPRING', 'TOMCAT', 'TONGWEB', 'THS', 'UNKNOWN']" :key="item" :label="item" :value="item" />
      </el-select>
      <el-input v-model="filters.keyword" clearable placeholder="工作负载名称关键词" class="wide" @keyup.enter="search" />
      <el-button type="primary" :loading="loading" @click="search"><el-icon><Search /></el-icon>查询</el-button>
      <div style="flex:1"></div>
      <el-button :loading="syncing" @click="retrySync">重试同步失败</el-button>
      <el-button :loading="loading" @click="load"><el-icon><Refresh /></el-icon>刷新</el-button>
    </div>
    <div class="obs-muted" style="margin-bottom:10px">
      本地 CMDB 按 命名空间/工作负载 聚合维护应用类型、框架与版本模型；人工修正会回写画像并触发监控策略映射重新绑定。
    </div>

    <el-table v-loading="loading" :data="rows" class="data-table" size="small">
      <el-table-column prop="namespace" label="命名空间" width="125">
        <template #default="{ row }"><span class="namespace-tag">{{ row.namespace }}</span></template>
      </el-table-column>
      <el-table-column label="工作负载" min-width="175" show-overflow-tooltip>
        <template #default="{ row }">{{ row.workload_kind }}/{{ row.workload_name }}</template>
      </el-table-column>
      <el-table-column label="应用类型" width="105">
        <template #default="{ row }">
          <el-tag size="small" :type="row.app_type === 'UNKNOWN' ? 'info' : 'primary'">{{ row.app_type }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="framework" label="框架" width="125" show-overflow-tooltip>
        <template #default="{ row }">{{ row.framework || '—' }}</template>
      </el-table-column>
      <el-table-column prop="module_type" label="模块类型" width="115" show-overflow-tooltip>
        <template #default="{ row }">{{ row.module_type || '—' }}</template>
      </el-table-column>
      <el-table-column label="观测版本" min-width="150">
        <template #default="{ row }">
          <div class="obs-tag-list">
            <span v-for="v in asArray<string>(row.versions).slice(0, 4)" :key="v" class="soft-tag">{{ v }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="source" label="来源" width="95" />
      <el-table-column prop="version" label="版本号" width="80" />
      <el-table-column label="同步状态" width="105">
        <template #default="{ row }"><el-tag size="small" :type="statusTagType(row.sync_status)">{{ row.sync_status }}</el-tag></template>
      </el-table-column>
      <el-table-column label="最近错误" min-width="150" show-overflow-tooltip>
        <template #default="{ row }">{{ row.last_error || '—' }}</template>
      </el-table-column>
      <el-table-column label="更新时间" min-width="160">
        <template #default="{ row }">{{ formatTime(row.updated_at) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="85" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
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

    <el-dialog v-model="editVisible" :title="`编辑 CMDB 模型 · ${editRow?.namespace || ''}/${editRow?.workload_name || ''}`" width="520px">
      <el-form label-width="100px" label-position="left">
        <el-form-item label="应用类型" required>
          <el-select v-model="editForm.app_type" filterable allow-create>
            <el-option v-for="item in ['JAVA', 'SPRING', 'TOMCAT', 'TONGWEB', 'THS', 'UNKNOWN']" :key="item" :label="item" :value="item" />
          </el-select>
        </el-form-item>
        <el-form-item label="框架"><el-input v-model="editForm.framework" placeholder="如 spring-boot / tongweb / ths" /></el-form-item>
        <el-form-item label="模块类型"><el-input v-model="editForm.module_type" placeholder="可选" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="editSaving" @click="saveEdit">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>
