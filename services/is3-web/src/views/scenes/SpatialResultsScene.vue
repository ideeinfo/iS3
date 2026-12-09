<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { checkProjectSetup, setupAssetId, type ProjectSetup, type SpatialRegionBinding } from '../../stores/projectSetup'
import { useWorkbench } from '../../workbench/context'
import type { ListedObject } from '../projects/projectCatalog'
import { readSpatialImagery, readSpatialMap, type SpatialMap } from './spatialResultGeometry'

type Result = components['schemas']['SpatialObjectResult']
type AssetRef = components['schemas']['AssetRef']
type Failure = 'denied' | 'failed'
type MapState = 'loading' | 'ready' | 'empty' | Failure
type Box = SpatialMap['box']
type View = Box & { zoom: number }
type LoadedMap = {
  geometry: SpatialMap
  binding: SpatialRegionBinding
  setup: ProjectSetup
  batch?: Result
  batchFailure?: Failure
}

const { api, t, locale, project, sessionKey } = useWorkbench()
const objects = shallowRef<ListedObject[]>([])
const catalogState = ref<MapState>('loading')
const geometryState = ref<MapState>('loading')
const catalogRefresh = ref(0)
const geometryRefresh = ref(0)
const resultRefresh = ref(0)
const requestedRegion = ref('')
const selectedId = ref('')
const loaded = shallowRef<LoadedMap>()
const result = shallowRef<Result>()
const resultState = ref<'loading' | 'ready' | 'missing' | Failure>('missing')
const imagery = shallowRef<{ url: string; box: Box; asset: AssetRef; credit?: string }>()
const view = shallowRef<View>()

const names = computed(() => new Map(objects.value.map(row => [row.objectId, row.name])))
const regions = computed(() => (project.setup?.spatialRegions ?? []).filter(row => names.value.has(row.objectId)))
const region = computed(() => regions.value.find(row => row.objectId === requestedRegion.value) ?? regions.value[0])
const geometry = computed(() => loaded.value?.geometry)
const selected = computed(() => geometry.value?.shapes.find(row => row.id === selectedId.value))
const choices = computed(() => [
  ...regions.value.map(row => ({ id: row.objectId, name: names.value.get(row.objectId) ?? row.objectId })),
  ...(geometry.value?.shapes.filter(row => !row.isRegion) ?? []),
])
const mapState = computed(() => catalogState.value === 'ready' ? geometryState.value : catalogState.value)

function failureKind(error: unknown): Failure {
  return error instanceof PlatformError && (error.status === 401 || error.status === 403) ? 'denied' : 'failed'
}

watch([sessionKey, () => project.setupReady, () => project.setup, () => project.setupLoading, catalogRefresh],
  async ([session, ready, setup, waiting], _, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  catalogState.value = 'loading'
  objects.value = []
  requestedRegion.value = ''
  selectedId.value = ''
  if (!session || !ready || waiting) return
  if (project.setupError) {
    catalogState.value = 'failed'
    return
  }
  if (!setup?.spatialRegions?.length) {
    catalogState.value = project.setupState?.currentVersion && !project.setupState.canReadDocument ? 'denied' : 'empty'
    return
  }
  try {
    const items = await api.json<ListedObject[]>('/objects', { signal: controller.signal })
    if (controller.signal.aborted) return
    objects.value = items
    catalogState.value = regions.value.length ? 'ready' : 'empty'
  } catch (error) {
    if (!controller.signal.aborted) catalogState.value = failureKind(error)
  }
}, { immediate: true })

function sameAsset(a: AssetRef, b: AssetRef) {
  return a.assetId === b.assetId && a.version === b.version
}

function matchesGeometry(row: Result, binding: SpatialRegionBinding) {
  return row.regionId === binding.objectId && sameAsset(row.model, binding.model)
    && [binding.boundary, binding.footprints].every(file => row.inputs.some(input => sameAsset(input, file)))
}

watch([sessionKey, region, () => project.setup, () => project.setupState?.currentVersion, geometryRefresh],
  async ([session, area, current, version], _, cleanup) => {
    const controller = new AbortController()
    const { signal } = controller
    cleanup(() => controller.abort())
    geometryState.value = 'loading'
    loaded.value = undefined
    view.value = undefined
    if (!session || !area || !current || !version) return
    let batch: Result | undefined
    let batchFailure: Failure | undefined
    let setup = current
    try {
      try {
        batch = await api.json<Result>('/spatial-results', { query: { objectId: area.objectId }, signal })
      } catch (error) {
        if (signal.aborted) return
        if (!(error instanceof PlatformError && error.status === 404)) batchFailure = failureKind(error)
      }
      // Older runs retain the boundary and footprint versions from their published configuration.
      if (batch && batch.configurationVersion !== version) {
        const archived = await api.readFile({ assetId: setupAssetId, version: batch.configurationVersion }, signal)
        setup = checkProjectSetup(await archived.json())
      }
      const binding = setup.spatialRegions?.find(row => row.objectId === area.objectId)
      if (!binding || batch && (batch.objectId !== area.objectId || !matchesGeometry(batch, binding)))
        throw new Error('Spatial result and registered geometry do not match')
      const map = await readSpatialMap(api, binding, names.value, signal)
      if (signal.aborted) return
      loaded.value = { geometry: map, binding, setup, batch, batchFailure }
      geometryState.value = 'ready'
    } catch (error) {
      if (!signal.aborted) geometryState.value = failureKind(error)
    }
  }, { immediate: true })

watch(loaded, async (current, _, cleanup) => {
  const controller = new AbortController()
  let url: string | undefined
  cleanup(() => {
    controller.abort()
    if (url) URL.revokeObjectURL(url)
  })
  imagery.value = undefined
  if (!current) return
  const { geometry, setup } = current
  try {
    const found = await readSpatialImagery(api, setup.geography, project.currentProjectId, geometry.bounds, controller.signal)
    if (!found || controller.signal.aborted) return
    url = URL.createObjectURL(found.blob)
    imagery.value = { url, box: geometry.rectangle(found.bounds), asset: found.asset, credit: found.credit }
  } catch {
    // The registered vectors can still be used when optional imagery is unavailable.
  }
})

watch([sessionKey, loaded, selected, resultRefresh], async ([session, current, object], _, cleanup) => {
  const controller = new AbortController()
  const { signal } = controller
  cleanup(() => controller.abort())
  result.value = undefined
  resultState.value = 'missing'
  if (!session || !current || !object) return
  if (current.batchFailure) {
    resultState.value = current.batchFailure
    return
  }
  const batch = current.batch
  if (!batch) return
  resultState.value = 'loading'
  try {
    const row = object.isRegion ? batch : await api.json<Result>('/spatial-results', {
      query: { objectId: object.id, runId: batch.runId }, signal,
    })
    if (signal.aborted) return
    if (row.objectId !== object.id || row.runId !== batch.runId || row.configurationVersion !== batch.configurationVersion
      || !matchesGeometry(row, current.binding) || row.featureIds.length !== object.featureIds.length
      || !object.featureIds.every(id => row.featureIds.includes(id))) throw new Error('Spatial result does not match the selected object')
    result.value = row
    resultState.value = 'ready'
  } catch (error) {
    if (signal.aborted) return
    resultState.value = error instanceof PlatformError && error.status === 404 ? 'missing' : failureKind(error)
  }
})

function select(id: string) {
  if (regions.value.some(row => row.objectId === id)) requestedRegion.value = id
  selectedId.value = id
}

function retryMap() {
  if (catalogState.value === 'ready') geometryRefresh.value++
  else if (project.setupError) void project.reloadSetup()
  else catalogRefresh.value++
}

function retryResult() {
  if (loaded.value?.batchFailure) geometryRefresh.value++
  else resultRefresh.value++
}

const attribution = computed(() => {
  if (!imagery.value) return t('计算边界与建筑轮廓', 'Analysis boundaries and building footprints')
  const credit = loaded.value?.setup.geography?.attribution
  return imagery.value.credit || (credit && t(credit.labelZh, credit.labelEn)) || t('工程航空影像', 'Project aerial imagery')
})
const number = computed(() => new Intl.NumberFormat(locale.value, { minimumFractionDigits: 2, maximumFractionDigits: 2 }))
const percent = computed(() => new Intl.NumberFormat(locale.value, { style: 'percent', minimumFractionDigits: 2, maximumFractionDigits: 2 }))
const date = computed(() => new Intl.DateTimeFormat(locale.value, {
  timeZone: loaded.value?.setup.flood?.replay?.timeZone ?? 'UTC',
  year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23', timeZoneName: 'short',
}))
function amount(value: number | null | undefined, unit: string) {
  return value != null && Number.isFinite(value) ? number.value.format(value) + ' ' + unit : '—'
}

const fit = computed<View | undefined>(() => {
  const box = geometry.value?.box
  if (!box) return
  const margin = Math.max(box.width, box.height) * .035
  return { x: box.x - margin, y: box.y - margin, width: box.width + 2 * margin, height: box.height + 2 * margin, zoom: 1 }
})
const viewport = computed(() => view.value ?? fit.value)
const viewBox = computed(() => viewport.value && [viewport.value.x, viewport.value.y, viewport.value.width, viewport.value.height].join(' '))
function zoom(delta: number, centre?: DOMPoint) {
  const initial = fit.value
  const current = viewport.value
  if (!initial || !current) return
  const level = Math.max(1, Math.min(5, current.zoom + delta))
  const width = initial.width / level
  const height = initial.height / level
  const ratio = current.zoom / level
  const anchor = centre ?? { x: current.x + current.width / 2, y: current.y + current.height / 2 }
  view.value = {
    x: Math.max(initial.x, Math.min(initial.x + initial.width - width, anchor.x - (anchor.x - current.x) * ratio)),
    y: Math.max(initial.y, Math.min(initial.y + initial.height - height, anchor.y - (anchor.y - current.y) * ratio)),
    width, height, zoom: level,
  }
}
function zoomOnWheel(event: WheelEvent) {
  const matrix = (event.currentTarget as SVGSVGElement).getScreenCTM()
  if (matrix && event.deltaY !== 0)
    zoom(event.deltaY < 0 ? .35 : -.35, new DOMPoint(event.clientX, event.clientY).matrixTransform(matrix.inverse()))
}
</script>

<template>
  <div class="spatial-results" data-testid="p17-spatial-results">
    <section class="spatial-map" :aria-label="t('区域计算成果地图', 'Regional results map')" :aria-busy="mapState === 'loading'">
      <template v-if="geometry && viewport && mapState === 'ready'">
        <svg :viewBox="viewBox" data-testid="p17-spatial-map" @wheel.prevent="zoomOnWheel">
          <image v-if="imagery" :href="imagery.url" v-bind="imagery.box" preserveAspectRatio="none"
            :data-asset-id="imagery.asset.assetId" :data-version="imagery.asset.version" />
          <g v-for="shape in geometry.shapes" :key="shape.id" class="spatial-shape" :class="{ 'spatial-area': shape.isRegion }"
            role="button" tabindex="0" :aria-label="shape.name + ' · ' + shape.id" :aria-pressed="selectedId === shape.id"
            :data-testid="'p17-spatial-shape-' + shape.id"
            @click="select(shape.id)" @keydown.enter.prevent="select(shape.id)" @keydown.space.prevent="select(shape.id)">
            <path v-for="(path, index) in shape.paths" :key="index" :d="path" fill-rule="evenodd" />
          </g>
          <g v-for="shape in geometry.shapes" :key="shape.id" class="spatial-label" :class="{ 'spatial-label-selected': selectedId === shape.id }"
            :transform="'translate(' + shape.labelX + ' ' + shape.labelY + ') scale(' + 1 / viewport.zoom + ')'"
            aria-hidden="true" @click="select(shape.id)">
            <path v-if="!shape.isRegion" d="M0 -15 V0" />
            <rect :x="-(shape.id.length * 9 + 23) / 2" :y="shape.isRegion ? -16 : -45" :width="shape.id.length * 9 + 23" height="30" rx="6" />
            <text text-anchor="middle" :y="shape.isRegion ? 4 : -25">{{ shape.id }}</text>
          </g>
        </svg>
        <p class="spatial-credit">{{ attribution }}</p>
        <div class="spatial-controls">
          <ElButton size="small" :aria-label="t('缩小地图', 'Zoom out')" :disabled="viewport.zoom <= 1" @click="zoom(-.5)">−</ElButton>
          <ElButton size="small" :aria-label="t('放大地图', 'Zoom in')" :disabled="viewport.zoom >= 5" @click="zoom(.5)">+</ElButton>
          <ElButton size="small" @click="view = undefined">{{ t('查看全区', 'Fit region') }}</ElButton>
        </div>
      </template>
      <div v-else class="spatial-map-status" role="status">
        {{ mapState === 'loading' ? t('正在读取计算范围…', 'Loading analysis geometry…')
          : mapState === 'denied' ? t('当前会话无权读取计算范围。', 'This session cannot read the analysis geometry.')
          : mapState === 'failed' ? t('计算范围或建筑轮廓暂不可读。', 'Could not load the boundary or building footprints.')
          : t('当前工程暂无已关联的计算区域。', 'This project has no linked analysis regions.') }}
        <ElButton v-if="mapState === 'failed'" size="small" @click="retryMap">{{ t('重试', 'Retry') }}</ElButton>
      </div>
    </section>
    <section class="is3-panel spatial-panel" :aria-label="t('对象空间成果', 'Object spatial results')" data-testid="p17-spatial-panel">
      <h2>{{ t('对象空间成果', 'Object spatial results') }}</h2>
      <div v-if="choices.length" class="spatial-objects" role="group" :aria-label="t('计算对象', 'Analysis objects')">
        <ElButton v-for="row in choices" :key="row.id" size="small" :title="row.name" :aria-pressed="selectedId === row.id"
          :type="selectedId === row.id ? 'primary' : 'default'" @click="select(row.id)">{{ row.id }}</ElButton>
      </div>
      <template v-if="selected">
        <div class="spatial-selection" data-testid="p17-spatial-selected">
          <strong>{{ selected.name }}</strong><code>{{ selected.id }}</code>
        </div>
        <template v-if="result">
          <dl :data-run-id="result.runId" :data-revision="result.configurationVersion" data-testid="p17-spatial-metrics">
            <div><dt>{{ t('计算范围面积', 'Analysis area') }}</dt><dd data-metric="area">{{ amount(result.areaM2, 'm²') }}</dd></div>
            <div><dt>{{ t('平均地面高程', 'Mean terrain elevation') }}</dt><dd data-metric="ground">{{ amount(result.ground.meanGroundM, 'm ' + result.verticalDatum) }}</dd></div>
            <div><dt>{{ t('地形覆盖率', 'Terrain coverage') }}</dt><dd data-metric="terrain-coverage">{{ percent.format(result.ground.coverage) }}</dd></div>
            <div><dt>{{ t('受淹面积', 'Inundated area') }}</dt><dd data-metric="inundation">{{ amount(result.depth?.inundatedAreaM2, 'm²') }}</dd></div>
            <div><dt>{{ t('最大水深', 'Maximum water depth') }}</dt><dd data-metric="depth">{{ amount(result.depth?.maxDepthM, 'm') }}</dd></div>
            <div v-if="result.depth">
              <dt>{{ t('水深覆盖率', 'Depth coverage') }}</dt><dd data-metric="depth-coverage">{{ percent.format(result.depth.coverage) }}</dd>
            </div>
            <div v-if="result.depth">
              <dt>{{ t('水深时刻', 'Depth timestamp') }}</dt><dd>{{ date.format(Date.parse(result.depth.sampledAt)) }}</dd>
            </div>
          </dl>
          <RouterLink :to="{ name: 'P12', query: { view: 'spatial', regionId: result.regionId, objectId: result.objectId, runId: result.runId } }">
            {{ t('查看运行与输入版本', 'View run and input versions') }}
          </RouterLink>
        </template>
        <p v-else :role="resultState === 'denied' || resultState === 'failed' ? 'alert' : 'status'">
          {{ resultState === 'loading' ? t('正在读取对象成果…', 'Loading object results…')
            : resultState === 'denied' ? t('当前会话无权读取这项成果。', 'This session cannot read this result.')
            : resultState === 'failed' ? t('成果读取失败。', 'Could not read results.')
            : t('当前对象暂无空间成果。', 'This object has no spatial results yet.') }}
          <ElButton v-if="resultState === 'failed'" size="small" @click="retryResult">{{ t('重试', 'Retry') }}</ElButton>
        </p>
      </template>
      <p v-else-if="mapState !== 'loading'" role="status">
        {{ mapState === 'ready' ? t('点选图上的计算区或建筑查看成果。', 'Select the region or a building on the map.')
          : t('暂无可显示的对象。', 'No objects available to display.') }}
      </p>
    </section>
  </div>
</template>

<style scoped>
.spatial-results { display: grid; grid-template-columns: minmax(0, 1fr) minmax(16rem, 20rem); gap: 10px; flex: 1; min-height: 370px; }
.spatial-map { position: relative; min-height: 360px; overflow: hidden; border: 1px solid var(--line); border-radius: var(--radius); background: #182b38; }
.spatial-map svg { position: absolute; width: 100%; height: 100%; }
.spatial-shape path { fill: #28c8f5b8; stroke: #b5efff; stroke-width: 2; vector-effect: non-scaling-stroke; cursor: pointer; }
.spatial-area path { fill: #2c79a52c; stroke: #96d9f0; }
.spatial-shape:focus-visible { outline: none; }
.spatial-shape:hover path, .spatial-shape:focus-visible path, .spatial-shape[aria-pressed="true"] path { stroke: #fff038; stroke-width: 3; }
.spatial-label { cursor: pointer; }
.spatial-label rect { fill: #142432; stroke: #b5efff; stroke-width: 1; }
.spatial-label path { fill: none; stroke: #b5efff; stroke-width: 2; pointer-events: none; }
.spatial-label text { fill: white; font-size: 16px; font-weight: 700; }
.spatial-label-selected rect, .spatial-label-selected path { stroke: #fff038; }
.spatial-controls { position: absolute; bottom: 8px; inset-inline-start: 8px; display: flex; gap: 5px; }
.spatial-controls .el-button, .spatial-objects .el-button { margin: 0; }
.spatial-map .spatial-credit { position: absolute; bottom: 36px; inset-inline-start: 8px; margin: 0; padding: 3px 6px;
  border-radius: 4px; background: #142432ed; color: #fff; font-size: var(--type-meta); pointer-events: none; }
.spatial-map-status { padding: 14px; color: white; }
.spatial-panel { display: grid; gap: 12px; align-self: start; min-width: 0; padding: 14px; }
.spatial-panel h2, .spatial-panel p, .spatial-panel dl { margin: 0; }
.spatial-panel h2 { font-size: var(--type-body); }
.spatial-objects { display: flex; flex-wrap: wrap; gap: 4px; }
.spatial-selection { display: grid; gap: 3px; overflow-wrap: anywhere; }
.spatial-selection code, .spatial-panel dt { color: var(--muted); }
.spatial-panel dl > div { display: grid; grid-template-columns: minmax(5.5rem, 1fr) minmax(0, 1fr); gap: 6px; padding: 7px 0; border-bottom: 1px solid var(--line); }
.spatial-panel dd { margin: 0; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
@media (max-width: 720px) {
  .spatial-results { grid-template-columns: minmax(0, 1fr); }
  .spatial-map { min-height: 340px; }
}
</style>
