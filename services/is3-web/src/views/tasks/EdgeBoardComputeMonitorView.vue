<script setup lang="ts">
import ProductionComputePanel from './ProductionComputePanel.vue'
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { projectClock } from '../../workbench/projectTime'
import { findResultBinding } from '../scenes/sceneProfiles'
import { useAnalysisWorkflow, type Manifest, type Replay, type Sample, type State } from './analysisWorkflow'

import { floodSampleCell } from '../scenes/floodScene'

const { t, locale, project, api, signal, busy, error, perform, getRun, manifest, sample, replay } = useAnalysisWorkflow()
const router = useRouter()
const choices = computed(() => (project.setup?.runs ?? []).map(run => ({ id: run.body.runId, name: t(run.label?.zh || run.event.summary, run.label?.en || run.event.summary) })))
const selected = ref('')
watch(choices, rows => {
  if (!rows.some(row => row.id === selected.value)) selected.value = rows[0]?.id ?? ''
}, { immediate: true })
const state = ref<State>()
const data = ref<Manifest>()
const details = ref<Replay>()
const readings = ref<Sample[]>([])
const peak = computed(() => readings.value.reduce<number | null>((highest, current) =>
  current.displayValue == null ? highest : highest == null ? current.displayValue : Math.max(current.displayValue, highest), null))
const elapsed = computed(() => {
  const timeline = details.value?.timeline ?? []
  const start = timeline.find(entry => entry.action === 'analysis.submitting')
  const done = timeline.find(entry => entry.action === 'analysis.succeeded')
  const duration = start && done ? Date.parse(done.at) - Date.parse(start.at) : NaN
  return Number.isFinite(duration) && duration >= 0 ? `${(duration / 1000).toFixed(2)} s` : '—'
})

const chosenResult = ref('')
const readMessage = ref('')
const metric = computed(() => findResultBinding(project.setup?.profile, data.value?.resultId))
const displayTime = computed(() => projectClock(locale.value,
  metric.value?.timeZone ?? (data.value?.indexKind === 'raster' ? project.setup?.flood?.replay?.timeZone : project.setup?.comparison?.timeZone),
  data.value?.files.map(file => file.simulationTime)))
const displayDecimals = computed(() => metric.value?.decimals ?? (data.value?.indexKind === 'node' ? project.setup?.comparison?.decimals : undefined))
function displayNumber(value: number) {
  return value.toFixed(displayDecimals.value ?? 3)
}

let generation = 0
function clearRun() {
  generation++
  chosenResult.value = ''
  readMessage.value = ''
  data.value = undefined
  details.value = undefined
  readings.value = []
  state.value = undefined
}
watch([selected, () => project.currentProjectId], clearRun, { flush: 'sync' })

async function load() {
  clearRun()
  const request = generation
  const plan = project.setup?.runs.find(item => item.body.runId === selected.value)
  if (!plan) return
  const [current, recorded] = await Promise.all([getRun(selected.value), replay(selected.value)])
  if (request !== generation || signal.aborted) return
  state.value = current
  details.value = recorded
  if (current.ingest !== 'ready') return
  if (!current.resultIds.includes(plan.result)) {
    readMessage.value = t(`已接收成果中缺少 ${plan.result}`, `Expected result ${plan.result} has not been collected`)
    return
  }
  chosenResult.value = plan.result
  await loadResult(plan.result)
}

async function loadResult(id: string) {
  const setup = project.setup
  if (!setup || !state.value?.resultIds.includes(id)) return
  const request = ++generation
  data.value = undefined
  readings.value = []
  readMessage.value = ''
  const result = await manifest(id)
  if (request !== generation || signal.aborted) return
  data.value = result
  const binding = findResultBinding(setup.profile, id)
  const flood = setup.flood
  let locator: { row?: number; col?: number; node?: number } = {}
  let objectIds = [result.objectId]
  if (result.indexKind === 'raster') {
    if (!flood || result.gridVersion !== flood.scene.gridVersion) {
      readMessage.value = t('该成果没有匹配的采样栅格。', 'No sample grid matches this result.')
      return
    }
    locator = await floodSampleCell(api, signal, flood)
    objectIds = [flood.scene.objectId]
  } else if (result.indexKind === 'node') {
    if (setup.comparison?.node == null) {
      readMessage.value = t('该成果尚未指定采样节点。', 'A sample node has not been configured.')
      return
    }
    locator = { node: setup.comparison.node }
  } else if (result.indexKind === 'twin_metric' && binding?.objects.length) {
    objectIds = binding.objects.map(object => object.id)
  }
  const values: Sample[] = []
  for (const simulationTime of new Set(result.files.map(file => file.simulationTime))) {
    if (request !== generation || signal.aborted) return
    values.push(...await Promise.all(objectIds.map(objectId => sample(id, {
      simulationTime, gridVersion: result.gridVersion, objectId, ...locator,
    }))))
  }
  if (request === generation && !signal.aborted) readings.value = values
}
function handoff() {
  if (!details.value || !project.setup?.flood) return
  void router.push({ path: '/duty/triage', query: { runId: details.value.run.runId, eventId: details.value.run.eventId } })
}
</script>

<template>
  <section class="suite-page" data-testid="page-P14">
    <ProductionComputePanel mode="workers" />
    <header><p>{{ t('用已接收的专业成果核对边缘评估指标。', 'Check the edge assessment against collected professional results.') }}</p></header>
    <p class="suite-banner suite-warn" data-testid="edge-hardware-boundary">{{ t('PoC 受控算力样本。物理加速板卡直通待机房实联验收。', 'Controlled compute sample. Physical accelerator passthrough awaits on-site acceptance.') }}</p>
    <p v-if="error" class="suite-banner suite-error" role="alert">{{ error }}</p>
    <div class="suite-columns">
      <aside class="is3-panel suite-stack"><h2>{{ t('边缘评估记录', 'Edge assessments') }}</h2>
        <label class="suite-field">{{ t('专业运行', 'Professional run') }}<ElSelect v-model="selected" data-testid="edge-run" data-is3-source-label :disabled="busy">
          <ElOption v-for="item in choices" :key="String(item.id)" :value="item.id" :label="`${item.id} · ${item.name}`" />
        </ElSelect></label>
        <ElButton type="primary" class="is3-control primary" native-type="button" data-testid="edge-load" :disabled="busy || !selected" @click="perform(load)">{{ t('加载运行与采样', 'Load run and samples') }}</ElButton>
        <label v-if="state?.ingest === 'ready' && state.resultIds.length" class="suite-field">{{ t('已接收成果', 'Collected result') }}
          <ElSelect v-model="chosenResult" :disabled="busy" data-testid="edge-result" @change="(id: string) => perform(() => loadResult(id))">
            <ElOption v-for="id in state.resultIds" :key="id" :value="id" :label="id" />
          </ElSelect>
        </label>
        <p v-if="readMessage" role="status">{{ readMessage }}</p>
      </aside>
      <section class="is3-panel suite-stack"><h2>{{ t('关键读数', 'Key readings') }}</h2>
        <div class="suite-three suite-data" data-testid="edge-indicators"><div><p>{{ t('计算 / 成果', 'Compute / ingestion') }}</p><strong>{{ state ? `${state.compute} / ${state.ingest}` : '—' }}</strong></div>
          <div><p>{{ t('实际计算用时', 'Elapsed compute time') }}</p><strong>{{ elapsed }}</strong></div>
          <div><p>{{ t('采样峰值', 'Peak sample') }}</p><strong>{{ peak === null ? '—' : displayNumber(peak) + ' ' + (readings.find(item => item.displayValue != null)?.displayUnit ?? '') }}</strong></div></div>
        <div v-if="readings.length" class="suite-actions" data-testid="edge-readings">
          <ElTag v-for="value in readings" :key="JSON.stringify([String(value.objectId), value.simulationTime])" class="suite-tag">
            <template v-if="metric">{{ value.objectId }} · </template>{{ displayTime(value.simulationTime) }} · {{ value.displayValue == null ? '—' : displayNumber(value.displayValue) }} {{ value.displayUnit }}
          </ElTag>
        </div>
      </section>
      <aside class="is3-panel suite-stack"><h2>{{ t('成果与研判', 'Results and triage') }}</h2>
        <p v-if="data"><code>{{ data.resultId }}</code> · {{ data.gridVersion }} · {{ data.files.length }} {{ t('份时间索引', 'frame references') }}</p>
        <p v-if="details"><code>{{ details.run.eventId }}</code> / <code>{{ details.run.runId }}</code></p>
        <ElButton class="is3-control" v-if="project.setup?.flood" data-testid="edge-handoff" native-type="button" :disabled="!data || !details || busy" @click="handoff">{{ t('转交逐级研判台', 'Open the risk triage') }}</ElButton>
      </aside>
    </div>
  </section>
</template>
