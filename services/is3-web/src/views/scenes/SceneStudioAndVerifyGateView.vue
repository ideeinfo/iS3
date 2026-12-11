<script setup lang="ts">
import { geographicAssets } from './geographicScene'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { computed, nextTick, onUnmounted, reactive, ref, shallowRef, watch } from 'vue'
import { Check, MapPin, Play, RotateCcw } from 'lucide-vue-next'
import { PlatformError } from '../../api/platformClient'
import type { BuiltinCesiumAdapter } from '../../adapters/BuiltinCesiumAdapter'
import type { ShatinGeographyState } from '../../adapters/ShatinCesiumContext'
import { platformRasterSource } from '../../adapters/platformRasterSource'
import { sampleRaster } from '../../adapters/rasterGrid'
import type { RasterFrame, SceneCameraView } from '../../adapters/SceneEngineAdapter'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import ShatinSceneControls from './ShatinSceneControls.vue'
import CompositeSceneStudio from './CompositeSceneStudio.vue'
import { projectSceneProfile } from './sceneProfiles'
import { findSceneVersion } from './floodScene'
import SceneLayerProvenance from './SceneLayerProvenance.vue'
import FacilityZoneMappingPanel from './FacilityZoneMappingPanel.vue'
import SpatialSceneStudio from './SpatialSceneStudio.vue'

type RunState = components['schemas']['RunState']
type Scene = components['schemas']['Scene']
type CheckResult = components['schemas']['DisplayCheckResult']
type Manifest = components['schemas']['Manifest']
type Sample = components['schemas']['Sample']
type Display = { row: number; col: number; value: number | null }
type Terrain = { objectId: string; localXY: [number, number]; xyRef: string; groundM: number; sillM: number }
type LayerName = 'aerial' | 'terrain' | 'surroundings' | 'buildings' | 'model' | 'raster' | 'gauge'
type LayerNode = { id: string; label: string; layer?: LayerName; children?: LayerNode[] }

const { api, auth, north, project, locale, t } = useWorkbench()
const sceneProfile = computed(() => projectSceneProfile(project))
const isFloodGate = computed(() => sceneProfile.value.studioMode === 'cesium-flood-gate')
const isSpatialLayers = computed(() =>
  sceneProfile.value.studioMode === 'cesium-layer-studio' || project.setupState?.generation === 0)
const flood = computed(() => project.setup?.flood)
const standingScene = computed<Scene>(() => flood.value!.scene)
const sourcePlan = computed(() => project.setup?.runs.find(item => item.body.runId === flood.value?.runId))
const runId = computed(() => flood.value?.runId ?? '')
const resultId = computed(() => flood.value?.resultId ?? '')
const pointId = computed(() => flood.value?.pointId ?? '')
const objectId = computed(() => flood.value?.scene.objectId ?? '')
const times = computed(() => {
  const timeZone = flood.value?.replay?.timeZone ?? 'UTC'
  const clock = new Intl.DateTimeFormat('en-GB', { timeZone, hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
  const calendar = new Intl.DateTimeFormat('sv-SE', { timeZone, year: 'numeric', month: '2-digit', day: '2-digit' })
  const frames = (flood.value?.times ?? []).map(source => {
    const time = Date.parse(source)
    return { source, instant: time, date: calendar.format(time), clock: clock.format(time) }
  })
  const singleDay = new Set(frames.map(frame => frame.date)).size <= 1
  return frames.map(frame => ({ ...frame, label: singleDay ? frame.clock : `${frame.date} ${frame.clock}` }))
})
const lastFrame = computed(() => times.value.at(-1))
const host = ref<HTMLDivElement>()
const run = ref<RunState>()
const terrain = ref<Terrain>()
const sourceManifest = ref<Manifest>()
const availableFrames = computed(() => new Set(sourceManifest.value?.files.map(frame => Date.parse(frame.simulationTime))))
const missingFrames = computed(() => sourceManifest.value ? times.value.filter(frame => !availableFrames.value.has(frame.instant)) : [])
const scene = ref<Scene>()
const engine = shallowRef<BuiltinCesiumAdapter>()
const geography = shallowRef<ShatinGeographyState>({ status: 'loading' })
const resultsReady = ref(false)
const contextReady = computed(() => renderStatus.value === 'ready')
const displayed = ref<Record<string, Display>>({})
const comparison = shallowRef<Record<string, RasterFrame>>({})
const probeResults = ref<{ full: Display; tile?: { row: number; col: number }; sample: Sample }[]>([])
const probes = computed(() => flood.value?.probes ?? [])
const observations = ref<Record<string, number | null>>({})
const active = ref(0)
const busy = ref(false)
const alert = ref('')
const renderStatus = ref<'idle' | 'loading' | 'ready' | 'unavailable'>('idle')
const verification = ref<CheckResult>()
const publication = ref<'draft' | 'published'>('draft')
const picked = ref('')
const layers = reactive<Record<LayerName, boolean>>({
  aerial: true, terrain: true, surroundings: true, buildings: false, model: true, raster: true, gauge: true,
})
const showRaster = computed(() => layers.raster)
const layerTree = computed<LayerNode[]>(() => [
  { id: 'basemap', label: t('地理背景', 'Geographic context'), children: [
    { id: 'aerial', layer: 'aerial', label: t('航空影像', 'Aerial imagery') },
    { id: 'terrain', layer: 'terrain', label: t('公开地形', 'Public terrain') },
    { id: 'surroundings', layer: 'surroundings', label: t('周边建筑', 'Context buildings') },
  ] },
  { id: 'engineering', label: t('工程对象', 'Engineering objects'), children: [
    { id: 'buildings', layer: 'buildings', label: t('建筑平面轮廓', 'Building outlines') },
    { id: 'model', layer: 'model', label: t('原始展示构件', 'Original display model') },
    { id: 'raster', layer: 'raster', label: t('模拟水深', 'Simulated depth') },
    { id: 'gauge', layer: 'gauge', label: t('水尺观测', 'Gauge observations') },
  ] },
])
const manualDepth = ref<number | ''>('')
const showExternal = ref(false)
const savedView = shallowRef<SceneCameraView>()
const keys = new Map<string, string>()
let lastVerification: { request: string; key: string } | undefined
let overview: SceneCameraView | undefined
const lifetime = new AbortController()

const scenePath = computed(() => ({ sceneId: standingScene.value.sceneId, version: standingScene.value.version }))
const role = computed(() => auth.session?.role ?? '')
const canEdit = computed(() => role.value === 'project_admin')
const canVerify = computed(() => ['project_admin', 'operator'].includes(role.value))
const canStart = computed(() => ['operator'].includes(role.value))
const canCollect = computed(() => ['operator'].includes(role.value)
  && run.value?.compute === 'succeeded' && run.value.ingest !== 'ready')
const canPublish = computed(() => canEdit.value && showRaster.value && verification.value?.outcome === 'verified'
  && !missingFrames.value.length && verification.value.runState.display === 'ready' && publication.value !== 'published')
watch(manualDepth, () => { verification.value = undefined }, { flush: 'sync' })
const computeLabel = computed(() => {
  switch (run.value?.compute) {
    case 'succeeded': return t('计算已完成', 'Computation complete')
    case 'running': return t('计算进行中', 'Computing')
    case 'accepted': return t('计算已受理', 'Run accepted')
    case 'needsInput': return t('需要补充输入', 'Inputs needed')
    case 'failed': return t('计算失败', 'Computation failed')
    case 'uncertain': return t('正在核对受理情况', 'Checking acceptance')
    default: return t('等待计算', 'Waiting to run')
  }
})

function idem(action: string) {
  if (!keys.has(action)) keys.set(action, crypto.randomUUID())
  return keys.get(action)!
}

async function perform(action: () => Promise<void>) {
  if (busy.value) return
  alert.value = ''
  busy.value = true
  try { await action() }
  catch (error) {
    if (lifetime.signal.aborted) return
    const code = error instanceof PlatformError ? error.code : undefined
    alert.value = code === 'UNAUTHENTICATED' ? t('请先配置本地模拟会话。', 'Configure a sandbox session first.')
      : code === 'FORBIDDEN_SCOPE' ? t('当前岗位或对象范围无法执行该操作。', 'Your role or object scope does not permit this action.')
      : code === 'MISSING_INPUT' ? t('请核对输入资料及配置要求的源帧。', 'Check the inputs and required source frames.')
        : code === 'VERSION_CONFLICT' ? t('工程配置已更新。刷新后，请按当前修订重新核值。', 'The project configuration changed. Refresh and verify with the current revision.')
      : t('操作未完成，请检查服务状态后重试。', 'The action did not finish. Check the service and retry.')
  } finally { busy.value = false }
}

async function refreshRun() {
  run.value = await api.json<RunState>('/runs/{runId}', { params: { runId: runId.value }, signal: lifetime.signal })
  north.runId = run.value.runId
}

async function findRun() {
  const id = runId.value
  const page = await api.json<components['schemas']['RunDirectoryPage']>('/runs', {
    query: { runId: id, limit: 1 }, signal: lifetime.signal,
  })
  run.value = page.items.find(entry => entry.request.runId === id)?.state
  if (run.value) north.runId = run.value.runId
}

async function startRun() {
  const plan = sourcePlan.value
  if (!plan) return
  await findRun()
  if (!run.value) {
    await api.json('/events', { method: 'POST', body: plan.event, idempotencyKey: idem('event') })
    run.value = await api.json<RunState>('/runs', { method: 'POST', body: plan.body, idempotencyKey: idem('run') })
    north.runId = run.value.runId
  }
  for (let retry = 0; retry < 32 && !lifetime.signal.aborted; retry++) {
    if (!run.value || ['succeeded', 'failed', 'needsInput', 'cancelled'].includes(run.value.compute)) return
    await new Promise(resolve => window.setTimeout(resolve, 400))
    if (!lifetime.signal.aborted) await refreshRun()
  }
}

async function collect() {
  run.value = await api.json<RunState>('/runs/{runId}/collect', {
    method: 'POST', params: { runId: runId.value }, body: { resultId: resultId.value }, idempotencyKey: idem('collect'),
  })
}

async function openScene(configuration: Scene, withResults: boolean, previousView?: SceneCameraView) {
  scene.value = configuration
  resultsReady.value = false
  renderStatus.value = 'loading'
  await nextTick()
  const container = host.value
  if (!container) return
  try {
    await engine.value?.dispose()
    const surface = await api.readFile(flood.value!.terrain, lifetime.signal)
    terrain.value = await surface.json() as Terrain
    const settings = terrain.value
    if (settings.objectId !== configuration.objectId || settings.xyRef !== configuration.view.crs) throw new Error('Invalid scene coordinates')
    const measured = await api.json<components['schemas']['Observation'][]>('/observations', {
      query: { pointId: pointId.value, from: times.value[0].source, to: lastFrame.value!.source }, signal: lifetime.signal,
    })
    observations.value = Object.fromEntries(times.value.map(time => {
      const point = measured.find(row => Date.parse(row.sampledAt) === Date.parse(time.source))
      return [time.source, point?.value ?? null]
    }))
    north.telemetryReady ||= observations.value[times.value[0].source] != null
    const [{ BuiltinCesiumAdapter: Adapter }, { sceneOverview }] = await Promise.all([
      import('../../adapters/BuiltinCesiumAdapter'), import('../../adapters/ShatinCesiumContext'),
    ])
    if (lifetime.signal.aborted) return
    sourceManifest.value = withResults ? await api.json<Manifest>('/results/{resultId}/manifest', {
      params: { resultId: resultId.value }, signal: lifetime.signal,
    }) : undefined
    const readFrame = platformRasterSource(api, configuration, settings.groundM, sourceManifest.value)
    comparison.value = {}
    displayed.value = {}
    const loadFrame: typeof readFrame = async (request, signal) => {
      const existing = comparison.value[request.simulationTime]
      if (existing) return existing
      const data = await readFrame(request, signal)
      if (data.kind === 'raster') {
        const target = standingScene.value.view.target
        const sample = sampleRaster(data.grid, target[0], target[1])
        if (sample) displayed.value = { ...displayed.value, [request.simulationTime]: sample }
        comparison.value = { ...comparison.value, [request.simulationTime]: data }
      }
      return data
    }
    const origin = project.activeProject?.spatial
    if (!origin) throw new Error('缺少工程坐标原点')
    const instance = new Adapter({
      longitude: origin.originLon, latitude: origin.originLat, height: 0, crs: settings.xyRef,
    }, loadFrame)
    engine.value = instance
    overview = sceneOverview(configuration.view as SceneCameraView, geographicAssets(project.setup))
    await instance.openScene({ container, sceneId: configuration.sceneId, sceneVersion: configuration.version,
      modelAssetUrl: api.assetUrl(configuration.model), modelSessionContext: api.sessionContext(),
      geography: { api, projectId: project.currentProjectId, spatial: geographicAssets(project.setup), entrance: { e: settings.localXY[0], n: settings.localXY[1], u: settings.groundM },
        onState: next => { geography.value = next } },
      allowedObjectIds: [...configuration.scopeObjectIds, pointId.value],
    })
    await instance.restoreView(previousView ?? overview)
    instance.onPickElement(element => { picked.value = String(element.objectId) })
    // 平面轮廓略高于栅格以避免闪烁，偏移不代表建筑实测高程。
    if (flood.value?.outlines) instance.setBuildingOutlines(flood.value.outlines, settings.groundM + 0.12)
    applyLayerVisibility()
    if (withResults) {
      const firstAvailable = times.value.findIndex(time => availableFrames.value.has(time.instant))
      if (firstAvailable !== -1) {
        const current = times.value[active.value]
        await selectFrame(current && availableFrames.value.has(current.instant) ? active.value : firstAvailable)
        resultsReady.value = true
        const latest = lastFrame.value
        if (latest && availableFrames.value.has(latest.instant) && latest.source !== times.value[active.value].source) {
          void loadFrame({ resultId: resultId.value, gridVersion: configuration.gridVersion, simulationTime: latest.source,
            conditionRules: [] }, lifetime.signal).catch(() => {})
        }
      }
    } else {
      await refreshMarker()
    }
    renderStatus.value = 'ready'
  } catch (error) {
    renderStatus.value = 'unavailable'
    await engine.value?.dispose()
    engine.value = undefined
    throw error
  }
}

async function refreshMarker() {
  const settings = terrain.value
  if (!settings || !engine.value) return
  const measured = observations.value[times.value[active.value].source]
  await engine.value.upsertIotMarker({ markerId: pointId.value, pointId: pointId.value, bimElementId: objectId.value,
    coord: { e: settings.localXY[0], n: settings.localXY[1], u: settings.sillM },
    label: measured == null ? t('水尺 · 无同刻观测', 'Gauge · No reading at this time') : objectId.value + ' · ' + t('水尺', 'Gauge'),
    color: measured == null ? '#c0c9d3' : '#89d3fa' })
}

function applyLayerVisibility() {
  const adapter = engine.value
  if (!adapter) return
  adapter.setGeographicLayer('aerial', layers.aerial)
  adapter.setGeographicLayer('terrain', layers.terrain)
  adapter.setGeographicLayer('surroundings', layers.surroundings)
  adapter.setBuildingOutlinesVisible(layers.buildings)
  adapter.setModelVisible(layers.model)
  adapter.setRasterVisible(layers.raster)
  adapter.setGaugeVisible(layers.gauge)
}

function layerAvailable(layer: LayerName) {
  if (layer === 'aerial' || layer === 'terrain' || layer === 'surroundings') return geography.value[layer]
  if (layer === 'raster') return resultsReady.value
  return true
}

function retryContext() {
  return perform(async () => {
    if (scene.value) await openScene(scene.value, resultsReady.value, await engine.value?.getView())
  })
}

async function saveDraft() {
  try {
    await api.json('/scenes/{sceneId}/versions', {
      method: 'POST', params: scenePath.value, body: standingScene.value, idempotencyKey: idem('scene'),
    })
  } catch (error) {
    if (!(error instanceof PlatformError) || error.code !== 'VERSION_CONFLICT') throw error
  }
  await openScene(await api.json<Scene>('/scenes/{sceneId}/versions/{version}', { params: scenePath.value }),
    true, await engine.value?.getView())
}

async function selectFrame(index: number) {
  if (!engine.value || !scene.value) return
  await engine.value.setResultFrame({ resultId: resultId.value, gridVersion: scene.value.gridVersion,
    simulationTime: times.value[index].source, conditionRules: [] })
  active.value = index
  await refreshMarker()
}

function chooseFrame(index: number) {
  if (index === active.value) return
  manualDepth.value = ''
  void perform(() => selectFrame(index))
}

async function verifyFrames() {
  if (!engine.value || !scene.value || !sourceManifest.value || missingFrames.value.length) return
  const manualIndex = active.value
  for (const index of times.value.keys()) await selectFrame(index)
  if (manualDepth.value !== '' && active.value !== manualIndex) await selectFrame(manualIndex)
  const samples = times.value.map((time, index) => {
    const sample = displayed.value[time.source]
    if (!sample) throw new PlatformError(422, 'MISSING_INPUT', 'Missing rendered sample')
    const value = index === manualIndex && manualDepth.value !== '' ? manualDepth.value : sample.value
    return { simulationTime: time.source, objectId: objectId.value, displayValue: value,
      unit: sourceManifest.value!.unit, row: sample.row, col: sample.col }
  })
  const body = { sceneId: scene.value.sceneId, sceneVersion: scene.value.version, gridVersion: scene.value.gridVersion,
    site: project.site, resultId: resultId.value, engineMode: 'builtin', samples }
  const request = JSON.stringify([project.setupState?.generation, body])
  if (lastVerification?.request !== request) lastVerification = { request, key: crypto.randomUUID() }
  verification.value = await api.json<CheckResult>('/runs/{runId}/display-checks', {
    method: 'POST', params: { runId: runId.value }, idempotencyKey: lastVerification.key, body,
  })
}

function previewCells(time: string) {
  const frame = comparison.value[time]
  const point = displayed.value[time]
  if (!frame || !point) return []
  return Array.from({ length: 81 }, (_, index) => {
    const row = point.row - 5 + Math.floor(index / 9)
    const col = point.col - 5 + index % 9
    const raw = frame.grid.values[row * frame.grid.columns + col]
    if (!showRaster.value || raw === frame.grid.noData || raw === 0) return undefined
    const bin = frame.breaks.findIndex(boundary => raw < boundary)
    return frame.colors[bin < 0 ? frame.breaks.length : bin]
  })
}

async function checkProbes() {
  const latest = lastFrame.value?.source
  if (!latest) return
  const data = comparison.value[latest]
  if (!data || !scene.value) return
  const manifest = await api.json<Manifest>('/results/{resultId}/manifest', { params: { resultId: resultId.value }, signal: lifetime.signal })
  const tileCenter = manifest.index.tileUpperLeftCenter
  const cellSize = manifest.index.cellSizeM
  if (!tileCenter || !cellSize) throw new Error('Missing index metadata')
  probeResults.value = await Promise.all(probes.value.map(async point => {
    const full = sampleRaster(data.grid, point.e, point.n)
    if (!full) throw new Error('Probe lies outside the raster')
    const tile = point.inTile ? {
      row: Math.floor((tileCenter[1] + cellSize / 2 - point.n) / cellSize) + 1,
      col: Math.floor((point.e - (tileCenter[0] - cellSize / 2)) / cellSize) + 1,
    } : undefined
    const sample = await api.json<Sample>('/results/{resultId}/values', {
      params: { resultId: resultId.value }, signal: lifetime.signal,
      query: { objectId: objectId.value, row: full.row, col: full.col, gridVersion: manifest.gridVersion,
        simulationTime: latest },
    })
    return { full, tile, sample }
  }))
}

async function publish() {
  const result = await api.json<{ state: string }>('/scenes/{sceneId}/versions/{version}/publish', {
    method: 'POST', params: scenePath.value, body: { resultId: resultId.value, checkObjectId: objectId.value },
    idempotencyKey: idem('publish:' + verification.value?.checkedAt),
  })
  if (result.state === 'published') {
    publication.value = 'published'
    north.scenePublished = true
  }
}

function waterLevel(time: string) {
  const depth = displayed.value[time]?.value
  return depth == null || !terrain.value ? null : terrain.value.groundM + depth
}
function fixed(value: number | null | undefined) { return value == null ? '—' : `${value.toFixed(3)} m` }

watch([isFloodGate, () => project.setupLoading], ([enabled, loading]) => {
  if (!enabled || loading || renderStatus.value !== 'idle') return
  picked.value = objectId.value
  void perform(async () => {
    const [, registered] = await Promise.all([findRun(), findSceneVersion(api, scenePath.value.sceneId,
      scenePath.value.version, lifetime.signal)])
    if (registered) {
      const cfg = await api.json<Scene>('/scenes/{sceneId}/versions/{version}', { params: scenePath.value, signal: lifetime.signal })
      await openScene(cfg, run.value?.ingest === 'ready' && run.value.resultIds.includes(resultId.value))
      publication.value = registered.state === 'published' ? 'published' : 'draft'
      return
    }
    await openScene(standingScene.value, false)
  })
}, { immediate: true })
onUnmounted(() => { lifetime.abort(); void engine.value?.dispose() })
watch(locale, () => { if (renderStatus.value === 'ready') void refreshMarker() })
watch(layers, applyLayerVisibility)
</script>

<template>
  <section class="studio" data-testid="page-P16">
    <RoleActionGuard
      v-if="isFloodGate"
      :required-roles="['project_admin']"
      action-label-zh="保存场景草稿与发布场景"
      action-label-en="saving drafts and publishing 3D scenes"
    />
    <template v-if="isFloodGate">
    <p v-if="alert" role="alert" class="alert">{{ alert }}</p>
    <div class="studio-columns viewport-layout">
      <FloatingGlassWing class="layers" :title="t('场景图层', 'Scene layers')">
        <p class="hint">{{ standingScene.sceneId }} · {{ t('版本', 'Version') }} {{ standingScene.version }}</p>
        <ElTree :data="layerTree" node-key="id" default-expand-all :expand-on-click-node="false"
          :aria-label="t('场景图层', 'Scene layers')" data-testid="p16-layer-tree">
          <template #default="{ data }: { data: LayerNode }">
            <ElCheckbox v-if="data.layer" v-model="layers[data.layer]" :disabled="!contextReady || busy || !layerAvailable(data.layer)"
              :data-testid="`p16-layer-${data.layer}`" @click.stop>{{ data.label }}</ElCheckbox>
            <span v-else :class="{ 'suite-muted': data.id === 'basemap' }">{{ data.label }}</span>
          </template>
        </ElTree>
        <SceneLayerProvenance :profile="sceneProfile" :scene="scene ?? standingScene" :manifest="sourceManifest" :terrain="flood?.terrain" />
        <p class="layer-source">{{ t('公开地形 · 工程高程基准', 'Public terrain · Engineering datum') }} {{ project.activeProject?.spatial.verticalDatum }}</p>
        <p v-if="layers.buildings" class="layer-source">© OpenStreetMap {{ t('贡献者', 'contributors') }} · ODbL</p>
        <div class="reference-meta"><small>{{ t('位置', 'Object') }}</small><b>{{ picked }}</b>
          <small>{{ t('网格版本', 'Grid version') }}</small><b>{{ standingScene.gridVersion }}</b></div>
      </FloatingGlassWing>

      <div class="is3-panel stage">
        <div class="stage-bar">
          <div class="engine-name"><MapPin :size="16" />{{ t('内置三维引擎', 'Built-in 3D engine') }}</div>
          <span class="state" data-testid="p16-compute-state">{{ computeLabel }}</span>
          <ElButton class="is3-control reset" native-type="button" :aria-expanded="showExternal" @click="showExternal = !showExternal">SUITGP</ElButton>
          <ElButton v-if="engine" class="is3-control reset" native-type="button" @click="perform(async () => { savedView = await engine!.getView() })">
            {{ t('记住视点', 'Remember viewpoint') }}
          </ElButton>
          <ElButton v-if="scene && engine" class="is3-control reset" native-type="button" @click="perform(() => engine!.restoreView(overview ?? scene!.view as SceneCameraView))">
            <RotateCcw :size="15" />{{ t('恢复视点', 'Reset view') }}
          </ElButton>
          <ElButton v-if="engine && savedView" class="is3-control reset" native-type="button"
            @click="perform(() => engine!.restoreView(savedView!))">{{ t('打开记录的视点', 'Open remembered viewpoint') }}</ElButton>
        </div>
        <p v-if="showExternal" class="view-note" role="status">{{ t('切换需要可访问的已授权 SUITGP 工程。当前使用内置三维查看。', 'Switching requires an accessible authorized SUITGP project. The built-in viewer is active.') }}</p>
        <div class="viewport" data-testid="p16-viewport" :class="{ busy }"
          :data-geography="geography.status" :data-buildings="geography.buildings">
          <div ref="host" class="scene-host"></div>
          <ShatinSceneControls :geography="geography" :ready="contextReady"
            @local="overview && engine?.restoreView(overview)" @earth="engine?.viewEarth()" @retry="retryContext" />
          <div v-if="renderStatus !== 'ready'" class="viewport-status">
            {{ renderStatus === 'loading' ? t('正在加载模型和网格…', 'Loading model and grid…')
              : renderStatus === 'unavailable' ? t('三维加载未完成。可以重试加载。', 'Could not load the 3D view. Retry loading it.')
                : t('完成计算并接收成果后，保存草稿加载场景。', 'Collect the results and save a draft to load the scene.') }}
          </div>
          <div v-if="renderStatus === 'ready' && times[active]" class="view-label">{{ objectId }} · {{ times[active].label }}</div>
        </div>
        <div v-if="sourceManifest" class="timebar" :aria-label="t('切换计算帧', 'Switch simulation frame')">
          <ElButton v-for="(time, index) in times" :key="time.source" class="is3-control" :class="{ primary: active === index }" native-type="button"
            :disabled="busy || !availableFrames.has(time.instant)" :aria-pressed="resultsReady && active === index" @click="chooseFrame(index)">{{ time.label }}</ElButton>
        </div>
      </div>

      <FloatingGlassWing class="review" side="right" :title="t('同点核值', 'Verification at one point')">
        <p class="hint">{{ objectId }} · {{ standingScene.view.crs }}</p>
        <p class="status-line" aria-live="polite" data-testid="p16-publish-state">
          {{ publication === 'published' ? t('场景已发布', 'Scene published')
            : missingFrames.length ? t('缺少源帧', 'Missing source frames') + ' · ' + missingFrames.map(frame => frame.label).join('、')
              : verification?.runState.display === 'ready' ? t('全部源帧已核对，可以发布', 'All source frames verified. Ready to publish.')
              : verification?.outcome === 'mismatch' ? t('读数与成果不一致，无法发布。', 'Readings differ from the result. Publishing is locked.')
                : verification?.outcome === 'unmapped' ? t('核值点无法映射到成果网格。', 'The verification point cannot be mapped to the result grid.')
                  : t('同一位置的全部源帧核对通过后可发布。', 'Verify all source frames at the same point before publishing.') }}
        </p>
        <div class="check-data" v-if="terrain">
          <div class="check-key"><span>{{ t('地面高程', 'Ground elevation') }}</span><b>{{ fixed(terrain.groundM) }}</b></div>
          <div class="check-key"><span>{{ t('门槛高程', 'Sill elevation') }}</span><b>{{ fixed(terrain.sillM) }}</b></div>
          <div v-for="time in times" :key="time.source" class="frame-value" :data-testid="`p16-frame-${time.label.replace(':', '')}`">
            <strong>{{ time.label }}</strong>
            <div><span>{{ t('模拟净水深', 'Simulated depth') }}</span><b>{{ fixed(displayed[time.source]?.value) }}</b></div>
            <div><span>{{ t('实测净水深', 'Observed depth') }}</span><b>{{ fixed(observations[time.source]) }}</b></div>
            <div><span>{{ t('入口外水位', 'Outside water level') }}</span><b>{{ fixed(waterLevel(time.source)) }}</b></div>
            <div v-if="waterLevel(time.source) != null"><span>{{ t('越槛高度', 'Depth above sill') }}</span>
              <b>{{ fixed(Math.max(0, waterLevel(time.source)! - terrain.sillM)) }}</b></div>
          </div>
        </div>
        <div class="review-actions">
          <label v-if="resultsReady" class="manual-reading">
            {{ times[active].label }} · {{ t('人工读数', 'Manual reading') }} ({{ sourceManifest?.unit }})
            <ElInput :model-value="manualDepth" data-testid="p16-override-depth" type="number" step="0.001"
              :disabled="busy || !canVerify || publication === 'published'" @update:model-value="(value: string) => manualDepth = value === '' ? '' : Number(value)" />
          </label>
          <ElButton class="is3-control" native-type="button" data-testid="p16-start" :disabled="busy || !canStart || run?.compute === 'succeeded'" @click="perform(startRun)">
            <Play :size="15" />{{ sourcePlan?.body.serviceId === 'FILE-REPLAY' ? t('提交复演', 'Submit replay') : t('开始计算', 'Start simulation') }}
          </ElButton>
          <ElButton class="is3-control" native-type="button" data-testid="p16-collect" :disabled="busy || !canCollect" @click="perform(collect)">{{ t('接收成果', 'Collect results') }}</ElButton>
          <ElButton class="is3-control" native-type="button" data-testid="p16-save" :disabled="busy || !canEdit || run?.ingest !== 'ready' || resultsReady" @click="perform(saveDraft)">{{ t('保存场景草稿', 'Save scene draft') }}</ElButton>
          <ElButton class="is3-control" native-type="button" data-testid="p16-verify"
            :disabled="busy || !canVerify || !resultsReady || !showRaster || missingFrames.length > 0" @click="perform(verifyFrames)">
            <Check :size="15" />{{ t(`核对全部 ${times.length} 帧`, `Verify all ${times.length} frames`) }}
          </ElButton>
          <ElButton type="primary" class="is3-control primary" native-type="button" data-testid="p16-publish" :disabled="busy || !canPublish" @click="perform(publish)">{{ t('发布场景', 'Publish scene') }}</ElButton>
        </div>
        <FacilityZoneMappingPanel v-if="sceneProfile.surveyedFacility?.replay" :facility="sceneProfile.surveyedFacility" />
      </FloatingGlassWing>
    </div>
    <section v-if="resultsReady" class="is3-panel compare" data-testid="p16-comparison">
      <h2>{{ t('同点源帧对照', 'Source frames at the same grid point') }}</h2>
      <article v-for="time in times" :key="time.source" class="compare-card">
        <strong>{{ time.label }} · {{ objectId }}</strong>
        <div v-if="comparison[time.source]" class="compare-grid" aria-hidden="true">
          <span v-for="(color, index) in previewCells(time.source)" :key="index"
            :class="{ 'compare-center': index === 40 }" :style="{ backgroundColor: color }"></span>
        </div>
        <div>{{ t('模拟净水深', 'Simulated depth') }} <b>{{ fixed(displayed[time.source]?.value) }}</b></div>
        <div>{{ t('实测净水深', 'Observed depth') }} <b>{{ fixed(observations[time.source]) }}</b></div>
      </article>
    </section>
    <section v-if="resultsReady && lastFrame && probes.length" class="is3-panel probe-panel">
      <div class="probe-head"><h2>{{ lastFrame.label }} {{ t('网格边界抽检', 'Grid-boundary spot check') }}</h2>
        <ElButton class="is3-control" native-type="button" data-testid="p16-check-probes" :disabled="busy || !comparison[lastFrame.source]" @click="perform(checkProbes)">
          {{ t(`抽检 ${probes.length} 个坐标`, `Check ${probes.length} coordinates`) }}</ElButton></div>
      <p v-if="probeResults.length" class="hint">
        {{ t('横纵坐标按 ASC 左上角换算，行列从 1 开始。', 'Coordinates use the ASC upper-left corner and one-based indices.') }}
      </p>
      <ElTable v-if="probeResults.length" :data="probeResults" row-class-name="p16-probe-value" size="small">
        <ElTableColumn label="E / N (m)">
          <template #default="{ $index }">{{ probes[$index].e }}, {{ probes[$index].n }}</template>
        </ElTableColumn>
        <ElTableColumn :label="t('整幅行列', 'Full raster')">
          <template #default="{ row }">{{ row.full.row }}, {{ row.full.col }}</template>
        </ElTableColumn>
        <ElTableColumn :label="t('分块行列', 'Tile')">
          <template #default="{ row }">{{ row.tile ? `${row.tile.row}, ${row.tile.col}` : '—' }}</template>
        </ElTableColumn>
        <ElTableColumn :label="t('成果读数', 'Sampled result')" min-width="150">
          <template #default="{ row }">
            {{ row.sample.quality === 'noData' ? t('NoData（掩膜值 -9999）', 'NoData (mask -9999)')
              : row.sample.displayValue === 0 ? t('0.000 m（有效干格）', '0.000 m (valid dry cell)') : fixed(row.sample.displayValue) }}
          </template>
        </ElTableColumn>
        <ElTableColumn :label="t('原值对照', 'Source comparison')">
          <template #default="{ row }">
            {{ row.full.value === row.sample.displayValue && (row.full.value !== null || row.sample.quality === 'noData')
              ? t('一致', 'Matches') : t('不一致', 'Differs') }}
          </template>
        </ElTableColumn>
      </ElTable>
    </section>
    </template>
    <SpatialSceneStudio v-else-if="isSpatialLayers" :key="'sp-' + project.currentProjectId" />
    <CompositeSceneStudio v-else :key="project.currentProjectId" :profile="sceneProfile" />
  </section>
</template>

<style scoped>
.studio { height: 100%; min-height: 390px; }
.hint { color: var(--muted); margin: 0 0 10px; }
.state { padding: 5px 9px; border-radius: var(--radius); color: var(--accent); background: var(--accent-soft); white-space: nowrap; }
.studio-columns { position: relative; height: 100%; min-width: 0; min-height: 380px; }
.stage { display: flex; flex-direction: column; height: 100%; width: 100%; min-width: 0; }
.layers, .review { inset-block-start: 56px; max-height: calc(100% - 68px); }
h2, .engine-name { font-size: var(--type-panel); margin: 0 0 8px; display: flex; align-items: center; gap: 7px; }
.layer-source { color: var(--muted); font-size: 12px; margin: 7px 0 0; }
.reference-meta { display: grid; gap: 4px; padding-top: 9px; }
.reference-meta small { color: var(--muted); }
.stage-bar, .timebar { display: flex; min-height: 46px; align-items: center; justify-content: space-between; gap: 8px; padding: 6px 12px; }
.engine-name { margin: 0; font-size: 13px; color: var(--accent); }
.reset { min-height: 30px; font-size: 12px; }
.viewport { position: relative; flex: 1; min-height: 285px; background: #10202d; overflow: hidden; }
.scene-host { position: absolute; inset: 0; }
.viewport.busy .scene-host { pointer-events: none; }
.viewport-status, .view-label { position: absolute; background: #152535; color: #e8f0f6; border-radius: 6px; }
.viewport-status { inset: auto 12% 46%; padding: 10px 15px; text-align: center; }
.view-label { bottom: 12px; right: 12px; padding: 5px 9px; }
.timebar { justify-content: flex-start; flex: none; max-width: 100%; overflow-x: auto; color: var(--muted); font-size: var(--type-meta); }
.timebar .is3-control { flex: none; min-height: 32px; margin-inline: 0; }
.check-data { min-width: 0; overflow-x: auto; }
.frame-value { margin: 9px 0; border: 1px solid var(--line); border-radius: 6px; padding: 7px 9px; }
.frame-value strong { color: var(--accent); }
.frame-value div, .check-key { display: flex; justify-content: space-between; align-items: baseline; gap: 5px; color: var(--muted); font-size: 12px; }
.frame-value b, .check-key b { color: var(--text); white-space: nowrap; font-variant-numeric: tabular-nums; }
.review-actions { display: grid; gap: 7px; padding-top: 4px; }
.status-line { color: var(--accent); margin: 0 0 8px; font-size: var(--type-meta); overflow-wrap: anywhere; }
.alert { color: var(--danger); border: 1px solid var(--line); border-radius: 6px; padding: 9px; }
.stage-bar { flex-wrap: wrap; justify-content: flex-start; }
.stage-bar .engine-name { margin-right: auto; }
.view-note { color: var(--muted); padding: 0 12px; }
.compare { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 220px), 1fr)); gap: 8px; padding: 10px; margin-top: var(--gap); }
.compare h2 { grid-column: 1 / -1; margin: 0; font-size: 13px; }
.compare-card { border: 1px solid var(--line); border-radius: 6px; padding: 8px; display: grid; gap: 6px; font-size: 12px; }
.compare-card div { color: var(--muted); }
.compare-card b { color: var(--text); margin-left: 4px; }
.compare-grid { display: grid; min-height: 90px; grid-template-columns: repeat(9, 1fr); grid-template-rows: repeat(9, 1fr); background: #10202d; border-radius: 4px; }
.compare-center { outline: 2px solid white; outline-offset: -1px; }
.manual-reading { font-size: 12px; color: var(--muted); display: grid; gap: 5px; }
.manual-reading input { width: 100%; }
.probe-panel { margin-top: var(--gap); padding: 14px; overflow: auto; }
.probe-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; }
.probe-panel table { width: 100%; border-collapse: collapse; font-variant-numeric: tabular-nums; }
.probe-panel caption { text-align: start; color: var(--muted); padding: 8px 0; }
.probe-panel :is(td, th) { text-align: start; padding: 7px; border-top: 1px solid var(--line); }

@media (max-width: 760px) { .layers, .review { max-height: none; } }
</style>
