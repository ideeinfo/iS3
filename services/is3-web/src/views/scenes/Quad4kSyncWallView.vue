<script setup lang="ts">
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ExternalLink } from 'lucide-vue-next'
import { createReplayRasterReader, type ReplayRasterReader } from '../../adapters/platformRasterSource'
import { projectClock } from '../../workbench/projectTime'
import type { ListedObject } from '../projects/projectCatalog'
import { observed, useAnalysisWorkflow, type Manifest, type Observation, type Sample, type Scene } from '../tasks/analysisWorkflow'
import FloodGridPreview from './FloodGridPreview.vue'
import { floodSampleCell, readElevation, readFloodScene, levelAt, metre, observationsThrough, type Elevation, type WarningState } from './floodScene'

type State = { simulationTime: string; objectId: string }
type Message = { kind: 'state'; sentAt: number; state: State } | { kind: 'request' }
const { api, t, locale, project, sessionKey, manifest, sample, observation } = useAnalysisWorkflow()
const flood = computed(() => project.setup?.flood)
const frames = computed<string[]>(() => flood.value?.times ?? [])
const route = useRoute()
const loading = ref(false)
const frameIndex = ref(0)
const selected = ref<State['objectId']>('')
const latency = ref<number>()
const channelAvailable = ref(false)
const scene = ref<Scene>()
const readFrame = shallowRef<ReplayRasterReader>()
let evidence: AbortController | undefined
onBeforeUnmount(() => evidence?.abort())
const elevation = ref<Elevation>()
const entranceName = ref('')
const samples = ref<Record<string, Sample>>({})
const interior = ref<Record<string, Sample>>({})
const series = ref<Observation[]>([])
const fetchedPublication = ref<WarningState>()
const publicationId = computed(() => typeof route.query.publication === 'string' ? route.query.publication : '')
const publication = computed(() => fetchedPublication.value?.publicationId === publicationId.value
  ? fetchedPublication.value : undefined)
const dataMissing = ref(false)
const frame = computed(() => frames.value[frameIndex.value])
const depth = computed(() => samples.value[frame.value]?.displayValue)
const level = computed(() => levelAt(samples.value[frame.value], elevation.value))
const above = computed(() => level.value == null || !elevation.value ? undefined : Math.max(0, level.value - elevation.value.sillM))
const measurement = computed(() => observed(series.value, frame.value))
const measuredTrend = computed(() => observationsThrough(series.value, frame.value))
let channel: BroadcastChannel | undefined
let hasLocalChange = false
const now = () => performance.timeOrigin + performance.now()

function transmit() {
  hasLocalChange = true
  channel?.postMessage({ kind: 'state', sentAt: now(), state: { simulationTime: frame.value, objectId: selected.value } } satisfies Message)
}
function receive(event: MessageEvent<Message>) {
  const data = event.data
  if (data?.kind === 'request') {
    if (hasLocalChange) transmit()
    return
  }
  if (data?.kind !== 'state' || !data.state || !Number.isFinite(data.sentAt)) return
  const index = frames.value.indexOf(data.state.simulationTime)
  if (index < 0 || ![flood.value?.scene.objectId, ''].includes(data.state.objectId)) return
  frameIndex.value = index
  selected.value = data.state.objectId
  latency.value = Math.max(0, Math.round(now() - data.sentAt))
}
function resetEvidence() {
  evidence?.abort()
  readFrame.value = undefined
  scene.value = undefined
  elevation.value = undefined
  entranceName.value = ''
  samples.value = {}
  interior.value = {}
  series.value = []
  dataMissing.value = false
  fetchedPublication.value = undefined
  loading.value = false
}
async function refreshEvidence() {
  if (loading.value || !sessionKey.value) return
  resetEvidence()
  const request = new AbortController()
  evidence = request
  loading.value = true
  try {
    await loadEvidence(request.signal)
  } catch {
    if (!request.signal.aborted) dataMissing.value = true
  } finally {
    if (request === evidence) loading.value = false
  }
}
function moveTime(value: number | number[]) {
  if (typeof value !== 'number' || value === frameIndex.value) return
  frameIndex.value = value
  transmit()
}
function pickEntrance() {
  selected.value = flood.value?.scene.objectId ?? ''
  transmit()
}
function openWindow() {
  window.open(window.location.href, 'is3-quad-wall-' + Date.now(), 'popup,width=1360,height=950')
}
const formatTime = computed(() => projectClock(locale.value, flood.value?.replay?.timeZone, frames.value))

async function loadEvidence(signal: AbortSignal) {
  const config = flood.value
  if (!config) return
  const requestedPublicationId = publicationId.value
  const interiorId = typeof route.query.interior === 'string' ? route.query.interior : ''
  const sceneRequest = readFloodScene(api, signal, config)
  const manifestRequest = api.json<Manifest>('/results/{resultId}/manifest', { params: { resultId: config.resultId }, signal })
  const rasterReader = Promise.all([sceneRequest, manifestRequest]).then(([current, published]) => {
    if (signal.aborted || config !== flood.value) return
    const reader = createReplayRasterReader(api, current, config.resultId, signal, published)
    // 只在场景与成果清单均获准后预读相邻的一帧，与物联及高程读取重叠，不阻塞当前画面。
    const adjacent = config.times[frameIndex.value + 1] ?? config.times[frameIndex.value - 1]
    const file = adjacent && published.files.find(item => Date.parse(item.simulationTime) === Date.parse(adjacent))?.file
    if (file && file.byteSize > 0 && file.byteSize <= 8 * 1024 * 1024) {
      void reader(adjacent, true).catch(() => undefined)
    }
    return reader
  })
  const parts = await Promise.allSettled([
    sceneRequest, readElevation(api, signal, config), observation(config.pointId, config.times),
    requestedPublicationId ? api.json<WarningState>('/publications/{publicationId}',
      { params: { publicationId: requestedPublicationId }, signal }) : Promise.resolve(undefined),
    interiorId ? manifest(interiorId) : Promise.resolve(undefined),
    api.json<ListedObject[]>('/objects', { signal }), rasterReader,
  ])
  if (signal.aborted || config !== flood.value) return
  entranceName.value = parts[5].status === 'fulfilled'
    ? parts[5].value.find(item => String(item.objectId) === String(config.scene.objectId))?.name ?? '' : ''
  dataMissing.value = parts.slice(0, 3).some(item => item.status === 'rejected')
  if (parts[0].status === 'fulfilled') {
    scene.value = parts[0].value
    if (parts[6].status === 'fulfilled') {
      readFrame.value = parts[6].value
    } else dataMissing.value = true
  }
  if (parts[1].status === 'fulfilled') elevation.value = parts[1].value
  if (parts[2].status === 'fulfilled') series.value = parts[2].value
  if (parts[3].status === 'fulfilled' && requestedPublicationId === publicationId.value) {
    fetchedPublication.value = parts[3].value
  }
  if (parts[4].status === 'fulfilled' && parts[4].value) {
    const floor = parts[4].value
    void Promise.allSettled(floor.files.map(file => sample(floor.resultId, {
      simulationTime: file.simulationTime, objectId: config.scene.objectId, gridVersion: floor.gridVersion,
    }))).then(values => {
      if (signal.aborted) return
      for (const value of values) {
        if (value.status !== 'fulfilled') continue
        const stableFrame = frames.value.find(time => Date.parse(time) === Date.parse(value.value.simulationTime))
        if (stableFrame) interior.value[stableFrame] = value.value
      }
    })
  }
  if (!scene.value || !readFrame.value) return
  const gridVersion = scene.value.gridVersion
  const cell = await floodSampleCell(api, signal, config, elevation.value, readFrame.value)
  if (signal.aborted) return
  const values = await Promise.allSettled(frames.value.map(time => sample(config.resultId, { simulationTime: time, objectId: config.scene.objectId, gridVersion, ...cell })))
  if (signal.aborted) return
  for (const [index, result] of values.entries()) {
    if (result.status === 'fulfilled') samples.value[frames.value[index]] = result.value
    else dataMissing.value = true
  }
}

const publicationLabels = {
  approval: { draft: ['待签发', 'Draft'], approved: ['已签发', 'Approved'],
    revoked: ['已撤回', 'Revoked'], expired: ['已超期', 'Expired'] },
  delivery: { pending: ['待分发', 'Pending dispatch'], awaitingEvidence: ['等待终端证明', 'Awaiting terminal evidence'],
    evidenced: ['沙箱终端已实显', 'Displayed on sandbox terminal'], failed: ['分发失败', 'Delivery failed'] },
} as const

watch([flood, sessionKey, () => project.setupState?.currentVersion], ([config, session], _, cleanup) => {
  resetEvidence()
  frameIndex.value = 0
  selected.value = ''
  latency.value = undefined
  hasLocalChange = false
  if (!config || !session) return
  if (typeof BroadcastChannel !== 'undefined') {
    channel = new BroadcastChannel(`is3-quad-sync-${project.currentProjectId}`)
    channel.addEventListener('message', receive)
    channelAvailable.value = true
    channel.postMessage({ kind: 'request' } satisfies Message)
  }
  cleanup(() => { channel?.removeEventListener('message', receive); channel?.close(); channel = undefined; channelAvailable.value = false })
}, { immediate: true, flush: 'sync' })
</script>

<template>
  <section class="suite-page wall-page" data-testid="page-P18">
    <template v-if="flood">
    <div class="wall-setup">
    <header>
      <p>{{ t('浏览器窗口可联动四个视区。实体四路 4K 显卡输出和车载拼接屏安装另行验收。',
        'Four panels synchronize across browser windows. Physical four-output 4K graphics and vehicle screen installation require separate acceptance.') }}</p></header>
    <p v-if="dataMissing" role="status" class="suite-muted">{{ t('部分成果、场景或观测暂不可读取。', 'Some results, scene data or observations are unavailable.') }}</p>
      <FloatingGlassWing :title="t('同步控制', 'Replay controls')" class="wall-controls">
        <div class="sync-bar">
      <ElButton type="primary" data-testid="p18-load-evidence" :loading="loading" @click="refreshEvidence">
        {{ t('读取联动资料', 'Load replay evidence') }}
      </ElButton>
      <ElButton class="is3-control" data-testid="p18-new-window" @click="openWindow"><ExternalLink :size="15" />{{ t('打开独立窗口', 'Open separate window') }}</ElButton>
      <ElButton class="is3-control" data-testid="p18-select-entrance" :aria-pressed="selected === flood.scene.objectId" @click="pickEntrance">
        {{ t('选择', 'Select') }} {{ entranceName || flood.scene.objectId }}</ElButton>
      <label>{{ t('推演时间', 'Replay time') }}
        <ElSlider data-testid="p18-time" :model-value="frameIndex" :min="0" :max="frames.length - 1" :step="1"
          :aria-label="t('推演时间', 'Replay time')" :show-tooltip="false" @input="moveTime" />
        <output>{{ formatTime(frame) }}</output>
      </label>
      <span class="sync-status" aria-live="polite" data-testid="p18-sync-state" :data-latency="latency">
        {{ channelAvailable ? t('联动已开启', 'Sync enabled') : t('当前浏览器无法联动', 'Sync unavailable in this browser') }}
        {{ latency == null ? '' : `· ${latency} ms` }}
      </span>
    </div>
      </FloatingGlassWing>
    </div>
    <div class="wall">
      <article class="is3-panel wall-card" data-testid="p18-quadrant" :data-frame="frame" :data-object="selected" :class="{ selected }">
        <header><h2>{{ t('淹没态势', 'Flood extent') }}</h2><b>{{ formatTime(frame) }} · {{ selected || '—' }}</b></header>
        <FloodGridPreview v-if="scene" :scene="scene" :read-frame="readFrame" :frame="frame" :coordinates="elevation?.localXY" :highlight="selected === flood.scene.objectId" />
      </article>
      <article class="is3-panel wall-card" data-testid="p18-quadrant" :data-frame="frame" :data-object="selected" :class="{ selected }">
        <header><h2>{{ t('入口高程剖面', 'Entrance elevations') }}</h2><b>{{ formatTime(frame) }} · {{ selected || '—' }}</b></header>
        <div class="section-view" aria-hidden="true"><div class="sill"></div><div class="water" :style="{ height: `${(depth ?? 0) * 200}px` }"></div></div>
        <dl><dt>{{ t('地面高程', 'Ground elevation') }}</dt><dd>{{ metre(elevation?.groundM) }}</dd>
          <dt>{{ t('门槛高程', 'Sill elevation') }}</dt><dd>{{ metre(elevation?.sillM) }}</dd>
          <dt>{{ t('外水位', 'Outside water level') }}</dt><dd data-testid="p18-level">{{ metre(level) }}</dd>
          <dt>{{ t('越槛高度', 'Depth above sill') }}</dt><dd data-testid="p18-above">{{ metre(above) }}</dd></dl>
      </article>
      <article class="is3-panel wall-card" data-testid="p18-quadrant" :data-frame="frame" :data-object="selected" :class="{ selected }">
        <header><h2>{{ t('水尺观测与室内进水', 'Gauge observations and indoor ingress') }}</h2><b>{{ formatTime(frame) }} · {{ selected || '—' }}</b></header>
        <dl><dt>{{ t('实测净水深', 'Observed depth') }}</dt><dd>{{ metre(measurement) }}</dd>
          <dt>{{ t('模拟净水深', 'Simulated depth') }}</dt><dd>{{ metre(depth) }}</dd>
          <dt>{{ t('室内模拟净水深', 'Simulated indoor depth') }}</dt><dd data-testid="p18-indoor-depth">{{ metre(interior[frame]?.displayValue) }}</dd></dl>
        <div class="trend">
          <div v-for="point in measuredTrend" :key="point.sampledAt">
            <b>{{ formatTime(point.sampledAt) }}</b><i v-if="point.value != null" :style="{ width: `${Math.min(point.value * 100, 100)}%` }"></i>{{ metre(point.value) }}</div>
        </div>
      </article>
      <article class="is3-panel wall-card" data-testid="p18-quadrant" :data-frame="frame" :data-object="selected" :class="{ selected }">
        <header><h2>{{ t('事件与签发回执', 'Event and publication receipt') }}</h2><b>{{ formatTime(frame) }} · {{ selected || '—' }}</b></header>
        <div aria-live="polite">
          <p v-if="!publication" class="suite-muted">{{ t('当前会话没有可读取的模拟回执。', 'No sandbox receipt is available to this session.') }}</p>
          <dl v-else data-testid="p18-receipt">
            <dt>{{ t('回执', 'Receipt') }}</dt><dd>{{ t(publicationLabels.delivery[publication.delivery][0], publicationLabels.delivery[publication.delivery][1]) }}</dd>
            <dt>{{ t('模拟记录', 'Sandbox record') }}</dt><dd>{{ publication.publicationId }} · {{ publication.version }}</dd>
            <dt>{{ t('审批', 'Approval') }}</dt><dd>{{ t(publicationLabels.approval[publication.approval][0], publicationLabels.approval[publication.approval][1]) }}</dd>
          </dl>
        </div>
      </article>
    </div>
    </template>
    <ElEmpty v-else :description="t('当前工程项目暂无此功能所需的资料。', 'This project has no inputs for this view.')" />
  </section>
</template>

<style scoped>
.wall-setup { display: grid; gap: 6px; }
.wall-page .wall-controls { position: relative; inset: auto; width: 100%; max-width: none; }
.sync-bar { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.sync-bar label { display: flex; align-items: center; gap: 6px; }.sync-bar output { color: var(--accent); font-variant-numeric: tabular-nums; }
.sync-status { color: var(--muted); margin-left: auto; }
.wall { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--gap); }
.wall-card { min-width: 0; padding: 12px; }.wall-card.selected { border-color: var(--accent); }
.wall-card header { display: flex; justify-content: space-between; gap: 8px; align-items: baseline; flex-wrap: wrap; }
.wall-card header b { color: var(--accent); font-size: 12px; }
.wall-card h2 { margin-top: 0; }
.wall-card dl { display: grid; grid-template-columns: 1fr auto; gap: 6px; font-size: 13px; }
.wall-card dt { color: var(--muted); }.wall-card dd { margin: 0; font-variant-numeric: tabular-nums; }
.section-view { position: relative; height: 95px; border-radius: 5px; background: #132635; overflow: hidden; border-bottom: 5px solid #7994a6; }
.section-view .sill { position: absolute; right: 0; bottom: 0; height: 40px; width: 48%; background: #8398a5; }
.section-view .water { position: absolute; bottom: 0; left: 0; width: 52%; background: #338ddb; }
.trend div { font-size: 12px; display: flex; align-items: center; gap: 7px; }.trend i { height: 8px; min-width: 3px; background: var(--accent); border-radius: 5px; }
@media (min-width: 761px) and (min-height: 560px) {
  .wall-page { height: 100%; grid-template-rows: auto minmax(0, 1fr); }
  .wall { min-height: 0; grid-template-rows: repeat(2, minmax(0, 1fr)); }
  .wall-card { min-height: 0; overflow: auto; overscroll-behavior: contain; scrollbar-width: thin; }
  .section-view { height: clamp(56px, 12vh, 102px); }
}
@media (max-width: 760px) { .wall { grid-template-columns: 1fr; } }
</style>
