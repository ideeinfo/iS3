import { delimitedRecords } from '../data/registrySource'
import { firstWorksheet } from '../data/registryWorkbook'

export const floodFrameHeaders = ['simulation_time', 'file_name'] as const
export const floodFrameLimit = 24
export const floodRasterLimit = 8 * 1024 * 1024

export type FloodFrameRow = { time: string; name: string }

export class FloodFrameTableError extends Error {
  constructor(readonly row?: number) {
    super('INVALID_FLOOD_FRAME_TABLE')
  }
}

export async function readFloodFrameTable(file: File): Promise<FloodFrameRow[]> {
  const rows = await readFloodTable(file)
  const header = rows[0]?.cells.map(value => value.trim())
  if (header?.length !== 2 || !floodFrameHeaders.every((field, index) => header[index] === field))
    throw new FloodFrameTableError(1)
  const frames: FloodFrameRow[] = []
  const times = new Set<number>()
  for (const row of rows.slice(1)) {
    if (row.cells.every(cell => !cell.trim())) continue
    const [time = '', name = ''] = row.cells.map(cell => cell.trim())
    const instant = Date.parse(time)
    if (row.cells.length !== 2 || !floodTimestamp(time)
      || times.has(instant) || !/^[^/\\\u0000-\u001f]+\.asc$/i.test(name) || name.length > 200)
      throw new FloodFrameTableError(row.rowNo)
    times.add(instant)
    frames.push({ time, name })
    if (frames.length > floodFrameLimit) throw new FloodFrameTableError(row.rowNo)
  }
  if (!frames.length) throw new FloodFrameTableError()
  return frames.sort((a, b) => Date.parse(a.time) - Date.parse(b.time))
}

export function floodTimestamp(value: string) {
  return /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,3})?(?:Z|[+-]\d{2}:\d{2})$/.test(value)
    && Number.isFinite(Date.parse(value))
}

export async function readFloodTable(file: File) {
  const extension = file.name.split('.').at(-1)?.toLowerCase()
  if (file.size > 2 * 1024 * 1024 || !['csv', 'xlsx'].includes(extension ?? '')) throw new FloodFrameTableError()
  return extension === 'csv' ? delimitedRecords(await file.text()) :
    firstWorksheet(new Uint8Array(await file.arrayBuffer())).rows.map(row => ({
      rowNo: row.rowNo, cells: Array.from({ length: Math.max(...row.cells.keys(), -1) + 1 }, (_, i) => row.cells.get(i) ?? ''),
    }))
}
