import type { components, paths } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'

export type IotDevice = components['schemas']['IotDevice']
export type DeviceChannel = components['schemas']['IotDeviceChannel']
export type IotProductDefinition = components['schemas']['IotProductDefinition']
export type IotMeasurementVersion = components['schemas']['IotMeasurementVersion']
export type DefinitionRef = components['schemas']['IotDefinitionRef']

export const definitionKey = (reference: DefinitionRef) => JSON.stringify([reference.code, reference.version])
export const definitionLabel = (reference: DefinitionRef) => reference.code + ' @ ' + reference.version
export const productRef = (product: IotProductDefinition): DefinitionRef => ({ code: product.productId, version: product.version })
export const measurementRef = (measurement: IotMeasurementVersion): DefinitionRef => ({ code: measurement.measurementCode, version: measurement.version })

export function useIotDirectoryCommands() {
  const { api } = useWorkbench()
  let previous: { identity: string; key: string } | undefined
  function execute<T>(path: keyof paths, method: 'POST' | 'PUT', body: object, params?: Record<string, string>) {
    const identity = JSON.stringify([api.sessionContext(), path, method, params, body])
    const key = previous?.identity === identity ? previous.key : crypto.randomUUID()
    previous = { identity, key }
    return api.json<T>(path, { method, params, body, idempotencyKey: key }).then(result => {
      if (previous?.key === key) previous = undefined
      return result
    })
  }
  return { execute }
}
