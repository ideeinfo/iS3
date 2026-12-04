import type { ReplayPolicy } from '../../stores/projectSetup'
import type { RasterFrame } from '../../adapters/SceneEngineAdapter'
import { sampleRaster } from '../../adapters/rasterGrid'

export interface ShatinFloodReplayFrame {
  simulationTime: string
  extrapolated: boolean
  displayValue: number | null
  thresholdM: number
  floodedAreaM2: number
  raster: RasterFrame
}

export function buildFloodReplay(sources: RasterFrame[], times: string[], entrance: [number, number],
                                policy: ReplayPolicy): ShatinFloodReplayFrame[] {
  if (!sources.length || sources.length !== times.length) throw new Error('Each simulation time needs a source raster')
  const last = sources[sources.length - 1]
  const after = last.grid
  const geometry = ['xul', 'yul', 'rows', 'columns', 'cellSize', 'noData'] as const
  for (const [index, source] of sources.entries()) {
    if (!Number.isFinite(Date.parse(times[index])) || index && Date.parse(times[index]) <= Date.parse(times[index-1]))
      throw new Error('Simulation times must be in increasing order')
    if (geometry.some(key => source.grid[key] !== after[key]) || source.grid.values.length !== after.values.length)
      throw new Error('Flood grids do not align')
  }
  function summarize(raster: RasterFrame, simulationTime: string, extrapolated: boolean): ShatinFloodReplayFrame {
    const { grid } = raster
    let floodedCells = 0
    for (const depth of grid.values) {
      if (depth !== grid.noData && depth >= policy.thresholdM) floodedCells++
    }
    return { simulationTime, extrapolated, raster, thresholdM: policy.thresholdM, floodedAreaM2: floodedCells * grid.cellSize ** 2,
      displayValue: sampleRaster(grid, ...entrance)?.value ?? null }
  }

  const originals = sources.map((raster,index) => summarize(raster, times[index], false))
  if (!policy.leadMinutes.length) return originals
  if (sources.length < 2) throw new Error('Forecasting requires two source rasters')
  const before = sources[sources.length-2].grid
  const base = Date.parse(times[times.length-1])
  const duration = base - Date.parse(times[times.length-2])
  return [...originals, ...policy.leadMinutes.map(minutes => {
      const advance = minutes * 60_000
      const fraction = advance / duration
      const values = new Float64Array(after.values.length)
      for (let cell = 0; cell < values.length; cell++) {
        const a = before.values[cell]
        const b = after.values[cell]
        // 延续两个原始帧之间的逐格变化率。缺数留空，干格下限为零。
        values[cell] = a === before.noData || b === after.noData
          ? after.noData : Math.max(0, Math.round((b + (b - a) * fraction) * 1000) / 1000)
      }
      const raster = { ...last, grid: { ...after, values } }
      return summarize(raster, new Date(base + advance).toISOString(), true)
    }),
  ]
}
