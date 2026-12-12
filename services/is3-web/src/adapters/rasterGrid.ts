import type { ConditionColorRule, RasterFrame, RasterGrid } from './SceneEngineAdapter'

export function readAsciiGrid(source: string): RasterGrid {
  const lines = source.trim().split(/\r?\n/)
  const header = new Map<string, number>()
  for (const line of lines.slice(0, 6)) {
    const [rawKey, rawValue, ...rest] = line.trim().split(/\s+/)
    const key = rawKey.toLowerCase()
    const value = Number(rawValue)
    if (header.has(key) || rest.length || !Number.isFinite(value)) throw new Error('Invalid ASC header')
    header.set(key, value)
  }
  const required = (key: string) => {
    const value = header.get(key)
    if (value === undefined) throw new Error(`Missing ASC field ${key}`)
    return value
  }
  const rows = required('nrows')
  const columns = required('ncols')
  const cellSize = required('cellsize')
  if (!Number.isSafeInteger(rows) || !Number.isSafeInteger(columns) || rows < 1 || columns < 1 || cellSize <= 0
      || lines.length !== rows + 6 || !Number.isSafeInteger(rows * columns)) {
    throw new Error('Invalid ASC dimensions')
  }
  const values = new Float64Array(rows * columns)
  for (let row = 0; row < rows; row++) {
    const cells = lines[row + 6].trim().split(/\s+/).map(Number)
    if (cells.length !== columns || cells.some(value => !Number.isFinite(value))) throw new Error('Invalid ASC row')
    values.set(cells, row * columns)
  }
  return {
    xul: required('xllcorner'), yul: upperEdge(required('yllcorner'), rows, cellSize),
    rows, columns, cellSize, noData: required('nodata_value'), values,
  }
}

function decimalParts(values: number[]) {
  const parts = values.map(value => {
    const [mantissa, exp = '0'] = String(value).split('e')
    return { value: BigInt(mantissa.replace('.', '')), power: Number(exp) - (mantissa.split('.')[1]?.length ?? 0) }
  })
  const scale = Math.min(...parts.map(part => part.power))
  return { scale, values: parts.map(part => part.value * 10n ** BigInt(part.power - scale)) }
}

function upperEdge(bottom: number, rows: number, step: number) {
  const { scale, values: [base, size] } = decimalParts([bottom, step])
  return Number(String(base + BigInt(rows) * size) + 'e' + scale)
}

function gridIndex(a: number, b: number, step: number) {
  const index = (a - b) / step
  if (!Number.isFinite(index) || step <= 0) return NaN
  const tolerance = 4 * Number.EPSILON * (Math.abs(a) + Math.abs(b) + step) / step
  if (Math.abs(index - Math.round(index)) > tolerance) return Math.floor(index)
  const { values: [left, right, size] } = decimalParts([a, b, step])
  return left < right ? -1 : Number((left - right) / size)
}

export function sampleRaster(grid: RasterGrid, easting: number, northing: number) {
  // 只在接近格线时以十进制复核，避免 0.3 / 0.1 被向下取到左格。
  const column = gridIndex(easting, grid.xul, grid.cellSize)
  const row = gridIndex(grid.yul, northing, grid.cellSize)
  if (!Number.isFinite(row) || !Number.isFinite(column) || column < 0 || column >= grid.columns || row < 0 || row >= grid.rows) {
    return undefined
  }
  const raw = grid.values[row * grid.columns + column]
  return { row: row + 1, col: column + 1, value: raw === grid.noData ? null : raw }
}

export function rasterPosition(grid: RasterGrid, coordinates: readonly [number, number]) {
  const [east, north] = coordinates
  if (!sampleRaster(grid, east, north)) return undefined
  return {
    left: (east - grid.xul) / (grid.columns * grid.cellSize) * 100,
    top: (grid.yul - north) / (grid.rows * grid.cellSize) * 100,
  }
}

export function ruleColor(value: number | null, rules: ConditionColorRule[], fallback: string): string {
  if (value === null) return fallback
  let selected: ConditionColorRule | undefined
  for (const rule of rules) {
    const matches = rule.operator === '>=' && value >= rule.threshold
        || rule.operator === '>' && value > rule.threshold
        || rule.operator === '<=' && value <= rule.threshold
        || rule.operator === '<' && value < rule.threshold
        || rule.operator === '==' && value === rule.threshold
    if (matches && (!selected || Math.abs(value - rule.threshold) < Math.abs(value - selected.threshold))) selected = rule
  }
  return selected?.color ?? fallback
}

export function rasterTexture(frame: RasterFrame): HTMLCanvasElement {
  const { grid, breaks, colors } = frame
  if (colors.length !== breaks.length + 1 || breaks.some((value, index) => !Number.isFinite(value)
      || index > 0 && value <= breaks[index - 1])) {
    throw new Error('Invalid raster color ramp')
  }
  const canvas = document.createElement('canvas')
  canvas.width = grid.columns
  canvas.height = grid.rows
  const context = canvas.getContext('2d', { willReadFrequently: true })
  if (!context) throw new Error('Cannot create raster texture')
  const palette = colors.map(color => {
    context.clearRect(0, 0, 1, 1)
    context.fillStyle = color
    context.fillRect(0, 0, 1, 1)
    return context.getImageData(0, 0, 1, 1).data
  })
  const pixels = context.createImageData(grid.columns, grid.rows)
  for (let index = 0; index < grid.values.length; index++) {
    const value = grid.values[index]
    if (value === grid.noData || value === 0) continue
    const bin = breaks.findIndex(boundary => value < boundary)
    pixels.data.set(palette[bin === -1 ? breaks.length : bin], index * 4)
  }
  context.putImageData(pixels, 0, 0)
  return canvas
}

export function depthHighlightMask(grid: RasterGrid, threshold: number): Uint8Array {
  const { values, noData, columns } = grid
  const mask = Uint8Array.from(values, depth => depth !== noData && depth > 0 && depth >= threshold ? 1 : 0)
  for (let index = 0; index < mask.length; index++) {
    if (!mask[index]) continue
    const column = index % columns
    // 描边只占用达标格，保留干格与无数据区。
    if (column === 0 || column === columns - 1 || !mask[index - 1] || !mask[index + 1]
      || !mask[index - columns] || !mask[index + columns]) mask[index] = 2
  }
  return mask
}

export function depthHighlightTexture(grid: RasterGrid, threshold: number): HTMLCanvasElement {
  const canvas = document.createElement('canvas')
  canvas.width = grid.columns
  canvas.height = grid.rows
  const context = canvas.getContext('2d', { willReadFrequently: true })
  if (!context) throw new Error('Cannot create the depth highlight texture')
  const mask = depthHighlightMask(grid, threshold)
  const pixels = context.createImageData(canvas.width, canvas.height)
  const fill = [255, 168, 39, 151]
  const outline = [255, 224, 130, 245]
  for (let index = 0; index < mask.length; index++) {
    if (mask[index]) pixels.data.set(mask[index] === 2 ? outline : fill, index * 4)
  }
  context.putImageData(pixels, 0, 0)
  return canvas
}
