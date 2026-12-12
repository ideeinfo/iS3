import type { ProjectSetup } from '../stores/projectSetup'
import {
  Axis, Cartesian3, Cartographic, CesiumWidget, Color, Credit, CustomHeightmapTerrainProvider,
  EllipsoidTerrainProvider, ImageryLayer, Matrix4, Model, Rectangle,
  SingleTileImageryProvider, Transforms,
  Math as CesiumMath,
} from 'cesium'
import { PlatformError, type PlatformClient } from '../api/platformClient'
import type { Enu, RasterFrame, SceneCameraView } from './SceneEngineAdapter'
import { depthHighlightTexture, rasterTexture } from './rasterGrid'
import {
  addGlobeImagery, createGlobeTerrain, decodeHeightGrid, readRegionalTerrain, type GlobeBasemap,
} from './regionalGlobe'

export type GeographyLayer = 'aerial' | 'terrain' | 'surroundings'
export type GeographyState = {
  status: 'loading' | 'ready' | 'partial' | 'denied' | 'unavailable'
  basemap?: GlobeBasemap
  aerial?: boolean
  terrain?: boolean
  surroundings?: boolean
  buildings?: number
  logo?: string
}
export type GeographyOptions = {
  api: PlatformClient
  projectId: string
  spatial?: ProjectSetup['geography']
  entrance: Enu
  rasterOpacity?: number
  onState: (state: GeographyState) => void
}

type GlobeData = {
  projectId: string
  crs: string
  bounds: [number, number, number, number]
  verticalDatum: string
  rows: number
  columns: number
  heightsCm: string
  logoJpeg: string
  imagery: { assetId: string; version: string }
  buildings: { assetId: string; version: string; origin: [number, number, number]; count: number }
}

const flatEarth = () => new EllipsoidTerrainProvider()

export function sceneOverview(view: SceneCameraView, spatial?: ProjectSetup['geography']): SceneCameraView {
  const preferred = spatial?.overview as SceneCameraView | undefined
  return preferred?.crs === view.crs && preferred.eye.length === 3 && preferred.target.length === 3 ? preferred : view
}

function readHeightGrid(context: GlobeData, projectId: string) {
  if (context.projectId !== projectId || context.crs !== 'EPSG:4326' || !context.verticalDatum
    || context.rows * context.columns > 512 * 512
    || !context.imagery?.assetId || !context.buildings?.assetId
    || !context.imagery.version || !context.buildings.version
    || context.buildings.origin.length !== 3 || !context.buildings.origin.every(Number.isFinite)) {
    throw new Error('地理资料的坐标或资产引用不一致')
  }
  return decodeHeightGrid(context, context.heightsCm, .01)
}

// 将原格按左上角坐标投到经纬度纹理。每个像素仍从原 5 m 网格取值。
function floodTextures(frame: RasterFrame, world: Matrix4, local: Matrix4, originHeight: number, highlightM?: number) {
  const { grid, elevation } = frame
  const right = grid.xul + grid.cellSize * grid.columns
  const bottom = grid.yul - grid.cellSize * grid.rows
  const rectangle = Rectangle.fromCartographicArray([
    [grid.xul, grid.yul], [right, grid.yul], [grid.xul, bottom], [right, bottom],
  ].map(([e, n]) => Cartographic.fromCartesian(
    Matrix4.multiplyByPoint(world, new Cartesian3(e, n, elevation), new Cartesian3()),
  )))
  const originals = [rasterTexture(frame)]
  if (highlightM !== undefined) originals.push(depthHighlightTexture(grid, highlightM))
  const textures = originals.map(original => {
    const rgba = original.getContext('2d')!.getImageData(0, 0, grid.columns, grid.rows).data
    const output = document.createElement('canvas')
    output.width = grid.columns
    output.height = grid.rows
    const context = output.getContext('2d')!
    const pixels = context.createImageData(grid.columns, grid.rows)
    // 每次复制整个像素，避免逐格创建四字节的临时视图。
    return { output, context, pixels, source: new Uint32Array(rgba.buffer), target: new Uint32Array(pixels.data.buffer) }
  })
  const coordinate = new Cartesian3()
  for (let y = 0; y < grid.rows; y++) {
    const latitude = rectangle.north - (y + .5) * rectangle.height / grid.rows
    for (let x = 0; x < grid.columns; x++) {
      const longitude = rectangle.west + (x + .5) * rectangle.width / grid.columns
      Cartesian3.fromRadians(longitude, latitude, originHeight + elevation, undefined, coordinate)
      Matrix4.multiplyByPoint(local, coordinate, coordinate)
      const col = Math.floor((coordinate.x - grid.xul) / grid.cellSize)
      const row = Math.floor((grid.yul - coordinate.y) / grid.cellSize)
      if (col < 0 || col >= grid.columns || row < 0 || row >= grid.rows) continue
      const index = row * grid.columns + col
      for (const { source, target } of textures) target[y * grid.columns + x] = source[index]
    }
  }
  const urls = textures.map(({ output, context, pixels }) => {
    context.putImageData(pixels, 0, 0)
    return output.toDataURL('image/png')
  })
  return { rectangle, urls }
}

export class CesiumGeography {
  // 缓存仅属于当前场景。换工程或销毁视口后随实例一同释放。
  private readonly replayImages: { grid: RasterFrame['grid']; style: string; providers: SingleTileImageryProvider[] }[] = []
  private aerial?: ImageryLayer
  private raster?: ImageryLayer
  private depthHighlight?: ImageryLayer
  private terrain?: CustomHeightmapTerrainProvider
  private surroundings?: Model
  private rasterOpacity = .55
  private rasterVisible = true
  private depthHighlightVisible = true
  private readonly flat = flatEarth()
  terrainDatum?: string
  visualOffset = 0

  constructor(private readonly widget: CesiumWidget, private readonly world: Matrix4, private readonly local: Matrix4,
              private readonly originHeight: number) {}

  async open({ api, projectId, spatial, entrance, rasterOpacity = .55, onState }: GeographyOptions, signal: AbortSignal) {
    this.rasterOpacity = rasterOpacity
    this.terrainDatum = undefined
    this.visualOffset = 0
    const scene = this.widget.scene
    scene.globe.baseColor = Color.fromCssColorString('#435943')
    scene.globe.depthTestAgainstTerrain = true
    onState({ status: 'loading' })
    const regionSpec = spatial?.region
    const terrainSpec = regionSpec?.terrain
    const regionalImagery = !!regionSpec?.imagery.length
    const imagery = addGlobeImagery(scene, api, signal, regionSpec)
    const [region, survey] = await Promise.allSettled([
      terrainSpec ? readRegionalTerrain(api, terrainSpec, signal) : Promise.resolve(undefined),
      spatial?.globe ? api.readFile(spatial.globe, signal).then(async file => await file.json() as GlobeData) : Promise.resolve(undefined),
    ])
    if (signal.aborted) return
    const background = region.status === 'fulfilled' ? region.value : undefined
    const backgroundDatum = terrainSpec?.verticalDatum
    const backgroundCredit = terrainSpec && new Credit(terrainSpec.credit)
    const surveyCredit = spatial?.attribution?.labelEn ? new Credit(spatial.attribution.labelEn) : undefined
    const missingTerrain = !!terrainSpec && !background
    const onlyRegional = (basemap: GlobeBasemap) => {
      if (background) {
        this.terrain = createGlobeTerrain(background, undefined, backgroundCredit)
        scene.terrainProvider = this.terrain
        this.terrainDatum = backgroundDatum
      }
      return { basemap, terrain: !!background }
    }
    try {
      if (survey.status === 'rejected') throw survey.reason
      const context = survey.value
      if (!context) {
        const { basemap, denied } = await imagery
        const terrainDenied = region.status === 'rejected'
          && region.reason instanceof PlatformError && region.reason.status === 403
        const unavailable = (missingTerrain && !regionalImagery) || (regionalImagery && basemap === 'world' && !background)
        const status = unavailable ? (denied || terrainDenied ? 'denied' : 'unavailable')
          : missingTerrain || regionalImagery && basemap !== 'regional' ? 'partial' : 'ready'
        if (!signal.aborted) onState({
          status,
          ...onlyRegional(basemap),
        })
        return
      }
      const grid = readHeightGrid(context, projectId)
      const compatibleBackground = backgroundDatum === context.verticalDatum ? background : undefined
      this.terrain = createGlobeTerrain(grid, compatibleBackground, surveyCredit)
      scene.terrainProvider = this.terrain
      this.terrainDatum = context.verticalDatum
      const position = Cartographic.fromCartesian(Matrix4.multiplyByPoint(
        this.world, new Cartesian3(entrance.e, entrance.n, entrance.u), new Cartesian3(),
      ))
      const reference = grid.sample(CesiumMath.toDegrees(position.longitude), CesiumMath.toDegrees(position.latitude))
      // Keep the display offset out of the engineering coordinates and result values.
      this.visualOffset = reference === undefined ? 0 : reference - (this.originHeight + entrance.u) + .25
      const [{ basemap }, layers] = await Promise.all([imagery, Promise.allSettled([
        this.loadImagery(api, context, signal, surveyCredit), this.loadBuildings(api, context, signal),
      ])])
      const [aerial, surroundings] = layers
      if (signal.aborted) return
      const hasAerial = aerial.status === 'fulfilled'
      const hasBuildings = surroundings.status === 'fulfilled'
      onState({ status: hasAerial && hasBuildings && !missingTerrain
        && (!background || compatibleBackground) && (!regionalImagery || basemap === 'regional') ? 'ready' : 'partial', basemap, terrain: true,
        aerial: hasAerial, surroundings: hasBuildings, buildings: hasBuildings ? context.buildings.count : undefined,
        logo: hasAerial && context.logoJpeg ? `data:image/jpeg;base64,${context.logoJpeg}` : undefined })
    } catch (failure) {
      const { basemap } = await imagery
      if (signal.aborted) return
      onState({ status: failure instanceof PlatformError && failure.status === 403 ? 'denied' : 'unavailable', ...onlyRegional(basemap) })
    }
  }

  private async loadImagery(api: PlatformClient, context: GlobeData, signal: AbortSignal, credit?: Credit) {
    const response = await api.readFile(context.imagery, signal)
    const url = URL.createObjectURL(await response.blob())
    try {
      const provider = await SingleTileImageryProvider.fromUrl(url, {
        rectangle: Rectangle.fromDegrees(...context.bounds), credit,
      })
      if (signal.aborted) return
      this.aerial = this.widget.scene.imageryLayers.addImageryProvider(provider)
      this.widget.scene.requestRender()
    } finally { URL.revokeObjectURL(url) }
  }

  private async loadBuildings(api: PlatformClient, context: GlobeData, signal: AbortSignal) {
    const response = await api.readFile(context.buildings, signal)
    const blob = await response.blob()
    if (signal.aborted) return
    const url = URL.createObjectURL(blob)
    try {
      const modelMatrix = Transforms.eastNorthUpToFixedFrame(Cartesian3.fromDegrees(...context.buildings.origin))
      const model = await Model.fromGltfAsync({
        url, modelMatrix, forwardAxis: Axis.X, scene: this.widget.scene, allowPicking: false,
      })
      if (signal.aborted) { model.destroy(); return }
      this.surroundings = this.widget.scene.primitives.add(model)
      this.widget.scene.requestRender()
    } finally { URL.revokeObjectURL(url) }
  }

  setLayer(name: GeographyLayer, visible: boolean) {
    const scene = this.widget.scene
    if (name === 'aerial' && this.aerial) this.aerial.show = visible
    if (name === 'terrain' && this.terrain) scene.terrainProvider = visible ? this.terrain : this.flat
    if (name === 'surroundings' && this.surroundings) this.surroundings.show = visible
    scene.requestRender()
  }

  async setRaster(frame: RasterFrame, visible: boolean, signal: AbortSignal) {
    const { grid } = frame
    const style = JSON.stringify([frame.elevation, frame.breaks, frame.colors, frame.depthHighlightM])
    const index = this.replayImages.findIndex(item => item.grid === grid && item.style === style)
    let entry = index < 0 ? undefined : this.replayImages.splice(index, 1)[0]
    if (!entry) {
      const { rectangle, urls } = floodTextures(frame, this.world, this.local, this.originHeight, frame.depthHighlightM)
      const providers = await Promise.all(urls.map(url => SingleTileImageryProvider.fromUrl(url, { rectangle })))
      if (signal.aborted) return
      entry = { grid, style, providers }
    }
    // 每帧最多两张 RGBA 图。最多复用两帧，每张图不超过 1024 × 1024 个像素。
    if (grid.values.length <= 1024 * 1024 && frame.depthHighlightM !== undefined) {
      this.replayImages.push(entry)
      if (this.replayImages.length > 2) this.replayImages.shift()
    }
    const [provider, highlight] = entry.providers
    const layers = this.widget.scene.imageryLayers
    if (this.raster) layers.remove(this.raster)
    if (this.depthHighlight) layers.remove(this.depthHighlight)
    this.raster = layers.addImageryProvider(provider)
    this.raster.alpha = this.rasterOpacity
    this.depthHighlight = highlight ? layers.addImageryProvider(highlight) : undefined
    this.setRasterVisible(visible)
  }

  setRasterVisible(visible: boolean) {
    this.rasterVisible = visible
    this.applyRasterVisibility()
  }

  setDepthHighlightVisible(visible: boolean) {
    this.depthHighlightVisible = visible
    this.applyRasterVisibility()
  }

  private applyRasterVisibility() {
    if (this.raster) this.raster.show = this.rasterVisible
    if (this.depthHighlight) this.depthHighlight.show = this.rasterVisible && this.depthHighlightVisible
    this.widget.scene.requestRender()
  }
}
