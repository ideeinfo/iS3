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
    if (String(manifest.resultId) !== String(request.resultId) || String(manifest.gridVersion) !== String(request.gridVersion)) throw new Error('GRID_MISMATCH')
    const frame = manifest.files.find(item => Date.parse(item.simulationTime) === Date.parse(request.simulationTime))
    if (!frame) throw new Error('FRAME_UNAVAILABLE')
    const response = await api.readFile(frame.file, signal, undefined, 'ascii-grid')
    return { kind: 'raster', grid: readAsciiGrid(await response.text()), elevation,
      breaks: scene.breaksM, colors: scene.colorRamp }
  }
}

export type ReplayRasterReader = (time: string, prefetch?: boolean) => Promise<RasterFrame>

// 每次读取联动资料创建独立实例，清单固定到这次读取，帧按采样时刻复用。
export function createReplayRasterReader(api: PlatformClient, scene: components['schemas']['Scene'],
                                         resultId: string, signal: AbortSignal,
                                         initialManifest?: components['schemas']['Manifest']): ReplayRasterReader {
  const session = api.sessionContext()
  const gridVersion = scene.gridVersion
  const frames = new Map<number, RasterFrame>()
  const pending = new Map<number, Promise<RasterFrame>>()
  const byteLimit = 16 * 1024 * 1024
  let bytes = 0
  let manifest = initialManifest ? Promise.resolve(initialManifest) : undefined
  function clear() {
    frames.clear()
    pending.clear()
    bytes = 0
    manifest = undefined
  }
  signal.addEventListener('abort', clear, { once: true })
  function checkSession() {
    signal.throwIfAborted()
    if (!session || session !== api.sessionContext()) {
      clear()
      throw new Error('STALE_CONTEXT')
    }
  }
  async function load(time: string, instant: number, prefetch: boolean) {
    manifest ??= api.json<components['schemas']['Manifest']>('/results/{resultId}/manifest', {
      params: { resultId }, signal,
    })
    const current = manifest
    try {
      const published = await current
      checkSession()
      if (current !== manifest) throw new Error('STALE_CONTEXT')
      const read = platformRasterSource(api, scene, 0, published)
      const frame = await read({ resultId, gridVersion, simulationTime: time, conditionRules: [] }, signal)
      checkSession()
      if (current !== manifest) throw new Error('STALE_CONTEXT')
      const size = frame.grid.values.byteLength
      if (size <= byteLimit) {
        frames.set(instant, frame)
        bytes += size
        while (frames.size > 4 || bytes > byteLimit) {
          const [key, oldest] = frames.entries().next().value!
          frames.delete(key)
          bytes -= oldest.grid.values.byteLength
        }
      }
      return frame
    } catch (error) {
      // 预读的单帧出错时不影响正在显示的主帧，用户选择该帧时再请求。
      if (!prefetch && manifest === current) clear()
      throw error
    }
  }
  return async (time, prefetch = false) => {
    checkSession()
    const instant = Date.parse(time)
    if (!Number.isFinite(instant)) throw new Error('FRAME_UNAVAILABLE')
    const hit = frames.get(instant)
    if (hit) {
      frames.delete(instant)
      frames.set(instant, hit)
      return hit
    }
    let job = pending.get(instant)
    if (!job) {
      job = load(time, instant, prefetch).finally(() => {
        if (pending.get(instant) === job) pending.delete(instant)
      })
      pending.set(instant, job)
    }
    return job
  }
}
