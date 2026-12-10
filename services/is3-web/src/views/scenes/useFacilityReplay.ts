import { computed, onBeforeUnmount, ref, shallowRef, watch, type Ref } from 'vue'
import { PlatformError, type PlatformClient } from '../../api/platformClient'
import type { SurveyedFacility } from './sceneProfiles'

type Ring = [number, number][]
interface Zone { id: string; zh: string; en: string; areaM2: number; ring?: Ring }
export type FacilityMarker = { pointId: string; zoneId?: string; zoneObjectId?: string; label: string; position: [number, number, number] }
export interface FacilityFrame {
  time: string
  zones: { zoneId: string; depthM: number; volumeM3: number; wetAreaM2: number; wetRing: Ring }[]
  inflowM3: number
  drainedM3: number
}
interface FacilityReplay {
  schemaVersion: number
  kind: string
  unit: string
  coordinateSystem: string
  verticalDatum: string
  referenceHeightM: number
  objectId: string
  modelRef: { assetId: string; version: string }
  zones: Zone[]
  frames: FacilityFrame[]
}

const nonnegative = (value: number) => Number.isFinite(value) && value >= 0
const coordinatePair = (p: unknown): p is [number, number] => Array.isArray(p) && p.length === 2 && p.every(Number.isFinite)
function readReplay(value: unknown, site: SurveyedFacility): FacilityReplay {
  const data = value as Partial<FacilityReplay> | null
  if (!data || data.schemaVersion !== 1 || data.kind !== 'scenario-simulation' || data.unit !== 'm'
      || data.coordinateSystem !== 'facility-local-ENU' || data.verticalDatum !== site.anchor.verticalDatum
      || data.referenceHeightM !== site.anchor.heightM || data.objectId !== site.id
      || data.modelRef?.assetId !== site.model.assetId || data.modelRef.version !== site.model.version
      || !Array.isArray(data.zones) || !data.zones.length || !Array.isArray(data.frames) || !data.frames.length) {
    throw new Error('模拟资产的设施、模型版本或坐标基准不符')
  }
  const ids = new Map<string, number>()
  for (const z of data.zones) {
    if (!z || typeof z.id !== 'string' || !z.id || ids.has(z.id) || typeof z.zh !== 'string' || typeof z.en !== 'string'
        || !Number.isFinite(z.areaM2) || z.areaM2 <= 0) throw new Error('设施分区无效')
    if (z.ring !== undefined && (!Array.isArray(z.ring) || z.ring.length < 3 || !z.ring.every(coordinatePair)))
      throw new Error('设施分区范围无效')
    ids.set(z.id, z.areaM2)
  }
  let previous = -Infinity
  for (const frame of data.frames) {
    const time = Date.parse(frame?.time)
    if (!Number.isFinite(time) || time <= previous || !Array.isArray(frame.zones) || frame.zones.length !== ids.size
        || !nonnegative(frame.inflowM3) || !nonnegative(frame.drainedM3)) throw new Error('设施时次无效')
    const seen = new Set<string>()
    for (const z of frame.zones) {
      const area = ids.get(z?.zoneId)
      if (!z || !area || seen.has(z.zoneId) || ![z.depthM, z.volumeM3, z.wetAreaM2].every(nonnegative)
          || z.wetAreaM2 > area + .001 || !Array.isArray(z.wetRing)
          || (z.wetAreaM2 > 0 ? z.wetRing.length < 3 : z.wetRing.length !== 0)
          || !z.wetRing.every(coordinatePair)) {
        throw new Error('设施水面几何无效')
      }
      seen.add(z.zoneId)
    }
    previous = time
  }
  return data as FacilityReplay
}

export function useFacilityReplay(api: PlatformClient, projectId: () => string, site: () => SurveyedFacility | undefined,
                                  active: Ref<boolean>, moving: Ref<boolean>) {
  const dataset = shallowRef<FacilityReplay>()
  const status = ref<'idle' | 'loading' | 'ready' | 'missing' | 'denied' | 'failed'>('idle')
  const index = ref(0)
  const playing = ref(false)
  const frame = computed(() => dataset.value?.frames[index.value])
  const volume = computed(() => frame.value?.zones.reduce((sum, z) => sum + z.volumeM3, 0) ?? 0)
  let request: AbortController | undefined
  async function load() {
    request?.abort()
    playing.value = false
    dataset.value = undefined
    const currentSite = site()
    const asset = currentSite?.replay
    if (!asset || !currentSite) { status.value = 'missing'; return }
    const pending = new AbortController()
    request = pending
    status.value = 'loading'
    try {
      const response = await api.readFile(asset, pending.signal)
      const parsed = readReplay(await response.json(), currentSite)
      if (pending.signal.aborted) return
      index.value = Math.min(index.value, parsed.frames.length - 1)
      dataset.value = parsed
      status.value = 'ready'
    } catch (error) {
      if (pending.signal.aborted) return
      status.value = error instanceof PlatformError && error.status === 404 ? 'missing'
        : error instanceof PlatformError && error.status === 403 ? 'denied' : 'failed'
    }
  }
  watch([projectId, () => api.sessionContext(), () => site()?.id, () => site()?.model.assetId, () => site()?.model.version,
    () => site()?.anchor.heightM, () => site()?.anchor.verticalDatum,
    () => site()?.replay?.assetId, () => site()?.replay?.version], () => {
    request?.abort()
    playing.value = false
    index.value = 0
    dataset.value = undefined
    status.value = 'idle'
    if (active.value) void load()
  })
  watch(active, visible => {
    playing.value = false
    if (visible && status.value === 'idle') void load()
  }, { immediate: true })
  function select(i: number) {
    playing.value = false
    if (dataset.value?.frames[i]) index.value = i
  }
  function toggle() {
    if (!active.value || !dataset.value) return
    if (!playing.value && index.value === dataset.value.frames.length - 1) index.value = 0
    playing.value = !playing.value
  }
  watch([playing, index, moving], (_value, _old, clean) => {
    if (!playing.value || !active.value || moving.value || !dataset.value) return
    if (index.value === dataset.value.frames.length - 1) { playing.value = false; return }
    const timer = window.setTimeout(() => { index.value++ }, 1500)
    clean(() => window.clearTimeout(timer))
  })
  onBeforeUnmount(() => request?.abort())
  return { dataset, status, index, playing, frame, volume, load, select, toggle }
}
