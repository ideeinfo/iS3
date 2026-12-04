/// <reference types="vite/client" />

import type { components, operations } from '../../generated/platform.openapi'
import telemetry from './telemetry.ndjson?raw'

export type WaterGaugeFrame = components['schemas']['Raw']
export type WaterGaugeObservation = components['schemas']['Observation']
export type WaterGaugePreview = operations['previewTelemetry']['responses'][200]['content']['application/json']
export type WaterGaugeActivation = operations['activateBindings']['responses'][201]['content']['application/json']
export type WaterGaugeIngest = operations['ingestObservation']['responses'][200]['content']['application/json']

// Byte-for-byte copy of the released sample pack's telemetry.ndjson. These are input frames, never stored values.
export const waterGaugeFrames = telemetry.trim().split(/\r?\n/).map(line => JSON.parse(line) as WaterGaugeFrame)

export const waterGaugeTemplate: components['schemas']['Template'] = {
  templateId: 'DEPTH-MM',
  version: '1',
  field: 'depth_mm',
  sourceUnit: 'mm',
  targetUnit: 'm',
  factor: 0.001,
  offset: 0,
  timeField: 'sampledAt',
}

export const waterGaugeBindings: components['schemas']['Binding'][] = [
  { deviceId: 'DEV-01', channel: 'h', pointId: 'PT-01' },
  { deviceId: 'DEV-02', channel: 'h', pointId: 'PT-02' },
]
