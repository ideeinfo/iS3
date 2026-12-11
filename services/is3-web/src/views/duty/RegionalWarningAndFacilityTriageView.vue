<script setup lang="ts">
import EmergencyWorkbench from './EmergencyWorkbench.vue'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { computed, ref, shallowRef, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import type { RasterFrame } from '../../adapters/SceneEngineAdapter'
import { useWorkbench } from '../../workbench/context'
import ShatinEvidenceMap from './ShatinEvidenceMap.vue'
import { evidenceRaster, sourceFrames, useDutyWorkflow } from './dutyEvidence'
import { keyFor, usePageActions, type Model } from './workbenchActions'

const { api, t, project, auth } = useWorkbench()
const route = useRoute()
const { busy, fault, run, describe } = usePageActions()
const duty = useDutyWorkflow()
const triage = computed(() => duty.value?.triage)
const section = computed(() => triage.value?.section)
const secondary = computed(() => section.value?.childRequest)
const parentId = computed(() => typeof route.query.runId === 'string' && route.query.runId ? route.query.runId : triage.value?.runId)
const eventId = computed(() => typeof route.query.eventId === 'string' && route.query.eventId ? route.query.eventId : duty.value?.query?.eventId ?? secondary.value?.eventId)
const canOperate = computed(() => ['operator'].includes(auth.session?.role ?? ''))
const selected = ref(0)
const evidenceSource = shallowRef<Model<'Manifest'> | null>(null)
const frames = computed(() => evidenceSource.value && triage.value ? sourceFrames(evidenceSource.value, triage.value.timeZone) : [])
const depths = ref<Model<'Sample'>[]>([])
const measured = ref<Model<'Observation'>[]>([])
const raster = shallowRef<RasterFrame | null>(null)
const mapMissing = ref(false)
const childId = ref('')
const child = ref<Model<'RunState'> | null>(null)
const childResult = ref('')
const indoor = ref<Model<'Sample'>[]>([])

const evidence = computed(() => frames.value.map((frame, index) => {
  const sample = depths.value[index], spec = triage.value
  const value = sample?.quality === 'valid' && sample.sourceUnit === spec?.unit ? sample.sourceValue : null
  const water = value != null && section.value ? section.value.groundM + value : null
  const overflow = water === null || !section.value ? null : Math.max(0, Math.round((water - section.value.sillM) * 1000) / 1000)
  const reading = measured.value.find(item => Date.parse(item.sampledAt) === Date.parse(frame.time) && item.unit === spec?.unit)
  return { ...frame, depth: value, water, overflow, observed: reading?.value ?? null, high: value != null && spec != null && value > spec.threshold }
}))
const exceeded = computed(() => evidence.value.some(item => item.high))
let revision = 0
watch([parentId, eventId, triage, () => project.currentProjectId], () => {
  revision++
  evidenceSource.value = null
  depths.value = []; measured.value = []; raster.value = null; mapMissing.value = false
  child.value = null; indoor.value = []; selected.value = 0
  childId.value = secondary.value?.runId ?? ''
  childResult.value = section.value?.childResultId ?? ''
}, { immediate: true, flush: 'sync' })
watch(childId, () => {
  child.value = null
  indoor.value = []
  childResult.value = childId.value.trim() === secondary.value?.runId ? section.value?.childResultId ?? '' : ''
})

function formatted(value: number | null | undefined, unit = triage.value?.unit ?? '', decimals = section.value ? 3 : 2) {
  return value == null ? '—' : value.toFixed(decimals) + ' ' + unit
}

async function loadMap(index: number) {
  selected.value = index
  raster.value = null
  mapMissing.value = false
  const file = frames.value[index]?.file, spec = triage.value, current = revision
  if (!file || !spec || evidenceSource.value?.indexKind !== 'raster' || !duty.value?.mapAsset) return
  try {
    const image = await evidenceRaster(api, file, spec.threshold, project.setup?.flood?.scene)
    if (current === revision && index === selected.value) raster.value = image
  } catch { if (current === revision && index === selected.value) mapMissing.value = true }
}

function inspect() {
  const spec = triage.value, runId = parentId.value, current = revision
  if (!spec || !runId || !canOperate.value) return
  return run('inspect', async () => {
    const source = await api.json<Model<'RunState'>>('/runs/{runId}', { params: { runId } })
    if (!source.resultIds.includes(spec.resultId) || source.ingest !== 'ready') throw new Error('Result unavailable')
    const manifest = await api.json<Model<'Manifest'>>('/results/{resultId}/manifest', { params: { resultId: spec.resultId } })
    if (manifest.gridVersion !== spec.gridVersion || manifest.unit !== spec.unit) throw new Error('Result metadata mismatch')
    const times = sourceFrames(manifest, spec.timeZone)
    if (!times.length) throw new Error('No source frames')
    const [samples, observations] = await Promise.all([
      Promise.all(times.map(frame => api.json<Model<'Sample'>>('/results/{resultId}/values', {
        params: { resultId: spec.resultId }, query: { simulationTime: frame.time, objectId: spec.objectId, gridVersion: spec.gridVersion, ...spec.index },
      }))),
      spec.pointId ? api.json<Model<'Observation'>[]>('/observations', { query: { pointId: spec.pointId, from: times[0].time, to: times[times.length-1].time } }) : [],
    ])
    if (current !== revision) return
    depths.value = samples
    measured.value = observations
    evidenceSource.value = manifest
    await loadMap(Math.max(0, samples.findIndex(sample => sample.sourceValue != null && sample.sourceValue > spec.threshold)))
  })
}

function startSecondary() {
  return run('secondary', async () => {
    const id = childId.value.trim()
    const request = secondary.value
    if (!request || !id || !evidence.value.some(frame => (frame.overflow ?? 0) > 0) || !canOperate.value) return
    indoor.value = []
    child.value = await api.json<Model<'RunState'>>('/runs', { method: 'POST', idempotencyKey: keyFor('secondary', id),
      body: { ...request, eventId: eventId.value ?? request.eventId, parentRunId: parentId.value, runId: id, snapshotId: id === request.runId ? request.snapshotId : `SNAP-${id}` },
    })
  })
}

function refreshChild() {
  return run('refresh', async () => {
    const runId = childId.value.trim()
    if (!runId) return
    child.value = await api.json<Model<'RunState'>>('/runs/{runId}', { params: { runId } })
    if (child.value.ingest === 'ready') await sampleIndoor(child.value)
  })
}

async function sampleIndoor(state: Model<'RunState'>) {
  const resultId = state.resultIds.find(id => id === childResult.value) ?? state.resultIds[0]
  const spec = triage.value, gridVersion = section.value?.childGridVersion
  if (!resultId || !spec || !gridVersion) return
  const manifest = await api.json<Model<'Manifest'>>('/results/{resultId}/manifest', { params: { resultId } })
  indoor.value = await Promise.all(sourceFrames(manifest, spec.timeZone).map(frame => api.json<Model<'Sample'>>('/results/{resultId}/values', {
    params: { resultId }, query: { simulationTime: frame.time, objectId: spec.objectId, gridVersion },
  })))
}

function collectIndoor() {
  return run('collect', async () => {
    const resultId = childResult.value.trim()
    if (!child.value || child.value.compute !== 'succeeded' || !resultId || !canOperate.value) return
    const { runId } = child.value
    child.value = await api.json<Model<'RunState'>>('/runs/{runId}/collect', {
      method: 'POST', params: { runId }, body: { resultId }, idempotencyKey: keyFor('collect-interior', runId),
    })
    if (child.value.ingest === 'ready') await sampleIndoor(child.value)
  })
}

function status(state: Model<'RunState'>['compute']) {
  const label = {
    needsInput: ['待补资料', 'Awaiting inputs'], submitting: ['提交中', 'Submitting'], uncertain: ['待确认', 'Uncertain'],
    accepted: ['已受理', 'Accepted'], running: ['运行中', 'Running'], succeeded: ['计算已完成', 'Computed'],
    failed: ['计算失败', 'Failed'], cancelled: ['已取消', 'Cancelled'],
  } as const
  const [zh, en] = label[state]
  return t(zh, en)
}
</script>

<template>
  <section class="view map-page map-page-triage">
    <EmergencyWorkbench step="triage">
    <RoleActionGuard
      :required-roles="['operator']"
      action-label-zh="执行区域预警研判与发起室内进水精细推演"
      action-label-en="regional triage and secondary inflow runs"
    />
    <template v-if="triage">
    <header class="heading"><div><p class="muted">{{ t('预警研判 / 区域筛查', 'Duty / Regional screening') }}</p></div>
      <ElButton type="primary" class="control primary" :disabled="!!busy || !canOperate" data-testid="p19-inspect" @click="inspect">{{ section ? t('核对入口断面', 'Check entrance section') : t('读取研判数据', 'Read triage results') }}</ElButton></header>
    <p v-if="fault" class="fault" role="alert" data-testid="p19-error">{{ describe(fault) }}</p>
    <Teleport to="#is3-page-actions">
      <ElButton v-for="(frame, index) in frames" :key="frame.time" :type="selected === index ? 'primary' : 'default'"
        :aria-pressed="selected === index" :disabled="!!busy || !evidenceSource" @click="run('map', () => loadMap(index))">
        {{ frame.label }}
      </ElButton>
    </Teleport>
    <div v-if="section" class="grid three viewport-layout evidence-layout">
      <FloatingGlassWing :title="t('待研判设施', 'Facilities for triage')">
        <section class="panel"><div class="panel-title"><h2>{{ t('待研判设施', 'Facilities for triage') }}</h2><span class="badge">{{ parentId }}</span></div>
        <div class="list-entry"><strong>{{ t(triage.labelZh, triage.labelEn) }}</strong><code>{{ triage.objectId }} / {{ triage.pointId ?? '—' }} · {{ eventId }}</code>
          <span v-if="exceeded" class="badge warning">{{ t('高风险 · 待研判', 'High risk · review required') }}</span>
          <span v-else class="muted">{{ t('等待水位核对', 'Waiting for water-level check') }}</span></div>
        <p class="hint">{{ t('地面与门槛高程是受控算例值。实测与计算值分别显示。', 'Ground and sill elevations come from the controlled case. Observed and computed levels are shown separately.') }}</p></section>
      </FloatingGlassWing>
      <section class="panel evidence-map-panel"><div class="panel-title"><h2>{{ t('建筑轮廓与水深', 'Footprints and water depth') }}</h2><span class="badge">{{ triage.gridVersion }}</span></div>
        <ShatinEvidenceMap v-if="duty?.mapAsset" :asset="duty.mapAsset" interactive :raster="raster" />
        <p v-if="mapMissing" class="hint">{{ t('栅格图层暂不可读，断面取值仍来自平台采样。', 'The raster is unavailable; section values still come from platform sampling.') }}</p></section>
      <FloatingGlassWing side="right" :title="t('入口高程断面', 'Entrance elevation section')">
        <section class="panel"><div class="panel-title"><h2>{{ t('入口高程断面', 'Entrance elevation section') }}</h2></div>
        <dl class="values"><dt>{{ t('地面', 'Ground') }}</dt><dd>{{ formatted(section.groundM, 'm') }}</dd><dt>{{ t('门槛', 'Sill') }}</dt><dd>{{ formatted(section.sillM, 'm') }}</dd></dl>
        <div class="list section-frames"><div v-for="frame in evidence" :key="frame.time" class="list-entry" :data-testid="`p19-frame-${frame.label.replace(':', '')}`">
          <strong>{{ frame.label }} · {{ frame.overflow === null ? t('未核对', 'Unchecked') : frame.overflow > 0 ? t('已越槛', 'Sill exceeded') : t('未越槛', 'Below sill') }}</strong>
          <dl class="values"><dt>{{ t('模拟净水深', 'Simulated net depth') }}</dt><dd>{{ formatted(frame.depth) }}</dd><dt>{{ t('入口外水位', 'Outside water level') }}</dt><dd>{{ formatted(frame.water) }}</dd>
            <dt>{{ t('越槛高度', 'Sill exceedance') }}</dt><dd>{{ formatted(frame.overflow) }}</dd><dt>{{ t('同位实测', 'Observed depth') }}</dt><dd>{{ frame.observed === null ? '—' : formatted(frame.observed) }}</dd></dl>
        </div></div></section>
      </FloatingGlassWing>
    </div>
    <div v-else class="grid three" data-testid="p19-series">
      <section class="panel"><h2>{{ t('待研判设施','Facility for triage') }}</h2><strong>{{ t(triage.labelZh, triage.labelEn) }}</strong>
        <p>{{ triage.objectId }} <span v-if="triage.pointId">· {{ triage.pointId }}</span></p></section>
      <section class="panel"><h2>{{ t('指标与分级','Readings and thresholds') }}</h2><p>{{ t('关注阈值','Review threshold') }} · {{ formatted(triage.threshold) }}</p>
        <div v-for="frame in evidence" :key="frame.time" class="list-entry" :data-testid="`p19-frame-${frame.label.replace(':','')}`">
          <time :datetime="frame.time">{{ frame.label }}</time> <strong>{{ formatted(frame.depth) }}</strong>
          <ElTag :type="frame.depth == null ? 'info' : frame.high ? 'danger' : 'success'">{{ frame.depth == null ? t('无数据','No data') : frame.high ? t('超限','Exceeded') : t('正常','Normal') }}</ElTag>
        </div></section>
      <section class="panel"><h2>{{ t('成果来源','Result source') }}</h2><p>{{ parentId }} · {{ triage.resultId }}</p>
        <p>{{ triage.gridVersion }} · {{ triage.timeZone }}</p>
        <RouterLink v-if="duty?.query" to="/duty/plans">{{ t('核对候选预案','Review candidate plans') }} →</RouterLink></section>
    </div>
    <section v-if="secondary" class="panel indoor-workflow"><div class="panel-title"><h2>{{ t('室内进水精细推演', 'Indoor inflow simulation') }}</h2><span class="badge mono">{{ secondary.inputs.map(item => item.assetId).join(' / ') }}</span></div>
      <div class="actions"><label class="field run-id">{{ t('子运行编号', 'Child run ID') }}<ElInput v-model="childId" data-testid="p19-child-id" /></label>
        <ElButton type="primary" class="control primary" :disabled="!!busy || !childId.trim() || !evidence.some(frame => (frame.overflow ?? 0) > 0) || !canOperate" data-testid="p19-secondary" @click="startSecondary">{{ t('发起室内进水精细推演', 'Start indoor inflow simulation') }}</ElButton>
        <ElButton class="control" :disabled="!!busy || !childId.trim()" data-testid="p19-refresh-child" @click="refreshChild">{{ t('核对计算状态', 'Check run status') }}</ElButton>
        <RouterLink class="control" to="/duty/plans">{{ t('核对候选预案', 'Review candidate plans') }} →</RouterLink>
        <RouterLink v-if="child" class="control" to="/ops/audit-and-shells" data-testid="p19-trace">{{ t('查看请求记录', 'View request trace') }} →</RouterLink></div>
      <p v-if="child" class="hint" role="status" data-testid="p19-child-state" :data-compute="child.compute">{{ child.runId }} · {{ status(child.compute) }}<span v-if="child.missing.length"> · {{ child.missing.join(' / ') }}</span></p>
      <div v-if="child?.compute === 'succeeded' && child.ingest !== 'ready'" class="actions">
        <label class="field run-id">{{ t('专业成果编号', 'Professional result ID') }}<ElInput v-model="childResult" data-testid="p19-child-result-id" /></label>
        <ElButton class="control" :disabled="!!busy || !childResult.trim()" data-testid="p19-collect-child" @click="collectIndoor">{{ t('接收并核验室内成果', 'Collect and verify indoor results') }}</ElButton>
      </div>
      <dl v-if="indoor.length" class="values section-frames" data-testid="p19-indoor">
        <template v-for="(sample, index) in indoor" :key="sample.simulationTime">
          <dt>{{ new Intl.DateTimeFormat('en-GB',{timeZone:triage.timeZone,hour:'2-digit',minute:'2-digit'}).format(new Date(sample.simulationTime)) }} · {{ t('室内水深', 'Indoor depth') }}</dt><dd>{{ sample.sourceUnit === 'm' && sample.sourceValue !== null ? formatted(sample.sourceValue,'m') : '—' }}</dd>
        </template>
      </dl></section>
    </template>
    <ElEmpty v-else :description="t('当前工程项目暂无此功能所需的资料。', 'This project has no inputs for this view.')" />
    </EmergencyWorkbench>
  </section>
</template>

<style scoped>.frames { margin:0 0 9px; }.section-frames { margin-top:10px; }.run-id { min-width:130px; }.actions { align-items:end; }
.map-page { height: 100%; display: flex; flex-direction: column; min-height: 0; }
.evidence-layout { position: relative; min-height: 390px; }
.evidence-map-panel { height: 100%; min-height: 0; display: flex; flex-direction: column; }
.evidence-map-panel > .panel-title { padding-inline: min(31%, 285px); }
@media (max-width: 720px) {
  .map-page, .evidence-layout, .evidence-map-panel { height: auto; }
  .evidence-map-panel > .panel-title { padding-inline: 0; }
  .evidence-layout > :deep(.floating-glass-wing) { position: relative; width: auto; inset: auto; }
}

.map-page-triage .evidence-layout { flex: 0 0 auto; height: calc(100% - 58px); }
.indoor-workflow { flex: 0 0 auto; }
@media (max-width: 720px) { .map-page-triage .evidence-layout { height: auto; } }
</style>
