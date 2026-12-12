<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { Camera, Material, Mesh, Object3D, Texture } from 'three'
import { useWorkbench } from '../../workbench/context'
import { PlatformError } from '../../api/platformClient'
import {
  addEngineeringLighting,
  computeUprightViewDirection,
  detectModelFormat,
  normalizeMaterialsAndNormals,
  normalizeModelToYUpMeters,
  parseFbxGlobalSettings,
} from './modelNormalization'
import { geographicAssets } from './geographicScene'
import { buildGisBasemapLayer, fetchGisBasemapAssets, type GisBasemapHandle } from './gisBasemapLayer'
import type { GisPlacement, ModelLayerSpec } from './sceneProfiles'

import type { ModelPart, ModelXYZ } from '../iot/pointCatalog'

export interface ViewportCameraState {
  position: [number, number, number]
  target: [number, number, number]
}

const props = withDefaults(defineProps<{
  layers?: readonly ModelLayerSpec[]
  layerVisibility?: Record<string, boolean>
  showBeacons?: boolean
  enableGisBasemap?: boolean
  showGisBasemap?: boolean
  showGisFootprints?: boolean
  gisPlacement?: GisPlacement
  allowedIds: string[]
  optionalObjectIds?: readonly string[]
  colors: Record<string, string | undefined>
  selected: string
  viewAngle: number
  cameraDirection?: [number, number, number]
  initialCameraState?: ViewportCameraState
  immersive?: boolean
  markerLabel?: string
  markerAlert?: boolean
  markerPosition?: ModelXYZ
  catalogParts?: boolean
  placing?: boolean
  pickLabels?: string[]
  viewportId?: string
}>(), {
  showBeacons: true,
  enableGisBasemap: false,
  showGisBasemap: true,
  showGisFootprints: true,
})

type Anchor = [number, number, number]
const emit = defineEmits<{ pick: [objectId: string]; catalog: [parts: ModelPart[]]; place: [id: string, location: Anchor]; miss: []; ready: [anchors: Record<string, Anchor>, bytes: number] }>()
const { api, locale, project, theme, t } = useWorkbench()
const host = ref<HTMLDivElement>()
const status = ref<'loading' | 'ready' | 'unavailable'>('loading')
const gisAttribution = ref('')
const gisStatus = ref<'idle' | 'ready' | 'unavailable'>('idle')
const loadingPhase = ref<'downloading' | 'parsing'>('downloading')
const loadedBytes = ref(0)
const totalBytes = ref(0)
const downloadPercent = computed(() => totalBytes.value > 0
  ? Math.min(100, Math.round(loadedBytes.value * 100 / totalBytes.value)) : 0)
const detail = ref<'denied' | 'missing' | 'incompatible'>()

const effectiveLayers = computed(() => (props.layers ?? []).filter(layer => layer.assetId && layer.version))

const primaryAssetId = computed(() =>
  effectiveLayers.value.find(layer => layer.role === 'interactive')?.assetId
  ?? effectiveLayers.value[0]?.assetId
  ?? '',
)
const referenceAssetId = computed(() =>
  effectiveLayers.value.find(layer => layer.role === 'reference')?.assetId,
)
const isComposite = computed(() => effectiveLayers.value.length > 1)
const displayAssetTitle = computed(() =>
  effectiveLayers.value.map(layer => layer.assetId).join(' + '),
)

function formatMiB(bytes: number) {
  return `${(bytes / (1024 * 1024)).toFixed(1)} MiB`
}

async function readStreamWithProgress(
  response: Response,
  signal: AbortSignal,
  onProgress: (loaded: number, total: number) => void,
): Promise<ArrayBuffer> {
  const headerLength = Number(response.headers.get('X-IS3-Model-Bytes') ?? response.headers.get('Content-Length') ?? 0)
  const expectedTotal = Number.isFinite(headerLength) && headerLength > 0 ? headerLength : 0
  onProgress(0, expectedTotal)
  const reader = response.body?.getReader()
  if (!reader) {
    const buffer = await response.arrayBuffer()
    onProgress(buffer.byteLength, expectedTotal || buffer.byteLength)
    return buffer
  }
  const chunks: Uint8Array[] = []
  let received = 0
  try {
    while (true) {
      if (signal.aborted) {
        await reader.cancel().catch(() => {})
        throw new DOMException('Aborted', 'AbortError')
      }
      const { done, value } = await reader.read()
      if (done) break
      if (value) {
        chunks.push(value)
        received += value.byteLength
        onProgress(received, expectedTotal)
      }
    }
  } finally {
    reader.releaseLock()
  }
  const combined = new Uint8Array(received)
  let offset = 0
  for (const chunk of chunks) {
    combined.set(chunk, offset)
    offset += chunk.byteLength
  }
  onProgress(received, expectedTotal || received)
  return combined.buffer
}

let dispose: (() => void) | undefined
let updateAppearance: (() => void) | undefined
let updateColors: (() => void) | undefined
let updateLayerVisibilities: (() => void) | undefined
let rotate: ((degrees: number) => void) | undefined
let fit: (() => void) | undefined
let zoom: ((multiplier: number) => void) | undefined
let repaint: (() => void) | undefined
let getCameraState: (() => ViewportCameraState | undefined) | undefined
let setCameraState: ((state: ViewportCameraState) => void) | undefined
let focusObjectById: ((id: string, position?: Anchor) => void) | undefined
let pendingFocus: { id: string; position?: Anchor } | undefined
const highlight = ref<{ left: string; top: string }>()
function focusObject(id: string, position?: Anchor) {
  if (focusObjectById) focusObjectById(id, position)
  else pendingFocus = { id, position }
}
const projectedMarkers = ref<{ id: string; left: string; top: string }[]>([])
const lifetime = new AbortController()

function releaseModel(root: Object3D) {
  const released = new Set<Material | Texture>()
  root.traverse(node => {
    if (!(node as Mesh).isMesh) return
    const mesh = node as Mesh
    mesh.geometry?.dispose()
    for (const material of [mesh.material].flat()) {
      if (!material || released.has(material)) continue
      for (const value of Object.values(material)) {
        const texture = value as Texture
        if (texture?.isTexture && !released.has(texture)) {
          texture.dispose()
          released.add(texture)
        }
      }
      material.dispose()
      released.add(material)
    }
  })
}

async function open() {
  if (!effectiveLayers.value.length) return
  status.value = 'loading'
  gisStatus.value = 'idle'
  gisAttribution.value = ''
  loadingPhase.value = 'downloading'
  loadedBytes.value = 0
  totalBytes.value = 0
  detail.value = undefined
  projectedMarkers.value = []
  await nextTick()
  const element = host.value
  if (!element || lifetime.signal.aborted) return

  const layerSpecs = effectiveLayers.value
  const progressByLayer = new Map<string, { loaded: number; total: number }>()
  const syncProgress = () => {
    let loaded = 0
    let total = 0
    let allKnown = true
    for (const entry of progressByLayer.values()) {
      loaded += entry.loaded
      if (entry.total > 0) total += entry.total
      else allKnown = false
    }
    loadedBytes.value = loaded
    totalBytes.value = allKnown && total > 0 ? total : 0
  }

  try {
    const gisAssets = props.enableGisBasemap
      ? fetchGisBasemapAssets(api,String(project.currentProjectId),lifetime.signal,geographicAssets(project.setup))
      : Promise.resolve(null)
    const [layerBuffers, three, { FBXLoader }, { OrbitControls }] = await Promise.all([
      Promise.all(layerSpecs.map(async spec => {
        progressByLayer.set(spec.id, { loaded: 0, total: 0 })
        const response = await api.readFile({ assetId: spec.assetId, version: spec.version }, lifetime.signal, undefined, 'scene-model')
        const bytes = await readStreamWithProgress(response, lifetime.signal, (loaded, total) => {
          progressByLayer.set(spec.id, { loaded, total })
          syncProgress()
        })
        return { spec, bytes, isPreview:response.headers.has("X-IS3-Model-Bytes") }
      })),
      import('three'),
      import('three/addons/loaders/FBXLoader.js'),
      import('three/addons/controls/OrbitControls.js'),
    ])
    if (lifetime.signal.aborted) return
    loadingPhase.value = 'parsing'

    const renderer = new three.WebGLRenderer({ antialias: true, preserveDrawingBuffer: true })
    if (props.immersive) renderer.domElement.tabIndex = 0
    const layerRoots = new Map<string, Object3D>()
    let beaconGroup: Object3D | undefined
    let gisLayer: GisBasemapHandle | undefined
    let observer: ResizeObserver | undefined
    let controls: InstanceType<typeof OrbitControls> | undefined
    const replacements = new Map<Mesh, { original: Material | Material[]; tinted: InstanceType<typeof three.MeshBasicMaterial> }>()
    const beaconMaterials = new Map<string, InstanceType<typeof three.MeshBasicMaterial>[]>()

    dispose = () => {
      updateAppearance = undefined
      updateColors = undefined
      updateLayerVisibilities = undefined
      rotate = undefined
      fit = undefined
      zoom = undefined
      repaint = undefined
      getCameraState = undefined
      setCameraState = undefined
      focusObjectById = undefined
      observer?.disconnect()
      controls?.dispose()
      renderer.domElement.remove()
      for (const [mesh, { original, tinted }] of replacements) {
        mesh.material = original
        tinted.dispose()
      }
      for (const root of layerRoots.values()) releaseModel(root)
      if (beaconGroup) releaseModel(beaconGroup)
      gisLayer?.dispose()
      renderer.dispose()
      renderer.forceContextLoss()
    }

    renderer.setPixelRatio(Math.min(devicePixelRatio, 2))
    renderer.outputColorSpace = three.SRGBColorSpace
    const scene = new three.Scene()
    const background = new three.Color()
    const manager = new three.LoadingManager()
    // 仅允许加载受控资产内嵌纹理，拦截外部 URL。
    const placeholder = 'data:image/gif;base64,R0lGODlhAQABAAAAACwAAAAAAQABAAA='
    manager.setURLModifier(url => /^(blob:|data:)/.test(url) ? url : placeholder)

    let gltfLoaderCtor: (typeof import('three/addons/loaders/GLTFLoader.js'))['GLTFLoader'] | undefined
    let totalByteSize = 0
    const bounds = new three.Box3()
    const allowed = new Set(props.allowedIds.map(String))
    const indexedIds = new Set([...allowed, ...(props.optionalObjectIds ?? [])])
    const pickable = new Map<Mesh, string>()
    const objects = new Map<string, Object3D>()
    const parts = new Map<string, ModelPart>()

    for (const { spec, bytes, isPreview } of layerBuffers) {
      totalByteSize += bytes.byteLength
      const format = detectModelFormat(bytes)
      const nativeNodes = new Map<Object3D, number>()
      let sourceSettings: ReturnType<typeof parseFbxGlobalSettings> | undefined
      let rawModel: Object3D
      if (format === 'gltf') {
        if (!gltfLoaderCtor) {
          gltfLoaderCtor = (await import('three/addons/loaders/GLTFLoader.js')).GLTFLoader
        }
        const gltf = await new gltfLoaderCtor(manager).parseAsync(bytes, '')
        if (isPreview) sourceSettings = gltf.parser.json.asset.extras?.is3SourceSettings
        rawModel = gltf.scene
        for (const [node, association] of gltf.parser.associations) {
          if ('isObject3D' in node && association.nodes != null) nativeNodes.set(node as Object3D, association.nodes)
        }
        if (lifetime.signal.aborted) {
          releaseModel(rawModel)
          return
        }
      } else {
        rawModel = new FBXLoader(manager).parse(bytes, '')
      }

      const settings = format === 'fbx' ? parseFbxGlobalSettings(bytes) : sourceSettings ?? {
        upAxis: 1 as const, upAxisSign: 1 as const, frontAxis: 2 as const, frontAxisSign: 1 as const,
        coordAxis: 0 as const, coordAxisSign: 1 as const, unitScaleFactor: 100,
      }
      const normalized = normalizeModelToYUpMeters(rawModel, settings, three, spec.transformOverride)
      normalizeMaterialsAndNormals(normalized, three)

      const isolate = new Set((spec.isolateIds ?? []).map(String))
      normalized.traverse(node => {
        if ((node as Camera).isCamera || (node as { isLight?: boolean }).isLight) node.visible = false
        if (!isolate.size || node.userData.objectId == null) return
        if (isolate.has(String(node.userData.objectId))) bounds.expandByObject(node)
        else node.visible = false
      })
      if (!isolate.size) bounds.expandByObject(normalized)

      if (spec.role === 'interactive' || props.catalogParts) {
        normalized.traverseVisible(node => {
          if (!(node as Mesh).isMesh) return
          let owner: Object3D | null = node
          while (owner && !(spec.role === 'interactive' && indexedIds.has(String(owner.userData.objectId ?? owner.name)))) owner = owner.parent
          if (!owner && !props.catalogParts) return
          let key: string
          if (owner) key = String(owner.userData.objectId ?? owner.name)
          else {
            let parent: Object3D | null = node
            let nativeId: number | undefined
            while (parent && nativeId == null) {
              nativeId = sourceSettings ? parent.userData.is3SourceNode : nativeNodes.get(parent) ?? (parent as Object3D & { ID?: number }).ID
              parent = parent.parent
            }
            if (nativeId == null) return
            key = spec.assetId + '@' + spec.version + '/node:' + nativeId
          }
          objects.set(key, owner ?? node)
          pickable.set(node as Mesh, key)
          parts.set(key, { key, label: owner ? key : node.name || key, layerId: spec.id,
            assetId: spec.assetId, version: spec.version })
        })
      }
      layerRoots.set(spec.id, normalized)
    }

    if ([...allowed].some(id => !objects.has(id))) {
      throw new Error('Missing model element IDs')
    }

    const anchors: Record<string, Anchor> = {}
    const objectSizes = new Map<string, number>()
    for (const [id, node] of objects) {
      const objectBounds = new three.Box3().setFromObject(node)
      if (!objectBounds.isEmpty()) {
        anchors[id] = objectBounds.getCenter(new three.Vector3()).toArray()
        const objSize = objectBounds.getSize(new three.Vector3())
        objectSizes.set(id, Math.max(objSize.x, objSize.y, objSize.z))
      }
    }

    const center = bounds.getCenter(new three.Vector3())
    const size = bounds.getSize(new three.Vector3())
    const extent = Math.max(size.x, size.y, size.z)
    if (!Number.isFinite(extent) || extent <= 0) throw new Error('Empty model')

    const worldGroup = new three.Group()
    worldGroup.position.copy(center).negate()
    for (const root of layerRoots.values()) worldGroup.add(root)

    // 通用自适应测点标柱：当合模场景中可交互构件远小于场景总跨度（如大桥/隧道上的传感器）时自动生成醒目 3D 指示标柱
    if (layerSpecs.length > 1 && objects.size > 0) {
      const beacons = new three.Group()
      beacons.name = 'AdaptiveSensorBeacons'
      const stemHeight = extent * 0.048
      const headRadius = extent * 0.014
      const stemRadius = Math.max(extent * 0.0025, 0.08)
      for (const [id, anchor] of Object.entries(anchors)) {
        const objExtent = objectSizes.get(id) ?? 0
        if (!allowed.has(id) || objExtent / extent >= 0.06) continue
        const mat = new three.MeshBasicMaterial({ color: '#459aee', toneMapped: false })
        const stemGeo = new three.CylinderGeometry(stemRadius, stemRadius, stemHeight, 10)
        const headGeo = new three.SphereGeometry(headRadius, 16, 12)
        const stem = new three.Mesh(stemGeo, mat)
        const head = new three.Mesh(headGeo, mat)
        stem.position.set(anchor[0], anchor[1] + stemHeight / 2, anchor[2])
        head.position.set(anchor[0], anchor[1] + stemHeight + headRadius * 0.6, anchor[2])
        pickable.set(stem, id)
        pickable.set(head, id)
        beaconMaterials.set(id, [mat])
        beacons.add(stem, head)
      }
      if (beacons.children.length > 0) {
        beaconGroup = beacons
        worldGroup.add(beacons)
      }
    }

    const target = new three.Vector3()
    const radius = bounds.getBoundingSphere(new three.Sphere()).radius
    scene.add(worldGroup)

    // 通用三维 GIS 正射底图贴合：自动放置于工程模型基底下方 0.15 m 处，不改变主模型初始构图半径
    if (props.enableGisBasemap) void gisAssets.then(async assets => {
      if (lifetime.signal.aborted) return
      if (assets) {
        try {
          const built = await buildGisBasemapLayer(assets, three, {
            groundY: bounds.min.y - center.y - 0.15,
            maxAnisotropy: renderer.capabilities.getMaxAnisotropy(),
            placement: props.gisPlacement,
          }, lifetime.signal)
          if (lifetime.signal.aborted) {
            built?.dispose()
            return
          }
          if (built) {
            gisLayer = built
            scene.add(built.group)
            updateLayerVisibilities?.()
            repaint?.()
            gisAttribution.value = built.attribution
            gisStatus.value = 'ready'
          } else {
            gisStatus.value = 'unavailable'
          }
        } catch {
          if (lifetime.signal.aborted) return
          gisStatus.value = 'unavailable'
        }
      } else {
        gisStatus.value = 'unavailable'
      }
    })

    addEngineeringLighting(scene, three)

    const gisSpan = gisLayer?.maxSpan ?? 0
    const camera = new three.PerspectiveCamera(42, 1, Math.max(extent / 5000, 0.01), Math.max(extent * 16, gisSpan * 4))
    camera.up.set(0, 1, 0)
    const direction = computeUprightViewDirection(bounds, three, props.cameraDirection)
    camera.position.copy(direction).multiplyScalar(extent)

    controls = new OrbitControls(camera, renderer.domElement)
    controls.target.set(0, 0, 0)
    controls.minDistance = extent * 0.025
    controls.maxDistance = Math.max(extent * 5, gisSpan * 1.6)
    controls.maxPolarAngle = Math.PI * 0.49
    const orbit = controls
    const pin = new three.Vector3()

    const render = () => {
      renderer.render(scene, camera)
      const selectedAnchor = props.markerPosition ?? anchors[props.selected]
      let focusPosition: { x: number; y: number } | undefined
      highlight.value = undefined
      if (selectedAnchor && props.selected && props.layerVisibility?.[parts.get(props.selected)?.layerId ?? ''] !== false) {
        pin.fromArray(selectedAnchor).sub(center).project(camera)
        if (Math.abs(pin.x) <= 1 && Math.abs(pin.y) <= 1 && Math.abs(pin.z) < 1) {
          focusPosition = { x: (pin.x + 1) * 50, y: (1 - pin.y) * 50 }
          highlight.value = { left: focusPosition.x + '%', top: focusPosition.y + '%' }
        }
      }
      const candidates = (props.pickLabels ?? []).flatMap(id => {
        const anchor = anchors[id]
        if (!anchor || props.layerVisibility?.[parts.get(id)?.layerId ?? ''] === false) return []
        pin.fromArray(anchor).sub(center).project(camera)
        return pin.z > -1 && pin.z < 1 && Math.abs(pin.x) < 0.92 && Math.abs(pin.y) < 0.92
          ? [{ id, x: (pin.x + 1) * 50, y: (1 - pin.y) * 50 }] : []
      })
      const width = element.clientWidth / 100
      const height = element.clientHeight / 100
      const labelWidth = (id: string) => Math.min(122, 30 + id.length * 7)
      const visible: typeof candidates = []
      // Reserve space for the focus ring and its label before placing nearby labels.
      const active = candidates.find(marker => marker.id === props.selected)
      if (active && !props.markerPosition) visible.push(active)
      for (const marker of candidates) {
        const overlapsFocus = focusPosition && Math.abs((focusPosition.y - marker.y) * height + 10) < 32
          && Math.abs(focusPosition.x - marker.x) * width < labelWidth(marker.id) / 2 + 20
        if (marker.id === props.selected || overlapsFocus || visible.some(other =>
          Math.abs((other.y - marker.y) * height - (other === active ? 22 : 0)) < 27
          && Math.abs(other.x - marker.x) * width < (labelWidth(other.id) + labelWidth(marker.id)) / 2 + 4)) continue
        visible.push(marker)
      }
      projectedMarkers.value = visible.map(({ id, x, y }) => ({ id, left: x + '%', top: y + '%' }))
      element.dataset.camera = [...camera.position.toArray(), ...orbit.target.toArray()].map(value => value.toFixed(4)).join(',')
    }
    repaint = render

    const viewDirection = direction.clone().normalize()
    fit = () => {
      const halfHeight = three.MathUtils.degToRad(camera.fov / 2)
      const halfWidth = Math.atan(Math.tan(halfHeight) * camera.aspect)
      const distance = radius / Math.sin(Math.min(halfHeight, halfWidth)) * 1.06
      orbit.maxDistance = Math.max(orbit.maxDistance, distance * 2, gisSpan * 1.6)
      orbit.minDistance = Math.min(radius * 0.08, orbit.minDistance)
      orbit.target.copy(target)
      camera.position.copy(target).addScaledVector(viewDirection, distance)
      orbit.update()
      render()
    }
    zoom = multiplier => {
      const fromTarget = camera.position.clone().sub(orbit.target)
      const distance = three.MathUtils.clamp(fromTarget.length() * multiplier, orbit.minDistance, orbit.maxDistance)
      camera.position.copy(orbit.target).add(fromTarget.setLength(distance))
      orbit.update()
      render()
    }
    getCameraState = () => ({
      position: camera.position.toArray() as [number, number, number],
      target: orbit.target.toArray() as [number, number, number],
    })
    setCameraState = state => {
      camera.position.fromArray(state.position)
      orbit.target.fromArray(state.target)
      orbit.update()
      render()
    }
    focusObjectById = (id, position) => {
      const anchor = position ?? anchors[String(id)]
      if (!anchor) return
      const localPoint = new three.Vector3().fromArray(anchor).sub(center)
      const objExtent = objectSizes.get(String(id)) ?? extent * 0.05
      const focusDistance = Math.max(Math.min(objExtent * 2.4, extent * 1.8), extent * 0.44)
      orbit.target.copy(localPoint)
      camera.position.copy(localPoint).addScaledVector(viewDirection, focusDistance)
      if (!orbit.update()) render()
    }

    if (props.immersive) orbit.listenToKeyEvents(renderer.domElement)
    orbit.update()
    updateAppearance = () => {
      const color = getComputedStyle(element).getPropertyValue('--scene-bg').trim()
      scene.background = background.set(color || '#152b39')
      renderer.domElement.setAttribute('aria-label', isComposite.value
        ? t('多图层合模三维视口', 'Composite multi-layer 3D viewport')
        : t('三维模型视口', '3D model viewport'))
      render()
    }
    controls.addEventListener('change', render)

    const resize = () => {
      camera.aspect = Math.max(element.clientWidth, 1) / Math.max(element.clientHeight, 1)
      camera.updateProjectionMatrix()
      renderer.setSize(Math.max(1, element.clientWidth), Math.max(1, element.clientHeight), !props.immersive)
      if (!fitted && element.clientWidth > 1 && element.clientHeight > 1) {
        fitted = true
        if (props.initialCameraState) setCameraState?.(props.initialCameraState)
        else fit?.()
      } else render()
    }
    let fitted = false
    observer = new ResizeObserver(resize)
    observer.observe(element)
    element.append(renderer.domElement)

    updateColors = () => {
      for (const [mesh, id] of pickable) {
        if (beaconGroup && mesh.parent === beaconGroup) continue
        let record = replacements.get(mesh)
        const tint = props.colors[id]
        if (tint && !record) {
          record = { original: mesh.material, tinted: new three.MeshBasicMaterial({ toneMapped: false, side: three.DoubleSide }) }
          replacements.set(mesh, record)
        }
        if (!record) continue
        if (tint) {
          record.tinted.color.setStyle(tint)
          mesh.material = record.tinted
        } else mesh.material = record.original
      }
      for (const [id, mats] of beaconMaterials) {
        const tint = props.colors[id] ?? (props.selected === id ? '#ffd562' : '#459aee')
        for (const mat of mats) mat.color.setStyle(tint)
      }
      render()
    }

    updateLayerVisibilities = () => {
      const map = props.layerVisibility ?? {}
      for (const [layerId, root] of layerRoots) {
        root.visible = map[layerId] !== false
      }
      if (beaconGroup) {
        const interactiveLayer = layerSpecs.find(layer => layer.role === 'interactive')
        const interactiveOn = interactiveLayer ? map[interactiveLayer.id] !== false : true
        beaconGroup.visible = props.showBeacons !== false && interactiveOn
      }
      gisLayer?.setVisible(props.showGisBasemap !== false, props.showGisFootprints !== false)
      render()
    }

    rotate = degrees => {
      camera.position.sub(controls!.target).applyAxisAngle(camera.up, degrees * Math.PI / 180).add(controls!.target)
      controls!.update()
      render()
    }

    const ray = new three.Raycaster()
    const pointer = new three.Vector2()
    const start = new three.Vector2()
    let selectionPointer: number | undefined
    renderer.domElement.addEventListener('pointerdown', event => {
      selectionPointer = event.button === 0 ? event.pointerId : undefined
      start.set(event.clientX, event.clientY)
    })
    renderer.domElement.addEventListener('pointerup', event => {
      if (event.pointerId !== selectionPointer) return
      selectionPointer = undefined
      if (start.distanceTo(pointer.set(event.clientX, event.clientY)) > 5) return
      const box = renderer.domElement.getBoundingClientRect()
      pointer.set((event.clientX - box.left) / box.width * 2 - 1, 1 - (event.clientY - box.top) / box.height * 2)
      ray.setFromCamera(pointer, camera)
      const visibleTargets = [...pickable.keys()].filter(mesh => {
        if (props.placing && beaconGroup && mesh.parent === beaconGroup) return false
        let cur: Object3D | null = mesh
        while (cur) {
          if (!cur.visible) return false
          cur = cur.parent
        }
        return true
      })
      const hit = ray.intersectObjects(visibleTargets, false)[0]
      const id = hit && pickable.get(hit.object as Mesh)
      if (props.placing) {
        if (hit && id) emit('place', id, hit.point.clone().add(center).toArray())
        else emit('miss')
      } else if (id) emit('pick', id)
    })

    updateAppearance()
    updateColors()
    updateLayerVisibilities()
    resize()
    status.value = 'ready'
    emit('catalog', [...parts.values()])
    emit('ready', anchors, totalByteSize)
    if (pendingFocus) {
      focusObjectById(pendingFocus.id, pendingFocus.position)
      pendingFocus = undefined
    }
  } catch (failure) {
    dispose?.()
    dispose = undefined
    if (lifetime.signal.aborted) return
    status.value = 'unavailable'
    detail.value = failure instanceof PlatformError && [401, 403].includes(failure.status) ? 'denied'
      : failure instanceof PlatformError && failure.status === 404 ? 'missing' : 'incompatible'
  }
}

function retry() {
  dispose?.()
  dispose = undefined
  void open()
}

defineExpose({
  rememberView: () => getCameraState?.(),
  restoreView: (state: ViewportCameraState) => setCameraState?.(state),
  resetView: () => fit?.(),
  focusObject,
})

onMounted(() => void open())
onBeforeUnmount(() => { lifetime.abort(); dispose?.() })
watch([theme, locale], () => updateAppearance?.())
watch(() => [props.colors, props.selected, props.markerPosition], () => updateColors?.(), { deep: true })
watch(() => [props.layerVisibility, props.showBeacons, props.showGisBasemap, props.showGisFootprints], () => updateLayerVisibilities?.(), { deep: true })
watch(() => props.pickLabels, () => repaint?.())
watch(() => props.viewAngle, (next, previous) => rotate?.(next - previous))
</script>

<template>
  <div class="fbx" :class="{ 'fbx-immersive': immersive }" :data-testid="viewportId ?? 'p17-fbx'"
    :data-asset="primaryAssetId" :data-base-asset="referenceAssetId" :data-composite="isComposite ? 'true' : undefined"
    :data-state="status" :data-selected="selected || undefined" :data-gis-basemap="gisStatus">
    <div v-if="status !== 'unavailable'" ref="host" class="fbx-canvas" @contextmenu.prevent>
      <div v-if="immersive && !placing && status === 'ready' && projectedMarkers.length && showBeacons" class="fbx-markers">
        <button v-for="item in projectedMarkers" :key="item.id" type="button" class="fbx-marker"
          :class="{ active: selected === item.id }" :data-testid="viewportId ? `${viewportId}-point-${item.id}` : undefined"
          :style="{ left: item.left, top: item.top }" @click="emit('pick', item.id)">
          <span class="fbx-marker-dot" :style="colors[item.id] ? { background: colors[item.id] } : undefined"></span>
          <span>{{ selected === item.id && markerLabel ? markerLabel : item.id }}</span>
        </button>
      </div>
      <span v-if="status === 'ready' && highlight" class="fbx-focus" :class="{ 'fbx-alarm': markerAlert }" data-testid="model-focus"
        :data-object="selected" :style="highlight" aria-hidden="true">
        <b v-if="!immersive || !showBeacons || !projectedMarkers.some(item => item.id === selected)">{{ markerLabel || selected }}</b>
      </span>
      <span v-if="status === 'ready' && gisStatus === 'ready' && showGisBasemap !== false" class="fbx-gis-badge" data-testid="fbx-gis-attribution" :title="gisAttribution">
        {{ t('GIS 底图', 'GIS basemap') }}<template v-if="gisAttribution"> · <span data-is3-source-label>{{ gisAttribution }}</span></template>
      </span>
      <div v-if="immersive && status === 'ready'" class="fbx-controls">
        <div class="fbx-control-buttons">
          <ElButton size="small" :aria-label="t('缩小', 'Zoom out')" @click="zoom?.(1.25)">−</ElButton>
          <ElButton size="small" :aria-label="t('放大', 'Zoom in')" @click="zoom?.(.8)">+</ElButton>
          <ElButton size="small" :title="t('左键旋转 · 右键平移 · 滚轮缩放', 'Left-drag to orbit · Right-drag to pan · Scroll to zoom')"
            @click="fit?.()">{{ t('重置视点', 'Reset view') }}</ElButton>
        </div>
      </div>
    </div>
    <div v-if="status === 'loading'" class="fbx-loading-overlay" data-testid="fbx-progress" role="status" aria-live="polite">
      <div class="fbx-loading-card">
        <p class="fbx-loading-title">
          {{ loadingPhase === 'parsing' ? t('正在解析三维模型…', 'Preparing 3D geometry…')
            : t('正在读取三维模型…', 'Loading 3D model…') }}
        </p>
        <p class="fbx-loading-meta" data-is3-source-label>{{ displayAssetTitle }}</p>
        <ElProgress
          :percentage="loadingPhase === 'parsing' ? 100 : (totalBytes > 0 ? downloadPercent : 50)"
          :indeterminate="loadingPhase === 'parsing' || totalBytes === 0"
          :duration="1.8"
          :stroke-width="8"
          :show-text="loadingPhase === 'downloading' && totalBytes > 0"
        />
        <p class="fbx-loading-meta">
          <template v-if="loadingPhase === 'parsing'">
            {{ t('已加载', 'Loaded') }} {{ formatMiB(loadedBytes) }} · {{ t('正在构建合模网格', 'Building composite meshes') }}
          </template>
          <template v-else-if="totalBytes > 0">
            {{ formatMiB(loadedBytes) }} / {{ formatMiB(totalBytes) }}
          </template>
          <template v-else-if="loadedBytes > 0">
            {{ t('已接收', 'Received') }} {{ formatMiB(loadedBytes) }}
          </template>
          <template v-else>
            {{ t('正在建立受控资产传输…', 'Connecting to controlled asset stream…') }}
          </template>
        </p>
      </div>
    </div>
    <div v-else-if="status === 'unavailable'" class="fbx-fallback">
      <p class="suite-muted">
        {{ detail === 'denied' ? t('当前会话无权读取模型文件。', 'This session cannot read the model file.')
          : detail === 'missing' ? t('未找到已登记的模型文件。', 'The registered model file was not found.')
            : t('当前浏览器无法渲染此模型。', 'This browser cannot render this model.') }}
      </p>
      <ElButton size="small" @click="retry">{{ t('重试读取', 'Retry model load') }}</ElButton>
      <slot name="fallback" />
    </div>
  </div>
</template>

<style scoped>
.fbx { position: relative; min-width: 0; isolation: isolate; }
.fbx-canvas { position: relative; width: 100%; height: 225px; border-radius: 7px; overflow: hidden; background: var(--scene-bg); }
.fbx-canvas :deep(canvas) { display: block; width: 100%; height: 100%; outline: none; }
.fbx-immersive { flex: 1; display: flex; min-height: 0; }
.fbx-immersive .fbx-canvas { flex: 1; height: auto; min-height: 360px; border-radius: 0; }
.fbx-markers { position: absolute; inset: 0; pointer-events: none; z-index: 2; }
.fbx-marker { position: absolute; transform: translate(-50%, -100%); pointer-events: auto; display: inline-flex; align-items: center; gap: 5px;
  padding: 2px 7px; border-radius: 11px; border: 1px solid var(--accent); background: color-mix(in srgb, var(--panel) 94%, transparent);
  color: var(--text); font-size: 12px; font-weight: 600; cursor: pointer; white-space: nowrap; }
.fbx-marker > span:last-child { max-width: 98px; overflow: hidden; text-overflow: ellipsis; }
.fbx-marker.active { transform: translate(-50%, calc(-100% - 22px)); background: var(--accent); color: var(--accent-contrast); }
.fbx-marker-dot { width: 8px; height: 8px; border-radius: 50%; background: var(--accent); }
.fbx-marker.active .fbx-marker-dot { background: var(--accent-contrast); }
.fbx-focus { position: absolute; z-index: 2; pointer-events: none; transform: translate(-50%,-50%); width: 24px; height: 24px;
  border: 3px solid #fff; outline: 3px solid #0874c4; border-radius: 50%; box-shadow: 0 0 0 6px #132d4780; }
.fbx-focus.fbx-alarm { border-color: #ff6375; box-shadow: 0 0 0 6px #ff637570; }
.fbx-focus b { position: absolute; top: calc(100% + 6px); left: 50%; transform: translateX(-50%); white-space: nowrap;
  font-size: 12px; padding: 2px 6px; border-radius: 3px; color: white; background: #084f86; }
.fbx-controls { position: absolute; left: 50%; bottom: 8px; transform: translateX(-50%); z-index: 3; display: flex; flex-direction: column;
  align-items: center; gap: 3px; max-width: calc(100% - 16px); pointer-events: none; }
.fbx-control-buttons { display: flex; gap: 5px; pointer-events: auto; }
.fbx-control-buttons .el-button { margin: 0; }
.fbx-gis-badge { position: absolute; left: 8px; bottom: 8px; z-index: 2; pointer-events: none;
  padding: 2px 7px; border-radius: 5px; border: 1px solid var(--line);
  background: color-mix(in srgb, var(--panel) 88%, transparent); color: var(--muted); font-size: 11px;
  max-width: 44%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.fbx-loading-overlay { position: absolute; inset: 0; z-index: 4; display: grid; place-items: center; padding: 16px;
  background: color-mix(in srgb, var(--scene-bg) 82%, transparent); pointer-events: none; }
.fbx-loading-card { width: min(268px, 92%); min-width: 0; display: grid; gap: 7px; padding: 10px 12px; border-radius: 8px;
  border: 1px solid var(--line); background: var(--panel); box-shadow: 0 8px 24px rgba(0, 0, 0, 0.25); }
.fbx-loading-title { margin: 0; font-size: var(--type-body); font-weight: 600; color: var(--text); }
.fbx-loading-meta { margin: 0; font-size: var(--type-meta); color: var(--muted); font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.fbx-fallback { display: grid; gap: 8px; justify-items: start; }
@media (max-width: 720px) {
  .fbx-controls { bottom: 35px; }
  .fbx-gis-badge { max-width: calc(100% - 16px); }
}
</style>
