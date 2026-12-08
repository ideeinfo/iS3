<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useWorkbench } from '../../workbench/context'
import type { GeographicScene } from './geographicScene'
import type { MarkerCoordinate } from '../iot/pointCatalog'

const props = defineProps<{ scene: GeographicScene; photo?: string; placing?: boolean; marker?: MarkerCoordinate; pointLabel?: string }>()
const emit = defineEmits<{ ready: [available: boolean]; place: [coordinate: MarkerCoordinate]; miss: []; retry: [] }>()
const { locale, theme, t } = useWorkbench()
const host = ref<HTMLDivElement>()
const marker = ref<HTMLDivElement>()
const state = ref<'loading' | 'ready' | 'unavailable'>('loading')
const lifetime = new AbortController()
let dispose: (() => void) | undefined
let rotate: (() => void) | undefined
let fit: (() => void) | undefined
let zoom: ((factor: number) => void) | undefined
let refresh: (() => void) | undefined

async function open() {
  let texture: import('three').Texture | undefined
  try {
    const [three, { OrbitControls }] = await Promise.all([import('three'), import('three/addons/controls/OrbitControls.js')])
    const container = host.value
    if (!container || lifetime.signal.aborted) return
    if (props.photo) {
      texture = await new three.TextureLoader().loadAsync(props.photo)
      if (lifetime.signal.aborted) { texture.dispose(); return }
      texture.colorSpace = three.SRGBColorSpace
    }
    const { widthM, heightM, grid, bounds, crs, footprints } = props.scene
    const [west, south, east, north] = bounds
    const span = Math.max(widthM, heightM)
    const [low, high] = grid.nativeRangeM
    const spanZ = Math.max(high - low, 1)
    const centerZ = (low + high) / 2
    const geometry = new three.BufferGeometry()
    const columns = grid.cols + 2
    const rows = grid.rows + 2
    const vertices = new Float32Array(rows * columns * 3)
    const colors = new Float32Array(vertices.length)
    const uvs = new Float32Array(rows * columns * 2)
    const heights: (number | null)[] = []
    const triangles: number[] = []
    const ground = new three.Color('#356755')
    const peak = new three.Color('#e4ca8c')
    const color = new three.Color()
    function heightAt(u: number, v: number) {
      const row = Math.min(grid.rows - 1, Math.floor(v * grid.rows))
      const column = Math.min(grid.cols - 1, Math.floor(u * grid.cols))
      return grid.heights[row * grid.cols + column]
    }
    for (let index = 0; index < rows * columns; index++) {
      const column = index % columns
      const row = Math.floor(index / columns)
      const u = Math.max(0, Math.min(1, (column - .5) / grid.cols))
      const v = Math.max(0, Math.min(1, (row - .5) / grid.rows))
      const height = heightAt(u, v)
      heights[index] = height
      const elevation = height ?? centerZ
      vertices.set([(u - .5) * widthM, elevation - centerZ, (v - .5) * heightM], index * 3)
      uvs.set([u, 1 - v], index * 2)
      color.copy(ground).lerp(peak, (elevation - low) / spanZ)
      colors.set([color.r, color.g, color.b], index * 3)
      if (!column || !row) continue
      const above = index - columns
      const left = index - 1
      const aboveLeft = above - 1
      if ([aboveLeft, left, above].every(vertex => heights[vertex] != null)) triangles.push(aboveLeft, left, above)
      if ([above, left, index].every(vertex => heights[vertex] != null)) triangles.push(above, left, index)
    }
    if (!triangles.length) throw new Error('没有可绘制的高程网格')
    geometry.setAttribute('position', new three.BufferAttribute(vertices, 3))
    geometry.setAttribute('color', new three.BufferAttribute(colors, 3))
    geometry.setAttribute('uv', new three.BufferAttribute(uvs, 2))
    geometry.setIndex(triangles)
    geometry.computeVertexNormals()
    const renderer = new three.WebGLRenderer({ antialias: true })
    const world = new three.Scene()
    const camera = new three.PerspectiveCamera(43, 1, span / 3000, span * 15)
    const controls = new OrbitControls(camera, renderer.domElement)
    const material = texture ? new three.MeshBasicMaterial({ map: texture, side: three.DoubleSide })
      : new three.MeshStandardMaterial({ vertexColors: true, roughness: 1, side: three.DoubleSide })
    const terrain = new three.Mesh(geometry, material)
    const sun = new three.DirectionalLight('#fff0ce', 2.1)
    sun.position.set(-.8 * span, span, -.6 * span)
    world.add(terrain, sun, new three.HemisphereLight('#daeaff', '#4a584c', 1.6))
    const outlinePositions: number[] = []
    if (texture) for (const polygon of footprints) for (const ring of polygon) {
      for (let i = 0; i < ring.length; i++) {
        const start = ring[i], end = ring[(i + 1) % ring.length]
        const z1 = heightAt(start[0], start[1]), z2 = heightAt(end[0], end[1])
        if (z1 == null || z2 == null) continue
        outlinePositions.push((start[0] - .5) * widthM, z1 - centerZ + .4, (start[1] - .5) * heightM,
          (end[0] - .5) * widthM, z2 - centerZ + .4, (end[1] - .5) * heightM)
      }
    }
    const outlinesGeometry = new three.BufferGeometry()
    outlinesGeometry.setAttribute('position', new three.Float32BufferAttribute(outlinePositions, 3))
    const outlinesMaterial = new three.LineBasicMaterial({ color: '#a8f0ff', opacity: .6, transparent: true })
    if (outlinePositions.length) world.add(new three.LineSegments(outlinesGeometry, outlinesMaterial))
    renderer.setPixelRatio(Math.min(devicePixelRatio, 2))
    const canvas = renderer.domElement
    canvas.dataset.testid = texture ? 'p09-gis-canvas' : 'p17-terrain-canvas'
    canvas.setAttribute('role', 'img')
    const ray = new three.Raycaster()
    const pointer = new three.Vector2()
    const down = new three.Vector3(0, -1, 0)
    const pinOrigin = new three.Vector3()
    const render = () => {
      renderer.render(world, camera)
      canvas.dataset.camera = [...camera.position.toArray(), ...controls.target.toArray()].map(value => value.toFixed(4)).join(',')
      const loc = props.marker, pin = marker.value
      if (!pin) return
      pin.hidden = true
      if (!loc || loc.crs !== crs) return
      const u = (loc.e - west) / (east - west), v = (north - loc.n) / (north - south)
      if (u < 0 || u > 1 || v < 0 || v > 1) return
      ray.set(pinOrigin.set((u - .5) * widthM, high - centerZ + 1, (v - .5) * heightM), down)
      const surface = ray.intersectObject(terrain)[0]
      if (!surface) return
      const p = surface.point.project(camera)
      if (Math.abs(p.x) > 1 || Math.abs(p.y) > 1 || Math.abs(p.z) > 1) return
      pin.style.left = ((p.x + 1) / 2 * 100) + '%'
      pin.style.top = ((1 - p.y) / 2 * 100) + '%'
      pin.hidden = false
    }
    refresh = () => {
      world.background = new three.Color(theme.value === 'dark' ? '#111f2c' : '#e7eef4')
      canvas.setAttribute('aria-label', texture ? t('GIS 影像与地形', 'GIS imagery and terrain')
        : t('公开高程三维地形', '3D terrain from public elevation'))
      render()
    }
    controls.minDistance = texture ? Math.max(.75, span / 1000) : span * .12
    controls.maxDistance = span * 4
    controls.maxPolarAngle = Math.PI * .48
    zoom = factor => {
      const delta = camera.position.clone().sub(controls.target)
      const distance = Math.max(controls.minDistance, Math.min(controls.maxDistance, delta.length() * factor))
      camera.position.copy(controls.target).add(delta.setLength(distance))
      controls.update()
      render()
    }
    if (texture) {
      const signal = lifetime.signal
      let click: { id: number; x: number; y: number } | undefined
      canvas.tabIndex = 0
      controls.listenToKeyEvents(canvas)
      canvas.addEventListener('keydown', event => {
        if (event.key === '+' || event.key === '=' || event.key === '-') {
          event.preventDefault()
          zoom?.(event.key === '-' ? 1.25 : .8)
        }
      }, { signal })
      canvas.addEventListener('pointerdown', event => {
        if (!props.placing || !event.isPrimary || event.button !== 0) { click = undefined; return }
        click = { id: event.pointerId, x: event.clientX, y: event.clientY }
      }, { signal })
      canvas.addEventListener('pointermove', event => {
        if (click && Math.hypot(event.clientX - click.x, event.clientY - click.y) > 5) click = undefined
      }, { signal })
      canvas.addEventListener('pointercancel', () => { click = undefined }, { signal })
      canvas.addEventListener('pointerup', event => {
        const down = click
        click = undefined
        if (!props.placing || !down || event.pointerId !== down.id
          || Math.hypot(event.clientX - down.x, event.clientY - down.y) > 5) return
        const rect = canvas.getBoundingClientRect()
        pointer.set((event.clientX - rect.left) / rect.width * 2 - 1, 1 - (event.clientY - rect.top) / rect.height * 2)
        ray.setFromCamera(pointer, camera)
        const hit = ray.intersectObject(terrain)[0]?.point
        if (!hit) { emit('miss'); return }
        const u = Math.max(0, Math.min(1, hit.x / widthM + .5))
        const v = Math.max(0, Math.min(1, hit.z / heightM + .5))
        const elevation = heightAt(u, v)
        if (elevation == null || !Number.isFinite(elevation)) { emit('miss'); return }
        emit('place', { e: west + u * (east - west), n: north - v * (north - south), u: elevation, crs })
      }, { signal })
    }
    fit = () => {
      controls.target.set(0, 0, 0)
      camera.position.set(span * .74, span * .71, span * .8)
      controls.update()
      render()
    }
    rotate = () => {
      camera.position.sub(controls.target).applyAxisAngle(camera.up, Math.PI / 10).add(controls.target)
      controls.update()
      render()
    }
    const resize = () => {
      camera.aspect = container.clientWidth / Math.max(1, container.clientHeight)
      camera.updateProjectionMatrix()
      renderer.setSize(container.clientWidth, container.clientHeight)
      render()
    }
    const observer = new ResizeObserver(resize)
    dispose = () => {
      observer.disconnect()
      controls.dispose()
      geometry.dispose()
      material.dispose()
      outlinesGeometry.dispose()
      outlinesMaterial.dispose()
      canvas.remove()
      renderer.dispose()
      renderer.forceContextLoss()
    }
    controls.addEventListener('change', render)
    container.append(renderer.domElement)
    observer.observe(container)
    resize()
    fit()
    refresh()
    state.value = 'ready'
    emit('ready', true)
  } catch {
    dispose?.()
    if (!lifetime.signal.aborted) {
      state.value = 'unavailable'
      emit('ready', false)
    }
  } finally {
    if (state.value !== 'ready') texture?.dispose()
    else lifetime.signal.addEventListener('abort', () => texture?.dispose(), { once: true })
  }
}

watch([theme, locale, () => props.marker], () => refresh?.(), { flush: 'post' })
onMounted(() => { void open() })
onBeforeUnmount(() => {
  lifetime.abort()
  dispose?.()
})
</script>

<template>
  <div class="terrain-preview" :class="{ 'terrain-placing': placing }" :data-state="state"
    :data-testid="photo ? 'p09-gis-viewport' : 'p17-geographic-terrain'">
    <div v-show="state !== 'unavailable'" ref="host" class="terrain-surface"></div>
    <div v-if="photo" ref="marker" class="terrain-marker" hidden data-testid="gis-focus">{{ pointLabel }}</div>
    <div v-if="state === 'ready' && photo" class="map-actions">
      <div class="case-row">
        <ElButton size="small" :aria-label="t('缩小地图', 'Zoom out')" @click="zoom?.(1.25)">−</ElButton>
        <ElButton size="small" :aria-label="t('放大地图', 'Zoom in')" @click="zoom?.(.8)">+</ElButton>
        <ElButton size="small" @click="fit?.()">{{ t('重置视点', 'Reset view') }}</ElButton>
      </div>
      <small>{{ t('左键旋转 · 右键平移 · 滚轮缩放', 'Left-drag to orbit · Right-drag to pan · Scroll to zoom') }}</small>
    </div>
    <div v-else-if="state === 'ready'" class="terrain-actions">
      <ElButton size="small" @click="rotate?.()">{{ t('旋转视点', 'Rotate view') }}</ElButton>
      <ElButton size="small" @click="fit?.()">{{ t('重置视点', 'Reset view') }}</ElButton>
    </div>
    <ElEmpty v-else-if="state === 'unavailable'" :image-size="60"
      :description="t('三维地形暂不可用，请核对浏览器的 WebGL 支持。', '3D terrain is unavailable. Check WebGL support in your browser.')">
      <ElButton v-if="photo" size="small" @click="emit('retry')">{{ t('重试', 'Retry') }}</ElButton>
    </ElEmpty>
    <p v-else class="terrain-status" role="status">{{ t('正在创建三维地形…', 'Preparing the 3D terrain…') }}</p>
  </div>
</template>

<style scoped>
.terrain-preview { position: relative; flex: 1; min-height: 235px; }
.terrain-surface { position: absolute; inset: 0; overflow: hidden; border-radius: 6px; }
.terrain-actions { position: absolute; inset: 10px 10px auto auto; }
.terrain-status { position: absolute; inset: 1rem auto auto 1rem; }
.terrain-surface :deep(canvas) { display: block; cursor: grab; touch-action: none; }
.terrain-placing .terrain-surface :deep(canvas) { cursor: crosshair; }
.terrain-surface :deep(canvas:focus-visible) { outline: 2px solid var(--accent); outline-offset: -3px; }
.terrain-marker { position: absolute; z-index: 1; transform: translate(-50%, -100%); pointer-events: none;
  background: var(--accent); color: var(--on-accent, white); border: 2px solid white; padding: 2px 7px; border-radius: 12px; }
.map-actions { position: absolute; z-index: 1; inset-block-end: 8px; inset-inline-start: 50%; transform: translateX(-50%);
  display: grid; gap: 4px; justify-items: center; width: max-content; max-width: calc(100% - 16px); text-align: center; }
.map-actions .case-row { gap: 5px; }
.map-actions .el-button { margin: 0; }
.map-actions small { border-radius: 10px; padding: 3px 7px; background: var(--scene-panel-surface); }
</style>
