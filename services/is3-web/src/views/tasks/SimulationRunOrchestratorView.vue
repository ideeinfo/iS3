<script setup lang="ts">
import ProductionComputePanel from './ProductionComputePanel.vue'
import ManifestFilesTable from '../../components/ManifestFilesTable.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import SpatialRunPanel from './SpatialRunPanel.vue'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElDrawer, ElForm, ElFormItem, ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { replayService, spatialService, type RunPlan as Plan } from '../../stores/projectSetup'
import { useAnalysisWorkflow, type Manifest, type State } from './analysisWorkflow'

type FileMeta = components['schemas']['FileMeta']
type Service = components['schemas']['Service']
type ListedObject = components['schemas']['ListedObject']

const { t, project, auth, api, signal, busy, error, perform, explain, start, finish, getRun, collect, manifest } = useAnalysisWorkflow()
const route = useRoute()
const router = useRouter()
const spatialView = computed(() => route.query.view === 'spatial')
const linkedRun = computed(() => !spatialView.value && typeof route.query.runId === 'string' ? route.query.runId : '')
const viewOptions = computed(() => [
  { value: 'simulation', label: t('推演运行', 'Simulation runs') },
  { value: 'spatial', label: t('区域空间计算', 'Regional spatial analysis') },
])
function changeView(value: string | number | boolean) {
  void router.replace({ query: value === 'spatial' ? { view: 'spatial' } : {} })
}
const runs = ref<Record<string, State>>({})
type RunNode = { id: string; plan: Plan; children: RunNode[] }

type DirectoryPage = components['schemas']['RunDirectoryPage']
const storedPlans = ref<Plan[]>([])
const runSearch = ref(linkedRun.value)
const directoryCursor = ref<string | null>(null)
const directoryBusy = ref(false)
let directoryGeneration = 0
const presetPlans = computed<Plan[]>(() => project.setup?.runs ?? [])
const secondaryExamples = computed(() => {
  const pair = project.setup?.flood?.secondaryExamples
  const missing = presetPlans.value.find(run => run.body.runId === pair?.missing)
  const complete = presetPlans.value.find(run => run.body.runId === pair?.complete)
  return missing && complete ? { missing, complete } : undefined
})
const projectPlans = computed<Plan[]>(() => {
  const term = runSearch.value.trim().toLowerCase()
  const catalog = new Map<string, Plan>()
  for (const item of presetPlans.value) {
    if (!term || [item.body.runId, item.event.summary].some(v => v.toLowerCase().includes(term))) {
      catalog.set(item.body.runId, item)
    }
  }
  for (const item of storedPlans.value) catalog.set(item.body.runId, item)
  return [...catalog.values()]
})

const runTree = computed(() => {
  const nodes = new Map<string, RunNode>()
  for (const plan of projectPlans.value) {
    const id = String(plan.body.runId)
    nodes.set(id, { id, plan, children: [] })
  }
  const roots: RunNode[] = []
  for (const node of nodes.values()) {
    const parent = node.plan.body.parentRunId && nodes.get(String(node.plan.body.parentRunId))
    if (parent) parent.children.push(node)
    else roots.push(node)
  }
  return roots
})
const selected = ref(linkedRun.value || projectPlans.value[0]?.body.runId || '')
watch(projectPlans, list => {
  if (!list.some(item => item.body.runId === selected.value)) select(list[0]?.body.runId ?? '')
})
const state = computed(() => runs.value[selected.value])
const details = ref<Manifest>()
const plan = computed<Plan | undefined>(() => projectPlans.value.find(item => String(item.body.runId) === selected.value) ?? projectPlans.value[0])
const canStart = computed(() => ['operator'].includes(auth.session?.role ?? ''))
const canCollect = computed(() => ['operator'].includes(auth.session?.role ?? ''))

// 通用新建推演任务抽屉
const createOpen = ref(false)
const availableServices = ref<Service[]>([])
const availableObjects = ref<ListedObject[]>([])
const createForm = ref({
  eventId: `EVT-${Date.now().toString().slice(-4)}`,
  runId: `R-NEW-${Date.now().toString().slice(-4)}`,
  serviceId: '',
  serviceVersion: 'demo.1',
  objectId: '',
  summary: '通用工程模拟推演事件',
  manifestId: '',
  manifestVersion: '1',
})
const formError = ref('')
const isReplay = computed(() => createForm.value.serviceId === replayService.serviceId)

async function openCreateDrawer() {
  formError.value = ''
  createOpen.value = true
  try {
    const [svcs, objs] = await Promise.all([
      api.json<Service[]>('/services', { signal }),
      api.json<ListedObject[]>('/objects', { signal }),
    ])
    availableServices.value = svcs.filter(item => item.serviceId !== spatialService.serviceId)
    availableObjects.value = objs
    if (!createForm.value.serviceId) {
      const preferred = presetPlans.value[0]?.body ?? replayService
      createForm.value.serviceId = preferred.serviceId
      createForm.value.serviceVersion = preferred.serviceVersion
    }
    if (objs.length && !createForm.value.objectId) {
      createForm.value.objectId = String(objs[0].objectId)
    }
  } catch {
    // Allow manual entry if catalog unavailable
  }
}

function onServiceChange(serviceId: string) {
  formError.value = ''
  if (serviceId === replayService.serviceId) {
    createForm.value.serviceVersion = replayService.serviceVersion
    return
  }
  const svc = availableServices.value.find(s => s.serviceId === serviceId)
  if (svc) createForm.value.serviceVersion = svc.serviceVersion
}

async function submitCustomRun() {
  const f = createForm.value
  if (!f.eventId.trim() || !f.runId.trim() || !f.serviceId.trim() || !f.objectId.trim()) {
    ElMessage.warning(t('请完整填写事件编号、运行编号、算法服务与目标对象', 'Complete all required fields'))
    return
  }
  if (isReplay.value && (!f.manifestId || !f.manifestVersion)) {
    formError.value = t('请填写当前工程的成果清单编号和版本。', 'Enter a result manifest ID and version in this project.')
    return
  }
  await perform(async () => {
    const source = isReplay.value ? { assetId: f.manifestId, version: f.manifestVersion } : undefined
    let resultId = 'RES-' + f.runId
    let scenarioStart = new Date().toISOString()
    if (source) {
      try {
        const file = await api.readFile(source, signal)
        const description = await file.json() as Manifest
        if (description.objectId !== f.objectId || !description.resultId || !description.files[0]?.simulationTime) {
          formError.value = t('成果清单须与选中的目标对象一致，并包含时次。', 'The manifest must match the selected object and contain time frames.')
          return
        }
        resultId = description.resultId
        scenarioStart = description.files[0].simulationTime
      } catch (failure) {
        formError.value = failure instanceof PlatformError && failure.status === 404
          ? t('当前工程找不到该成果清单。请先在数据与资产页登记。', 'No matching manifest in this project. Register it in Data and assets.')
          : explain(failure)
        return
      }
    }
    const newPlan: Plan = {
    key: f.runId.trim(),
    event: {
      eventId: f.eventId.trim(),
      objectId: f.objectId.trim(),
      sourceTime: scenarioStart,
      summary: f.summary.trim() || f.eventId.trim(),
      source: 'manual',
    },
    body: {
      runId: f.runId.trim(),
      eventId: f.eventId.trim(),
      objectId: f.objectId.trim(),
      serviceId: f.serviceId.trim(),
      serviceVersion: f.serviceVersion.trim() || 'demo.1',
      snapshotId: `SNAP-${f.runId.trim()}`,
      scenarioStart,
      inputs: source ? [source] : [],
    },
      result: resultId,
    }
    await run(newPlan)
    createOpen.value = false
    await readDirectory()
    if (projectPlans.value.some(item => item.body.runId === newPlan.body.runId)) select(newPlan.body.runId)
  })
}

const captions = {
  needsInput: ['待补输入', 'Inputs needed'], submitting: ['提交中', 'Submitting'],
  uncertain: ['待核对受理结果', 'Checking acceptance'], accepted: ['已受理', 'Accepted'],
  running: ['计算中', 'Computing'], succeeded: ['计算完成', 'Computation complete'],
  failed: ['未通过', 'Failed'], cancelled: ['已取消', 'Cancelled'],
  pending: ['待接收', 'Awaiting collection'], receiving: ['核验中', 'Verifying'],
  ready: ['已核验', 'Verified'],
} as const
function statusCaption(status: keyof typeof captions) {
  const [zh, en] = captions[status]
  return t(zh, en)
}
const failedDownload = ref<{ key: string; message: string }>()
const downloadKey = (file: FileMeta) => JSON.stringify([file.assetId, file.version])
const downloadableFiles = computed(() => [...new Map((details.value?.files ?? [])
  .map(entry => [downloadKey(entry.file), entry])).values()])
function select(id: string) { selected.value = String(id); details.value = undefined; failedDownload.value = undefined }
function update(value: State) { runs.value = { ...runs.value, [String(value.runId)]: value } }
function selectRunNode(node: RunNode) {
  if (!busy.value) void perform(() => openRun(node.plan))
}
async function openRun(target: Plan) {
  select(target.body.runId)
  if (!runs.value[target.body.runId]) return
  const generation = directoryGeneration
  const active = () => !signal.aborted && generation === directoryGeneration && selected.value === target.body.runId
  const current = await getRun(target.body.runId)
  if (!active()) return
  update(current)
  const id = current.resultIds.includes(target.result) ? target.result : current.resultIds[0]
  if (current.ingest === 'ready' && id) {
    const result = await manifest(id)
    if (active()) details.value = result
  }
}

async function readDirectory(after?: string) {
  const generation = ++directoryGeneration
  const context = api.sessionContext()
  const active = () => generation === directoryGeneration && !signal.aborted && context === api.sessionContext()
  directoryBusy.value = true
  try {
    const page = await api.json<DirectoryPage>('/runs', {
      query: { after, search: runSearch.value.trim() || undefined, limit: 50 }, signal,
    })
    if (!active()) return
    const configured = new Map(presetPlans.value.map(item => [item.body.runId, item]))
    const loaded = page.items.map(row => {
      update(row.state)
      return { key: row.request.runId, body: row.request, event: row.event,
        result: row.state.resultIds[0] ?? row.offeredResultIds[0] ?? configured.get(row.request.runId)?.result ?? '' }
    })
    storedPlans.value = after ? [...storedPlans.value, ...loaded] : loaded
    directoryCursor.value = page.nextCursor
    const preferred = runSearch.value === linkedRun.value && linkedRun.value ? linkedRun.value : selected.value
    const first = projectPlans.value.find(item => item.body.runId === preferred) ?? projectPlans.value[0]
    if (!after && first) await openRun(first)
  } catch (failure) {
    if (active()) error.value = explain(failure)
  } finally {
    if (active()) directoryBusy.value = false
  }
}
watch(() => api.sessionContext(), () => {
  directoryGeneration++
  storedPlans.value = []
  runs.value = {}
  selected.value = linkedRun.value
  details.value = undefined
  directoryCursor.value = null
  if (api.sessionContext()) void readDirectory()
}, { immediate: true })
watch(linkedRun, (id, previous) => {
  if (id) {
    runSearch.value = id
    select(id)
  } else if (runSearch.value === previous) runSearch.value = ''
})
watch([runSearch, linkedRun], (_, __, onCleanup) => {
  directoryGeneration++
  directoryBusy.value = true
  directoryCursor.value = null
  storedPlans.value = []
  const timer = window.setTimeout(() => void readDirectory(), 140)
  onCleanup(() => window.clearTimeout(timer))
})
async function run(target: Plan) {
  select(target.body.runId)
  if (runs.value[target.body.runId]) {
    update(await finish(await getRun(target.body.runId), update))
    return
  }
  const parentId = String(target.body.parentRunId ?? '')
  if (parentId && !runs.value[parentId]) {
    const parent = projectPlans.value.find(item => String(item.body.runId) === parentId)
    if (parent) update(await finish(await start(parent), update))
  }
  update(await finish(await start(target), update))
}
async function receive() {
  const current = state.value
  const activePlan = plan.value
  if (!current || !activePlan || current.compute !== 'succeeded') return
  const next = await collect(current, activePlan.result)
  update(next)
  details.value = next.ingest === 'ready' && next.resultIds.includes(activePlan.result) ? await manifest(activePlan.result) : undefined
}

function saveDownload(filename: string, content: Blob) {
  const url = URL.createObjectURL(content)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}
function exportManifest() {
  const active = details.value
  if (!active) return
  saveDownload(active.resultId + '-manifest.json', new Blob([JSON.stringify(active, null, 2)], { type: 'application/json' }))
}
async function downloadFile(file: FileMeta, fileName: string) {
  const key = downloadKey(file)
  const reject = (message: string) => { failedDownload.value = { key, message } }
  const context = api.sessionContext()
  const stillActive = () => !signal.aborted && context === api.sessionContext()
  failedDownload.value = undefined
  if (!globalThis.crypto?.subtle) {
    reject(t('当前连接无法核验 SHA-256。请通过 HTTPS 或本地回环地址访问后重试。', 'This connection cannot verify SHA-256. Retry over HTTPS or a loopback address.'))
    return
  }
  try {
    const response = await api.readFile(file, signal)
    const bytes = await response.arrayBuffer()
    const contentLength = response.headers.get('Content-Length')
    const encoding = response.headers.get('Content-Encoding')
    const digest = await crypto.subtle.digest('SHA-256', bytes)
    const sha256 = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('')
    if (!stillActive()) return
    if (response.status !== 200 || bytes.byteLength !== file.byteSize || sha256 !== file.sha256
      || (contentLength !== null && (!encoding || encoding === 'identity') && Number(contentLength) !== file.byteSize)) {
      reject(t('文件字节数或 SHA-256 与清单不一致，请重新下载。', 'The file size or SHA-256 does not match the manifest. Retry the download.'))
      return
    }
    saveDownload(fileName, new Blob([bytes], { type: 'application/octet-stream' }))
  } catch (failure) {
    if (stillActive()) reject(explain(failure))
  }
}
</script>

<template>
  <section class="suite-page" data-testid="page-P12">
    <ProductionComputePanel mode="tasks" />
    <div>
      <ElSegmented :model-value="spatialView ? 'spatial' : 'simulation'" :options="viewOptions"
        :aria-label="t('任务视图', 'Task view')" data-testid="run-view" @change="changeView" />
    </div>
    <SpatialRunPanel v-if="spatialView" />
    <template v-else>
    <Teleport defer to="#is3-page-actions">
      <ElButton type="primary" size="small" :disabled="busy || !canStart" data-testid="p12-new-run" @click="openCreateDrawer">
        {{ t('+ 新建推演任务', '+ New simulation run') }}
      </ElButton>
    </Teleport>
    <RoleActionGuard
      :required-roles="['operator']"
      action-label-zh="新建推演事件、提交计算任务与接收成果"
      action-label-en="creating simulation runs and collecting results"
    />
    <header><p>{{ t('计算、成果接收和场景显示分别记录。支持按当前项目动态选择算法、对象新建推演运行。', 'Compute, ingestion and display are tracked independently. Create new runs dynamically for any project.') }}</p></header>
    <p v-if="error" class="suite-banner suite-error" role="alert">{{ error }}</p>
    <div class="suite-columns">
      <aside class="is3-panel suite-stack">
        <div class="suite-actions" style="justify-content: space-between;">
          <h2 style="margin: 0;">{{ t('试验事件与派生运行', 'Event and derived runs') }}</h2>
          <ElButton size="small" type="primary" plain :disabled="busy || !canStart" @click="openCreateDrawer">{{ t('+ 新建', '+ New') }}</ElButton>
        </div>
        <ElInput v-model="runSearch" type="search" clearable :aria-label="t('查找运行', 'Find a run')"
          :placeholder="t('查找运行', 'Find a run')" data-testid="run-search" />
        <code v-if="plan">{{ plan.body.eventId }}</code>
        <ElTree v-if="runTree.length" :data="runTree" :props="{ label: 'id' }" node-key="id" :current-node-key="selected" default-expand-all
          highlight-current :expand-on-click-node="false" :aria-label="t('运行树', 'Run tree')" :aria-busy="busy"
          data-testid="runs-tree" @node-click="selectRunNode">
          <template #default="{ data }">
            <div class="run-tree-row">
              <ElButton link type="primary" :aria-pressed="selected === data.id" :disabled="busy"
                @click.stop="selectRunNode(data)"><code>{{ data.id }}</code></ElButton>
              <small v-if="runs[data.id]" class="suite-muted">{{ statusCaption(runs[data.id].compute) }}</small>
            </div>
          </template>
        </ElTree>
        <p v-else-if="!directoryBusy && !error" role="status" class="suite-muted" data-testid="runs-empty">
          {{ runSearch.trim() ? t('没有匹配的运行。', 'No matching runs.')
            : t('当前工程暂无运行，点击「+ 新建」发起推演任务。', 'No runs in this project. Click “+ New” to start one.') }}
        </p>
        <ElButton v-if="directoryCursor" size="small" :loading="directoryBusy" @click="readDirectory(directoryCursor)">
          {{ t('加载更多运行', 'Load more runs') }}
        </ElButton>
      </aside>
      <section class="is3-panel suite-stack"><h2>{{ t('运行进度', 'Run progress') }} · {{ selected || '—' }}</h2>
        <div class="suite-three run-states" data-testid="runs-three-state">
          <div><p>{{ t('计算', 'Compute') }}</p>
            <ElTag data-testid="runs-compute-state" :data-state="state?.compute" :type="state?.compute === 'succeeded' ? 'success' : state?.compute === 'needsInput' ? 'warning' : 'info'">
              {{ state ? statusCaption(state.compute) : t('等待提交', 'Awaiting start') }}
            </ElTag>
          </div>
          <div><p>{{ t('成果接收', 'Ingestion') }}</p>
            <ElTag :data-state="state?.ingest" :type="state?.ingest === 'ready' ? 'success' : state?.ingest === 'failed' ? 'danger' : 'info'">
              {{ statusCaption(state?.ingest ?? 'pending') }}
            </ElTag>
          </div>
          <div><p>{{ t('场景显示', 'Display') }}</p>
            <ElTag data-testid="runs-display-state" :data-state="state?.display" :type="state?.display === 'ready' ? 'success' : 'info'">
              {{ state?.display === 'ready' ? statusCaption('ready') : t('未核对', 'Awaiting display check') }}
            </ElTag>
          </div>
        </div>
        <div class="suite-actions">
          <ElButton type="primary" class="is3-control primary" native-type="button" data-testid="runs-start-water"
            :disabled="busy || !canStart || !plan || plan.body.serviceId === spatialService.serviceId" @click="plan && perform(() => run(plan!))">
            {{ project.setup?.flood?.runId === selected ? t('提交水工主运行', 'Start hydraulics run') : t('提交当前运行', 'Start selected run') }}
          </ElButton>
          <ElButton class="is3-control" native-type="button" data-testid="runs-collect"
            :disabled="busy || !canCollect || state?.compute !== 'succeeded'" @click="perform(receive)">
            {{ state?.ingest === 'failed' ? t('重新接收成果', 'Retry collection') : t('接收并核验成果', 'Collect and verify results') }}
          </ElButton>
        </div>
        <p v-if="state?.ingest === 'failed'" class="suite-banner suite-error" role="alert">
          {{ t('成果接收未通过核验。可按原清单重新接收。', 'Collection did not pass verification. Retry using the original manifest.') }}
        </p>
        <p v-else-if="state?.ingest === 'ready' && state.display !== 'ready'" class="suite-muted">
          {{ t('成果接收完成，场景显示仍需独立核对。', 'Collection is complete. Display still needs a separate check.') }}
        </p>
        <p v-if="!canStart && !canCollect" class="suite-muted">
          {{ t('当前岗位可查看运行记录。提交和接收成果由有权限的岗位操作。', 'This role can view run records. An authorized operator starts runs and collects results.') }}
        </p>
      </section>
      <aside v-if="secondaryExamples" class="is3-panel suite-stack"><h2>{{ t('次生进水依赖', 'Secondary ingress inputs') }}</h2>
        <ElButton class="is3-control" native-type="button" data-testid="runs-start-missing" :disabled="busy || !canStart" @click="perform(() => run(secondaryExamples!.missing))">{{ t('检查缺件子运行', 'Check inputs for child run') }}</ElButton>
        <p v-if="state?.missing.length" class="suite-banner suite-warn" data-testid="runs-missing">{{ t('缺少输入', 'Missing inputs') }} · {{ state.missing.join(' / ') }}</p>
        <ElButton class="is3-control" native-type="button" data-testid="runs-start-interior" :disabled="busy || !canStart" @click="perform(() => run(secondaryExamples!.complete))">{{ t('使用 BOUND 和 ROOM 提交补件运行', 'Submit a new child run with BOUND and ROOM') }}</ElButton>
      </aside>
    </div>
    <section v-if="details" class="is3-panel suite-stack" data-testid="runs-manifest">
      <div class="suite-actions">
        <h2>{{ t('已核验成果清单', 'Verified result manifest') }} · {{ details.resultId }}</h2>
        <ElButton data-testid="runs-export" size="small" @click="exportManifest">{{ t('导出清单', 'Export manifest') }}</ElButton>
      </div>
      <p v-if="failedDownload" class="suite-banner suite-error" role="alert" data-testid="runs-download-error">{{ failedDownload.message }}</p>
      <ManifestFilesTable :files="downloadableFiles">
        <template #actions="{ file, fileName }">
          <ElButton size="small" :disabled="busy" :data-testid="`runs-download-${file.assetId}`" @click="perform(() => downloadFile(file, fileName))">
            {{ failedDownload?.key === downloadKey(file) ? t('重新下载', 'Retry download') : t('下载文件', 'Download file') }}
          </ElButton>
        </template>
      </ManifestFilesTable>
    </section>

    <ElDrawer v-model="createOpen" :title="t('新建通用推演任务', 'Create Simulation Run')" size="min(460px, 95vw)">
      <ElForm label-position="top" @submit.prevent="submitCustomRun">
        <ElFormItem :label="t('事件编号 (eventId)', 'Event ID')" required>
          <ElInput v-model.trim="createForm.eventId" data-testid="p12-form-event" />
        </ElFormItem>
        <ElFormItem :label="t('运行编号 (runId)', 'Run ID')" required>
          <ElInput v-model.trim="createForm.runId" data-testid="p12-form-run" />
        </ElFormItem>
        <ElFormItem :label="t('算法服务 (serviceId)', 'Algorithm service')" required>
          <ElSelect v-model="createForm.serviceId" filterable allow-create style="width: 100%;" data-testid="p12-form-service" @change="onServiceChange">
            <ElOption :value="replayService.serviceId" :label="t('已登记成果复演', 'Replay registered results')" />
            <ElOption v-for="s in availableServices" :key="`${s.serviceId}@${s.serviceVersion}`"
              :value="s.serviceId" :label="`${s.serviceId} (${s.serviceVersion})`" />
          </ElSelect>
        </ElFormItem>
        <template v-if="isReplay">
          <ElFormItem :label="t('成果清单编号', 'Result manifest ID')" required>
            <ElInput v-model.trim="createForm.manifestId" data-testid="p12-form-manifest" />
          </ElFormItem>
          <ElFormItem :label="t('清单版本', 'Manifest version')" required>
            <ElInput v-model.trim="createForm.manifestVersion" data-testid="p12-form-manifest-version" />
          </ElFormItem>
          <p class="suite-muted">{{ t('使用本工程已登记的结果文件，提交后仍需接收并核验成果。',
            'Uses result files registered in the current project. Collect and verify them after submitting.') }}</p>
        </template>
        <ElFormItem :label="t('目标工程对象 (objectId)', 'Target object')" required>
          <ElSelect v-model="createForm.objectId" filterable allow-create style="width: 100%;" data-testid="p12-form-object">
            <ElOption v-for="o in availableObjects" :key="String(o.objectId)" :value="String(o.objectId)" :label="`${o.objectId} · ${o.name}`" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('事件摘要', 'Event summary')">
          <ElInput v-model.trim="createForm.summary" />
        </ElFormItem>
        <ElAlert v-if="formError" :title="formError" :closable="false" type="error" />
        <div class="suite-actions">
          <ElButton @click="createOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
          <ElButton type="primary" native-type="submit" :loading="busy" data-testid="p12-form-submit">
            {{ isReplay ? t('创建复演任务', 'Create replay run') : t('创建事件并提交运行', 'Create & start run') }}
          </ElButton>
        </div>
      </ElForm>
    </ElDrawer>
    </template>
  </section>
</template>

<style scoped>
.suite-columns > .is3-panel { min-width: 0; grid-template-columns: minmax(0,1fr); overflow-wrap: anywhere; }
.suite-columns > aside > .el-button { min-width: 0; max-width: 100%; height: auto; min-height: 32px; white-space: normal; margin-inline: 0; }
.suite-columns > aside:first-child { display: flex; flex-direction: column; align-items: stretch; }
.suite-columns :deep(.el-tree) { overflow: auto; max-height: max(12rem, calc(100dvh - 16rem)); }
.run-tree-row :deep(.el-button) { min-width: 0; height: auto; max-width: 100%; }
.run-tree-row :deep(.el-button span), .run-tree-row code { overflow: hidden; text-overflow: ellipsis; }
@media (max-width: 900px) { .suite-columns { grid-template-columns: minmax(0,1fr); } }

.run-tree-row { display:flex; flex:1; min-width:0; gap:6px; justify-content:space-between; align-items:center; }
.run-tree-row small { overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
.run-states { display:grid; gap:8px; }
.run-states > div { padding:7px; min-width:0; border:1px solid var(--line); border-radius:6px; background:var(--panel-raised); }
.run-states p { color:var(--muted); margin:0 0 5px; }
.run-states .el-tag { height:auto; min-height:24px; max-width:100%; white-space:normal; }
.run-states :deep(.el-tag__content) { overflow-wrap:anywhere; }
</style>
