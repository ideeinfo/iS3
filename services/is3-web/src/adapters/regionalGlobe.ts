import {
  buildModuleUrl, Credit, CustomHeightmapTerrainProvider, GeographicTilingScheme, ImageryLayer,
  Math as CesiumMath, Rectangle, SingleTileImageryProvider, UrlTemplateImageryProvider, type Scene,
} from 'cesium'
import { PlatformError, type PlatformClient } from '../api/platformClient'
import { validGeographicBounds, type GeographicRegion } from '../stores/projectSetup'

export type Bounds = [number, number, number, number]
export type HeightGrid = { bounds: Bounds; columns: number; rows: number }
export type GlobeBasemap = 'regional' | 'partial' | 'world'
type GlobeImageryState = { basemap: GlobeBasemap; denied?: boolean }

export async function addGlobeImagery(scene: Scene, api: PlatformClient, signal: AbortSignal,
                                      region?: GeographicRegion): Promise<GlobeImageryState> {
  // Cesium extends its bottommost layer to the whole globe. Reserve that position before any bounded layer loads.
  scene.imageryLayers.addImageryProvider(new UrlTemplateImageryProvider({
    url: buildModuleUrl('Assets/Textures/NaturalEarthII/') + '{z}/{x}/{reverseY}.jpg',
    tilingScheme: new GeographicTilingScheme(), maximumLevel: 2, hasAlphaChannel: false, credit: new Credit('Natural Earth II'),
  }), 0)
  const layers = region?.imagery ?? []
  const loaded = await Promise.allSettled(layers.map(async spec => {
    const response = await api.readFile(spec.asset, signal)
    const url = URL.createObjectURL(await response.blob())
    try {
      return await SingleTileImageryProvider.fromUrl(url, {
        rectangle: Rectangle.fromDegrees(...spec.bounds), credit: new Credit(spec.credit),
      })
    } finally { URL.revokeObjectURL(url) }
  }))
  let ready = 0
  if (!signal.aborted) {
    for (const [index, item] of loaded.entries()) {
      if (item.status !== 'fulfilled') continue
      const spec = layers[index]
      // 区域底图保留在地球底图之上，局部航拍之下，与加载完成顺序无关。
      scene.imageryLayers.add(new ImageryLayer(item.value, {
        rectangle: Rectangle.fromDegrees(...spec.bounds), minimumTerrainLevel: spec.minimumLevel,
      }), ready + 1)
      ready++
    }
    scene.requestRender()
  }
  return {
    basemap: ready === 0 ? 'world' : ready === loaded.length ? 'regional' : 'partial',
    denied: ready === 0 && loaded.some(item => item.status === 'rejected'
      && item.reason instanceof PlatformError && item.reason.status === 403),
  }
}

export function decodeHeightGrid({ bounds, columns, rows }: HeightGrid, base64: string, metresPerUnit: number) {
  const [west, south, east, north] = bounds
  const count = columns * rows
  if (!validGeographicBounds(bounds) || typeof base64 !== 'string' || !Number.isFinite(metresPerUnit) || metresPerUnit <= 0
    || !Number.isSafeInteger(columns) || !Number.isSafeInteger(rows) || columns < 2 || rows < 2
    || count > 1024 * 1024 || base64.length !== 4 * Math.ceil(count * 2 / 3)) {
    throw new Error('高程网格尺寸或范围有误')
  }
  const bytes = Uint8Array.from(atob(base64), char => char.charCodeAt(0))
  if (bytes.byteLength !== count * 2) throw new Error('高程网格长度有误')
  const values = new DataView(bytes.buffer)
  const dx = columns / (east - west), dy = rows / (north - south)
  function sample(lon: number, lat: number): number | undefined {
    const x = (lon - west) * dx - .5, y = (north - lat) * dy - .5
    if (x < 0 || y < 0 || x > columns - 1 || y > rows - 1) return undefined
    const col = Math.min(Math.floor(x), columns - 2), row = Math.min(Math.floor(y), rows - 2)
    const i = (row * columns + col) * 2
    const a = values.getInt16(i, true), b = values.getInt16(i + 2, true)
    const c = values.getInt16(i + 2 * columns, true), d = values.getInt16(i + 2 * (columns + 1), true)
    if (Math.min(a, b, c, d) === -32768) return undefined
    const fx = x - col, fy = y - row
    return ((a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy) * metresPerUnit
  }
  return { rectangle: Rectangle.fromDegrees(...bounds), sample }
}

export async function readRegionalTerrain(api: PlatformClient, spec: NonNullable<GeographicRegion['terrain']>, signal: AbortSignal) {
  const response = await api.readFile(spec.asset, signal)
  const grid: HeightGrid & { heightsM?: string; heightsCm?: string; crs: string; verticalDatum: string } = await response.json()
  if (grid.crs !== 'EPSG:4326' || grid.verticalDatum !== spec.verticalDatum) {
    throw new Error('区域高程格网的坐标系或高程基准与配置不符')
  }
  return grid.heightsCm
    ? decodeHeightGrid(grid, grid.heightsCm, .01)
    : decodeHeightGrid(grid, grid.heightsM ?? '', 1)
}

type TerrainGrid = ReturnType<typeof decodeHeightGrid>
const samples = 65
const seaLevelTile = new Float32Array(samples * samples)

export function createGlobeTerrain(primary: TerrainGrid, background?: TerrainGrid, credit?: Credit) {
  const coverage = background ? Rectangle.union(primary.rectangle, background.rectangle) : primary.rectangle
  const tilingScheme = new GeographicTilingScheme()
  return new CustomHeightmapTerrainProvider({
    tilingScheme, width: samples, height: samples, credit,
    callback(x, y, level) {
      const tile = tilingScheme.tileXYToRectangle(x, y, level)
      if (!Rectangle.simpleIntersection(tile, coverage)) return seaLevelTile
      const heights = new Float32Array(seaLevelTile.length)
      for (let row = 0; row < samples; row++) {
        const lat = CesiumMath.toDegrees(tile.north - row * tile.height / (samples - 1))
        for (let col = 0; col < samples; col++) {
          const lon = CesiumMath.toDegrees(tile.west + col * tile.width / (samples - 1))
          heights[row * samples + col] = primary.sample(lon, lat) ?? background?.sample(lon, lat) ?? 0
        }
      }
      return heights
    },
  })
}
