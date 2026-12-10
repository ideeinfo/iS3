import type { GeographicBounds, ProjectSpatialExtent } from '../../stores/projectSetup'
import { validGeographicBounds } from '../../stores/projectSetup'

export function deriveBoundsFromRadius(lon: number, lat: number, radiusM: number): GeographicBounds | undefined {
  if (!Number.isFinite(lon) || Math.abs(lon) > 180 || !Number.isFinite(lat) || Math.abs(lat) > 90) return undefined
  if (!Number.isFinite(radiusM) || radiusM < 50 || radiusM > 500000) return undefined
  const dLat = radiusM / 110540
  const cosLat = Math.max(0.05, Math.cos((lat * Math.PI) / 180))
  const dLon = radiusM / (111320 * cosLat)
  const bounds: GeographicBounds = [
    Number(Math.max(-180, lon - dLon).toFixed(5)),
    Number(Math.max(-90, lat - dLat).toFixed(5)),
    Number(Math.min(180, lon + dLon).toFixed(5)),
    Number(Math.min(90, lat + dLat).toFixed(5)),
  ]
  return validGeographicBounds(bounds) ? bounds : undefined
}

export function estimateAreaKm2(bounds: GeographicBounds | undefined): number {
  if (!bounds || !validGeographicBounds(bounds)) return 0
  const [west, south, east, north] = bounds
  const midLat = ((south + north) / 2) * (Math.PI / 180)
  const widthKm = (east - west) * 111.32 * Math.cos(midLat)
  const heightKm = (north - south) * 110.54
  return Math.max(0, widthKm * heightKm)
}

export function buildDefaultExtent(
  lon: number,
  lat: number,
  verticalDatum: string,
  radiusM = 1200,
): ProjectSpatialExtent {
  const bounds = deriveBoundsFromRadius(lon, lat, radiusM) ?? [118.7138, 31.9976, 118.7392, 32.0194]
  return {
    mode: 'radius',
    centerLon: Number(lon.toFixed(6)),
    centerLat: Number(lat.toFixed(6)),
    radiusM,
    bounds,
    verticalDatum: verticalDatum.trim() || 'EGM2008',
    elevationStatus: 'pending',
  }
}
