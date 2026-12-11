<script setup lang="ts">
import ProductionComputePanel from './ProductionComputePanel.vue'
import { computed, ref } from 'vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import type { RunPlan } from '../../stores/projectSetup'
import { findResultBinding } from '../scenes/sceneProfiles'
import { projectClock } from '../../workbench/projectTime'
import { useAnalysisWorkflow, type Replay, type Sample, type State } from './analysisWorkflow'

const { perform, busy, error, t, locale, project, auth, start, finish, collect, sample, replay, manifest } = useAnalysisWorkflow()
const displacement = ref<Sample[]>([])
type RunReplay = { recorded: Replay; samples: Sample[]; positive?: string }
const snapshot = ref<RunReplay>()
const recomputed = ref<RunReplay>()
const selectedReplay = ref<'original' | 'derived'>('original')
const stage = ref<State>()
const comparison = computed(() => project.setup?.comparison)
const activeNode = computed(() => comparison.value?.node)
const mayRecompute = computed(() => ['operator'].includes(auth.session?.role ?? ''))

async function readBridge() {
  const target = originalRun.value
  if (!target) return
  if (mayRecompute.value) {
    const initial = await start(target)
    const settled = await finish(initial, value => { stage.value = value })
    if (settled.compute !== 'succeeded') return
    stage.value = await collect(settled, target.result)
    if (stage.value.ingest !== 'ready') return
  }
  await readOriginal()
  displacement.value = snapshot.value?.samples ?? []
}
const isBridge = computed(() => comparison.value?.node != null)
const originalRun = computed(() => project.setup?.runs.find(item => item.body.runId === comparison.value?.originalRunId))
const derivedRun = computed(() => project.setup?.runs.find(item => item.body.runId === comparison.value?.derivedRunId))
const frameTime = computed(() => projectClock(locale.value, comparison.value?.timeZone,
  displacement.value.map(value => value.simulationTime)))
const amplitude = computed(() => Math.max(...displacement.value.map(value => Math.abs(value.displayValue ?? 0)), 0) || 1)

async function readOriginal() {
  if (originalRun.value) snapshot.value = await readSnapshot(originalRun.value)
}
async function readSnapshot(run: RunPlan): Promise<RunReplay> {
  const recorded = await replay(run.body.runId)
  const resultId = recorded.state.resultIds.includes(run.result) ? run.result : undefined
  if (recorded.state.ingest !== 'ready' || !resultId) return { recorded, samples: [] }
  const source = await manifest(resultId)
  const point = comparison.value?.gridPoint ?? (activeNode.value === undefined ? undefined : { node: activeNode.value })
  if (!point) return { recorded, samples: [] }
  const samples = await Promise.all(source.files.map(frame => sample(resultId, {
    objectId: source.objectId, gridVersion: source.gridVersion, ...point, simulationTime: frame.simulationTime,
  })))
  return { recorded, samples, positive: source.index.positive }
}
function showOriginal() {
  selectedReplay.value = 'original'
  if (!snapshot.value) return perform(readOriginal)
}
async function runComparison() {
  const base = originalRun.value
  const derived = derivedRun.value
  if (!mayRecompute.value || !base || !derived) return
  const original = await finish(await start(base), value => { stage.value = value })
  stage.value = original
  if (original.compute !== 'succeeded') return
  stage.value = await collect(original, base.result)
  if (stage.value.ingest !== 'ready') return
  const initial = await start(derived)
  stage.value = initial
  selectedReplay.value = 'derived'
  await readOriginal()
  const next = await finish(initial, value => { stage.value = value })
  stage.value = next.compute === 'succeeded' ? await collect(next, derived.result) : next
  recomputed.value = await readSnapshot(derived)
}
const selectedSnapshot = computed(() => selectedReplay.value === 'original' ? snapshot.value : recomputed.value)
const direction = computed(() => {
  const positive = snapshot.value?.positive
  if (positive === 'up') return t('竖直向上为正', 'Upward is positive')
  if (positive === 'down') return t('竖直向下为正', 'Downward is positive')
  return positive ? t('正方向', 'Positive direction') + ' · ' + positive : ''
})
function readout(value: Sample) {
  const binding = findResultBinding(project.setup?.profile, value.resultId)
  const decimals = comparison.value?.decimals ?? binding?.decimals ?? (isBridge.value ? 2 : 3)
  return value.displayValue == null ? '—' : `${value.displayValue.toFixed(decimals)} ${value.displayUnit}`
}
function sourceReadout(value: Sample) {
  if (value.sourceValue == null) return '—'
  const decimals = comparison.value?.sourceDecimals
  const numeric = decimals === undefined
    ? value.sourceValue.toLocaleString(locale.value, { useGrouping: false, minimumFractionDigits: 4, maximumFractionDigits: 20 })
    : value.sourceValue.toFixed(decimals)
  return `${numeric} ${value.sourceUnit}`
}
</script>

<template>
  <section class="suite-page" data-testid="page-P13">
    <ProductionComputePanel mode="results" />
    <RoleActionGuard
      :required-roles="['operator']"
      action-label-zh="发起结构有限元派生复算"
      action-label-en="starting derived FEM recomputations"
    />
    <header><p>{{ t('对照有限元节点和同版原值，保留不同运行的输入快照。', 'Compare the FEM node against the source result while preserving each run snapshot.') }}</p></header>
    <p v-if="error" class="suite-banner suite-error" role="alert">{{ error }}</p>
    <div v-if="originalRun && derivedRun" class="suite-columns">
      <aside v-if="isBridge" class="is3-panel suite-stack"><h2>{{ t('梁段与节点', 'Span and node') }}</h2>
        <ElButton class="is3-control suite-select" native-type="button" aria-pressed="true">
          {{ originalRun.body.objectId }} · {{ t('节点', 'Node') }} {{ activeNode }}
        </ElButton>
        <p v-if="direction">{{ direction }}</p>
      </aside>
      <section v-if="isBridge" class="is3-panel suite-stack"><h2>{{ t('节点位移时程', 'Node displacement series') }}</h2>
        <ElButton type="primary" class="is3-control primary" native-type="button" data-testid="fem-sample" :disabled="busy" @click="perform(readBridge)">
          {{ t(`核对节点 ${activeNode}`, `Verify node ${activeNode}`) }}
        </ElButton>
        <small v-if="displacement.length">{{ displacement.length }} {{ t('帧', 'frames') }}</small>
        <div v-if="displacement.length" class="suite-two suite-data" data-testid="fem-displacement">
          <figure v-for="value in displacement" :key="value.simulationTime" class="displacement"><figcaption>{{ frameTime(value.simulationTime) }}</figcaption>
            <strong>{{ readout(value) }}</strong>
            <progress :value="Math.abs(value.displayValue ?? 0)" :max="amplitude" :aria-label="t('竖向位移幅度', 'Vertical displacement magnitude')"></progress>
            <small>{{ t('原值', 'Source') }} · {{ sourceReadout(value) }}</small></figure>
        </div>
      </section>
      <aside class="is3-panel suite-stack"><h2>{{ t('历史回放与派生复算', 'Replay and derived recompute') }}</h2>
        <div class="suite-actions">
          <ElButton class="is3-control" native-type="button" data-testid="fem-replay" :disabled="busy && !snapshot"
            :aria-pressed="!!snapshot && selectedReplay === 'original'" @click="showOriginal">{{ t('回放', 'Replay') }} {{ originalRun.body.runId }}</ElButton>
          <ElButton type="primary" class="is3-control" native-type="button" data-testid="fem-recompute" :disabled="busy || !mayRecompute"
            @click="perform(runComparison)">{{ comparison ? t('派生复演', 'Replay derived') : t('派生复算', 'Recompute as') }} {{ derivedRun.body.runId }}</ElButton>
        </div>
        <p v-if="!mayRecompute" class="suite-muted">{{ t('当前岗位可回放，复算由有权限的岗位提交。', 'This role can replay runs. An authorized operator submits recomputations.') }}</p>
        <p v-else-if="!snapshot && !stage" class="suite-muted">{{ t('复算前将核对原运行及已接收成果。', 'The original run and collected results are checked before recomputation.') }}</p>
        <div v-if="snapshot" class="replay-card" data-testid="fem-snapshot">
          <strong>{{ t('原运行快照', 'Original snapshot') }}</strong>
          <code>{{ snapshot.recorded.run.runId }} · {{ snapshot.recorded.run.snapshotId }}</code>
          <p v-if="snapshot.samples.length">{{ snapshot.samples.map(readout).join(' / ') }}</p>
          <ElTag type="info" size="small" effect="plain">{{ t('只读', 'Read-only') }}</ElTag>
        </div>
        <p v-if="stage && busy" role="status"><code>{{ stage.runId }}</code> · {{ stage.compute }}</p>
        <p v-else-if="stage?.compute === 'needsInput' || stage?.ingest === 'failed'" class="suite-banner suite-warn" role="status">
          {{ t('运行缺少资料或成果未通过核验，派生回放尚未就绪。', 'Inputs are missing or results did not pass verification. The derived replay is unavailable.') }}
        </p>
        <div v-if="recomputed" class="replay-card derived" data-testid="fem-derived">
          <strong>{{ t('派生运行', 'Derived run') }}</strong>
          <code>{{ recomputed.recorded.run.runId }} ← {{ recomputed.recorded.run.parentRunId }} · {{ recomputed.recorded.run.snapshotId }}</code>
          <p v-if="recomputed.samples.length">{{ recomputed.samples.map(readout).join(' / ') }}</p>
          <p v-else class="suite-muted">{{ t('本版运行暂未接收可核对的成果。', 'This run does not yet have results available for inspection.') }}</p>
          <ElButton class="is3-control" native-type="button" data-testid="fem-replay-derived" size="small"
            :aria-pressed="selectedReplay === 'derived'" @click="selectedReplay = 'derived'">{{ t('回放', 'Replay') }} {{ derivedRun.body.runId }}</ElButton>
        </div>
        <p v-if="selectedSnapshot" class="suite-muted" data-testid="fem-current-replay">
          {{ t('当前回放', 'Current replay') }} · <code>{{ selectedSnapshot.recorded.run.runId }}</code>
        </p>
      </aside>
    </div>
    <ElEmpty v-else :description="t('当前项目没有结构复算资料。', 'Structural inputs are unavailable for this project.')" />
  </section>
</template>

<style scoped>
.displacement { margin:0; padding:12px; border-radius:8px; background:var(--panel-raised); display:grid; gap:5px; }
progress { width:100%; accent-color:var(--accent); }
.replay-card { display:grid; gap:5px; padding:8px; border:1px solid var(--line); border-inline-start:2px solid var(--muted); border-radius:6px; background:var(--panel-raised); }
.replay-card.derived { border-inline-start-color:var(--accent); }
.replay-card .el-button, .replay-card .el-tag { justify-self:start; }
</style>
