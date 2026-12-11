<script setup lang="ts">
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { computed, defineAsyncComponent, onBeforeUnmount, ref, watch } from 'vue'
import { ChevronDown } from 'lucide-vue-next'
import { PlatformError } from '../../api/platformClient'
import type { components, operations } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { displayGeometry } from './displayGeometry'
import OfficialFbxViewport from '../scenes/OfficialFbxViewport.vue'
import { projectModelCatalog, projectSceneProfile, type RegistrationCoordinates } from '../scenes/sceneProfiles'
import FacilityModelLink from './FacilityModelLink.vue'
import RegionModelLink from './RegionModelLink.vue'
import { ElCollapse, ElCollapseItem } from 'element-plus'
import OsgbConvertDrawer from './OsgbConvertDrawer.vue'
import UnifiedProjectFileDrawer from '../data/UnifiedProjectFileDrawer.vue'
import { assetCatalog, type FileMeta } from '../projects/projectCatalog'
import { nextAssetVersion } from '../../utils/autoIdentifier'
import { modelDirectory, type DirectoryModel, type SelectedModel } from './modelDirectory'

type ModelOutcome = operations['createModelJob']['responses'][202]['content']['application/json']
type ModelJob = components['schemas']['ModelJobSummary']
type ModelInput = components['schemas']['ModelJobRequest']
const { api, auth, bearer, project, t } = useWorkbench()
const SpatialModelRegistrationDialog = defineAsyncComponent(() => import('./SpatialModelRegistrationDialog.vue'))
const sceneProfile = computed(() => projectSceneProfile(project))
const engine = ref<'builtin' | 'suitgp'>('builtin')
const externalId = ref('')
const jobId = ref(`MDL-${crypto.randomUUID().slice(0, 8)}`)
const modelId = ref(sceneProfile.value.registration.primaryAssetId)
const version = ref('1')
const issue = ref('')
const geometryIssue = ref('')
const outcome = ref<ModelOutcome>()
const projectSupportsModel = computed(() => sceneProfile.value.registration.supportsBuiltinJob)
const supportsComposite = computed(() => Boolean(sceneProfile.value.registration.supportsCompositePreview || sceneProfile.value.modelLayers.length > 1))
const compositeObjectIds = computed(() => sceneProfile.value.resultBinding?.objects.map(obj => String(obj.id)) ?? [])
const faces = ref<ReturnType<typeof displayGeometry>>([])
const modelBytes = ref<number>()
const compositeBytes = ref<number>()
const projection = ref<{ assetId: string; version: string; byteSize: number }>()
const busy = ref(false)
const confirmedKey = ref<{ body: string; key: string }>()
const immersiveTab = ref<'model' | 'composite' | 'projection' | 'check'>('model')
const modelAttempt = ref(0)
type LinkPurpose = 'placement' | 'analysis'
const modelLink = ref<{ model: SelectedModel; purpose: LinkPurpose }>()
const osgbDrawerOpen = ref(false)
const spatialUploadOpen = ref(false)
const registrationOpen = ref(false)
const jobAdvancedOpen = ref<string[]>([])
const registeredFiles = ref<FileMeta[]>([])
const filesLoading = ref(false)
const filesFailed = ref(false)
let filesRequest: AbortController | undefined
const startsCollapsed = window.matchMedia('(max-width: 1040px)').matches
const leftCollapsed = ref(startsCollapsed)
const rightCollapsed = ref(startsCollapsed)
const canSubmit = computed(() => auth.session?.role === 'project_admin')
const sourceAsset = computed(() => sceneProfile.value.registration.primaryAssetId)
const sourceVersion = computed(() => sceneProfile.value.registration.primaryVersion ?? '')
const inputAsset = ref(sourceAsset.value)
const inputVersion = ref('')
const format = ref<'fbx' | 'gltf'>('gltf')
const jobs = ref<ModelJob[]>([])
const submittedState = computed(() => jobs.value.find(job => job.jobId === outcome.value?.jobId)?.state ?? outcome.value?.state)
const selectedJob = ref('')
const activeJob = computed(() => jobs.value.find(job => job.jobId === selectedJob.value))
const jobIssue = ref('')
const modelSearch = ref('')
const selectedModel = ref('')
const projectModels = computed(() => projectModelCatalog(sceneProfile.value))
const catalog = computed(() => modelDirectory(sceneProfile.value, registeredFiles.value, jobs.value, project.setupDocument?.spatialRegions))
const visibleModels = computed(() => {
  const query = modelSearch.value.trim().toLocaleLowerCase()
  return catalog.value.filter(model => [model.labelZh, model.labelEn, model.assetId, 'v' + model.version, model.fileName, ...model.facilities, ...model.regions]
    .some(value => value?.toLocaleLowerCase().includes(query)))
})
const inspectedModel = computed(() => catalog.value.find(model => model.id === selectedModel.value)
  ?? catalog.value.find(model => model.assetId === sourceAsset.value && model.version === sourceVersion.value)
  ?? catalog.value[0])
const registrationCandidates = computed(() => {
  if (!canSubmit.value) return inspectedModel.value ? [inspectedModel.value] : []
  return registeredFiles.value.filter(file => ['model/gltf-binary', 'model/gltf+json', 'application/vnd.is3.spatial-bundle+json']
    .includes(file.mediaType ?? '') || /\.(gltf|glb)$/i.test(file.fileName ?? ''))
})
const canProject = computed(() => projectSupportsModel.value && inspectedModel.value?.assetId === sourceAsset.value
  && inspectedModel.value?.version === sourceVersion.value)
function modelUse(model: DirectoryModel) {
  if (model.source === 'facility' || model.source === 'registry') return t('已登记模型', 'Registered model')
  if (model.source === 'job') return t('已发布作业产物', 'Published job output')
  if (model.source === 'registration') return t('配准模型', 'Registration model')
  const use = model.role === 'reference' ? t('参考图层', 'Reference layer') : t('工程图层', 'Project layer')
  return model.isolateIds?.length === 1 ? use + ' · ' + model.isolateIds[0] : use
}
async function readRegisteredModels() {
  filesRequest?.abort()
  if (!bearer.value || !canSubmit.value) return
  const request = new AbortController()
  filesRequest = request
  filesLoading.value = true
  filesFailed.value = false
  try {
    const rows = await assetCatalog(api, request.signal)
    if (!request.signal.aborted) registeredFiles.value = rows
  } catch {
    if (!request.signal.aborted) {
      registeredFiles.value = []
      filesFailed.value = true
    }
  } finally {
    if (!request.signal.aborted) filesLoading.value = false
  }
}
const jobSources = computed(() => [...new Set([
  sourceAsset.value, ...projectModels.value.map(layer => layer.assetId),
  ...(project.setup?.twin?.model ? [project.setup.twin.model] : []),
  ...jobs.value.flatMap(job => job.sourceAsset ? [job.sourceAsset.assetId] : []),
])].filter(Boolean))
const sourceParts = computed(() => sceneProfile.value.registration.isolateIds)
const renderedLayer = computed(() => inspectedModel.value ? [inspectedModel.value] : [])
let refreshTimer: ReturnType<typeof setTimeout> | undefined
let directoryRequest = 0
function chooseSource(id: string) {
  inputAsset.value = id
  const known = jobs.value.filter(job => job.sourceAsset?.assetId === id)
  const references = [...projectModels.value, ...(project.setup?.referencedAssets ?? []),
    ...known.flatMap(job => job.sourceAsset ? [job.sourceAsset] : [])]
  const versions = new Set(references.filter(asset => asset.assetId === id).map(asset => asset.version))
  inputVersion.value = id === sourceAsset.value && sourceVersion.value ? sourceVersion.value
    : versions.size === 1 ? versions.values().next().value ?? '' : ''
  const match = known.find(job => job.sourceAsset?.version === inputVersion.value)
  format.value = match?.sourceFormat === 'fbx' ? 'fbx' : 'gltf'
}
function stateLabel(state: string) {
  const words: Record<string,[string,string]> = { queued: ['排队中','Queued'], running: ['转换中','Converting'],
    published: ['已发布','Published'], failed: ['失败','Failed'] }
  return t(...(words[state] ?? [state,state] as [string,string]))
}
async function refreshJobs() {
  clearTimeout(refreshTimer)
  const ticket = ++directoryRequest
  if (!bearer.value) return
  try {
    const rows = await api.json<ModelJob[]>('/models/jobs')
    if (ticket !== directoryRequest) return
    const newOutput = rows.some(row => row.outputAsset && !jobs.value.some(previous =>
      previous.outputAsset?.assetId === row.outputAsset?.assetId && previous.outputAsset?.version === row.outputAsset?.version))
    jobs.value = rows
    if (newOutput && !filesLoading.value) void readRegisteredModels()
    if (!rows.some(row => row.jobId === selectedJob.value)) selectedJob.value = rows[0]?.jobId ?? ''
    jobIssue.value = ''
    if (rows.some(row => ['queued','running'].includes(row.state) && row.request?.engineMode === 'builtin' && row.sourceFormat === 'fbx'))
      refreshTimer = setTimeout(refreshJobs, 3000)
  } catch {
    if (ticket === directoryRequest) jobIssue.value = t('暂时无法读取作业目录。','Job directory temporarily unavailable.')
  }
}
onBeforeUnmount(() => { ++directoryRequest; clearTimeout(refreshTimer); filesRequest?.abort() })
const loadedAssets = computed(() => {
  if (immersiveTab.value === 'composite' && compositeBytes.value !== undefined) {
    const sources = sceneProfile.value.modelLayers.map(layer => `${layer.assetId} v${layer.version}`)
    return `${compositeBytes.value} B · ${sources.join(' + ')}`
  }
  if (immersiveTab.value === 'projection' && projection.value) {
    const { assetId, version, byteSize } = projection.value
    return `${byteSize} B · ${assetId} v${version}`
  }
  if (immersiveTab.value === 'model' && inspectedModel.value && modelBytes.value !== undefined) {
    const model = inspectedModel.value
    return `${modelBytes.value} B · ${model.assetId} v${model.version}`
  }
  return ''
})
const noMaterials = {}
const noPicking: string[] = []
watch(sourceAsset, value => {
  modelId.value = value
  modelBytes.value = undefined
})

function reloadModel() {
  immersiveTab.value = 'model'
  modelBytes.value = undefined
  compositeBytes.value = undefined
  modelAttempt.value++
}

function inspectModel(id: string) {
  selectedModel.value = id
  reloadModel()
}

function inspectJobAsset(asset: components['schemas']['AssetRef']) {
  const model = catalog.value.find(entry => entry.assetId === asset.assetId && entry.version === asset.version)
  if (model) inspectModel(model.id)
}

function showProjection() {
  immersiveTab.value = 'projection'
  if (!faces.value.length) void operate(false)
}
const checkPoints = computed(() => sceneProfile.value.registration.checkPoints ?? [])
const checkPointId = ref('')
watch(checkPoints, points => {
  if (!points.some(point => point.id === checkPointId.value)) checkPointId.value = points[0]?.id ?? ''
}, { immediate: true })
const checkPoint = computed(() => checkPoints.value.find(point => point.id === checkPointId.value))
const residual = computed(() => {
  const point = checkPoint.value
  return point ? point.after.map((value, index) => value - point.target[index]) : []
})
const distance = computed(() => Math.hypot(...residual.value))
const withinTolerance = computed(() => !!checkPoint.value && distance.value <= checkPoint.value.toleranceM)
const plotExtent = computed(() => {
  const point = checkPoint.value
  if (!point) return 1
  const extents = [point.before, point.after].flatMap(coordinates => [
    Math.abs(coordinates[0] - point.target[0]), Math.abs(coordinates[1] - point.target[1]),
  ])
  return Math.max(point.toleranceM, ...extents)
})
const pointProjection = (coordinates: RegistrationCoordinates, target: RegistrationCoordinates) => ({
  x: 82 + 44 * ((coordinates[0] - target[0]) / plotExtent.value),
  y: 58 - 44 * ((coordinates[1] - target[1]) / plotExtent.value),
})
const checkPhases = computed(() => checkPoint.value ? [
  { id: 'before', value: checkPoint.value.before, label: t('配准前', 'Before registration') },
  { id: 'after', value: checkPoint.value.after, label: t('配准后', 'After registration') },
] : [])
watch(bearer, () => {
  modelLink.value = undefined
  selectedModel.value = ''
  modelSearch.value = ''
  registeredFiles.value = []
  filesFailed.value = false
  filesLoading.value = false
  void readRegisteredModels()
}, { immediate: true })
watch([bearer, sourceAsset, sourceVersion, () => project.setupState?.generation], () => {
  jobs.value = []
  chooseSource(project.setup?.twin?.model ?? sourceAsset.value)
  selectedJob.value = ''
  faces.value = []
  projection.value = undefined
  outcome.value = undefined
  issue.value = ''
  geometryIssue.value = ''
  reloadModel()
  void refreshJobs()
}, { immediate: true })

async function loadGeometry(assetId: string, assetVersion: string) {
  const response = await api.readFile({ assetId, version: assetVersion })
  const body = await response.arrayBuffer()
  const length = response.headers.get('Content-Length')
  const encoding = response.headers.get('Content-Encoding')
  // 内容接口在发送前已按登记的 SHA-256 和字节数核验源文件。
  if (length !== null && (!encoding || encoding === 'identity') && body.byteLength !== Number(length)) {
    throw new Error('模型响应字节数不符')
  }
  const geometry = displayGeometry(JSON.parse(new TextDecoder().decode(body)), sourceParts.value)
  if (!geometry.length) throw new Error('模型没有当前工程的登记构件')
  return { geometry, byteSize: body.byteLength }
}

async function operate(create: boolean, retry?: ModelInput) {
  if (busy.value || create && !canSubmit.value) return
  if (!create && (!projectSupportsModel.value || !sourceAsset.value || !sourceVersion.value)) return
  if (create && engine.value === 'suitgp' && !externalId.value.trim()) {
    issue.value = t('请输入已获许可的 SUITGP 工程编号。', 'Enter an authorized SUITGP project ID.')
    return
  }
  issue.value = ''
  geometryIssue.value = ''
  busy.value = true
  let stage = 'geometry'
  const session = bearer.value
  const setup = project.setupState?.generation
  const isCurrent = () => session === bearer.value && setup === project.setupState?.generation
  const source = { assetId: create ? inputAsset.value.trim() : sourceAsset.value,
    version: create ? inputVersion.value.trim() : sourceVersion.value }
  try {
    if (create) {
      stage = 'model'
      const origin = project.activeProject?.spatial
      if (!origin && !retry) {
        issue.value = t('请先读取当前项目的空间坐标基准。', 'Load the spatial reference for this project first.')
        return
      }
      const body: ModelInput = retry ?? {
        jobId: jobId.value.trim(), modelId: modelId.value.trim(), version: version.value.trim(),
        layerRole: 'interactive', sourceFormat: format.value, engineMode: engine.value,
        ...(engine.value === 'builtin' ? { sourceAsset: source }
          : { suitgpProjectId: externalId.value.trim() }),
        spatialTransform: { crs: origin!.localCrs, originLonLat: [origin!.originLon, origin!.originLat], offsetM: [0, 0, 0], rotationDeg: [0, 0, 0] },
      }
      const content = JSON.stringify(body)
      if (retry || confirmedKey.value?.body !== content) confirmedKey.value = { body: content, key: crypto.randomUUID() }
      const result = await api.json<ModelOutcome>('/models/jobs', {
        method: 'POST', body, idempotencyKey: confirmedKey.value.key,
      })
      if (!isCurrent()) return
      outcome.value = result
      selectedJob.value = result.jobId
      await refreshJobs()
      return
    }
    stage = 'geometry'
    faces.value = []
    projection.value = undefined
    const result = await loadGeometry(source.assetId, source.version)
    if (!isCurrent()) return
    faces.value = result.geometry
    projection.value = { ...source, byteSize: result.byteSize }
  } catch (error) {
    if (!isCurrent()) return
    if (stage === 'model') {
      issue.value = error instanceof PlatformError ? `${error.code} · ${error.status}`
        : t('模型作业未完成。', 'The model job did not complete.')
      return
    }
    if (error instanceof PlatformError && (error.status === 401 || error.status === 403)) {
      geometryIssue.value = t('当前会话无法读取该模型。', 'This session cannot read this model.')
    } else if (error instanceof PlatformError && error.status === 404) {
      geometryIssue.value = t('未找到已登记的模型文件。', 'The registered model file could not be found.')
    } else {
      geometryIssue.value = t('无法读取或验证简化几何。', 'The simplified geometry could not be read or verified.')
    }
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <article class="case-page registration-page" data-testid="p02-page">
    <Teleport defer to="#is3-page-actions">
      <RouterLink class="el-button el-button--small" to="/data/explorer">{{ t('上传新模型资产 (P06)', 'Upload model asset') }}</RouterLink>
      <ElButton size="small" type="primary" plain data-testid="p02-osgb-open" @click="osgbDrawerOpen = true">
        {{ t('原生 OSGB → 3D Tiles', 'OSGB → 3D Tiles') }}
      </ElButton>
      <ElButton size="small" :type="immersiveTab === 'check' ? 'primary' : 'default'"
        :aria-pressed="immersiveTab === 'check'" data-testid="p02-compare" @click="immersiveTab = 'check'">
        {{ t('配准核查', 'Registration check') }}
      </ElButton>
      <ElButton v-if="canSubmit || registrationCandidates.length" size="small" data-testid="p02-spatial-registration-open"
        :disabled="filesLoading" @click="registrationOpen = true">{{ t('三维配准', '3D registration') }}</ElButton>
    </Teleport>
    <FacilityModelLink v-if="modelLink?.purpose === 'placement'" :model="modelLink.model" @close="modelLink = undefined" />
    <RegionModelLink v-else-if="modelLink?.purpose === 'analysis'" :model="modelLink.model" :files="registeredFiles" @close="modelLink = undefined" />
    <OsgbConvertDrawer v-model="osgbDrawerOpen" :files="registeredFiles" @converted="refreshJobs" />
    <SpatialModelRegistrationDialog v-if="registrationOpen" :files="registrationCandidates" :initial="inspectedModel"
      :editable="canSubmit" @close="registrationOpen = false" />
    <RoleActionGuard
      :required-roles="['project_admin']"
      action-label-zh="提交模型转换与发布作业"
      action-label-en="submitting model conversion jobs"
    />
    <div class="model-layout">
      <FloatingGlassWing v-if="immersiveTab !== 'check'" v-model:collapsed="leftCollapsed" :title="t('工程模型目录', 'Project model catalog')">
        <ElDescriptions :column="1" size="small">
          <ElDescriptionsItem v-if="project.activeProject?.spatial" :label="t('工程高程基准', 'Engineering vertical datum')">
            {{ project.activeProject.spatial.verticalDatum }} · {{ project.activeProject.spatial.localCrs }}
          </ElDescriptionsItem>
        </ElDescriptions>
        <div class="model-directory" data-testid="p02-model-directory">
          <ElInput v-if="catalog.length" v-model="modelSearch" clearable size="small"
            :aria-label="t('搜索工程模型', 'Search project models')" :placeholder="t('搜索名称、资产编号或版本', 'Search names, asset IDs or versions')" />
          <ul v-if="visibleModels.length" class="model-entries">
            <li v-for="model in visibleModels" :key="model.id" :class="{ inspected: immersiveTab === 'model' && inspectedModel?.id === model.id }">
              <button type="button" :aria-pressed="immersiveTab === 'model' && inspectedModel?.id === model.id"
                @click="inspectModel(model.id)">
                <strong>{{ t(model.labelZh, model.labelEn) }}</strong>
                <code>{{ model.assetId }} · v{{ model.version }}</code>
                <small>{{ modelUse(model) }}</small>
                <small v-if="model.facilities.length">{{ t('布点设施', 'Placement facilities') }} · {{ model.facilities.join('、') }}</small>
                <small v-if="model.regions.length">{{ t('计算区域', 'Analysis regions') }} · {{ model.regions.join('、') }}</small>
              </button>
              <ElDropdown v-if="immersiveTab === 'model' && inspectedModel?.id === model.id" class="model-link-menu"
                trigger="click" placement="bottom-start" :disabled="canSubmit && (!model.registered || filesLoading || filesFailed)"
                @command="(purpose: LinkPurpose) => { modelLink = { model, purpose } }">
                <ElButton size="small" plain :disabled="canSubmit && (!model.registered || filesLoading || filesFailed)" data-testid="p02-model-link">
                  {{ canSubmit ? t('关联模型', 'Link model') : t('查看关联', 'View links') }} <ChevronDown :size="13" aria-hidden="true" />
                </ElButton>
                <template #dropdown>
                  <ElDropdownMenu :aria-label="t('模型用途', 'Model purpose')">
                    <ElDropdownItem command="placement" data-testid="p02-placement-purpose">
                      <span class="model-purpose-detail">
                        <strong>{{ t('设施布点', 'Facility point placement') }}</strong>
                        <small>{{ t('为设施的直属测点指定布点模型', 'Set the model for the facility’s direct measurement points') }}</small>
                      </span>
                    </ElDropdownItem>
                    <ElDropdownItem v-if="canSubmit || model.regions.length" command="analysis" data-testid="p02-analysis-purpose">
                      <span class="model-purpose-detail">
                        <strong>{{ t('区域计算', 'Regional analysis') }}</strong>
                        <small>{{ t('关联区域、建筑要素和计算资料', 'Link a region, building features and analysis inputs') }}</small>
                      </span>
                    </ElDropdownItem>
                  </ElDropdownMenu>
                </template>
              </ElDropdown>
              <small v-if="canSubmit && immersiveTab === 'model' && inspectedModel?.id === model.id && !model.registered && !filesLoading && !filesFailed"
                class="catalog-note">{{ t('此版本缺少已登记的模型文件。', 'This version has no registered model file.') }}</small>
            </li>
          </ul>
          <p v-else-if="!filesLoading && !filesFailed" class="case-caption" role="status">{{ catalog.length || !canSubmit
            ? t('没有匹配的模型。', 'No matching models.')
            : t('当前工程暂无已登记模型。', 'This project has no registered models.') }}</p>
          <p v-if="filesLoading" class="case-caption" role="status">{{ t('正在读取已登记版本…', 'Loading registered versions…') }}</p>
          <div v-else-if="filesFailed" class="case-caption" role="status">{{ t('已登记版本读取失败。', 'Registered versions could not be loaded.') }}
            <ElButton link @click="readRegisteredModels">{{ t('重试读取目录', 'Retry catalog') }}</ElButton>
          </div>
          <RouterLink :to="{ name: 'P06' }">{{ t('查看文件与数据管理', 'Open Files & Data') }}</RouterLink>
          <ElButton v-if="canSubmit" size="small" type="primary" plain data-testid="p02-spatial-upload-open" @click="spatialUploadOpen = true">
            {{ t('+ 上传三维模型 / 3D Tiles', '+ Upload 3D Model / Tileset') }}
          </ElButton>
          <ElButton v-if="inspectedModel" size="small" data-testid="p02-read-model" @click="reloadModel">
            {{ t('重新读取模型', 'Reload model') }}
          </ElButton>
        </div>
      </FloatingGlassWing>
      <FloatingGlassWing v-if="immersiveTab !== 'check'" v-model:collapsed="rightCollapsed" :title="t('模型转换发布作业', 'Model conversion and publishing')" side="right">
        <ElForm label-position="top" @submit.prevent="operate(true)">
          <ElFormItem :label="t('处理引擎', 'Engine')">
            <ElSelect v-model="engine" data-testid="p02-engine" :aria-label="t('处理引擎', 'Engine')">
              <ElOption value="builtin" :label="t('内置 glTF / FBX', 'Built-in glTF / FBX')" />
              <ElOption value="suitgp" label="SUITGP" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem v-if="engine === 'suitgp'" :label="t('SUITGP 工程编号', 'SUITGP project ID')">
            <ElInput v-model="externalId" data-testid="p02-suitgp-id" />
          </ElFormItem>
          <p v-if="engine === 'suitgp'" class="case-caption">{{ t('执行外部模型作业需要 SUITGP 授权和连接。', 'External model jobs require authorized SUITGP connectivity.') }}</p>
          <template v-if="engine === 'builtin'">
            <ElFormItem :label="t('已登记原件','Registered source')">
              <ElSelect v-model="inputAsset" filterable allow-create default-first-option data-testid="p02-source" @change="chooseSource">
                <ElOption v-for="id in jobSources" :key="id" :label="id" :value="id" />
              </ElSelect>
            </ElFormItem>
            <ElFormItem :label="t('原件版本','Source version')"><ElInput v-model.trim="inputVersion" required /></ElFormItem>
            <ElFormItem :label="t('原件格式','Source format')">
              <ElSelect v-model="format" data-testid="p02-source-format">
                <ElOption value="gltf" label="glTF" /><ElOption value="fbx" label="FBX" />
              </ElSelect>
            </ElFormItem>
          </template>
          <p class="case-caption" style="margin: 4px 0 8px;">
            {{ t('系统自动编号', 'Auto IDs') }}：<code>{{ jobId }}</code> · <code>{{ modelId || 'MODEL' }} v{{ version }}</code>
          </p>
          <ElCollapse v-model="jobAdvancedOpen" style="margin-bottom: 10px;">
            <ElCollapseItem name="advanced" :title="t('高级选项（自定义作业/模型编号与版本）', 'Advanced (custom IDs & version)')">
              <ElFormItem :label="t('作业编号', 'Job ID')"><ElInput v-model.trim="jobId" required /></ElFormItem>
              <ElFormItem :label="t('模型编号', 'Model ID')"><ElInput v-model.trim="modelId" required /></ElFormItem>
              <ElFormItem :label="t('发布版本', 'Release version')"><ElInput v-model.trim="version" required /></ElFormItem>
            </ElCollapseItem>
          </ElCollapse>
          <ElButton type="primary" native-type="submit" :loading="busy" :disabled="!canSubmit || engine === 'builtin' && (!inputAsset || !inputVersion)" data-testid="p02-submit">
            {{ t('提交模型作业', 'Submit model job') }}
          </ElButton>
          <ElAlert v-if="issue" :title="issue" type="error" :closable="false" />
          <ElTag v-if="outcome && submittedState" data-testid="p02-state" :data-state="submittedState"
            :type="submittedState === 'published' ? 'success' : submittedState === 'failed' ? 'danger' : 'info'">
            {{ outcome.jobId }} · {{ stateLabel(submittedState) }}
          </ElTag>
        </ElForm>
        <section class="job-directory" data-testid="p02-job-directory">
          <div class="case-row"><strong>{{ t('项目模型作业','Project model jobs') }}</strong>
            <ElButton link @click="refreshJobs">{{ t('刷新','Refresh') }}</ElButton></div>
          <ElAlert v-if="jobIssue" :title="jobIssue" type="warning" :closable="false" />
          <ElSelect v-if="jobs.length" v-model="selectedJob" filterable :aria-label="t('选择作业','Choose job')">
            <ElOption v-for="job in jobs" :key="job.jobId" :value="job.jobId" :label="`${job.modelId} v${job.version} · ${job.jobId}`" />
          </ElSelect>
          <p v-else-if="!jobIssue" class="case-caption">{{ t('暂无可见作业。','No visible jobs.') }}</p>
          <template v-if="activeJob">
            <p>{{ stateLabel(activeJob.state) }} · {{ activeJob.sourceFormat }}</p>
            <p v-if="activeJob.sourceAsset">{{ t('原件','Source') }} {{ activeJob.sourceAsset.assetId }} v{{ activeJob.sourceAsset.version }}</p>
            <code v-if="activeJob.sourceSha256">{{ activeJob.sourceSha256 }}</code>
            <p v-if="activeJob.converter">{{ activeJob.converter }}</p>
            <p v-if="activeJob.outputAsset">{{ t('产物','Output') }} {{ activeJob.outputAsset.assetId }} v{{ activeJob.outputAsset.version }}</p>
            <code v-if="activeJob.outputSha256">{{ activeJob.outputSha256 }}</code>
            <p v-if="activeJob.message" data-source-text>{{ activeJob.message === '等待外部转换服务接入' ? t('等待外部转换服务接入','Awaiting external converter') : activeJob.message }}</p>
            <ElButton v-if="activeJob.outputAsset" size="small" data-testid="p02-show-output"
              @click="inspectJobAsset(activeJob.outputAsset)">{{ t('查看发布产物','View published output') }}</ElButton>
            <ElButton v-if="canSubmit && activeJob.state === 'failed' && activeJob.request" size="small"
              :loading="busy" @click="operate(true, activeJob.request)">{{ t('重新转换','Retry conversion') }}</ElButton>
          </template>
        </section>
      </FloatingGlassWing>
      <section class="model-stage">
        <div class="model-stage-header">
          <div class="case-row">
            <h2 class="card-title">{{ t('构件与配准视图', 'Components and registration') }}</h2>
            <ElButton size="small" :type="immersiveTab === 'model' ? 'primary' : 'default'"
              :aria-pressed="immersiveTab === 'model'" @click="immersiveTab = 'model'">{{ t('三维模型', '3D model') }}</ElButton>
            <ElButton v-if="supportsComposite" size="small" data-testid="p02-composite-tab"
              :type="immersiveTab === 'composite' ? 'primary' : 'default'" :aria-pressed="immersiveTab === 'composite'"
              @click="immersiveTab = 'composite'">{{ t('合模预览', 'Composite view') }}</ElButton>
            <ElButton v-if="canProject && sourceAsset" size="small" data-testid="p02-projection-tab" :aria-pressed="immersiveTab === 'projection'"
              :type="immersiveTab === 'projection' ? 'primary' : 'default'" @click="showProjection">{{ t('正投影', 'Orthographic view') }}</ElButton>
          </div>
          <div class="case-row spatial-links">
            <RouterLink class="el-button el-button--small" :to="{ name: 'P17', query: { view: 'model' } }">{{ t('查看原模型', 'Open source model') }}</RouterLink>
            <RouterLink class="el-button el-button--small" :to="{ name: 'P17', query: { view: 'map' } }">{{ t('查看正射地图', 'Open orthophoto') }}</RouterLink>
            <RouterLink class="el-button el-button--small" :to="{ name: 'P17', query: { view: 'terrain' } }">{{ t('查看地形', 'Open terrain') }}</RouterLink>
          </div>
        </div>
        <OfficialFbxViewport v-if="immersiveTab === 'model'" :key="`${project.currentProjectId}-${inspectedModel?.id}-${inspectedModel?.version}-${modelAttempt}`" immersive viewport-id="p02-viewport"
          :layers="renderedLayer" :allowed-ids="noPicking" :colors="noMaterials" selected=""
          :view-angle="0" @ready="(_, size) => modelBytes = size" />
        <OfficialFbxViewport v-else-if="immersiveTab === 'composite'" :key="`composite-${project.currentProjectId}-${modelAttempt}`" immersive
          enable-gis-basemap :gis-placement="sceneProfile.gisPlacement"
          viewport-id="p02-composite-viewport" :layers="sceneProfile.modelLayers" :allowed-ids="compositeObjectIds"
          :pick-labels="compositeObjectIds" :colors="noMaterials" selected="" :view-angle="0" @ready="(_, size) => compositeBytes = size" />
        <div v-else-if="immersiveTab === 'projection'" class="model-projection">
          <svg v-if="faces.length" data-testid="p02-geometry" viewBox="0 0 410 190" role="img" :aria-label="t('模型构件正投影', 'Orthographic component preview')">
            <path d="M24 154 H386 M24 166 H386 M24 178 H386" stroke="var(--line)" fill="none" />
            <polygon v-for="(face, index) in faces" :key="index" :points="face.points"
              :fill="sourceParts?.includes(face.objectId) ? 'var(--success)' : 'var(--accent)'" fill-opacity=".55" stroke="var(--text)" stroke-width=".5" />
          </svg>
          <ElAlert v-if="geometryIssue" class="geometry-alert" :title="geometryIssue" type="error" :closable="false">
            <ElButton link :disabled="busy" @click="operate(false)">{{ t('重试读取', 'Retry model load') }}</ElButton>
          </ElAlert>
        </div>
        <section v-else class="registration-checks" :aria-label="t('配准核查', 'Registration check')">
          <template v-if="checkPoint">
            <div class="case-row check-toolbar">
              <label class="case-row">{{ t('核查点', 'Check point') }}
                <ElSelect v-model="checkPointId" class="check-select" size="small" filterable
                  :aria-label="t('核查点', 'Check point')" data-testid="p02-check-point">
                  <ElOption v-for="point in checkPoints" :key="point.id" :value="point.id" :label="point.id" />
                </ElSelect>
              </label>
              <ElTag size="small" :type="withinTolerance ? 'success' : 'warning'" data-testid="p02-check-status">
                {{ withinTolerance ? t('在允许范围内', 'Within tolerance') : t('超出允许范围', 'Outside tolerance') }}
              </ElTag>
              <strong data-testid="p02-residual">{{ distance.toFixed(4) }} m</strong>
              <span>{{ t('容差', 'Tolerance') }} {{ checkPoint.toleranceM }} m</span>
            </div>
            <div class="check-plots">
              <figure v-for="phase in checkPhases" :key="phase.id">
                <figcaption><strong>{{ phase.label }}</strong><code>{{ phase.value.join(', ') }} m</code></figcaption>
                <svg viewBox="0 0 164 120" role="img" :aria-label="phase.label">
                  <path d="M16 58 H148 M82 12 V107" fill="none" stroke="var(--line)" />
                  <circle cx="82" cy="58" :r="44 * (checkPoint.toleranceM / plotExtent)" fill="none" stroke="var(--muted)" stroke-dasharray="2 2" />
                  <line x1="82" y1="58" :x2="pointProjection(phase.value, checkPoint.target).x" :y2="pointProjection(phase.value, checkPoint.target).y" stroke="var(--accent)" />
                  <circle :cx="pointProjection(phase.value, checkPoint.target).x" :cy="pointProjection(phase.value, checkPoint.target).y" r="2.5" fill="var(--accent)" />
                  <text x="145" y="53" fill="var(--muted)" font-size="8">E</text>
                  <text x="87" y="17" fill="var(--muted)" font-size="8">N</text>
                </svg>
              </figure>
            </div>
            <div class="case-row check-coordinates">
              <span>{{ t('目标 E / N / U', 'Target E / N / U') }} <code>{{ checkPoint.target.join(' / ') }} m</code></span>
              <span>{{ t('残差 E / N / U', 'Residual E / N / U') }} <code>{{ residual.map(value => value.toFixed(3)).join(' / ') }} m</code></span>
            </div>
          </template>
          <ElEmpty v-else :description="t('当前工程尚未配置配准核查点。', 'No registration check points are configured for this project.')"
            :image-size="58" data-testid="p02-check-empty">
            <RouterLink class="el-button el-button--small" to="/projects/list">{{ t('查看工程配置', 'Open project configuration') }}</RouterLink>
          </ElEmpty>
        </section>
        <p v-if="loadedAssets" class="model-stage-meta" data-testid="p02-bytes">
          {{ loadedAssets }}
        </p>
      </section>
    </div>
    <UnifiedProjectFileDrawer
      v-if="canSubmit"
      v-model="spatialUploadOpen"
      :allowed="canSubmit"
      :existing-files="registeredFiles"
      :prefer-model="true"
      default-title-zh="上传三维模型或 3D Tiles"
      default-title-en="Upload 3D Model or 3D Tiles"
      accept-hint=".glb,.gltf,.fbx,.obj,.zip"
      @registered="async (meta) => {
        await readRegisteredModels()
        inputAsset = meta.assetId
        inputVersion = meta.version
        modelId = meta.assetId
        version = nextAssetVersion(registeredFiles, meta.assetId)
      }"
    />
  </article>
</template>

<style scoped>
.card-title { margin: 0; font-size: 14px; font-weight: 600; }
.registration-page { height: 100%; min-height: 395px; display: block; }
.model-layout { position: relative; height: 100%; min-height: 395px; border: 1px solid var(--line); border-radius: 7px; overflow: hidden; }
.model-layout > :deep(.floating-glass-wing) { inset-block-start: 53px; max-height: calc(100% - 65px); }
.model-stage { display: flex; flex-direction: column; height: 100%; min-height: 0; background: var(--panel); }
.model-stage-header { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 6px; padding: 6px 9px; border-bottom: 1px solid var(--line); }
.model-stage-header .el-button { margin: 0; }
.model-stage :deep(.fbx-fallback) { margin: auto; justify-items: center; text-align: center; }
.model-stage-meta { margin: 0; padding: 4px 9px; color: var(--muted); font-size: 12px; overflow-wrap: anywhere; }
.model-directory, .model-entries { display: grid; gap: 6px; }
.model-entries { margin: 0; padding: 0; list-style: none; }
.model-entries li { border: 1px solid var(--line); border-radius: 5px; background: var(--panel); overflow-wrap: anywhere; }
.model-entries li.inspected { border-color: var(--accent); background: var(--el-color-primary-light-9); }
.model-link-menu { margin: 0 8px 7px; }
.model-link-menu .el-button { gap: 4px; }
.model-purpose-detail {
  display: grid; padding-block: 4px; max-inline-size: min(21rem, calc(100vw - 44px)); white-space: normal;
}
.model-purpose-detail small { color: var(--muted); line-height: 1.4; }
.model-entries .catalog-note { display: block; margin: 0 8px 7px; }
.model-entries button[aria-pressed] {
  display: grid; gap: 4px; width: 100%; padding: 7px 8px; border-radius: 5px; border: 0;
  color: var(--text); background: transparent; text-align: start; cursor: pointer; overflow-wrap: anywhere;
}
.model-entries button:focus-visible { outline: 2px solid var(--accent); outline-offset: 1px; }
.model-entries small { color: var(--muted); }
.model-directory > a { color: var(--accent); font-size: 13px; }
.model-directory > .el-button { justify-self: start; }
.model-projection { flex: 1; display: grid; place-items: center; min-height: 0; background: var(--scene-bg); }
.model-projection svg { width: 100%; height: 100%; }
.geometry-alert { width: min(360px, 100%); }
.job-directory { margin-top: 12px; padding-top: 8px; border-top: 1px solid var(--line); overflow-wrap: anywhere; }
.job-directory p { margin: 6px 0; }
.job-directory code { color: var(--muted); font-size: 11px; }
.registration-checks { flex:1; min-height:0; overflow:auto; display:flex; flex-direction:column; gap:10px; padding:12px; }
.registration-checks :deep(.el-empty) { margin:auto; }
.check-toolbar,.check-coordinates { flex-wrap:wrap; gap:8px 12px; }
.check-select { width:clamp(7rem, 24vw, 13rem); }
.check-plots { flex:1; min-height:190px; display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px; }
.check-plots figure { min-width:0; margin:0; border:1px solid var(--line); border-radius:6px; padding:9px; display:flex; flex-direction:column; }
.check-plots figcaption { display:flex; flex-wrap:wrap; gap:4px 9px; overflow-wrap:anywhere; }
.check-plots svg { flex:1; min-height:145px; width:100%; }
.check-coordinates { color:var(--muted); font-size:var(--type-meta); overflow-wrap:anywhere; }
.model-layout :deep(.el-form-item) { margin-bottom: 8px; }
.model-layout .el-alert, .model-layout .el-tag { margin-top: 6px; }
@media (max-width: 720px) {
  .registration-page, .model-layout, .model-stage { height: auto; }
  .model-layout { display: flex; flex-direction: column; }
  .model-stage { order: -1; }
  .model-stage > :deep(.fbx) { flex: auto; min-height: min(430px, 58dvh); }
  .model-projection { min-height: 295px; }
  .check-plots { grid-template-columns:minmax(0,1fr); }
  .model-layout > :deep(.floating-glass-wing) { position: relative; inset: auto; width: auto; max-width: none; margin: 4px 8px; }
}
</style>
