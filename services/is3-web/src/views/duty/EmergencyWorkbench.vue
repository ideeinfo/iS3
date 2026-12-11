<script setup lang="ts">
import { computed, defineAsyncComponent, ref, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { ElAlert, ElButton, ElCard, ElEmpty, ElForm, ElFormItem, ElInput, ElOption, ElSelect, ElTag } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import type { GeoPlot, GeoVertex, SceneViewpoint, SpatialLayerSpec } from '../scenes/SpatialLayerViewport.vue'
import { activeSpatialScene, type SpatialSceneRef } from '../scenes/spatialSceneSelection'
import EmergencyIssuance from './EmergencyIssuance.vue'

type Event = components['schemas']['EmergencyEvent']
type Plot = components['schemas']['EmergencyPlot']
type Analysis = components['schemas']['EmergencyAnalysisSource']
type Alert = components['schemas']['MonitoringAlert']
type Mode = Event['mode']

const props = defineProps<{ step: 'triage' | 'plans' | 'issuance' }>()
const { api, auth, locale, monitoring, project, sessionKey, t } = useWorkbench()
const route = useRoute()
const router = useRouter()
const Globe = defineAsyncComponent(() => import('../scenes/SpatialLayerViewport.vue'))

const hasLegacy = computed(() => !!project.setup?.workflows?.duty)
const legacy = computed(() => hasLegacy.value && route.query.mode !== 'operational' && route.query.mode !== 'sandbox')
const mode = computed<Mode>(() => route.query.mode === 'sandbox' || legacy.value ? 'sandbox' : 'operational')
const canWrite = computed(() => auth.session?.role === 'operator')
const currentId = ref('')
const events = ref<Event[]>([])
const analyses = ref<Analysis[]>([])
const alertHistory = ref<Alert[]>([])
const plots = ref<Plot[]>([])
const layers = ref<SpatialLayerSpec[]>([])
const viewpoint = ref<SceneViewpoint>()
const source = ref('')
const summary = ref('')
const kind = ref<'risk' | 'route'>()
const vertices = ref<GeoVertex[]>([])
const plotName = ref('')
const loading = ref(false)
const error = ref('')
const status = ref('')
const selected = computed(() => events.value.find(event => String(event.eventId) === String(currentId.value)))
const visibleAlerts = computed(() => {
  const all = new Map(monitoring.alerts.value.map(alert => [String(alert.alertId), alert]))
  for (const entry of alertHistory.value) if (!all.has(String(entry.alertId))) all.set(String(entry.alertId), entry)
  return [...all.values()]
})
const plotted = computed<GeoPlot[]>(() => plots.value.flatMap(item => {
  if (item.kind !== 'route' && item.kind !== 'risk') return []
  const coord = item.geometry?.coordinates
  const list = item.kind === 'risk' && Array.isArray(coord) ? coord[0] : coord
  if (!Array.isArray(list)) return []
  const filtered = list.filter((p): p is GeoVertex => Array.isArray(p) && p.length === 2
    && p.every(value => typeof value === 'number' && Number.isFinite(value)))
  return filtered.length ? [{ kind: item.kind, vertices: item.kind === 'risk' ? filtered.slice(0, -1) : filtered }] : []
}))
const mapItems = computed(() => kind.value ? [...plotted.value, { kind: kind.value, vertices: vertices.value, draft: true }] : plotted.value)
const time = (instant: string) => new Intl.DateTimeFormat(locale.value, { dateStyle: 'short', timeStyle: 'short' }).format(new Date(instant))
const view = computed<SceneViewpoint | undefined>(() => {
  if (viewpoint.value) return viewpoint.value
  const spatial = project.activeProject?.spatial
  if (!spatial) return
  return { id: 'project-origin', name: project.projectName, longitude: spatial.originLon, latitude: spatial.originLat,
    heightM: (spatial.originAlt ?? 0) + Math.max(200, (spatial.defaultRadiusM ?? 650) * 2), headingDeg: 0, pitchDeg: -87 }
})

function chooseMode(value: Mode | 'legacy') {
  const query = value === 'legacy' ? {} : { mode: value }
  void router.replace({ path: route.path, query })
}
function explain(failure: unknown) {
  return failure instanceof PlatformError ? failure.message : t('应急数据操作失败。', 'Emergency operation failed.')
}
function goto(step: 'P20' | 'P21', eventId: string) {
  return { name: step, query: { mode: mode.value, eventId } }
}
async function listEvents(signal?: AbortSignal) {
  const desiredMode = mode.value
  const rows = await api.json<Event[]>('/emergency/events', { query: { mode: desiredMode }, signal })
  if (signal?.aborted || desiredMode !== mode.value) return
  events.value = rows
  const query = route.query.eventId
  if (typeof query === 'string' && rows.some(row => String(row.eventId) === String(query))) currentId.value = query
  else if (!rows.some(row => String(row.eventId) === String(currentId.value))) currentId.value = String(rows[0]?.eventId ?? '')
}
async function loadMap(signal: AbortSignal) {
  try {
    const list = await api.json<components['schemas']['SceneVersionEntry'][]>('/scenes', { signal })
    const plan = project.setupDocument as Record<string, unknown> | undefined
    const active = activeSpatialScene(list, plan?.spatialScene as SpatialSceneRef | undefined)
    if (!active) return
    const scene = await api.json<components['schemas']['Scene']>('/scenes/{sceneId}/versions/{version}', {
      params: { sceneId: active.sceneId, version: active.version }, signal,
    })
    if (!signal.aborted) {
      layers.value = (scene.spatialLayers ?? []).filter(layer => layer.visible)
      viewpoint.value = scene.viewpoints?.[0]
    }
  } catch (failure) {
    if (!signal.aborted && !(failure instanceof PlatformError && failure.status === 403)) error.value = explain(failure)
  }
}
watch([sessionKey, mode, legacy], (_, __, cleanup) => {
  const request = new AbortController()
  cleanup(() => request.abort())
  events.value = []; analyses.value = []; alertHistory.value = []; layers.value = []; viewpoint.value = undefined
  error.value = ''; status.value = ''; currentId.value = ''; summary.value = ''
  if (legacy.value || !sessionKey.value) return
  const requestMode = mode.value
  void listEvents(request.signal).catch(failure => { if (!request.signal.aborted) error.value = explain(failure) })
  if (props.step === 'triage') {
    const { alertId, runId } = route.query
    source.value = typeof alertId === 'string' ? 'alert:' + alertId : typeof runId === 'string' ? 'run:' + runId : ''
    void api.json<Analysis[]>('/emergency/analysis-sources', { query: { mode: requestMode }, signal: request.signal })
      .then(rows => { if (!request.signal.aborted) analyses.value = rows }).catch(failure => {
        if (!request.signal.aborted) error.value = explain(failure)
      })
    void api.json<Alert[]>('/monitoring/alerts', { query: { activeOnly: false }, signal: request.signal })
      .then(rows => { if (!request.signal.aborted) alertHistory.value = rows }).catch(() => {})
  }
  if (props.step === 'plans') void loadMap(request.signal)
}, { immediate: true })
watch(() => route.query.eventId, (id) => {
  if (typeof id === 'string' && events.value.some(item => String(item.eventId) === String(id))) currentId.value = id
})
watch([currentId, mode, legacy], ([id, eventMode, isLegacy], _, cleanup) => {
  plots.value = []; kind.value = undefined; vertices.value = []; status.value = ''
  if (!id || isLegacy || props.step !== 'plans') return
  const request = new AbortController()
  cleanup(() => request.abort())
  void api.json<Plot[]>('/emergency/events/{eventId}/plots', { params: { eventId: id },
    query: { mode: eventMode }, signal: request.signal }).then(data => {
    if (!request.signal.aborted) plots.value = data
  }).catch(failure => { if (!request.signal.aborted) error.value = explain(failure) })
}, { immediate: true })

async function create() {
  if (!canWrite.value || !source.value) return
  const [type, ...rest] = source.value.split(':')
  const id = rest.join(':')
  loading.value = true; error.value = ''; status.value = ''
  try {
    const item = await api.json<Event>('/emergency/events', {
      method: 'POST', body: { mode: mode.value, alertId: type === 'alert' ? id : undefined,
        runId: type === 'run' ? id : undefined, summary: summary.value.trim() || undefined },
    })
    await listEvents()
    currentId.value = String(item.eventId)
    status.value = t('事件已创建，来源已关联。', 'Event created with its source attached.')
  } catch (failure) { error.value = explain(failure) } finally { loading.value = false }
}
function startPlot(value: 'risk' | 'route') {
  if (!canWrite.value || !selected.value) return
  kind.value = value; vertices.value = []; status.value = ''
  plotName.value = value === 'risk' ? t('风险影响区', 'Risk area') : t('疏散路线', 'Evacuation route')
}
function appendVertex(lon: number, lat: number) {
  if (!kind.value || !canWrite.value || vertices.value.length >= 300) return
  if (vertices.value.some(([x, y]) => x === lon && y === lat)) return
  vertices.value = [...vertices.value, [lon, lat]]
}
async function savePlot() {
  const eventId = selected.value?.eventId
  if (!eventId || !kind.value) return
  const savedMode = mode.value
  const minimum = kind.value === 'risk' ? 3 : 2
  if (vertices.value.length < minimum) {
    error.value = t('风险区至少需要三个节点，路线至少需要两个节点。', 'Areas need three vertices and routes need two.')
    return
  }
  loading.value = true; error.value = ''
  try {
    const item = await api.json<Plot>('/emergency/events/{eventId}/plots', { params: { eventId },
      method: 'POST', body: { mode: savedMode, kind: kind.value, label: plotName.value.trim(), vertices: vertices.value } })
    if (String(eventId) === String(currentId.value) && savedMode === mode.value) {
      plots.value = [...plots.value, item]; vertices.value = []; kind.value = undefined
      status.value = t('标绘已保存。', 'Plot saved.')
    }
  } catch (failure) { error.value = explain(failure) } finally { loading.value = false }
}
</script>

<template>
  <Teleport to="#is3-page-actions">
    <div class="emergency-mode" :aria-label="t('运行模式', 'Operating mode')" role="group">
      <ElButton :type="mode === 'operational' ? 'primary' : 'default'" :aria-pressed="mode === 'operational'"
        data-testid="r3-operational" @click="chooseMode('operational')">{{ t('正式运行', 'Operational') }}</ElButton>
      <ElButton :type="mode === 'sandbox' ? 'primary' : 'default'" :aria-pressed="mode === 'sandbox'"
        data-testid="r3-sandbox" @click="chooseMode('sandbox')">{{ t('演练沙箱', 'Exercise sandbox') }}</ElButton>
      <ElButton v-if="hasLegacy && !legacy" text @click="chooseMode('legacy')">{{ t('打开官方演练', 'Open official exercise') }}</ElButton>
    </div>
  </Teleport>
  <slot v-if="legacy" />
  <section v-else class="emergency-workflow" :data-mode="mode" :data-step="step" data-testid="r3-emergency">
    <ElAlert v-if="mode === 'sandbox'" type="warning" :closable="false" show-icon
      :title="t('演练 · 事件、标绘与回执保存在演练沙箱。', 'EXERCISE · Events, plots and receipts stay in the sandbox.')" />
    <ElAlert v-if="error" type="error" :title="error" :closable="false" />
    <p v-if="status" role="status" data-testid="r3-emergency-status">{{ status }}</p>
    <div v-if="step === 'triage'" class="emergency-grid">
      <ElCard shadow="never">
        <template #header><h2>{{ t('研判事件', 'Triage events') }}</h2></template>
        <ElEmpty v-if="!events.length" :description="t('尚无研判事件。', 'No triage events yet.')" />
        <article v-for="item in events" :key="item.eventId" class="event-row" :data-event="item.eventId">
          <ElTag size="small" effect="plain">{{ time(item.sourceTime) }}</ElTag>
          <strong>{{ item.summary }}</strong>
          <p><code>{{ item.eventId }}</code> · <code>{{ item.objectId }}</code> · {{ t('来源', 'Source') }} {{ item.alertId ?? item.runId }}</p>
          <RouterLink class="el-button el-button--small" :to="goto('P20', item.eventId)" data-testid="r3-open-plot">{{ t('打开地图标绘', 'Open map plotting') }}</RouterLink>
          <RouterLink class="el-button el-button--small" :to="goto('P21', item.eventId)">{{ t('查看签发状态', 'View issuance status') }}</RouterLink>
        </article>
      </ElCard>
      <ElCard v-if="canWrite" shadow="never">
        <template #header><h2>{{ t('创建事件', 'Create event') }}</h2></template>
        <ElForm label-position="top" @submit.prevent="create">
          <ElFormItem :label="t('来源', 'Source')" required>
            <ElSelect v-model="source" filterable data-testid="r3-event-source">
              <ElOption v-for="item in visibleAlerts" :key="item.alertId" :label="t('告警', 'Alert') + ' · ' + item.pointId + ' · ' + item.ruleName"
                :value="'alert:' + item.alertId" />
              <ElOption v-for="item in analyses" :key="item.runId" :label="t('分析成果', 'Analysis result') + ' · ' + item.summary + ' · ' + item.runId"
                :value="'run:' + item.runId" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('摘要', 'Summary')"><ElInput v-model="summary" maxlength="1000" /></ElFormItem>
          <ElButton native-type="submit" type="primary" :disabled="!source" :loading="loading" data-testid="r3-create-event">{{ t('创建研判事件', 'Create triage event') }}</ElButton>
        </ElForm>
      </ElCard>
    </div>
    <template v-else>
      <ElSelect v-if="events.length" v-model="currentId" filterable :aria-label="t('研判事件', 'Triage event')" data-testid="r3-event-picker">
        <ElOption v-for="item in events" :key="item.eventId" :value="item.eventId" :label="item.summary + ' · ' + item.eventId" />
      </ElSelect>
      <ElEmpty v-if="!selected" :description="t('请选择或创建研判事件。', 'Select or create a triage event.')">
        <RouterLink :to="{ name: 'P19', query: { mode } }">{{ t('前往研判', 'Open triage') }}</RouterLink>
      </ElEmpty>
      <EmergencyIssuance v-else-if="step === 'issuance'" :event="selected" />
      <div v-else class="emergency-grid">
        <ElCard shadow="never">
          <template #header><h2>{{ t('风险区与疏散路线', 'Risk areas and evacuation routes') }}</h2></template>
          <div v-if="canWrite" class="plot-tools">
            <ElButton :aria-pressed="kind === 'risk'" data-testid="r3-plot-risk" @click="startPlot('risk')">{{ t('绘制风险区', 'Draw risk area') }}</ElButton>
            <ElButton :aria-pressed="kind === 'route'" data-testid="r3-plot-route" @click="startPlot('route')">{{ t('绘制疏散路线', 'Draw evacuation route') }}</ElButton>
            <template v-if="kind">
              <ElButton :disabled="!vertices.length" @click="vertices = vertices.slice(0, -1)">{{ t('撤销上一点', 'Undo point') }}</ElButton>
              <ElButton type="primary" :disabled="!plotName.trim()" :loading="loading" data-testid="r3-plot-save" @click="savePlot">{{ t('保存标绘', 'Save plot') }}</ElButton>
            </template>
          </div>
          <div class="incident-map">
            <Globe :layers="layers" :initial-viewpoint="view" :plots="mapItems" :plotting="!!kind" @map-point="appendVertex" />
          </div>
        </ElCard>
        <ElCard shadow="never">
          <template #header><h2>{{ t('事件标绘', 'Event plots') }}</h2></template>
          <p>{{ selected.summary }}</p>
          <template v-if="kind">
            <ElForm label-position="top"><ElFormItem :label="t('标绘名称', 'Plot name')"><ElInput v-model="plotName" maxlength="120" /></ElFormItem></ElForm>
            <p role="status" data-testid="r3-plot-vertices">{{ t('节点', 'Vertices') }} · {{ vertices.length }}</p>
          </template>
          <ul v-if="plots.length" class="plot-list" data-testid="r3-plot-list">
            <li v-for="item in plots" :key="item.plotId">{{ item.label }} · <small>{{ time(item.createdAt) }}</small></li>
          </ul>
          <RouterLink class="el-button el-button--small" :to="goto('P21', selected.eventId)" data-testid="r3-open-issuance">
            {{ t('前往通知签发', 'Continue to issuance') }}
          </RouterLink>
        </ElCard>
      </div>
    </template>
  </section>
</template>

<style scoped>
.emergency-mode,.plot-tools { display:flex; flex-wrap:wrap; gap:.45rem; }
.plot-tools { margin-bottom:.65rem; }
.emergency-mode :deep(.el-button + .el-button),.plot-tools :deep(.el-button + .el-button) { margin-left:0; }
.emergency-workflow { display:grid; gap:.75rem; min-width:0; }
.emergency-grid { display:grid; grid-template-columns:minmax(0,1.8fr) minmax(215px,1fr); gap:.75rem; align-items:start; }
.emergency-grid h2 { font-size:1rem; margin:0; }
.event-row { padding:.75rem 0; border-bottom:1px solid var(--el-border-color); overflow-wrap:anywhere; }
.event-row strong { margin-inline-start:.5rem; }
.incident-map { height:clamp(340px,58vh,680px); min-width:0; }
.plot-list { padding-inline-start:1rem; }
@media(max-width:900px) { .emergency-grid { grid-template-columns:1fr; } }
</style>
