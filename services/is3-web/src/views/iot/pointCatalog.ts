import { useMeasurementPage } from './measurementPage'
import { computed, ref, watch } from 'vue'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'

export type MarkerCoordinate = components['schemas']['UnifyIotTwinBindingRequest']['markerCoord']
export type ModelXYZ = [number, number, number]
export type ModelPart = { key: string; label: string; layerId: string; assetId: string; version: string }
export type BindingWorkspace = components['schemas']['IotTwinWorkspace']
export type LiveBinding = BindingWorkspace['bindings'][number]
export type PointDirectoryEntry = {
  id: string
  name?: string
  category: string
  context?: string
  reading?: string
  badge?: string
  color?: string
  locatable?: boolean
  testId?: string
}

export function modelCrs(part: Pick<ModelPart, 'assetId' | 'version'>) {
  return part.assetId + ':v' + part.version + '/XYZ'
}

export function modelPosition(coord: MarkerCoordinate, part: ModelPart, enu?: string): ModelXYZ | undefined {
  if (coord.crs === modelCrs(part)) return [coord.e, coord.n, coord.u]
  if (enu && coord.crs === enu) return [coord.e, coord.u, -coord.n]
}

export function fromModelPosition([x, y, z]: ModelXYZ, part: ModelPart, enu?: string): MarkerCoordinate {
  return enu ? { e: x, n: -z, u: y, crs: enu } : { e: x, n: y, u: z, crs: modelCrs(part) }
}

export function usePointCatalog() {
  const { api, bearer, project, t } = useWorkbench()
  const page = useMeasurementPage()
  const workspace = ref<BindingWorkspace>()
  const bindingError = ref('')
  const revision = ref(0)
  const bindings = computed(() => workspace.value?.bindings.filter(row => row.siteMode === project.site) ?? [])
  const pointLocations = computed(() => workspace.value?.pointLocations ?? [])
  const points = computed(() => page.known.value.map(p => ({ ...p, kind: 'point', parentId: p.parentId ?? null })))
  const directory = computed(() => page.data.value.items.map(p => ({
    id: p.objectId, name: p.name, category: p.category, context: [p.parentName,p.channel].filter(Boolean).join(' · '),
    locatable: !!project.setup?.iot?.points[p.objectId]?.anchor,
  })))
  watch([bearer, () => project.currentProjectId, revision], async ([session], _, clean) => {
    const request = new AbortController()
    clean(() => request.abort())
    workspace.value = undefined
    bindingError.value = ''
    if (!session) return
    try {
      const data = await api.json<BindingWorkspace>('/iot/twin-bindings', { signal: request.signal })
      if (!request.signal.aborted) workspace.value = data
    } catch {
      if (!request.signal.aborted) bindingError.value = t('绑定目录读取失败。','Binding catalog could not be loaded.')
    }
  },{ immediate:true })
  return { points, directory, registeredIds:page.ids, controls: page.controls, workspace, bindings, pointLocations,
    problems: computed(() => [page.error.value,bindingError.value].filter(Boolean)), loading:page.loading,
    reload: () => { page.reload(); revision.value++ } }
}
