<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  Cartesian2, Cartesian3, Cartographic, Cesium3DTileset, CesiumWidget, Credit, EllipsoidTerrainProvider,
  HeadingPitchRange, HeadingPitchRoll, ImageryLayer, Math as CesiumMath, Matrix4, Model, Rectangle,
  Resource, ScreenSpaceEventHandler, ScreenSpaceEventType, SingleTileImageryProvider, Transforms,
  type TerrainProvider,
} from 'cesium'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { addGlobeImagery, createGlobeTerrain, decodeHeightGrid } from '../../adapters/regionalGlobe'

export type SpatialLayerSpec = components['schemas']['SpatialLayerSpec']
export type SceneViewpoint = components['schemas']['SceneViewpoint']

const props = defineProps<{
  layers: SpatialLayerSpec[]
  extentBounds?: [number, number, number, number]
  initialViewpoint?: SceneViewpoint
  editableLayerId?: string
}>()

const emit = defineEmits<{
  status: [state: 'loading' | 'ready' | 'unavailable']
  loaded: [count: number]
  layerError: [message: string]
  anchorMove: [longitude: number, latitude: number]
}>()

const { api, t } = useWorkbench()
const host = ref<HTMLDivElement>()
const status = ref<'loading' | 'ready' | 'unavailable'>('loading')
const loadedCount = ref(0)
const layerErrors = ref<string[]>([])

let widget: CesiumWidget | undefined
let loadController: AbortController | undefined
let initialLoad: AbortController | undefined
let mouse: ScreenSpaceEventHandler | undefined
let dragging = false
const blobUrls: string[] = []
const imageryMap = new Map<string, ImageryLayer>()
const primitiveMap = new Map<string, Model | Cesium3DTileset>()
const tilesetOrigins = new Map<string, Matrix4>()
const terrainProviders = new Map<string, TerrainProvider>()
const ellipsoid = new EllipsoidTerrainProvider()

function authHeaders(): Record<string, string> {
  const headers: Record<string, string> = {}
  const auth = api.authorization()
  const ctx = api.sessionContext()
  if (auth) headers.Authorization = auth
  if (ctx) headers['X-IS3-Session-Context'] = ctx
  return headers
}

function clearDynamicLayers() {
  if (!widget || widget.isDestroyed()) return
  const scene = widget.scene
  for (const img of imageryMap.values()) {
    scene.imageryLayers.remove(img, true)
  }
  imageryMap.clear()
  for (const prim of primitiveMap.values()) {
    scene.primitives.remove(prim)
  }
  primitiveMap.clear()
  tilesetOrigins.clear()
  terrainProviders.clear()
  while (blobUrls.length) {
    const u = blobUrls.pop()
    if (u) URL.revokeObjectURL(u)
  }
  scene.terrainProvider = ellipsoid
}

function flyToViewpoint(vp: SceneViewpoint) {
  if (!widget || widget.isDestroyed()) return
  widget.camera.flyTo({
    destination: Cartesian3.fromDegrees(vp.longitude, vp.latitude, Math.max(50, vp.heightM)),
    orientation: {
      heading: CesiumMath.toRadians(vp.headingDeg ?? 0),
      pitch: CesiumMath.toRadians(vp.pitchDeg ?? -35),
      roll: 0,
    },
    duration: 0.6,
  })
}

function flyToExtent() {
  if (!widget || widget.isDestroyed()) return
  if (props.initialViewpoint) {
    flyToViewpoint(props.initialViewpoint)
    return
  }
  const b = props.extentBounds
    ?? props.layers.find(l => l.bounds?.length === 4)?.bounds as [number, number, number, number] | undefined
  if (b && b.length === 4) {
    const rect = Rectangle.fromDegrees(b[0], b[1], b[2], b[3])
    widget.camera.setView({ destination: rect })
    return
  }
  const anchored = props.layers.find(l => l.anchor)
  if (anchored?.anchor) {
    const target = anchorPosition(anchored.anchor)
    const primitive = primitiveMap.get(anchored.layerId)
    const radius = primitive instanceof Cesium3DTileset || primitive?.ready ? primitive.boundingSphere.radius : undefined
    widget.camera.lookAt(target, new HeadingPitchRange(0, CesiumMath.toRadians(-45), Math.max(30, (radius ?? 30) * 3.8)))
    widget.camera.lookAtTransform(Matrix4.IDENTITY)
  }
}

function groundHeight(longitude: number, latitude: number) {
  const scene = widget?.scene
  if (!scene) return undefined
  return scene.globe.getHeight(Cartographic.fromDegrees(longitude, latitude))
    ?? (scene.terrainProvider instanceof EllipsoidTerrainProvider ? 0 : undefined)
}

defineExpose({ flyToViewpoint, flyToExtent, groundHeight })

function anchorPosition(anchor: NonNullable<SpatialLayerSpec['anchor']>, defaultOffset = 0) {
  return Cartesian3.fromDegrees(anchor.longitude, anchor.latitude, anchor.heightM + (anchor.geoidOffsetM ?? defaultOffset))
}

function modelTransform(layer: SpatialLayerSpec) {
  const anchor = layer.anchor
  if (!anchor) return undefined
  const hpr = new HeadingPitchRoll(
    CesiumMath.toRadians(anchor.headingDeg ?? 0), CesiumMath.toRadians(anchor.pitchDeg ?? 0),
    CesiumMath.toRadians(anchor.rollDeg ?? 0),
  )
  return Transforms.headingPitchRollToFixedFrame(anchorPosition(anchor, layer.geoidOffsetM), hpr)
}

function applyTransforms() {
  if (!widget || widget.isDestroyed()) return
  for (const layer of props.layers) {
    const primitive = primitiveMap.get(layer.layerId)
    const matrix = modelTransform(layer)
    if (!primitive || !matrix) continue
    const scale = layer.anchor?.scale ?? 1
    if (primitive instanceof Model) {
      primitive.modelMatrix = matrix
      primitive.scale = scale
    } else {
      Matrix4.multiplyByUniformScale(matrix, scale, matrix)
      primitive.modelMatrix = Matrix4.multiply(matrix, tilesetOrigins.get(layer.layerId) ?? Matrix4.IDENTITY, matrix)
    }
  }
  widget.scene.requestRender()
}

function stopDrag() {
  if (widget && !widget.isDestroyed() && dragging) widget.scene.screenSpaceCameraController.enableInputs = true
  dragging = false
}

function configureDrag() {
  if (!widget) return
  const scene = widget.scene
  mouse = new ScreenSpaceEventHandler(scene.canvas)
  mouse.setInputAction(({ position }: { position: Cartesian2 }) => {
    const primitive = props.editableLayerId && primitiveMap.get(props.editableLayerId)
    if (!primitive) return
    const pick = scene.pick(position) as { primitive?: unknown; tileset?: unknown } | undefined
    if (pick?.primitive !== primitive && pick?.tileset !== primitive) return
    dragging = true
    scene.screenSpaceCameraController.enableInputs = false
  }, ScreenSpaceEventType.LEFT_DOWN)
  mouse.setInputAction(({ endPosition }: { endPosition: Cartesian2 }) => {
    if (!dragging) return
    const ray = scene.camera.getPickRay(endPosition)
    const point = ray && scene.globe.pick(ray, scene)
    if (!point) return
    const target = Cartographic.fromCartesian(point)
    emit('anchorMove', Number(CesiumMath.toDegrees(target.longitude).toFixed(8)), Number(CesiumMath.toDegrees(target.latitude).toFixed(8)))
  }, ScreenSpaceEventType.MOUSE_MOVE)
  mouse.setInputAction(stopDrag, ScreenSpaceEventType.LEFT_UP)
}

async function syncLayers() {
  if (!widget || widget.isDestroyed()) return
  loadController?.abort()
  const controller = new AbortController()
  loadController = controller
  const signal = controller.signal

  clearDynamicLayers()
  layerErrors.value = []
  loadedCount.value = 0
  status.value = 'loading'
  emit('status', 'loading')

  const scene = widget.scene
  let ready = 0

  for (const layer of props.layers) {
    if (signal.aborted) return
    try {
      if (layer.kind === 'terrain') {
        const res = await api.readFile(layer.asset, signal)
        const doc = await res.json() as {
          bounds: [number, number, number, number]
          columns: number
          rows: number
          heightsCm?: string
          heightsM?: string
          credit?: string
        }
        if (signal.aborted) return
        const grid = doc.heightsCm
          ? decodeHeightGrid(doc, doc.heightsCm, 0.01)
          : doc.heightsM
            ? decodeHeightGrid(doc, doc.heightsM, 1)
            : undefined
        if (!grid) throw new Error(t('地形资产缺少高程数据', 'Terrain asset has no elevation data'))
        terrainProviders.set(layer.layerId, createGlobeTerrain(grid, undefined, new Credit(layer.credit || doc.credit || 'Owned DEM')))
        ready++
      } else if (layer.kind === 'imagery') {
        const bounds = (layer.bounds?.length === 4 ? layer.bounds : props.extentBounds) as [number, number, number, number] | undefined
        if (!bounds) continue
        const res = await api.readFile(layer.asset, signal)
        const url = URL.createObjectURL(await res.blob())
        blobUrls.push(url)
        const provider = await SingleTileImageryProvider.fromUrl(url, {
          rectangle: Rectangle.fromDegrees(bounds[0], bounds[1], bounds[2], bounds[3]),
          credit: new Credit(layer.credit || layer.name),
        })
        if (signal.aborted) return
        const imgLayer = new ImageryLayer(provider, {
          alpha: layer.opacity ?? 1,
          show: layer.visible,
        })
        scene.imageryLayers.add(imgLayer)
        imageryMap.set(layer.layerId, imgLayer)
        ready++
      } else if (layer.kind === 'model') {
        const url = layer.entryFileKey
          ? api.bundleEntryUrl(layer.asset, layer.entryFileKey)
          : api.assetUrl(layer.asset)
        const resource = new Resource({ url, headers: authHeaders() })
        const anchor = layer.anchor
        const lon = anchor?.longitude ?? (props.extentBounds ? (props.extentBounds[0] + props.extentBounds[2]) / 2 : 120.2)
        const lat = anchor?.latitude ?? (props.extentBounds ? (props.extentBounds[1] + props.extentBounds[3]) / 2 : 30.2)
        const modelMatrix = modelTransform(layer) ?? Transforms.eastNorthUpToFixedFrame(Cartesian3.fromDegrees(lon, lat))
        const model = await Model.fromGltfAsync({
          url: resource,
          modelMatrix,
          scale: anchor?.scale ?? 1,
          show: layer.visible,
        })
        if (signal.aborted) { model.destroy(); return }
        scene.primitives.add(model)
        primitiveMap.set(layer.layerId, model)
        ready++
      } else if (layer.kind === 'tileset3d') {
        const entryKey = layer.entryFileKey
        if (!entryKey) throw new Error(t('3D Tiles 图层缺少入口文件键', '3D Tiles layer missing entryFileKey'))
        const url = api.bundleEntryUrl(layer.asset, entryKey)
        const resource = new Resource({ url, headers: authHeaders() })
        const tileset = await Cesium3DTileset.fromUrl(resource, {
          show: layer.visible,
        })
        if (signal.aborted) { tileset.destroy(); return }
        const center = tileset.boundingSphere.center
        if (Cartesian3.magnitude(center) > 6_000_000) {
          const original = Transforms.eastNorthUpToFixedFrame(center)
          tilesetOrigins.set(layer.layerId, Matrix4.inverseTransformation(original, new Matrix4()))
        }
        scene.primitives.add(tileset)
        primitiveMap.set(layer.layerId, tileset)
        ready++
      }
    } catch (err) {
      if (signal.aborted) return
      const msg = `${layer.name} (${layer.asset.assetId} v${layer.asset.version}): ${err instanceof Error ? err.message : String(err)}`
      layerErrors.value.push(msg)
      emit('layerError', msg)
    }
  }

  if (signal.aborted) return
  applyTransforms()
  applyVisibilityAndOpacity()
  loadedCount.value = ready
  status.value = 'ready'
  emit('loaded', ready)
  emit('status', 'ready')
  flyToExtent()
  scene.requestRender()
}

function applyVisibilityAndOpacity() {
  if (!widget || widget.isDestroyed()) return
  const terrain = [...props.layers].reverse().find(layer => layer.visible && terrainProviders.has(layer.layerId))
  const provider = terrain ? terrainProviders.get(terrain.layerId) : ellipsoid
  if (provider && widget.scene.terrainProvider !== provider) widget.scene.terrainProvider = provider
  for (const layer of props.layers) {
    const img = imageryMap.get(layer.layerId)
    if (img) {
      img.show = layer.visible
      img.alpha = layer.opacity ?? 1
    }
    const prim = primitiveMap.get(layer.layerId)
    if (prim) {
      prim.show = layer.visible
    }
  }
  widget.scene.requestRender()
}

onMounted(async () => {
  if (!host.value) return
  try {
    widget = new CesiumWidget(host.value, {
      baseLayer: false,
      terrainProvider: new EllipsoidTerrainProvider(),
      requestRenderMode: true,
      maximumRenderTimeChange: Infinity,
      useBrowserRecommendedResolution: true,
    })
    widget.scene.globe.depthTestAgainstTerrain = false
    configureDrag()
    initialLoad = new AbortController()
    await addGlobeImagery(widget.scene, api, initialLoad.signal)
    if (initialLoad.signal.aborted) return
    await syncLayers()
  } catch (err) {
    status.value = 'unavailable'
    emit('status', 'unavailable')
    emit('layerError', err instanceof Error ? err.message : t('三维地球视口初始化失败', '3D globe initialization failed'))
  }
})

const layerStructureKey = () => JSON.stringify(props.layers.map(l => [l.layerId, l.kind, l.asset, l.entryFileKey, l.bounds]))

watch(layerStructureKey, () => {
  if (widget && !widget.isDestroyed()) void syncLayers()
})

watch(() => props.layers.map(l => [l.layerId, l.visible, l.opacity]), () => {
  applyVisibilityAndOpacity()
}, { deep: true })
watch(() => props.layers.map(l => [l.anchor, l.geoidOffsetM]), applyTransforms, { deep: true })
watch(() => props.editableLayerId, stopDrag)

onBeforeUnmount(() => {
  initialLoad?.abort()
  loadController?.abort()
  stopDrag()
  mouse?.destroy()
  clearDynamicLayers()
  if (widget && !widget.isDestroyed()) widget.destroy()
})
</script>

<template>
  <div class="spatial-viewport" data-testid="spatial-layer-viewport" :data-state="status" :data-loaded-layers="loadedCount">
    <div ref="host" class="spatial-canvas" />
    <div v-if="status === 'loading'" class="spatial-overlay" role="status">
      {{ t('正在加载纯空间多图层…', 'Loading spatial layers…') }}
    </div>
    <div v-else-if="status === 'unavailable'" class="spatial-overlay" role="alert">
      {{ t('当前浏览器无法初始化 Cesium 三维视口。', 'Unable to initialize Cesium 3D viewport in this browser.') }}
    </div>
    <div v-if="layerErrors.length" class="spatial-errors" role="alert">
      <div v-for="(err, idx) in layerErrors" :key="idx">{{ err }}</div>
    </div>
  </div>
</template>

<style scoped>
.spatial-viewport { position: relative; flex: 1; width: 100%; height: 100%; min-height: 340px; background: #10202d; overflow: hidden; }
.spatial-canvas { position: absolute; inset: 0; width: 100%; height: 100%; }
.spatial-canvas :deep(.cesium-widget),
.spatial-canvas :deep(.cesium-widget canvas) { width: 100%; height: 100%; display: block; }
.spatial-overlay { position: absolute; inset: auto 12% 46%; padding: 10px 14px; border-radius: 6px; background: #152535e6; color: #e8f0f6; text-align: center; font-size: 13px; }
.spatial-errors { position: absolute; inset-inline: 12px; bottom: 10px; max-height: 90px; overflow: auto; padding: 6px 10px; border-radius: 6px; background: #5a1d1de6; color: #ffe4e4; font-size: 12px; }
</style>
