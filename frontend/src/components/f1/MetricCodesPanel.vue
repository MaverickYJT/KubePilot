<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh, Search } from '@element-plus/icons-vue'
import { fetchMetricCodes } from '../../api/f1'
import { errorMessage } from '../../api/http'
import type { MetricCode } from '../../types/observability'
import { COMPONENT_TYPES, asArray, componentLabel } from '../../utils/observability'

const filters = reactive({ component_type: '', keyword: '' })
const allItems = ref<MetricCode[]>([])
const total = ref(0)
const families = ref<Array<{ prefix: string; count: number }>>([])
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)

const pageItems = computed(() => {
  if (allItems.value.length > pageSize.value) {
    const start = (page.value - 1) * pageSize.value
    return allItems.value.slice(start, start + pageSize.value)
  }
  return allItems.value
})
const totalCount = computed(() => Math.max(total.value, allItems.value.length))

async function load() {
  loading.value = true
  try {
    const res = await fetchMetricCodes({
      component_type: filters.component_type || undefined,
      keyword: filters.keyword || undefined,
      page: page.value,
      page_size: pageSize.value,
    })
    allItems.value = res.items || []
    total.value = res.total || allItems.value.length
    families.value = res.families || []
  } catch (reason) {
    ElMessage.error(`加载指标码失败：${errorMessage(reason)}`)
  } finally {
    loading.value = false
  }
}

function search() {
  page.value = 1
  load()
}

function reset() {
  filters.component_type = ''
  filters.keyword = ''
  search()
}

function clickFamily(prefix: string) {
  filters.keyword = prefix
  search()
}

onMounted(load)
</script>

<template>
  <div>
    <div class="obs-filter">
      <el-select v-model="filters.component_type" clearable placeholder="全部组件类型" @change="search">
        <el-option label="全部组件" value="" />
        <el-option v-for="item in COMPONENT_TYPES" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <el-input v-model="filters.keyword" clearable placeholder="搜索指标码 / 名称 / 说明" class="wide" @keyup.enter="search" @clear="search" />
      <el-button type="primary" :loading="loading" @click="search"><el-icon><Search /></el-icon>查询</el-button>
      <el-button @click="reset">重置</el-button>
      <el-button :loading="loading" @click="load"><el-icon><Refresh /></el-icon>刷新</el-button>
    </div>

    <div v-if="families.length" class="obs-tag-list" style="margin-bottom:12px">
      <span class="obs-muted" style="margin-right:4px">指标族：</span>
      <el-tag
        v-for="family in families"
        :key="family.prefix"
        size="small"
        effect="plain"
        class="obs-clickable"
        @click="clickFamily(family.prefix)"
      >{{ family.prefix }} ({{ family.count }})</el-tag>
    </div>

    <el-table v-loading="loading" :data="pageItems" class="data-table" size="small">
      <el-table-column prop="code" label="指标码" min-width="210">
        <template #default="{ row }"><span class="obs-code-cell">{{ row.code }}</span></template>
      </el-table-column>
      <el-table-column prop="name" label="名称" min-width="170" show-overflow-tooltip />
      <el-table-column label="组件类型" width="155">
        <template #default="{ row }">{{ componentLabel(row.component_type) }}</template>
      </el-table-column>
      <el-table-column prop="unit" label="单位" width="95">
        <template #default="{ row }"><span class="obs-mono">{{ row.unit || '—' }}</span></template>
      </el-table-column>
      <el-table-column prop="type" label="类型" width="105">
        <template #default="{ row }">{{ row.type || '—' }}</template>
      </el-table-column>
      <el-table-column label="标签" min-width="170">
        <template #default="{ row }">
          <div class="obs-tag-list">
            <span v-for="tag in asArray<string>(row.tags).slice(0, 5)" :key="tag" class="soft-tag">{{ tag }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="description" label="说明" min-width="240" show-overflow-tooltip />
    </el-table>

    <div class="obs-pagination">
      <el-pagination
        v-model:current-page="page"
        v-model:page-size="pageSize"
        :total="totalCount"
        :page-sizes="[20, 50, 100]"
        layout="total, sizes, prev, pager, next, jumper"
        background
        @change="load"
      />
    </div>
  </div>
</template>
