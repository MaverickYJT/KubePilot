<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Plus, View, EditPen, Delete } from '@element-plus/icons-vue'
import type { DeploymentCreatePayload, DeploymentRecord, DeploymentUpdatePayload } from '../types/api'
import { createDeployment, deleteDeployment, fetchDeployment, fetchDeployments, updateDeployment } from '../api/operations'
import { errorMessage } from '../api/http'
import StatusPill from '../components/StatusPill.vue'

const items = ref<DeploymentRecord[]>([])
const loading = ref(false)
const error = ref('')
const namespace = ref('')
const nameFilter = ref('')
const labelSelector = ref('')
const dialogVisible = ref(false)
const detailVisible = ref(false)
const editing = ref(false)
const saving = ref(false)
const detail = ref<DeploymentRecord | null>(null)
const form = reactive({ name: '', namespace: 'kubepilot', replicas: 1, container_name: '', image: '', port: undefined as number | undefined, labels: '', cpuRequest: '', memoryRequest: '', cpuLimit: '', memoryLimit: '' })
const editForm = reactive({ replicas: 1, image: '', cpuRequest: '', memoryRequest: '', cpuLimit: '', memoryLimit: '' })

const load = async () => {
  loading.value = true
  error.value = ''
  try { items.value = await fetchDeployments({ namespace: namespace.value || undefined, name: nameFilter.value || undefined, label_selector: labelSelector.value || undefined }) } catch (reason) { error.value = errorMessage(reason) } finally { loading.value = false }
}
const deploymentName = (row: DeploymentRecord) => row.metadata?.name || row.name || ''
const deploymentNamespace = (row: DeploymentRecord) => row.metadata?.namespace || row.namespace || ''
const deploymentLabels = (row: DeploymentRecord) => row.metadata?.labels || row.labels || {}
const deploymentContainers = (row: DeploymentRecord) => row.container_info || row.containers || row.pod_template?.containers || row.spec?.pod_template?.containers || []
const deploymentContainerName = (row: DeploymentRecord) => row.container_name || deploymentContainers(row)[0]?.name || ''
const deploymentImage = (row: DeploymentRecord) => row.image || deploymentContainers(row)[0]?.image || ''
const replicaCount = (row: DeploymentRecord, field: 'replicas' | 'ready_replicas' | 'available_replicas') => row[field] ?? row.status?.[field] ?? (field === 'replicas' ? row.spec?.replicas : undefined) ?? 0
const deploymentPort = (row: DeploymentRecord) => row.container_port || deploymentContainers(row)[0]?.ports?.[0]
const openCreate = () => {
  Object.assign(form, { name: '', namespace: namespace.value || 'kubepilot', replicas: 1, container_name: '', image: '', port: undefined, labels: '', cpuRequest: '', memoryRequest: '', cpuLimit: '', memoryLimit: '' })
  dialogVisible.value = true
}
const resourceMap = (cpu: string, memory: string) => Object.fromEntries([['cpu', cpu.trim()], ['memory', memory.trim()]].filter(([, value]) => value)) as Record<string, string>
const parseLabels = (value: string) => Object.fromEntries(value.split(',').map((entry) => entry.trim()).filter(Boolean).map((entry) => { const separator = entry.indexOf('='); return separator > 0 ? [entry.slice(0, separator).trim(), entry.slice(separator + 1).trim()] : ['', ''] }).filter(([key, label]) => key && label)) as Record<string, string>
const submitCreate = async () => {
  saving.value = true
  try {
    const payload: DeploymentCreatePayload = { name: form.name, namespace: form.namespace, replicas: form.replicas, container_name: form.container_name || form.name, image: form.image, labels: parseLabels(form.labels), requests: resourceMap(form.cpuRequest, form.memoryRequest), limits: resourceMap(form.cpuLimit, form.memoryLimit) }
    if (form.port) payload.container_port = form.port
    await createDeployment(payload)
    ElMessage.success('Deployment 已创建')
    dialogVisible.value = false
    await load()
  } catch (reason) { ElMessage.error(`创建失败：${errorMessage(reason)}`) } finally { saving.value = false }
}
const showDetails = async (row: DeploymentRecord) => {
  detailVisible.value = true
  detail.value = row
  try { detail.value = await fetchDeployment(deploymentName(row), deploymentNamespace(row)) } catch (reason) { ElMessage.error(`详情加载失败：${errorMessage(reason)}`) }
}
const openEdit = (row: DeploymentRecord) => {
  detail.value = row
  Object.assign(editForm, { replicas: replicaCount(row, 'replicas'), image: deploymentImage(row) || '', cpuRequest: '', memoryRequest: '', cpuLimit: '', memoryLimit: '' })
  editing.value = true
}
const submitUpdate = async () => {
  if (!detail.value) return
  saving.value = true
  try {
    const payload: DeploymentUpdatePayload = { replicas: editForm.replicas, image: editForm.image }
    const requests = resourceMap(editForm.cpuRequest, editForm.memoryRequest)
    const limits = resourceMap(editForm.cpuLimit, editForm.memoryLimit)
    if (Object.keys(requests).length) payload.requests = requests
    if (Object.keys(limits).length) payload.limits = limits
    await updateDeployment(deploymentName(detail.value), deploymentNamespace(detail.value), payload)
    ElMessage.success('Deployment 已更新')
    editing.value = false
    await load()
    if (detailVisible.value) await showDetails(detail.value)
  } catch (reason) { ElMessage.error(`更新失败：${errorMessage(reason)}`) } finally { saving.value = false }
}
const remove = async (row: DeploymentRecord) => {
  try {
    await ElMessageBox.confirm(`确定删除 ${deploymentNamespace(row)}/${deploymentName(row)}？此操作无法撤销。`, '删除 Deployment', { confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning' })
    await deleteDeployment(deploymentName(row), deploymentNamespace(row))
    ElMessage.success('Deployment 已删除')
    await load()
  } catch (reason) {
    if (reason !== 'cancel' && reason !== 'close') ElMessage.error(`删除失败：${errorMessage(reason)}`)
  }
}
const replicaLabel = (row: DeploymentRecord) => `${replicaCount(row, 'ready_replicas')}/${replicaCount(row, 'replicas')}`
onMounted(load)
</script>

<template>
  <div class="page-heading"><div><div class="eyebrow">APPLICATIONS / DEPLOYMENTS</div><h1>部署管理 <span class="heading-period">Deployments</span></h1><p class="page-subtitle">管理工作负载版本、副本与容器资源配置。</p></div><div class="heading-actions"><el-button class="refresh-button" :loading="loading" @click="load"><el-icon><Refresh /></el-icon>刷新数据</el-button><el-button type="primary" class="create-button" @click="openCreate"><el-icon><Plus /></el-icon>创建部署</el-button></div></div>
  <section class="panel table-panel"><div class="filter-bar"><div class="filter-title"><div class="eyebrow">KUBERNETES / APPS</div><h2>Deployment 列表</h2></div><div class="filters"><el-input v-model="namespace" clearable placeholder="命名空间（全部）" class="filter-select" @keyup.enter="load" /><el-input v-model="nameFilter" clearable placeholder="Deployment 名称" class="filter-select" @keyup.enter="load" /><el-input v-model="labelSelector" clearable placeholder="标签选择器，如 app=web" class="filter-select" @keyup.enter="load" /><el-button class="refresh-button" :loading="loading" @click="load">筛选</el-button></div></div><el-alert v-if="error" :title="`Deployment 数据不可用：${error}`" type="error" :closable="false" show-icon class="table-alert" /><el-table v-loading="loading" :data="items" row-key="name" empty-text="暂无 Deployment" class="data-table"><el-table-column label="名称" min-width="205"><template #default="{ row }"><div class="pod-name-cell"><span class="pod-glyph">▤</span><div><b>{{ deploymentName(row) }}</b><small>{{ deploymentContainerName(row) || '容器名称未返回' }}</small></div></div></template></el-table-column><el-table-column label="命名空间" min-width="130"><template #default="{ row }"><span class="namespace-tag">{{ deploymentNamespace(row) }}</span></template></el-table-column><el-table-column label="镜像" min-width="260"><template #default="{ row }"><code class="deployment-image">{{ deploymentImage(row) || '—' }}</code></template></el-table-column><el-table-column label="就绪副本" width="125"><template #default="{ row }"><span class="replica-count" :class="{ 'replica-ready': replicaCount(row, 'ready_replicas') >= replicaCount(row, 'replicas') }">{{ replicaLabel(row) }}</span></template></el-table-column><el-table-column label="可用" width="100"><template #default="{ row }"><StatusPill :value="replicaCount(row, 'available_replicas') >= replicaCount(row, 'replicas') ? 'ready' : 'pending'" :label="`${replicaCount(row, 'available_replicas') ?? 0}/${replicaCount(row, 'replicas') ?? 0}`" /></template></el-table-column><el-table-column label="操作" width="185" fixed="right"><template #default="{ row }"><div class="row-actions"><el-button text class="action-link" @click="showDetails(row)"><el-icon><View /></el-icon>详情</el-button><el-button text class="action-link" @click="openEdit(row)"><el-icon><EditPen /></el-icon>调整</el-button><el-button text class="action-link danger-link" @click="remove(row)"><el-icon><Delete /></el-icon></el-button></div></template></el-table-column></el-table><div class="table-footer"><span>数据来源：Kubernetes Apps API</span><span>{{ items.length }} 个 Deployment <i class="live-dot" /></span></div></section>

  <el-dialog v-model="dialogVisible" title="创建 Deployment" width="620px" destroy-on-close><div class="dialog-intro">设置工作负载身份、镜像与资源请求。命名空间将由后端策略校验。</div><el-form label-position="top" class="operation-form"><div class="form-grid"><el-form-item label="Deployment 名称" required><el-input v-model="form.name" placeholder="例如：web-api" /></el-form-item><el-form-item label="命名空间" required><el-input v-model="form.namespace" placeholder="kubepilot" /></el-form-item><el-form-item label="镜像" required class="form-span"><el-input v-model="form.image" placeholder="registry.example.com/app:tag" /></el-form-item><el-form-item label="容器名称"><el-input v-model="form.container_name" :placeholder="form.name || '默认使用 Deployment 名称'" /></el-form-item><el-form-item label="容器端口"><el-input-number v-model="form.port" :min="1" :max="65535" controls-position="right" /></el-form-item><el-form-item label="期望副本"><el-input-number v-model="form.replicas" :min="0" :max="100" controls-position="right" /></el-form-item><el-form-item label="标签（逗号分隔 key=value）" class="form-span"><el-input v-model="form.labels" placeholder="app=web, team=platform" /></el-form-item><div class="form-section-title form-span">资源配置 <small>CPU 与内存使用 Kubernetes quantity 格式</small></div><el-form-item label="CPU Request"><el-input v-model="form.cpuRequest" placeholder="100m" /></el-form-item><el-form-item label="Memory Request"><el-input v-model="form.memoryRequest" placeholder="128Mi" /></el-form-item><el-form-item label="CPU Limit"><el-input v-model="form.cpuLimit" placeholder="500m" /></el-form-item><el-form-item label="Memory Limit"><el-input v-model="form.memoryLimit" placeholder="512Mi" /></el-form-item></div></el-form><template #footer><el-button @click="dialogVisible = false">取消</el-button><el-button type="primary" :loading="saving" :disabled="!form.name || !form.namespace || !form.image" @click="submitCreate">创建部署</el-button></template></el-dialog>

  <el-dialog v-model="detailVisible" title="Deployment 详情" width="620px"><template v-if="detail"><div class="detail-title"><div class="deployment-detail-mark">▤</div><div><h3>{{ deploymentName(detail) }}</h3><span>{{ deploymentNamespace(detail) }} · {{ deploymentContainerName(detail) || 'container' }}</span></div><StatusPill :value="replicaCount(detail, 'ready_replicas') >= replicaCount(detail, 'replicas') ? 'ready' : 'pending'" :label="`${replicaCount(detail, 'ready_replicas')}/${replicaCount(detail, 'replicas')} 就绪`" /></div><div class="detail-grid"><div><span>镜像</span><code>{{ deploymentImage(detail) || '—' }}</code></div><div><span>期望副本</span><b>{{ replicaCount(detail, 'replicas') }}</b></div><div><span>就绪副本</span><b>{{ replicaCount(detail, 'ready_replicas') }}</b></div><div><span>可用副本</span><b>{{ replicaCount(detail, 'available_replicas') }}</b></div><div><span>容器端口</span><b>{{ deploymentPort(detail) || '未配置' }}</b></div><div><span>UID</span><b>{{ detail.uid || detail.metadata?.uid || '—' }}</b></div></div><div class="detail-labels"><span class="eyebrow">LABELS</span><div v-if="Object.keys(deploymentLabels(detail)).length" class="tag-stack"><span v-for="(value, key) in deploymentLabels(detail)" :key="key" class="soft-tag">{{ key }}={{ value }}</span></div><span v-else class="muted-cell">未设置 labels</span><span class="eyebrow">SELECTOR</span><pre class="detail-json">{{ JSON.stringify(detail.selector || detail.spec?.selector || {}, null, 2) }}</pre><span class="eyebrow">CONTAINERS / RESOURCES</span><pre class="detail-json">{{ JSON.stringify(deploymentContainers(detail), null, 2) }}</pre><span class="eyebrow">CONDITIONS</span><pre class="detail-json">{{ JSON.stringify(detail.conditions || detail.status?.conditions || [], null, 2) }}</pre></div></template><template #footer><el-button @click="detailVisible = false">关闭</el-button><el-button type="primary" @click="openEdit(detail!)">调整配置</el-button></template></el-dialog>

  <el-dialog v-model="editing" title="调整 Deployment" width="560px"><div class="dialog-intro">更新 {{ detail ? deploymentNamespace(detail) : '' }}/{{ detail ? deploymentName(detail) : '' }} 的副本、镜像和资源配置。</div><el-form label-position="top" class="operation-form"><div class="form-grid"><el-form-item label="期望副本"><el-input-number v-model="editForm.replicas" :min="0" :max="100" controls-position="right" /></el-form-item><el-form-item label="容器镜像" class="form-span"><el-input v-model="editForm.image" /></el-form-item><div class="form-section-title form-span">资源配置（留空不变）</div><el-form-item label="CPU Request"><el-input v-model="editForm.cpuRequest" placeholder="保持当前值" /></el-form-item><el-form-item label="Memory Request"><el-input v-model="editForm.memoryRequest" placeholder="保持当前值" /></el-form-item><el-form-item label="CPU Limit"><el-input v-model="editForm.cpuLimit" placeholder="保持当前值" /></el-form-item><el-form-item label="Memory Limit"><el-input v-model="editForm.memoryLimit" placeholder="保持当前值" /></el-form-item></div></el-form><template #footer><el-button @click="editing = false">取消</el-button><el-button type="primary" :loading="saving" :disabled="!editForm.image" @click="submitUpdate">保存更改</el-button></template></el-dialog>
</template>

<style scoped>
.heading-actions{display:flex;gap:8px}.create-button{height:32px;border-radius:6px;font-size:10px;padding:0 12px;background:#287b58;border-color:#287b58}.create-button:hover{background:#1e6849;border-color:#1e6849}.create-button .el-icon{margin-right:5px}.deployment-image{font:9px var(--mono);color:#65756b;overflow-wrap:anywhere}.replica-count{font:10px var(--mono);color:#a16c36}.replica-ready{color:#32805c}.row-actions{display:flex;align-items:center;gap:2px}.action-link{font-size:9px;color:#50715e;padding:4px}.action-link .el-icon{margin-right:2px}.danger-link{color:#b66257}.dialog-intro{font-size:10px;color:#8a968e;margin:-8px 0 18px}.operation-form .form-grid{display:grid;grid-template-columns:1fr 1fr;gap:0 14px}.operation-form :deep(.el-form-item){margin-bottom:13px}.operation-form :deep(.el-form-item__label){font-size:10px;color:#637168;padding-bottom:5px}.operation-form :deep(.el-input__wrapper),.operation-form :deep(.el-input-number){min-height:32px;box-shadow:0 0 0 1px #e6ebe6 inset;border-radius:5px;width:100%}.operation-form :deep(.el-input__inner){font-size:10px}.form-span{grid-column:span 2}.form-section-title{border-top:1px solid #edf0ed;padding-top:14px;margin:2px 0 10px;font-size:10px;font-weight:600;color:#44564b}.form-section-title small{font-size:9px;color:#9aa49d;font-weight:400;margin-left:8px}.detail-title{display:flex;align-items:center;gap:11px;padding:3px 0 17px;border-bottom:1px solid #edf0ed}.deployment-detail-mark{width:37px;height:37px;border-radius:9px;background:#edf5ef;color:#438060;display:grid;place-items:center;font-size:17px}.detail-title>div:nth-child(2){flex:1}.detail-title h3{margin:0 0 5px;font-size:13px}.detail-title span{font-size:9px;color:#94a097}.detail-grid{display:grid;grid-template-columns:1fr 1fr;gap:0 18px}.detail-grid>div{min-height:59px;border-bottom:1px solid #f0f2f0;display:grid;align-content:center;gap:5px}.detail-grid span{font-size:9px;color:#9aa49d}.detail-grid b{font:10px var(--mono);color:#55645a}.detail-grid code{font:9px var(--mono);color:#65756b;overflow-wrap:anywhere}.detail-labels{display:grid;gap:9px;padding-top:15px}.detail-labels .tag-stack{flex-wrap:wrap}@media(max-width:600px){.heading-actions{gap:4px}.operation-form .form-grid{grid-template-columns:1fr}.form-span{grid-column:auto}.form-section-title{grid-column:auto}.detail-grid{gap:0 10px}}
</style>
