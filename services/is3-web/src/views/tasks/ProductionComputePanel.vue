<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElAlert, ElButton, ElCard, ElDialog, ElEmpty, ElForm, ElFormItem, ElInput, ElOption, ElProgress, ElSelect, ElTable, ElTableColumn, ElTag } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import AnalysisResultChart from './AnalysisResultChart.vue'
import AnalysisSchemaControl from './AnalysisSchemaControl.vue'
import { recordValue, schemaDefault, type AnalysisField } from './analysisSchema'

type Schema = components['schemas']
type ComputeTask = Schema['ComputeTask']
type Operator = Schema['ComputeOperator']
type CatalogAsset = Schema['CatalogAsset']
type Attempt = Schema['ComputeAttempt']
type ListedObject = Schema['ListedObject']
const { api, auth, sessionKey, t } = useWorkbench()
const props = defineProps<{ mode: 'catalog' | 'tasks' | 'results' | 'workers' }>()
const route = useRoute()
const router = useRouter()
const operators = ref<Operator[]>([])
const tasks = ref<ComputeTask[]>([])
const assets = ref<CatalogAsset[]>([])
const objects = ref<ListedObject[]>([])
const profiles = ref<Schema['ComputeProfile'][]>([])
const status = ref<Schema['ComputeQueueStatus']>()
const attempts = ref<Attempt[]>([])
const active = ref('')
const activeTaskId = ref('')
const result = shallowRef<Record<string, unknown>>()
const parameters = ref<Record<string, unknown>>({})
const assetId = ref('')
const objectId = ref('')
const success = ref('')
const busy = ref(false)
const fault = ref('')
const registered = ref(false)
const canRegister = computed(() => auth.session?.role === 'project_admin')
const canRun = computed(() => auth.session?.role === 'operator')
const canMonitor = computed(() => canRun.value || canRegister.value)
const draft = reactive({ operatorId: '', version: '1', title: '', titleEn: '', profileId: '', inputSchema: '' })
const example = JSON.stringify({ type: 'object', additionalProperties: false, properties: {} }, null, 2)
const key = (row: Operator) => JSON.stringify([String(row.operatorId), String(row.version)])
const assetKey = (row: { assetId: string; version: string }) => JSON.stringify([String(row.assetId), String(row.version)])
const selected = computed(() => operators.value.find(value => String(key(value)) === String(active.value)))
const schema = computed(() => selected.value?.inputSchema as AnalysisField | undefined)
const selectedTask = computed(() => tasks.value.find(value => String(value.taskId) === String(activeTaskId.value)))
const taskChoices = computed(() => props.mode === 'results' ? tasks.value.filter(value => value.result) : tasks.value)
const worker = computed(() => status.value?.worker)
const lastAttempt = computed(() => attempts.value[0])
let controller = new AbortController()
let taskRequest: AbortController | undefined
let refreshing = false
let submission: { fingerprint: string; requestId: string } | undefined
const stateLabels: Record<string, [string, string]> = {
  queued: ['排队中', 'Queued'], running: ['运行中', 'Running'], succeeded: ['成果已入库', 'Result stored'], failed: ['任务失败', 'Failed'],
  interrupted: ['租约中断', 'Lease interrupted'], healthy: ['健康', 'Healthy'], unavailable: ['不可用', 'Unavailable'],
  unconfigured: ['未配置', 'Unconfigured'],
}
const errorLabels: Record<string, [string, string]> = {
  FORBIDDEN_SCOPE: ['当前岗位或工程范围不允许此操作。', 'Your role or project scope does not allow this action.'],
  WORKER_INPUT_REJECTED: ['计算节点拒绝了输入。请核对文件表头、数据值和参数。', 'The worker rejected the inputs. Check the data format and parameters.'],
  ANALYSIS_WORKER_UNAVAILABLE: ['计算节点暂不可用。', 'The compute worker is temporarily unavailable.'],
  INVALID_ANALYSIS_PARAMETERS: ['请核对参数的必填项、类型和范围。', 'Check required values, parameter types and bounds.'],
  SOLVER_PROFILE_NOT_FOUND: ['执行配置尚未获授权。', 'The execution profile is unavailable.'],
  LEASE_EXPIRED: ['上一次执行的队列租约已过期。', 'The previous queue lease expired.'],
  ANALYSIS_INPUT_UNAVAILABLE: ['输入文件暂不可读。', 'The input asset is temporarily unavailable.'],
  ANALYSIS_INPUT_CHANGED: ['输入文件版本的校验值已经变化。', 'The input version checksum has changed.'],
  OPERATOR_VERSION_EXISTS: ['该算子版本已登记。', 'This operator version already exists.'],
  WORKER_RESULT_TOO_LARGE: ['计算成果超过大小限制。', 'The analysis result exceeds the storage limit.'],
}
const stateLabel = (state: string) => stateLabels[state] ? t(...stateLabels[state]) : state
const title = (operator: Operator) => t(operator.title, operator.titleEn)
function explain(error: unknown) {
  if (error instanceof PlatformError) {
    if (errorLabels[error.code]) return t(...errorLabels[error.code])
    if (error.status === 401) return t('请重新登录。', 'Sign in again.')
    return t(error.message, 'The request failed (' + error.code + ').')
  }
  return t('连接失败，请重试。', 'The connection failed. Please retry.')
}
function bytes(count?: number) {
  return count === undefined || count === null ? '—' : (count / 1024 ** 2).toFixed(1) + ' MiB'
}
function time(value?: string) {
  return value ? new Date(value).toLocaleString() : '—'
}
function assetName(asset: CatalogAsset) {
  return (asset.fileName || asset.assetId) + ' · ' + asset.version
}
function resultPath(id?: string) {
  return { path: '/tasks/fem-compare', query: { taskId: id } }
}

async function action(work: (signal: AbortSignal) => Promise<void>) {
  if (busy.value) return
  const signal = controller.signal
  busy.value = true
  fault.value = ''
  success.value = ''
  try { await work(signal) }
  catch (failure) { if (!signal.aborted) fault.value = explain(failure) }
  finally { if (!signal.aborted) busy.value = false }
}

async function refresh(signal: AbortSignal, initial = false) {
  if (refreshing || signal.aborted) return
  refreshing = true
  try {
    const work: Promise<void>[] = []
    if (initial && (props.mode === 'catalog' || props.mode === 'tasks')) {
      work.push(api.json<Operator[]>('/compute/operators', { signal }).then(values => { operators.value = values }))
    }
    if (initial && props.mode === 'tasks' && canRun.value) {
      work.push(api.json<CatalogAsset[]>('/assets', { signal }).then(values => {
        assets.value = values.filter(value => value.byteSize > 0 && value.byteSize <= 2 * 1024 ** 2)
      }), api.json<ListedObject[]>('/objects', { signal }).then(values => { objects.value = values }))
    }
    if (props.mode !== 'catalog') {
      work.push(api.json<ComputeTask[]>('/compute/tasks', { signal }).then(values => {
        tasks.value = values
        if (initial && props.mode === 'results') {
          const asked = String(route.query.taskId ?? '')
          activeTaskId.value = values.find(value => String(value.taskId) === asked && value.result)?.taskId
            ?? values.find(value => value.result)?.taskId ?? ''
        }
      }))
    }
    if (props.mode === 'workers' && canMonitor.value) {
      work.push(api.json<Schema['ComputeQueueStatus']>('/compute/workers', { signal }).then(value => { status.value = value }))
    }
    await Promise.all(work)
  } finally {
    if (!signal.aborted) refreshing = false
  }
}
watch(sessionKey, () => {
  controller.abort()
  taskRequest?.abort()
  controller = new AbortController()
  operators.value = []; tasks.value = []; assets.value = []; objects.value = []; profiles.value = []
  status.value = undefined; result.value = undefined
  activeTaskId.value = ''; active.value = ''; assetId.value = ''; objectId.value = ''; submission = undefined
  busy.value = false; refreshing = false; registered.value = false; fault.value = ''; success.value = ''; attempts.value = []
  if (sessionKey.value) void action(signal => refresh(signal, true))
}, { immediate: true })
watch(operators, items => {
  const requested = String(route.query.operator ?? '')
  if (!items.some(value => String(key(value)) === String(active.value))) {
    const selection = items.find(value => String(key(value)) === requested) ?? items[0]
    active.value = selection ? key(selection) : ''
  }
})
watch(schema, definition => {
  parameters.value = definition ? recordValue(schemaDefault(definition)) : {}
})
watch([activeTaskId, () => selectedTask.value?.status, () => selectedTask.value?.attempts], async ([id]) => {
  taskRequest?.abort()
  attempts.value = []
  result.value = undefined
  if (!id || (props.mode !== 'results' && props.mode !== 'workers')) return
  const request = new AbortController()
  taskRequest = request
  try {
    if (props.mode === 'results') {
      result.value = await api.json<Record<string, unknown>>('/compute/tasks/{taskId}/result',
        { params: { taskId: id }, signal: request.signal })
    } else {
      attempts.value = await api.json<Attempt[]>('/compute/tasks/{taskId}/attempts',
        { params: { taskId: id }, signal: request.signal })
    }
  } catch (failure) {
    if (!request.signal.aborted) fault.value = explain(failure)
  }
})
const timer = props.mode === 'tasks' || props.mode === 'workers' ? window.setInterval(() => {
  if (!busy.value && sessionKey.value) {
    const signal = controller.signal
    void refresh(signal).catch(failure => { if (!signal.aborted) fault.value = explain(failure) })
  }
}, 2500) : undefined
onBeforeUnmount(() => {
  if (timer !== undefined) window.clearInterval(timer)
  controller.abort()
  taskRequest?.abort()
})

function openRegistration() {
  void action(async signal => {
    profiles.value = await api.json<Schema['ComputeProfile'][]>('/compute/profiles', { signal })
    Object.assign(draft, { operatorId: '', title: '', titleEn: '', version: '1',
      profileId: profiles.value[0]?.profileId ?? '', inputSchema: example })
    registered.value = true
  })
}
function saveOperator() {
  let definition: Record<string, unknown>
  try { definition = recordValue(JSON.parse(draft.inputSchema)) }
  catch { fault.value = t('请输入有效的 JSON Schema。', 'Enter a valid JSON Schema.'); return }
  void action(async signal => {
    const saved = await api.json<Operator>('/compute/operators', { method: 'POST', signal,
      body: { ...draft, operatorId: draft.operatorId.trim(), inputSchema: definition } })
    operators.value = [...operators.value, saved]
    active.value = key(saved)
    registered.value = false
    success.value = t('算子已登记。', 'Operator registered.')
  })
}
function submit() {
  const operator = selected.value
  const asset = assets.value.find(row => String(assetKey(row)) === String(assetId.value))
  if (!operator || !asset || !canRun.value || !objectId.value) return
  const input = { operatorId: operator.operatorId, operatorVersion: operator.version, objectId: objectId.value,
    input: { assetId: asset.assetId, version: asset.version }, parameters: parameters.value }
  const fingerprint = JSON.stringify(input)
  if (submission?.fingerprint !== fingerprint) submission = { fingerprint, requestId: crypto.randomUUID() }
  const requestId = submission.requestId
  void action(async signal => {
    const task = await api.json<ComputeTask>('/compute/tasks', { method: 'POST', signal, body: { ...input, requestId } })
    tasks.value = [task, ...tasks.value.filter(row => String(row.taskId) !== String(task.taskId))]
    activeTaskId.value = task.taskId
    submission = undefined
    success.value = t('已提交至计算队列。', 'Submitted to the compute queue.')
  })
}
function retry(task: ComputeTask) {
  void action(async signal => {
    const next = await api.json<ComputeTask>('/compute/tasks/{taskId}/retry', { method: 'POST', params: { taskId: task.taskId }, signal })
    tasks.value = tasks.value.map(row => String(row.taskId) === String(next.taskId) ? next : row)
    success.value = t('任务已重新排队。', 'The task was requeued.')
  })
}
function download(task: ComputeTask) {
  const asset = task.result
  if (!asset) return
  void action(async signal => {
    const blob = await api.blob('/assets/{assetId}/versions/{version}/content', { params: asset, signal })
    const link = document.createElement('a')
    link.href = URL.createObjectURL(blob)
    link.download = asset.assetId + '.json'
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(link.href), 1000)
  })
}
</script>

<template>
  <div class="compute-panel" :data-testid="'compute-' + mode">
    <ElAlert v-if="fault && !registered" :title="fault" type="error" show-icon @close="fault = ''" />
    <ElAlert v-if="success" :title="success" type="success" show-icon @close="success = ''" />
    <div class="compute-grid">
      <ElCard v-if="mode === 'catalog'" shadow="never">
        <template #header><div class="compute-actions">
          <h2>{{ t('可用算子', 'Available operators') }}</h2>
          <ElButton type="primary" data-testid="compute-register" :disabled="!canRegister" :loading="busy" @click="openRegistration">{{ t('注册求解器', 'Register solver') }}</ElButton>
        </div></template>
        <div v-for="entry in operators" :key="key(entry)" class="compute-actions compute-row">
          <div><strong>{{ title(entry) }}</strong> <ElTag>{{ entry.transport === 'builtin' ? t('内置', 'Built in') : entry.transport === 'docker' ? 'Docker' : 'HTTP Webhook' }}</ElTag>
            <small>{{ entry.operatorId }} · {{ entry.version }}</small></div>
          <ElButton :aria-pressed="String(active) === String(key(entry))" @click="active = key(entry)">{{ t('查看输入', 'View inputs') }}</ElButton>
        </div>
        <ElEmpty v-if="!operators.length && !busy" :description="t('暂无可用算子。', 'No operators are available.')" />
      </ElCard>

      <ElCard v-if="mode === 'catalog'" shadow="never">
        <template #header><h2>{{ selected ? title(selected) : t('输入要求', 'Input requirements') }}</h2></template>
        <template v-if="selected">
          <p>{{ t(selected.description || '读取已登记的输入数据集和算子参数。', selected.descriptionEn || 'Uses a registered data asset and operator parameters.') }}</p>
          <dl class="compute-source"><div v-for="(field, id) in schema?.properties" :key="String(id)">
            <dt>{{ t(field.title || String(id), field.titleEn || String(id)) }}</dt>
            <dd>{{ field.type }} · {{ schema?.required?.includes(String(id)) ? t('必填', 'Required') : t('可选', 'Optional') }}</dd>
          </div></dl>
          <ElButton @click="router.push({ path: '/tasks/runs', query: { operator: key(selected) } })">{{ t('打开任务表单', 'Open task form') }}</ElButton>
        </template>
      </ElCard>

      <ElCard v-if="mode === 'tasks'" shadow="never">
        <template #header><h2>{{ t('提交分析任务', 'Submit analysis task') }}</h2></template>
        <ElForm v-if="canRun" label-position="top" @submit.prevent="submit">
          <ElFormItem :label="t('算子版本', 'Operator version')" required>
            <ElSelect v-model="active" :aria-label="t('算子版本', 'Operator version')" data-testid="compute-operator">
              <ElOption v-for="entry in operators" :key="key(entry)" :value="key(entry)" :label="title(entry) + ' · ' + entry.version" />
            </ElSelect>
          </ElFormItem>
          <p v-if="selected?.description">{{ t(selected.description || '', selected.descriptionEn || '') }}</p>
          <div class="compute-columns">
            <ElFormItem :label="t('目标对象', 'Target object')" required>
              <ElSelect v-model="objectId" :aria-label="t('目标对象', 'Target object')" data-testid="compute-object" filterable>
                <ElOption v-for="row in objects" :key="String(row.objectId)" :value="String(row.objectId)" :label="row.name + ' · ' + row.objectId" />
              </ElSelect>
            </ElFormItem>
            <ElFormItem :label="t('输入文件版本', 'Input asset version')" required>
              <ElSelect v-model="assetId" :aria-label="t('输入文件版本', 'Input asset version')" data-testid="compute-input" filterable>
                <ElOption v-for="row in assets" :key="assetKey(row)" :value="assetKey(row)" :label="assetName(row)" />
              </ElSelect>
            </ElFormItem>
          </div>
          <AnalysisSchemaControl v-if="schema" :field="schema" :model-value="parameters"
            @update:model-value="parameters = recordValue($event)" />
          <ElButton native-type="submit" type="primary" data-testid="compute-submit" :disabled="!selected || !objectId || !assetId" :loading="busy">{{ t('校验并提交', 'Validate and submit') }}</ElButton>
        </ElForm>
        <p v-else>{{ t('运行任务需要业务运行员岗位。', 'An operator role is required to submit tasks.') }}</p>
      </ElCard>

      <ElCard v-if="mode === 'tasks' || mode === 'workers'" shadow="never">
        <template #header><h2>{{ mode === 'tasks' ? t('任务状态', 'Task status') : t('任务队列', 'Task queue') }}</h2></template>
        <ElEmpty v-if="!tasks.length && !busy" :description="t('暂无计算任务。', 'No analysis tasks.')" />
        <ElTable v-else :data="tasks" size="small" row-key="taskId" highlight-current-row
          @row-click="(row: ComputeTask) => activeTaskId = row.taskId">
          <ElTableColumn :label="t('算子 / 对象', 'Operator / object')" min-width="130">
            <template #default="{ row }"><button class="compute-link" type="button" @click="activeTaskId = row.taskId">{{ row.operatorId }}</button><small>{{ row.objectId }}</small></template>
          </ElTableColumn>
          <ElTableColumn :label="t('状态', 'Status')" min-width="100">
            <template #default="{ row }"><ElTag :type="row.status === 'failed' ? 'danger' : row.status === 'succeeded' ? 'success' : 'info'">{{ stateLabel(row.status) }}</ElTag></template>
          </ElTableColumn>
        </ElTable>
        <div v-if="selectedTask" class="compute-selected" aria-live="polite">
          <strong>{{ selectedTask.taskId }}</strong>
          <p v-if="selectedTask.errorCode">{{ errorLabels[selectedTask.errorCode] ? t(...errorLabels[selectedTask.errorCode]) : selectedTask.errorCode }}</p>
          <p>{{ t('执行尝试', 'Execution attempts') }} {{ selectedTask.attempts }} · {{ time(lastAttempt?.startedAt || selectedTask.createdAt) }}</p>
          <p v-if="selectedTask.status === 'queued'">{{ t('可执行时间', 'Available at') }} {{ time(selectedTask.availableAt) }}</p>
          <ElButton v-if="selectedTask.status === 'succeeded'" @click="router.push(resultPath(selectedTask?.taskId))">{{ t('打开成果', 'Open result') }}</ElButton>
          <ElButton v-else-if="selectedTask.status === 'failed'" :disabled="!canRun" :loading="busy" @click="retry(selectedTask)">{{ t('重试', 'Retry') }}</ElButton>
          <ElTable v-if="attempts.length" :data="attempts" size="small" data-testid="compute-attempts">
            <ElTableColumn prop="attempt" :label="t('尝试', 'Attempt')" width="70" />
            <ElTableColumn :label="t('开始', 'Started')" min-width="126"><template #default="{ row }">{{ time(row.startedAt) }}</template></ElTableColumn>
            <ElTableColumn :label="t('结果', 'Outcome')" min-width="106"><template #default="{ row }">{{ stateLabel(row.outcome || 'running') }}</template></ElTableColumn>
          </ElTable>
        </div>
      </ElCard>

      <ElCard v-if="mode === 'results'" shadow="never">
        <template #header><h2>{{ t('工程结构与剖面', 'Structure and profile') }}</h2></template>
        <ElSelect v-if="taskChoices.length" v-model="activeTaskId" :aria-label="t('成果任务', 'Result task')" filterable>
          <ElOption v-for="row in taskChoices" :key="String(row.taskId)" :value="String(row.taskId)" :label="row.operatorId + ' · ' + row.objectId + ' · ' + time(row.finishedAt)" />
        </ElSelect>
        <AnalysisResultChart v-if="result" :key="activeTaskId" :value="result" />
        <ElEmpty v-else :description="t('请选择已入库成果。', 'Select a stored result.')" />
      </ElCard>
      <ElCard v-if="mode === 'results'" shadow="never">
        <template #header><h2>{{ t('数据来源', 'Provenance') }}</h2></template>
        <dl v-if="selectedTask" class="compute-source">
          <div><dt>{{ t('输入文件版本', 'Input asset version') }}</dt><dd>{{ selectedTask.input.assetId }} · {{ selectedTask.input.version }}</dd></div>
          <div><dt>SHA-256</dt><dd class="compute-digest">{{ selectedTask.inputSha256 }}</dd></div>
          <div><dt>{{ t('入库时间', 'Stored at') }}</dt><dd>{{ time(selectedTask.finishedAt) }}</dd></div>
        </dl>
        <ElButton v-if="selectedTask?.result" :loading="busy" @click="download(selectedTask)">{{ t('下载成果', 'Download result') }}</ElButton>
      </ElCard>

      <ElCard v-if="mode === 'workers'" shadow="never" class="worker-card">
        <template #header><h2>{{ t('计算节点', 'Compute worker') }}</h2></template>
        <template v-if="worker">
          <div class="compute-actions"><strong>{{ worker.name || 'is3-analysis-worker' }}</strong>
            <ElTag :type="worker.status === 'healthy' ? 'success' : 'info'">{{ stateLabel(worker.status) }}</ElTag></div>
          <template v-if="worker.status === 'healthy'">
            <p>CPU · {{ worker.cpuCapacity }} {{ t('核', 'cores') }}</p><ElProgress :percentage="worker.cpuPercent ?? 0" />
            <p>{{ t('内存', 'Memory') }} · {{ bytes(worker.memoryBytes) }} / {{ bytes(worker.memoryLimitBytes) }}</p>
            <ElProgress v-if="worker.memoryBytes != null && worker.memoryLimitBytes" :percentage="Math.min(100, worker.memoryBytes / worker.memoryLimitBytes * 100)" :format="value => value.toFixed(1) + '%'" />
            <p>{{ t('可用磁盘', 'Disk free') }} · {{ bytes(worker.diskFreeBytes) }}</p>
            <p>{{ t('当前运行', 'Running now') }} {{ worker.running ?? '—' }} · {{ t('近一小时执行', 'Last hour') }} {{ worker.finishedLastHour ?? '—' }}</p>
            <div class="compute-actions"><ElTag v-for="row in status?.counts" :key="row.state">{{ stateLabel(row.state) }} {{ row.count }}</ElTag></div>
          </template>
        </template>
        <p v-else-if="!canMonitor">{{ t('算力指标需要工程管理员或运行员岗位。', 'Worker metrics require an administrator or operator role.') }}</p>
        <p v-else>{{ t('正在读取算力指标。', 'Loading worker metrics.') }}</p>
      </ElCard>
    </div>
    <ElDialog v-model="registered" :title="t('求解器注册', 'Solver registration')" width="min(560px, 94vw)">
      <ElAlert v-if="fault" :title="fault" type="error" show-icon />
      <ElEmpty v-if="!profiles.length" :description="t('计算节点暂无授权执行配置。', 'The worker has no authorized execution profiles.')" />
      <ElForm v-else label-position="top" @submit.prevent="saveOperator">
        <div class="compute-columns">
          <ElFormItem :label="t('算子编号', 'Operator ID')"><ElInput v-model="draft.operatorId" /></ElFormItem>
          <ElFormItem :label="t('算子版本', 'Operator version')"><ElInput v-model="draft.version" /></ElFormItem>
          <ElFormItem :label="t('中文名称', 'Chinese name')"><ElInput v-model="draft.title" /></ElFormItem>
          <ElFormItem :label="t('英文名称', 'English name')"><ElInput v-model="draft.titleEn" /></ElFormItem>
        </div>
        <ElFormItem :label="t('授权执行配置', 'Authorized execution profile')">
          <ElSelect v-model="draft.profileId"><ElOption v-for="row in profiles" :key="String(row.profileId)" :value="String(row.profileId)" :label="row.label + ' · ' + row.transport" /></ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('输入 JSON Schema', 'Input JSON Schema')">
          <ElInput v-model="draft.inputSchema" type="textarea" :rows="6" />
        </ElFormItem>
        <ElButton native-type="submit" type="primary" :loading="busy">{{ t('校验并注册', 'Validate and register') }}</ElButton>
      </ElForm>
    </ElDialog>
  </div>
</template>

<style scoped>
.compute-panel { display: grid; gap: 0.7rem; min-width: 0; }
.compute-grid { display: grid; grid-template-columns: minmax(0, 1.55fr) minmax(0, 1fr); align-items: start; gap: 0.75rem; }
.compute-grid:has(.worker-card) { grid-template-columns: minmax(0, 1fr) minmax(0, 1.55fr); }
.worker-card { grid-column: 1; grid-row: 1; }
.compute-actions { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 0.45rem; }
.compute-actions .el-tag { margin-inline-start: 0.25rem; }
.compute-row { padding-block: 0.55rem; border-bottom: 1px solid var(--line); }
.compute-row:last-child { border-bottom: none; }
.compute-columns { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 0.5rem; }
h2 { margin: 0; font-size: 1rem; }
small { display: block; color: var(--muted); }
.compute-link { background: transparent; border: none; color: var(--accent); cursor: pointer; padding: 0; text-align: left; }
.compute-selected { margin-block-start: 0.8rem; overflow-wrap: anywhere; }
.compute-source { display: grid; gap: 0.5rem; }
.compute-source div { display: grid; grid-template-columns: minmax(6rem, 1fr) minmax(0, 2fr); gap: 0.5rem; }
.compute-source dd { margin: 0; }
.compute-digest { overflow-wrap: anywhere; font-family: monospace; }
@media (max-width: 980px) { .compute-grid, .compute-grid:has(.worker-card) { grid-template-columns: minmax(0, 1fr); } }
</style>
