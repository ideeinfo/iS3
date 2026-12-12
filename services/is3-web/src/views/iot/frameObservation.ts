import type { Observation } from '../tasks/analysisWorkflow'

export type FrameSource = { deviceId?: string; channel?: string }

export function frameObservation(rows: Observation[], time: string, source?: FrameSource) {
  const instant = Date.parse(time)
  const matches = rows.filter(row => Date.parse(row.sampledAt) === instant
    && (!source?.deviceId || row.deviceId === source.deviceId)
    && (!source?.channel || row.channel === source.channel))
  const distinct = new Set(matches.map(row => JSON.stringify([row.deviceId, row.channel])))
  if (distinct.size > 1) return 'ambiguous'
  return matches.sort((a, b) => (b.sequence ?? 0) - (a.sequence ?? 0))[0] as Observation | undefined
}
