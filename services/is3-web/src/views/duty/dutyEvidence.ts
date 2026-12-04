import { computed } from 'vue'
import type { PlatformClient } from '../../api/platformClient'
import { readAsciiGrid } from '../../adapters/rasterGrid'
import type { RasterFrame } from '../../adapters/SceneEngineAdapter'
import { useWorkbench } from '../../workbench/context'
import type { Model } from './workbenchActions'

export function useDutyWorkflow() {
  const { project } = useWorkbench()
  return computed(() => project.setupState?.dutyWorkflow ?? project.setup?.workflows?.duty)
}

export function sourceFrames(manifest: Model<'Manifest'>, timeZone: string) {
  const format = new Intl.DateTimeFormat('en-GB', { timeZone, hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
  return [...manifest.files].sort((a, b) => Date.parse(a.simulationTime) - Date.parse(b.simulationTime))
    .map(({ simulationTime: time, file }) => ({ time, file, label: format.format(new Date(time)) }))
}

export async function evidenceRaster(api: PlatformClient, file: Model<'FileMeta'>, threshold: number,
                                     palette?: { breaksM: number[]; colorRamp: string[] }): Promise<RasterFrame> {
  const source = await api.readFile(file)
  return { kind: 'raster', grid: readAsciiGrid(await source.text()), elevation: 0,
    breaks: palette?.breaksM ?? [threshold], colors: palette?.colorRamp ?? ['#89cce7', '#b75355'] }
}
