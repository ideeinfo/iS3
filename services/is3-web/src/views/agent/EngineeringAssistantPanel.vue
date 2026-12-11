<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElAlert, ElButton, ElCard, ElCheckbox, ElEmpty, ElForm, ElFormItem, ElInput, ElOption, ElSelect, ElTag } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components, operations } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import BlueprintDagCanvas from './BlueprintDagCanvas.vue'

type Schema = components['schemas']
type Model = Schema['AssistantModel']
type Draft = Schema['TwinBlueprint']
type Review = operations['dryRunBlueprint']['responses'][200]['content']['application/json']
type Entry = Schema['AssistantBlueprintEntry']
type Focus = 'chat' | 'observations' | 'knowledge' | 'blueprint'
type Source = { kind: 'plan' | 'pdf' | 'observation'; sourceId: string; title: string; number: number; version?: string;
  section?: string; page?: number; excerpt?: string; objectId?: string }
type Chat = { id: string; provider: string; model: string; question: string; objectId?: string; focus: Focus; answer: string;
  status: 'streaming' | 'complete' | 'failed' | 'stopped'; sources: Source[]; tools: string[]; failure?: string; draft?: Draft }
const { api, auth, sessionKey, project, t } = useWorkbench()
const router = useRouter()
const route = useRoute()
const models = ref<Model[]>([])
const knowledge = ref<Schema['AssistantKnowledgeStatus']>()
const files = ref<Schema['CatalogAsset'][]>([])
const objects = ref<Schema['ListedObject'][]>([])
const pending = ref<Entry[]>([])
const turns = ref<Chat[]>([])
const cited = ref<Source>()
const draft = ref<Draft>()
const preview = ref<Review>()
const review = ref<Review>()
const selectedEntry = ref<Entry>()
const confirmations = ref<string[]>([])
const provider = ref('')
const sourceAsset = ref('')
const point = ref('')
const focus = ref<Focus>('chat')
const question = ref('')
const busy = ref(false)
const streaming = ref(false)
const fault = ref('')
const status = ref('')
const editor = computed(() => ['operator', 'project_admin', 'iot_engineer'].includes(auth.session?.role ?? ''))
const reviewer = computed(() => ['project_admin', 'iot_engineer'].includes(auth.session?.role ?? ''))
const selectedModel = computed(() => models.value.find(value => String(value.provider) === String(provider.value)))
const ready = computed(() => selectedModel.value?.configured === true && selectedModel.value?.enabled === true)
const chosen = computed(() => selectedEntry.value?.draft ?? draft.value)
const checks = computed(() => review.value?.pendingConfirmations ?? [])
const canApprove = computed(() => reviewer.value && review.value?.reviewAction?.allowed === true
  && checks.value.every(item => confirmations.value.includes(item)))
const pdfs = computed(() => files.value.filter(file => file.mediaType.split(';')[0].trim().toLowerCase() === 'application/pdf'))
const fileKey = (file: { assetId: string; version: string }) => JSON.stringify([String(file.assetId), String(file.version)])
let life = new AbortController()
let connection: AbortController | undefined

const providers: Record<string, string> = {
  cloudflare_ai: 'Cloudflare Workers AI', openai: 'OpenAI', gemini: 'Google Gemini', deepseek: 'DeepSeek', qwen: 'Qwen',
}
const failures: Record<string, [string, string]> = {
  AI_PROVIDER_UNAVAILABLE: ['所选模型暂不可用。', 'The selected model is unavailable.'],
  AI_INVALID_STREAM: ['模型未返回完整的流式回答。', 'The model response was incomplete.'],
  AI_STREAM_UNAVAILABLE: ['流式回答中断，请重试。', 'The answer stream stopped. Try again.'],
  AI_CREDENTIAL_REJECTED: ['模型配置的凭据或权限需要核对。', 'Check the model credentials and permissions.'],
  AI_PUBLISHED_SCENE_REQUIRED: ['请先在 P16 发布与目标匹配的场景。', 'Publish a scene for this object in P16 first.'],
  AI_BLUEPRINT_INVALID: ['模型没有生成有效蓝图，请重新生成。', 'The generated blueprint was invalid. Try again.'],
  AI_BLUEPRINT_BLOCKED: ['蓝图仍有待解决的预检项。', 'Resolve the blueprint validation issues.'],
  AI_PROTOCOL_REJECTED: ['模型服务拒绝了本次请求参数。', 'The provider rejected the request parameters.'],
  AI_RATE_LIMIT: ['模型服务已达到调用限额。', 'The provider rate limit was reached.'],
  AI_BUSY: ['请求较多，请稍后重试。', 'The assistant is busy. Try again shortly.'],
  FORBIDDEN_SCOPE: ['当前岗位或工程范围不允许此操作。', 'Your role or project scope does not allow this action.'],
  INVALID_AI_ENDPOINT: ['请核对 P27 模型服务地址。', 'Check the model endpoint in P27.'],
}
function message(code: string, detail?: string) {
  if (failures[code]) return t(...failures[code])
  if (detail) return t(detail, 'The request failed (' + code + ').')
  return t('工程助手暂不可用，请重试。', 'The assistant is temporarily unavailable. Try again.')
}
function explain(error: unknown) {
  return error instanceof PlatformError ? message(error.code, error.message) : message('UNAVAILABLE')
}
function asRecord(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {}
}
function modelName(id: string) {
  return providers[id] ?? id
}
function isSource(value: Record<string, unknown>): value is Source {
  return (value.kind === 'plan' || value.kind === 'pdf' || value.kind === 'observation')
    && typeof value.number === 'number' && typeof value.title === 'string' && typeof value.sourceId === 'string'
}

async function act(body: (signal: AbortSignal) => Promise<void>) {
  if (busy.value) return
  const signal = life.signal
  busy.value = true; fault.value = ''; status.value = ''
  try { await body(signal) }
  catch (error) { if (!signal.aborted) fault.value = explain(error) }
  finally { if (!signal.aborted) busy.value = false }
}

async function reloadQueue(signal: AbortSignal) {
  if (editor.value) pending.value = await api.json<Entry[]>('/assistant/blueprints', { signal })
}
function refresh() {
  void act(async signal => {
    const [choices, readiness, scope] = await Promise.all([
      api.json<Model[]>('/assistant/models', { signal }),
      api.json<Schema['AssistantKnowledgeStatus']>('/assistant/knowledge', { signal }),
      api.json<Schema['ListedObject'][]>('/objects', { signal }).catch(() => []),
      reloadQueue(signal),
    ])
    if (signal.aborted) return
    models.value = choices; knowledge.value = readiness; objects.value = scope
    const requested = String(route.query.provider ?? '')
    const match = choices.find(value => String(value.provider) === requested)
      ?? choices.find(value => value.preferred)
      ?? choices.find(value => value.configured && value.enabled)
    provider.value = match?.provider ?? ''
    if (editor.value) files.value = await api.json<Schema['CatalogAsset'][]>('/assets', { signal }).catch(() => [])
  })
}
watch(sessionKey, () => {
  life.abort()
  connection?.abort()
  life = new AbortController()
  models.value = []; pending.value = []; files.value = []; objects.value = []; turns.value = []; knowledge.value = undefined
  cited.value = undefined; point.value = ''; sourceAsset.value = ''; provider.value = ''; focus.value = 'chat'; question.value = ''
  draft.value = undefined; preview.value = undefined; selectedEntry.value = undefined; review.value = undefined; confirmations.value = []
  busy.value = false; streaming.value = false; fault.value = ''; status.value = ''
  if (sessionKey.value) refresh()
}, { immediate: true })
onBeforeUnmount(() => { life.abort(); connection?.abort() })

function setPrompt(intent: Focus, text: string) {
  focus.value = intent
  question.value = text
}
async function send(retry?: Chat) {
  const prompt = (retry?.question ?? question.value).trim()
  const intent = retry?.focus ?? focus.value
  const contextObject = retry?.objectId ?? (point.value || undefined)
  const model = retry ? models.value.find(value => String(value.provider) === String(retry.provider)) : selectedModel.value
  if (!prompt || !model?.configured || !model.enabled || streaming.value || (intent === 'blueprint' && !editor.value)) return
  const history = turns.value.filter(turn => turn.status === 'complete' && turn.focus === intent && turn.objectId === contextObject)
    .slice(-3).flatMap(turn => [{ role: 'user', content: turn.question }, { role: 'assistant', content: turn.answer.slice(0, 1800) }])
    .filter(turn => turn.content.trim())
  connection?.abort()
  const request = new AbortController()
  connection = request
  const session = life.signal
  fault.value = ''; cited.value = undefined
  if (!retry) question.value = ''
  if (turns.value.length >= 16) turns.value.shift()
  turns.value.push({ id: crypto.randomUUID(), provider: model.provider, model: model.model, question: prompt,
    objectId: contextObject, focus: intent, answer: '', status: 'streaming', sources: [], tools: [] })
  const current = turns.value[turns.value.length - 1]
  streaming.value = true
  try {
    await api.events('/assistant/chat', { method: 'POST', signal: request.signal,
      body: { question: prompt, provider: model.provider, focus: intent, objectId: contextObject,
        locale: t('zh-CN', 'en'), history } }, (name, value) => {
      if (request.signal.aborted || session.aborted) return
      const data = asRecord(value)
      switch (name) {
        case 'model':
          if (typeof data.model === 'string') current.model = data.model
          break
        case 'delta':
          if (typeof data.text === 'string') current.answer += data.text
          break
        case 'source':
          if (isSource(data)) current.sources.push(data)
          break
        case 'tool':
          if (typeof data.name === 'string' && !current.tools.includes(data.name)) current.tools.push(data.name)
          break
        case 'blueprint':
          if (typeof data.blueprintId === 'string' && data.sceneDraft) current.draft = value as Draft
          break
        case 'failure':
          current.failure = message(String(data.code), typeof data.message === 'string' ? data.message : undefined)
          current.status = 'failed'
          break
        case 'done':
          current.status = 'complete'
          if (current.draft) showDraft(current.draft)
          break
      }
    })
    if (current.status === 'streaming') {
      current.status = 'failed'
      current.failure = message('AI_INVALID_STREAM')
    }
  } catch (error) {
    if (!session.aborted && current.status === 'streaming') {
      current.status = request.signal.aborted ? 'stopped' : 'failed'
      if (current.status === 'failed') current.failure = explain(error)
    }
  } finally {
    if (!session.aborted && connection === request) streaming.value = false
  }
}
function stop() {
  const current = turns.value.at(-1)
  if (current?.status === 'streaming') current.status = 'stopped'
  connection?.abort()
}
function index() {
  const file = pdfs.value.find(value => String(fileKey(value)) === String(sourceAsset.value))
  void act(async signal => {
    const body = file ? { kind: 'pdf', sourceId: file.assetId, version: file.version, objectId: point.value || undefined }
      : { kind: 'plan', objectId: point.value || undefined }
    const result = await api.json<Schema['AssistantKnowledgeIndexResult']>('/assistant/knowledge/index', { method: 'POST', signal, body })
    knowledge.value = await api.json<Schema['AssistantKnowledgeStatus']>('/assistant/knowledge', { signal })
    status.value = result.written ? t('知识索引已更新。', 'Knowledge index updated.') : t('所选资料已是最新索引。', 'The selected source index is current.')
  })
}
function showDraft(value: Draft) {
  draft.value = value; preview.value = undefined; selectedEntry.value = undefined; review.value = undefined; confirmations.value = []
}
function showReview(value: Entry) {
  selectedEntry.value = value; draft.value = undefined; preview.value = undefined; review.value = undefined; confirmations.value = []
}
function validate() {
  const value = draft.value
  if (!value) return
  void act(async signal => {
    const result = await api.json<Review>('/assistant/blueprints/preview', { method: 'POST', signal, body: value })
    if (String(draft.value?.blueprintId) === String(value.blueprintId)) preview.value = result
  })
}
function submit() {
  const value = draft.value
  if (!value || preview.value?.state !== 'dryRunPassed') return
  void act(async signal => {
    await api.json('/assistant/blueprints', { method: 'POST', signal, body: value })
    await reloadQueue(signal)
    const saved = pending.value.find(entry => String(entry.draft.blueprintId) === String(value.blueprintId))
    if (saved) showReview(saved)
    status.value = t('已提交给独立工程复核人。', 'Submitted for independent project review.')
  })
}
function inspect() {
  const value = selectedEntry.value
  if (!value || value.state !== 'dryRunPassed') return
  void act(async signal => {
    const found = await api.json<Review>('/assistant/blueprints/{blueprintId}/review', {
      params: { blueprintId: value.draft.blueprintId }, signal,
    })
    if (String(selectedEntry.value?.draft.blueprintId) === String(value.draft.blueprintId)) review.value = found
    confirmations.value = []
  })
}
function approve() {
  const value = selectedEntry.value
  if (!value || !canApprove.value) return
  void act(async signal => {
    await api.json('/assistant/blueprints/{blueprintId}/approval', { method: 'POST', signal,
      params: { blueprintId: value.draft.blueprintId },
      body: { version: value.draft.version, resolvedConfirmations: confirmations.value },
      idempotencyKey: 'Approve-' + value.draft.blueprintId })
    await reloadQueue(signal)
    const next = pending.value.find(entry => String(entry.draft.blueprintId) === String(value.draft.blueprintId))
    if (next) showReview(next)
    status.value = t('蓝图已审批，场景草稿已保存。', 'Blueprint approved and draft scene saved.')
  })
}
function openSource(source: Source) {
  if (source.kind === 'pdf' && source.version) {
    const link = document.createElement('a')
    link.href = api.assetUrl({ assetId: source.sourceId, version: source.version }) + (source.page ? '#page=' + source.page : '')
    link.target = '_blank'; link.rel = 'noopener noreferrer'; link.click()
    return
  }
  void router.push(source.kind === 'plan'
    ? { path: '/knowledge/graph', query: { planId: source.sourceId } }
    : { path: '/iot/signal-lab', query: { pointId: source.sourceId } })
}
</script>

<template>
  <div class="assistant-panel" data-testid="assistant-panel">
    <ElAlert v-if="fault" :title="fault" type="error" show-icon @close="fault = ''" />
    <ElAlert v-if="status" :title="status" type="success" show-icon @close="status = ''" />
    <div class="assistant-grid">
      <ElCard shadow="never">
        <template #header>
          <div class="assistant-actions"><h2>{{ t('工程对话', 'Project chat') }}</h2><ElTag>{{ project.currentProjectId }}</ElTag></div>
        </template>
        <div class="assistant-log" aria-live="polite" data-testid="assistant-conversation">
          <ElEmpty v-if="!turns.length" :description="t('查询测点、检索预案或生成工程蓝图。', 'Query observations, find plans, or draft a blueprint.')" :image-size="48" />
          <article v-for="turn in turns" :key="turn.id">
            <p class="assistant-user">{{ turn.question }}</p>
            <div class="assistant-reply">
              <div class="assistant-actions">
                <ElTag size="small">{{ modelName(turn.provider) }} · {{ turn.model }}</ElTag>
                <small v-if="turn.status === 'streaming'" role="status">{{ t('正在接收模型响应…', 'Receiving model response…') }}</small>
                <small v-else-if="turn.status === 'stopped'">{{ t('已停止接收。', 'Response stopped.') }}</small>
              </div>
              <p v-if="turn.answer" class="answer-text" data-testid="assistant-answer">{{ turn.answer }}</p>
              <p v-if="turn.failure" role="alert">{{ turn.failure }}</p>
              <ElButton v-if="turn.status === 'failed' || turn.status === 'stopped'" :disabled="streaming" @click="send(turn)">{{ t('重试', 'Retry') }}</ElButton>
              <div class="assistant-buttons">
                <ElButton v-for="source in turn.sources" :key="source.number" link type="primary" data-testid="assistant-citation" @click="cited = source">
                  [{{ source.number }}] {{ source.title }}<span v-if="source.page"> · {{ t('第', 'page') }} {{ source.page }} {{ t('页', '') }}</span>
                </ElButton>
                <ElButton v-if="turn.draft && turn.status === 'complete'" link type="primary" @click="showDraft(turn.draft)">{{ t('打开蓝图', 'Open blueprint') }}</ElButton>
              </div>
            </div>
          </article>
        </div>
        <div class="assistant-buttons">
          <ElButton size="small" @click="setPrompt('observations',t('查询所选测点的最新读数及时间。','Report the latest value and time for the selected point.'))">{{ t('查询测点', 'Query point') }}</ElButton>
          <ElButton size="small" @click="setPrompt('knowledge',t('检索预案中的疏散与集合要求。','Find the evacuation and assembly steps in the plan.'))">{{ t('检索预案', 'Find plans') }}</ElButton>
          <ElButton size="small" :disabled="!editor" @click="setPrompt('blueprint',t('基于已发布场景生成工程监测蓝图。','Draft a monitoring blueprint using the published scene.'))">{{ t('生成蓝图', 'Draft blueprint') }}</ElButton>
        </div>
        <ElForm label-position="top" @submit.prevent="send()">
          <ElFormItem :label="t('问题', 'Question')">
            <ElInput v-model="question" type="textarea" :rows="3" :maxlength="1500" :aria-label="t('问题', 'Question')" data-testid="assistant-question" />
          </ElFormItem>
          <div class="assistant-actions">
            <ElSelect v-model="focus" data-testid="assistant-focus" :aria-label="t('对话用途', 'Conversation purpose')">
              <ElOption value="chat" :label="t('工程对话', 'Project chat')" />
              <ElOption value="observations" :label="t('测点数据', 'Observations')" />
              <ElOption value="knowledge" :label="t('知识检索', 'Knowledge search')" />
              <ElOption value="blueprint" :label="t('生成蓝图', 'Draft blueprint')" :disabled="!editor" />
            </ElSelect>
            <ElButton v-if="streaming" @click="stop">{{ t('停止接收', 'Stop response') }}</ElButton>
            <ElButton v-else type="primary" native-type="submit" data-testid="assistant-send" :disabled="!ready || !question.trim()">{{ t('发送', 'Send') }}</ElButton>
          </div>
        </ElForm>
        <section v-if="chosen" class="assistant-blueprint" data-testid="assistant-blueprint">
          <div class="assistant-actions"><h3>TwinBlueprint</h3>
            <ElTag :type="selectedEntry?.state === 'committed' ? 'success' : 'info'">{{ selectedEntry?.state === 'committed' ? t('已审批', 'Approved')
              : selectedEntry ? t('待独立复核', 'Awaiting review') : t('草稿', 'Draft') }}</ElTag>
          </div>
          <p>{{ chosen.intentSummary }}</p>
          <BlueprintDagCanvas :draft="chosen" :graph="review?.resourceGraph ?? preview?.resourceGraph" />
          <ElAlert v-if="preview?.state === 'blocked'" type="warning" :title="t('预检存在阻断项。', 'Validation found blocking issues.')" />
          <ul v-if="preview?.pendingConfirmations.length">
            <li v-for="item in preview.pendingConfirmations" :key="item">{{ item }}</li>
          </ul>
          <div class="assistant-buttons" v-if="draft">
            <ElButton :disabled="!editor" :loading="busy" data-testid="assistant-preview" @click="validate">{{ t('预检蓝图', 'Validate blueprint') }}</ElButton>
            <ElButton type="primary" :disabled="preview?.state !== 'dryRunPassed'" :loading="busy" data-testid="assistant-submit" @click="submit">{{ t('提交人工审批', 'Submit for human review') }}</ElButton>
          </div>
          <template v-if="selectedEntry?.state === 'dryRunPassed'">
            <p>{{ t('草拟人', 'Submitted by') }} · {{ selectedEntry.createdBy }}</p>
            <ElButton :disabled="!reviewer" :loading="busy" data-testid="assistant-review" @click="inspect">{{ t('打开复核', 'Inspect for review') }}</ElButton>
            <p v-if="review && !review.reviewAction?.allowed">{{ t('需要由草拟人以外的授权岗位复核。', 'An authorized reviewer other than the drafter is required.') }}</p>
            <div v-if="review?.reviewAction?.allowed" class="assistant-checks">
              <ElCheckbox v-for="item in checks" :key="item" :model-value="confirmations.includes(item)"
                @change="state => confirmations = state ? [...confirmations, item] : confirmations.filter(value => value !== item)">{{ item }}</ElCheckbox>
              <ElButton type="primary" :disabled="!canApprove" :loading="busy" data-testid="assistant-approve" @click="approve">{{ t('审批蓝图', 'Approve blueprint') }}</ElButton>
            </div>
          </template>
        </section>
      </ElCard>
      <ElCard shadow="never">
        <template #header><h2>{{ t('本轮来源与权限', 'Sources and permissions') }}</h2></template>
        <ElForm label-position="top">
          <ElFormItem :label="t('模型', 'Model')">
            <ElSelect v-model="provider" :aria-label="t('模型', 'Model')" data-testid="assistant-model" :disabled="streaming">
              <ElOption v-for="row in models" :key="String(row.provider)" :value="String(row.provider)"
                :label="modelName(row.provider) + (row.configured && row.enabled ? '' : t(' · 不可用', ' · unavailable'))" />
            </ElSelect>
          </ElFormItem>
          <div class="assistant-actions"><ElTag :type="ready ? 'success' : 'info'">{{ ready ? t('已配置', 'Configured') : t('模型暂不可用', 'Model unavailable') }}</ElTag>
            <ElButton link type="primary" @click="router.push('/settings/ai-models')">{{ t('模型接入', 'Model providers') }}</ElButton></div>
          <ElFormItem :label="t('工程对象', 'Project object')">
            <ElSelect v-model="point" clearable filterable :aria-label="t('工程对象', 'Project object')" data-testid="assistant-object" :disabled="streaming">
              <ElOption v-for="row in objects" :key="String(row.objectId)" :value="String(row.objectId)" :label="row.name + ' · ' + row.objectId" />
            </ElSelect>
          </ElFormItem>
          <div class="assistant-actions"><strong>{{ t('工程知识库', 'Project knowledge base') }}</strong><ElTag data-testid="assistant-index-count">{{ knowledge?.indexedSources ?? 0 }} {{ t('份已索引', 'indexed') }}</ElTag></div>
          <ElFormItem v-if="editor" :label="t('知识资料', 'Knowledge source')">
            <ElSelect v-model="sourceAsset" :aria-label="t('知识资料', 'Knowledge source')" data-testid="assistant-source">
              <ElOption value="" :label="t('工程预案', 'Project plans')" />
              <ElOption v-for="file in pdfs" :key="fileKey(file)" :value="fileKey(file)" :label="(file.fileName || file.assetId) + ' · ' + file.version" />
            </ElSelect>
          </ElFormItem>
          <ElButton v-if="editor" :loading="busy" data-testid="assistant-index" @click="index">{{ t('更新知识索引', 'Update knowledge index') }}</ElButton>
        </ElForm>
        <section v-if="cited" class="assistant-blueprint" data-testid="assistant-source-detail">
          <div class="assistant-actions"><h3>{{ cited.title }}</h3><ElButton link @click="cited = undefined">{{ t('关闭', 'Close') }}</ElButton></div>
          <p>{{ cited.page ? t('第', 'Page') + ' ' + cited.page + t(' 页', '') : cited.section }}</p>
          <p class="answer-text">{{ cited.excerpt }}</p>
          <ElButton link type="primary" @click="openSource(cited)">{{ t('打开来源', 'Open source') }}</ElButton>
        </section>
        <section v-if="pending.length" class="assistant-blueprint">
          <div class="assistant-actions"><h3>{{ t('工程蓝图', 'Project blueprints') }}</h3><ElButton link :loading="busy" @click="act(reloadQueue)">{{ t('刷新', 'Refresh') }}</ElButton></div>
          <ul class="assistant-queue">
            <li v-for="entry in pending" :key="String(entry.draft.blueprintId)">
              <ElButton link type="primary" data-testid="assistant-queue-entry" @click="showReview(entry)">{{ entry.draft.intentSummary }}</ElButton>
              <small>{{ entry.state === 'committed' ? t('已审批', 'Approved') : t('待复核', 'Awaiting review') }} · {{ entry.createdBy }}</small>
            </li>
          </ul>
        </section>
      </ElCard>
    </div>
  </div>
</template>

<style scoped>
.assistant-panel { display: grid; gap: 0.7rem; }
.assistant-grid { display: grid; grid-template-columns: minmax(0, 1.6fr) minmax(0, 1fr); align-items: start; gap: 0.8rem; }
.assistant-actions,.assistant-buttons { display: flex; flex-wrap: wrap; align-items: center; gap: 0.4rem; }
.assistant-actions { justify-content: space-between; }
.assistant-actions h2,.assistant-actions h3 { margin: 0; font-size: 1rem; }
.assistant-actions .el-select { max-width: 15rem; }
.assistant-log { max-height: 31rem; min-height: 12rem; overflow: auto; border: 1px solid var(--line); border-radius: 7px; padding: 0.7rem; }
.assistant-user { width: fit-content; max-width: 95%; margin-inline-start: auto; border-radius: 6px; border: 1px solid var(--line); padding: 0.5rem; }
.assistant-reply { border-radius: 6px; padding: 0.5rem; }
.assistant-log + .assistant-buttons { margin-block: 0.6rem; }
.answer-text { white-space: pre-wrap; overflow-wrap: anywhere; }
.assistant-blueprint { margin-block-start: 0.75rem; border-top: 1px solid var(--line); padding-block-start: 0.6rem; }
.assistant-queue { list-style: none; margin: 0; padding: 0; }
.assistant-queue li { display: grid; justify-items: start; overflow-wrap: anywhere; padding: 0.35rem 0; }
.assistant-queue :deep(.el-button > span) { white-space: normal; text-align: left; }
.assistant-checks { display: grid; gap: 0.4rem; align-items: start; justify-items: start; }
.assistant-checks :deep(.el-checkbox) { white-space: normal; min-height: 32px; height: auto; }
@media (max-width: 980px) { .assistant-grid { grid-template-columns: minmax(0, 1fr); } }
</style>
