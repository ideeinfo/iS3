<script setup lang="ts">
import ViewportTable from '../components/ViewportTable.vue'
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { Box, Pause, Play, SlidersHorizontal } from 'lucide-vue-next'
import { useWorkbench } from '../workbench/context'
import { domains, routes } from '../router/routes'
import { readAsciiGrid, rasterTexture } from '../adapters/rasterGrid'
import type { RasterFrame } from '../adapters/SceneEngineAdapter'
import type { components } from '../generated/platform.openapi'
import { useClientList } from '../workbench/useClientList'
import InteractivePreviewCanvas from '../components/InteractivePreviewCanvas.vue'
import { geographicAssets, checkGeographicScene, geographicOutlinePaths, type GeographicScene } from '../views/scenes/geographicScene'
import { evaluateColorRules } from '../views/scenes/modelNormalization'
import { projectSceneProfile } from '../views/scenes/sceneProfiles'
import { buildFloodReplay, type ShatinFloodReplayFrame } from '../views/scenes/shatinFloodReplay'
import { readFloodScene, type Elevation } from '../views/scenes/floodScene'
import type { Scene } from '../views/tasks/analysisWorkflow'
import Flood3dViewport from '../views/scenes/Flood3dViewport.vue'
import OfficialFbxViewport, { type ViewportCameraState } from '../views/scenes/OfficialFbxViewport.vue'

type ListedObject = components['schemas']['ListedObject']
type Manifest = components['schemas']['Manifest']
type Sample = components['schemas']['Sample']
type AssetRef = components['schemas']['AssetRef']
type TimeSeriesFrame = [time: string, value: number | null]

function readTimeSeries(source: { frames?: unknown } | null): TimeSeriesFrame[] {
  const frames = source?.frames
  if (!Array.isArray(frames) || !frames.every((row): row is TimeSeriesFrame =>
    Array.isArray(row) && row.length === 2
    && typeof row[0] === 'string' && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/.test(row[0])
    && Number.isFinite(Date.parse(row[0]))
    && (row[1] === null || typeof row[1] === 'number' && Number.isFinite(row[1])))) return []
  const times = frames.map(([time]) => Date.parse(time))
  if (new Set(times).size !== frames.length) return []
  return [...frames].sort(([first], [second]) => Date.parse(first) - Date.parse(second))
}

interface HomePreviewPrefs {
  defaultMode: 'lite' | '3d'
  showOrtho: boolean
  showFootprints: boolean
  showSummary: boolean
  showLegend: boolean
  showBeacons: boolean
  applyRuleColors: boolean
  layerVisibility: Record<string, boolean>
  savedCamera?: ViewportCameraState
}

const PREF_PREFIX = 'is3:home-preview-prefs:'
const DEFAULT_PREFS = (layerIds: string[]): HomePreviewPrefs => ({
  defaultMode: 'lite',
  showOrtho: true,
  showFootprints: true,
  showSummary: true,
  showLegend: true,
  showBeacons: true,
  applyRuleColors: true,
  layerVisibility: Object.fromEntries(layerIds.map(id => [id, true])),
})

function loadPrefs(projectId: string, layerIds: string[]): HomePreviewPrefs {
  const base = DEFAULT_PREFS(layerIds)
  try {
    const raw = localStorage.getItem(PREF_PREFIX + projectId)
    if (!raw) return base
    const parsed = JSON.parse(raw) as Partial<HomePreviewPrefs>
    return {
      ...base,
      ...parsed,
      layerVisibility: { ...base.layerVisibility, ...(parsed.layerVisibility ?? {}) },
    }
  } catch {
    return base
  }
}

function savePrefs(projectId: string, prefs: HomePreviewPrefs) {
  try {
    localStorage.setItem(PREF_PREFIX + projectId, JSON.stringify(prefs))
  } catch { /* 忽略受限存储异常。 */ }
}

const { api, auth, north, project, t } = useWorkbench()
const objects = ref<ListedObject[]>([])
const tableReady = ref(false)
const canvasHost = ref<HTMLElement>()
const fbxViewport = ref<InstanceType<typeof OfficialFbxViewport>>()
const interactiveCanvas = ref<InstanceType<typeof InteractivePreviewCanvas>>()

const viewMode = ref<'lite' | '3d'>('lite')
const selectedObjectId = ref('')
const savedNotice = ref(false)
const prefs = reactive<HomePreviewPrefs>(DEFAULT_PREFS([]))

// 栅格推演状态
const replayFrames = shallowRef<ShatinFloodReplayFrame[]>([])
const replayPolicy = computed(() => project.setup?.flood?.replay)
const replayIndex = ref(replayPolicy.value?.initialIndex ?? 0)
const playing = ref(false)
const cameraMoving = ref(false)
const terrain = ref<Elevation>()
const floodScene = ref<Scene>()

// 通用地理正射 + 指标状态
const seriesIndex = ref(0)
const timeSeries = shallowRef<TimeSeriesFrame[]>([])
const geoScene = ref<GeographicScene>()
const orthoUrl = ref('')
const metricSamples = ref<Record<string, Sample>>({})
const evidenceStatus = ref<'loading' | 'ready' | 'unavailable'>('loading')

const sceneProfile = computed(() => projectSceneProfile(project))
const previewSpec = computed(() => sceneProfile.value.homePreview)
const allowed = computed(() => auth.session?.allowedRoles.includes('viewer') || auth.session?.role === 'viewer')
const spatial = computed(() => project.activeProject?.spatial)
const groups = computed(() => domains.filter(group => group.id !== 'ops').map(group => {
  const items = routes.filter(route => route.domain === group.id && (!route.requiresIotDirectory || auth.session?.iotDirectoryAvailable))
  return { ...group, items: items.length, path: items[0].path }
}))

const projectTime = computed(() => new Intl.DateTimeFormat('zh-CN', {
  timeZone: replayPolicy.value?.timeZone ?? 'UTC', hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
}))
const formatStepTime = (iso: string) => projectTime.value.format(Date.parse(iso))

const activeReplayFrame = computed(() => replayFrames.value[replayIndex.value])
const measurement = computed(() => activeReplayFrame.value?.displayValue ?? undefined)
const sampleObjectId = computed(() => project.setup?.flood?.scene.objectId)
const depthThreshold = computed(() => activeReplayFrame.value?.thresholdM.toFixed(2) ?? '')
const rasterLegend = computed(() => {
  const raster = activeReplayFrame.value?.raster
  return raster?.breaks.map((value, index) => ({ value, color: raster.colors[index + 1] })) ?? []
})
const waterLevel = computed(() => measurement.value == null || !terrain.value ? undefined : terrain.value.groundM + measurement.value)
const sillDelta = computed(() => waterLevel.value == null || !terrain.value ? undefined : waterLevel.value - terrain.value.sillM)
const pointPosition = computed(() => {
  if (!terrain.value || !activeReplayFrame.value) return {}
  const [x, y] = terrain.value.localXY
  const grid = activeReplayFrame.value.raster.grid
  return {
    left: `${100 * (x - grid.xul) / (grid.columns * grid.cellSize)}%`,
    top: `${100 * (grid.yul - y) / (grid.rows * grid.cellSize)}%`,
  }
})

const timeSeriesSteps = computed(() => {
  const times = timeSeries.value.map(([time]) => time)
  const crossesDay = new Set(times.map(time => time.slice(0, 10))).size > 1
  const timePrecision = new Set(times.map(time => time.slice(0, 16))).size < times.length ? 19 : 16
  const offsets = times.map(time => time.endsWith('Z') ? 'Z' : time.slice(-6))
  const mixedOffsets = new Set(offsets).size > 1
  return times.map((time, index) => ({
    time,
    label: [
      crossesDay ? time.slice(5, 10) : '',
      time.slice(11, timePrecision),
      mixedOffsets ? offsets[index] : '',
    ].filter(Boolean).join(' '),
  }))
})
const seriesStep = computed(() => timeSeriesSteps.value[seriesIndex.value])
const timeSeriesValue = computed(() => {
  const raw = timeSeries.value[seriesIndex.value]?.[1]
  if (raw == null) return undefined
  return raw * (previewSpec.value.timeSeriesScale ?? 1)
})

const geoWidth = 1000
const geoHeight = computed(() => geoScene.value ? geoWidth * geoScene.value.heightM / geoScene.value.widthM : 520)
const footprintPaths = computed(() => geoScene.value ? geographicOutlinePaths(geoScene.value.footprints, geoWidth, geoHeight.value) : '')

const objectIds = computed(() => sceneProfile.value.resultBinding?.objects.map(obj => String(obj.id)) ?? [])
const metricItems = computed(() => {
  const binding = sceneProfile.value.resultBinding
  if (!binding) return []
  return binding.objects.map(obj => {
    const id = String(obj.id)
    const val = metricSamples.value[id]?.displayValue
    const rule = evaluateColorRules(val, sceneProfile.value.colorRules)
    return {
      id,
      name: t(obj.zh, obj.en),
      value: val,
      formatted: val == null ? '—' : `${val.toFixed(binding.decimals)} ${binding.unit}`,
      color: rule?.color,
      rule,
    }
  })
})

const active3dColors = computed<Record<string, string | undefined>>(() => {
  if (!prefs.applyRuleColors) return {}
  return Object.fromEntries(metricItems.value.map(item => [item.id, item.color]))
})

const peakMetric = computed(() => {
  const valid = metricItems.value.filter(item => item.value != null)
  if (!valid.length) return undefined
  return valid.reduce((best, current) => (current.value! > best.value! ? current : best), valid[0])
})

const situationSummaryLine = computed(() => {
  if (previewSpec.value.mode === 'raster-grid') {
    const f = activeReplayFrame.value
    if (!f) return ''
    const areaHa = (f.floodedAreaM2 / 10_000).toFixed(2)
    const sample = [sampleObjectId.value, f.displayValue == null ? '—' : `${f.displayValue.toFixed(3)} m`].filter(Boolean).join(' ')
    const cutoff = t('深水', 'Deep') + ' ≥ ' + depthThreshold.value + ' m'
    return [formatStepTime(f.simulationTime), sample, cutoff + ' ' + areaHa + ' ha'].join(' · ')
  }
  const counts = new Map<string, { label: string; count: number }>()
  for (const item of metricItems.value) {
    if (!item.rule) continue
    const key = item.rule.color + item.rule.threshold
    const existing = counts.get(key)
    if (existing) existing.count++
    else counts.set(key, { label: t(item.rule.labelZh, item.rule.labelEn), count: 1 })
  }
  const parts: string[] = []
  if (timeSeriesValue.value != null) {
    parts.push(`${t(previewSpec.value.timeSeriesLabelZh ?? '', previewSpec.value.timeSeriesLabelEn ?? '')} ${timeSeriesValue.value.toFixed(2)} ${previewSpec.value.timeSeriesUnit ?? ''}`)
  }
  if (peakMetric.value && timeSeriesValue.value == null) {
    parts.push(`${t('峰值', 'Peak')} ${peakMetric.value.formatted} (${peakMetric.value.name})`)
  }
  for (const entry of counts.values()) {
    parts.push(`${entry.label} ×${entry.count}`)
  }
  return parts.join(' · ')
})

const hasGisMetricsContent = computed(() =>
  Boolean(geoScene.value || orthoUrl.value || timeSeries.value.length || metricItems.value.some(item => item.value != null)),
)

const modelLayersSummary = computed(() => sceneProfile.value.modelLayers.map(layer => layer.assetId).join(' + '))

const objectList = useClientList(objects, {
  text: object => [object.objectId, object.name, object.kind, kindLabel(object.kind), object.parentId],
  sortFields: {
    objectId: object => String(object.objectId),
    name: object => object.name,
    kind: object => kindLabel(object.kind),
    parentId: object => object.parentId == null ? undefined : String(object.parentId),
  },
})
const { query: objectQuery, page: objectPage, pageSize: objectPageSize, items: visibleObjects, total: matchingObjects } = objectList
const objectKey = (object: ListedObject) => String(object.objectId)

// 切换项目时同步加载该项目的快览偏好（默认方案 B：轻量模式）
watch([() => project.currentProjectId, sceneProfile], ([projectId, profile]) => {
  playing.value = false
  cameraMoving.value = false
  savedNotice.value = false
  selectedObjectId.value = profile.resultBinding?.objects[0]?.id ?? ''
  const loaded = loadPrefs(String(projectId), profile.modelLayers.map(layer => layer.id))
  Object.assign(prefs, loaded)
  viewMode.value = loaded.defaultMode
}, { immediate: true })

watch(prefs, () => {
  savePrefs(String(project.currentProjectId), {
    ...prefs,
    layerVisibility: { ...prefs.layerVisibility },
  })
}, { deep: true })

// 视点切换期间保持当前时次。
watch([playing, replayIndex, cameraMoving], ([active, index, moving], _, onCleanup) => {
  if (!active || moving || !replayFrames.value.length) return
  if (index >= replayFrames.value.length - 1) {
    playing.value = false
    return
  }
  const timer = window.setTimeout(() => { replayIndex.value = index + 1 }, 1400)
  onCleanup(() => window.clearTimeout(timer))
})

function togglePlayback() {
  const policy = replayPolicy.value
  if (!policy || !replayFrames.value.length) return
  if (playing.value) {
    playing.value = false
    return
  }
  if (replayIndex.value === 0 || replayIndex.value >= replayFrames.value.length - 1) {
    replayIndex.value = policy.initialIndex
  }
  playing.value = true
}

function selectReplayStep(index: number) {
  playing.value = false
  replayIndex.value = index
}

function toggle3dMode() {
  viewMode.value = viewMode.value === 'lite' ? '3d' : 'lite'
}

function saveCurrentCameraAsDefault() {
  const state = fbxViewport.value?.rememberView()
  if (!state) return
  prefs.savedCamera = state
  savedNotice.value = true
  window.setTimeout(() => { savedNotice.value = false }, 2200)
}

function resetAllPrefs() {
  const fresh = DEFAULT_PREFS(sceneProfile.value.modelLayers.map(layer => layer.id))
  Object.assign(prefs, fresh)
  viewMode.value = fresh.defaultMode
  interactiveCanvas.value?.resetTransform()
  fbxViewport.value?.resetView()
}

function focusHomeObject(id: string) {
  selectedObjectId.value = String(id)
  if (viewMode.value === '3d') fbxViewport.value?.focusObject(String(id))
}

watch([allowed, () => project.currentProjectId], async ([visible], _, onCleanup) => {
  objects.value = []
  tableReady.value = false
  if (!visible) return
  const request = new AbortController()
  onCleanup(() => request.abort())
  try {
    const entries = await api.json<ListedObject[]>('/objects', { signal: request.signal })
    if (!request.signal.aborted) { objects.value = entries; tableReady.value = true }
  } catch { /* 数据区显示当前不可读取状态。 */ }
}, { immediate: true })

watch([() => project.setup, allowed, () => project.currentProjectId, () => project.setupLoading], async ([setup, visible, projectId, loading], _, onCleanup) => {
  const profile = projectSceneProfile({ setup })
  replayFrames.value = []
  terrain.value = undefined
  floodScene.value = undefined
  timeSeries.value = []
  seriesIndex.value = 0
  geoScene.value = undefined
  metricSamples.value = {}
  let createdUrl = ''
  orthoUrl.value = ''
  if (!visible || loading) { evidenceStatus.value = loading ? 'loading' : 'unavailable'; return }
  evidenceStatus.value = 'loading'
  const request = new AbortController()
  onCleanup(() => {
    request.abort()
    if (createdUrl) URL.revokeObjectURL(createdUrl)
  })
  try {
    if (profile.homePreview.mode === 'raster-grid') {
      const settings = setup?.flood
      if (!settings?.replay) throw new Error('缺少工程洪水回放配置')
      const timeRange = settings.times
      let files: (AssetRef | undefined)[] | undefined = settings.sourceFrames
      if (!files) {
        const manifest = await api.json<Manifest>('/results/{resultId}/manifest', {
          params: { resultId: settings.resultId }, signal: request.signal,
        })
        files = timeRange.map(time => manifest.files.find(item => Date.parse(item.simulationTime) === Date.parse(time))?.file)
      }
      const frame = async (i: number) => {
        const entry = files[i]
        if (!entry) throw new Error('成果缺少时次')
        return (await api.readFile(entry, request.signal)).text()
      }
      const [frames, elevations] = await Promise.all([
        Promise.all(timeRange.map((_,i) => frame(i))), api.readFile(settings.terrain, request.signal).then(res => res.json() as Promise<Elevation>),
      ])
      if (request.signal.aborted) return
      const makeRaster = (ascii: string): RasterFrame => ({
        kind: 'raster',
        grid: readAsciiGrid(ascii),
        elevation: elevations.groundM,
        breaks: settings.scene.breaksM,
        colors: settings.scene.colorRamp,
      })
      terrain.value = elevations
      replayFrames.value = buildFloodReplay(frames.map(makeRaster), timeRange, elevations.localXY, settings.replay)
      replayIndex.value = settings.replay.initialIndex
      evidenceStatus.value = 'ready'
      return
    }

    const map = geographicAssets(setup)
    const gisTask = map ? Promise.all([
      api.readFile(map.scene, request.signal).then(res => res.json() as Promise<GeographicScene>),
      api.readFile(map.image, request.signal).then(res => res.arrayBuffer()),
    ]).then(([manifest, photoBytes]) => {
      if (request.signal.aborted) return
      geoScene.value = checkGeographicScene(manifest, String(projectId))
      createdUrl = URL.createObjectURL(new Blob([photoBytes], { type: 'image/webp' }))
      orthoUrl.value = createdUrl
    }).catch(() => {}) : Promise.resolve()

    const tsAsset = setup?.profile.homePreview.timeSeriesAsset
    const tsTask = tsAsset
      ? api.readFile(tsAsset, request.signal).then(res => res.json()).then(data => {
        if (request.signal.aborted) return
        const frames = readTimeSeries(data)
        seriesIndex.value = Math.max(0, frames.length - 1)
        timeSeries.value = frames
      }).catch(() => {})
      : Promise.resolve()

    const binding = profile.resultBinding
    const resultTask = binding
      ? api.json<Manifest>('/results/{resultId}/manifest', {
        params: { resultId: binding.resultId }, signal: request.signal,
      }).then(async currentManifest => {
        const simulationTime = currentManifest.files[0]?.simulationTime
        if (!simulationTime || request.signal.aborted) return
        const records = await Promise.all(
          binding.objects.map(obj => api.json<Sample>('/results/{resultId}/values', {
            params: { resultId: currentManifest.resultId },
            query: { objectId: String(obj.id), simulationTime, gridVersion: currentManifest.gridVersion },
            signal: request.signal,
          }).catch(() => undefined)),
        )
        if (request.signal.aborted) return
        const valid = records.filter((row): row is Sample => Boolean(row))
        metricSamples.value = Object.fromEntries(valid.map(row => [String(row.objectId), row]))
      }).catch(() => {})
      : Promise.resolve()

    await Promise.all([gisTask, tsTask, resultTask])
    if (request.signal.aborted) return
    evidenceStatus.value = hasGisMetricsContent.value ? 'ready' : 'unavailable'
  } catch {
    if (!request.signal.aborted) evidenceStatus.value = 'unavailable'
  }
}, { immediate: true })

watch([viewMode, sceneProfile, allowed], async ([mode, profile, visible], _, onCleanup) => {
  if (mode !== '3d' || !visible || profile.studioMode !== 'cesium-flood-gate' || floodScene.value) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  try {
    const settings = project.setup?.flood
    if (!settings) return
    const config = await readFloodScene(api, controller.signal, settings)
    if (!controller.signal.aborted) floodScene.value = config
  } catch { /* 三维不可用时回退轻量视图提示。 */ }
})

// 同步渲染当前帧的轻量水深栅格
watch([activeReplayFrame, canvasHost, viewMode], ([frame, target, mode]) => {
  if (!frame || !target || mode !== 'lite') return
  const canvas = rasterTexture(frame.raster)
  canvas.setAttribute('aria-label', t('经校验的水深栅格', 'Verified depth grid'))
  canvas.setAttribute('role', 'img')
  target.replaceChildren(canvas)
}, { flush: 'post' })

onBeforeUnmount(() => { playing.value = false })

function kindLabel(kind: string) {
  const labels: Record<string, [string, string]> = {
    area: ['区域', 'Area'], facility: ['设施', 'Facility'], entrance: ['入口', 'Entrance'],
    point: ['测点', 'Sensor'], component: ['构件', 'Component'],
  }
  return labels[kind] ? t(...labels[kind]) : kind
}
</script>

<template>
  <div class="workspace-home">
    <Teleport defer to="#is3-page-actions">
      <RouterLink to="/scenes/cockpit"><ElButton type="primary" size="small">{{ t('进入综合态势驾驶舱', 'Open Situation Cockpit') }}</ElButton></RouterLink>
    </Teleport>
    <div class="home-statistics">
      <ElCard shadow="never">
        <div class="stat-label">{{ t('当前工程项目', 'Current project') }}<ElTag size="small" type="success">{{ project.currentProjectId }}</ElTag></div>
        <strong>{{ project.projectName }}</strong>
        <small v-if="spatial">{{ spatial.originLon.toFixed(4) }}° E, {{ spatial.originLat.toFixed(4) }}° N</small>
      </ElCard>
      <ElCard shadow="never">
        <div class="stat-label">{{ t('纳管工程对象', 'Registered objects') }}<ElTag v-if="spatial" size="small">{{ spatial.localCrs }}</ElTag></div>
        <strong class="home-numeric">{{ tableReady ? objects.length : '—' }}</strong>
        <small>{{ t('按当前项目权限读取', 'Filtered by project permissions') }}</small>
      </ElCard>
      <ElCard shadow="never">
        <div class="stat-label">{{ t(previewSpec.kpiTitleZh, previewSpec.kpiTitleEn) }}</div>
        <template v-if="previewSpec.mode === 'raster-grid'">
          <strong class="home-numeric">{{ waterLevel == null ? '—' : waterLevel.toFixed(3) + ' m' }}</strong>
          <small v-if="sillDelta != null && activeReplayFrame">{{ formatStepTime(activeReplayFrame.simulationTime) }} ·
            {{ sillDelta > 0 ? t('越槛', 'Above sill') + ' +' + sillDelta.toFixed(3) + ' m'
              : t('未越槛', 'Below sill') }}</small>
        </template>
        <template v-else-if="previewSpec.timeSeriesAsset">
          <strong class="home-numeric">{{ timeSeriesValue == null ? '—' : `${timeSeriesValue.toFixed(2)} ${previewSpec.timeSeriesUnit ?? ''}` }}</strong>
          <small v-if="seriesStep">{{ seriesStep.label }} · {{ t(previewSpec.timeSeriesLabelZh ?? '', previewSpec.timeSeriesLabelEn ?? '') }}</small>
        </template>
        <template v-else-if="peakMetric">
          <strong class="home-numeric">{{ peakMetric.formatted }}</strong>
          <small>{{ peakMetric.name }} ({{ peakMetric.id }})
            <template v-if="peakMetric.rule"> · {{ t(peakMetric.rule.labelZh, peakMetric.rule.labelEn) }}</template>
          </small>
        </template>
        <template v-else>
          <strong>{{ spatial?.verticalDatum ?? '—' }}</strong>
          <small>{{ spatial?.localCrs ?? '' }}</small>
        </template>
      </ElCard>
      <ElCard shadow="never">
        <div class="stat-label">{{ t('采集与计算服务', 'Acquisition & compute') }}</div>
        <strong>{{ north.runId || t('计算与成果', 'Runs & results') }}</strong>
        <RouterLink to="/tasks/runs">{{ t('查看任务', 'View tasks') }}</RouterLink>
      </ElCard>
    </div>

    <div class="home-columns">
      <div class="detail-column">
        <ElCard shadow="never">
          <template #header>
            <div class="tool-row">
              <strong>{{ t('工程空间态势快览', 'Spatial situation preview') }}</strong>
              <ElButton v-if="allowed" size="small" :type="viewMode === 'lite' ? 'primary' : 'default'"
                data-testid="home-toggle-3d" @click="toggle3dMode">
                <Box :size="14" style="margin-inline-end: 4px" aria-hidden="true" />
                {{ viewMode === 'lite' ? t('开启三维交互', 'Enable 3D view') : t('返回轻量视图', 'Back to light view') }}
              </ElButton>
              <ElPopover v-if="allowed" placement="bottom-end" :width="276" trigger="click">
                <template #reference>
                  <ElButton size="small" data-testid="home-preview-config">
                    <SlidersHorizontal :size="14" style="margin-inline-end: 4px" aria-hidden="true" />
                    {{ t('快览配置', 'Configure') }}
                  </ElButton>
                </template>
                <div class="home-prefs-panel" data-testid="home-preview-config-panel">
                  <div class="pref-section">
                    <span class="pref-title">{{ t('默认打开模式（按当前项目保存）', 'Default mode (saved per project)') }}</span>
                    <ElRadioGroup v-model="prefs.defaultMode" size="small">
                      <ElRadioButton value="lite">{{ t('轻量二维', 'Light 2D') }}</ElRadioButton>
                      <ElRadioButton value="3d">{{ t('自动三维', 'Auto 3D') }}</ElRadioButton>
                    </ElRadioGroup>
                  </div>
                  <div class="pref-section">
                    <span class="pref-title">{{ t('GIS 底图与快览叠加层', 'GIS basemap & overlays') }}</span>
                    <label class="pref-switch"><span>{{ t('业务态势摘要卡', 'Situation summary') }}</span><ElSwitch v-model="prefs.showSummary" size="small" /></label>
                    <label class="pref-switch"><span>{{ t('规则色标图例', 'Color rule legend') }}</span><ElSwitch v-model="prefs.showLegend" size="small" /></label>
                    <template v-if="previewSpec.mode === 'gis-metrics'">
                      <label class="pref-switch"><span>{{ t('GIS 正射影像底图（2D/3D）', 'GIS orthophoto basemap (2D/3D)') }}</span><ElSwitch v-model="prefs.showOrtho" size="small" data-testid="home-pref-ortho" /></label>
                      <label class="pref-switch"><span>{{ t('工程矢量轮廓（2D/3D）', 'Vector footprints (2D/3D)') }}</span><ElSwitch v-model="prefs.showFootprints" size="small" data-testid="home-pref-footprints" /></label>
                    </template>
                  </div>
                  <div v-if="sceneProfile.studioMode === 'composite-model-studio'" class="pref-section">
                    <span class="pref-title">{{ t('三维图层与视角', '3D layers & viewpoint') }}</span>
                    <label v-for="layer in sceneProfile.modelLayers" :key="layer.id" class="pref-switch">
                      <span>{{ t(layer.labelZh, layer.labelEn) }}</span>
                      <ElSwitch v-model="prefs.layerVisibility[layer.id]" size="small" />
                    </label>
                    <label class="pref-switch"><span>{{ t('三维标注标柱', '3D sensor beacons') }}</span><ElSwitch v-model="prefs.showBeacons" size="small" /></label>
                    <label class="pref-switch"><span>{{ t('成果规则着色', 'Result rule coloring') }}</span><ElSwitch v-model="prefs.applyRuleColors" size="small" /></label>
                    <div class="pref-actions">
                      <ElButton size="small" type="primary" :disabled="viewMode !== '3d'" @click="saveCurrentCameraAsDefault">
                        {{ savedNotice ? t('已保存视角', 'View saved') : t('设为首页默认视角', 'Save default view') }}
                      </ElButton>
                      <ElButton size="small" @click="resetAllPrefs">{{ t('重置', 'Reset') }}</ElButton>
                    </div>
                  </div>
                  <div v-else class="pref-actions">
                    <ElButton size="small" @click="resetAllPrefs">{{ t('恢复默认配置', 'Reset defaults') }}</ElButton>
                  </div>
                </div>
              </ElPopover>
              <RouterLink to="/scenes/studio"><ElButton size="small">{{ t('场景核值发布', 'Verify and publish scene') }}</ElButton></RouterLink>
            </div>
          </template>

          <!-- 栅格推演时间轴 -->
          <div v-if="previewSpec.mode === 'raster-grid' && replayFrames.length && allowed" class="home-timeline" data-testid="home-replay-bar">
            <ElButton size="small" type="primary" data-testid="home-replay-play" @click="togglePlayback">
              <Pause v-if="playing" :size="13" aria-hidden="true" /><Play v-else :size="13" aria-hidden="true" />
              {{ playing ? t('暂停', 'Pause') : t('播放', 'Play') }}
            </ElButton>
            <div class="timeline-steps" role="group" :aria-label="t('模拟时次', 'Simulation steps')">
              <ElButton v-for="(item, idx) in replayFrames" :key="item.simulationTime" size="small"
                :type="idx === replayIndex ? 'primary' : 'default'" :aria-pressed="idx === replayIndex"
                @click="selectReplayStep(idx)">{{ formatStepTime(item.simulationTime) }}</ElButton>
            </div>
            <ElTag v-if="activeReplayFrame" size="small" :type="activeReplayFrame.extrapolated ? 'primary' : 'info'" effect="plain">
              {{ t('深水', 'Deep') }} ≥ {{ depthThreshold }} m
              {{ (activeReplayFrame.floodedAreaM2 / 10_000).toFixed(2) }} ha
            </ElTag>
          </div>
          <div v-else-if="previewSpec.mode === 'gis-metrics' && previewSpec.timeSeriesAsset && allowed"
            class="home-timeline" data-testid="home-series-timeline">
            <div v-if="timeSeriesSteps.length" class="timeline-steps timeline-series" role="group" :aria-label="t('时序时刻', 'Time series timestamps')">
              <ElButton v-for="(step, index) in timeSeriesSteps" :key="step.time" size="small" :title="step.time"
                :type="index === seriesIndex ? 'primary' : 'default'" :aria-pressed="index === seriesIndex"
                @click="seriesIndex = index">{{ step.label }}</ElButton>
            </div>
            <span v-else class="timeline-caption" role="status">{{ evidenceStatus === 'loading'
              ? t('正在读取受控数据…', 'Reading controlled data…')
              : t('时序数据不可用。', 'Time series unavailable.') }}</span>
            <span class="timeline-caption">{{ t(sceneProfile.sceneTitleZh, sceneProfile.sceneTitleEn) }} · {{ modelLayersSummary }}</span>
          </div>

          <!-- 模式 A：原地交互式三维视口（用户点击「开启三维交互」或偏好设为自动三维时挂载） -->
          <div v-if="viewMode === '3d' && allowed" class="overview-map overview-3d" data-testid="home-spatial-preview" data-mode="3d">
            <Flood3dViewport
              v-if="sceneProfile.studioMode === 'cesium-flood-gate' && floodScene && terrain && activeReplayFrame"
              :scene="floodScene"
              :elevation="terrain"
              :frame="activeReplayFrame"
              :highlight="true"
              :playing="playing"
              @camera-motion="cameraMoving = $event"
              @earth-overview="playing = false"
            />
            <OfficialFbxViewport
              v-else-if="sceneProfile.studioMode === 'composite-model-studio'"
              ref="fbxViewport"
              :key="`home-3d-${project.currentProjectId}`"
              immersive
              enable-gis-basemap
              viewport-id="home-3d-viewport"
              :layers="sceneProfile.modelLayers"
              :layer-visibility="prefs.layerVisibility"
              :show-beacons="prefs.showBeacons"
              :show-gis-basemap="prefs.showOrtho"
              :show-gis-footprints="prefs.showFootprints"
              :gis-placement="sceneProfile.gisPlacement"
              :allowed-ids="objectIds"
              :colors="active3dColors"
              :selected="selectedObjectId"
              :view-angle="0"
              :camera-direction="sceneProfile.cameraDirection"
              :initial-camera-state="prefs.savedCamera"
              :pick-labels="objectIds"
              @pick="focusHomeObject"
            />
            <ElEmpty v-else class="home-empty" :image-size="40" :description="t('正在准备三维场景数据…', 'Preparing 3D scene data…')" />
          </div>

          <!-- 轻量栅格推演快览 -->
          <div v-else-if="previewSpec.mode === 'raster-grid' && activeReplayFrame" class="overview-map"
            data-testid="home-spatial-preview" data-mode="raster-grid">
            <InteractivePreviewCanvas ref="interactiveCanvas">
              <div ref="canvasHost" class="overview-canvas"></div>
              <span v-if="sampleObjectId && measurement != null" class="overview-marker" :style="pointPosition">
                <span class="overview-point"></span> {{ sampleObjectId }} · {{ measurement.toFixed(3) }} m
              </span>
              <template #overlay>
                <div v-if="prefs.showSummary" class="situation-summary preview-no-drag" data-testid="home-situation-summary">
                  <strong>{{ t(sceneProfile.sceneTitleZh, sceneProfile.sceneTitleEn) }}</strong>
                  <span>{{ situationSummaryLine }}</span>
                </div>
                <div v-if="prefs.showLegend && rasterLegend.length" class="preview-legend-bar preview-no-drag" data-testid="home-raster-legend">
                  <span>{{ t('水深 (m)', 'Depth (m)') }}</span>
                  <span v-for="entry in rasterLegend" :key="entry.value" class="legend-chip">
                    <i :style="{ background: entry.color }"></i>{{ entry.value.toFixed(2) }}
                  </span>
                </div>
              </template>
            </InteractivePreviewCanvas>
          </div>

          <!-- 模式 B2：轻量可平移/滚轮缩放的正射影像 + 业务态势语义快览（桥梁、四平路及未来任意新场景） -->
          <div v-else-if="previewSpec.mode === 'gis-metrics' && hasGisMetricsContent" class="overview-map gis-overview"
            data-testid="home-spatial-preview" data-mode="gis-metrics">
            <InteractivePreviewCanvas ref="interactiveCanvas">
              <svg v-if="geoScene" class="gis-backdrop" :viewBox="`0 0 ${geoWidth} ${geoHeight}`" preserveAspectRatio="xMidYMid slice"
                role="img" :aria-label="t('项目区域真实正射影像与态势快览', 'Project orthophoto and spatial preview')">
                <image v-if="orthoUrl && prefs.showOrtho" :href="orthoUrl" :width="geoWidth" :height="geoHeight" preserveAspectRatio="none" />
                <path v-if="footprintPaths && prefs.showFootprints" :d="footprintPaths" class="gis-footprint" fill-rule="evenodd" />
                <circle :cx="geoScene.origin[0] * geoWidth" :cy="geoScene.origin[1] * geoHeight" r="6" class="gis-origin" />
              </svg>
              <template #overlay>
                <div v-if="prefs.showSummary" class="situation-summary preview-no-drag" data-testid="home-situation-summary">
                  <strong>{{ t(sceneProfile.sceneTitleZh, sceneProfile.sceneTitleEn) }}</strong>
                  <span>{{ situationSummaryLine }}</span>
                </div>
                <div class="gis-overlay-bar preview-no-drag">
                  <span v-if="timeSeriesValue != null" class="metric-chip">
                    <strong>{{ t(previewSpec.timeSeriesLabelZh ?? '', previewSpec.timeSeriesLabelEn ?? '') }}</strong>
                    <span>{{ timeSeriesValue.toFixed(2) }} {{ previewSpec.timeSeriesUnit }}</span>
                  </span>
                  <button v-for="item in metricItems" :key="item.id" type="button" class="metric-chip metric-chip-btn"
                    :class="{ active: selectedObjectId === item.id }" @click="focusHomeObject(item.id)">
                    <i class="metric-swatch" :style="{ background: item.color || 'var(--accent)' }"></i>
                    <strong>{{ item.id }}</strong>
                    <span v-if="item.name !== item.id" class="metric-name">{{ item.name }}</span>
                    <span class="metric-val">{{ item.formatted }}</span>
                  </button>
                  <template v-if="prefs.showLegend && sceneProfile.colorRules.length">
                    <span class="legend-divider">|</span>
                    <span v-for="rule in sceneProfile.colorRules" :key="rule.color + rule.threshold" class="legend-chip">
                      <i :style="{ background: rule.color }"></i>{{ t(rule.labelZh, rule.labelEn) }}
                    </span>
                  </template>
                </div>
              </template>
            </InteractivePreviewCanvas>
          </div>
          <ElEmpty v-else class="home-empty" :image-size="40" :description="evidenceStatus === 'loading'
            ? t('正在读取受控数据…', 'Reading controlled data…')
            : t('可在驾驶舱查看当前项目的可用成果。', 'Open the cockpit to view available project results.')" />

          <div v-if="spatial" class="coordinate-footer">
            {{ spatial.localCrs }} · {{ spatial.originLon.toFixed(4) }}° E, {{ spatial.originLat.toFixed(4) }}° N
            <span v-if="spatial.cellSizeM"> · {{ spatial.cellSizeM }} m</span>
            <span v-if="viewMode === 'lite'"> · {{ t('轻量交互模式（点击「开启三维交互」原地切换可旋转 3D）', 'Light interactive mode (click Enable 3D view to orbit in 3D)') }}</span>
            <span v-else> · {{ t('三维交互模式（左键旋转 · 右键平移 · 滚轮缩放）', '3D interactive mode (Left-drag orbit · Right-drag pan · Scroll zoom)') }}</span>
          </div>
        </ElCard>
        <ElCard shadow="never">
          <template #header><strong>{{ t('工程对象', 'Engineering objects') }}</strong></template>
          <ElInput v-if="objects.length" v-model="objectQuery" class="is3-list-search" size="small" clearable
            :aria-label="t('搜索工程对象', 'Search engineering objects')"
            :placeholder="t('按名称或编号搜索', 'Search by name or ID')" />
          <ViewportTable :data="visibleObjects" :row-key="objectKey"
           data-testid="home-objects" @sort-change="objectList.sortBy"
            :empty-text="objectQuery.trim()
              ? t('没有匹配的工程对象。', 'No matching engineering objects.')
              : t('当前权限范围内没有可展示的工程对象。', 'No engineering objects are available within the current scope.')">
            <ElTableColumn prop="objectId" :label="t('对象编码', 'Object ID')" min-width="115" sortable="custom" />
            <ElTableColumn prop="name" :label="t('工程对象名称', 'Engineering object')" min-width="150" sortable="custom" />
            <ElTableColumn prop="kind" :label="t('类别', 'Type')" min-width="85" sortable="custom">
              <template #default="{ row }">{{ kindLabel(row.kind) }}</template>
            </ElTableColumn>
            <ElTableColumn prop="parentId" :label="t('上级对象', 'Parent object')" min-width="105" sortable="custom" />
          </ViewportTable>
          <ElPagination v-if="objects.length" v-model:current-page="objectPage" v-model:page-size="objectPageSize"
            :total="matchingObjects" :page-sizes="[10, 20, 50]" small
            layout="total, sizes, prev, pager, next" class="is3-list-pagination" />
        </ElCard>
      </div>
      <div class="detail-column">
        <ElCard shadow="never">
          <template #header><strong>{{ t('当前项目推演任务', 'Project simulation tasks') }}</strong></template>
          <div class="shortcut-row">
            <span>{{ north.runId || t('查看已登记的计算任务和成果', 'Browse registered runs and results') }}</span>
            <RouterLink to="/tasks/runs"><ElButton size="small">{{ t('查看', 'View') }}</ElButton></RouterLink>
          </div>
        </ElCard>
        <ElCard shadow="never">
          <template #header><strong>{{ t('业务模块快捷入口', 'Business modules') }}</strong></template>
          <div v-for="group in groups" :key="group.id" class="shortcut-row">
            <span>{{ t(group.zh, group.en) }} <small>({{ group.items }})</small></span>
            <RouterLink :to="group.path"><ElButton size="small">{{ t('进入', 'Open') }}</ElButton></RouterLink>
          </div>
        </ElCard>
      </div>
    </div>
  </div>
</template>

<style scoped>
.workspace-home { container-type: inline-size; }
.workspace-home, .detail-column { display: grid; gap: 10px; align-content: start; min-width: 0; }
.home-statistics { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; }
.stat-label { display: flex; justify-content: space-between; align-items: center; gap: 6px; color: var(--muted); white-space: nowrap; }
.stat-label :deep(.el-tag) { flex-shrink: 0; }
.home-statistics strong, .home-statistics a, .home-statistics small { display: block; }
.home-statistics strong { margin-block: 4px 1px; font-size: 15px; }
.home-statistics .home-numeric { font: 600 18px/24px ui-monospace, monospace; }
.home-statistics small, .shortcut-row small { color: var(--muted); }
.home-columns { display: grid; grid-template-columns: minmax(0, 1.85fr) minmax(210px, 1fr); gap: 10px; align-items: start; }
.tool-row, .shortcut-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.tool-row strong { margin-right: auto; }
.tool-row .el-button { margin: 0; }
.shortcut-row { justify-content: space-between; min-height: 36px; }
.shortcut-row + .shortcut-row { border-top: 1px solid var(--line); }
.home-timeline { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin-bottom: 8px; }
.home-timeline .el-button { margin: 0; }
.timeline-steps { display: flex; flex-wrap: wrap; gap: 4px; font-variant-numeric: tabular-nums; }
.timeline-series { max-width: 100%; max-height: 64px; overflow-y: auto; }
.timeline-caption { color: var(--muted); font-size: 12px; }
.overview-map { position: relative; min-height: 260px; aspect-ratio: 16 / 9; overflow: hidden; border-radius: 6px;
  border: 1px solid var(--line);
  background: repeating-linear-gradient(0deg, transparent 0 25px, var(--line) 25px 26px),
    repeating-linear-gradient(90deg, var(--bg) 0 25px, var(--line) 25px 26px); }
.overview-3d { min-height: 360px; aspect-ratio: auto; height: 390px; display: flex; background: var(--scene-bg); }
.overview-3d > :deep(*) { flex: 1; min-height: 0; }
.overview-canvas { position: absolute; inset: 0; }
.overview-canvas :deep(canvas) { width: 100%; height: 100%; display: block; }
.overview-marker { position: absolute; display: inline-flex; align-items: center; gap: 5px; transform: translate(-7px, -50%);
  padding: 3px 6px; border-radius: 5px; background: var(--panel); border: 1px solid var(--line); white-space: nowrap; font-size: 12px; }
.overview-point { border: 1px solid var(--text); border-radius: 50%; height: 9px; width: 9px; background: var(--danger); }
.gis-overview { background: #172b37; }
.gis-backdrop { position: absolute; inset: 0; width: 100%; height: 100%; display: block; }
.gis-footprint { fill: #8debf033; stroke: #caf7ff; stroke-width: .9; vector-effect: non-scaling-stroke; }
.gis-origin { fill: #ffd562; stroke: #14283e; stroke-width: 2px; vector-effect: non-scaling-stroke; }
.situation-summary {
  position: absolute; top: 8px; left: 8px; z-index: 4; display: grid; gap: 2px; max-width: min(380px, 68%);
  padding: 6px 10px; border-radius: 6px; border: 1px solid var(--line);
  background: color-mix(in srgb, var(--panel) 92%, transparent); backdrop-filter: blur(4px);
}
.situation-summary strong { font-size: 12.5px; color: var(--text); }
.situation-summary span { font-size: 11.5px; color: var(--muted); font-variant-numeric: tabular-nums; }
.preview-legend-bar, .gis-overlay-bar {
  position: absolute; left: 8px; right: 8px; bottom: 8px; display: flex; flex-wrap: wrap; align-items: center; gap: 6px; z-index: 4;
}
.preview-legend-bar {
  left: auto; width: fit-content; padding: 3px 8px; border-radius: 5px; font-size: 11.5px;
  background: color-mix(in srgb, var(--panel) 92%, transparent); border: 1px solid var(--line);
}
.legend-chip { display: inline-flex; align-items: center; gap: 4px; font-size: 11.5px; color: var(--text);
  padding: 2px 6px; border-radius: 4px; background: color-mix(in srgb, var(--panel) 88%, transparent); }
.legend-chip i { width: 9px; height: 9px; border-radius: 2px; display: inline-block; }
.legend-divider { color: var(--muted); opacity: 0.6; }
.metric-chip { display: inline-flex; align-items: center; gap: 5px; padding: 3px 8px; border-radius: 5px;
  background: color-mix(in srgb, var(--panel) 92%, transparent); border: 1px solid var(--line);
  font-size: 12px; color: var(--text); font-variant-numeric: tabular-nums; }
.metric-chip-btn { cursor: pointer; }
.metric-chip-btn.active { border-color: var(--accent); box-shadow: 0 0 0 1px var(--accent); }
.metric-swatch { width: 9px; height: 9px; border-radius: 2px; flex-shrink: 0; }
.metric-name { color: var(--muted); }
.metric-val { font-weight: 600; }
.coordinate-footer { color: var(--muted); padding-top: 7px; font-size: 12px; }
.home-empty { padding: 16px 0; }
.home-prefs-panel { display: grid; gap: 10px; font-size: 12px; }
.pref-section { display: grid; gap: 6px; padding-bottom: 8px; border-bottom: 1px solid var(--line); }
.pref-section:last-child { border-bottom: none; padding-bottom: 0; }
.pref-title { font-weight: 600; color: var(--text); }
.pref-switch { display: flex; align-items: center; justify-content: space-between; gap: 8px; color: var(--muted); cursor: pointer; }
.pref-actions { display: flex; justify-content: space-between; gap: 6px; padding-top: 4px; }
.pref-actions .el-button { margin: 0; }
@container (max-width: 860px) { .home-statistics { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 968px) { .home-statistics { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 720px) { .home-columns { grid-template-columns: 1fr; } }
</style>
