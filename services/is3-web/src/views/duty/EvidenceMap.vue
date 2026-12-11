<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch, watchEffect } from 'vue'
import type { RasterFrame } from '../../adapters/SceneEngineAdapter'
import { rasterTexture } from '../../adapters/rasterGrid'
import { useWorkbench } from '../../workbench/context'
import { useDutyWorkflow } from './dutyEvidence'
import type { Model } from './workbenchActions'

const props = defineProps<{ raster?: RasterFrame | null; asset?: Model<'AssetRef'>; route?: string | null; interactive?: boolean }>()
const { t, theme, api, project } = useWorkbench()
const duty = useDutyWorkflow()
const loaded = shallowRef<MapGeometry>()
const mapError = ref(false)
const mapAsset = computed(() => props.asset ?? duty.value?.mapAsset)
const canvas = ref<HTMLCanvasElement | null>(null)
const size = ref({ width: 680, height: 420 })
const zoom = ref(1)
const offset = ref({ x: 0, y: 0 })
watch([() => project.currentProjectId, mapAsset], async ([, asset], _, cleanup) => {
  const request = new AbortController()
  cleanup(() => request.abort())
  loaded.value = undefined
  mapError.value = false
  resetMap()
  if (!asset) return
  try {
    const response = await api.readFile(asset, request.signal)
    const input = await response.json()
    if (!validGeometry(input)) throw new Error('INVALID_GEOMETRY')
    if (!request.signal.aborted) loaded.value = input
  } catch { if (!request.signal.aborted) mapError.value = true }
}, { immediate: true })
let resize: ResizeObserver | undefined
let activePointer: { id: number; x: number; y: number } | undefined

onMounted(() => {
  if (!props.interactive || !canvas.value) return
  resize = new ResizeObserver(entries => {
    const bounds = entries[0].contentRect
    size.value = { width: Math.max(40, Math.round(bounds.width)), height: Math.max(40, Math.round(bounds.height)) }
  })
  resize.observe(canvas.value)
})
onBeforeUnmount(() => resize?.disconnect())

function resetMap() {
  zoom.value = 1
  offset.value = { x: 0, y: 0 }
}

function zoomMap(factor: number, x = size.value.width / 2, y = size.value.height / 2) {
  const next = Math.max(.65, Math.min(4, zoom.value * factor))
  const ratio = next / zoom.value
  const screenX = x - size.value.width / 2
  const screenY = y - size.value.height / 2
  offset.value = { x: screenX - (screenX - offset.value.x) * ratio, y: screenY - (screenY - offset.value.y) * ratio }
  zoom.value = next
}

function wheel(event: WheelEvent) {
  if (!props.interactive || !event.deltaY) return
  event.preventDefault()
  zoomMap(event.deltaY < 0 ? 1.18 : 1 / 1.18, event.offsetX, event.offsetY)
}

function startDrag(event: PointerEvent) {
  if (!props.interactive || event.button !== 0 || !canvas.value) return
  canvas.value.setPointerCapture(event.pointerId)
  activePointer = { id: event.pointerId, x: event.clientX, y: event.clientY }
}

function drag(event: PointerEvent) {
  if (!activePointer || activePointer.id !== event.pointerId) return
  offset.value = { x: offset.value.x + event.clientX - activePointer.x, y: offset.value.y + event.clientY - activePointer.y }
  activePointer = { id: event.pointerId, x: event.clientX, y: event.clientY }
}

function endDrag() { activePointer = undefined }

type Point = readonly [number, number]
type MapGeometry = { marker: Point; label: string; footprints: Point[][][]; routes: Record<string, Point[]>; attribution: string }

function validGeometry(value: Partial<MapGeometry> | null): value is MapGeometry {
  const point = (p: unknown) => Array.isArray(p) && p.length === 2 && p.every(Number.isFinite)
  const path = (p: unknown) => Array.isArray(p) && p.length > 1 && p.every(point)
  return !!value && point(value.marker) && typeof value.label === 'string' && typeof value.attribution === 'string'
    && Array.isArray(value.footprints) && value.footprints.every(poly => Array.isArray(poly) && poly.every(path))
    && !!value.routes && typeof value.routes === 'object' && Object.values(value.routes).every(path)
}

// Earlier engineering-map configurations stored WGS84 footprint rings inline.
const geometry = computed<MapGeometry | undefined>(() => {
  if (mapAsset.value) return loaded.value
  const flood = project.setup?.flood, origin = project.activeProject?.spatial
  if (!origin || !flood?.engineeringMap || !flood.outlines?.length) return
  const rad = Math.PI / 180, lat = origin.originLat * rad, lon = origin.originLon * rad
  function ecef(x: number, y: number) {
    const n = 6378137 / Math.sqrt(1 - 0.00669437999014 * Math.sin(y) ** 2)
    return [n*Math.cos(y)*Math.cos(x), n*Math.cos(y)*Math.sin(x), n*(1-0.00669437999014)*Math.sin(y)]
  }
  const base = ecef(lon,lat)
  function local(p: number[]): Point {
    const [x,y,z] = ecef(p[0]*rad,p[1]*rad).map((v,i) => v - base[i])
    return [-Math.sin(lon)*x + Math.cos(lon)*y, -Math.sin(lat)*(Math.cos(lon)*x + Math.sin(lon)*y) + Math.cos(lat)*z]
  }
  const target = flood.scene.view.target
  return { marker:[target[0],target[1]], label:flood.scene.objectId, footprints:flood.outlines.map(ring=>[ring.map(local)]),
    routes:{}, attribution: t('工程配置中的建筑轮廓','Building footprints from project configuration') }
})

const extent = computed(() => {
  const data = geometry.value
  if (!data) return
  let [minE, minN] = data.marker, maxE = minE, maxN = minN
  for (const group of [...data.footprints.flat(), ...Object.values(data.routes)]) {
    for (const [e, n] of group) {
      minE = Math.min(minE, e); maxE = Math.max(maxE, e)
      minN = Math.min(minN, n); maxN = Math.max(maxN, n)
    }
  }
  return { minE: minE-10, maxE: maxE+10, minN: minN-10, maxN: maxN+10 }
})

watchEffect(() => {
  const dark = theme.value === 'dark'
  const source = canvas.value
  const graphics = source?.getContext('2d')
  const raster = props.raster
  const data = geometry.value, bounds = extent.value
  if (!source || !graphics) return
  graphics.clearRect(0, 0, source.width, source.height)
  if (!data || !bounds) return
  const path = props.route ? data.routes[props.route] : null
  const { width: w, height: h } = size.value
  const scale = Math.min((w - 34) / (bounds.maxE - bounds.minE), (h - 34) / (bounds.maxN - bounds.minN)) * zoom.value
  const position = (point: Point): Point => [w / 2 + offset.value.x + (point[0] - (bounds.maxE + bounds.minE) / 2) * scale,
    h / 2 + offset.value.y - (point[1] - (bounds.maxN + bounds.minN) / 2) * scale]
  graphics.fillStyle = dark ? '#101d29' : '#e0eaf0'
  graphics.fillRect(0, 0, w, h)
  if (raster) {
    const coordinates = position([raster.grid.xul, raster.grid.yul])
    graphics.globalAlpha = dark ? .75 : .62
    graphics.drawImage(rasterTexture(raster), coordinates[0], coordinates[1],
      raster.grid.columns * raster.grid.cellSize * scale, raster.grid.rows * raster.grid.cellSize * scale)
    graphics.globalAlpha = 1
  }
  graphics.fillStyle = dark ? '#203544a0' : '#f7fafcb8'
  graphics.strokeStyle = dark ? '#92afbe' : '#496c81'
  graphics.lineWidth = .85
  for (const polygon of data.footprints) {
    graphics.beginPath()
    for (const ring of polygon) {
      ring.forEach((point, index) => {
        if (index === 0) graphics.moveTo(...position(point))
        else graphics.lineTo(...position(point))
      })
      graphics.closePath()
    }
    graphics.fill('evenodd')
    graphics.stroke()
  }
  if (path) {
    graphics.beginPath()
    path.forEach((point, index) => {
      if (index === 0) graphics.moveTo(...position(point))
      else graphics.lineTo(...position(point))
    })
    graphics.strokeStyle = dark ? '#8ae9b6' : '#14613d'
    graphics.lineWidth = 3.2
    graphics.stroke()
    graphics.fillStyle = graphics.strokeStyle
    const target = position(path.at(-1)!)
    graphics.beginPath()
    graphics.arc(target[0], target[1], 5.5, 0, 2 * Math.PI)
    graphics.fill()
  }
  const marker = position(data.marker)
  graphics.fillStyle = dark ? '#ffc184' : '#9f3f13'
  graphics.beginPath()
  graphics.arc(marker[0], marker[1], 5.5, 0, 2 * Math.PI)
  graphics.fill()
  graphics.font = '600 13px sans-serif'
  graphics.fillText(data.label, marker[0] + 10, marker[1] + 4)
  graphics.fillStyle = dark ? '#deeff7' : '#294456'
  graphics.fillText('↑ N', w - 35, 19)
}, { flush: 'post' })
</script>

<template>
  <figure class="local-map" :class="{ 'local-map--interactive': interactive }">
    <div class="map-surface">
      <canvas ref="canvas" :width="size.width" :height="size.height" data-testid="shatin-map"
        :data-zoom="zoom" :data-offset="offset.x + ',' + offset.y"
        @wheel="wheel" @pointerdown="startDrag" @pointermove="drag" @pointerup="endDrag" @pointercancel="endDrag" @lostpointercapture="endDrag"
        :aria-label="t('工程设施及所选图层', 'Project facility and selected layers')" />
      <div v-if="interactive" class="map-controls">
        <ElButton size="small" :disabled="zoom <= .65" :aria-label="t('缩小地图', 'Zoom map out')" @click="zoomMap(.8)">−</ElButton>
        <ElButton size="small" :disabled="zoom >= 4" :aria-label="t('放大地图', 'Zoom map in')" @click="zoomMap(1.25)">+</ElButton>
        <ElButton size="small" @click="resetMap">{{ t('重置地图', 'Reset map') }}</ElButton>
      </div>
    </div>
    <figcaption v-if="mapError" role="status">{{ t('工程地图文件加载失败。','The project map could not be loaded.') }}</figcaption>
    <figcaption v-else-if="geometry">{{ geometry.attribution }}</figcaption>
  </figure>
</template>

<style scoped>
.local-map { margin:0; }
canvas { width:100%; height:auto; display:block; border:1px solid var(--line); border-radius:var(--radius); }
.local-map--interactive { flex: 1; display: flex; flex-direction: column; min-height: 0; }
.local-map--interactive .map-surface { flex: 1; position: relative; min-height: 280px; }
.local-map--interactive canvas { position: absolute; inset: 0; width: 100%; height: 100%; cursor: grab; touch-action: none; }
.local-map--interactive canvas:active { cursor: grabbing; }
.map-controls { display: flex; gap: 4px; position: absolute; inset: auto 10px 10px auto;
  border: 1px solid var(--line); border-radius: 6px; padding: 4px; background: var(--panel); }
.map-controls .el-button { margin: 0; }
figcaption { margin-top:6px; color:var(--muted); font-size:12px; line-height:1.4; }
</style>
