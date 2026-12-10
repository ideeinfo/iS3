<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import PointDirectory from './PointDirectory.vue'
import { useMeasurementPage, type CatalogPoint } from './measurementPage'
import FacilityZoneBindingForm from './FacilityZoneBindingForm.vue'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { fromModelPosition, modelPosition, type MarkerCoordinate, type ModelPart, type ModelXYZ } from './pointCatalog'
import GeographicProjectView from '../scenes/GeographicProjectView.vue'
import OfficialFbxViewport from '../scenes/OfficialFbxViewport.vue'
import { projectModelCatalog, projectSceneProfile, type ModelLayerSpec } from '../scenes/sceneProfiles'

type Workspace = components['schemas']['IotTwinWorkspace']
type Location = components['schemas']['PointLocation']
type Coordinate = Location['coordinate']
type Draft = Pick<Location, 'coordinate' | 'bimElementId'>

const { api, auth, bearer, project, t } = useWorkbench()
const sceneProfile = computed(() => projectSceneProfile(project))
const facility = computed(() => sceneProfile.value.surveyedFacility)
const hasFacilityReplay = computed(() => !!facility.value?.replay)
const view = ref<'facility' | 'model'>('model')
watch([() => project.currentProjectId, hasFacilityReplay], ([, replay]) => {
  view.value = replay ? 'facility' : 'model'
}, { immediate: true })

const configured = computed(() => project.setup?.iot)
const canWrite = computed(() => auth.session?.role === 'iot_engineer')
const leftCollapsed = ref(window.matchMedia('(max-width: 560px)').matches)
const rightCollapsed = ref(window.matchMedia('(max-width: 720px)').matches)
const pageDirectory = useMeasurementPage()
const directoryControls = pageDirectory.controls
const workspace = ref<Workspace>()
const viewport = ref<InstanceType<typeof OfficialFbxViewport>>()
const pointId = ref('')
const selectedPoint = ref<CatalogPoint>()
const partKey = ref('')
const partSearch = ref('')
const parts = ref<ModelPart[]>([])
const mode = ref<'model' | 'gis'>('model')
const placing = ref(false)
const gisReady = ref(false)
const draft = ref<Draft>()
const issue = ref('')
const catalogIssue = ref('')
const stale = ref(false)
const busy = ref(false)
const loading = ref(false)
const generation = ref(0)
const modelSelection = ref('')
const placementModels = computed(() => projectModelCatalog(sceneProfile.value).filter(model => model.source !== 'registration'))
const sceneModels = computed(() => placementModels.value.filter(model => model.source === 'scene'))
const facilityModels = computed(() => new Map(placementModels.value.flatMap(model =>
  model.facilityId ? [[model.facilityId, model] as const] : [])))
const modelOptions = computed(() => {
  const useComposite = sceneModels.value.length > 1
    && new Set(sceneModels.value.map(layer => JSON.stringify([layer.assetId, layer.version]))).size === sceneModels.value.length
  const options: { key: string; label: string; layers: ModelLayerSpec[]; facilityId?: string }[] = useComposite ? [{
    key: 'composite', label: t('工程合模', 'Project composite'), layers: sceneModels.value,
  }] : []
  for (const model of placementModels.value) {
    const ownerFacility = selectedPoint.value?.facilityId ?? selectedPoint.value?.parentId
    const label = model.facilityId && model.facilityId === ownerFacility && model.labelZh === model.facilityId
      ? (selectedPoint.value?.facilityName || selectedPoint.value?.parentName || model.facilityId) : t(model.labelZh, model.labelEn)
    options.push({ key: 'model:' + model.id, label: label + ' · ' + model.assetId + ' v' + model.version,
      layers: [model], facilityId: model.facilityId })
  }
  return options
})
const pointFacility = computed(() => facilityModels.value.get(selectedPoint.value?.facilityId ?? selectedPoint.value?.parentId ?? '')?.facilityId)
const eligibleModels = computed(() => modelOptions.value.filter(model => !pointId.value || model.facilityId === pointFacility.value))
const activeModel = computed(() => eligibleModels.value.find(model => model.key === modelSelection.value) ?? eligibleModels.value[0])
const activeLayers = computed(() => activeModel.value?.layers ?? [])
const viewportKey = computed(() => JSON.stringify([project.currentProjectId, project.setupState?.generation,
  activeLayers.value.map(layer => [layer.id, layer.version])]))
watch(viewportKey, () => { parts.value = [] }, { flush: 'sync' })
const savedByPoint = computed(() => new Map((workspace.value?.pointLocations ?? []).map(point => [point.pointId, point])))
const legacyByPoint = computed(() => {
  const result = new Map<string, Workspace['bindings'][number]>()
  for (const row of workspace.value?.bindings ?? []) {
    if (row.siteMode === project.site && !result.has(row.pointId)) result.set(row.pointId, row)
  }
  return result
})
function outdatedPlacement(parent: string | null | undefined, coordinate: MarkerCoordinate | undefined) {
  const source = coordinate?.placement
  if (source?.method !== 'model-surface') return false
  const model = facilityModels.value.get(parent ?? '')
  return model
    ? model.assetId !== source.asset.assetId || model.version !== source.asset.version || model.id !== source.layerId
    : source.layerId?.startsWith('facility:') === true
}
const directory = computed(() => pageDirectory.data.value.items.map(row => {
  const location = savedByPoint.value.get(row.objectId)?.coordinate ?? legacyByPoint.value.get(row.objectId)?.markerCoord
    ?? configured.value?.points[row.objectId]?.anchor
  const outdated = outdatedPlacement(row.facilityId ?? row.parentId, location)
  return { id: row.objectId, name: row.name, category: row.category, locatable: !!location && !outdated,
    context: [row.parentName, row.facilityName && row.facilityName !== row.parentName ? row.facilityName : '', row.channel].filter(Boolean).join(' · '),
    badge: outdated ? t('需重新布点', 'Placement needs updating') : location ? t('已布点', 'Placed') : t('未布点', 'Unplaced') }
}))
const inputMode = computed(() => [{ label: t('模型', 'Model'), value: 'model' }, { label: t('GIS 地图', 'GIS map'), value: 'gis' }])
const models = computed(() => [...new Set(Object.values(configured.value?.points ?? {}).map(item => item.objectId))])
const matchingParts = computed(() => {
  const query = partSearch.value.trim().toLocaleLowerCase()
  return parts.value.filter(part => [part.key, part.label, part.assetId].some(text => text.toLocaleLowerCase().includes(query)))
})
const saved = computed(() => savedByPoint.value.get(pointId.value))
const legacy = computed(() => legacyByPoint.value.get(pointId.value))
const seed = computed(() => configured.value?.points[pointId.value])
const persisted = computed<MarkerCoordinate | undefined>(() => saved.value?.coordinate ?? legacy.value?.markerCoord ?? seed.value?.anchor)
const outdated = computed(() => !draft.value && outdatedPlacement(selectedPoint.value?.facilityId ?? selectedPoint.value?.parentId, persisted.value))
const recordedModel = computed(() => persisted.value?.placement?.asset)
const coordinate = computed(() => draft.value?.coordinate ?? persisted.value)
const modelPart = computed(() => parts.value.find(part => part.key === partKey.value))
function partForElement(element?: string) {
  return element && seed.value?.componentId === element ? seed.value.objectId : element ?? ''
}
const locatedPart = computed(() => partForElement(draft.value ? draft.value.bimElementId
  : saved.value ? saved.value.bimElementId : legacy.value?.bimElementId ?? seed.value?.componentId))
const component = computed(() => partKey.value && seed.value?.objectId === partKey.value ? seed.value.componentId : partKey.value)
const colors = computed<Record<string, string>>(() => partKey.value ? { [partKey.value]: '#459aee' } : {})
const inModel = computed(() => !outdated.value && coordinate.value && coordinate.value.placement?.method !== 'gis-surface'
  && modelPart.value && locatedPart.value === partKey.value
  ? modelPosition(coordinate.value, modelPart.value, project.setup?.flood ? project.activeProject?.spatial.localCrs : undefined)
  : undefined)
const placementLabel = computed(() => placing.value ? t('取消布点', 'Cancel placement')
  : coordinate.value ? t('重新布点', 'Place again')
    : mode.value === 'gis' ? t('在 GIS 上布点', 'Place on GIS') : t('在模型上布点', 'Place on model'))
const sourceReady = computed(() => mode.value === 'gis' ? gisReady.value : parts.value.length > 0)
const placeReady = computed(() => !!pointId.value && !!workspace.value && sourceReady.value && !loading.value && !busy.value)
const canSave = computed(() => canWrite.value && !!pointId.value && !!draft.value && !!workspace.value && !placing.value
  && !loading.value && !busy.value && !stale.value && draft.value.coordinate.placement.configurationVersion === project.setupState?.currentVersion)

function selectPoint(id: string) {
  selectedPoint.value = id ? pageDirectory.known.value.find(row => row.objectId === id)
    ?? (selectedPoint.value?.objectId === id ? selectedPoint.value : undefined) : undefined
  pointId.value = id
  draft.value = undefined
  placing.value = false
  stale.value = false
  issue.value = ''
  partKey.value = outdated.value ? '' : locatedPart.value
  const source = persisted.value?.placement
  const model = source?.method === 'gis-surface' ? source.modelReference : source?.asset
  modelSelection.value = eligibleModels.value.find(option => option.layers.length === 1 && option.layers.some(layer =>
    layer.assetId === model?.assetId && layer.version === model.version
    && (source?.method !== 'model-surface' || layer.id === source.layerId)))?.key ?? ''
  mode.value = source?.method === 'gis-surface' ? 'gis' : 'model'
  void nextTick(focusPart)
}

function chooseModel(key: string) {
  if (!eligibleModels.value.some(model => model.key === key)) return
  draft.value = undefined
  placing.value = false
  partKey.value = outdated.value ? '' : locatedPart.value
  issue.value = ''
  modelSelection.value = key
}
function focusPart() {
  if (mode.value === 'model' && partKey.value) viewport.value?.focusObject(partKey.value, inModel.value)
}
function choosePart(id: string) {
  partKey.value = id
  focusPart()
}
function pickModel(id: string) {
  if (busy.value || placing.value) return
  const match = Object.entries(configured.value?.points ?? {}).find(([, point]) => point.objectId === id)
  if (match && !pointId.value && workspace.value && !pageDirectory.loading.value) selectPoint(match[0])
  choosePart(id)
}
function finishPick(coordinate: Coordinate, bimElementId?: string) {
  draft.value = { coordinate, bimElementId }
  placing.value = false
  issue.value = ''
}
function placeModel(id: string, hit: ModelXYZ) {
  const part = parts.value.find(item => item.key === id)
  if (!part || !placing.value || !canWrite.value || !pointId.value) return
  partKey.value = id
  const asset = { assetId: part.assetId, version: part.version }
  finishPick({ ...fromModelPosition(hit, part), placement: {
    method: 'model-surface', asset, modelReference: asset, layerId: part.layerId, verticalDatum: 'model-local', unit: 'm',
    configurationVersion: project.setupState?.currentVersion,
  } }, component.value)
}
function placeGis(hit: Coordinate) {
  if (!placing.value || !canWrite.value || !pointId.value) return
  const part = modelPart.value
  const previousSource = coordinate.value?.placement
  const previousModel = previousSource?.method === 'gis-surface' ? previousSource.modelReference : previousSource?.asset
  const stillEligible = previousModel && eligibleModels.value.some(option => option.layers.some(layer =>
    layer.assetId === previousModel.assetId && layer.version === previousModel.version))
  const reference = part ? { assetId: part.assetId, version: part.version }
    : stillEligible && partKey.value && partKey.value === locatedPart.value ? previousModel : undefined
  finishPick({ ...hit, placement: { ...hit.placement, modelReference: reference } }, reference ? component.value : undefined)
}
function togglePlacement() {
  placing.value = !placing.value
  issue.value = ''
}
function discardDraft() {
  selectPoint(pointId.value)
}
function miss() {
  issue.value = t('该位置没有可用的表面或高程，请重新点选。', 'No surface or elevation at this location. Pick again.')
}
watch(mode, value => {
  placing.value = false
  issue.value = ''
  if (value === 'model') { gisReady.value = false; void nextTick(focusPart) }
})

function explain(error: unknown) {
  return error instanceof PlatformError && error.message ? error.message
    : t('测点位置操作未完成，请重试。', 'The measurement point operation could not be completed. Try again.')
}
watch([bearer, generation, configured, () => project.setupLoading, view], async ([session], _, clean) => {
  const controller = new AbortController()
  clean(() => controller.abort())
  workspace.value = undefined
  selectPoint('')
  catalogIssue.value = ''
  loading.value = !!session && !project.setupLoading && view.value === 'model'
  if (!loading.value) return
  try {
    const entry = await api.json<Workspace>('/iot/twin-bindings', { signal: controller.signal })
    if (!controller.signal.aborted) workspace.value = entry
  } catch (error) {
    if (!controller.signal.aborted) catalogIssue.value = explain(error)
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate: true })
async function reloadLocation() {
  const session = bearer.value
  const id = pointId.value
  busy.value = true
  try {
    const current = await api.json<Workspace>('/iot/twin-bindings')
    if (session === bearer.value && id === pointId.value) {
      workspace.value = current
      selectPoint(id)
    }
  } catch (error) {
    if (session === bearer.value) issue.value = explain(error)
  } finally { busy.value = false }
}
async function saveLocation() {
  const pending = draft.value
  const id = pointId.value
  const session = bearer.value
  if (!canSave.value || !pending) return
  issue.value = ''
  busy.value = true
  try {
    const location = await api.json<Location>('/iot/point-placements/{pointId}', {
      params: { pointId: id }, method: 'PUT',
      body: { ...pending, expectedRevision: saved.value?.revision ?? 0 },
    })
    if (session === bearer.value && workspace.value && id === pointId.value) {
      workspace.value = { ...workspace.value, pointLocations: [
        ...(workspace.value.pointLocations ?? []).filter(row => row.pointId !== id), location,
      ] }
      partKey.value = partForElement(location.bimElementId)
      draft.value = undefined
    }
  } catch (error) {
    if (session !== bearer.value || id !== pointId.value) return
    stale.value = error instanceof PlatformError && error.code === 'POINT_LOCATION_CONFLICT'
    issue.value = stale.value ? t('测点位置已更新，请重新载入后再布点。', 'The location has changed. Reload it before placing the point again.')
      : explain(error)
  } finally { busy.value = false }
}
</script>

<template>
  <article class="case-page binding-page" data-testid="p09-page" @keydown.esc="placing && togglePlacement()">
    <div v-if="hasFacilityReplay" class="case-row binding-views" role="group" :aria-label="t('绑定方式', 'Binding mode')">
      <ElButton size="small" :type="view === 'facility' ? 'primary' : 'default'" :aria-pressed="view === 'facility'"
        @click="view = 'facility'">{{ t('设施分区', 'Facility zones') }}</ElButton>
      <ElButton size="small" :type="view === 'model' ? 'primary' : 'default'" :aria-pressed="view === 'model'"
        @click="view = 'model'">{{ t('构件布点', 'Component placement') }}</ElButton>
    </div>
    <FacilityZoneBindingForm v-if="view === 'facility' && facility" :key="project.currentProjectId" :facility="facility" />
    <template v-else>
      <RoleActionGuard :required-roles="['iot_engineer']" action-label-zh="保存测点位置" action-label-en="save measurement point locations" />
      <section class="binding-layout">
        <div class="binding-toolbar">
          <div class="case-row">
            <strong>{{ t('空间视图', 'Spatial view') }}</strong>
            <ElSegmented v-model="mode" :options="inputMode" size="small" data-testid="p09-mode" />
            <label v-if="mode === 'model'" class="placement-model-picker">
              <span>{{ t('布点模型', 'Placement model') }}</span>
              <ElSelect :model-value="activeModel?.key ?? ''" size="small" data-testid="p09-model-source"
                :aria-label="t('布点模型', 'Placement model')" :placeholder="t('暂无可用模型','No available model')"
                :disabled="busy || !eligibleModels.length" @change="chooseModel">
                <ElOption v-for="option in modelOptions" :key="option.key" :value="option.key" :label="option.label"
                  :disabled="!eligibleModels.includes(option)" />
              </ElSelect>
            </label>
            <ElButton v-if="canWrite" size="small" :disabled="!placeReady" :type="placing ? 'primary' : 'default'"
              :aria-pressed="placing" data-testid="p09-place" @click="togglePlacement">{{ placementLabel }}</ElButton>
          </div>
          <div v-if="canWrite" class="case-row">
            <ElButton v-if="draft" size="small" :disabled="busy" data-testid="p09-discard" @click="discardDraft">{{ t('取消修改', 'Discard changes') }}</ElButton>
            <ElButton type="primary" size="small" :loading="busy" :disabled="!canSave" data-testid="p09-submit"
              @click="saveLocation">{{ t('保存位置', 'Save location') }}</ElButton>
          </div>
        </div>
        <div class="binding-stage">
          <div class="binding-viewport">
            <OfficialFbxViewport v-if="activeLayers.length" ref="viewport" v-show="mode === 'model'" catalog-parts :placing="placing && mode === 'model'"
              :marker-position="inModel" @catalog="parts = $event" @place="placeModel" @miss="miss"
              :key="viewportKey" immersive viewport-id="p09-geometry"
              :enable-gis-basemap="!project.setup?.flood" :gis-placement="sceneProfile.gisPlacement"
              :layers="activeLayers" :allowed-ids="activeLayers.length > 1 ? models : []" :optional-object-ids="models"
              :selected="partKey" :colors="colors" :view-angle="0"
              :pick-labels="models" :marker-label="pointId" @pick="pickModel" @ready="focusPart" />
            <ElEmpty v-else-if="mode === 'model' && !project.setupLoading" class="placement-model-empty" data-testid="p09-no-model"
              :description="t('当前工程没有可用于布点的模型。', 'This project has no model available for placement.')">
              <RouterLink :to="{ name: 'P02' }">{{ t('查看工程模型目录', 'Open project model catalog') }}</RouterLink>
            </ElEmpty>
            <GeographicProjectView v-if="mode === 'gis'" mode="map" interactive immersive :placing="placing"
              :marker="coordinate" :point-label="pointId" @ready="gisReady = $event" @place="placeGis" @miss="miss" />
            <p v-if="placing" class="placement-guide" role="status">{{ mode === 'gis'
              ? t('单击地形表面确定位置和高程。', 'Click the terrain to select a location and elevation.')
              : t('单击构件表面确定位置。', 'Click a component surface to place the point.') }}</p>
            <FloatingGlassWing v-model:collapsed="leftCollapsed" class="binding-points"
              :title="t('测点列表', 'Measurement points')" data-testid="p09-point">
              <PointDirectory :key="project.currentProjectId" :entries="directory" :controls="directoryControls" :selected="pointId"
                :loading="loading || pageDirectory.loading.value" :issue="catalogIssue || pageDirectory.error.value"
                :disabled="busy || loading || pageDirectory.loading.value || !workspace"
                @select="selectPoint" @retry="generation++; pageDirectory.reload()" />
            </FloatingGlassWing>
          </div>
          <FloatingGlassWing v-model:collapsed="rightCollapsed" class="binding-settings" side="right" :title="t('位置详情', 'Location details')">
            <details class="component-directory" data-testid="p09-part">
              <summary>
                {{ t('构件列表', 'Components') }}
                <span>{{ parts.length }}</span>
              </summary>
              <ElInput v-model="partSearch" size="small" clearable data-testid="p09-part-search"
                :aria-label="t('搜索构件或模型', 'Search component or model')" :placeholder="t('搜索构件或模型', 'Search component or model')" />
              <ul v-if="matchingParts.length" class="component-list">
                <li v-for="part in matchingParts" :key="part.key">
                  <button type="button" :aria-pressed="partKey === part.key" :disabled="busy"
                    :title="part.label" data-is3-source-label @click="choosePart(part.key)">
                    <strong>{{ part.label }}</strong><small>{{ part.assetId }} · v{{ part.version }}</small>
                  </button>
                </li>
              </ul>
              <p v-else class="case-caption" role="status">{{ parts.length ? t('没有匹配的构件。', 'No matching components.')
                : t('暂无可选构件。', 'No components are available.') }}</p>
            </details>
            <div class="binding-summary">
              <ElDescriptions :column="1" size="small">
                <ElDescriptionsItem :label="t('台账测点', 'Registered point')">{{ pointId || '—' }}</ElDescriptionsItem>
                <ElDescriptionsItem :label="t('所属对象', 'Parent object')">
                  {{ selectedPoint?.parentName ? selectedPoint.parentName + ' (' + selectedPoint.parentId + ')' : selectedPoint?.parentId || '—' }}
                </ElDescriptionsItem>
                <ElDescriptionsItem :label="t('当前模型', 'Current model')">
                  <span data-testid="placement-model-ref">{{ activeModel?.label || '—' }}</span>
                </ElDescriptionsItem>
                <ElDescriptionsItem :label="t('选中构件', 'Selected component')"><span data-testid="p09-component">{{ component || '—' }}</span></ElDescriptionsItem>
                <ElDescriptionsItem v-if="coordinate" :label="t('位置来源', 'Placement source')">
                  {{ coordinate.placement?.method === 'gis-surface' ? t('GIS 地形', 'GIS terrain')
                    : coordinate.placement?.method === 'model-surface' ? t('模型表面', 'Model surface') : t('既有位置', 'Existing location') }}
                </ElDescriptionsItem>
                <ElDescriptionsItem v-if="coordinate" :label="t('坐标基准', 'Coordinate reference')">{{ coordinate.crs }}</ElDescriptionsItem>
                <ElDescriptionsItem v-if="coordinate" :label="t('落点坐标', 'Placement coordinates')">
                  <span data-testid="p09-coordinate">{{ coordinate.e.toFixed(3) }} / {{ coordinate.n.toFixed(3) }} / {{ coordinate.u.toFixed(3) }}</span>
                </ElDescriptionsItem>
              </ElDescriptions>
              <RouterLink v-if="activeLayers.length" class="placement-catalog-link" :to="{ name: 'P02' }">
                {{ t('查看工程模型目录', 'Open project model catalog') }}
              </RouterLink>
              <div role="status" class="case-row">
                <ElTag v-if="draft" type="warning" disable-transitions data-testid="p09-placement-draft">{{ t('待保存', 'Unsaved') }}</ElTag>
                <ElAlert v-else-if="outdated && recordedModel" type="warning" :closable="false" data-testid="p09-placement-model-updated"
                  :title="t('需重新布点。原坐标属于 ', 'Place the point again. The saved coordinates belong to ')
                    + recordedModel.assetId + ' v' + recordedModel.version" />
                <ElTag v-else-if="saved" type="success" disable-transitions data-testid="p09-result">{{ t('位置已保存', 'Location saved') }} · v{{ saved.revision }}</ElTag>
                <p v-else-if="canWrite && !coordinate && !placing" class="case-caption">
                  {{ pointId ? t('请在模型或 GIS 上布点。', 'Place the point on the model or GIS.') : t('请先选择测点。', 'Select a measurement point.') }}
                </p>
              </div>
              <ElAlert v-if="issue" :title="issue" type="error" :closable="false" data-testid="p09-error" />
              <ElButton v-if="stale" size="small" :loading="busy" data-testid="p09-reload-binding" @click="reloadLocation">
                {{ t('重新载入位置', 'Reload location') }}
              </ElButton>
            </div>
          </FloatingGlassWing>
        </div>
      </section>
    </template>
  </article>
</template>

<style scoped>
.binding-page { display: flex; flex-direction: column; height: 100%; min-height: 395px; }
.binding-views { flex-wrap: wrap; gap: 6px; }
.binding-views .el-button { margin: 0; }
.binding-layout { display: flex; flex-direction: column; flex: 1; min-height: 0; border: 1px solid var(--line); border-radius: 7px; overflow: hidden; }
.binding-toolbar { padding: 5px 10px; display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 5px; background: var(--panel); border-bottom: 1px solid var(--line); }
.binding-toolbar .el-button { margin: 0; }
.binding-toolbar .case-row { min-width: 0; flex-wrap: wrap; gap: 6px; }
.placement-model-picker { display: flex; align-items: center; flex-wrap: wrap; min-width: 0; gap: 6px; }
.placement-model-picker .el-select { width: min(350px, 92vw); max-width: 100%; }
.placement-model-empty { flex: 1; }
.placement-model-empty a, .placement-catalog-link { color: var(--accent); font-size: var(--type-meta); }
.placement-catalog-link { display: inline-block; margin-block: 5px; }
.binding-stage { position: relative; isolation: isolate; flex: 1; min-height: 0; display: flex; flex-direction: column; }
.binding-viewport { position: relative; min-width: 0; min-height: 340px; flex: 1; display: flex; }
.binding-points { width: min(248px, 34%); max-height: calc(100% - 78px); }
.binding-settings { max-height: calc(100% - 78px); }
.component-directory, .binding-summary { margin-bottom: 6px; padding-block: 5px; border-bottom: 1px solid var(--line); }
.component-directory summary { font-weight: 600; font-size: var(--type-body); cursor: pointer; overflow-wrap: anywhere; }
.component-directory summary span { margin-inline-start: 4px; color: var(--accent); font-weight: 500; }
.component-directory .el-input { margin-block: 6px; }
.component-list { list-style: none; margin: 0; padding: 0; max-height: max(10rem, 40dvh); overflow: auto; }
.component-list button { display: grid; text-align: start; gap: 1px; width: 100%; padding: 4px 6px; border: 1px solid transparent;
  border-radius: 5px; color: var(--text); background: transparent; font: inherit; cursor: pointer; overflow-wrap: anywhere; }
.component-list button:hover { background: var(--panel-raised); }
.component-list button[aria-pressed='true'] { border-color: var(--line); background: var(--accent-soft); color: var(--accent); }
.component-list small { color: var(--muted); font-size: var(--type-meta); }
.binding-summary, .binding-summary :deep(.el-descriptions__cell) { overflow-wrap: anywhere; }
.binding-summary :deep(.el-descriptions__cell) { white-space: normal; }
.placement-guide { position: absolute; z-index: 2; inset-inline-start: 50%; inset-block-end: 64px; transform: translateX(-50%);
  width: max-content; max-width: calc(100% - 20px); padding: 4px 8px; margin: 0; background: var(--panel); color: var(--text);
  border: 1px solid var(--line); border-radius: 5px; font-size: var(--type-meta); pointer-events: none; text-align: center; }
@media (max-width: 720px) {
  .binding-page { height: auto; }
  .binding-viewport { min-height: max(340px, 60dvh); }
  .binding-points { width: min(232px, 65%); }
  .binding-settings { position: relative; width: auto; max-width: none; max-height: none; inset: auto; margin: 5px 6px; }
  .binding-settings.collapsed { width: auto; max-width: none; }
}
</style>
