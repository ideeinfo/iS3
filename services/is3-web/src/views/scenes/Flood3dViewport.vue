<script setup lang="ts">
import { sceneGeography } from './geographicScene'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import type { Scene } from '../tasks/analysisWorkflow'
import type { Elevation } from './floodScene'
import type { BuiltinCesiumAdapter } from '../../adapters/BuiltinCesiumAdapter'
import { FacilityDatumMismatch, type IotMarker, type SceneCameraView } from '../../adapters/SceneEngineAdapter'
import type { GeographyState } from '../../adapters/CesiumGeography'
import { PlatformError } from '../../api/platformClient'
import type { FacilityFrame, FacilityMarker } from './useFacilityReplay'
import type { SurveyedFacility } from './sceneProfiles'
import type { FloodReplayFrame } from './floodReplay'
import { useWorkbench } from '../../workbench/context'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import FloodGridPreview from './FloodGridPreview.vue'
import SceneGeographyControls from './SceneGeographyControls.vue'
import type { SpatialTarget } from './spatialResultGeometry'

const props = defineProps<{ scene: Scene; markers?: IotMarker[]; selectedPointId?: string; entranceName?: string; elevation?: Elevation; frame?: FloodReplayFrame; highlight: boolean; playing: boolean; pointId?: string; resultId?: string; facility?: SurveyedFacility; facilityFrame?: FacilityFrame; facilityMarkers?: FacilityMarker[]; selectedFacilityZone?: string; spatialTargets?: SpatialTarget[]; spatialSelection?: string }>()
const emit = defineEmits<{
  selectPoint: [pointId: string]
  selectEntrance: []
  selectSpatial: [key: string]
  selectFacilityZone: [zoneId: string]
  frameReady: [frame: FloodReplayFrame]
  frameError: [frame: FloodReplayFrame]
  cameraMotion: [moving: boolean]
  earthOverview: []
  facilityView: [active: boolean]
}>()
type Perspective = 'local' | 'earth' | 'facility'
const { api, locale, project, t } = useWorkbench()
const host = ref<HTMLDivElement>()
const status = ref<'loading' | 'ready' | 'unavailable'>('loading')
const perspective = ref<Perspective>('local')
const flight = ref<Perspective>()
const facilityState = ref<'loading' | 'ready' | 'failed' | 'denied' | 'datum-mismatch'>()
const wetZones = ref(0)
let facilityRequest: AbortController | undefined
const geography = shallowRef<GeographyState>({ status: 'loading' })
const visible = reactive({ aerial: true, terrain: true, surroundings: true, raster: true, depthHighlight: true, gauge: true })
const panelCollapsed = ref(window.matchMedia('(max-width: 560px)').matches)
const layersActive = ref(false)
const threshold = computed(() => props.frame?.thresholdM.toFixed(2))
const layerChoices = computed(() => [
  { id: 'aerial', label: t('航空影像', 'Aerial imagery'), enabled: geography.value.aerial },
  { id: 'terrain', label: t('公开地形', 'Public terrain'), enabled: geography.value.terrain },
  { id: 'surroundings', label: t('周边建筑', 'Context buildings'), enabled: geography.value.surroundings },
  { id: 'raster', label: t('淹没水深', 'Flood depth'), enabled: !!props.frame },
  { id: 'depthHighlight', label: threshold.value === undefined ? t('深水范围', 'Deep water extent')
    : t(`深水范围 ≥ ${threshold.value} m`, `Water at least ${threshold.value} m deep`), enabled: !!props.frame && visible.raster },
  { id: 'gauge', label: t('测点', 'Measuring points'), enabled: !!props.markers?.length || !!props.elevation },
] as const)
const displayedLayers = computed(() => perspective.value === 'facility'
  ? layerChoices.value.filter(layer => ['aerial', 'terrain', 'surroundings'].includes(layer.id)) : layerChoices.value)
const lifetime = new AbortController()
let engine: BuiltinCesiumAdapter | undefined
let overview: SceneCameraView | undefined
let pendingMarker: IotMarker | undefined
let drawRevision = 0
let flightRevision = 0
let fitInitialRegion = true
const emptySpatialTargets: readonly SpatialTarget[] = []

watch([() => props.spatialTargets, () => props.spatialSelection, perspective, status], ([targets, selection, view, state]) => {
  if (!engine || state !== 'ready') return
  engine.setSpatialTargets(targets ?? emptySpatialTargets, selection, view === 'local', key => emit('selectSpatial', key))
  if (fitInitialRegion && overview && view === 'local' && targets?.length) {
    fitInitialRegion = false
    void engine.restoreView(engine.spatialOverview(overview, targets))
  }
})

async function drawFrame() {
  const instance = engine
  const frame = props.frame
  if (!instance || !frame || !props.resultId) return
  const revision = ++drawRevision
  const isCurrent = () => !lifetime.signal.aborted && revision === drawRevision && instance === engine && props.frame === frame
  try {
    await instance.setResultFrame({ resultId: props.resultId, gridVersion: props.scene.gridVersion,
      simulationTime: frame.simulationTime, conditionRules: [] })
  } catch (error) {
    if (isCurrent()) throw error
    return
  }
  if (isCurrent()) emit('frameReady', frame)
}

async function updateMarker() {
  const markers = [...(props.markers ?? [])]
  if (props.elevation && props.pointId && !markers.some(item => item.pointId === props.pointId)) {
    const [e, n] = props.elevation.localXY
    markers.push({ markerId: props.pointId, pointId: props.pointId, bimElementId: props.scene.objectId,
      coord: { e, n, u: props.elevation.sillM }, label: props.entranceName || props.pointId,
      color: props.highlight ? '#fff59d' : '#b3e5fc' })
  }
  await engine?.replacePointMarkers(markers, props.scene.scopeObjectIds, props.selectedPointId)
}

async function focusPoint(marker: IotMarker) {
  if (!engine || status.value !== 'ready') { pendingMarker = marker; return }
  fitInitialRegion = false
  if (perspective.value !== 'local') await changePerspective('local')
  visible.gauge = true
  await engine.focusPoint(marker, window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : .45)
}
defineExpose({ focusPoint })


function applyVisibility() {
  if (!engine || status.value !== 'ready') return
  engine.setGeographicLayer('aerial', visible.aerial)
  engine.setGeographicLayer('terrain', visible.terrain)
  engine.setGeographicLayer('surroundings', visible.surroundings)
  const showFlood = perspective.value !== 'facility'
  engine.setRasterVisible(showFlood && visible.raster)
  engine.setDepthHighlightVisible(showFlood && visible.depthHighlight)
  engine.setGaugeVisible(showFlood && visible.gauge)
  engine.setModelVisible(showFlood)
}

async function open(previousView?: SceneCameraView) {
  facilityRequest?.abort()
  facilityState.value = undefined
  perspective.value = 'local'
  fitInitialRegion = !previousView
  status.value = 'loading'
  await nextTick()
  const container = host.value
  if (!container || lifetime.signal.aborted) return
  const spatial = sceneGeography(project.setup)
  const session = api.sessionContext()
  // 模块加载期间先读本工程的测区文件。读取失败仍由地理图层按原来的降级策略处理。
  const surveyFile = spatial?.globe
    ? Promise.allSettled([api.readFile(spatial.globe, lifetime.signal, undefined, 'scene-file')]).then(([file]) => file) : undefined
  try {
    const [{ BuiltinCesiumAdapter: Adapter }, { sceneOverview }] = await Promise.all([
      import('../../adapters/BuiltinCesiumAdapter'), import('../../adapters/CesiumGeography'),
    ])
    if (lifetime.signal.aborted) return
    await engine?.dispose()
    if (lifetime.signal.aborted) return
    const scene = props.scene
    const origin = project.activeProject?.spatial
    const [e, n] = props.elevation?.localXY ?? [0, 0]
    if (session !== api.sessionContext() || spatial !== sceneGeography(project.setup)) return unavailable()
    overview = sceneOverview(scene.view as SceneCameraView, spatial)
    if (!origin) throw new Error('缺少工程坐标原点')
    engine = new Adapter({ longitude: origin.originLon, latitude: origin.originLat, height: 0, crs: scene.view.crs },
      async () => {
        const frame = props.frame
        if (!frame) throw new Error('当前视点没有已接收的栅格帧')
        return { ...frame.raster, depthHighlightM: frame.thresholdM }
      })
    await engine.openScene({ container, sceneId: scene.sceneId, sceneVersion: scene.version,
      modelAssetUrl: api.assetUrl(scene.model), modelSessionContext: api.sessionContext(),
      geography: { api, projectId: project.currentProjectId, spatial, surveyFile, entrance: { e, n, u: props.elevation?.groundM ?? 0 }, rasterOpacity: .72,
        onState: next => { geography.value = next } },
      allowedObjectIds: scene.scopeObjectIds })
    if (lifetime.signal.aborted) return
    const fitted = !previousView && !!props.spatialTargets?.length
    if (fitted) fitInitialRegion = false
    await engine.restoreView(previousView ?? (fitted ? engine.spatialOverview(overview, props.spatialTargets ?? emptySpatialTargets) : overview))
    engine.onPickElement(picked => {
      if (props.markers?.some(item => item.pointId === picked.objectId)) emit('selectPoint', picked.objectId)
      else if (picked.objectId === scene.objectId || picked.objectId === props.pointId) emit('selectEntrance')
    })
    await updateMarker()
    if (!lifetime.signal.aborted) {
      status.value = 'ready'
      applyVisibility()
      if (pendingMarker) { const marker = pendingMarker; pendingMarker = undefined; await focusPoint(marker) }
      await drawFrame()
    }
  } catch { await unavailable() }
}

async function retry() { await open(await engine?.getView()) }

async function unavailable() {
  if (lifetime.signal.aborted) return
  flightRevision++
  flight.value = undefined
  status.value = 'unavailable'
  await engine?.dispose()
  engine = undefined
}

async function changePerspective(next: Perspective) {
  const instance = engine
  if (!instance || !overview || status.value !== 'ready') return
  fitInitialRegion = false
  if (next !== 'local') emit('earthOverview')
  facilityRequest?.abort()
  const retryModel = facilityState.value === 'failed'
  facilityState.value = undefined
  instance.leaveFacility(retryModel)
  const revision = ++flightRevision
  const duration = window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 2.4
  perspective.value = next
  applyVisibility()
  flight.value = duration ? next : undefined
  try {
    if (next === 'facility' && props.facility) {
      const request = new AbortController()
      facilityRequest = request
      facilityState.value = 'loading'
      await instance.locateFacility(props.facility, api, request.signal, duration)
      if (!request.signal.aborted && revision === flightRevision) facilityState.value = 'ready'
    } else if (next === 'earth') await instance.viewEarth(duration)
    else await instance.restoreView(instance.spatialOverview(overview, props.spatialTargets ?? emptySpatialTargets), duration)
  } catch (error) {
    if (revision !== flightRevision || lifetime.signal.aborted) return
    if (next === 'facility') {
      facilityState.value = error instanceof FacilityDatumMismatch ? 'datum-mismatch'
        : error instanceof PlatformError && error.status === 403 ? 'denied' : 'failed'
      instance.leaveFacility(true)
    } else await unavailable()
  } finally {
    if (revision === flightRevision && !lifetime.signal.aborted) flight.value = undefined
  }
}

watch([() => props.facilityFrame, () => props.facilityMarkers, () => props.selectedFacilityZone, facilityState, perspective], ([water, markers, selectedZone, state, view]) => {
  wetZones.value = engine?.setFacilityWater(props.facility, view === 'facility' && state === 'ready' ? water : undefined,
    markers, selectedZone, zoneId => emit('selectFacilityZone', zoneId)) ?? 0
})
watch(flight, next => emit('cameraMotion', !!next))
watch(perspective, next => emit('facilityView', next === 'facility'))
watch(() => props.playing, active => {
  // 此信号只属于区域回放，从地图页眉启动时要返回区域视点。
  if (active && perspective.value !== 'local') void changePerspective('local')
})
watch(() => props.frame, () => { if (status.value === 'ready') void drawFrame().catch(unavailable) })
watch([locale, () => props.highlight, () => props.markers, () => props.selectedPointId, () => props.entranceName], () => {
  if (status.value === 'ready') void updateMarker().catch(unavailable)
})
watch(visible, applyVisibility)
onMounted(() => { void open() })
onBeforeUnmount(() => {
  lifetime.abort()
  facilityRequest?.abort()
  emit('facilityView', false)
  void engine?.dispose()
  engine = undefined
})
</script>

<template>
  <div class="water-viewport" data-testid="p17-water-viewport" :data-state="status"
    :data-spatial-objects="status === 'ready' && perspective === 'local' ? spatialTargets?.map(target => target.id).join(',') : undefined"
    :data-geography="geography.status" :data-buildings="geography.buildings" :data-perspective="perspective" :data-flight="flight" :data-facility-state="facilityState" :data-wet-zones="wetZones">
    <div v-if="status !== 'unavailable'" ref="host" class="cesium-host"
      @pointerdown="fitInitialRegion = false" @wheel="fitInitialRegion = false"></div>
    <SceneGeographyControls :geography="geography" :ready="status === 'ready'" :perspective="perspective" :flight="flight"
      @local="changePerspective('local')" @earth="changePerspective('earth')" @retry="retry">
      <template v-if="facility" #facility>
        <ElButton size="small" :aria-pressed="perspective === 'facility'" @click="changePerspective('facility')">{{ t(facility.buttonZh, facility.buttonEn) }}</ElButton>
      </template>
    </SceneGeographyControls>
    <div v-if="facility && perspective === 'facility'" class="facility-info" role="status">
      <strong>{{ t(facility.nameZh, facility.nameEn) }}</strong>
      <span v-if="facilityState === 'ready'">{{ t(facility.sourceZh, facility.sourceEn) }}</span>
      <span v-else-if="facilityState === 'denied'">{{ t('当前会话无权读取设施模型。', 'This session cannot read the facility model.') }}</span>
      <span v-else-if="facilityState === 'datum-mismatch'">{{ t('设施与地形的高程基准不一致。', 'Facility and terrain elevation datums differ.') }}</span>
      <template v-else-if="facilityState === 'failed'">
        <span>{{ t('设施模型暂不可用。', 'The facility model is unavailable.') }}</span>
        <ElButton size="small" @click="changePerspective('facility')">{{ t('重试', 'Retry') }}</ElButton>
      </template>
      <span v-else>{{ t('正在加载设施模型…', 'Loading facility model…') }}</span>
    </div>
    <FloatingGlassWing v-if="status === 'ready' || $slots.points && perspective !== 'facility'" v-model:collapsed="panelCollapsed"
      class="context-layers" :class="{ 'with-point-directory': $slots.points }"
      :title="$slots.points && perspective !== 'facility' ? t('测点列表', 'Measurement points') : t('场景图层', 'Scene layers')"
      :data-testid="$slots.points && perspective !== 'facility' ? 'p17-point-list' : undefined">
      <div v-if="$slots.points && perspective !== 'facility'" class="panel-switch" role="group" :aria-label="t('测点与图层', 'Points and layers')">
        <ElButton size="small" :type="!layersActive ? 'primary' : 'default'" :aria-pressed="!layersActive" @click="layersActive = false">
          {{ t('测点', 'Points') }}
        </ElButton>
        <ElButton size="small" :type="layersActive ? 'primary' : 'default'" :aria-pressed="layersActive" data-testid="p17-layer-panel"
          @click="layersActive = true">{{ t('图层', 'Layers') }}</ElButton>
      </div>
      <div v-if="$slots.points && perspective !== 'facility'" v-show="!layersActive"><slot name="points" /></div>
      <div v-show="!$slots.points || layersActive || perspective === 'facility'">
        <div class="layer-options">
          <ElCheckbox v-for="layer in displayedLayers" :key="layer.id" v-model="visible[layer.id]"
            :disabled="status !== 'ready' || !layer.enabled" :data-testid="`p17-layer-${layer.id}`">{{ layer.label }}</ElCheckbox>
        </div>
        <p v-if="perspective === 'facility' && facility" class="layer-datum">{{ t('测绘高程基准', 'Survey vertical datum') }} · {{ facility.anchor.verticalDatum }}</p>
        <p v-else-if="elevation" class="layer-datum">{{ t('工程高程基准', 'Engineering datum') }} · {{ elevation.verticalDatum }}</p>
      </div>
    </FloatingGlassWing>
    <div v-if="status === 'loading'" class="water-status">{{ t('正在加载模型和栅格…', 'Loading model and raster…') }}</div>
    <div v-if="status === 'unavailable'">
      <p class="water-status">{{ frame ? t('三维视图暂不可用，当前为俯视栅格。', 'The 3D view is unavailable. The raster is shown from above.') : t('三维视图暂不可用。', 'The 3D view is unavailable.') }}</p>
      <FloodGridPreview v-if="frame" :scene="scene" :frame="frame.simulationTime" :raster="frame.raster" :coordinates="elevation?.localXY" :highlight="highlight"
        :depth-highlight-m="visible.raster && visible.depthHighlight ? frame.thresholdM : undefined"
        @frame-ready="emit('frameReady', frame)" @frame-error="emit('frameError', frame)" />
    </div>
  </div>
</template>

<style scoped>
.water-viewport { position: relative; min-height: 300px; height: 100%; border-radius: 6px; overflow: hidden; background: #10202d; }
.cesium-host { position: absolute; inset: 0; }
.water-status { position: relative; color: #e3f2f8; margin: 0; padding: 7px; }
.context-layers { width: min(225px, 34%); }
.context-layers.with-point-directory { width: min(248px, 34%); max-height: calc(100% - 80px); }
.context-layers.collapsed { width: fit-content; }
.panel-switch { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 5px; margin-bottom: 6px; }
.panel-switch .el-button { margin: 0; }
.layer-options { display: grid; }
.layer-options .el-checkbox { margin-inline-end: 0; height: auto; min-height: 26px; }
.layer-options :deep(.el-checkbox__label) { white-space: normal; overflow-wrap: anywhere; line-height: 1.4; }
.layer-datum { margin: 4px 0 0; color: var(--muted); font-size: var(--type-meta); }
.facility-info { position:absolute; z-index:2; inset-inline-start:10px; inset-block-end:59px;
  display:grid; gap:3px; padding:7px 10px; border:1px solid var(--line); border-radius:6px;
  background:var(--panel); color:var(--text); font-size:12px; }
@media (max-width:1000px) { .facility-info { inset-block-end:122px; } }
@media (max-width:720px) { .context-layers.with-point-directory:not(.collapsed) { width: min(232px, 65%); } }
</style>
