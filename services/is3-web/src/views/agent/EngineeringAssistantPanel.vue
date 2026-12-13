<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElAlert, ElButton, ElCard, ElCheckbox, ElEmpty, ElForm, ElFormItem, ElInput, ElOption, ElSelect, ElTag } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components, operations } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { projectSceneProfile } from '../scenes/sceneProfiles'
import { asksAboutScenes, inferFocus, type Focus } from './assistantIntent'
import BlueprintDagCanvas from './BlueprintDagCanvas.vue'

type Schema = components['schemas']
type Model = Schema['AssistantModel']
type Draft = Schema['TwinBlueprint']
type Review = operations['dryRunBlueprint']['responses'][200]['content']['application/json']
type Entry = Schema['AssistantBlueprintEntry']
type Source = { kind: 'plan' | 'pdf' | 'observation'; sourceId: string; title: string; number: number; version?: string;
  section?: string; page?: number; excerpt?: string; objectId?: string }
type Chat = { id: string; provider: string; model: string; question: string; objectId?: string; focus: Focus; answer: string;
  status: 'streaming' | 'complete' | 'failed' | 'stopped'; sources: Source[]; tools: string[]; failure?: string; sceneMismatch?: boolean; draft?: Draft }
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
const mode = ref<Focus | 'auto'>('auto')
const question = ref('')
const busy = ref(false)
const streaming = ref(false)
const fault = ref('')
const status = ref('')
const editor = computed(() => ['operator', 'project_admin', 'iot_engineer'].includes(auth.session?.role ?? ''))
const focus = computed<Focus>(() => mode.value === 'auto' ? (editor.value ? inferFocus(question.value) : 'chat') : mode.value)
const publishedCount = ref<number>()
const sceneCheck = ref(0)
const checkingScenes = ref(false)
const compositeOnly = computed(() => project.setupState?.generation !== 0
  && projectSceneProfile(project).studioMode === 'composite-model-studio')
const canGenerate = computed(() => editor.value && !checkingScenes.value && (publishedCount.value ?? 0) > 0)
const reviewer = computed(() => ['project_admin', 'iot_engineer'].includes(auth.session?.role ?? ''))
const selectedModel = computed(() => models.value.find(value => String(value.provider) === String(provider.value)))
const ready = computed(() => selectedModel.value?.configured === true && selectedModel.value?.enabled === true)
const chosen = computed(() => selectedEntry.value?.draft ?? draft.value)
const conversation = ref<HTMLElement>()
const plan = ref<HTMLElement>()
let followOutput = true

function rememberPosition() {
  const log = conversation.value
  if (log) followOutput = log.scrollHeight - log.scrollTop - log.clientHeight < 28
}

// 用户向上翻阅时，流式回答不抢走当前阅读位置。
watch([() => turns.value.at(-1)?.id, () => turns.value.at(-1)?.answer, () => turns.value.at(-1)?.status], () => {
  const log = conversation.value
  if (log && followOutput && !chosen.value) log.scrollTop = log.scrollHeight
}, { flush: 'post' })

function revealPlan() {
  const log = conversation.value
  if (log && plan.value) log.scrollTop += plan.value.getBoundingClientRect().top - log.getBoundingClientRect().top - 10
}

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
  AI_PUBLISHED_SCENE_REQUIRED: ['当前没有可用的已发布场景。请重新检查场景。', 'There is no published scene available. Check the scenes again.'],
  AI_BLUEPRINT_INVALID: ['模型没有生成有效蓝图，请重新生成。', 'The generated blueprint was invalid. Try again.'],
  AI_BLUEPRINT_BLOCKED: ['蓝图仍有待解决的预检项。', 'Resolve the blueprint validation issues.'],
  AI_PROTOCOL_REJECTED: ['模型服务拒绝了本次请求参数。', 'The provider rejected the request parameters.'],
  AI_RATE_LIMIT: ['模型服务已达到调用限额。', 'The provider rate limit was reached.'],
  AI_BUSY: ['请求较多，请稍后重试。', 'The assistant is busy. Try again shortly.'],
  FORBIDDEN_SCOPE: ['当前岗位或工程范围不允许此操作。', 'Your role or project scope does not allow this action.'],
  INVALID_AI_ENDPOINT: ['请联系管理员，在“系统管理 → AI 模型配置”核对模型服务地址。', 'Ask an administrator to check the service address under System → AI Models.'],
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
  cited.value = undefined; point.value = ''; sourceAsset.value = ''; provider.value = ''; mode.value = 'auto'; question.value = ''
  draft.value = undefined; preview.value = undefined; selectedEntry.value = undefined; review.value = undefined; confirmations.value = []
  busy.value = false; streaming.value = false; fault.value = ''; status.value = ''
  if (sessionKey.value) refresh()
}, { immediate: true })
onBeforeUnmount(() => { life.abort(); connection?.abort() })

watch([focus, sessionKey, sceneCheck], async ([mode, session], _, cleanup) => {
  publishedCount.value = undefined
  checkingScenes.value = false
  if (mode !== 'blueprint' || !session || !editor.value) return
  const request = new AbortController()
  cleanup(() => request.abort())
  checkingScenes.value = true
  try {
    const list = await api.json<Schema['SceneVersionEntry'][]>('/scenes', { signal: request.signal })
    if (!request.signal.aborted) publishedCount.value = list.filter(row => row.state === 'published').length
  } catch {
    if (!request.signal.aborted) publishedCount.value = undefined
  } finally {
    if (!request.signal.aborted) checkingScenes.value = false
  }
}, { flush: 'sync' })

function setPrompt(intent: Focus, text: string) {
  mode.value = intent
  if (intent !== 'blueprint' || !question.value.trim()) question.value = text
}
async function send(retry?: Chat) {
  const prompt = (retry?.question ?? question.value).trim()
  const intent = retry?.focus ?? focus.value
  const contextObject = retry ? retry.objectId : point.value || undefined
  const model = retry ? models.value.find(value => String(value.provider) === String(retry.provider)) : selectedModel.value
  if (!prompt || !model?.configured || !model.enabled || busy.value || streaming.value || (intent === 'blueprint' && (!editor.value || (!retry && !canGenerate.value)))) return
  const history = turns.value.filter(turn => turn.status === 'complete' && turn.focus === intent && turn.objectId === contextObject)
    .slice(-3).flatMap(turn => [{ role: 'user', content: turn.question }, { role: 'assistant', content: turn.answer.slice(0, 1800) }])
    .filter(turn => turn.content.trim())
  connection?.abort()
  const request = new AbortController()
  connection = request
  const session = life.signal
  fault.value = ''; status.value = ''; cited.value = undefined
  // 新一轮查询不沿用旧方案的提交按钮，历史回复仍可重新打开该方案。
  followOutput = true
  showDraft(undefined)
  if (!retry) question.value = ''
  if (turns.value.length >= 16) turns.value.shift()
  turns.value.push({ id: crypto.randomUUID(), provider: model.provider, model: model.model, question: prompt,
    objectId: contextObject, focus: intent, answer: '', status: 'streaming', sources: [], tools: [] })
  const current = turns.value[turns.value.length - 1]
  function fail(code: string, detail?: string) {
    current.status = 'failed'
    current.sceneMismatch = code === 'AI_PUBLISHED_SCENE_REQUIRED'
    if (current.sceneMismatch && contextObject) {
      current.failure = t('可用场景中没有找到所选对象。请更换“工程对象”。如果想按整个工程生成，先清空该选项，再点“发送”。',
        'No eligible scene matched this object. Choose another project object, or clear the selection and send again for the whole project.')
    } else if (intent === 'blueprint' && code === 'FORBIDDEN_SCOPE') {
      current.failure = t('生成蓝图需要整个工程的权限。请联系工程与数据管理员核对授权范围。', 'Blueprints require project-wide access. Ask your project administrator to check your permissions.')
    } else {
      current.failure = message(code, detail)
    }
    if (current.sceneMismatch) {
      if (!question.value) question.value = prompt
      sceneCheck.value++
    }
  }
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
          fail(String(data.code), typeof data.message === 'string' ? data.message : undefined)
          break
        case 'done':
          if (current.status !== 'streaming') break
          current.status = 'complete'
          if (current.draft) showDraft(current.draft, followOutput)
          break
      }
    })
    if (current.status === 'streaming') {
      current.status = 'failed'
      current.failure = message('AI_INVALID_STREAM')
    }
  } catch (error) {
    if (!session.aborted && current.status === 'streaming') {
      if (request.signal.aborted) current.status = 'stopped'
      else if (error instanceof PlatformError) fail(error.code, error.message)
      else fail('UNAVAILABLE')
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
function showDraft(value: Draft | undefined, reveal = true) {
  draft.value = value; preview.value = undefined; selectedEntry.value = undefined; review.value = undefined; confirmations.value = []
  if (value && reveal) void nextTick(revealPlan)
}
function showReview(value: Entry) {
  selectedEntry.value = value; draft.value = undefined; preview.value = undefined; review.value = undefined; confirmations.value = []
  void nextTick(revealPlan)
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
      <ElCard class="assistant-chat" shadow="never">
        <template #header>
          <div class="assistant-actions"><h2>{{ t('工程对话', 'Project chat') }}</h2><ElTag>{{ project.currentProjectId }}</ElTag></div>
        </template>
        <p class="blueprint-intro">{{ t('蓝图是一份待审核的场景配置方案。它列出要用的对象、图层和数据。审批后保存为草稿，不会替换正在使用的场景。',
          'A blueprint lists the objects, layers and data for a scene. Approval saves a draft and leaves the live scene unchanged.') }}</p>
        <div ref="conversation" class="assistant-log" aria-live="polite" @scroll="rememberPosition" data-testid="assistant-conversation">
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
              <ElButton v-if="!turn.sceneMismatch && (turn.status === 'failed' || turn.status === 'stopped')" :disabled="streaming" @click="send(turn)">{{ t('重试', 'Retry') }}</ElButton>
              <div class="assistant-buttons">
                <ElButton v-for="source in turn.sources" :key="source.number" link type="primary" data-testid="assistant-citation" @click="cited = source">
                  [{{ source.number }}] {{ source.title }}<span v-if="source.page"> · {{ t('第', 'page') }} {{ source.page }} {{ t('页', '') }}</span>
                </ElButton>
                <ElButton v-if="turn.draft && turn.status === 'complete'" link type="primary" @click="showDraft(turn.draft)">{{ t('打开蓝图', 'Open blueprint') }}</ElButton>
              </div>
            </div>
          </article>
          <section v-if="chosen" ref="plan" class="assistant-blueprint" data-testid="assistant-blueprint">
            <div class="assistant-actions"><h3>{{ t('场景配置方案', 'Scene configuration') }}</h3>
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
        </div>
        <div class="assistant-buttons">
          <ElButton size="small" @click="setPrompt('observations',t('查询所选测点的最新读数及时间。','Report the latest value and time for the selected point.'))">{{ t('查询测点', 'Query point') }}</ElButton>
          <ElButton size="small" @click="setPrompt('knowledge',t('检索预案中的疏散与集合要求。','Find the evacuation and assembly steps in the plan.'))">{{ t('检索预案', 'Find plans') }}</ElButton>
          <ElButton size="small" :disabled="!editor" @click="setPrompt('blueprint',t('基于已发布场景生成工程监测蓝图。','Draft a monitoring blueprint using the published scene.'))">{{ t('生成蓝图', 'Draft blueprint') }}</ElButton>
        </div>
        <p v-if="!editor" class="blueprint-intro">{{ t('当前岗位可以查询。生成蓝图请切换至业务运行员、工程与数据管理员或物联接入工程师。',
          'Switch to Operator, Project & Data Manager or IoT Engineer to draft a blueprint.') }}</p>
        <section v-else-if="focus === 'blueprint'" class="blueprint-guide" role="status" data-testid="assistant-scene-guide">
          <p v-if="checkingScenes">{{ t('正在检查已发布场景…', 'Checking published scenes…') }}</p>
          <p v-else-if="publishedCount === undefined">{{ t('暂时无法读取场景列表，请重新检查。', 'Could not load the scenes. Check again.') }}</p>
          <p v-else-if="publishedCount">{{ t(`可用的已发布场景版本有 ${publishedCount} 个。写明想查看的对象和数据，点“发送”。生成后先预检，再交给另一位有权限的同事审批。`,
            `Published scene versions available: ${publishedCount}. Describe the objects and data, send, validate the draft and ask a different authorized colleague to review.`) }}</p>
          <p v-else-if="compositeOnly">{{ t('当前工程没有可用于生成蓝图的已发布场景。组合模型可以在驾驶舱查看，但这里没有单独发布的场景。可先用香港沙田防洪示范项目练习。',
            'No published scene is available for a blueprint. This project displays a composite model in the cockpit. Try the Sha Tin flood demo first.') }}</p>
          <p v-else>{{ t('请由工程与数据管理员在“数字孪生 → 场景视图配置”保存并发布场景，再回到这里生成蓝图。',
            'Ask a project administrator to save and publish a scene under Digital Twin → Scene Views, then return here.') }}</p>
          <div class="assistant-buttons">
            <ElButton v-if="publishedCount === 0 && !compositeOnly && auth.session?.role === 'project_admin'" link type="primary"
              @click="router.push('/scenes/studio')">{{ t('前往场景视图配置', 'Open Scene Views') }}</ElButton>
            <ElButton v-if="!checkingScenes && !publishedCount && (!compositeOnly || publishedCount === undefined)" link type="primary"
              @click="sceneCheck++">{{ t('重新检查', 'Check again') }}</ElButton>
            <a href="/help/index.html#blueprint-dag" target="_blank" rel="noopener">{{ t('查看蓝图示例', 'View blueprint example') }}</a>
          </div>
        </section>
        <ElForm label-position="top" @submit.prevent="send()">
          <ElFormItem :label="t('问题', 'Question')">
            <ElInput v-model="question" type="textarea" :rows="3" :maxlength="1500" :aria-label="t('问题', 'Question')" data-testid="assistant-question" />
          </ElFormItem>
          <div class="assistant-actions">
            <ElSelect v-model="mode" data-testid="assistant-focus" :aria-label="t('对话用途', 'Conversation purpose')">
              <ElOption value="auto" :label="t('自动识别', 'Auto')" />
              <ElOption value="chat" :label="t('工程对话', 'Project chat')" />
              <ElOption value="observations" :label="t('测点数据', 'Observations')" />
              <ElOption value="knowledge" :label="t('知识检索', 'Knowledge search')" />
              <ElOption value="blueprint" :label="t('生成蓝图', 'Draft blueprint')" :disabled="!editor" />
            </ElSelect>
            <div v-if="mode === 'auto' && focus === 'blueprint'" class="assistant-buttons assistant-intent" role="status" data-testid="assistant-intent">
              {{ t('将生成蓝图，不会自动提交。', 'Will draft a blueprint without submitting it.') }}
              <ElButton link type="primary" native-type="button" @click="mode = 'chat'">{{ t('仅查询', 'Query only') }}</ElButton>
            </div>
            <small v-else-if="focus === 'chat' && asksAboutScenes(question)" class="assistant-intent" role="status" data-testid="assistant-intent">
              {{ t('查询已发布场景，不生成蓝图。', 'Read published scenes without drafting.') }}
            </small>
            <ElButton v-if="streaming" @click="stop">{{ t('停止接收', 'Stop response') }}</ElButton>
            <ElButton v-else type="primary" native-type="submit" data-testid="assistant-send" :disabled="busy || !ready || !question.trim() || (focus === 'blueprint' && !canGenerate)">{{ t('发送', 'Send') }}</ElButton>
          </div>
        </ElForm>
      </ElCard>
      <aside class="assistant-sources">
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
      </aside>
    </div>
  </div>
</template>

<style scoped>
.assistant-panel { display: flex; flex-direction: column; min-width: 0; min-height: 0; gap: 0.7rem; }
.assistant-chat { display: flex; flex-direction: column; align-self: stretch; }
.assistant-chat :deep(.el-card__body) { display: flex; flex-direction: column; flex: 1 0 auto; }
.assistant-chat :deep(.el-textarea__inner) { max-height: 20dvh; }
.assistant-sources { align-self: stretch; contain: size; overflow: auto; }
.assistant-grid { display: grid; flex: 1 0 auto; grid-template-columns: minmax(0, 1.6fr) minmax(0, 1fr); align-items: start; gap: 0.8rem; }
.assistant-actions,.assistant-buttons { display: flex; flex-wrap: wrap; align-items: center; gap: 0.4rem; }
.assistant-actions { justify-content: space-between; }
.assistant-actions h2,.assistant-actions h3 { margin: 0; font-size: 1rem; }
.assistant-actions .el-select { max-width: 12rem; }
.assistant-intent { color: var(--el-text-color-regular); font-size: 0.88rem; }
.blueprint-intro, .blueprint-guide { margin: 0 0 0.75rem; line-height: 1.6; }
.blueprint-guide { background: var(--el-color-primary-light-9); padding: 0.75rem; border-radius: 6px; }
.blueprint-guide p { margin: 0 0 0.38rem; }
.blueprint-guide a { color: var(--el-color-primary); text-decoration: underline; }
.assistant-log :deep(.el-empty) { height: 100%; padding-block: 0; }
.assistant-log { flex: 1 0 8rem; min-height: 8rem; contain: size; overflow: auto; overflow-wrap: anywhere; overscroll-behavior: contain; border: 1px solid var(--line); border-radius: 7px; padding: 0.7rem; }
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
@media (max-height: 850px) {
  .assistant-chat :deep(.el-card__header), .assistant-chat :deep(.el-card__body) { padding-block: 0.65rem; }
  .assistant-chat :deep(.el-form-item) { margin-bottom: 0.55rem; }
  .blueprint-intro, .blueprint-guide { margin-bottom: 0.5rem; }
  .blueprint-guide { padding-block: 0.4rem; }
  .assistant-log + .assistant-buttons { margin-block: 0.4rem; }
}
@media (max-width: 980px) {
  .assistant-grid { display: flex; flex-direction: column; flex: 1; min-height: 0; }
  .assistant-chat { flex: none; min-height: 100%; }
  .assistant-sources { flex: none; contain: none; overflow: visible; }
}
@media (max-width: 640px) {
  .assistant-chat :deep(.el-card__header), .assistant-chat :deep(.el-card__body) { padding: 0.55rem; }
  .assistant-chat :deep(.el-button + .el-button) { margin-inline-start: 0; }
  .assistant-chat :deep(.el-form-item__label) { margin-bottom: 0.2rem; }
  .assistant-chat :deep(.el-textarea__inner) { height: 3.75rem; }
  .assistant-chat .blueprint-intro, .blueprint-guide { font-size: 0.8125rem; line-height: 1.4; }
  .assistant-intent { order: -1; flex-basis: 100%; }
}
</style>
