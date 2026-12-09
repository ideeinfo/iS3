<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { spatialService, type SpatialRegionBinding } from '../../stores/projectSetup'
import type { ListedObject } from '../projects/projectCatalog'
import { versionKey } from '../space/modelDirectory'
import { useAnalysisWorkflow, type State } from './analysisWorkflow'

type Result = components['schemas']['SpatialObjectResult']
const route = useRoute()
const { api, auth, project, t, busy, error, perform, start, finish, getRun } = useAnalysisWorkflow()
const regionId = ref('')
const objectId = ref('')
const objects = ref<ListedObject[]>([])
const catalogIssue = ref('')
const resultIssue = ref('')
const result = ref<Result>()
const loading = ref(false)
const resultLoading = ref(false)
const resultRefresh = ref(0)
const latestRun = ref<State>()
const launched = ref<SpatialRegionBinding>()
const pinnedRun = computed(() => typeof route.query.runId === 'string' ? route.query.runId : '')
const canRun = computed(() => auth.session?.role === 'operator')
const regions = computed(() => (project.setup?.spatialRegions ?? [])
  .filter(row => objects.value.some(item => item.objectId === row.objectId)))
const region = computed(() => regions.value.find(item => item.objectId === regionId.value))
const chosenObjectIds = computed(() => {
  const selected = launched.value ?? region.value
  return selected ? new Set([selected.objectId, ...selected.objects.map(item => item.objectId)]) : new Set<string>()
})
const displayedObjects = computed(() => objects.value.filter(item => ['area','facility','component','entrance'].includes(item.kind)
  && (!regionId.value || chosenObjectIds.value.has(item.objectId) || item.objectId === route.query.objectId)))
const version = computed(() => project.setupState?.currentVersion ?? '')
const reportRunId = computed(() => pinnedRun.value || (latestRun.value?.compute === 'succeeded' && chosenObjectIds.value.has(objectId.value)
  ? latestRun.value.runId : ''))
const number = new Intl.NumberFormat('en', { minimumFractionDigits: 2, maximumFractionDigits: 2, useGrouping: false })

watch([() => api.sessionContext(), () => route.query.objectId, () => route.query.regionId], async ([session, obj, area], _, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  objects.value = []
  resultIssue.value = ''
  catalogIssue.value = ''
  loading.value = !!session
  regionId.value = typeof area === 'string' ? area : ''
  objectId.value = typeof obj === 'string' ? obj : regionId.value
  latestRun.value = undefined
  launched.value = undefined
  if (!session) return
  try {
    const values = await api.json<ListedObject[]>('/objects', { signal: controller.signal })
    if (!controller.signal.aborted) objects.value = values
  } catch (failure) {
    if (!controller.signal.aborted) catalogIssue.value = failure instanceof PlatformError ? failure.message
      : t('对象目录读取失败。', 'Could not load the engineering object catalog.')
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, {immediate: true})

watch([objectId, reportRunId, resultRefresh, () => api.sessionContext()], async ([id, runId, , session], _, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  result.value = undefined
  resultIssue.value = ''
  resultLoading.value = !!session && !!id
  if (!resultLoading.value) return
  try {
    const found = await api.json<Result>('/spatial-results', {
      query: { objectId: id, ...(runId ? {runId} : {}) }, signal: controller.signal,
    })
    if (!controller.signal.aborted) result.value = found
  } catch (failure) {
    if (!controller.signal.aborted && !(failure instanceof PlatformError && failure.status === 404))
      resultIssue.value = failure instanceof PlatformError ? failure.message : t('对象成果读取失败。', 'Could not read results for this object.')
  } finally {
    if (!controller.signal.aborted) resultLoading.value = false
  }
}, {immediate: true})

function changeRegion(id: string) {
  latestRun.value = undefined
  launched.value = undefined
  objectId.value = id
}
function asset(ref: components['schemas']['AssetRef']) { return ref.assetId + ' · v' + ref.version }
function amount(value: number | null | undefined, unit: string) {
  return typeof value === 'number' && Number.isFinite(value) ? number.format(value) + ' ' + unit : '—'
}
async function calculate() {
  const active = region.value
  const revision = version.value
  if (!active || !revision || !canRun.value || busy.value) return
  const session = api.sessionContext()
  const refs = [active.model, active.boundary, active.footprints, active.terrain, ...(active.depth ? [active.depth.asset] : [])]
  const inputs = [...new Map(refs.map(row => [versionKey(row), row])).values()]
  const suffix = crypto.randomUUID()
  const runId = 'SPATIAL-' + suffix
  const eventId = 'EVENT-' + suffix
  const now = new Date().toISOString()
  const summary = t('区域空间计算', 'Regional spatial analysis') + ' · ' + active.objectId
  latestRun.value = undefined
  launched.value = active
  objectId.value = active.objectId
  await perform(async () => {
    const initial = await start({ key: runId, result: '', event: { eventId, objectId: active.objectId, source: 'manual', sourceTime: now, summary },
      body: { runId, eventId, objectId: active.objectId, ...spatialService,
        scenarioStart: active.depth?.sampledAt ?? now, snapshotId: revision, inputs } })
    await follow(initial, session)
  })
}
async function follow(initial: State, session = api.sessionContext()) {
  const final = await finish(initial, state => { if (session === api.sessionContext()) latestRun.value = state })
  if (session !== api.sessionContext()) return
  latestRun.value = final
  resultRefresh.value++
}
function refreshRun() {
  const current = latestRun.value
  if (current) void perform(async () => follow(await getRun(current.runId)))
}
const inProgress = computed(() => !!latestRun.value && !['succeeded', 'failed', 'needsInput', 'cancelled'].includes(latestRun.value.compute))
</script>

<template>
  <div class="spatial-run-layout" data-testid="spatial-run-panel">
    <section class="is3-panel spatial-run-card">
      <h2>{{ t('计算输入', 'Run inputs') }}</h2>
      <ElForm label-position="top" @submit.prevent>
        <ElFormItem :label="t('目标区域', 'Target region')">
          <ElSelect v-model="regionId" filterable :loading="loading" :disabled="busy" data-testid="spatial-run-region"
            :placeholder="t('请选择区域', 'Select a region')" @change="changeRegion">
            <ElOption v-for="row in regions" :key="row.objectId" :value="row.objectId"
              :label="(objects.find(item => item.objectId === row.objectId)?.name ?? row.objectId) + ' (' + row.objectId + ')'" />
          </ElSelect>
        </ElFormItem>
      </ElForm>
      <ElAlert v-if="catalogIssue" type="error" :title="catalogIssue" :closable="false" />
      <p v-else-if="!loading && !project.setupLoading && !regions.length" class="case-caption">
        {{ t('请先在模型配准中发布区域关联。', 'Publish a region link in Models & Registration first.') }}
        <RouterLink :to="{ name: 'P02' }">{{ t('打开模型配准', 'Open Models & Registration') }}</RouterLink>
      </p>
      <dl v-if="region" class="spatial-values">
        <div><dt>{{ t('区域模型', 'Regional model') }}</dt><dd>{{ asset(region.model) }}</dd></div>
        <div><dt>{{ t('范围边界', 'Region boundary') }}</dt><dd>{{ asset(region.boundary) }}</dd></div>
        <div><dt>{{ t('地形', 'Terrain') }}</dt><dd>{{ asset(region.terrain) }} · {{ region.verticalDatum }}</dd></div>
        <div><dt>{{ t('建筑轮廓', 'Building footprints') }}</dt><dd>{{ asset(region.footprints) }} · {{ region.objects.length }} {{ t('个对象', 'objects') }}</dd></div>
        <div v-if="region.depth"><dt>{{ t('水深', 'Water depth') }}</dt><dd>{{ asset(region.depth.asset) }} · {{ new Date(region.depth.sampledAt).toLocaleString() }}</dd></div>
        <div><dt>{{ t('工程修订', 'Project revision') }}</dt><dd><code>{{ version }}</code></dd></div>
      </dl>
      <p v-if="!canRun" class="case-caption">{{ t('业务运行员可提交空间计算。', 'Operators can submit spatial calculations.') }}</p>
      <div class="case-row">
        <ElButton type="primary" data-testid="spatial-run-submit" :loading="busy" :disabled="!canRun || !region || !version || busy || inProgress"
          @click="calculate">{{ t('提交计算', 'Submit calculation') }}</ElButton>
        <ElButton v-if="inProgress && !busy" @click="refreshRun">{{ t('刷新进度', 'Refresh status') }}</ElButton>
      </div>
      <ElAlert v-if="error" type="error" :title="error" :closable="false" />
      <p v-if="latestRun" role="status" class="spatial-run-status" data-testid="spatial-run-state" :data-state="latestRun.compute">
        <span v-if="latestRun.compute === 'succeeded'">{{ t('计算完成，成果已入库。', 'Calculation completed and results saved.') }}</span>
        <span v-else-if="latestRun.compute === 'failed'">{{ t('计算失败，请核对绑定的资产和坐标。', 'Calculation failed. Check the linked assets and coordinates.') }}</span>
        <span v-else-if="latestRun.compute === 'needsInput'">{{ t('缺少计算输入', 'Missing inputs') }} · {{ latestRun.missing.join(' · ') }}</span>
        <span v-else>{{ t('等待计算结果…', 'Waiting for calculation results…') }}</span> <code>{{ latestRun.runId }}</code>
      </p>
    </section>
    <section class="is3-panel spatial-run-card" data-testid="spatial-object-results">
      <h2>{{ t('对象成果', 'Object results') }}</h2>
      <ElForm label-position="top" @submit.prevent>
        <ElFormItem :label="t('工程对象', 'Engineering object')">
          <ElSelect v-model="objectId" filterable :loading="loading" data-testid="spatial-result-object"
            :placeholder="t('请选择工程对象', 'Select engineering object')">
            <ElOption v-for="row in displayedObjects" :key="row.objectId" :value="row.objectId" :label="row.name + ' (' + row.objectId + ')'" />
          </ElSelect>
        </ElFormItem>
      </ElForm>
      <p v-if="resultLoading" role="status" class="case-caption">{{ t('正在读取成果…', 'Reading results…') }}</p>
      <ElAlert v-else-if="resultIssue" type="error" :closable="false" :title="resultIssue"><ElButton size="small" @click="resultRefresh++">{{ t('重试', 'Retry') }}</ElButton></ElAlert>
      <p v-else-if="!result" role="status" class="case-caption">{{ objectId
        ? t('当前对象暂无空间成果。', 'This object has no spatial results yet.')
        : t('选择工程对象查看最近的计算。', 'Select an engineering object to view its latest calculation.') }}</p>
      <template v-else>
        <div class="case-caption" data-testid="spatial-result-provenance">
          <code>{{ result.objectId }}</code> · {{ asset(result.model) }} · {{ result.crs }}
        </div>
        <dl class="spatial-values">
          <div><dt>{{ t('计算范围面积', 'Analysis area') }}</dt><dd data-testid="spatial-result-area">{{ amount(result.areaM2, 'm²') }}</dd></div>
          <div><dt>{{ t('平均地面高程', 'Mean terrain elevation') }}</dt><dd data-testid="spatial-result-ground">{{ amount(result.ground.meanGroundM, 'm ' + result.verticalDatum) }}</dd></div>
          <div><dt>{{ t('地形覆盖率', 'Terrain coverage') }}</dt><dd>{{ amount(result.ground.coverage * 100, '%') }}</dd></div>
          <template v-if="result.depth">
            <div><dt>{{ t('受淹面积', 'Inundated area') }}</dt><dd data-testid="spatial-result-inundated">{{ amount(result.depth.inundatedAreaM2, 'm²') }}</dd></div>
            <div><dt>{{ t('最大水深', 'Maximum water depth') }}</dt><dd data-testid="spatial-result-depth">{{ amount(result.depth.maxDepthM, 'm') }}</dd></div>
            <div><dt>{{ t('水深覆盖率', 'Depth coverage') }}</dt><dd>{{ amount(result.depth.coverage * 100, '%') }}</dd></div>
            <div><dt>{{ t('水深时刻', 'Depth timestamp') }}</dt><dd>{{ new Date(result.depth.sampledAt).toLocaleString() }}</dd></div>
          </template>
        </dl>
        <details class="spatial-result-sources">
          <summary>{{ t('运行与输入版本', 'Run and input versions') }}</summary>
          <dl class="spatial-values">
            <div><dt>{{ t('运行编号', 'Run ID') }}</dt><dd><code>{{ result.runId }}</code></dd></div>
            <div><dt>{{ t('工程修订', 'Project revision') }}</dt><dd><code>{{ result.configurationVersion }}</code></dd></div>
            <div v-if="result.featureIds.length"><dt>{{ t('建筑要素', 'Building features') }}</dt><dd><code>{{ result.featureIds.join(' · ') }}</code></dd></div>
            <div v-for="file in result.inputs" :key="versionKey(file)"><dt>{{ asset(file) }}</dt><dd><code>{{ file.sha256 }}</code></dd></div>
          </dl>
        </details>
      </template>
    </section>
  </div>
</template>

<style scoped>
.spatial-run-layout { display: grid; grid-template-columns: minmax(0, 2fr) minmax(0, 3fr); align-items: start; gap: 14px; }
.spatial-run-card { min-width: 0; padding: 17px; display: grid; gap: 12px; }
.spatial-run-card h2, .spatial-run-card p, .spatial-values, .spatial-run-card :deep(.el-form-item) { margin: 0; }
.spatial-run-card :deep(.el-select) { width: 100%; }
.spatial-values > div { display: grid; grid-template-columns: minmax(7rem, 1fr) minmax(0, 1.4fr); gap: 12px; border-bottom: 1px solid var(--line); padding: 8px 0; }
.spatial-values dt { color: var(--muted); }
.spatial-values dd { margin: 0; }
.spatial-values dd, .spatial-run-status, .spatial-result-sources { overflow-wrap: anywhere; }
.spatial-result-sources summary { cursor: pointer; }
@media (max-width: 900px) { .spatial-run-layout { grid-template-columns: minmax(0, 1fr); } }
</style>
