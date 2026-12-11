import { computed, ref, shallowRef, watch } from 'vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { checkProjectSetup, type ProjectSetup, type SpatialRegionBinding } from '../../stores/projectSetup'
import { useWorkbench } from '../../workbench/context'
import type { ListedObject } from '../projects/projectCatalog'
import { readSpatialTargets, type SpatialTarget } from './spatialResultGeometry'

export type SpatialResult = components['schemas']['SpatialObjectResult']
type AssetRef = components['schemas']['AssetRef']
type Failure = 'denied' | 'failed'
export type SpatialTargetState = 'loading' | 'ready' | 'empty' | Failure
export type SpatialResultState = 'loading' | 'ready' | 'missing' | Failure
type Region = { binding: SpatialRegionBinding; targets: SpatialTarget[]; timeZone: string; batch?: SpatialResult; failure?: Failure }

function failureKind(error: unknown): Failure {
  return error instanceof PlatformError && (error.status === 401 || error.status === 403) ? 'denied' : 'failed'
}

function notFound(error: unknown) { return error instanceof PlatformError && error.status === 404 }
function sameAsset(a: AssetRef, b: AssetRef) { return a.assetId === b.assetId && a.version === b.version }

function matchesGeometry(row: SpatialResult, binding: SpatialRegionBinding) {
  return row.regionId === binding.objectId && sameAsset(row.model, binding.model)
    && [binding.boundary, binding.footprints].every(file => row.inputs.some(input => sameAsset(input, file)))
}

export function useSpatialResults() {
  const { api, project, sessionKey } = useWorkbench()
  const regions = shallowRef<Region[]>([])
  const targetState = ref<SpatialTargetState>('empty')
  const resultState = ref<SpatialResultState>('missing')
  const refreshTargets = ref(0)
  const refreshResult = ref(0)
  const selectedKey = ref('')
  const result = shallowRef<SpatialResult>()
  const enabled = computed(() => !!project.setup?.spatialRegions?.length)
  const targets = computed(() => regions.value.flatMap(region => region.targets))
  const selectedTarget = computed(() => targets.value.find(shape => shape.key === selectedKey.value))
  const selectedRegion = computed(() => regions.value.find(region => region.binding.objectId === selectedTarget.value?.regionId))
  const timeZone = computed(() => selectedRegion.value?.timeZone ?? 'UTC')

  async function loadRegion(region: SpatialRegionBinding, setup: ProjectSetup, version: string,
                            names: ReadonlyMap<string, string>, signal: AbortSignal): Promise<Region> {
    let batch: SpatialResult | undefined
    let failure: Failure | undefined
    try {
      batch = await api.json<SpatialResult>('/spatial-results', { query: { objectId: region.objectId }, signal })
    } catch (error) {
      if (signal.aborted) throw error
      if (!notFound(error)) failure = failureKind(error)
    }
    // A completed run uses the boundary and footprints from its own published revision.
    let document = setup
    if (batch && batch.configurationVersion !== version) {
      const archived = await api.json<unknown>('/project-setup/revisions/{version}', {
        params: { version: batch.configurationVersion }, signal,
      })
      document = checkProjectSetup(archived)
    }
    const binding = document.spatialRegions?.find(row => row.objectId === region.objectId)
    if (!binding || batch && (batch.objectId !== region.objectId || !matchesGeometry(batch, binding)))
      throw new Error('Spatial result and registered geometry do not match')
    return { binding, batch, failure, timeZone: document.flood?.replay?.timeZone ?? 'UTC',
      targets: await readSpatialTargets(api, binding, names, signal) }
  }

  watch([sessionKey, () => project.setup, () => project.setupState?.currentVersion, refreshTargets],
    async ([session, setup, version], previous, cleanup) => {
      const controller = new AbortController()
      const { signal } = controller
      cleanup(() => controller.abort())
      regions.value = []
      if (session !== previous?.[0] || version !== previous?.[2]) selectedKey.value = ''
      targetState.value = 'empty'
      if (!session || !setup?.spatialRegions?.length || !version) return
      targetState.value = 'loading'
      try {
        const objects = await api.json<ListedObject[]>('/objects', { signal })
        const names = new Map(objects.map(row => [row.objectId, row.name]))
        const allowed = setup.spatialRegions.filter(region => names.has(region.objectId))
        const loaded = await Promise.allSettled(allowed.map(region => loadRegion(region, setup, version, names, signal)))
        if (signal.aborted) return
        regions.value = loaded.flatMap(item => item.status === 'fulfilled' ? [item.value] : [])
        const problem = loaded.find(item => item.status === 'rejected')
        targetState.value = regions.value.length ? 'ready' : problem ? failureKind(problem.reason) : 'empty'
      } catch (error) {
        if (!signal.aborted) targetState.value = failureKind(error)
      }
    }, { immediate: true })

  watch([sessionKey, selectedRegion, selectedTarget, refreshResult], async ([session, region, target], _, cleanup) => {
    const controller = new AbortController()
    const { signal } = controller
    cleanup(() => controller.abort())
    result.value = undefined
    resultState.value = 'missing'
    if (!session || !region || !target) return
    if (region.failure) {
      resultState.value = region.failure
      return
    }
    const batch = region.batch
    if (!batch) return
    resultState.value = 'loading'
    try {
      const row = target.isRegion ? batch : await api.json<SpatialResult>('/spatial-results', {
        query: { objectId: target.id, runId: batch.runId }, signal,
      })
      if (signal.aborted) return
      if (row.objectId !== target.id || row.runId !== batch.runId || row.configurationVersion !== batch.configurationVersion
        || !matchesGeometry(row, region.binding) || row.featureIds.length !== target.featureIds.length
        || !target.featureIds.every(id => row.featureIds.includes(id))) throw new Error('Spatial result does not match the selected object')
      result.value = row
      resultState.value = 'ready'
    } catch (error) {
      if (!signal.aborted) resultState.value = notFound(error) ? 'missing' : failureKind(error)
    }
  })

  function select(key: string) {
    selectedKey.value = targets.value.some(shape => shape.key === key) ? key : ''
  }
  function retryTargets() { refreshTargets.value++ }
  function retryResult() {
    if (selectedRegion.value?.failure) retryTargets()
    else refreshResult.value++
  }
  return { enabled, targets, targetState, selectedTarget, select, result, resultState, timeZone, retryTargets, retryResult }
}
