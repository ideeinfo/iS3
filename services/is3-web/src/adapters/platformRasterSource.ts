import type { components } from '../generated/platform.openapi'
import type { PlatformClient } from '../api/platformClient'
import type { FrameRequest, RasterFrame } from './SceneEngineAdapter'
import { readAsciiGrid } from './rasterGrid'

export function platformRasterSource(api: PlatformClient, scene: Pick<components['schemas']['Scene'], 'breaksM' | 'colorRamp'>,
                                     elevation: number, published?: components['schemas']['Manifest']) {
  return async (request: FrameRequest, signal: AbortSignal): Promise<RasterFrame> => {
    const manifest = published ?? await api.json<components['schemas']['Manifest']>('/results/{resultId}/manifest', {
      params: { resultId: request.resultId }, signal,
    })
    if (manifest.resultId !== request.resultId || manifest.gridVersion !== request.gridVersion) throw new Error('GRID_MISMATCH')
    const frame = manifest.files.find(item => Date.parse(item.simulationTime) === Date.parse(request.simulationTime))
    if (!frame) throw new Error('FRAME_UNAVAILABLE')
    const response = await api.readFile(frame.file, signal)
    return { kind: 'raster', grid: readAsciiGrid(await response.text()), elevation,
      breaks: scene.breaksM, colors: scene.colorRamp }
  }
}
