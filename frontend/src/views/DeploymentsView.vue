<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Plus, View, EditPen, Delete } from '@element-plus/icons-vue'
import type { DeploymentCreatePayload, DeploymentRecord, DeploymentUpdatePayload, NodeRecord, NodeSelectorRequirement, NodeSelectorTerm, Scheduling } from '../types/api'
import { createDeployment, deleteDeployment, fetchDeployment, fetchDeployments, fetchNodeTaints, updateDeployment } from '../api/operations'
import { fetchNodes } from '../api/kubernetes'
import { errorMessage, isConflict } from '../api/http'
import StatusPill from '../components/StatusPill.vue'

type Operator = NodeSelectorRequirement['operator']
type ExpressionDraft = { key: string; operator: Operator; values: string }
type RequiredDraft = ExpressionDraft & { group: number; target: 'match_expressions' | 'match_fields' }
type PreferredDraft = ExpressionDraft & { group: number; weight: number; target: 'match_expressions' | 'match_fields' }
type TolerationDraft = { key: string; operator: 'Equal' | 'Exists'; value: string; effect: '' | 'NoSchedule' | 'PreferNoSchedule' | 'NoExecute'; toleration_seconds?: number }
type ScheduleDraft = { nodeSelector: Array<{ key: string; value: string }>; required: RequiredDraft[]; preferred: PreferredDraft[]; tolerations: TolerationDraft[] }
const emptySchedule = (): ScheduleDraft => ({ nodeSelector: [], required: [], preferred: [], tolerations: [] })
const blankExpression = (): ExpressionDraft => ({ key: '', operator: 'In', values: '' })
const nextGroup = (rules: Array<{ group: number }>) => Math.max(-1, ...rules.map((item) => item.group)) + 1
const router = useRouter()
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
const form = reactive({ name: '', namespace: 'kubepilot', replicas: 1, container_name: '', image: '', port: undefined as number | undefined, labels: '', cpuRequest: '', memoryRequest: '', cpuLimit: '', memoryLimit: '', scheduling: emptySchedule() })
const editForm = reactive({ replicas: 1, image: '', cpuRequest: '', memoryRequest: '', cpuLimit: '', memoryLimit: '', scheduling: emptySchedule() })
const originalScheduling = ref('')
const originalReplicas = ref(1)
const originalImage = ref('')
const updateRequestId = ref<string | null>(null)
const createRequestId = ref<string | null>(null)
const deleteRequestIds = new Map<string, string>()
const nodes = ref<NodeRecord[]>([])
const nodesLoading = ref(false)
const nodesError = ref('')
const nodeTaints = ref<Record<string, Array<{ key: string; value?: string | null; effect: string }>>>({})
const taintsLoading = ref(false)
const taintsError = ref('')
const assistanceNode = ref('')

const loadNodes = async () => {
  nodesLoading.value = true
  nodesError.value = ''
  try { nodes.value = await fetchNodes() } catch (reason) { nodesError.value = errorMessage(reason) } finally { nodesLoading.value = false }
}
const loadNodeTaints = async (nodeName: string) => {
  assistanceNode.value = nodeName
  taintsError.value = ''
  if (!nodeName) return
  taintsLoading.value = true
  try { nodeTaints.value[nodeName] = (await fetchNodeTaints(nodeName)).taints } catch (reason) { taintsError.value = errorMessage(reason) } finally { taintsLoading.value = false }
}
const load = async () => {
  loading.value = true
  error.value = ''
  try { items.value = await fetchDeployments({ namespace: namespace.value || undefined, name: nameFilter.value || undefined, label_selector: labelSelector.value || undefined }) } catch (reason) { error.value = errorMessage(reason) } finally { loading.value = false }
  if (!nodes.value.length && !nodesLoading.value) await loadNodes()
}
const deploymentName = (row: DeploymentRecord) => row.metadata?.name || row.name || ''
const deploymentNamespace = (row: DeploymentRecord) => row.metadata?.namespace || row.namespace || ''
const deploymentLabels = (row: DeploymentRecord) => row.metadata?.labels || row.labels || {}
const deploymentContainers = (row: DeploymentRecord) => row.container_info || row.containers || row.pod_template?.containers || row.spec?.pod_template?.containers || []
const deploymentContainerName = (row: DeploymentRecord) => row.container_name || deploymentContainers(row)[0]?.name || ''
const deploymentImage = (row: DeploymentRecord) => row.image || deploymentContainers(row)[0]?.image || ''
const replicaCount = (row: DeploymentRecord, field: 'replicas' | 'ready_replicas' | 'available_replicas') => row[field] ?? row.status?.[field] ?? (field === 'replicas' ? row.spec?.replicas : undefined) ?? 0
const deploymentPort = (row: DeploymentRecord) => row.container_port || deploymentContainers(row)[0]?.ports?.[0]
const deploymentScheduling = (row: DeploymentRecord) => row.pod_template?.scheduling || row.spec?.pod_template?.scheduling || emptyScheduleApi()
function emptyScheduleApi(): Scheduling { return { node_selector: {}, tolerations: [] } }
const expressionDraft = (requirement: NodeSelectorRequirement): ExpressionDraft => ({ key: requirement.key, operator: requirement.operator, values: requirement.values.join(', ') })
const scheduleDraft = (schedule: Scheduling): ScheduleDraft => ({
  nodeSelector: Object.entries(schedule.node_selector || {}).map(([key, value]) => ({ key, value })),
  required: (schedule.node_affinity?.required || []).flatMap((term: NodeSelectorTerm, group) => [
    ...(term.match_expressions || []).map((expression) => ({ ...expressionDraft(expression), group, target: 'match_expressions' as const })),
    ...(term.match_fields || []).map((expression) => ({ ...expressionDraft(expression), group, target: 'match_fields' as const })),
  ]),
  preferred: (schedule.node_affinity?.preferred || []).flatMap((item, group) => [
    ...(item.preference.match_expressions || []).map((expression) => ({ ...expressionDraft(expression), group, weight: item.weight, target: 'match_expressions' as const })),
    ...(item.preference.match_fields || []).map((expression) => ({ ...expressionDraft(expression), group, weight: item.weight, target: 'match_fields' as const })),
  ]),
  tolerations: (schedule.tolerations || []).map((item) => ({ key: item.key || '', operator: item.operator || 'Equal', value: item.value || '', effect: item.effect || '', ...(item.toleration_seconds != null ? { toleration_seconds: item.toleration_seconds } : {}) })),
})
const toRequirement = (entry: ExpressionDraft): NodeSelectorRequirement => ({ key: entry.key.trim(), operator: entry.operator, values: entry.values.split(',').map((value) => value.trim()).filter(Boolean) })
const schedulingPayload = (draft: ScheduleDraft): Scheduling => {
  const requiredGroups = [...new Set(draft.required.filter((item) => item.key.trim()).map((item) => item.group))]
  const required = requiredGroups.map((groupId) => {
    const group = draft.required.filter((item) => item.group === groupId && item.key.trim())
    return {
      match_expressions: group.filter((item) => item.target === 'match_expressions').map(toRequirement),
      match_fields: group.filter((item) => item.target === 'match_fields').map(toRequirement),
    }
  })
  const preferredGroups = new Map<number, { weight: number; match_expressions: NodeSelectorRequirement[]; match_fields: NodeSelectorRequirement[] }>()
  draft.preferred.filter((item) => item.key.trim()).forEach((item) => {
    const group = preferredGroups.get(item.group) || { weight: item.weight, match_expressions: [], match_fields: [] }
    group[item.target].push(toRequirement(item))
    preferredGroups.set(item.group, group)
  })
  const preferred = [...preferredGroups.values()].map(({ weight, match_expressions, match_fields }) => ({ weight, preference: { match_expressions, match_fields } }))
  return {
    node_selector: Object.fromEntries(draft.nodeSelector.map(({ key, value }) => [key.trim(), value.trim()]).filter(([key]) => key)),
    node_affinity: { required, preferred },
    tolerations: draft.tolerations.filter((item) => item.key.trim() || item.operator === 'Exists').map((item) => ({ key: item.key.trim(), operator: item.operator, value: item.operator === 'Exists' ? '' : item.value.trim(), effect: item.effect, ...(item.effect === 'NoExecute' && item.toleration_seconds != null ? { toleration_seconds: item.toleration_seconds } : {}) })),
  }
}
const scheduleOf = (draft: ScheduleDraft) => JSON.stringify(schedulingPayload(draft))
const addNodeLabel = (key: string, value: string, target: ScheduleDraft) => {
  const current = target.nodeSelector.find((entry) => entry.key === key)
  if (current) current.value = value
  else target.nodeSelector.push({ key, value })
}
const applyAssistedLabel = (key: string, value: string) => addNodeLabel(key, value, editing.value ? editForm.scheduling : form.scheduling)
const addRequiredCondition = (target: ScheduleDraft, newGroup = false, targetField: 'match_expressions' | 'match_fields' = 'match_expressions') => {
  const group = newGroup || !target.required.length ? nextGroup(target.required) : target.required[target.required.length - 1].group
  target.required.push({ ...blankExpression(), group, target: targetField })
}
const addPreferredCondition = (target: ScheduleDraft, targetField: 'match_expressions' | 'match_fields' = 'match_expressions') => {
  target.preferred.push({ ...blankExpression(), group: nextGroup(target.preferred), weight: 1, target: targetField })
}
const applyTaint = (taint: { key: string; value?: string | null; effect: string }, target: ScheduleDraft) => {
  target.tolerations.push({ key: taint.key, operator: 'Equal', value: taint.value || '', effect: taint.effect as TolerationDraft['effect'] })
}
const applyAssistedTaint = (taint: { key: string; value?: string | null; effect: string }) => applyTaint(taint, editing.value ? editForm.scheduling : form.scheduling)
const nodeLabels = (node: NodeRecord) => node.labels || {}
const openCreate = async () => {
  Object.assign(form, { name: '', namespace: namespace.value || 'kubepilot', replicas: 1, container_name: '', image: '', port: undefined, labels: '', cpuRequest: '', memoryRequest: '', cpuLimit: '', memoryLimit: '', scheduling: emptySchedule() })
  createRequestId.value = crypto.randomUUID()
  dialogVisible.value = true
  if (!nodes.value.length) await loadNodes()
}
const resourceMap = (cpu: string, memory: string) => Object.fromEntries([['cpu', cpu.trim()], ['memory', memory.trim()]].filter(([, value]) => value)) as Record<string, string>
const parseLabels = (value: string) => Object.fromEntries(value.split(',').map((entry) => entry.trim()).filter(Boolean).map((entry) => { const separator = entry.indexOf('='); return separator > 0 ? [entry.slice(0, separator).trim(), entry.slice(separator + 1).trim()] : ['', ''] }).filter(([key, label]) => key && label)) as Record<string, string>
const submitCreate = async () => {
  saving.value = true
  try {
    const payload: DeploymentCreatePayload = { name: form.name, namespace: form.namespace, replicas: form.replicas, container_name: form.container_name || form.name, image: form.image, labels: parseLabels(form.labels), requests: resourceMap(form.cpuRequest, form.memoryRequest), limits: resourceMap(form.cpuLimit, form.memoryLimit), scheduling: schedulingPayload(form.scheduling) }
    if (form.port) payload.container_port = form.port
    await createDeployment(payload, createRequestId.value || undefined)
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
const openEdit = async (row: DeploymentRecord) => {
  try {
    detail.value = await fetchDeployment(deploymentName(row), deploymentNamespace(row))
    Object.assign(editForm, { replicas: replicaCount(detail.value, 'replicas'), image: deploymentImage(detail.value) || '', cpuRequest: '', memoryRequest: '', cpuLimit: '', memoryLimit: '', scheduling: scheduleDraft(deploymentScheduling(detail.value)) })
    originalReplicas.value = editForm.replicas
    originalImage.value = editForm.image
    originalScheduling.value = scheduleOf(editForm.scheduling)
    updateRequestId.value = crypto.randomUUID()
    editing.value = true
    if (!nodes.value.length) await loadNodes()
  } catch (reason) { ElMessage.error(`编辑配置加载失败：${errorMessage(reason)}`) }
}
const submitUpdate = async () => {
  if (!detail.value) return
  saving.value = true
  try {
    const payload: DeploymentUpdatePayload = { resource_version: detail.value.resource_version! }
    if (editForm.replicas !== originalReplicas.value) payload.replicas = editForm.replicas
    if (editForm.image !== originalImage.value) payload.image = editForm.image
    const requests = resourceMap(editForm.cpuRequest, editForm.memoryRequest)
    const limits = resourceMap(editForm.cpuLimit, editForm.memoryLimit)
    if (Object.keys(requests).length) payload.requests = requests
    if (Object.keys(limits).length) payload.limits = limits
    if (scheduleOf(editForm.scheduling) !== originalScheduling.value) payload.scheduling = schedulingPayload(editForm.scheduling)
    await updateDeployment(deploymentName(detail.value), deploymentNamespace(detail.value), payload, updateRequestId.value || undefined)
    detail.value = await fetchDeployment(deploymentName(detail.value), deploymentNamespace(detail.value))
    ElMessage.success('Deployment 已更新')
    editing.value = false
    await load()
  } catch (reason) {
    const message = errorMessage(reason)
    if (isConflict(reason)) ElMessage.error('资源已被其他操作者修改，或请求结果尚未确认。请重新加载最新数据后再操作。')
    else ElMessage.error(`更新失败：${message}`)
  } finally { saving.value = false }
}
const remove = async (row: DeploymentRecord) => {
  try {
    await ElMessageBox.confirm(`确定删除 ${deploymentNamespace(row)}/${deploymentName(row)}？此操作无法撤销。`, '删除 Deployment', { confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning' })
    const requestKey = `${deploymentNamespace(row)}/${deploymentName(row)}`
    const requestId = deleteRequestIds.get(requestKey) || crypto.randomUUID()
    deleteRequestIds.set(requestKey, requestId)
    await deleteDeployment(deploymentName(row), deploymentNamespace(row), requestId)
    deleteRequestIds.delete(requestKey)
    ElMessage.success('Deployment 已删除')
    await load()
  } catch (reason) {
    if (reason !== 'cancel' && reason !== 'close') ElMessage.error(`删除失败：${errorMessage(reason)}`)
  }
}
const replicaLabel = (row: DeploymentRecord) => `${replicaCount(row, 'ready_replicas')}/${replicaCount(row, 'replicas')}`
const openTracking = (row: DeploymentRecord) => router.push({ name: 'deployment-tracking', params: { namespace: deploymentNamespace(row), name: deploymentName(row) } })
const openEvents = (row: DeploymentRecord) => router.push({ path: '/events', query: { namespace: deploymentNamespace(row), involved_kind: 'Deployment', involved_name: deploymentName(row) } })
onMounted(load)
</script>

<template>
  <div class="page-heading"><div><div class="eyebrow">APPLICATIONS / DEPLOYMENTS</div><h1>部署管理 <span class="heading-period">Deployments</span></h1><p class="page-subtitle">管理工作负载版本、副本与容器资源配置。</p></div><div class="heading-actions"><el-button class="refresh-button" :loading="loading" @click="load"><el-icon><Refresh /></el-icon>刷新数据</el-button><el-button type="primary" class="create-button" @click="openCreate"><el-icon><Plus /></el-icon>创建部署</el-button></div></div>
  <section class="panel table-panel"><div class="filter-bar"><div class="filter-title"><div class="eyebrow">KUBERNETES / APPS</div><h2>Deployment 列表</h2></div><div class="filters"><el-input v-model="namespace" clearable placeholder="命名空间（全部）" class="filter-select" @keyup.enter="load" /><el-input v-model="nameFilter" clearable placeholder="Deployment 名称" class="filter-select" @keyup.enter="load" /><el-input v-model="labelSelector" clearable placeholder="标签选择器，如 app=web" class="filter-select" @keyup.enter="load" /><el-button class="refresh-button" :loading="loading" @click="load">筛选</el-button></div></div><el-alert v-if="error" :title="`Deployment 数据不可用：${error}`" type="error" :closable="false" show-icon class="table-alert" /><el-table v-loading="loading" :data="items" row-key="name" empty-text="暂无 Deployment" class="data-table"><el-table-column label="名称" min-width="205"><template #default="{ row }"><div class="pod-name-cell"><span class="pod-glyph">▤</span><div><b>{{ deploymentName(row) }}</b><small>{{ deploymentContainerName(row) || '容器名称未返回' }}</small></div></div></template></el-table-column><el-table-column label="命名空间" min-width="130"><template #default="{ row }"><span class="namespace-tag">{{ deploymentNamespace(row) }}</span></template></el-table-column><el-table-column label="镜像" min-width="260"><template #default="{ row }"><code class="deployment-image">{{ deploymentImage(row) || '—' }}</code></template></el-table-column><el-table-column label="就绪副本" width="125"><template #default="{ row }"><span class="replica-count" :class="{ 'replica-ready': replicaCount(row, 'ready_replicas') >= replicaCount(row, 'replicas') }">{{ replicaLabel(row) }}</span></template></el-table-column><el-table-column label="可用" width="100"><template #default="{ row }"><StatusPill :value="replicaCount(row, 'available_replicas') >= replicaCount(row, 'replicas') ? 'ready' : 'pending'" :label="`${replicaCount(row, 'available_replicas') ?? 0}/${replicaCount(row, 'replicas') ?? 0}`" /></template></el-table-column><el-table-column label="操作" width="330" fixed="right"><template #default="{ row }"><div class="row-actions"><el-button text class="action-link" @click="showDetails(row)"><el-icon><View /></el-icon>详情</el-button><el-button text class="action-link" @click="openTracking(row)">跟踪诊断</el-button><el-button text class="action-link" @click="openEvents(row)">事件</el-button><el-button text class="action-link" @click="openEdit(row)"><el-icon><EditPen /></el-icon>调整</el-button><el-button text class="action-link danger-link" @click="remove(row)"><el-icon><Delete /></el-icon></el-button></div></template></el-table-column></el-table><div class="table-footer"><span>数据来源：Kubernetes Apps API</span><span>{{ items.length }} 个 Deployment <i class="live-dot" /></span></div></section>

  <el-dialog v-model="dialogVisible" title="创建 Deployment" width="620px" destroy-on-close><div class="dialog-intro">设置工作负载身份、镜像与资源请求。命名空间将由后端策略校验。</div><el-form label-position="top" class="operation-form"><div class="form-grid"><el-form-item label="Deployment 名称" required><el-input v-model="form.name" placeholder="例如：web-api" /></el-form-item><el-form-item label="命名空间" required><el-input v-model="form.namespace" placeholder="kubepilot" /></el-form-item><el-form-item label="镜像" required class="form-span"><el-input v-model="form.image" placeholder="registry.example.com/app:tag" /></el-form-item><el-form-item label="容器名称"><el-input v-model="form.container_name" :placeholder="form.name || '默认使用 Deployment 名称'" /></el-form-item><el-form-item label="容器端口"><el-input-number v-model="form.port" :min="1" :max="65535" controls-position="right" /></el-form-item><el-form-item label="期望副本"><el-input-number v-model="form.replicas" :min="0" :max="100" controls-position="right" /></el-form-item><el-form-item label="标签（逗号分隔 key=value）" class="form-span"><el-input v-model="form.labels" placeholder="app=web, team=platform" /></el-form-item><div class="form-section-title form-span">资源配置 <small>CPU 与内存使用 Kubernetes quantity 格式</small></div><el-form-item label="CPU Request"><el-input v-model="form.cpuRequest" placeholder="100m" /></el-form-item><el-form-item label="Memory Request"><el-input v-model="form.memoryRequest" placeholder="128Mi" /></el-form-item><el-form-item label="CPU Limit"><el-input v-model="form.cpuLimit" placeholder="500m" /></el-form-item><el-form-item label="Memory Limit"><el-input v-model="form.memoryLimit" placeholder="512Mi" /></el-form-item><div class="form-section-title form-span">调度配置 <small>按需指定节点标签、亲和性与污点容忍</small></div><div class="form-span scheduling-block"><div class="schedule-subtitle">Node Selector <el-button text type="primary" @click="form.scheduling.nodeSelector.push({ key: '', value: '' })">添加标签</el-button></div><div v-for="(selector, index) in form.scheduling.nodeSelector" :key="`create-selector-${index}`" class="schedule-row"><el-input v-model="selector.key" placeholder="标签 key" /><el-input v-model="selector.value" placeholder="标签 value" /><el-button text type="danger" @click="form.scheduling.nodeSelector.splice(index, 1)">删除</el-button></div><div class="schedule-subtitle">必需节点亲和性 <el-button text type="primary" @click="addRequiredCondition(form.scheduling)">添加同组条件（且）</el-button><el-button text type="primary" @click="addRequiredCondition(form.scheduling, true)">添加备选组（或）</el-button><el-button text type="primary" @click="addRequiredCondition(form.scheduling, false, 'match_fields')">添加 Node 字段条件</el-button></div><div v-for="(rule, index) in form.scheduling.required" :key="`create-required-${index}`" class="schedule-row affinity-row"><el-input v-model="rule.key" placeholder="标签 key" /><el-select v-model="rule.operator"><el-option v-for="operator in ['In', 'NotIn', 'Exists', 'DoesNotExist', 'Gt', 'Lt']" :key="operator" :label="operator" :value="operator" /></el-select><el-input v-model="rule.values" :disabled="['Exists', 'DoesNotExist'].includes(rule.operator)" placeholder="值，多个以逗号分隔" /><el-button text type="danger" @click="form.scheduling.required.splice(index, 1)">删除</el-button></div><div class="schedule-subtitle">偏好节点亲和性 <el-button text type="primary" @click="addPreferredCondition(form.scheduling)">添加表达式</el-button><el-button text type="primary" @click="addPreferredCondition(form.scheduling, 'match_fields')">添加 Node 字段</el-button></div><div v-for="(rule, index) in form.scheduling.preferred" :key="`create-preferred-${index}`" class="schedule-row affinity-row"><el-input-number v-model="rule.weight" :min="1" :max="100" controls-position="right" /><el-input v-model="rule.key" placeholder="标签 key" /><el-select v-model="rule.operator"><el-option v-for="operator in ['In', 'NotIn', 'Exists', 'DoesNotExist', 'Gt', 'Lt']" :key="operator" :label="operator" :value="operator" /></el-select><el-input v-model="rule.values" :disabled="['Exists', 'DoesNotExist'].includes(rule.operator)" placeholder="值，多个以逗号分隔" /><el-button text type="danger" @click="form.scheduling.preferred.splice(index, 1)">删除</el-button></div><div class="schedule-subtitle">Tolerations <el-button text type="primary" @click="form.scheduling.tolerations.push({ key: '', operator: 'Equal', value: '', effect: '' })">添加容忍</el-button></div><div v-for="(toleration, index) in form.scheduling.tolerations" :key="`create-toleration-${index}`" class="schedule-row tolerance-row"><el-input v-model="toleration.key" placeholder="key（Exists 可留空）" /><el-select v-model="toleration.operator"><el-option label="Equal" value="Equal" /><el-option label="Exists" value="Exists" /></el-select><el-input v-model="toleration.value" :disabled="toleration.operator === 'Exists'" placeholder="value" /><el-select v-model="toleration.effect" placeholder="effect（任意）"><el-option label="任意" value="" /><el-option label="NoSchedule" value="NoSchedule" /><el-option label="PreferNoSchedule" value="PreferNoSchedule" /><el-option label="NoExecute" value="NoExecute" /></el-select><el-input-number v-if="toleration.effect === 'NoExecute'" v-model="toleration.toleration_seconds" :min="0" controls-position="right" placeholder="秒数" /><el-button text type="danger" @click="form.scheduling.tolerations.splice(index, 1)">删除</el-button></div><div class="node-assistance"><div class="schedule-subtitle">节点标签与污点参考 <small>读取 Kubernetes 实时数据，仅作为配置辅助</small></div><el-alert v-if="nodesError" :title="`节点列表加载失败：${nodesError}`" type="error" :closable="false" show-icon /><el-select v-model="assistanceNode" filterable clearable :loading="nodesLoading" placeholder="选择节点查看标签与污点" @change="loadNodeTaints"><el-option v-for="node in nodes" :key="node.name" :label="node.name" :value="node.name" /></el-select><el-alert v-if="taintsError" :title="`节点污点加载失败：${taintsError}`" type="error" :closable="false" show-icon /><template v-if="assistanceNode"><div class="assist-title">Labels</div><div v-if="nodes.find((node) => node.name === assistanceNode) && Object.keys(nodeLabels(nodes.find((node) => node.name === assistanceNode)!)).length" class="assist-tags"><el-button v-for="(value, key) in nodeLabels(nodes.find((node) => node.name === assistanceNode)!)" :key="key" size="small" @click="applyAssistedLabel(String(key), value)">{{ key }}={{ value }} 添加</el-button></div><span v-else-if="!nodesLoading" class="muted-cell">该节点未返回标签或节点信息不可用</span><div class="assist-title">Taints <span v-if="taintsLoading">读取中…</span></div><div v-if="nodeTaints[assistanceNode]?.length" class="assist-tags"><el-button v-for="(taint, index) in nodeTaints[assistanceNode]" :key="`${taint.key}-${index}`" size="small" @click="applyAssistedTaint(taint)">{{ taint.key }}={{ taint.value || '' }}:{{ taint.effect }} 添加容忍</el-button></div><span v-else-if="!taintsLoading && !taintsError" class="muted-cell">该节点没有污点</span></template></div></div></div></el-form><template #footer><el-button @click="dialogVisible = false">取消</el-button><el-button type="primary" :loading="saving" :disabled="!form.name || !form.namespace || !form.image" @click="submitCreate">创建部署</el-button></template></el-dialog>

  <el-dialog v-model="detailVisible" title="Deployment 详情" width="620px"><template v-if="detail"><div class="detail-title"><div class="deployment-detail-mark">▤</div><div><h3>{{ deploymentName(detail) }}</h3><span>{{ deploymentNamespace(detail) }} · {{ deploymentContainerName(detail) || 'container' }}</span></div><StatusPill :value="replicaCount(detail, 'ready_replicas') >= replicaCount(detail, 'replicas') ? 'ready' : 'pending'" :label="`${replicaCount(detail, 'ready_replicas')}/${replicaCount(detail, 'replicas')} 就绪`" /></div><div class="detail-grid"><div><span>镜像</span><code>{{ deploymentImage(detail) || '—' }}</code></div><div><span>期望副本</span><b>{{ replicaCount(detail, 'replicas') }}</b></div><div><span>就绪副本</span><b>{{ replicaCount(detail, 'ready_replicas') }}</b></div><div><span>可用副本</span><b>{{ replicaCount(detail, 'available_replicas') }}</b></div><div><span>容器端口</span><b>{{ deploymentPort(detail) || '未配置' }}</b></div><div class="detail-scheduling"><span>调度配置</span><pre class="detail-json">{{ JSON.stringify(deploymentScheduling(detail), null, 2) }}</pre></div><div><span>UID</span><b>{{ detail.uid || detail.metadata?.uid || '—' }}</b></div></div><div class="detail-labels"><span class="eyebrow">LABELS</span><div v-if="Object.keys(deploymentLabels(detail)).length" class="tag-stack"><span v-for="(value, key) in deploymentLabels(detail)" :key="key" class="soft-tag">{{ key }}={{ value }}</span></div><span v-else class="muted-cell">未设置 labels</span><span class="eyebrow">SELECTOR</span><pre class="detail-json">{{ JSON.stringify(detail.selector || detail.spec?.selector || {}, null, 2) }}</pre><span class="eyebrow">CONTAINERS / RESOURCES</span><pre class="detail-json">{{ JSON.stringify(deploymentContainers(detail), null, 2) }}</pre><span class="eyebrow">CONDITIONS</span><pre class="detail-json">{{ JSON.stringify(detail.conditions || detail.status?.conditions || [], null, 2) }}</pre></div></template><template #footer><el-button @click="detailVisible = false">关闭</el-button><el-button type="primary" @click="openEdit(detail!)">调整配置</el-button></template></el-dialog>

  <el-dialog v-model="editing" title="调整 Deployment" width="560px"><div class="dialog-intro">更新 {{ detail ? deploymentNamespace(detail) : '' }}/{{ detail ? deploymentName(detail) : '' }} 的副本、镜像和资源配置。</div><el-form label-position="top" class="operation-form"><div class="form-grid"><el-form-item label="期望副本"><el-input-number v-model="editForm.replicas" :min="0" :max="100" controls-position="right" /></el-form-item><el-form-item label="容器镜像" class="form-span"><el-input v-model="editForm.image" /></el-form-item><div class="form-section-title form-span">资源配置（留空不变）</div><el-form-item label="CPU Request"><el-input v-model="editForm.cpuRequest" placeholder="保持当前值" /></el-form-item><el-form-item label="Memory Request"><el-input v-model="editForm.memoryRequest" placeholder="保持当前值" /></el-form-item><el-form-item label="CPU Limit"><el-input v-model="editForm.cpuLimit" placeholder="保持当前值" /></el-form-item><el-form-item label="Memory Limit"><el-input v-model="editForm.memoryLimit" placeholder="保持当前值" /></el-form-item><div class="form-section-title form-span">调度配置 <small>未更改时不提交；可清空全部规则</small></div><div class="form-span scheduling-block"><div class="schedule-subtitle">Node Selector <el-button text type="primary" @click="editForm.scheduling.nodeSelector.push({ key: '', value: '' })">添加标签</el-button></div><div v-for="(selector, index) in editForm.scheduling.nodeSelector" :key="`edit-selector-${index}`" class="schedule-row"><el-input v-model="selector.key" placeholder="标签 key" /><el-input v-model="selector.value" placeholder="标签 value" /><el-button text type="danger" @click="editForm.scheduling.nodeSelector.splice(index, 1)">删除</el-button></div><div class="schedule-subtitle">必需节点亲和性 <el-button text type="primary" @click="addRequiredCondition(editForm.scheduling)">添加同组条件（且）</el-button><el-button text type="primary" @click="addRequiredCondition(editForm.scheduling, true)">添加备选组（或）</el-button><el-button text type="primary" @click="addRequiredCondition(editForm.scheduling, false, 'match_fields')">添加 Node 字段条件</el-button></div><div v-for="(rule, index) in editForm.scheduling.required" :key="`edit-required-${index}`" class="schedule-row affinity-row"><el-input v-model="rule.key" placeholder="标签 key" /><el-select v-model="rule.operator"><el-option v-for="operator in ['In', 'NotIn', 'Exists', 'DoesNotExist', 'Gt', 'Lt']" :key="operator" :label="operator" :value="operator" /></el-select><el-input v-model="rule.values" :disabled="['Exists', 'DoesNotExist'].includes(rule.operator)" placeholder="值，多个以逗号分隔" /><el-button text type="danger" @click="editForm.scheduling.required.splice(index, 1)">删除</el-button></div><div class="schedule-subtitle">偏好节点亲和性 <el-button text type="primary" @click="addPreferredCondition(editForm.scheduling)">添加表达式</el-button><el-button text type="primary" @click="addPreferredCondition(editForm.scheduling, 'match_fields')">添加 Node 字段</el-button></div><div v-for="(rule, index) in editForm.scheduling.preferred" :key="`edit-preferred-${index}`" class="schedule-row affinity-row"><el-input-number v-model="rule.weight" :min="1" :max="100" controls-position="right" /><el-input v-model="rule.key" placeholder="标签 key" /><el-select v-model="rule.operator"><el-option v-for="operator in ['In', 'NotIn', 'Exists', 'DoesNotExist', 'Gt', 'Lt']" :key="operator" :label="operator" :value="operator" /></el-select><el-input v-model="rule.values" :disabled="['Exists', 'DoesNotExist'].includes(rule.operator)" placeholder="值，多个以逗号分隔" /><el-button text type="danger" @click="editForm.scheduling.preferred.splice(index, 1)">删除</el-button></div><div class="schedule-subtitle">Tolerations <el-button text type="primary" @click="editForm.scheduling.tolerations.push({ key: '', operator: 'Equal', value: '', effect: '' })">添加容忍</el-button></div><div v-for="(toleration, index) in editForm.scheduling.tolerations" :key="`edit-toleration-${index}`" class="schedule-row tolerance-row"><el-input v-model="toleration.key" placeholder="key（Exists 可留空）" /><el-select v-model="toleration.operator"><el-option label="Equal" value="Equal" /><el-option label="Exists" value="Exists" /></el-select><el-input v-model="toleration.value" :disabled="toleration.operator === 'Exists'" placeholder="value" /><el-select v-model="toleration.effect" placeholder="effect（任意）"><el-option label="任意" value="" /><el-option label="NoSchedule" value="NoSchedule" /><el-option label="PreferNoSchedule" value="PreferNoSchedule" /><el-option label="NoExecute" value="NoExecute" /></el-select><el-input-number v-if="toleration.effect === 'NoExecute'" v-model="toleration.toleration_seconds" :min="0" controls-position="right" placeholder="秒数" /><el-button text type="danger" @click="editForm.scheduling.tolerations.splice(index, 1)">删除</el-button></div><div class="node-assistance"><div class="schedule-subtitle">节点标签与污点参考 <small>读取 Kubernetes 实时数据，仅作为配置辅助</small></div><el-alert v-if="nodesError" :title="`节点列表加载失败：${nodesError}`" type="error" :closable="false" show-icon /><el-select v-model="assistanceNode" filterable clearable :loading="nodesLoading" placeholder="选择节点查看标签与污点" @change="loadNodeTaints"><el-option v-for="node in nodes" :key="node.name" :label="node.name" :value="node.name" /></el-select><el-alert v-if="taintsError" :title="`节点污点加载失败：${taintsError}`" type="error" :closable="false" show-icon /><template v-if="assistanceNode"><div class="assist-title">Labels</div><div v-if="nodes.find((node) => node.name === assistanceNode) && Object.keys(nodeLabels(nodes.find((node) => node.name === assistanceNode)!)).length" class="assist-tags"><el-button v-for="(value, key) in nodeLabels(nodes.find((node) => node.name === assistanceNode)!)" :key="key" size="small" @click="applyAssistedLabel(String(key), value)">{{ key }}={{ value }} 添加</el-button></div><span v-else-if="!nodesLoading" class="muted-cell">该节点未返回标签或节点信息不可用</span><div class="assist-title">Taints <span v-if="taintsLoading">读取中…</span></div><div v-if="nodeTaints[assistanceNode]?.length" class="assist-tags"><el-button v-for="(taint, index) in nodeTaints[assistanceNode]" :key="`${taint.key}-${index}`" size="small" @click="applyAssistedTaint(taint)">{{ taint.key }}={{ taint.value || '' }}:{{ taint.effect }} 添加容忍</el-button></div><span v-else-if="!taintsLoading && !taintsError" class="muted-cell">该节点没有污点</span></template></div></div></div></el-form><template #footer><el-button @click="editing = false">取消</el-button><el-button type="primary" :loading="saving" :disabled="!editForm.image" @click="submitUpdate">保存更改</el-button></template></el-dialog>
</template>

<style scoped>
.heading-actions{display:flex;gap:8px}.create-button{height:32px;border-radius:6px;font-size:10px;padding:0 12px;background:#287b58;border-color:#287b58}.create-button:hover{background:#1e6849;border-color:#1e6849}.create-button .el-icon{margin-right:5px}.deployment-image{font:9px var(--mono);color:#65756b;overflow-wrap:anywhere}.replica-count{font:10px var(--mono);color:#a16c36}.replica-ready{color:#32805c}.row-actions{display:flex;align-items:center;gap:2px}.action-link{font-size:9px;color:#50715e;padding:4px}.action-link .el-icon{margin-right:2px}.danger-link{color:#b66257}.dialog-intro{font-size:10px;color:#8a968e;margin:-8px 0 18px}.operation-form .form-grid{display:grid;grid-template-columns:1fr 1fr;gap:0 14px}.operation-form :deep(.el-form-item){margin-bottom:13px}.operation-form :deep(.el-form-item__label){font-size:10px;color:#637168;padding-bottom:5px}.operation-form :deep(.el-input__wrapper),.operation-form :deep(.el-input-number){min-height:32px;box-shadow:0 0 0 1px #e6ebe6 inset;border-radius:5px;width:100%}.operation-form :deep(.el-input__inner){font-size:10px}.form-span{grid-column:span 2}.form-section-title{border-top:1px solid #edf0ed;padding-top:14px;margin:2px 0 10px;font-size:10px;font-weight:600;color:#44564b}.form-section-title small{font-size:9px;color:#9aa49d;font-weight:400;margin-left:8px}.detail-title{display:flex;align-items:center;gap:11px;padding:3px 0 17px;border-bottom:1px solid #edf0ed}.deployment-detail-mark{width:37px;height:37px;border-radius:9px;background:#edf5ef;color:#438060;display:grid;place-items:center;font-size:17px}.detail-title>div:nth-child(2){flex:1}.detail-title h3{margin:0 0 5px;font-size:13px}.detail-title span{font-size:9px;color:#94a097}.detail-grid{display:grid;grid-template-columns:1fr 1fr;gap:0 18px}.detail-grid>div{min-height:59px;border-bottom:1px solid #f0f2f0;display:grid;align-content:center;gap:5px}.detail-grid span{font-size:9px;color:#9aa49d}.detail-grid b{font:10px var(--mono);color:#55645a}.detail-grid code{font:9px var(--mono);color:#65756b;overflow-wrap:anywhere}.detail-labels{display:grid;gap:9px;padding-top:15px}.detail-labels .tag-stack{flex-wrap:wrap}.scheduling-block{display:grid;gap:8px;padding:0 0 12px}.schedule-subtitle{display:flex;align-items:center;gap:7px;margin:6px 0 2px;font-size:10px;font-weight:600;color:#526459}.schedule-subtitle small{font-size:9px;font-weight:400;color:#929d95}.schedule-row{display:grid;grid-template-columns:1fr 1fr auto;align-items:center;gap:7px}.affinity-row{grid-template-columns:1.1fr .85fr 1.4fr auto}.affinity-row:has(.el-input-number){grid-template-columns:72px 1.1fr .85fr 1.4fr auto}.tolerance-row{grid-template-columns:1.1fr .75fr 1fr 1.1fr auto}.node-assistance{display:grid;gap:8px;border-top:1px dashed #e2e8e2;padding-top:10px;margin-top:8px}.node-assistance>.el-select{width:100%}.assist-title{font-size:9px;font-weight:600;color:#7a877e;margin-top:4px}.assist-title span{font-weight:400}.assist-tags{display:flex;flex-wrap:wrap;gap:5px}.assist-tags :deep(.el-button){margin:0;font:9px var(--mono);max-width:100%;height:auto;min-height:25px;white-space:normal;overflow-wrap:anywhere}.detail-scheduling{grid-column:span 2;display:block!important;padding:12px 0}.detail-scheduling .detail-json{margin:6px 0 0;max-height:240px;overflow:auto}.scheduling-block .el-alert{margin:2px 0}.scheduling-block .muted-cell{font-size:9px;color:#99a39b}@media(max-width:600px){.heading-actions{gap:4px}.operation-form .form-grid{grid-template-columns:1fr}.form-span{grid-column:auto}.form-section-title{grid-column:auto}.detail-grid{gap:0 10px}}
</style>
