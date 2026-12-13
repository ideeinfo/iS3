<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useWorkbench } from '../../workbench/context'
import type { operations } from '../../generated/platform.openapi'
import DataTemplateBar from '../../components/DataTemplateBar.vue'
import { keyFor, usePageActions, type Model } from '../duty/workbenchActions'
import BlueprintDagCanvas from './BlueprintDagCanvas.vue'
import EngineeringAssistantPanel from './EngineeringAssistantPanel.vue'

type Preview = operations['dryRunBlueprint']['responses'][200]['content']['application/json']
type Committed = operations['commitBlueprint']['responses'][201]['content']['application/json']
type Draft = Model<'TwinBlueprint'>
const { api, auth, project, t } = useWorkbench()
const { busy, fault, run, describe } = usePageActions()
const manifest = ref<Model<'McpCapabilityManifest'> | null>(null)
const blueprint = ref('')
const reviewedPreview = shallowRef<{ result: Preview; draft: Draft } | null>(null)
const published = ref<Committed | null>(null)
const needsPreview = ref(false)
const confirmations = ref<string[]>([])
const review = ref(false)
const malformed = ref(false)
const actor = computed(() => auth.session)
const canPreview = computed(() => ['project_admin', 'iot_engineer'].includes(actor.value?.role ?? ''))
const route = useRoute()
const router = useRouter()
const advanced = computed(() => canPreview.value && route.query.view === 'advanced')
function switchView() {
  void router.push({ query: { ...route.query, view: advanced.value ? undefined : 'advanced' } })
}
const activePreview = computed(() => needsPreview.value ? null : reviewedPreview.value)
const blockerPrefix = '不能提交：'
const blockers = computed(() => (activePreview.value?.result.pendingConfirmations ?? [])
  .filter(item => item.startsWith(blockerPrefix)).map(item => item.slice(blockerPrefix.length)))
const pendingConfirmations = computed(() => (activePreview.value?.result.pendingConfirmations ?? [])
  .filter(item => !item.startsWith(blockerPrefix)))
const canReview = computed(() => activePreview.value?.result.state === 'dryRunPassed' && activePreview.value.result.reviewAction?.allowed === true && !published.value)
const canCommit = computed(() => canReview.value && review.value
  && pendingConfirmations.value.every(item => confirmations.value.includes(item)))

function reviewActionText(reason: string) {
  const reasons: Record<string, [string, string]> = {
    eligible: ['可复核本版本。批准后按依赖顺序保存，并生成场景草稿。', 'You can review this version. Approval saves dependencies in order and creates a draft scene.'],
    independentReviewerRequired: ['请由草拟人以外的人员复核。', 'An independent reviewer is required.'],
    reviewerRoleRequired: ['需要数据或物联复核岗位。', 'A data or IoT reviewer is required.'],
    projectScopeRequired: ['复核需要项目范围授权。', 'Project-wide access is required to review.'],
    blocked: ['请先解决预检中列出的阻断项。', 'Resolve the preview blockers first.'],
    committed: ['此版本已提交。', 'This version was committed.'],
    stale: ['引用已变化，请重新预检。', 'The references changed. Preview again.'],
  }
  const message = reasons[reason]
  return message ? t(...message) : reason
}

const projectDraft = computed(() => project.setupState?.blueprintDraft ?? project.setup?.workflows?.blueprint)
let edited = false
function restoreDraft() {
  blueprint.value = projectDraft.value ? JSON.stringify(projectDraft.value, null, 2) : ''
  edited = false
}
watch(projectDraft, () => { if (!edited) restoreDraft() }, { flush:'sync' })

function resetDecision() {
  confirmations.value = []
  review.value = false
}

watch(blueprint, () => {
  edited = true
  if (reviewedPreview.value) needsPreview.value = true
  malformed.value = false
  fault.value = null
  published.value = null
  resetDecision()
}, { flush: 'sync' })

watch([() => actor.value?.accountId, () => actor.value?.projectId], () => {
  manifest.value = null
  reviewedPreview.value = null
  needsPreview.value = false
  published.value = null
  resetDecision()
  restoreDraft()
}, { immediate: true })

watch(() => actor.value?.role, () => {
  if (reviewedPreview.value) needsPreview.value = true
  fault.value = null
  resetDecision()
})

function loadCapabilities() {
  return run('manifest', async () => { manifest.value = await api.json<Model<'McpCapabilityManifest'>>('/mcp/manifest') })
}

function previewBlueprint() {
  if (!canPreview.value) return
  return run('preview', async () => {
    let input: unknown
    try { input = JSON.parse(blueprint.value) } catch { malformed.value = true; return }
    if (!input || typeof input !== 'object' || Array.isArray(input)) { malformed.value = true; return }
    reviewedPreview.value = null
    needsPreview.value = false
    published.value = null
    resetDecision()
    const context = api.sessionContext()
    const text = blueprint.value
    const result = await api.json<Preview>('/blueprints/dry-run', { method: 'POST', body: input })
    if (context === api.sessionContext() && text === blueprint.value) reviewedPreview.value = { draft: input as Draft, result }
  })
}

function commitBlueprint() {
  return run('commit', async () => {
    if (!activePreview.value || !canCommit.value) return
    const { blueprintId, version } = activePreview.value.result
    published.value = await api.json<Committed>('/blueprints/{blueprintId}/commit', {
      method: 'POST', params: { blueprintId }, body: { version, resolvedConfirmations: confirmations.value },
      idempotencyKey: keyFor('blueprint', blueprintId),
    })
  })
}

function partyName(party: 'ours' | 'chengjian' | 'tongyan') {
  if (party === 'ours') return t('我方平台', 'iS3 platform')
  if (party === 'chengjian') return t('城建', 'Chengjian')
  return t('同岩', 'Tongyan')
}

function confirmationLabel(item: string) {
  const note = item.replace(/^草案提请复核：/, '')
  const translated = (project.setupState?.blueprintNotesEn ?? project.setup?.workflows?.blueprintNotesEn)?.[note]
  if (translated) return t(item, translated)
  if (item === 'SUITGP 配置仅保存为场景草稿，正式工程核对由授权人员执行') {
    return t(item, 'SUITGP settings are saved as a scene draft. An authorized operator verifies the actual project.')
  }
  const existingTask = /^更新已有采集任务：(.+)$/.exec(item)
  if (existingTask) return t(item, `Update existing ingestion task: ${existingTask[1]}`)
  const model = /^模型 (.+) 仍需执行格式转换或外部工程核对$/.exec(item)
  if (model) return t(item, `Model ${model[1]} requires conversion or an external project check.`)
  const result = /^成果 (.+) 尚未出具，先保留场景草稿关系$/.exec(item)
  if (result) return t(item, `Result ${result[1]} is not available. Its scene-draft reference is retained.`)
  return item
}

const blockerLabels = {
  '蓝图重复定义字典': 'Dictionary is declared twice',
  '已有字典版本内容不同': 'Existing dictionary version differs',
  '字典字段或时序标记无效': 'Dictionary fields or time-series markers are invalid',
  '蓝图重复定义孪生组': 'Twin group is declared twice',
  '孪生组标识已占用': 'Twin group ID is already used',
  '孪生组需要已发布主表字典': 'Twin group requires a published main dictionary',
  '蓝图重复定义模型或任务': 'Model or job is declared twice',
  '模型任务或模型版本已被占用': 'Model job or version is already used',
  'SUITGP 模型任务缺少工程标识': 'SUITGP job has no project ID',
  '内置模型任务缺少原始资产': 'Built-in model job has no source asset',
  '不能读取原始模型': 'Source model is unreadable',
  '原始模型摘要校验失败': 'Source model checksum failed',
  '孪生组模型尚未就绪': 'Twin group model is not ready',
  '场景原始模型格式无法解析': 'Scene source-model format is unreadable',
  '蓝图重复定义采集任务': 'IoT task is declared twice',
  '产品版本或目标字典不存在': 'IoT product version or destination dictionary is missing',
  '采集端口超出范围': 'IoT port is out of range',
  '场景对象尚未登记': 'Scene object is not registered',
  'SUITGP 场景缺少工程配置': 'SUITGP scene has no project settings',
  '场景版本已存在': 'Scene version already exists',
  '图层绑定未在场景中声明': 'Layer binding is not declared in the scene',
  '资产版本尚未登记': 'Unregistered asset version',
} as const

function blockerLabel(item: string) {
  const separator = item.indexOf('：')
  const cause = separator >= 0 ? item.slice(0, separator) : item
  const english = blockerLabels[cause as keyof typeof blockerLabels]
  return english ? t(item, english + (separator >= 0 ? ': ' + item.slice(separator + 1) : '')) : item
}
</script>

<template>
  <section class="view blueprint-view">
    <Teleport defer to="#is3-page-actions">
      <ElButton v-if="canPreview" size="small" :disabled="!!busy" data-testid="p23-switch-view" @click="switchView">
        {{ advanced ? t('返回工程对话', 'Back to chat') : t('高级配置', 'Advanced configuration') }}
      </ElButton>
      <DataTemplateBar v-if="advanced" category="blueprint" />
    </Teleport>
    <KeepAlive>
      <EngineeringAssistantPanel v-if="!advanced" />
    </KeepAlive>
    <div v-if="advanced" class="panel">
      <h2>{{ t('高级配置', 'Advanced configuration') }}</h2>
      <p class="hint">{{ t('用于在支持配置复核的内网环境处理配置草案。日常提问和生成蓝图请返回工程对话。',
        'Review manual drafts on a supported internal network. Return to chat to ask questions or draft blueprints.') }}</p>
    </div>
    <div v-if="advanced" class="blueprint-workbench">
      <section class="panel">
        <div class="panel-title"><h2>{{ t('MCP 能力清单', 'MCP capabilities') }}</h2></div>
        <ElButton class="control" :disabled="!!busy" data-testid="p23-manifest" @click="loadCapabilities">{{ t('读取能力清单', 'Read capability manifest') }}</ElButton>
        <p v-if="!manifest" class="hint">{{ t('从平台读取注册能力与归属方。', 'Read registered capabilities and ownership from the platform.') }}</p>
        <ul v-else class="capabilities" data-testid="p23-servers">
          <li v-for="server in manifest.servers" :key="server.serverId" :data-party="server.ownerParty">
            <strong>{{ partyName(server.ownerParty) }}</strong>
            <code>{{ server.serverId }}</code>
            <span>{{ server.capabilities.join(' / ') }}</span>
          </li>
        </ul>
      </section>

      <section class="panel">
        <div class="panel-title">
          <h2>{{ t('配置草案', 'Configuration draft') }}</h2>
          <ElTag v-if="needsPreview" size="small" type="warning">{{ t('待重新预览', 'Preview again') }}</ElTag>
          <ElTag v-else-if="published" size="small" type="success">{{ t('已提交', 'Committed') }}</ElTag>
          <ElTag v-else-if="activePreview" size="small" :type="activePreview.result.state === 'blocked' ? 'danger' : 'success'">
            {{ activePreview.result.state === 'blocked' ? t('有阻止提交项', 'Submission blocked') : t('预览通过', 'Preview passed') }}
          </ElTag>
        </div>
        <div v-if="activePreview" class="draft-meta" data-testid="p23-preview-state" :data-state="activePreview.result.state">
          <code>{{ activePreview.result.blueprintId }} v{{ activePreview.result.version }}</code>
        </div>
        <div class="actions">
          <ElButton type="primary" :disabled="!!busy || !canPreview || !blueprint.trim()" data-testid="p23-preview" @click="previewBlueprint">{{ t('预览变更', 'Preview changes') }}</ElButton>
          <ElButton :disabled="!!busy || !projectDraft" @click="restoreDraft">{{ t('载入本工程草案', 'Load project draft') }}</ElButton>
        </div>
        <p v-if="fault || malformed" class="fault" role="alert" data-testid="p23-error">{{ fault ? describe(fault) : t('请输入有效的 JSON 草案。', 'Enter a valid JSON draft.') }}</p>
        <template v-if="activePreview">
          <BlueprintDagCanvas :draft="activePreview.draft" :graph="published?.resourceGraph ?? activePreview.result.resourceGraph" />
          <p class="matched">{{ t('已匹配模型对象', 'Matched model objects') }} <b>{{ activePreview.result.matchedModelObjects }}</b></p>
        </template>
        <p v-else-if="needsPreview" class="stale" role="status" data-testid="p23-stale">
          {{ t('草案已修改，请重新预览后提交。', 'The draft changed. Preview it again before submitting.') }}
        </p>
        <label class="field">
          {{ t('草案内容 JSON', 'JSON draft') }}
          <ElInput v-model="blueprint" :disabled="!!busy" type="textarea" :rows="activePreview ? 5 : 13" class="mono" spellcheck="false"
            data-testid="p23-blueprint" :placeholder="t('粘贴当前项目的配置草案', 'Paste a configuration draft for this project')" />
        </label>
      </section>

      <section class="panel">
        <div class="panel-title"><h2>{{ t('人工复核与提交', 'Human review and commit') }}</h2></div>
        <p class="reviewer">{{ t('当前登录用户', 'Signed-in user') }} · <strong>{{ actor?.displayName ?? '—' }}</strong></p>
        <p class="review-rule">
          {{ t('配置助手可预览。提交由独立数据或物联人员复核，服务端核验权限。', 'The assistant can preview changes. An independent data or IoT reviewer submits with server authorization.') }}
        </p>
        <p v-if="activePreview?.result.reviewAction" class="review-rule" role="status" data-testid="p23-review-action">
          {{ reviewActionText(activePreview.result.reviewAction.reason) }}
        </p>
        <section v-if="blockers.length" class="blockers" role="alert" data-testid="p23-blockers">
          <h3>{{ t('阻止提交项', 'Submission blockers') }}</h3>
          <ul><li v-for="(item, index) in blockers" :key="index">{{ blockerLabel(item) }}</li></ul>
        </section>
        <fieldset v-if="pendingConfirmations.length" class="confirmation">
          <legend>{{ t('待人工确认事项', 'Items for human confirmation') }}</legend>
          <ElCheckboxGroup v-model="confirmations" :disabled="!!busy || !canReview">
            <ElCheckbox v-for="item in pendingConfirmations" :key="item" :value="item" data-testid="p23-confirm-item">
              {{ confirmationLabel(item) }}
            </ElCheckbox>
          </ElCheckboxGroup>
        </fieldset>
        <ElCheckbox v-model="review" class="accept" :disabled="!!busy || !canReview" data-testid="p23-human-confirm">
          {{ t('我已核对本版草案与待确认事项', 'I reviewed this draft version and its confirmations') }}
        </ElCheckbox>
        <div class="actions">
          <ElButton type="primary" :disabled="!!busy || !canCommit" data-testid="p23-commit" @click="commitBlueprint">{{ t('批准并提交', 'Approve and commit') }}</ElButton>
        </div>
        <dl v-if="published" class="values records" role="status" data-testid="p23-committed" :data-state="published.state">
          <dt>{{ t('场景', 'Scene') }}</dt><dd class="mono">{{ published.sceneId }}</dd>
          <dt>{{ t('已提交分支', 'Committed branches') }}</dt><dd>{{ published.parallelBranches.join(' / ') }}</dd>
        </dl>
      </section>
    </div>
  </section>
</template>

<style scoped>
.blueprint-workbench { display: grid; grid-template-columns: minmax(165px, .8fr) minmax(0, 2.2fr) minmax(205px, 1.05fr); align-items: start; gap: 12px; }
.blueprint-workbench > section { min-width: 0; }
.capabilities { display: grid; gap: 6px; margin: 9px 0 0; padding: 0; list-style: none; }
.capabilities li { display: grid; gap: 2px; padding: 8px; border: 1px solid var(--line); border-radius: 6px; background: var(--panel-raised); color: var(--muted); font-size: 11px; overflow-wrap: anywhere; }
.capabilities strong { color: var(--text); font-size: 12px; }
.capabilities code { color: var(--accent); }
.draft-meta, .matched, .reviewer, .review-rule { color: var(--muted); margin: 0 0 7px; }
.matched { margin: 7px 0 10px; }
.matched b, .reviewer strong { color: var(--text); }
.actions { margin: 9px 0; }
.confirmation { min-width: 0; margin: 10px 0 7px; padding: 7px; border: 1px solid var(--line); border-radius: 5px; }
.confirmation legend { font-weight: 550; }
.confirmation :deep(.el-checkbox), .accept { display: flex; align-items: start; height: auto; margin: 0; padding-block: 3px; }
.confirmation :deep(.el-checkbox__input), .accept :deep(.el-checkbox__input) { margin-top: 3px; }
.confirmation :deep(.el-checkbox__label), .accept :deep(.el-checkbox__label) { white-space: normal; line-height: 1.5; overflow-wrap: anywhere; }
.stale, .blockers { padding: 7px; border-radius: 5px; margin: 7px 0; }
.stale { color: var(--warning); background: var(--warning-soft); }
.blockers { color: var(--danger); background: var(--danger-soft); }
.blockers h3 { margin: 0; font-size: 13px; }
.blockers ul { padding-inline-start: 18px; margin: 4px 0 0; overflow-wrap: anywhere; }
.records { margin-top: 10px; }
@media (max-width: 1010px) {
  .blueprint-workbench { grid-template-columns: minmax(0, 1fr) minmax(180px, .65fr); }
  .blueprint-workbench > section:first-child { grid-column: 1 / -1; }
  .capabilities { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
@media (max-width: 650px) {
  .blueprint-workbench, .capabilities { grid-template-columns: minmax(0, 1fr); }
}
</style>
