<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Check, ChevronDown, Pause, Play } from 'lucide-vue-next'
import PointDirectory from '../iot/PointDirectory.vue'
import { modelPosition, usePointCatalog, type ModelPart } from '../iot/pointCatalog'
import type { IotMarker } from '../../adapters/SceneEngineAdapter'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { platformRasterSource } from '../../adapters/platformRasterSource'
import type { ListedObject } from '../projects/projectCatalog'
import { useWorkbench } from '../../workbench/context'
import { frameObservation, type FrameSource } from '../iot/frameObservation'
import { useAnalysisWorkflow, type Manifest, type Observation, type Sample, type Scene } from '../tasks/analysisWorkflow'
import SpatialObjectDetails from './SpatialObjectDetails.vue'
import { geographicAssets } from './geographicScene'
import { useSpatialResults } from './useSpatialResults'
import Flood3dViewport from './Flood3dViewport.vue'
import OfficialFbxViewport from './OfficialFbxViewport.vue'
import { evaluateColorRules } from './modelNormalization'
import { projectSceneProfile, registrationLayers } from './sceneProfiles'
import { useFacilityReplay, type FacilityMarker } from './useFacilityReplay'
import SceneLayerProvenance from './SceneLayerProvenance.vue'
import { findSceneVersion, hasReadyResult, levelAt, metre, readElevation, readFloodScene, type Elevation } from './floodScene'
import { buildFloodReplay, type FloodReplayFrame } from './floodReplay'

// 空间图层模式单独加载，洪涝工程先读取配置与成果，无需等待三维引擎下载。
const GeographicProjectView = defineAsyncComponent(() => import('./GeographicProjectView.vue'))
const SpatialLayersCockpit = defineAsyncComponent(() => import('./SpatialLayersCockpit.vue'))
const { api, auth, t, signal, project, sessionKey, busy, error, perform, explain, manifest } = useAnalysisWorkflow()
const { monitoring } = useWorkbench()
const { alerts } = monitoring
const alertPoint = ref('')
const flashing = ref(true)
const alarmPointIds = computed(() => new Set(alerts.value.map(item => String(item.pointId))))
watch(() => alerts.value.length > 0, (visiblyActive, _, cleanup) => {
  if (!visiblyActive || window.matchMedia('(prefers-reduced-motion: reduce)').matches) { flashing.value = true; return }
  const timer = setInterval(() => { flashing.value = !flashing.value }, 520)
  cleanup(() => clearInterval(timer))
}, { immediate: true })
const { enabled: spatialEnabled, targets: spatialTargets, targetState: spatialTargetState, selectedTarget: spatialSelection,
  select: selectSpatialTarget, result: spatialResult, resultState: spatialResultState, timeZone: spatialTimeZone,
  retryResult: retrySpatialResult, retryTargets: retrySpatialTargets } = useSpatialResults()
const sceneProfile = computed(() => projectSceneProfile(project))
const fallbackModelLayers = computed(() => registrationLayers(sceneProfile.value.registration))
const facilityView = ref(false)
const flood = computed(() => project.setup?.flood)
const isFlood = computed(() => sceneProfile.value.studioMode === 'cesium-flood-gate')
const isSpatialLayers = computed(() =>
  sceneProfile.value.studioMode === 'cesium-layer-studio' || project.setupState?.generation === 0)
const entranceId = computed(() => flood.value?.scene.objectId ?? '')
const entranceText = computed(() => twinLabel.value || entranceId.value)
const compositeViewport = ref<InstanceType<typeof OfficialFbxViewport>>()
const floodViewport = ref<InstanceType<typeof Flood3dViewport>>()
const parts = ref<ModelPart[]>([])
const selectedPoint = ref('')
const { points, directory: ledgerDirectory, registeredIds, controls: directoryControls, bindings, pointLocations,
  loading: pointLoading, reload: reloadPoints, problems: pointProblems } = usePointCatalog()
const layersActive = ref(false)
const pointPanelCollapsed = ref(window.matchMedia('(max-width: 560px)').matches)
const detailCollapsed = ref(window.matchMedia('(max-width: 720px)').matches)
const metricIndex = ref(0)
const metricTime = ref('')
const metricPlaying = ref(false)
const metricBusy = ref(false)
const metricError = ref('')
let pendingMetric: AbortController | undefined
const metricBindings = computed(() => sceneProfile.value.resultBindings ?? (sceneProfile.value.resultBinding ? [sceneProfile.value.resultBinding] : []))
const metricBinding = computed(() => metricBindings.value[metricIndex.value])
const colorRules = computed(() => metricBinding.value?.colorRules ?? sceneProfile.value.colorRules)
const activeObjects = computed(() => metricBinding.value?.objects ?? [])
const activeObjectIds = computed(() => activeObjects.value.map(item => String(item.id)))
const resultObjectIds = computed(() => metricBindings.value.flatMap(item => item.objects.map(object => object.id)))
const activeColors = computed(() => Object.fromEntries(activeObjectIds.value.map(id => [
  id,
  evaluateColorRules(samples.value[id]?.displayValue, colorRules.value)?.color,
])))
const selectedRule = computed(() => evaluateColorRules(selectedMetric.value?.displayValue, colorRules.value))
// Keep already placed markers in the scene when the directory changes page.
const spatialPoints = computed(() => {
  const known = new Map(points.value.map(point => [point.objectId, point.name]))
  const locationsByPoint = new Map(pointLocations.value.map(location => [location.pointId, location]))
  for (const id of locationsByPoint.keys()) if (!known.has(id)) known.set(id, id)
  const byPoint = new Map<string, typeof bindings.value>()
  for (const binding of bindings.value) {
    if (!known.has(binding.pointId)) known.set(binding.pointId, binding.pointId)
    const locations = byPoint.get(binding.pointId)
    if (locations) locations.push(binding)
    else byPoint.set(binding.pointId, [binding])
  }
  const ids = registeredIds.value
  for (const [id, record] of Object.entries(project.setup?.iot?.points ?? {})) {
    if (record.anchor && ids?.has(id) && !known.has(id)) known.set(id, id)
  }
  return Array.from(known, ([id, name]) => {
    const configured = project.setup?.iot?.points[id]
    const locations = byPoint.get(id) ?? []
    const saved = locations.find(row => row.markerCoord.placement) ?? locations[0]
    const location = locationsByPoint.get(id)
    const coord = location?.coordinate ?? saved?.markerCoord ?? configured?.anchor
    const component = location ? location.bimElementId : saved?.bimElementId
    const element = component && component !== configured?.componentId ? component : configured?.objectId || component || id
    const source = coord?.placement
    const asset = source?.method === 'gis-surface' ? source.modelReference : source?.asset
    const part = parts.value.find(item => item.key === element && (!coord?.placement
      || item.assetId === asset?.assetId && item.version === asset.version))
    return { id, name, coord, element, part, position: coord && part ? modelPosition(coord, part) : undefined }
  })
})
const directory = computed(() => {
  const groups = ledgerDirectory.value
  const pointsById = new Map(spatialPoints.value.map(point => [point.id, point]))
  const resultsById = new Map(activeObjects.value.map(object => [object.id, object]))
  function presentation(id: string) {
    const sample = samples.value[id]
    return { testId: resultsById.get(id)?.testIdPrefix ? resultsById.get(id)?.testIdPrefix + id : undefined,
      color: activeColors.value[id], reading: sample?.displayValue == null ? undefined
        : sample.displayValue.toFixed(metricBinding.value?.decimals ?? 2) + ' ' + sample.displayUnit }
  }
  const items = groups.map(entry => {
    const point = pointsById.get(entry.id)
    const located = entry.locatable || !!point?.coord || !!point?.part || markers.value.some(marker => marker.pointId === entry.id)
    return { ...entry, category: entry.category, locatable: located,
      badge: located ? undefined : t('未布点', 'Unplaced'),
      ...presentation(entry.id) }
  })
  return [...items, ...activeObjects.value.filter(object => !pointsById.has(object.id) && !(registeredIds.value?.has(object.id) ?? project.setup?.iot?.points[object.id]) && directoryControls.value.filters.page === 1).map(object => ({
    id: object.id, name: t(object.zh, object.en), category: t('成果对象', 'Result objects'), locatable: true,
    ...presentation(object.id),
  }))]
})
const activePoint = computed(() => spatialPoints.value.find(item => item.id === selectedPoint.value))
const selectedObject = computed(() => activePoint.value?.element || selected.value)
const markers = computed<IotMarker[]>(() => spatialPoints.value.flatMap(point => {
  const scene = flood.value?.scene
  if (!scene || !point.coord) return []
  let coord = point.coord
  if (coord.crs !== scene.view.crs) {
    const source = coord.placement
    if (source?.method !== 'model-surface' || source.asset.assetId !== scene.model.assetId
      || source.asset.version !== scene.model.version) return []
    const layer = sceneProfile.value.modelLayers.find(item => item.id === source.layerId && item.assetId === scene.model.assetId
      && (item.version ?? '1') === scene.model.version)
    // The built-in flood renderer places the registered glTF at the ENU origin (X east, Y up, -Z north).
    if (!layer || layer.transformOverride || coord.crs !== scene.model.assetId + ':v' + scene.model.version + '/XYZ') return []
    coord = { e: coord.e, n: -coord.u, u: coord.n, crs: scene.view.crs }
  }
  return [{ markerId: point.id, pointId: point.id, bimElementId: point.element, coord,
    label: (point.id === selectedPoint.value ? '◎ ' : '') + point.id + ' · ' + point.name,
    color: alarmPointIds.value.has(String(point.id)) ? (flashing.value ? '#ff6375' : '#ffe0db')
      : point.id === selectedPoint.value ? '#fff59d' : '#cdeaff' }]
}))
const markerLocationStatus = computed(() => {
  const point = activePoint.value
  if (!point) return ''
  if (point.coord?.placement?.method === 'gis-surface') return t('地图布点', 'Map placement')
  if (isFlood.value ? markers.value.some(marker => marker.pointId === point.id) : point.part) return t('已定位', 'Located')
  return t('未布点', 'Unplaced')
})
const pendingPointFocus = ref('')
function selectPoint(id: string) {
  selectSpatialTarget('')
  pendingPointFocus.value = ''
  selectedPoint.value = id
  const point = activePoint.value
  if (!point) return
  selected.value = point.element
  if (point.coord?.placement?.method === 'gis-surface') { setView('map'); return }
  if (activeView.value !== 'model') setView('model')
  pendingPointFocus.value = id
}
function selectDirectoryItem(id: string) {
  if (spatialPoints.value.some(point => point.id === id)) void selectPoint(id)
  else {
    selectCompositeObject(id)
    if (activeView.value !== 'model') setView('model')
  }
}
function selectCompositeObject(id: string) {
  const point = spatialPoints.value.find(item => item.id === id)
  if (point) { void selectPoint(point.id); return }
  selectSpatialTarget('')
  selectedPoint.value = ''
  selected.value = String(id)
  pendingPointFocus.value = ''
  if (activeView.value === 'model' && compositeViewport.value) compositeViewport.value.focusObject(id)
  else pendingPointFocus.value = id
}
function pickPart(id: string) {
  const matches = spatialPoints.value.filter(item => item.element === id)
  if (matches.length === 1 && !activeObjectIds.value.includes(id)) void selectPoint(matches[0].id)
  else selectCompositeObject(id)
}
function selectEntrance() {
  selectSpatialTarget('')
  selectedPoint.value = ''
  selected.value = entranceId.value
}

const route = useRoute()
const router = useRouter()
type View = 'model' | 'map' | 'terrain'
const activeView = computed<View>(() => {
  const view = route.query.view
  if (view === 'map' || view === 'terrain') return view
  return 'model'
})
const viewOptions = computed(() => [
  { id: 'model' as const, label: t('三维场景', '3D scene'), testId: 'p17-model-mode' },
  { id: 'map' as const, label: t('正射影像', 'Orthophoto'), testId: 'p17-ortho-mode' },
  { id: 'terrain' as const, label: t('地形', 'Terrain'), testId: 'p17-terrain-mode' },
])
const showViewMenu = computed(() => !!geographicAssets(project.setup) || activeView.value !== 'model')
const viewLabel = computed(() => viewOptions.value.find(row => row.id === activeView.value)?.label)
const geographicMode = computed(() => activeView.value === 'map' || activeView.value === 'terrain' ? activeView.value : undefined)
const modelOpened = ref(false)
function setView(view: View) {
  void router.replace({ query: { ...route.query, view } })
}
function selectSpatial(key: string) {
  selectSpatialTarget(key)
  if (key) detailCollapsed.value = false
}
const selected = ref(isFlood.value ? entranceId.value : '')
const samples = ref<Record<string, Sample>>({})
const result = ref<Manifest>()
const scene = ref<Scene>()
const viewportScene = computed(() => scene.value ?? flood.value?.scene)
const elevation = ref<Elevation>()
const twinLabel = ref('')
const replayFrames = shallowRef<FloodReplayFrame[]>([])
const replayIssues = ref<{ result?: 'uncollected' | 'missing-source'; sceneUnpublished?: boolean }>()
const canCollectReplay = computed(() => auth.session?.role === 'operator')
const canPublishReplay = computed(() => auth.session?.role === 'project_admin')
const replayPolicy = computed(() => flood.value?.replay)
const frameIndex = ref(replayPolicy.value?.initialIndex ?? 0)
const playing = ref(false)
const cameraMoving = ref(false)
const microActive = computed(() => facilityView.value && activeView.value === 'model')
const facility = computed(() => sceneProfile.value.surveyedFacility)
const facilityReplayConfigured = computed(() => !!facility.value?.replay)
const facilityLinks = shallowRef<components['schemas']['FacilityZoneBindingState']['links']>([])
const facilityMapping = shallowRef<components['schemas']['FacilityZoneMappingState']>()
const selectedFacilityZoneId = ref('')
watch([microActive, () => api.sessionContext(), () => facility.value?.id, () => facility.value?.replay?.assetId,
  () => facility.value?.replay?.version, () => facility.value?.model.assetId, () => facility.value?.model.version],
async ([active], _, cleanup) => {
  facilityLinks.value = []
  facilityMapping.value = undefined
  const site = facility.value
  if (!active || !site?.replay) return
  const request = new AbortController()
  cleanup(() => request.abort())
  try {
    const response = await api.json<components['schemas']['FacilityZoneBindingState']>('/iot/facility-zone-bindings', { signal: request.signal })
    if (!request.signal.aborted && response.facilityId === site.id && response.source.assetId === site.replay.assetId
        && response.source.version === site.replay.version && response.model.assetId === site.model.assetId
        && response.model.version === site.model.version) facilityLinks.value = response.links
  } catch {
    // The simulation can still be played by roles that can read the asset.
  }
  try {
    const mapping = await api.json<components['schemas']['FacilityZoneMappingState']>('/scenes/facility-zone-mappings', { signal: request.signal })
    if (!request.signal.aborted && mapping.facilityId === site.id && mapping.source.assetId === site.replay.assetId
        && mapping.source.version === site.replay.version) facilityMapping.value = mapping
  } catch {
    // Fallback to bindings metadata when mapping endpoint is unavailable
  }
}, { immediate: true })
const { dataset: microData, status: microStatus, index: microIndex, playing: microPlaying, frame: microFrame,
  volume: microVolume, load: loadMicro, select: selectMicro, toggle: toggleMicro } =
  useFacilityReplay(api, () => project.currentProjectId, () => facility.value, microActive, cameraMoving)
const activePlaying = computed(() => microActive.value ? microPlaying.value : playing.value)
const microZones = computed(() => (microData.value?.zones ?? []).map(zone => {
  const configured = facilityLinks.value.find(link => link.zoneId === zone.id)
  const mapped = facilityMapping.value?.mappings.find(m => m.sourceZoneId === zone.id)
  const frameZone = microFrame.value?.zones.find(row => row.zoneId === zone.id)
  return {
    ...zone,
    configured: !!configured,
    link: configured?.channel,
    zoneObjectId: mapped?.zoneObjectId ?? configured?.zoneObjectId,
    zoneName: mapped?.zoneName ?? configured?.zoneName,
    boundarySource: mapped?.boundarySource ?? configured?.boundarySource,
    value: frameZone?.depthM,
    volumeM3: frameZone?.volumeM3,
    wetAreaM2: frameZone?.wetAreaM2,
  }
}))
watch(microZones, zones => {
  if (!zones.length) { selectedFacilityZoneId.value = ''; return }
  if (!zones.some(z => z.id === selectedFacilityZoneId.value)) {
    selectedFacilityZoneId.value = zones[0].id
  }
}, { immediate: true })
const activeFacilityZone = computed(() => microZones.value.find(z => z.id === selectedFacilityZoneId.value) ?? microZones.value[0])
function sourceFor(id?: string): FrameSource | undefined {
  if (!id) return
  const matches = bindings.value.filter(b => String(b.pointId) === String(id) && b.status === 'active')
  if (matches.length === 1) return { deviceId: matches[0].deviceId, channel: matches[0].channelCode }
  const setup = project.setup?.iot
  const point = setup?.points[id]
  if (point) return { deviceId: point.deviceId, channel: point.channel || setup?.channel }
}

function useFrameReading(target: () => { id?: string; time?: string; source?: FrameSource; extrapolated?: boolean }, fixed = false) {
  const text = ref('')
  watch([sessionKey, target], async ([, { id, time, source, extrapolated }], _, clean) => {
    text.value = '—'
    if (!id || !time) return
    const request = new AbortController()
    clean(() => request.abort())
    text.value = t('读取中', 'Loading')
    try {
      const rows = await api.json<Observation[]>('/observations', {
        query: { pointId: id, from: time, to: time, ...source, includeExcluded: true }, signal: request.signal,
      })
      if (request.signal.aborted) return
      const sample = frameObservation(rows, time, source)
      text.value = sample === 'ambiguous' ? t('多个来源，请核对通道绑定', 'Multiple sources. Check channel binding.')
        : !sample && extrapolated ? t('超出原始帧范围，暂无实测', 'Outside source frames. No observation.')
        : !sample ? t('当前时段无记录', 'No observation for this time')
        : sample.manuallyExcluded ? t('已剔除', 'Excluded')
        : sample.quality === 'missing' || sample.value == null ? t('缺测', 'Missing')
        : fixed ? metre(sample.value) : sample.value + ' ' + sample.unit
    } catch (failure) {
      if (request.signal.aborted) return
      text.value = failure instanceof PlatformError && failure.status === 403
        ? t('请切换至本工程只读巡检员岗位', 'Switch to the project viewer role')
        : t('暂无法读取', 'Unavailable')
    }
  }, { immediate: true, flush: 'sync' })
  return text
}
const activeZoneMeasured = useFrameReading(() => {
  const link = activeFacilityZone.value?.link
  return { id: microActive.value ? link?.pointId : undefined, time: microFrame.value?.time,
    source: { deviceId: link?.deviceId, channel: link?.wireChannel } }
})
function zoneBoundaryText(source?: string) {
  switch (source) {
    case 'simulation': return t('模拟划分', 'Simulation boundary')
    case 'survey': return t('测绘边界', 'Surveyed boundary')
    case 'model_feature': return t('模型要素', 'Model feature')
    case 'manual': return t('人工绘制', 'Manual boundary')
    default: return ''
  }
}
const facilityMarkers = computed<FacilityMarker[]>(() => microZones.value.flatMap(zone => {
  if (!zone.link || zone.value === undefined || !zone.ring?.length) return []
  // A simulation label represents the zone, so its position is derived from the zone footprint.
  const center = zone.ring.reduce(([e, n], [x, y]) => [e + x, n + y], [0, 0])
  const tag = zone.zoneObjectId || zone.id
  return [{ pointId: zone.link.pointId, zoneId: zone.id, zoneObjectId: zone.zoneObjectId, label: tag + ' · ' + metre(zone.value),
    position: [center[0] / zone.ring.length, center[1] / zone.ring.length, zone.value + 0.06] }]
}))
const readyFrame = shallowRef<FloodReplayFrame>()
const failedFrame = shallowRef<FloodReplayFrame>()
const viewAngle = ref(-12)
const showGisBasemap = ref(true)
const showGisFootprints = ref(true)
const frame = computed<FloodReplayFrame | undefined>(() => replayFrames.value[frameIndex.value])
const shownFrame = computed(() => frame.value === readyFrame.value ? readyFrame.value : undefined)
const frameFailed = computed(() => !!frame.value && frame.value === failedFrame.value)
const observedDepth = useFrameReading(() => ({ id: flood.value?.pointId, time: shownFrame.value?.simulationTime,
  source: sourceFor(flood.value?.pointId), extrapolated: shownFrame.value?.extrapolated }), true)
const level = computed(() => levelAt(shownFrame.value, elevation.value))
const above = computed(() => level.value == null || !elevation.value ? undefined : Math.max(0, level.value - elevation.value.sillM))
const selectedMetric = computed(() => samples.value[selectedObject.value])
const pointReading = useFrameReading(() => ({ id: selectedPoint.value, source: sourceFor(selectedPoint.value),
  extrapolated: shownFrame.value?.extrapolated,
  time: isFlood.value ? shownFrame.value?.simulationTime : metricTime.value || project.setup?.iot?.sampledAt }))

const projectTime = computed(() => {
  const timeZone = (isFlood.value ? replayPolicy.value?.timeZone : metricBinding.value?.timeZone) ?? 'UTC'
  const dates = new Intl.DateTimeFormat('en-CA', { timeZone, dateStyle: 'short' })
  const frames = microActive.value ? microData.value?.frames.map(f => f.time) : isFlood.value ? replayFrames.value.map(f => f.simulationTime) : metricFrames.value
  const multipleDays = new Set((frames ?? []).map(time => dates.format(Date.parse(time)))).size > 1
  return new Intl.DateTimeFormat(t('zh-CN','en-GB'), {
    timeZone, ...(multipleDays ? { month: '2-digit', day: '2-digit' } as const : {}),
    hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
  })
})
const timeLabel = (time: string) => projectTime.value.format(Date.parse(time))

function selectFrame(index: number) {
  playing.value = false
  frameIndex.value = index
}

function togglePlayback() {
  if (microActive.value) { toggleMicro(); return }
  if (playing.value) {
    playing.value = false
    return
  }
  const policy = replayPolicy.value
  const openingModel = activeView.value !== 'model'
  if (!policy || (!openingModel && !replayFrames.value.length)) return
  if (openingModel) setView('model')
  if (frameIndex.value === replayFrames.value.length - 1) frameIndex.value = policy.initialIndex
  if (!error.value && !frameFailed.value) playing.value = true
}

function showFrame(ready: FloodReplayFrame) {
  if (ready !== frame.value) return
  readyFrame.value = ready
  failedFrame.value = undefined
}

function stopOnFailedFrame(failed: FloodReplayFrame) {
  if (failed !== frame.value) return
  failedFrame.value = failed
  readyFrame.value = undefined
  playing.value = false
}

watch([playing, shownFrame, activeView, cameraMoving, facilityView], ([active, visible, view, moving, facility], _old, clean) => {
  if (!active || !visible || facility || view !== 'model' || moving) return
  if (frameIndex.value === replayFrames.value.length - 1) {
    playing.value = false
    return
  }
  const timer = window.setTimeout(() => { frameIndex.value += 1 }, 1500)
  clean(() => window.clearTimeout(timer))
})

function resetFloodReplay() {
  playing.value = false
  replayIssues.value = undefined
  scene.value = undefined
  result.value = undefined
  replayFrames.value = []
  elevation.value = undefined
  twinLabel.value = ''
}

async function loadResults() {
  const profile = sceneProfile.value
  if (profile.studioMode === 'cesium-flood-gate') {
    resetFloodReplay()
    const config = flood.value
    if (!config?.replay) return
    const context = sessionKey.value
    const current = () => !signal.aborted && sessionKey.value === context && flood.value === config
    const timeRange = config.times
    const resultId = config.resultId
    const [registered, collected] = await Promise.all([
      findSceneVersion(api, config.scene.sceneId, config.scene.version, signal),
      hasReadyResult(api, resultId, signal),
    ])
    if (!current()) return
    const sceneUnpublished = registered?.state !== 'published'
    if (!collected || sceneUnpublished) {
      replayIssues.value = { result: collected ? undefined : 'uncollected', sceneUnpublished }
      return
    }
    const [configuration, heights, objects, published] = await Promise.all([
      readFloodScene(api, signal, config), readElevation(api, signal, config),
      api.json<ListedObject[]>('/objects', { signal }), manifest(resultId),
    ])
    if (!current()) return
    const publishedTimes = new Set(published.files.map(file => Date.parse(file.simulationTime)))
    if (timeRange.some(time => !publishedTimes.has(Date.parse(time)))) {
      replayIssues.value = { result: 'missing-source' }
      return
    }
    const read = platformRasterSource(api, configuration, heights.groundM, published)
    const sourceFrames = await Promise.all(timeRange.map(simulationTime => read({
      resultId, gridVersion: configuration.gridVersion, simulationTime, conditionRules: [],
    }, signal))).catch((failure: unknown) => {
      if (failure instanceof PlatformError && failure.status === 404) return undefined
      throw failure
    })
    if (!current()) return
    if (!sourceFrames) {
      replayIssues.value = { result: 'missing-source' }
      return
    }
    const timeline = buildFloodReplay(sourceFrames, timeRange, heights.localXY, config.replay)
    frameIndex.value = config.replay.initialIndex
    result.value = published
    scene.value = configuration
    elevation.value = heights
    twinLabel.value = objects.find(item => String(item.objectId) === entranceId.value)?.name ?? ''
    if (!selectedPoint.value) selected.value = entranceId.value
    replayFrames.value = timeline
    return
  }
  await readMetricFrame('', true)
}

const metricFrames = computed(() => (result.value?.files ?? []).map(file => file.simulationTime)
  .sort((a,b) => Date.parse(a) - Date.parse(b)))
async function readMetricFrame(time = '', reload = false) {
  pendingMetric?.abort()
  const request = new AbortController()
  pendingMetric = request
  const binding = metricBinding.value
  metricError.value = ''
  samples.value = {}
  metricTime.value = time
  if (reload) result.value = undefined
  if (!binding) { metricBusy.value = false; return }
  metricBusy.value = true
  try {
    if (reload || result.value?.resultId !== binding.resultId) {
      if (!await hasReadyResult(api, binding.resultId, request.signal)) return
      const next = await api.json<Manifest>('/results/{resultId}/manifest', { params:{resultId:binding.resultId}, signal:request.signal })
      if (request.signal.aborted) return
      result.value = next
    }
    const current = result.value
    const simulationTime = time || metricFrames.value[0]
    if (!current || !simulationTime) return
    const data = await Promise.all(binding.objects.map(obj => api.json<Sample>('/results/{resultId}/values', {
      params: { resultId: current.resultId }, query: { objectId:String(obj.id), simulationTime, gridVersion: current.gridVersion },
      signal: request.signal,
    })))
    if (!request.signal.aborted) {
      metricTime.value = simulationTime
      samples.value = Object.fromEntries(data.map(value => [String(value.objectId), value]))
    }
  } catch (failure) {
    if (!request.signal.aborted) { metricError.value = explain(failure); metricPlaying.value = false }
  } finally { if (!request.signal.aborted) metricBusy.value = false }
}
function chooseMetric(index: number) {
  metricPlaying.value = false
  metricIndex.value = index
  const first = metricBinding.value?.objects[0]
  if (!activeObjects.value.some(obj => obj.id === selectedObject.value)) {
    pendingPointFocus.value = ''
    selectedPoint.value = ''
    selected.value = first?.id ?? ''
  }
  void readMetricFrame('', true)
}
function chooseMetricTime(time: string) {
  metricPlaying.value = false
  void readMetricFrame(time)
}
function toggleMetric() {
  if (metricPlaying.value) { metricPlaying.value = false; return }
  if (metricTime.value === metricFrames.value.at(-1)) void readMetricFrame(metricFrames.value[0])
  metricPlaying.value = true
}
watch([metricPlaying, metricTime, metricBusy, activeView], ([play, time, loading, view], _, clean) => {
  if (!play || loading) return
  const next = metricFrames.value[metricFrames.value.indexOf(time) + 1]
  if (view !== 'model' || !next) { metricPlaying.value = false; return }
  const timer = window.setTimeout(() => { void readMetricFrame(next) }, 1500)
  clean(() => window.clearTimeout(timer))
})
onBeforeUnmount(() => pendingMetric?.abort())

function reloadResults() {
  metricPlaying.value = false
  playing.value = false
  return perform(loadResults)
}

watch([pendingPointFocus, compositeViewport, floodViewport, activeView], async ([id, model, water, view]) => {
  const point = activePoint.value
  if (!id || (point && point.id !== id) || view !== 'model') return
  if (isFlood.value) {
    const marker = markers.value.find(item => item.pointId === id)
    if (!water) return
    if (marker) await water.focusPoint(marker)
  } else {
    if (!model) return
    model.focusObject(point?.element ?? id, point?.position)
  }
  if (pendingPointFocus.value === id) pendingPointFocus.value = ''
}, { flush: 'post' })
watch(() => project.currentProjectId, () => {
  layersActive.value = false
  resetFloodReplay()
  samples.value = {}
})
watch(sessionKey, () => {
  if (isFlood.value || replayFrames.value.length || replayIssues.value) resetFloodReplay()
}, { flush: 'sync' })
watch(error, value => { if (value) playing.value = false })
let loadedProfile: typeof sceneProfile.value | undefined
let loadedSession: string | undefined
watch([activeView, () => project.setupLoading, sceneProfile, sessionKey, busy], ([view, loading, profile, session, pending]) => {
  if (view !== 'model') {
    playing.value = false
    return
  }
  if (loading || pending || !session || loadedProfile === profile && loadedSession === session) return
  loadedProfile = profile
  loadedSession = session
  modelOpened.value = true
  void perform(loadResults)
}, { immediate: true })

watch([() => route.query.pointId, () => alerts.value[0]?.pointId], ([requested, active]) => {
  alertPoint.value = typeof requested === 'string' ? requested : String(active ?? '')
}, { immediate: true })
watch([alertPoint, spatialPoints, isSpatialLayers], ([id, candidates, spatial]) => {
  if (!spatial && id && String(selectedPoint.value) !== String(id) && candidates.some(item => String(item.id) === String(id))) {
    selectPoint(id)
  }
}, { immediate: true })

</script>

<template>
  <section class="suite-page cockpit-page" data-testid="page-P17">
    <div v-if="auth.session && !auth.session.allowedRoles.includes('viewer') && auth.session.role !== 'viewer'"
      class="cockpit-alerts" role="status" data-testid="p17-needs-viewer">
      {{ t('回读场景与测点需要本工程只读巡检员岗位，请联系工程管理员授权。', 'Scene and observation readback requires the viewer role. Ask your project administrator for access.') }}
    </div>
    <div v-else-if="!project.setupLoading && project.setupState?.generation === 0" class="cockpit-alerts" role="status">
      {{ t('工程配置尚未发布，请由工程管理员先在项目管理中预检和发布。', 'No published setup. Ask a project administrator to validate and publish it in Projects.') }}
    </div>
    <div v-if="alerts.length" class="cockpit-alerts" data-testid="p17-live-alerts">
      <strong>{{ t('活动告警', 'Active alerts') }}</strong>
      <ElButton v-for="alert in alerts.slice(0, 12)" :key="alert.alertId" size="small" type="danger" plain
        :aria-pressed="alertPoint === alert.pointId" @click="alertPoint = String(alert.pointId)">
        {{ alert.pointId }} · {{ alert.ruleName }}
      </ElButton>
      <RouterLink v-if="auth.session?.role === 'operator'" :to="{ name: 'P19', query: { mode: 'operational', alertId: alerts[0]!.alertId } }">
        {{ t('应急研判', 'Emergency triage') }}
      </RouterLink>
    </div>
    <SpatialLayersCockpit v-if="isSpatialLayers" :key="'sp-cockpit-' + project.currentProjectId"
      :focus-point="alertPoint" :point-locations="pointLocations" :bindings="bindings" />
    <template v-else>
    <div v-if="(error || metricError) && activeView === 'model' && !microActive" class="suite-error cockpit-error" role="alert">
      <span>{{ error || metricError }}</span>
      <ElButton size="small" :loading="busy || metricBusy" @click="reloadResults">{{ t('重试', 'Retry') }}</ElButton>
    </div>
    <Teleport to="#is3-page-actions">
      <div class="suite-actions">
        <ElButton v-if="isFlood && (!microActive || facilityReplayConfigured)" class="replay-play" type="primary" data-testid="p17-play-toggle"
          :disabled="microActive ? microStatus !== 'ready' : !playing && activeView === 'model' && (busy || !frame || !!error || frameFailed)" @click="togglePlayback">
          <Pause v-if="activePlaying" :size="14" aria-hidden="true" /><Play v-else :size="14" aria-hidden="true" />
          {{ activePlaying ? t('暂停播放', 'Pause simulation') : microActive ? t('播放设施模拟', 'Play facility simulation') : t('播放模拟', 'Play simulation') }}
        </ElButton>
        <ElDropdown v-if="showViewMenu" trigger="click" placement="bottom-end" @command="setView">
          <ElButton class="scene-view-button" data-testid="p17-view-menu">
            {{ viewLabel }} <ChevronDown :size="14" aria-hidden="true" />
          </ElButton>
          <template #dropdown>
            <ElDropdownMenu :aria-label="t('切换场景视图', 'Switch scene view')" data-testid="p17-view-options">
              <ElDropdownItem v-for="option in viewOptions" :key="option.id" :command="option.id"
                :data-testid="option.testId" :aria-current="activeView === option.id">
                <span class="scene-view-option">{{ option.label }} <Check v-if="activeView === option.id" :size="14" aria-hidden="true" /></span>
              </ElDropdownItem>
            </ElDropdownMenu>
          </template>
        </ElDropdown>
      </div>
    </Teleport>
    <section v-if="!isFlood && activeView === 'model' && (metricBindings.length > 1 || metricFrames.length > 1)" class="times" data-testid="p17-metric-replay">
      <label v-if="metricBindings.length > 1" class="time-picker">
        {{ t('成果指标', 'Result metric') }}
        <ElSelect :model-value="metricIndex" data-testid="p17-metric-select" style="width: 190px" @change="chooseMetric">
          <ElOption v-for="(item,i) in metricBindings" :key="item.resultId" :value="i" :label="t(item.metricLabelZh,item.metricLabelEn) + ' · ' + item.unit"/>
        </ElSelect>
      </label>
      <div v-if="metricFrames.length" class="time-actions" role="group" :aria-label="t('选择模拟时次','Select simulation time')">
        <ElButton v-for="time in metricFrames" :key="time" size="small" :type="time === metricTime ? 'primary' : 'default'"
          :aria-pressed="time === metricTime" @click="chooseMetricTime(time)">{{ timeLabel(time) }}</ElButton>
        <ElButton v-if="metricFrames.length > 1" size="small" :disabled="!!metricError" data-testid="p17-metric-play" @click="toggleMetric">
          {{ metricPlaying ? t('暂停','Pause') : t('播放','Play') }}
        </ElButton>
      </div>
      <span v-if="metricBusy" class="frame-note" role="status">{{ t('正在读取成果…','Loading results…') }}</span>
      <span v-else-if="!metricFrames.length && !metricError" class="frame-note" role="status">{{ t('当前指标尚无已接收的成果。','No collected results for this metric.') }}</span>
      <output v-else-if="selectedMetric">{{ selectedMetric.displayValue ?? '—' }} {{ selectedMetric.displayUnit }}</output>
    </section>
    <section v-if="isFlood && activeView === 'model' && !facilityView" class="times" data-testid="p17-replay"
      :aria-label="t('模拟时次', 'Simulation time steps')" :data-frame="shownFrame && timeLabel(shownFrame.simulationTime)">
      <div class="time-picker">
        <strong class="timeline-scene-name" :title="t(sceneProfile.sceneTitleZh, sceneProfile.sceneTitleEn)">{{ t(sceneProfile.sceneTitleZh, sceneProfile.sceneTitleEn) }}</strong>
        <div class="time-actions" role="group" :aria-label="t('选择模拟时次', 'Select simulation time')">
          <ElButton v-for="(item, index) in replayFrames" :key="item.simulationTime" size="small"
            :class="{ 'reference-time': index === 0 }"
            :title="index === 0 ? timeLabel(item.simulationTime) + ' · ' + t('原始基准', 'Source reference') : undefined"
            :type="index === frameIndex ? 'primary' : 'default'" :disabled="busy"
            :aria-pressed="index === frameIndex" @click="selectFrame(index)">{{ timeLabel(item.simulationTime) }}</ElButton>
        </div>
      </div>
      <span v-if="frameFailed" class="frame-note" role="status">{{ t('该时次暂不可用，已暂停。', 'This frame is unavailable. Playback paused.') }}</span>
      <span v-else-if="busy || frame && !shownFrame" class="frame-note" role="status">{{ t('正在读取模拟帧…', 'Loading simulation frames…') }}</span>
      <div v-else-if="replayIssues && flood" class="replay-diagnostics" role="status" data-testid="p17-replay-diagnostics">
        <div v-if="replayIssues.result" class="replay-issue">
          <div>
            <strong>{{ replayIssues.result === 'missing-source'
              ? t('已接收成果缺少源帧', 'Source frames are missing from the collected result')
              : t('模拟成果尚未接收', 'Simulation result has not been collected') }}</strong>
            <p>{{ t('运行', 'Run') }} <code>{{ flood.runId }}</code> · {{ t('成果', 'Result') }} <code>{{ flood.resultId }}</code></p>
            <p v-if="!canCollectReplay">{{ replayIssues.result === 'missing-source'
              ? t('由业务运行员核对成果清单与源文件。', 'An operations operator must check the manifest and source files.')
              : t('由业务运行员检查运行并接收成果。', 'An operations operator must check the run and collect the result.') }}</p>
          </div>
          <RouterLink v-if="canCollectReplay" :to="{ name: 'P12', query: { runId: flood.runId } }"
            class="el-button el-button--small replay-issue-link" data-testid="p17-replay-open-run">
            {{ t('打开任务与成果', 'Open Runs & Results') }}
          </RouterLink>
        </div>
        <div v-if="replayIssues.sceneUnpublished" class="replay-issue">
          <div>
            <strong>{{ t('模拟场景尚未发布', 'Simulation scene has not been published') }}</strong>
            <p>{{ t('场景', 'Scene') }} <code>{{ flood.scene.sceneId }}</code> · {{ t('版本', 'Version') }} <code>{{ flood.scene.version }}</code></p>
            <p v-if="replayIssues.result === 'uncollected'">{{ t('成果接收后才能核对并发布场景。', 'Collect the result before verifying and publishing the scene.') }}</p>
            <p v-if="!canPublishReplay">{{ t('由工程与数据管理员核对并发布。', 'A project and data administrator must verify and publish the scene.') }}</p>
          </div>
          <RouterLink v-if="canPublishReplay" :to="{ name: 'P16' }"
            class="el-button el-button--small replay-issue-link" data-testid="p17-replay-open-scene">
            {{ t('打开场景装配', 'Open Scene Studio') }}
          </RouterLink>
        </div>
      </div>
      <span v-else-if="!replayPolicy && !error" class="frame-note" role="status">
        {{ t('当前场景尚未配置模拟回放。', 'Simulation playback is not configured for this scene.') }}
      </span>
      <div v-else-if="shownFrame" class="replay-metrics">
        <ElTag :type="shownFrame.extrapolated ? 'primary' : 'info'" size="small">
          {{ shownFrame.extrapolated ? t('外推模拟', 'Extrapolated simulation') : t('原始成果', 'Source result') }}
        </ElTag>
        <span class="depth-key"><i aria-hidden="true"></i>
          {{ t(`深水范围 ≥ ${shownFrame.thresholdM.toFixed(2)} m`, `Water at least ${shownFrame.thresholdM.toFixed(2)} m deep`) }}
          <strong data-testid="p17-flooded-area">{{ (shownFrame.floodedAreaM2 / 10_000).toFixed(2) }} ha</strong>
        </span>
      </div>
      <SceneLayerProvenance popover :profile="sceneProfile" :scene="scene" :manifest="result"
        :terrain="flood?.terrain" :active-time="shownFrame?.simulationTime" :extrapolated="shownFrame?.extrapolated" />
    </section>
    <section v-if="microActive && facility" class="times facility-times" data-testid="p17-facility-replay"
      :aria-label="t('设施模拟时次', 'Facility simulation time steps')" :data-frame="microFrame && timeLabel(microFrame.time)">
      <div class="time-picker">
        <strong>{{ t(facility.nameZh, facility.nameEn) }}</strong>
        <div v-if="microData && microFrame" class="time-actions" role="group" :aria-label="t('选择设施模拟时次', 'Select facility simulation time')">
          <ElButton v-for="(item, i) in microData.frames" :key="item.time" size="small" :aria-pressed="i === microIndex"
            :type="i === microIndex ? 'primary' : 'default'" @click="selectMicro(i)">{{ timeLabel(item.time) }}</ElButton>
        </div>
      </div>
      <div v-if="microData && microFrame" class="replay-metrics">
        <ElTag size="small" type="info">{{ t('情景模拟', 'Scenario simulation') }}</ElTag>
        <span>{{ t('总积水量', 'Stored water') }} <strong data-testid="p17-facility-volume">{{ microVolume.toFixed(2) }} m³</strong></span>
      </div>
      <span v-else role="status" class="frame-note">
        {{ !facilityReplayConfigured ? t('本设施尚未登记模拟数据。', 'Simulation data is not registered for this facility.')
          : microStatus === 'denied' ? t('当前岗位无权读取设施模拟。', 'This role cannot read the facility simulation.')
          : microStatus === 'missing' ? t('设施模拟文件暂不可用。', 'The facility simulation file is unavailable.')
          : microStatus === 'failed' ? t('设施模拟读取失败，请检查文件和模型版本。', 'Could not read the facility simulation. Check the file and model version.')
          : t('正在读取设施模拟…', 'Loading facility simulation…') }}
        <ElButton v-if="facilityReplayConfigured && (microStatus === 'failed' || microStatus === 'missing' || microStatus === 'denied')"
          size="small" @click="loadMicro">{{ t('重试', 'Retry') }}</ElButton>
      </span>
    </section>
    <div class="cockpit-stage">
      <GeographicProjectView v-if="geographicMode" immersive :mode="geographicMode" :marker="activePoint?.coord" :point-label="selectedPoint"
        :marker-alert="alarmPointIds.has(String(selectedPoint)) && flashing" />
      <div v-if="modelOpened" v-show="!geographicMode" class="cockpit" :class="{ 'flood-cockpit': isFlood }">
      <section class="is3-panel visual" :data-view-angle="viewAngle" data-testid="p17-view">
        <template v-if="isFlood">
          <div class="water-stage">
            <div v-if="viewportScene" class="water-map">
              <Flood3dViewport ref="floodViewport" :markers="markers" :selected-point-id="selectedPoint" :entrance-name="entranceText" :key="JSON.stringify([project.currentProjectId, viewportScene.sceneId, viewportScene.version])" :scene="viewportScene" :elevation="elevation" :frame="frame" :point-id="flood?.pointId" :result-id="flood?.resultId" :highlight="selected === entranceId"
                :playing="playing" :facility-frame="microActive ? microFrame : undefined" :facility="facility"
                :spatial-targets="spatialTargets" :spatial-selection="spatialSelection?.key" @select-spatial="selectSpatial"
                :facility-markers="facilityMarkers" :selected-facility-zone="selectedFacilityZoneId"
                @select-facility-zone="selectedFacilityZoneId = $event"
                @facility-view="facilityView = $event" @select-point="selectPoint" @select-entrance="selectEntrance" @frame-ready="showFrame" @frame-error="stopOnFailedFrame"
                @camera-motion="cameraMoving = $event" @earth-overview="playing = false">
                <template #points>
                  <PointDirectory :key="project.currentProjectId" :entries="directory" :controls="directoryControls" :selected="selectedPoint || selected"
                    :loading="pointLoading" :issue="pointProblems.join(' · ')" @select="selectDirectoryItem" @retry="reloadPoints" />
                </template>
              </Flood3dViewport>
              <ElButton v-if="!facilityView && frame" class="is3-control entrance" data-testid="p17-entrance" :aria-pressed="selected === entranceId"
                @click="selectEntrance">{{ entranceText }} · {{ entranceId }}</ElButton>
              <p v-if="!facilityView && frame && scene" class="water-legend">{{ t('净积水深（m）', 'Net flood depth (m)') }}
                <span v-for="(band, index) in scene.breaksM" :key="band"><i :style="{ background: scene.colorRamp[index + 1] }" />{{ band.toFixed(2) }}</span>
              </p>
            </div>
            <OfficialFbxViewport v-else-if="!busy" :layers="fallbackModelLayers" :allowed-ids="[]" :colors="{}"
              :selected="selected" :view-angle="viewAngle" />
          </div>
        </template>
        <template v-else>
          <OfficialFbxViewport :key="project.currentProjectId" ref="compositeViewport" immersive catalog-parts @catalog="parts = $event"
            :pick-labels="activeObjectIds"
            enable-gis-basemap :show-gis-basemap="showGisBasemap" :show-gis-footprints="showGisFootprints"
            :gis-placement="sceneProfile.gisPlacement"
            :layers="sceneProfile.modelLayers" :allowed-ids="activeObjectIds" :optional-object-ids="resultObjectIds" :colors="activeColors"
            :selected="selectedObject" :marker-position="activePoint?.position" :marker-label="selectedPoint || selected" :view-angle="viewAngle" :camera-direction="sceneProfile.cameraDirection"
            :marker-alert="alarmPointIds.has(String(selectedPoint)) && flashing"
            @pick="pickPart" />
        </template>
      </section>
      </div>
      <FloatingGlassWing v-if="!microActive && (geographicMode || !isFlood || !viewportScene)"
        v-model:collapsed="pointPanelCollapsed" class="cockpit-points" :title="t('测点列表', 'Measurement points')" data-testid="p17-point-list">
        <div v-if="!isFlood && activeView === 'model'" class="panel-switch" role="group" :aria-label="t('测点与图层', 'Points and layers')">
          <ElButton size="small" :type="!layersActive ? 'primary' : 'default'" :aria-pressed="!layersActive" @click="layersActive = false">
            {{ t('测点', 'Points') }}
          </ElButton>
          <ElButton size="small" :type="layersActive ? 'primary' : 'default'" :aria-pressed="layersActive" data-testid="p17-layer-panel"
            @click="layersActive = true">{{ t('图层', 'Layers') }}</ElButton>
        </div>
        <div v-show="isFlood || activeView !== 'model' || !layersActive">
          <PointDirectory :key="project.currentProjectId" :entries="directory" :controls="directoryControls" :selected="selectedPoint || selected"
            :loading="pointLoading" :issue="pointProblems.join(' · ')" @select="selectDirectoryItem" @retry="reloadPoints" />
        </div>
        <div v-if="!isFlood && activeView === 'model'" v-show="layersActive" class="cockpit-layers">
          <ElCheckbox v-model="showGisBasemap" size="small" data-testid="p17-gis-basemap">{{ t('GIS 底图', 'GIS basemap') }}</ElCheckbox>
          <ElCheckbox v-model="showGisFootprints" size="small" :disabled="!showGisBasemap" data-testid="p17-gis-footprints">{{ t('矢量轮廓', 'Footprints') }}</ElCheckbox>
          <div class="suite-actions">
            <ElButton size="small" data-testid="p17-rotate" @click="viewAngle += 12">{{ t('旋转视点', 'Rotate view') }}</ElButton>
          </div>
          <SceneLayerProvenance :profile="sceneProfile" :scene="scene" :manifest="result" />
          <details v-if="colorRules.length" class="point-legend">
            <summary>{{ t('状态图例', 'Status legend') }}</summary>
            <ul class="color-key">
              <li v-for="rule in colorRules" :key="rule.color + rule.threshold">
                <i :style="{ background: rule.color }" aria-hidden="true"></i>{{ t(rule.labelZh, rule.labelEn) }}
              </li>
            </ul>
          </details>
        </div>
      </FloatingGlassWing>
      <FloatingGlassWing v-if="microActive && microFrame" class="details" side="right" data-testid="p17-facility-depths"
        :title="t('台账分区与模拟水深', 'Zone objects & simulated depths')">
        <dl>
          <template v-for="zone in microZones" :key="zone.id">
            <dt class="facility-zone-pick" :data-selected="zone.id === selectedFacilityZoneId || undefined"
              :data-zone-object="zone.zoneObjectId" role="button" tabindex="0"
              @click="selectedFacilityZoneId = zone.id" @keydown.enter.prevent="selectedFacilityZoneId = zone.id">
              <code v-if="zone.zoneObjectId">{{ zone.zoneObjectId }}</code>
              <span>{{ zone.zoneName || t(zone.zh, zone.en) }}</span>
            </dt>
            <dd :data-zone="zone.id">{{ metre(zone.value) }}</dd>
            <dd v-if="zone.link" class="facility-data-link" :data-linked-zone="zone.id">
              <code>{{ zone.link.pointId }}</code><br>
              <code>{{ zone.link.deviceId }} / {{ zone.link.wireChannel }}</code>
            </dd>
            <dd v-else-if="zone.configured" class="facility-data-link">
              {{ t('当前通道关联不可用', 'Channel link unavailable') }}
            </dd>
          </template>
        </dl>
        <section v-if="activeFacilityZone" class="facility-zone-detail" data-testid="p17-facility-zone-detail"
          :data-zone-id="activeFacilityZone.id" :data-zone-object-id="activeFacilityZone.zoneObjectId || ''">
          <header class="facility-zone-detail-head">
            <strong><code>{{ activeFacilityZone.zoneObjectId || activeFacilityZone.id }}</code></strong>
            <ElTag v-if="facilityMapping && facilityMapping.revision > 0" size="small" type="success" effect="plain">
              {{ t(`映射修订 rev.${facilityMapping.revision}`, `Mapping rev.${facilityMapping.revision}`) }}
            </ElTag>
            <ElTag v-else-if="activeFacilityZone.boundarySource" size="small" type="warning" effect="plain">
              {{ zoneBoundaryText(activeFacilityZone.boundarySource) }}
            </ElTag>
          </header>
          <p class="suite-muted">
            {{ activeFacilityZone.zoneName || t(activeFacilityZone.zh, activeFacilityZone.en) }}
            · {{ t('所属设施', 'Facility') }} <code>{{ facility?.id }}</code>
            <template v-if="activeFacilityZone.boundarySource"> · {{ zoneBoundaryText(activeFacilityZone.boundarySource) }}</template>
          </p>
          <div class="facility-data-block" data-testid="p17-zone-simulated-block">
            <ElTag size="small" type="info">{{ t('模拟成果 · 情景模拟', 'Simulated result') }}</ElTag>
            <span>{{ metre(activeFacilityZone.value) }} · {{ (activeFacilityZone.volumeM3 ?? 0).toFixed(2) }} m³ · {{ (activeFacilityZone.wetAreaM2 ?? 0).toFixed(1) }} m²</span>
            <small class="suite-muted" v-if="facility?.replay">
              {{ t('原始成果', 'Source asset') }} <code>{{ facility.replay.assetId }} @ {{ facility.replay.version }}</code> / <code>{{ activeFacilityZone.id }}</code>
            </small>
          </div>
          <div class="facility-data-block" data-testid="p17-zone-measured-block">
            <ElTag size="small" type="success">{{ t('实测观测 · 物联通道', 'Measured observation') }}</ElTag>
            <span>
              {{ activeZoneMeasured }}
            </span>
            <small class="suite-muted" v-if="activeFacilityZone.link">
              <code>{{ activeFacilityZone.link.pointId }}</code> · <code>{{ activeFacilityZone.link.deviceId }} / {{ activeFacilityZone.link.wireChannel }}</code>
            </small>
          </div>
        </section>
        <p v-if="facility?.replay && microZones.some(zone => zone.link)" class="suite-muted">
          {{ t('模拟来源', 'Simulation source') }} · <code>{{ facility.replay.assetId }} @ {{ facility.replay.version }}</code>
        </p>
        <p class="suite-muted">{{ t('测绘边界 · 明确区分实测与模拟数据', 'Surveyed boundary · Measured and simulated data separated') }}</p>
      </FloatingGlassWing>
      <FloatingGlassWing v-if="!microActive" v-model:collapsed="detailCollapsed" class="details" data-testid="p17-details"
        :class="{ 'spatial-details-wing': spatialEnabled && !geographicMode }" side="right" :title="t('对象详情', 'Object details')">
        <SpatialObjectDetails v-if="spatialEnabled && !geographicMode" :targets="spatialTargets" :selected="spatialSelection"
          :result="spatialResult" :state="spatialResultState" :time-zone="spatialTimeZone" :target-state="spatialTargetState"
          @select="selectSpatial" @retry-result="retrySpatialResult" @retry-targets="retrySpatialTargets" />
        <template v-if="!spatialSelection || geographicMode">
          <template v-if="activePoint">
            <strong>{{ activePoint.id }} · {{ activePoint.name }}</strong>
            <dl>
              <dt>{{ t('空间位置', 'Spatial location') }}</dt><dd>{{ activePoint.coord?.crs || markerLocationStatus }}</dd>
              <dt>{{ t('关联构件', 'Linked component') }}</dt><dd>{{ activePoint.element }}</dd>
              <dt>{{ t('实测记录', 'Observation') }}</dt><dd data-testid="p17-point-reading">
                {{ pointReading }}</dd>
              <template v-if="!isFlood && selectedMetric">
                <dt>{{ t(metricBinding?.metricLabelZh ?? '计算成果', metricBinding?.metricLabelEn ?? 'Result') }}</dt>
                <dd>{{ selectedMetric.displayValue?.toFixed(metricBinding?.decimals ?? 2) ?? '—' }} {{ selectedMetric.displayUnit }}</dd>
                <template v-if="selectedRule"><dt>{{ t('分级状态', 'Grade') }}</dt><dd>{{ t(selectedRule.labelZh, selectedRule.labelEn) }}</dd></template>
              </template>
            </dl>
          </template>
          <p v-else-if="!selected" class="suite-muted">{{ t('请选择对象。', 'Select an object.') }}</p>
          <template v-else-if="isFlood">
            <strong>{{ entranceText }} · {{ entranceId }}</strong>
            <dl>
              <dt>{{ t('模拟净水深', 'Simulated depth') }}</dt><dd data-testid="p17-simulated">{{ metre(shownFrame?.displayValue) }}</dd>
              <dt>{{ t('实测净水深', 'Observed depth') }}</dt><dd data-testid="p17-measured">{{ observedDepth }}</dd>
              <dt>{{ t('入口外水位', 'Outside water level') }}</dt><dd>{{ metre(level) }}</dd>
              <dt>{{ t('门槛高程', 'Sill elevation') }}</dt><dd>{{ metre(elevation?.sillM) }}</dd>
              <dt>{{ t('越槛高度', 'Depth above sill') }}</dt><dd>{{ above === 0 ? t('未越槛', 'Below sill') : metre(above) }}</dd>
              <dt>{{ t('高程基准', 'Vertical datum') }}</dt><dd>{{ elevation?.verticalDatum }}</dd>
              <dt>{{ t('模型版本', 'Model version') }}</dt><dd>{{ scene?.model.assetId }} · {{ scene?.model.version }}</dd>
            </dl>
          </template>
          <template v-else>
            <strong>{{ selected }}</strong>
            <dl>
              <dt>{{ t(metricBinding?.metricLabelZh ?? '指标', metricBinding?.metricLabelEn ?? 'Metric') }}</dt>
              <dd>{{ selectedMetric?.displayValue == null ? '—' : selectedMetric.displayValue.toFixed(metricBinding?.decimals ?? 2) }}
                {{ metricBinding?.unit ?? selectedMetric?.displayUnit }}</dd>
              <template v-if="metricBinding?.showExactColor">
                <dt>{{ t('填充颜色', 'Fill color') }}</dt><dd>{{ selectedRule?.color ?? '—' }}</dd>
              </template>
              <template v-if="selectedRule">
                <dt>{{ t('分级状态', 'Grade status') }}</dt>
                <dd><ElTag size="small" :type="selectedRule.tagType" effect="plain">{{ t(selectedRule.labelZh, selectedRule.labelEn) }}</ElTag></dd>
              </template>
              <dt>{{ t('模型版本', 'Model version') }}</dt><dd>{{ result?.modelVersion }}</dd>
              <dt>{{ t('高程基准', 'Vertical datum') }}</dt><dd>{{ result?.verticalDatum }}</dd>
            </dl>
          </template>
        </template>
      </FloatingGlassWing>
    </div>
    </template>
  </section>
</template>

<style scoped>
.cockpit-alerts { display:flex; align-items:center; flex-wrap:wrap; gap:.35rem; padding:.42rem .6rem; }
.cockpit-page { display: flex; flex-direction: column; height: 100%; min-height: 380px; }
.cockpit-stage { position: relative; isolation: isolate; display: flex; flex-direction: column; flex: 1; min-width: 0; min-height: 342px; }
.cockpit { position: relative; isolation: isolate; display: flex; flex: 1; min-height: 0; }
.visual { display: flex; flex: 1; flex-direction: column; min-width: 0; min-height: 0; overflow: hidden; }
.cockpit .visual { padding: 0; }
.visual > :deep(.fbx) { flex: 1; min-height: 342px; position: relative; }
.visual > :deep(.fbx .fbx-canvas) { position: absolute; inset: 0; height: auto; min-height: 0; }
.cockpit-points { width: min(248px, 34%); max-height: calc(100% - 70px); }
.details { max-height: calc(100% - 70px); }
.details.spatial-details-wing:not(.collapsed) { width: min(310px, 36%); }
.details p { margin: 4px 0; }
.details strong, .details dd { overflow-wrap: anywhere; }
.flood-cockpit .visual { border: 0; background: transparent; }
.panel-switch { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 5px; margin-bottom: 6px; }
.panel-switch .el-button { margin: 0; }
.cockpit-layers { display: grid; gap: 3px; min-width: 0; }
.cockpit-layers .el-checkbox { margin: 0; }
.cockpit-layers :deep(.layer-provenance) { padding-inline: 0; font-size: var(--type-meta); }
.cockpit-layers :deep(.source-readout dl) { grid-template-columns: minmax(0, 1fr); font-size: var(--type-meta); }
.cockpit-layers :deep(.source-readout dt) { color: var(--muted); overflow-wrap: anywhere; }
.point-legend { margin-block-start: 6px; padding-block-start: 5px; border-block-start: 1px solid var(--line); font-size: var(--type-meta); }
.point-legend summary { cursor: pointer; color: var(--muted); }
.color-key { list-style: none; display: grid; gap: 4px; margin: 5px 0 0; padding: 0; font-size: var(--type-meta); }
.color-key i { display: inline-block; width: 10px; height: 10px; margin-right: 5px; border-radius: 2px; }
.visual :deep(.fbx + .fbx) { margin-top: 8px; }
.water-stage { flex: 1; display: flex; flex-direction: column; min-height: 0; }
.water-map { position: relative; flex: 1; min-height: 300px; }
.entrance { position: absolute; bottom: 32px; right: 10px; z-index: 2; }
.replay-play svg { margin-inline-end: 5px; }
.scene-view-button svg { margin-inline-start: 6px; }
.scene-view-option { display: flex; justify-content: space-between; gap: 10px; align-items: center; min-width: 110px; }
.cockpit-error { display: flex; align-items: center; gap: 8px; }
.times { flex-shrink: 0; display: flex; gap: 6px 12px; flex-wrap: wrap; align-items: center;
  padding: 5px 9px; margin-bottom: 6px; background: var(--panel); border: 1px solid var(--line); border-radius: 6px; }
.time-picker { display: grid; grid-template-columns: 6rem minmax(0, 1fr); gap: 6px 12px; align-items: center; min-width: 0; max-width: 100%; }
.timeline-scene-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.facility-times .time-picker > strong { min-width: 0; overflow-wrap: anywhere; }
.time-actions { display: flex; flex-wrap: wrap; gap: 4px; max-width: 100%; font-variant-numeric: tabular-nums; }
.time-actions .el-button + .el-button { margin-inline-start: 0; }
.reference-time { margin-inline-end: 5px; }
.frame-note { color: var(--muted); font-size: 12px; flex: 1 1 auto; }
.time-actions:empty { display: none; }
.replay-diagnostics { flex: 1 1 350px; display: grid; gap: 5px; min-width: 0; }
.replay-issue { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 4px 14px;
  min-width: 0; padding: 6px 9px; border: 1px solid var(--line); border-radius: 6px; background: var(--panel-raised); }
.replay-issue > div { min-width: 0; overflow-wrap: anywhere; }
.replay-issue p { color: var(--muted); font-size: 12px; margin: 1px 0 0; }
.replay-issue-link { max-width: 100%; height: auto; min-height: 24px; white-space: normal; text-decoration: none; }
.replay-metrics { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 10px; margin-inline-start: auto; color: var(--muted); font-size: 12px; }
.times > :deep(.popover) { margin-inline-start: 0; }
.replay-metrics strong { margin-inline-start: 4px; color: var(--text); font-variant-numeric: tabular-nums; }
.depth-key { display: inline-flex; align-items: center; flex-wrap: wrap; gap: 4px; }
.depth-key i { width: 11px; height: 9px; flex-shrink: 0; border: 1px solid #995a04; border-radius: 2px; background: #ffd078; }
.water-legend { position: absolute; inset-inline-end: 10px; bottom: 5px; z-index: 2; display: flex; gap: 4px 7px;
  flex-wrap: wrap; align-items: center; margin: 0; padding: 2px 6px; font-size: 12px; border-radius: 4px;
  background: color-mix(in srgb, var(--panel) 93%, transparent); pointer-events: none; }
.water-legend span { display: inline-flex; align-items: center; gap: 4px; font-variant-numeric: tabular-nums; }
.water-legend i { display: inline-block; width: 10px; height: 8px; border: 1px solid var(--line); }
.details dl { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1.08fr); align-items: baseline; gap: 6px 8px; font-size: var(--type-body); }
.details dt { color: var(--muted); }.details dd { margin: 0; font-variant-numeric: tabular-nums; }
.details .facility-data-link { grid-column: 1 / -1; color: var(--muted); margin-bottom: 4px; }
.details .facility-zone-pick { cursor: pointer; display: flex; flex-direction: column; gap: 2px; padding: 4px 6px; border-radius: 5px; transition: background .15s; }
.details .facility-zone-pick:hover { background: var(--accent-soft); }
.details .facility-zone-pick[data-selected] { background: var(--accent-soft); outline: 1px solid var(--accent); color: var(--text); }
.details .facility-zone-detail { margin-top: 10px; padding-top: 10px; border-top: 1px solid var(--line); display: grid; gap: 7px; font-size: 12px; }
.details .facility-zone-detail-head { display: flex; align-items: center; justify-content: space-between; gap: 6px; flex-wrap: wrap; }
.details .facility-data-block { display: grid; gap: 3px; padding: 6px 8px; border-radius: 6px; border: 1px solid var(--line); background: var(--panel-raised); }
@media (max-width: 720px) {
  .cockpit-page { height: auto; min-height: 100%; }
  .cockpit-stage { flex: auto; }
  .cockpit .visual { flex: auto; width: 100%; min-height: max(342px, 62dvh); }
  .cockpit-points { width: min(232px, 64%); max-height: 45dvh; }
  .cockpit-stage .details, .cockpit-stage .details.spatial-details-wing:not(.collapsed) { position: relative; inset: auto; width: auto; max-width: none; max-height: none; margin-block-start: 5px; }
  .water-map > :deep(.water-viewport) { position: absolute; inset: 0; height: auto; }
  .water-map :deep(.context-layers) { max-height: 45dvh; }
  .cockpit-stage > :deep(.geographic-view) { min-height: max(342px, 62dvh); }
}
@media (max-width: 620px) {
  .time-picker { grid-template-columns: minmax(0, 1fr); }
  .water-legend { inset-inline: 6px; }
}
</style>
