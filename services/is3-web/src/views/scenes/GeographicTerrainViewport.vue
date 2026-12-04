<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useWorkbench } from '../../workbench/context'
import type { GeographicScene } from './geographicScene'

const props = defineProps<{ scene: GeographicScene }>()
const { locale, theme, t } = useWorkbench()
const host = ref<HTMLDivElement>()
const state = ref<'loading' | 'ready' | 'unavailable'>('loading')
const lifetime = new AbortController()
let dispose: (() => void) | undefined
let rotate: (() => void) | undefined
let fit: (() => void) | undefined
let refresh: (() => void) | undefined

async function open() {
  try {
    const [three, { OrbitControls }] = await Promise.all([import('three'), import('three/addons/controls/OrbitControls.js')])
    const container = host.value
    if (!container || lifetime.signal.aborted) return
    const { widthM, heightM, grid } = props.scene
    const span = Math.max(widthM, heightM)
    const [low, high] = grid.nativeRangeM
    const spanZ = Math.max(high - low, 1)
    const centerZ = (low + high) / 2
    const geometry = new three.BufferGeometry()
    const vertices = new Float32Array(grid.heights.length * 3)
    const colors = new Float32Array(vertices.length)
    const triangles: number[] = []
    const ground = new three.Color('#356755')
    const peak = new three.Color('#e4ca8c')
    const color = new three.Color()
    grid.heights.forEach((height, index) => {
      const column = index % grid.cols
      const row = Math.floor(index / grid.cols)
      const elevation = height ?? centerZ
      vertices.set([((column + .5) / grid.cols - .5) * widthM,
        elevation - centerZ, ((row + .5) / grid.rows - .5) * heightM], index * 3)
      color.copy(ground).lerp(peak, (elevation - low) / spanZ)
      colors.set([color.r, color.g, color.b], index * 3)
      if (!column || !row) return
      const north = index - grid.cols
      const west = index - 1
      const northwest = north - 1
      if ([northwest, west, north].every(vertex => grid.heights[vertex] != null)) triangles.push(northwest, west, north)
      if ([north, west, index].every(vertex => grid.heights[vertex] != null)) triangles.push(north, west, index)
    })
    if (!triangles.length) throw new Error('没有可绘制的高程网格')
    geometry.setAttribute('position', new three.BufferAttribute(vertices, 3))
    geometry.setAttribute('color', new three.BufferAttribute(colors, 3))
    geometry.setIndex(triangles)
    geometry.computeVertexNormals()
    const renderer = new three.WebGLRenderer({ antialias: true })
    const world = new three.Scene()
    const camera = new three.PerspectiveCamera(43, 1, span / 3000, span * 15)
    const controls = new OrbitControls(camera, renderer.domElement)
    const material = new three.MeshStandardMaterial({ vertexColors: true, roughness: 1, side: three.DoubleSide })
    const terrain = new three.Mesh(geometry, material)
    const sun = new three.DirectionalLight('#fff0ce', 2.1)
    sun.position.set(-.8 * span, span, -.6 * span)
    world.add(terrain, sun, new three.HemisphereLight('#daeaff', '#4a584c', 1.6))
    renderer.setPixelRatio(Math.min(devicePixelRatio, 2))
    renderer.domElement.dataset.testid = 'p17-terrain-canvas'
    renderer.domElement.setAttribute('role', 'img')
    const render = () => renderer.render(world, camera)
    refresh = () => {
      world.background = new three.Color(theme.value === 'dark' ? '#111f2c' : '#e7eef4')
      renderer.domElement.setAttribute('aria-label', t('公开高程三维地形', '3D terrain from public elevation'))
      render()
    }
    controls.minDistance = span * .12
    controls.maxDistance = span * 4
    controls.maxPolarAngle = Math.PI * .48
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
      renderer.domElement.remove()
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
  } catch {
    dispose?.()
    if (!lifetime.signal.aborted) state.value = 'unavailable'
  }
}

watch([theme, locale], () => refresh?.())
onMounted(() => { void open() })
onBeforeUnmount(() => {
  lifetime.abort()
  dispose?.()
})
</script>

<template>
  <div class="terrain-preview" :data-state="state" data-testid="p17-geographic-terrain">
    <div v-show="state !== 'unavailable'" ref="host" class="terrain-surface"></div>
    <div v-if="state === 'ready'" class="terrain-actions">
      <ElButton size="small" @click="rotate?.()">{{ t('旋转视点', 'Rotate view') }}</ElButton>
      <ElButton size="small" @click="fit?.()">{{ t('重置视点', 'Reset view') }}</ElButton>
    </div>
    <ElEmpty v-else-if="state === 'unavailable'" :image-size="60"
      :description="t('三维地形暂不可用，请核对浏览器的 WebGL 支持。', '3D terrain is unavailable. Check WebGL support in your browser.')" />
    <p v-else class="terrain-status" role="status">{{ t('正在创建三维地形…', 'Preparing the 3D terrain…') }}</p>
  </div>
</template>

<style scoped>
.terrain-preview { position: relative; flex: 1; min-height: 235px; }
.terrain-surface { position: absolute; inset: 0; overflow: hidden; border-radius: 6px; }
.terrain-actions { position: absolute; inset: 10px 10px auto auto; }
.terrain-status { position: absolute; inset: 1rem auto auto 1rem; }
</style>
