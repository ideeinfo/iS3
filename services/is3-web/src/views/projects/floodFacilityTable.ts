import type { components } from '../../generated/platform.openapi'
import { FloodFrameTableError, floodTimestamp, readFloodTable } from './floodFrameTable'

export const facilityHeaders = [
  'time', 'zone_id', 'zone_zh', 'zone_en', 'area_m2', 'zone_ring_en_m', 'depth_m', 'volume_m3',
  'wet_area_m2', 'wet_ring_en_m', 'inflow_m3', 'drained_m3',
] as const

type ReplayRow = components['schemas']['FloodFacilityReplayRow']
const decimal = /^[+-]?(?:\d+(?:\.\d+)?|\.\d+)$/

function coordinates(value: string, rowNo: number): [number, number][] {
  if (!value) return []
  const points = value.split(';').map(point => point.trim().split(/\s+/))
  if (points.length < 3 || points.length > 128 || points.some(point =>
    point.length !== 2 || point.some(coord => !decimal.test(coord) || Math.abs(Number(coord)) > 100000)))
    throw new FloodFrameTableError(rowNo)
  return points.map(point => [Number(point[0]), Number(point[1])])
}

export async function readFacilityTable(file: File): Promise<ReplayRow[]> {
  const [head, ...records] = await readFloodTable(file)
  if (head?.cells.length !== facilityHeaders.length || !facilityHeaders.every((value, i) => head.cells[i].trim() === value))
    throw new FloodFrameTableError(1)
  const rows: ReplayRow[] = []
  const times = new Set<string>()
  for (const { rowNo, cells } of records) {
    if (cells.every(cell => !cell.trim())) continue
    if (cells.length !== facilityHeaders.length || rows.length >= 768) throw new FloodFrameTableError(rowNo)
    const [simulationTime, zoneId, zoneZh, zoneEn, area, ring, depth, volume, wetArea, wetRing, inflow, drained] =
      cells.map(cell => cell.trim())
    const key = JSON.stringify([Date.parse(simulationTime), zoneId])
    if (!floodTimestamp(simulationTime) || times.has(key) || !/^[A-Za-z0-9][A-Za-z0-9._-]{0,39}$/.test(zoneId)
      || !zoneZh || !zoneEn || zoneZh.length > 60 || zoneEn.length > 80 || !ring
      || [area, depth, volume, wetArea, inflow, drained].some(value =>
        !decimal.test(value) || !Number.isFinite(Number(value)) || Number(value) < 0))
      throw new FloodFrameTableError(rowNo)
    times.add(key)
    rows.push({ simulationTime, zoneId, zoneZh, zoneEn, areaM2: Number(area), zoneRing: coordinates(ring, rowNo),
      depthM: Number(depth), volumeM3: Number(volume), wetAreaM2: Number(wetArea), wetRing: coordinates(wetRing, rowNo),
      inflowM3: Number(inflow), drainedM3: Number(drained) })
  }
  if (!rows.length) throw new FloodFrameTableError()
  return rows
}
