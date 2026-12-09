import type { PlatformClient } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { validGeographicBounds, type GeographicBounds, type ProjectGeography, type SpatialRegionBinding } from '../../stores/projectSetup'

type AssetRef = components['schemas']['AssetRef']
type Point = [number, number]
type Polygon = Point[][]
type Feature = { type: string; id?: unknown; properties?: Record<string, unknown>; geometry?: { type: string; coordinates?: unknown } }

const maxVectorBytes = 4 * 1024 ** 2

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
      return ring.map((point: unknown): Point => {
        if (!Array.isArray(point) || point.length < 2 || !Number.isFinite(point[0]) || !Number.isFinite(point[1])
          || Math.abs(point[0]) > 180 || Math.abs(point[1]) > 90) throw new Error('Invalid WGS84 position')
        return [point[0], point[1]]
      })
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

function covers(outer: GeographicBounds, inner: GeographicBounds) {
  const tolerance = 1e-8
  return outer[0] <= inner[0] + tolerance && outer[1] <= inner[1] + tolerance
    && outer[2] >= inner[2] - tolerance && outer[3] >= inner[3] - tolerance
}

export async function readSpatialMap(api: PlatformClient, region: SpatialRegionBinding, names: ReadonlyMap<string, string>, signal: AbortSignal) {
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
  const boundary = boundaries.flatMap(polygonRings)
  const bounds = boundsOf(boundary)
  const [west, south, east, north] = bounds
  // Project both the WGS84 imagery and its vector overlays in the same local frame.
  const longitudeScale = Math.cos((south + north) * Math.PI / 360)
  const scale = 1000 / Math.max((east - west) * longitudeScale, north - south)
  const point = ([lon, lat]: Point): Point => [(lon - west) * longitudeScale * scale, (north - lat) * scale]
  function rectangle([minLon, minLat, maxLon, maxLat]: GeographicBounds) {
    const [x, y] = point([minLon, maxLat])
    const [right, bottom] = point([maxLon, minLat])
    return { x, y, width: right - x, height: bottom - y }
  }
  function shape(id: string, featureIds: string[], polygons: Polygon[], isRegion: boolean) {
    const box = rectangle(boundsOf(polygons))
    const paths = polygons.map(polygon => polygon.map(ring => ring.map((coord, index) => {
      const [x, y] = point(coord)
      return (index ? 'L' : 'M') + x.toFixed(3) + ' ' + y.toFixed(3)
    }).join(' ') + ' Z').join(' '))
    return {
      id, name: names.get(id) ?? id, featureIds, paths, isRegion,
      labelX: box.x + box.width * (isRegion ? .18 : .5),
      labelY: box.y + box.height * (isRegion ? .13 : .5),
    }
  }
  return {
    bounds, box: rectangle(bounds), rectangle,
    shapes: [
      shape(region.objectId, [], boundary, true),
      ...objects.map(row => shape(row.objectId, row.featureIds, row.featureIds.flatMap(id => {
        const polygons = byId.get(id)
        if (!polygons) throw new Error('Footprint missing from registered version')
        return polygons
      }), false)),
    ],
  }
}

export type SpatialMap = Awaited<ReturnType<typeof readSpatialMap>>

export async function readSpatialImagery(api: PlatformClient, geography: ProjectGeography | undefined,
                                        projectId: string, bounds: GeographicBounds, signal: AbortSignal) {
  if (!geography) return
  const candidates: { asset: AssetRef; bounds: GeographicBounds; credit?: string }[] = []
  // The ortho scene may use a projected CRS. The globe manifest supplies its separate WGS84 image.
  if (geography.globe) {
    try {
      const globe: unknown = await (await api.readFile(geography.globe, signal)).json()
      if (record(globe) && globe.projectId === projectId && globe.crs === 'EPSG:4326' && validGeographicBounds(globe.bounds)
        && covers(globe.bounds, bounds) && record(globe.imagery)
        && typeof globe.imagery.assetId === 'string' && typeof globe.imagery.version === 'string') {
        candidates.push({ asset: { assetId: globe.imagery.assetId, version: globe.imagery.version }, bounds: globe.bounds })
      }
    } catch (error) { if (signal.aborted) throw error }
  }
  candidates.push(...(geography.region?.imagery ?? []).filter(layer => covers(layer.bounds, bounds))
    .sort((a, b) => b.minimumLevel - a.minimumLevel))
  for (const candidate of candidates) {
    try {
      const blob = await (await api.readFile(candidate.asset, signal)).blob()
      if (!blob.size || signal.aborted) continue
      // The asset gateway may serve registered imagery as application/octet-stream.
      const decoded = await createImageBitmap(blob)
      decoded.close()
      if (!signal.aborted) return { ...candidate, blob }
    } catch (error) { if (signal.aborted) throw error }
  }
}
