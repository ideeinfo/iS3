import type { PlatformClient } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { platformRasterSource, type ReplayRasterReader } from '../../adapters/platformRasterSource'
import { sampleRaster } from '../../adapters/rasterGrid'
import type { ProjectFloodSetup } from '../../stores/projectSetup'
import { type Observation, type Sample, type Scene } from '../tasks/analysisWorkflow'

export type Elevation = { localXY: [number, number]; groundM: number; sillM: number; verticalDatum: string }
export type WarningState = components['schemas']['PubState']

export async function hasReadyResult(api: PlatformClient, resultId: string, signal: AbortSignal) {
  const matches = await api.json<components['schemas']['ReadyResultEntry'][]>('/results', { query: { resultId }, signal })
  return matches.some(item => item.resultId === resultId)
}

export async function findSceneVersion(api: PlatformClient, id: string, version: string, signal: AbortSignal) {
  const matches = await api.json<components['schemas']['SceneVersionEntry'][]>('/scenes', { query: { sceneId: id }, signal })
  return matches.find(item => item.sceneId === id && item.version === version)
}

export function readFloodScene(api: PlatformClient, signal: AbortSignal, config: ProjectFloodSetup) {
  return api.json<Scene>('/scenes/{sceneId}/versions/{version}', {
    params: { sceneId: config.scene.sceneId, version: config.scene.version }, signal,
  })
}

export async function readElevation(api: PlatformClient, signal: AbortSignal, config: ProjectFloodSetup) {
  const response = await api.readFile(config.terrain, signal, undefined, 'scene-file')
  return response.json() as Promise<Elevation>
}

export async function floodSampleCell(api: PlatformClient, signal: AbortSignal, config: ProjectFloodSetup, terrain?: Elevation,
                                      readFrame?: ReplayRasterReader) {
  if (config.sampleCell) return config.sampleCell
  const ground = terrain ?? await readElevation(api, signal, config)
  const grid = readFrame ? await readFrame(config.times[0]) : await platformRasterSource(api, config.scene, ground.groundM)({
    resultId: config.resultId, gridVersion: config.scene.gridVersion, simulationTime: config.times[0], conditionRules: [],
  }, signal)
  const cell = sampleRaster(grid.grid, ...ground.localXY)
  if (!cell) throw new Error('POINT_OUTSIDE_GRID')
  return { row: cell.row, col: cell.col }
}

export function metre(value: number | null | undefined) { return value == null ? '—' : `${value.toFixed(3)} m` }

export function levelAt(sample: Pick<Sample, 'displayValue'> | undefined, elevation: Elevation | undefined) {
  return sample?.displayValue == null || !elevation ? undefined : elevation.groundM + sample.displayValue
}

export function observationsThrough(series: Observation[], frame: string) {
  return series.filter(point => Date.parse(point.sampledAt) <= Date.parse(frame))
}
