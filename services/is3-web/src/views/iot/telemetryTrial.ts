import type { components } from '../../generated/platform.openapi'
import { csvSource } from '../data/registrySource'

type Frame = components['schemas']['Raw']
type Binding = components['schemas']['Binding']
type Template = components['schemas']['Template']
type Observation = components['schemas']['Observation']
export type TrialOutcome = 'stored' | 'duplicate' | 'conflict' | 'late' | 'missing'
export type TrialReceipt = { outcome: TrialOutcome; point: string | null }

export type TrialEntry = {
  frame: Frame
  point: string
  outcome: TrialOutcome
  sourceIndex: number
  raw: number | null
  value: number | null
}

function isText(value: unknown): value is string {
  return typeof value === 'string' && !!value.trim()
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === 'object' && !Array.isArray(value)
}

function normalizeTime(value: string) {
  const match = /^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d{1,9}))?(Z|[+-]\d\d:\d\d)$/i.exec(value)
  if (!match) return undefined
  const seconds = Date.parse(match[1] + match[3])
  if (!Number.isFinite(seconds)) return undefined
  return BigInt(seconds) * 1000000n + BigInt((match[2] ?? '').padEnd(9, '0'))
}

function validFrame(frame: unknown): frame is Frame {
  return isRecord(frame) && isText(frame.deviceId) && isText(frame.channel)
    && isText(frame.sampledAt) && normalizeTime(frame.sampledAt) !== undefined
    && typeof frame.seq === 'number' && Number.isInteger(frame.seq) && frame.seq >= 0 && frame.seq <= 2147483647
    && isRecord(frame.payload)
}

function canonicalJson(value: unknown): string {
  if (Array.isArray(value)) return '[' + value.map(canonicalJson).join(',') + ']'
  if (!isRecord(value)) return JSON.stringify(value)
  return '{' + Object.keys(value).sort().map(key => JSON.stringify(key) + ':' + canonicalJson(value[key])).join(',') + '}'
}

export function parseFrameFile(filename: string, content: string): Frame[] {
  const text = content.replace(/^\uFEFF/, '').trim()
  if (!text) throw new Error('Empty frame file')
  const entries: unknown[] = filename.toLowerCase().endsWith('.csv')
    ? csvSource(text).map(({ values }) => {
      const { deviceId, channel, sampledAt, seq, field, value } = values
      if (!isText(field) || !/^\d+$/.test(seq ?? '') || value === undefined) throw new Error('Missing CSV field')
      const raw = value === '' || value.toLowerCase() === 'null' ? null : numberValue(value)
      if (raw !== null && !Number.isFinite(raw)) throw new Error('Invalid CSV reading')
      return { deviceId, channel, sampledAt, seq: Number(seq), payload: { [field]: raw } }
    })
    : text.split(/\r?\n/).filter(line => line.trim()).map(line => JSON.parse(line) as unknown)
  if (!entries.length || !entries.every(validFrame)) throw new Error('Invalid samples')
  return entries
}

export function validTemplate(template: Template): boolean {
  return [template.templateId, template.version, template.sourceUnit, template.targetUnit, template.field].every(isText)
    && template.timeField === 'sampledAt' && Number.isFinite(template.factor) && Number.isFinite(template.offset)
}

function channelKey(deviceId: string, channel: string) {
  return JSON.stringify([deviceId, channel])
}

function numberValue(value: unknown): number {
  if (typeof value === 'number') return value
  if (typeof value !== 'string' || !/^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:e[+-]?\d+)?$/i.test(value.trim())) return NaN
  return Number(value)
}

export function expectedTrial(template: Template, bindings: Binding[], frames: Frame[]): TrialEntry[] | undefined {
  if (!validTemplate(template) || !bindings.length || !frames.length) return undefined
  const points = new Map<string, string>()
  for (const binding of bindings) {
    if (!binding || ![binding.deviceId, binding.channel, binding.pointId].every(isText)) return undefined
    const key = channelKey(binding.deviceId, binding.channel)
    if (points.has(key)) return undefined
    points.set(key, binding.pointId)
  }
  const entries: TrialEntry[] = []
  const seen = new Map<string, { index: number; fingerprint: string }>()
  const latest = new Map<string, bigint>()
  for (const frame of frames) {
    if (!validFrame(frame)) return undefined
    const channel = channelKey(frame.deviceId, frame.channel)
    const point = points.get(channel)
    const time = normalizeTime(frame.sampledAt)!
    if (!point) return undefined
    const key = JSON.stringify([channel, time.toString(), frame.seq])
    const fingerprint = canonicalJson(frame.payload)
    const prior = seen.get(key)
    const reading = Object.hasOwn(frame.payload, template.field) ? frame.payload[template.field] : null
    const raw = reading == null ? null : numberValue(reading)
    const value = raw === null ? null : raw * template.factor + template.offset
    if (raw !== null && (!Number.isFinite(raw) || !Number.isFinite(value))) return undefined
    if (prior) {
      entries.push({ frame, point, outcome: prior.fingerprint === fingerprint ? 'duplicate' : 'conflict',
        sourceIndex: prior.index, raw, value })
      continue
    }
    const last = latest.get(channel)
    const outcome = raw === null ? 'missing' : last !== undefined && time < last ? 'late' : 'stored'
    seen.set(key, { index: entries.length, fingerprint })
    if (last === undefined || time > last) latest.set(channel, time)
    entries.push({ frame, point, outcome, sourceIndex: entries.length, raw, value })
  }
  return entries
}

export function matchingSample(actual: Observation, expected: TrialEntry, template: Template): boolean {
  const quality = expected.outcome === 'late' ? 'late' : expected.raw === null ? 'missing' : 'good'
  return actual.pointId === expected.point
    && normalizeTime(actual.sampledAt) === normalizeTime(expected.frame.sampledAt)
    && actual.rawValue === expected.raw && actual.rawUnit === template.sourceUnit && actual.unit === template.targetUnit
    && actual.templateVersion === template.version && actual.quality === quality
    && (actual.value === expected.value || actual.value !== null && expected.value !== null && expected.raw !== null
      && Math.abs(actual.value - expected.value) <= (Math.abs(expected.raw * template.factor) + Math.abs(template.offset)) * Number.EPSILON * 8)
}

export function matchStoredRows(
  entries: TrialEntry[], receipts: TrialReceipt[], observations: Observation[], template: Template,
) {
  const checked = new Map<number, Observation>()
  const unused = [...observations]
  for (const [index, entry] of entries.entries()) {
    const receipt = receipts[index]
    if (!receipt || receipt.point !== entry.point || entry.outcome === 'conflict') continue
    if (entry.sourceIndex !== index) {
      const matching = checked.get(entry.sourceIndex)
      if (matching) checked.set(index, matching)
      continue
    }
    const match = unused.findIndex(observation => matchingSample(observation, entry, template))
    if (match !== -1) checked.set(index, unused.splice(match, 1)[0])
  }
  return checked
}

export function queryWindow(entries: TrialEntry[]): { from: string; to: string } {
  const ordered = [...entries].sort((left, right) => {
    const a = normalizeTime(left.frame.sampledAt)!
    const b = normalizeTime(right.frame.sampledAt)!
    return a === b ? 0 : a < b ? -1 : 1
  })
  return { from: ordered[0].frame.sampledAt, to: ordered[ordered.length - 1].frame.sampledAt }
}
