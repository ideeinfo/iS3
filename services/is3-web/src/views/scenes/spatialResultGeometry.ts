import type { PlatformClient } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { validGeographicBounds, type GeographicBounds, type SpatialRegionBinding } from '../../stores/projectSetup'

type AssetRef = components['schemas']['AssetRef']
type Point = [number, number]
type Polygon = Point[][]
type Feature = { type: string; id?: unknown; properties?: Record<string, unknown>; geometry?: { type: string; coordinates?: unknown } }
export type SpatialTarget = {
  key: string
  id: string
  regionId: string
  name: string
  featureIds: string[]
  isRegion: boolean
  bounds: GeographicBounds
  polygons: Polygon[]
  anchor: Point
}

const maxVectorBytes = 4 * 1024 ** 2
const samePoint = (a: Point, b: Point) => Math.abs(a[0] - b[0]) <= 1e-8 && Math.abs(a[1] - b[1]) <= 1e-8

function record(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === 'object' && !Array.isArray(value)
}

async function features(api: PlatformClient, asset: AssetRef, signal: AbortSignal) {
  const body = await (await api.readFile(asset, signal)).blob()
  if (body.size > maxVectorBytes) throw new Error('Spatial vector exceeds the analysis limit')
  const doc: unknown = JSON.parse(await body.text())
  if (!record(doc) || doc.type !== 'FeatureCollection' || doc.crs != null || !Array.isArray(doc.features)
    || !doc.features.length || doc.features.length > 10_000) throw new Error('Invalid WGS84 feature collection')
  return doc.features as Feature[]
}

function polygonRings(feature: Feature): Polygon[] {
  const geometry = feature?.geometry
  const coordinates = geometry?.coordinates
  if (feature?.type !== 'Feature' || !Array.isArray(coordinates)
    || geometry?.type !== 'Polygon' && geometry?.type !== 'MultiPolygon') throw new Error('Invalid spatial feature')
  const polygons = geometry.type === 'Polygon' ? [coordinates] : coordinates
  if (!polygons.length) throw new Error('Empty spatial feature')
  return polygons.map((polygon: unknown) => {
    if (!Array.isArray(polygon) || !polygon.length) throw new Error('Invalid polygon')
    return polygon.map((ring: unknown) => {
      if (!Array.isArray(ring) || ring.length < 3) throw new Error('Invalid polygon ring')
      const positions = ring.map((point: unknown): Point => {
        if (!Array.isArray(point) || point.length < 2 || !Number.isFinite(point[0]) || !Number.isFinite(point[1])
          || Math.abs(point[0]) > 180 || Math.abs(point[1]) > 90) throw new Error('Invalid WGS84 position')
        return [point[0], point[1]]
      })
      const open = positions.filter((point, index) => index === 0 || !samePoint(point, positions[index - 1]))
      // GroundPolylineGeometry closes the loop itself.
      if (open.length > 1 && samePoint(open[0], open[open.length - 1])) open.pop()
      if (open.length < 3) throw new Error('Degenerate polygon ring')
      return open
    })
  })
}

function boundsOf(polygons: Polygon[]): GeographicBounds {
  let west = Infinity, south = Infinity, east = -Infinity, north = -Infinity
  for (const polygon of polygons) {
    for (const [lon, lat] of polygon[0]) {
      west = Math.min(west, lon)
      south = Math.min(south, lat)
      east = Math.max(east, lon)
      north = Math.max(north, lat)
    }
  }
  const bounds: GeographicBounds = [west, south, east, north]
  if (!validGeographicBounds(bounds) || east - west >= 180) throw new Error('Invalid regional bounds')
  return bounds
}

function withinRing(ring: Point[], lon: number, lat: number) {
  let inside = false
  for (let i = 0, j = ring.length - 1; i < ring.length; j = i++) {
    const [x, y] = ring[i]
    const [previousX, previousY] = ring[j]
    if ((y > lat) !== (previousY > lat) && lon < x + (previousX - x) * (lat - y) / (previousY - y)) inside = !inside
  }
  return inside
}

function contains(polygons: Polygon[], lon: number, lat: number) {
  return polygons.some(([outer, ...holes]) => withinRing(outer, lon, lat) && !holes.some(ring => withinRing(ring, lon, lat)))
}

export function spatialTargetAt(targets: readonly SpatialTarget[], lon: number, lat: number) {
  const hit = (shape: SpatialTarget) => {
    const [west, south, east, north] = shape.bounds
    return lon >= west && lon <= east && lat >= south && lat <= north && contains(shape.polygons, lon, lat)
  }
  return targets.find(shape => !shape.isRegion && hit(shape)) ?? targets.find(shape => shape.isRegion && hit(shape))
}

export async function readSpatialTargets(api: PlatformClient, region: SpatialRegionBinding, names: ReadonlyMap<string, string>, signal: AbortSignal) {
  const objects = region.objects.filter(row => names.has(row.objectId))
  const [boundaries, footprints] = await Promise.all([
    features(api, region.boundary, signal),
    objects.length ? features(api, region.footprints, signal) : Promise.resolve([]),
  ])
  const wanted = new Set(objects.flatMap(row => row.featureIds))
  const byId = new Map<string, Polygon[]>()
  for (const feature of footprints) {
    const value = region.featureIdField === '$id' ? feature?.id : feature?.properties?.[region.featureIdField]
    const id = typeof value === 'string' || Number.isInteger(value) ? String(value).trim() : ''
    if (!wanted.has(id)) continue
    if (byId.has(id)) throw new Error('Duplicate footprint identifier')
    byId.set(id, polygonRings(feature))
  }
  function shape(id: string, featureIds: string[], polygons: Polygon[], isRegion: boolean): SpatialTarget {
    const bounds = boundsOf(polygons)
    const [west, south, east, north] = bounds
    const centre: Point = [(west + east) / 2, (south + north) / 2]
    const preferred: Point = isRegion ? [west + (east - west) * .18, north - (north - south) * .13] : centre
    return {
      key: JSON.stringify([region.objectId, id]), regionId: region.objectId, id, name: names.get(id) ?? id,
      featureIds, isRegion, bounds, polygons,
      anchor: contains(polygons, ...preferred) ? preferred : polygons[0][0][0],
    }
  }
  return [
    shape(region.objectId, [], boundaries.flatMap(polygonRings), true),
    ...objects.map(row => shape(row.objectId, row.featureIds, row.featureIds.flatMap(id => {
      const polygons = byId.get(id)
      if (!polygons) throw new Error('Footprint missing from registered version')
      return polygons
    }), false)),
  ]
}
