<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { PlatformError } from '../../api/platformClient'
import { useWorkbench } from '../../workbench/context'
import GeographicTerrainViewport from './GeographicTerrainViewport.vue'
import type { MarkerCoordinate } from '../iot/pointCatalog'
import { geographicAssets, checkGeographicScene, geographicOutlinePaths, type GeographicScene } from './geographicScene'

const props = defineProps<{ mode: 'map' | 'terrain'; placing?: boolean; marker?: MarkerCoordinate; pointLabel?: string; immersive?: boolean }>()
const emit = defineEmits<{ place: [coordinate: MarkerCoordinate]; miss: [] }>()
const mapGroup = ref<SVGGElement>()
const { api, project, sessionKey, t } = useWorkbench()
const scene = ref<GeographicScene>()
const photo = ref('')
const status = ref<'loading' | 'ready' | 'denied' | 'unavailable'>('loading')
const reload = ref(0)
const zoom = ref(1)
const w = 1000
const h = computed(() => scene.value ? w * scene.value.heightM / scene.value.widthM : w)
const paths = computed(() => scene.value ? geographicOutlinePaths(scene.value.footprints, w, h.value) : '')
const refs = computed(() => geographicAssets(project.setup))
const boundary = computed(() => t(refs.value?.boundaryZh || '',refs.value?.boundaryEn || ''))
const mark = computed(() => {
  const grid = scene.value, coord = props.marker
  if (!grid || !coord || coord.crs !== grid.crs) return
  const [west,south,east,north] = grid.bounds
  return [(coord.e-west)/(east-west)*w, (north-coord.n)/(north-south)*h.value]
})
const focus = computed(() => !props.placing && mark.value ? mark.value : [w / 2, h.value / 2])
watch([mark, () => props.pointLabel, () => props.placing], ([position, label, placing]) => {
  if (position && label && !placing) zoom.value = Math.max(zoom.value, 1.75)
}, { immediate: true })

function pickSurface(event: MouseEvent) {
  if (!props.placing || !scene.value || !refs.value) return
  const matrix = mapGroup.value?.getScreenCTM()
  if (!matrix) return
  const hit = new DOMPoint(event.clientX,event.clientY).matrixTransform(matrix.inverse())
  const u=hit.x/w, v=hit.y/h.value
  if (u<0 || u>1 || v<0 || v>1) { emit('miss'); return }
  const {grid,bounds,crs,sources}=scene.value
  const row=Math.min(grid.rows-1,Math.floor(v*grid.rows)), col=Math.min(grid.cols-1,Math.floor(u*grid.cols))
  const z=grid.heights[row*grid.cols+col]
  if (typeof z !== 'number' || !Number.isFinite(z)) { emit('miss'); return }
  emit('place',{e:bounds[0]+u*(bounds[2]-bounds[0]), n:bounds[3]-v*(bounds[3]-bounds[1]), u:z, crs,
    placement:{method:'gis-surface',asset:refs.value.scene,layerId:refs.value.scene.assetId,
      configurationVersion:project.setupState?.currentVersion, verticalDatum:sources.verticalDatum,unit:'m'}})
}
watch([sessionKey, () => props.mode, refs, reload], async ([session, mode], _, onCleanup) => {
  const projectId = String(project.currentProjectId)
  const request = new AbortController()
  let imageUrl = ''
  onCleanup(() => {
    request.abort()
    if (imageUrl) URL.revokeObjectURL(imageUrl)
  })
  scene.value = undefined
  photo.value = ''
  status.value = 'loading'
  zoom.value = 1
  if (!session || project.setupLoading) return
  if (!refs.value) { status.value='unavailable'; return }
  try {
    const geometry = api.readFile(refs.value.scene, request.signal)
      .then(response => response.json() as Promise<GeographicScene>)
    const image = mode === 'map' ? api.readFile(refs.value.image, request.signal)
      .then(response => response.blob()) : Promise.resolve(null)
    const [manifest, photoBytes] = await Promise.all([geometry, image])
    if (request.signal.aborted) return
    scene.value = checkGeographicScene(manifest, projectId)
    if (photoBytes) {
      imageUrl = URL.createObjectURL(photoBytes)
      const preview = new Image()
      preview.src = imageUrl
      await preview.decode()
      if (request.signal.aborted) return
      photo.value = imageUrl
    }
    status.value = 'ready'
  } catch (failure) {
    if (!request.signal.aborted)
      status.value = failure instanceof PlatformError && failure.status === 403 ? 'denied' : 'unavailable'
  }
}, { immediate: true })
</script>

<template>
  <ElCard shadow="never" class="geographic-view" :class="{ 'geographic-immersive': immersive }"
    data-testid="p17-geographic-view" :data-state="status" :data-project="scene?.projectId">
    <template v-if="!immersive" #header>
      <div class="case-row geographic-header">
        <h2>{{ props.mode === 'map' ? t('正射地图', 'Orthophoto') : t('地形', 'Terrain') }}</h2>
        <div v-if="status === 'ready' && scene" class="case-row">
          <ElTag v-if="props.mode === 'map'" size="small" effect="plain">{{ scene.sources.image }}</ElTag>
          <ElTag v-else size="small" effect="plain">{{ scene.sources.verticalDatum }}</ElTag>
          <template v-if="props.mode === 'map'">
            <ElButton size="small" :disabled="zoom <= 1" :aria-label="t('缩小地图', 'Zoom out')" @click="zoom = Math.max(1, zoom - .25)">−</ElButton>
            <ElButton size="small" :disabled="zoom >= 3" :aria-label="t('放大地图', 'Zoom in')" @click="zoom = Math.min(3, zoom + .25)">+</ElButton>
          </template>
        </div>
      </div>
    </template>
    <p v-if="status === 'loading'" role="status">{{ t('正在读取空间资料…', 'Loading spatial data…') }}</p>
    <ElAlert v-else-if="status === 'denied'" type="warning" :closable="false"
      :title="t('当前会话无权读取这项空间资料。', 'This session cannot read this spatial data.')" />
    <ElAlert v-else-if="status === 'unavailable'" type="warning" :closable="false"
      :title="t('空间资料暂不可读。', 'Spatial data could not be loaded.')">
      <ElButton size="small" @click="reload++">{{ t('重试', 'Retry') }}</ElButton>
    </ElAlert>
    <template v-else-if="scene">
      <div v-if="props.mode === 'map'" class="map-surface" data-testid="p17-ortho-viewport">
        <svg :class="{placing}" @click="pickSurface" :viewBox="`0 0 ${w} ${h}`" role="img" :aria-label="t('项目区域真实正射影像', 'Real orthophoto of project area')">
          <g ref="mapGroup" :transform="`translate(${w / 2} ${h / 2}) scale(${zoom}) translate(${-focus[0]} ${-focus[1]})`">
            <image :href="photo" :width="w" :height="h" preserveAspectRatio="none" />
            <path :d="paths" class="footprint" fill-rule="evenodd" data-testid="p17-geographic-footprints" />
            <g v-if="mark" :transform="`translate(${mark[0]} ${mark[1]})`" data-testid="gis-focus"><circle r="9" fill="none" stroke="white" stroke-width="4"/><circle r="7" fill="#1262be" stroke="#ffffff" stroke-width="2"/><title>{{ pointLabel }}</title></g>
            <circle :cx="scene.origin[0] * w" :cy="scene.origin[1] * h" r="5" class="origin" />
          </g>
        </svg>
        <div v-if="immersive" class="map-zoom" role="group" :aria-label="t('地图缩放', 'Map zoom')">
          <ElButton size="small" :disabled="zoom <= 1" :aria-label="t('缩小地图', 'Zoom out')" @click="zoom = Math.max(1, zoom - .25)">−</ElButton>
          <ElButton size="small" :disabled="zoom >= 3" :aria-label="t('放大地图', 'Zoom in')" @click="zoom = Math.min(3, zoom + .25)">+</ElButton>
        </div>
      </div>
      <GeographicTerrainViewport v-else :key="scene.projectId" :scene="scene" />
      <div class="geographic-caption">
        <p v-if="boundary">{{ boundary }}</p>
        <p v-if="props.mode === 'map'">{{ scene.sources.image }} · {{ scene.crs }} ·
          <a v-if="scene.sources.licenseUrl" :href="scene.sources.licenseUrl" target="_blank" rel="noopener noreferrer">{{ scene.sources.footprints }}</a><span v-else>{{ scene.sources.footprints }}</span></p>
        <p v-else><a v-if="scene.sources.elevationUrl" :href="scene.sources.elevationUrl" target="_blank" rel="noopener noreferrer">{{ scene.sources.elevation }}</a><span v-else>{{ scene.sources.elevation }}</span>
          · {{ scene.grid.nativeRangeM.join('–') }} m · {{ scene.sources.verticalDatum }}</p>
      </div>
    </template>
  </ElCard>
</template>

<style scoped>
.placing { cursor: crosshair; }
.geographic-view { display: flex; flex: 1; flex-direction: column; min-height: 350px; }
.geographic-view :deep(.el-card__body) { display: flex; flex: 1; min-height: 0; flex-direction: column; }
.geographic-header { justify-content: space-between; flex-wrap: wrap; }
.geographic-header h2 { font-size: 15px; margin: 0; }
.geographic-header .el-button + .el-button { margin-left: 0; }
.map-surface { flex: 1; min-height: 235px; background: #172b37; border-radius: 6px; overflow: hidden; }
.map-surface svg { display: block; width: 100%; height: 100%; }
.footprint { fill: #8debf033; stroke: #caf7ff; stroke-width: .85; vector-effect: non-scaling-stroke; }
.origin { fill: #ffd562; stroke: #14283e; stroke-width: 2px; vector-effect: non-scaling-stroke; }
.geographic-caption { display: flex; flex-wrap: wrap; align-items: baseline; gap: 3px 14px; color: var(--muted); font-size: 12px; padding-top: 8px; }
.geographic-caption p { margin: 0; }
.geographic-caption a { color: var(--accent); }
.geographic-immersive { position: relative; isolation: isolate; min-width: 0; min-height: 340px; }
.geographic-immersive :deep(.el-card__body) { padding: 0; min-height: 0; }
.geographic-immersive .map-surface { position: relative; min-height: 340px; }
.geographic-immersive .map-surface svg { position: absolute; inset: 0; }
.geographic-immersive .geographic-caption {
  position: absolute; inset-inline-start: 8px; inset-block-end: 8px; z-index: 1; max-width: calc(100% - 16px);
  padding: 3px 7px; border-radius: 5px; background: var(--scene-panel-surface); font-size: var(--type-meta); overflow-wrap: anywhere;
}
.map-zoom { position: absolute; inset-block-end: 42px; inset-inline-start: 50%; transform: translateX(-50%); display: flex; gap: 5px; }
.map-zoom .el-button { margin: 0; }
.geographic-immersive > :deep(.el-card__body > :is(p, .el-alert)) { margin: 12px; }
</style>
