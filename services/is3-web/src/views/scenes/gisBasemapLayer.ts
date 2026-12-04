import type { BufferGeometry, Group, LineSegments, Material, Mesh, Texture } from 'three'
import { checkGeographicScene, type GeographicScene } from './geographicScene'
import type { GisPlacement } from './sceneProfiles'

type ThreeModule = typeof import('three')

export interface GisAssetReader {
  readFile(input: { assetId: string; version: string }, signal?: AbortSignal): Promise<Response>
}

export interface GisBasemapAssets {
  scene: GeographicScene
  imageBlob: Blob
}

export interface GisBasemapBuildOptions {
  groundY: number
  maxAnisotropy: number
  placement?: GisPlacement
}

export interface GisBasemapHandle {
  group: Group
  maxSpan: number
  attribution: string
  setVisible: (showBasemap: boolean, showFootprints: boolean) => void
  dispose: () => void
}

/**
 * 并行读取当前项目的受控 GIS 空间清单（GIS-SCENE v1）与正射影像（GIS-MAP v1）。
 * 任意项目缺少对应资产或无权限时静默降级返回 null，不影响三维工程模型正常渲染。
 */
export async function fetchGisBasemapAssets(
  api: GisAssetReader,
  projectId: string,
  signal?: AbortSignal,
  refs?: {scene:{assetId:string;version:string};image:{assetId:string;version:string}},
): Promise<GisBasemapAssets | null> {
  if (!projectId || !refs) return null
  try {
    const [sceneRes, mapRes] = await Promise.all([
      api.readFile(refs.scene, signal),
      api.readFile(refs.image, signal),
    ])
    if (signal?.aborted) return null
    const [manifest, imageBlob] = await Promise.all([
      sceneRes.json() as Promise<GeographicScene>,
      mapRes.blob(),
    ])
    if (signal?.aborted || imageBlob.size === 0) return null
    const checked = checkGeographicScene(manifest, String(projectId))
    return {
      scene: checked,
      imageBlob,
    }
  } catch {
    return null
  }
}

async function decodeImageBlob(blob: Blob): Promise<HTMLImageElement> {
  const objectUrl = URL.createObjectURL(blob)
  try {
    const img = new Image()
    img.decoding = 'async'
    img.src = objectUrl
    await img.decode()
    return img
  } finally {
    URL.revokeObjectURL(objectUrl)
  }
}

function buildFootprintGeometry(scene: GeographicScene, three: ThreeModule): BufferGeometry | null {
  const [originU, originV] = scene.origin
  const coords: number[] = []
  for (const polygon of scene.footprints) {
    for (const ring of polygon) {
      if (ring.length < 2) continue
      for (let i = 0; i < ring.length; i++) {
        const current = ring[i]
        const next = ring[(i + 1) % ring.length]
        if (!current || !next) continue
        coords.push(
          (current[0] - originU) * scene.widthM, 0, (current[1] - originV) * scene.heightM,
          (next[0] - originU) * scene.widthM, 0, (next[1] - originV) * scene.heightM,
        )
      }
    }
  }
  if (!coords.length) return null
  const geometry = new three.BufferGeometry()
  geometry.setAttribute('position', new three.Float32BufferAttribute(coords, 3))
  return geometry
}

/**
 * 将标准化 GIS-SCENE / GIS-MAP 资产构造成与 Y-Up 米制工程模型精准贴合的三维正射底图与矢量轮廓图层。
 */
export async function buildGisBasemapLayer(
  assets: GisBasemapAssets,
  three: ThreeModule,
  options: GisBasemapBuildOptions,
  signal?: AbortSignal,
): Promise<GisBasemapHandle | null> {
  const img = await decodeImageBlob(assets.imageBlob)
  if (signal?.aborted) return null

  const { scene } = assets
  const [originU, originV] = scene.origin
  const group = new three.Group()
  group.name = 'GenericGisBasemapGroup'

  const offsetX = options.placement?.offsetM?.[0] ?? 0
  const offsetZ = options.placement?.offsetM?.[1] ?? 0
  group.position.set(offsetX, options.groundY, offsetZ)
  if (options.placement?.rotationDeg) {
    group.rotation.y = three.MathUtils.degToRad(options.placement.rotationDeg)
  }

  const texture: Texture = new three.Texture(img)
  texture.colorSpace = three.SRGBColorSpace
  texture.anisotropy = Math.min(Math.max(options.maxAnisotropy, 1), 8)
  texture.needsUpdate = true

  const groundGeo = new three.PlaneGeometry(scene.widthM, scene.heightM)
  const groundMat = new three.MeshStandardMaterial({
    map: texture,
    roughness: 0.94,
    metalness: 0.0,
    polygonOffset: true,
    polygonOffsetFactor: 1,
    polygonOffsetUnits: 1,
  })
  const groundMesh: Mesh = new three.Mesh(groundGeo, groundMat)
  groundMesh.name = 'GisOrthophotoPlane'
  groundMesh.rotation.x = -Math.PI / 2
  groundMesh.position.set((0.5 - originU) * scene.widthM, 0, (0.5 - originV) * scene.heightM)
  group.add(groundMesh)

  let footprintsLines: LineSegments | undefined
  let footprintsGeo: BufferGeometry | undefined
  let footprintsMat: Material | undefined
  const builtFootprints = buildFootprintGeometry(scene, three)
  if (builtFootprints) {
    footprintsGeo = builtFootprints
    footprintsMat = new three.LineBasicMaterial({
      color: '#8debf0',
      transparent: true,
      opacity: 0.48,
      depthWrite: false,
    })
    footprintsLines = new three.LineSegments(footprintsGeo, footprintsMat)
    footprintsLines.name = 'GisVectorFootprints'
    footprintsLines.position.y = 0.1
    group.add(footprintsLines)
  }

  const attribution = scene.sources?.image ?? ''

  return {
    group,
    maxSpan: Math.max(scene.widthM, scene.heightM),
    attribution,
    setVisible(showBasemap: boolean, showFootprints: boolean) {
      groundMesh.visible = showBasemap
      if (footprintsLines) footprintsLines.visible = showBasemap && showFootprints
    },
    dispose() {
      groundGeo.dispose()
      groundMat.dispose()
      texture.dispose()
      footprintsGeo?.dispose()
      footprintsMat?.dispose()
    },
  }
}
