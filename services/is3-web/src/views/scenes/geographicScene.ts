import type { components } from '../../generated/platform.openapi'
import type { ProjectGeography, ProjectSetup } from '../../stores/projectSetup'

type Point = [number, number]
type AssetRef = components['schemas']['AssetRef']
export type GeographicAssetBundle = ProjectGeography & { scene: AssetRef; image: AssetRef }

export function sceneGeography(setup?: ProjectSetup): ProjectGeography | undefined {
  if (setup?.capabilities?.scene === false) return undefined
  return setup?.geography
}

export function geographicAssets(setup?: ProjectSetup): GeographicAssetBundle | undefined {
  const geo = sceneGeography(setup)
  return geo?.scene && geo?.image ? (geo as GeographicAssetBundle) : undefined
}

export type GeographicScene = {
  projectId: string
  crs: string
  bounds: [number, number, number, number]
  widthM: number
  heightM: number
  origin: Point
  originLonLat: Point
  footprints: Point[][][]
  grid: { cols: number; rows: number; heights: (number | null)[]; nativeRangeM: Point }
  sources: { image: string; elevation: string; footprints: string; verticalDatum: string; licenseUrl?: string; elevationUrl?: string }
}

export function checkGeographicScene(scene: GeographicScene, projectId: string) {
  const { cols, rows, heights, nativeRangeM } = scene.grid
  if (!Array.isArray(scene.bounds) || scene.bounds.length !== 4 || !scene.bounds.every(Number.isFinite)
    || scene.bounds[0] >= scene.bounds[2] || scene.bounds[1] >= scene.bounds[3] || !scene.crs || scene.projectId !== projectId || ![scene.widthM, scene.heightM].every(value => Number.isFinite(value) && value > 0)
    || !Number.isInteger(cols) || !Number.isInteger(rows) || cols < 2 || rows < 2
    || cols * rows !== heights.length || !heights.some(value => value !== null && Number.isFinite(value))
    || !nativeRangeM.every(Number.isFinite)) throw new Error('空间资料与当前项目不一致')
  return scene
}

export function geographicOutlinePaths(footprints: GeographicScene['footprints'], width: number, height: number) {
  return footprints.map(polygon => polygon.map(ring => ring.map(([x, y], index) =>
    `${index ? 'L' : 'M'}${(x * width).toFixed(2)},${(y * height).toFixed(2)}`).join(' ') + ' Z').join(' ')).join(' ')
}
