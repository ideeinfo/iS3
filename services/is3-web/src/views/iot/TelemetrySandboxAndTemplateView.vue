<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import RegisteredChannelSampling from './RegisteredChannelSampling.vue'
import { ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components, operations } from '../../generated/platform.openapi'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import DataTemplateBar from '../../components/DataTemplateBar.vue'
import { useWorkbench } from '../../workbench/context'
import { useClientList } from '../../workbench/useClientList'
import { isMonitorPoint } from '../data/registrySource'
import { expectedTrial, matchingSample, matchStoredRows, parseFrameFile, queryWindow, validTemplate,
  type TrialOutcome } from './telemetryTrial'

type Observation = components['schemas']['Observation']
type Ingest = operations['ingestObservation']['responses'][200]['content']['application/json']
type Preview = operations['previewTelemetry']['responses'][200]['content']['application/json']
type Activation = operations['activateBindings']['responses'][201]['content']['application/json']
type Activity = 'preview' | 'activate' | 'replay'
type Issue = { key: 'authorization' | 'missingSession' | 'service' | 'request' | 'mismatch'; code?: string }
type ListedObject = components['schemas']['ListedObject']
type RawFrame = components['schemas']['Raw']
type Workspace = components['schemas']['IotTwinWorkspace']
type ActiveBinding = Workspace['channelBindings'][number] & { bimElementId?: string }
type Product = Workspace['products'][number]
const bindingKey = (row: { deviceId: string; channelCode: string }) => JSON.stringify([row.deviceId, row.channelCode])
const productKey = (product: Product) => JSON.stringify([product.productId, product.version])
const { api, auth, bearer, project, north, sampling, t, locale } = useWorkbench()
const route = useRoute()
const registeredAvailable = computed(() => auth.session?.iotDirectoryAvailable === true)
const replayAvailable = computed(() => auth.session?.telemetryReplayAvailable === true)
const registeredMode = computed(() => registeredAvailable.value
  && (route.query.registered === '1' || typeof route.query.channelId === 'string'))
const trial = computed(() => project.setup?.iot?.trial)
const trialFrames = computed(() => trial.value?.messages ?? [])
const trialBindings = computed(() => trial.value?.bindings ?? [])
const trialTemplate = computed(() => trial.value?.template)
const expectations = computed(() => trial.value
  ? expectedTrial(trial.value.template, trial.value.bindings, trial.value.messages) : undefined)
const trialFingerprint = computed(() => trial.value ? JSON.stringify([project.setupState?.currentVersion, trial.value]) : '')
const accountScope = computed(() => JSON.stringify([auth.session?.accountId, auth.session?.projectId]))
const activity = ref<Activity | null>(null)
const issue = ref<Issue | null>(null)
const preview = ref<Preview | null>(null)
const trialState = computed(() => sampling.value?.fingerprint === trialFingerprint.value ? sampling.value : undefined)
const receipts = computed(() => trialState.value?.receipts ?? [])
const trialVerified = computed(() => trialState.value?.verified ?? false)
let activeRequest: AbortController | undefined

// 主界面：已激活设备通道绑定管理表
const activeBindings = ref<ActiveBinding[]>([])
const registeredProducts = ref<Product[]>([])
const productState = ref<'loading' | 'error' | 'ready'>('loading')
const trialProduct = computed(() => {
  const setup = project.setup?.iot
  const expected = trialTemplate.value
  if (!setup || !expected) return
  const products = registeredProducts.value.filter(product => {
    if (!trialBindings.value.every(binding => {
      const channel = setup.channels?.find(item => item.channel === binding.channel)
      return product.productId === (channel?.productId ?? setup.productId)
        && (!channel || channel.productVersion === product.version)
    })) return false
    const rule = product.template
    return rule.templateId === expected.templateId && rule.version === expected.version
      && rule.field === expected.field && rule.factor === expected.factor && rule.offset === expected.offset
      && rule.sourceUnit === expected.sourceUnit && rule.targetUnit === expected.targetUnit && rule.timeField === expected.timeField
  })
  return products.length === 1 ? products[0] : undefined
})
const bindingsLoading = ref(false)
const bindingsList = useClientList(activeBindings, {
  text: row => [row.deviceId, row.channelCode, row.pointId, row.productId, row.bimElementId, row.templateId],
  sortFields: {
    deviceId: row => row.deviceId,
    pointId: row => row.pointId,
    productId: row => row.productId ?? '',
  },
})
const {
  query: bindingsQuery,
  page: bindingsPage,
  pageSize: bindingsPageSize,
  total: bindingsTotal,
  items: pagedBindings,
} = bindingsList

// 弹窗：自定义设备试采标定与 NDJSON / CSV 报文导入
const sandboxOpen = ref(false)
const points = ref<ListedObject[]>([])
const pointsState = ref<'loading' | 'error' | 'ready'>('loading')
function emptyForm() {
  return {
    deviceId: '', channel: '', pointId: '', productKey: '',
  }
}
const genericForm = ref(emptyForm())
const genericFrames = ref<RawFrame[]>([])
const genericPreview = ref<Preview | null>(null)
const genericActivation = ref<Activation | null>(null)
const genericReceipts = ref<Array<{ frame: RawFrame; outcome: TrialOutcome; pointId?: string | null }>>([])
const genericActivity = ref<Activity | null>(null)
const genericBusy = computed(() => !!genericActivity.value)
const genericError = ref('')
const frameUploadRef = ref<HTMLInputElement>()
let frameImport = 0

const canIot = computed(() => auth.session?.role === 'iot_engineer')
const missingPoints = computed(() => {
  const registered = new Set(points.value.map(item => String(item.objectId)))
  return [...new Set(trialBindings.value.map(item => item.pointId))].filter(id => !registered.has(id))
})
const trialReady = computed(() => !project.setupLoading && pointsState.value === 'ready'
  && !!expectations.value && !!trialProduct.value && !missingPoints.value.length)
const selectedFrames = computed(() => genericFrames.value.filter(frame =>
  frame.deviceId === genericForm.value.deviceId && frame.channel === genericForm.value.channel))
const genericProduct = computed(() => registeredProducts.value.find(item => productKey(item) === genericForm.value.productKey))
const genericTemplate = computed(() => genericProduct.value?.template)
const genericInputKey = computed(() => JSON.stringify([genericForm.value, selectedFrames.value, genericTemplate.value]))
const noSamplingFrames = computed(() => t('选择 NDJSON / CSV 报文文件。', 'Select an NDJSON or CSV frame file.'))
const noMatchingFrames = computed(() => t('选择与报文一致的设备编号和通道。', 'Choose a device and channel that match the file.'))
const requiresIot = computed(() => t('请使用物联接入工程师。', 'Use the IoT role.'))
const genericPreviewBlock = computed(() => {
  if (!canIot.value) return requiresIot.value
  if (!genericFrames.value.length) return noSamplingFrames.value
  if (!selectedFrames.value.length) return noMatchingFrames.value
  if (pointsState.value === 'loading') return t('正在读取台账测点。', 'Loading registered points.')
  if (pointsState.value === 'error') return t('测点读取失败。关闭弹窗后点「刷新」。', 'Could not load points. Close the dialog and refresh.')
  if (productState.value === 'loading') return t('正在读取物联产品。', 'Loading IoT products.')
  if (productState.value === 'error') return t('物联产品读取失败。关闭弹窗后点「刷新」。', 'Could not load products. Close the dialog and refresh.')
  if (!registeredProducts.value.length) return t('请先在「产品与网关」登记物联产品。', 'Register a product under Products & Gateways first.')
  const rule = genericTemplate.value
  const missing = [
    !points.value.some(point => String(point.objectId) === genericForm.value.pointId) && t('绑定台账测点', 'target point'),
    !rule && t('物联产品版本', 'product version'),
  ].filter(Boolean)
  if (missing.length) return t(`请补齐${missing.join('、')}。`, `Complete ${missing.join(', ')}.`)
  if (rule && !selectedFrames.value.some(frame => Object.hasOwn(frame.payload, rule.field))) {
    return t(`报文缺少产品模板字段 ${rule.field}。`, `Frames lack the product field ${rule.field}.`)
  }
  return ''
})
const genericActivateBlock = computed(() => {
  if (!canIot.value) return requiresIot.value
  if (genericActivation.value) return t('绑定已激活。', 'Binding active.')
  return genericPreview.value ? '' : t('先完成试采预览。', 'Preview sampling first.')
})
const genericIngestBlock = computed(() => {
  if (!canIot.value) return requiresIot.value
  if (!genericFrames.value.length) return noSamplingFrames.value
  if (!selectedFrames.value.length) return noMatchingFrames.value
  return genericReceipts.value.length === selectedFrames.value.length ? t('本次报文已上报。', 'Frames submitted.') : ''
})

const genericPreset = computed(() => {
  const setup = project.setup?.iot
  if (!canIot.value || !setup || pointsState.value !== 'ready' || !selectedFrames.value.length) return
  const { deviceId, channel } = genericForm.value
  const matches = Object.entries(setup.points).filter(([, point]) =>
    point.deviceId === deviceId && (point.channel ?? setup.channel) === channel)
  if (matches.length !== 1) return
  const [pointId] = matches[0]
  if (!points.value.some(point => String(point.objectId) === pointId)) return
  const channels = setup.channels?.filter(item => item.channel === channel) ?? []
  if (channels.length > 1) return
  const declaredChannel = channels[0]
  const productId = declaredChannel?.productId ?? (setup.channel === channel ? setup.productId : undefined)
  if (!productId) return
  const versions = new Set(setup.productReferences?.filter(item => item.registered && item.id === productId && item.version)
    .map(item => item.version))
  if (!declaredChannel && versions.size > 1) return
  const version = declaredChannel?.productVersion ?? (versions.size === 1 ? [...versions][0] : undefined)
  const products = registeredProducts.value.filter(item => item.productId === productId && (!version || item.version === version))
  if (products.length !== 1) return
  const template = products[0].template
  if (!validTemplate(template) || !selectedFrames.value.every(frame => Object.hasOwn(frame.payload, template.field))) return
  return { pointId, product: products[0] }
})

function applyGenericPreset() {
  if (!genericPreset.value || genericBusy.value) return
  const { pointId, product } = genericPreset.value
  Object.assign(genericForm.value, { pointId, productKey: productKey(product) })
}

watch(genericInputKey, () => {
  genericPreview.value = null
  genericActivation.value = null
  genericReceipts.value = []
}, { deep: true, flush: 'sync' })

function startActivity(next: Activity) {
  activity.value = next
  issue.value = null
  activeRequest = new AbortController()
  return activeRequest
}

function finishActivity(request: AbortController) {
  if (activeRequest === request) {
    activeRequest = undefined
    activity.value = null
  }
}

async function reloadBindings(signal?: AbortSignal) {
  const session = bearer.value
  if (!session) return
  bindingsLoading.value = true
  pointsState.value = 'loading'
  productState.value = 'loading'
  try {
    const [objRes, wsRes] = await Promise.allSettled([
      api.json<ListedObject[]>('/objects', { signal }),
      api.json<Workspace>('/iot/twin-bindings', { signal }),
    ])
    if (session !== bearer.value || signal?.aborted) return
    if (objRes.status === 'fulfilled' && Array.isArray(objRes.value)) {
      points.value = objRes.value.filter(isMonitorPoint)
      pointsState.value = 'ready'
    } else {
      points.value = []
      pointsState.value = 'error'
    }
    if (wsRes.status === 'fulfilled' && Array.isArray(wsRes.value.products)) {
      const workspace = wsRes.value
      const spatial = new Map((workspace.bindings ?? []).map(row => [bindingKey(row), row]))
      activeBindings.value = (workspace.channelBindings ?? []).map(row => {
        const match = spatial.get(bindingKey(row))
        const bimElementId = match?.pointId === row.pointId && match.productId === row.productId
          && match.productVersion === row.productVersion ? match.bimElementId : undefined
        return { ...row, bimElementId }
      })
      registeredProducts.value = workspace.products
      productState.value = 'ready'
    } else {
      registeredProducts.value = []
      activeBindings.value = []
      productState.value = 'error'
    }
  } finally {
    if (session === bearer.value && !signal?.aborted) bindingsLoading.value = false
  }
}

function resetTrial() {
  preview.value = null
  issue.value = null
}

watch(accountScope, () => {
  resetTrial()
  sandboxOpen.value = false
  genericForm.value = emptyForm()
  genericFrames.value = []
  genericError.value = ''
})
let seenTrial = ''
watch(trialFingerprint, fingerprint => {
  if (!fingerprint) return
  if (seenTrial && seenTrial !== fingerprint) {
    activeRequest?.abort()
    sampling.value = undefined
    resetTrial()
  }
  seenTrial = fingerprint
})

watch(bearer, async (session, _, onCleanup) => {
  activeRequest?.abort()
  activeRequest = undefined
  activity.value = null
  preview.value = null
  genericPreview.value = null
  genericActivity.value = null
  points.value = []
  pointsState.value = 'loading'
  activeBindings.value = []
  registeredProducts.value = []
  productState.value = 'loading'
  if (!session) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  await reloadBindings(controller.signal)
}, { immediate: true, flush: 'sync' })
onScopeDispose(() => activeRequest?.abort())

const firstSample = computed(() => preview.value?.samples[0] ?? trialState.value?.sample)
const previewVerified = computed(() => {
  const sample = firstSample.value
  const expected = expectations.value?.[0]
  return !!sample && !!expected && !!trialTemplate.value && preview.value?.samples.length === 1
    && matchingSample(sample, expected, trialTemplate.value)
})
const activationVerified = computed(() => {
  const active = trialState.value?.activation
  const template = trialTemplate.value
  return !!active && !!template && active.templateId === template.templateId && active.version === template.version
    && active.count === trialBindings.value.length
})
const stored = computed(() => expectations.value && trialTemplate.value
  ? matchStoredRows(expectations.value, receipts.value, trialState.value?.observations ?? [], trialTemplate.value) : new Map<number, Observation>())

const issueText = computed(() => {
  switch (issue.value?.key) {
    case 'authorization': return t('当前会话没有此操作的权限。请核对项目范围和接入、采集或查看权限。',
      'This session cannot perform the operation. Check project scope and IoT Engineer role or read permissions.')
    case 'missingSession': return t('会话已失效或未设置。请重新登录后重试。',
      'This session is missing or expired. Sign in and retry.')
    case 'service': return t('物联或平台服务暂不可用。请稍后重试。', 'The IoT or platform service is unavailable. Try again shortly.')
    case 'request': return t('请求未完成。请确认台账中的测点和绑定状态后重试。',
      'The request did not complete. Check the registered points and binding state, then retry.')
    case 'mismatch': return t('平台返回值与本次样例预期不一致。请根据下方实际记录核对。',
      'The platform results differ from the sample expectations. Review the actual records below.')
    default: return ''
  }
})

function remember(error: unknown) {
  if (error instanceof PlatformError) {
    const key = error.status === 403 ? 'authorization' : error.status === 401 ? 'missingSession'
      : error.status >= 500 ? 'service' : 'request'
    issue.value = { key, code: /^[A-Z0-9_]+$/.test(error.code) ? error.code : undefined }
  } else {
    issue.value = { key: 'service' }
  }
}

async function previewTelemetry() {
  const config = trial.value
  const product = trialProduct.value
  if (activity.value || !canIot.value || !trialReady.value || !config || !product || activationVerified.value) return
  const request = startActivity('preview')
  try {
    const result = await api.json<Preview>('/iot/previews', {
      method: 'POST', signal: request.signal,
      body: { product: { productId: product.productId, version: product.version },
        bindings: config.bindings, messages: [config.messages[0]] },
    })
    if (request.signal.aborted) return
    preview.value = result
    if (!previewVerified.value) issue.value = { key: 'mismatch' }
  } catch (error) {
    if (!request.signal.aborted) remember(error)
  } finally {
    finishActivity(request)
  }
}

async function activateBindings() {
  const sample = firstSample.value
  if (activity.value || !canIot.value || !trialReady.value || !preview.value || !sample || !previewVerified.value || activationVerified.value) return
  const request = startActivity('activate')
  const { previewId } = preview.value
  const fingerprint = trialFingerprint.value
  try {
    const result = await api.json<Activation>('/iot/bindings', {
      method: 'POST', idempotencyKey: 'trial-p08-' + previewId, body: { previewId }, signal: request.signal,
    })
    if (request.signal.aborted) return
    sampling.value = { activation: result, sample, fingerprint, receipts: [], observations: [], verified: false }
    if (!activationVerified.value) issue.value = { key: 'mismatch' }
    await reloadBindings(request.signal)
  } catch (error) {
    if (!request.signal.aborted) remember(error)
  } finally {
    finishActivity(request)
  }
}

async function runTrial() {
  const entries = expectations.value
  const state = trialState.value
  if (activity.value || !replayAvailable.value || !canIot.value || !trialReady.value || !activationVerified.value || !entries || !state || state.verified) return
  const request = startActivity('replay')
  try {
    for (let index = state.receipts.length; index < entries.length; index++) {
      const entry = entries[index]
      try {
        const result = await api.json<Ingest>('/iot/telemetry-replays', {
          method: 'POST', body: entry.frame, signal: request.signal,
        })
        if (request.signal.aborted) return
        state.receipts.push({ outcome: result.outcome, point: result.pointId })
      } catch (error) {
        if (request.signal.aborted) return
        if (!(error instanceof PlatformError) || error.status !== 409
          || !['VERSION_CONFLICT', 'OBSERVATION_CONFLICT'].includes(error.code)) throw error
        state.receipts.push({ outcome: 'conflict', point: null })
      }
    }
    const window = queryWindow(entries)
    const points = [...new Set(entries.map(entry => entry.point))]
    const lists = await Promise.all(points.map(pointId =>
      api.json<Observation[]>('/observations', { query: { ...window, pointId }, signal: request.signal })))
    if (request.signal.aborted) return
    state.observations = lists.flat()
    state.verified = entries.every((entry, index) => {
      const receipt = state.receipts[index]
      if (entry.outcome === 'conflict') return receipt.outcome === 'conflict'
      const outcomeMatches = receipt.outcome === entry.outcome || receipt.outcome === 'duplicate' && entry.sourceIndex === index
      return receipt.point === entry.point && outcomeMatches && stored.value.has(index)
    })
    if (state.verified) north.telemetryReady = true
    else issue.value = { key: 'mismatch' }
  } catch (error) {
    if (!request.signal.aborted) remember(error)
  } finally {
    finishActivity(request)
  }
}

async function onUploadTelemetryFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || !canIot.value) return
  const session = bearer.value
  const importId = ++frameImport
  genericError.value = ''
  try {
    const frames = parseFrameFile(file.name, await file.text())
    if (session !== bearer.value || importId !== frameImport) return
    const first = frames[0]
    const fields = { ...genericForm.value }
    if (frames.every(frame => frame.deviceId === first.deviceId && frame.channel === first.channel)) {
      if (fields.deviceId && fields.channel && (fields.deviceId !== first.deviceId || fields.channel !== first.channel)) {
        Object.assign(fields, emptyForm())
      }
      fields.deviceId = first.deviceId
      fields.channel = first.channel
    }
    genericForm.value = fields
    genericFrames.value = frames
  } catch {
    if (session !== bearer.value || importId !== frameImport) return
    genericFrames.value = []
    genericError.value = t('报文格式无效。请核对设备、通道、采集时间、序号和载荷。', 'Invalid frames. Check the device, channel, sample time, sequence and payload.')
  }
}

function handleGenericError(error: unknown, fallback: [string, string]) {
  genericError.value = error instanceof PlatformError ? error.code + ' · ' + error.message : t(...fallback)
}

async function runGenericPreview() {
  if (genericBusy.value || genericPreviewBlock.value) return
  const binding = { deviceId: genericForm.value.deviceId, channel: genericForm.value.channel, pointId: genericForm.value.pointId }
  const product = genericProduct.value
  const template = genericTemplate.value
  if (!product || !template) return
  const messages = selectedFrames.value
  const expected = expectedTrial(template, [binding], messages)
  if (!expected || expected.some(item => item.outcome === 'conflict')) {
    genericError.value = t('试采报文包含无效读数或同序号异值，请修正后预览。', 'Correct invalid readings or conflicting frames before previewing.')
    return
  }
  const session = bearer.value
  const inputKey = genericInputKey.value
  genericActivity.value = 'preview'
  genericError.value = ''
  try {
    const result = await api.json<Preview>('/iot/previews', {
      method: 'POST', body: { product: { productId: product.productId, version: product.version }, bindings: [binding], messages },
    })
    if (session !== bearer.value || inputKey !== genericInputKey.value) return
    const unique = expected.filter((entry, index) => entry.sourceIndex === index)
    if (result.samples.length !== unique.length || !result.samples.every((sample, index) => matchingSample(sample, unique[index], template))) {
      genericError.value = t('预览结果与模板计算不一致。', 'Preview results differ from the configured conversion.')
      return
    }
    genericPreview.value = result
    genericActivation.value = null
  } catch (error) {
    if (session === bearer.value) handleGenericError(error, ['试采预览失败。', 'Telemetry preview failed.'])
  } finally {
    if (session === bearer.value) genericActivity.value = null
  }
}

async function runGenericActivate() {
  if (genericBusy.value || genericActivateBlock.value || !genericPreview.value) return
  const { previewId } = genericPreview.value
  const session = bearer.value
  const inputKey = genericInputKey.value
  genericActivity.value = 'activate'
  genericError.value = ''
  try {
    const result = await api.json<Activation>('/iot/bindings', {
      method: 'POST', idempotencyKey: 'manual-p08-' + previewId, body: { previewId },
    })
    if (session !== bearer.value || inputKey !== genericInputKey.value) return
    if (result.templateId !== genericTemplate.value?.templateId || result.version !== genericTemplate.value.version || result.count !== 1) {
      genericError.value = t('激活回执与所选产品模板不一致，请刷新核对。', 'The activation receipt differs from the selected template. Refresh to check.')
      return
    }
    await reloadBindings()
    if (session !== bearer.value || inputKey !== genericInputKey.value) return
    genericActivation.value = result
    ElMessage.success(t('通道绑定已激活。', 'Channel binding activated.'))
  } catch (error) {
    if (session === bearer.value) handleGenericError(error, ['绑定激活失败。', 'Activation failed.'])
  } finally {
    if (session === bearer.value) genericActivity.value = null
  }
}

async function runGenericIngest() {
  if (!replayAvailable.value || genericBusy.value || genericIngestBlock.value) return
  const session = bearer.value
  const inputKey = genericInputKey.value
  const frames = selectedFrames.value
  genericActivity.value = 'replay'
  genericError.value = ''
  try {
    for (const frame of frames.slice(genericReceipts.value.length)) {
      try {
        const result = await api.json<Ingest>('/iot/telemetry-replays', { method: 'POST', body: frame })
        if (session !== bearer.value || inputKey !== genericInputKey.value) return
        genericReceipts.value.push({ frame, outcome: result.outcome, pointId: result.pointId })
      } catch (error) {
        if (session !== bearer.value || inputKey !== genericInputKey.value) return
        if (!(error instanceof PlatformError) || error.status !== 409) throw error
        genericReceipts.value.push({ frame, outcome: 'conflict', pointId: null })
      }
    }
  } catch (error) {
    if (session === bearer.value) handleGenericError(error, ['报文上报失败。', 'Ingest failed.'])
  } finally {
    if (session === bearer.value) genericActivity.value = null
  }
}

const rows = computed(() => trialFrames.value.map((frame, index) => ({
  index, frame, receipt: receipts.value[index], raw: expectations.value?.[index]?.raw,
  value: stored.value.get(index)?.value, pointId: expectations.value?.[index]?.point,
})))

function outcomeLabel(outcome: string | undefined) {
  switch (outcome) {
    case 'stored': return t('已入库', 'Stored')
    case 'duplicate': return t('重复 · 保留原值', 'Duplicate · original kept')
    case 'conflict': return t('409 冲突 · 拒收', '409 Conflict · rejected')
    case 'late': return t('迟到 · 已补齐', 'Late · backfilled')
    case 'missing': return t('缺测 · 留空', 'Missing · left blank')
    default: return t('待提交', 'Pending')
  }
}

function reading(value: number | null | undefined, unit: string, converted = false) {
  if (typeof value !== 'number') return '—'
  const digits = converted ? { minimumFractionDigits: 3, maximumFractionDigits: 9 } : { maximumFractionDigits: 9 }
  const formatted = value !== 0 && Math.abs(value) < 1e-9 ? value.toExponential() : value.toLocaleString(locale.value, digits)
  return formatted + ' ' + unit
}
</script>

<template>
  <article class="case-page telemetry-workbench" data-testid="p08-page">
    <Teleport defer to="#is3-page-actions">
      <RouterLink v-if="registeredAvailable && !registeredMode" to="/iot/onboarding?registered=1">
        {{ t('已登记通道试采', 'Sample registered channels') }}
      </RouterLink>
      <RouterLink v-if="registeredMode" to="/iot/onboarding">{{ t('查看现有绑定', 'View existing bindings') }}</RouterLink>
      <ElButton v-if="!registeredMode" type="primary" size="small" data-testid="p08-open-sandbox" :disabled="!canIot" @click="sandboxOpen = true">
        {{ t('+ 新增试采与报文导入', '+ New sampling & import') }}
      </ElButton>
      <RouterLink v-if="trialVerified && !registeredMode" to="/scenes/studio" data-testid="p08-next">
        <ElButton size="small" type="success" plain>{{ t('前往场景核对', 'Go to scene verification') }}</ElButton>
      </RouterLink>
    </Teleport>

    <RegisteredChannelSampling v-if="registeredMode" />
    <template v-else>
    <RoleActionGuard
      :required-roles="['iot_engineer']"
      action-label-zh="设备样板试采、模板激活与报文回放上报"
      action-label-en="telemetry preview, binding activation, and frame ingestion"
    />

    <!-- 主界面 1：当前项目已激活设备通道绑定管理表 -->
    <ElCard shadow="never" v-loading="bindingsLoading">
      <template #header>
        <div class="is3-card-head">
          <div class="case-row" style="gap: 8px;">
            <h2>{{ t('已激活设备通道绑定管理表', 'Active device channel bindings') }}</h2>
            <ElTag size="small" type="info" effect="plain">{{ bindingsTotal }}</ElTag>
          </div>
          <div class="case-row" style="gap: 8px;">
            <ElButton size="small" link @click="reloadBindings()">{{ t('刷新', 'Refresh') }}</ElButton>
          </div>
        </div>
      </template>

      <div class="is3-toolbar">
        <div class="is3-toolbar-left">
          <ElInput
            v-model="bindingsQuery"
            clearable
            class="is3-list-search"
            :placeholder="t('搜索设备编号、通道、测点或产品', 'Search device, channel, point or product')"
            :aria-label="t('搜索已激活绑定', 'Search active bindings')"
            data-testid="p08-bindings-search"
          />
        </div>
        <span class="case-caption">{{ t(`当前工程可用测点 ${points.length} 个`, `${points.length} registered points`) }}</span>
      </div>

      <ElAlert v-if="productState === 'error'" type="warning" :closable="false"
        :title="t('产品与通道绑定读取失败，请刷新。', 'Could not load products and bindings. Refresh to try again.')" />
      <ViewportTable v-else
        :data="pagedBindings"
        :row-key="bindingKey"

        data-testid="p08-bindings-table"
        :empty-text="t('当前项目暂未激活设备通道绑定，可点击「+ 新增试采与报文导入」完成首台设备标定并启用。',
          'No active bindings yet. Click + New sampling & import to calibrate and activate a device.')"
        @sort-change="bindingsList.sortBy">
        <ElTableColumn prop="deviceId" sortable="custom" :label="t('设备编号', 'Device ID')" min-width="120">
          <template #default="{ row }"><code>{{ row.deviceId }}</code></template>
        </ElTableColumn>
        <ElTableColumn prop="channelCode" :label="t('通道', 'Channel')" width="84">
          <template #default="{ row }"><code>{{ row.channelCode }}</code></template>
        </ElTableColumn>
        <ElTableColumn prop="pointId" sortable="custom" :label="t('绑定测点', 'Bound point')" min-width="110">
          <template #default="{ row }"><ElTag size="small" effect="light" type="primary">{{ row.pointId }}</ElTag></template>
        </ElTableColumn>
        <ElTableColumn prop="productId" sortable="custom" :label="t('物联产品', 'Product')" min-width="150">
          <template #default="{ row }">
            <code v-if="row.productId">{{ row.productId }} · v{{ row.productVersion }}</code>
            <span v-else class="case-caption">{{ t('未关联产品', 'No product linked') }}</span>
          </template>
        </ElTableColumn>
        <ElTableColumn prop="bimElementId" :label="t('关联构件', 'Component')" min-width="135" show-overflow-tooltip>
          <template #default="{ row }"><code>{{ row.bimElementId || '—' }}</code></template>
        </ElTableColumn>
        <ElTableColumn :label="t('状态', 'Status')" width="96">
          <template #default>
            <ElTag size="small" type="success" effect="light">{{ t('已激活', 'Active') }}</ElTag>
          </template>
        </ElTableColumn>
      </ViewportTable>

      <ElPagination
        v-if="bindingsTotal > 10"
        v-model:current-page="bindingsPage"
        v-model:page-size="bindingsPageSize"
        :total="bindingsTotal"
        :page-sizes="[10, 20, 50]"
        :pager-count="5"
        layout="total, sizes, prev, pager, next"
        small
        class="is3-list-pagination"
      />
    </ElCard>

    <ElEmpty v-if="!trial && !project.setupLoading" :image-size="48"
      :description="t('当前工程未配置试采样例。', 'The project has no configured sampling fixture.')" data-testid="p08-trial-empty" />
    <template v-if="trialTemplate">
      <ElAlert v-if="pointsState === 'error'" type="warning" :closable="false"
        :title="t('测点台账暂不可读。', 'The point registry is unavailable.')" />
      <ElAlert v-else-if="pointsState === 'ready' && missingPoints.length" type="warning" show-icon :closable="false"
        :title="t('工程台账缺少测点', 'Missing registry points')" data-testid="p08-missing-points">
        <code>{{ missingPoints.join(' / ') }}</code>
        <RouterLink to="/data/registry">{{ t('打开工程台账', 'Open registry') }}</RouterLink>
      </ElAlert>
      <ElAlert v-if="productState === 'ready' && !trialProduct" type="warning" :closable="false"
        :title="t('未找到与工程试采配置匹配的产品及模板版本。', 'No product and template version match the configured sampling fixture.')">
        <RouterLink to="/iot/products">{{ t('打开产品与网关', 'Open products and gateways') }}</RouterLink>
      </ElAlert>
      <ElAlert v-if="!expectations" type="warning" :closable="false"
        :title="t('试采配置缺少有效的模板、通道或报文。', 'Sampling requires a valid template, channels and frames.')" />

      <div class="case-split">
        <ElCard shadow="never">
          <template #header>
            <div class="is3-card-head">
              <h2>{{ t('设备通道与模板', 'Device channels and template') }}</h2>
              <ElTag size="small">{{ trialTemplate.templateId }} · v{{ trialTemplate.version }}</ElTag>
            </div>
          </template>
          <div class="binding-cards">
            <div v-for="binding in trialBindings" :key="JSON.stringify([binding.deviceId, binding.channel])" class="binding-tile">
              <div class="case-row" style="justify-content: space-between;">
                <strong>{{ binding.deviceId }} / {{ binding.channel }}</strong>
                <ElTag :type="missingPoints.includes(binding.pointId) ? 'warning' : 'info'" size="small" effect="light">{{ binding.pointId }}</ElTag>
              </div>
            </div>
          </div>
          <ElDescriptions :column="2" size="small" border>
            <ElDescriptionsItem :label="t('字段与单位', 'Field & units')"><code>{{ trialTemplate.field }} · {{ trialTemplate.sourceUnit }} → {{ trialTemplate.targetUnit }}</code></ElDescriptionsItem>
            <ElDescriptionsItem :label="t('换算方式', 'Conversion')"><code>× {{ trialTemplate.factor }}{{ trialTemplate.offset ? ' + (' + trialTemplate.offset + ')' : '' }}</code></ElDescriptionsItem>
          </ElDescriptions>
        </ElCard>

        <ElCard shadow="never">
          <template #header>
            <div class="is3-card-head">
              <h2>{{ t('配置试采', 'Configured sampling') }}</h2>
              <ElTag v-if="activationVerified || previewVerified" type="success" size="small">
                {{ activationVerified ? t('模板已启用', 'Template active') : t('预览通过', 'Preview passed') }}
              </ElTag>
            </div>
          </template>
          <div class="conversion" style="margin-bottom: 12px;">
            <div><span>{{ t('原始值', 'Raw value') }}</span><strong>{{ reading(expectations?.[0]?.raw, trialTemplate.sourceUnit) }}</strong></div>
            <span>→</span>
            <div><span>{{ t('平台换算结果', 'Platform conversion') }}</span><strong data-testid="p08-preview-value">{{ reading(firstSample?.value, trialTemplate.targetUnit, true) }}</strong></div>
          </div>
          <div class="case-row">
            <ElButton :type="!previewVerified ? 'primary' : 'default'" size="small" :loading="activity === 'preview'"
              :disabled="activity !== null || !canIot || !trialReady || activationVerified"
              data-testid="p08-preview" @click="previewTelemetry">{{ t('1. 预览试采', '1. Preview sampling') }}</ElButton>
            <ElButton :type="previewVerified && !activationVerified ? 'primary' : 'default'" size="small" :loading="activity === 'activate'"
              :disabled="activity !== null || !canIot || !trialReady || !previewVerified || activationVerified"
              data-testid="p08-activate" @click="activateBindings">{{ t('2. 确认启用', '2. Confirm activation') }}</ElButton>
            <ElButton v-if="replayAvailable" :type="activationVerified && !trialVerified ? 'primary' : 'default'" size="small" :loading="activity === 'replay'"
              :disabled="activity !== null || !canIot || !trialReady || !activationVerified || trialVerified"
              data-testid="p08-run-samples" @click="runTrial">{{ t('3. 运行样例（内网）', '3. Run samples (LAN)') }}</ElButton>
          </div>
          <ElAlert v-if="issue" :title="issueText + (issue.code ? ' · ' + issue.code : '')" type="error" :closable="false" style="margin-top: 10px;" />
        </ElCard>
      </div>

      <ElCard shadow="never">
        <template #header>
          <div class="is3-card-head">
            <h2>{{ t('样例报文与入库分流结果', 'Sample frames and stored outcomes') }}</h2>
            <ElTag v-if="trialVerified" type="success" size="small">{{ t('样例已核对', 'Samples verified') }}</ElTag>
            <small v-else class="case-caption">{{ receipts.length }} / {{ trialFrames.length }}</small>
          </div>
        </template>
        <ViewportTable :data="rows" row-key="index">
          <ElTableColumn :label="t('设备 / 通道', 'Device / channel')" min-width="120">
            <template #default="{ row }"><code>{{ row.frame.deviceId }} / {{ row.frame.channel }}</code></template>
          </ElTableColumn>
          <ElTableColumn prop="pointId" :label="t('绑定测点', 'Bound point')" min-width="95" />
          <ElTableColumn prop="frame.seq" :label="t('序号', 'Sequence')" width="72" />
          <ElTableColumn :label="t('采集时间', 'Sample time')" min-width="135">
            <template #default="{ row }"><code>{{ row.frame.sampledAt.replace('T', ' ') }}</code></template>
          </ElTableColumn>
          <ElTableColumn :label="t('原始值', 'Raw value')" min-width="90">
            <template #default="{ row }">{{ reading(row.raw, trialTemplate.sourceUnit) }}</template>
          </ElTableColumn>
          <ElTableColumn :label="t('入库值', 'Stored value')" min-width="92">
            <template #default="{ row }"><strong :data-testid="`p08-value-${row.index}`">{{ reading(row.value, trialTemplate.targetUnit, true) }}</strong></template>
          </ElTableColumn>
          <ElTableColumn :label="t('处理结果', 'Outcome')" min-width="195">
            <template #default="{ row }">
              <ElTag data-testid="p08-frame" :data-outcome="row.receipt?.outcome" size="small"
                :type="row.receipt?.outcome === 'conflict' ? 'danger' : row.receipt?.outcome === 'stored' ? 'success' : 'info'">
                {{ outcomeLabel(row.receipt?.outcome) }}
              </ElTag>
            </template>
          </ElTableColumn>
        </ViewportTable>
      </ElCard>
    </template>

    <!-- 弹窗：通用设备试采标定与 NDJSON / CSV 报文导入 -->
    <ElDialog
      v-model="sandboxOpen"
      :title="t('设备试采标定与 NDJSON / CSV 报文导入', 'Device Calibration & NDJSON/CSV Frame Import')"
      width="min(1060px, 95vw)"
      top="5vh"
      append-to-body
      data-testid="p08-sandbox-dialog"
    >
      <div class="sampling-content">
        <div class="is3-toolbar sampling-toolbar">
          <div class="is3-toolbar-left">
            <input ref="frameUploadRef" type="file" accept=".ndjson,.jsonl,.csv,.txt" hidden @change="onUploadTelemetryFile">
            <ElButton size="small" data-testid="p08-import-frames" :disabled="genericBusy" @click="frameUploadRef?.click()">
              {{ t('选择 NDJSON / CSV 报文文件', 'Upload NDJSON / CSV') }}
            </ElButton>
            <p v-if="genericFrames.length" class="sampling-caption" role="status" data-testid="p08-frame-count">
              {{ t(`已读取 ${genericFrames.length} 条报文，当前设备通道匹配 ${selectedFrames.length} 条。`,
                `Loaded ${genericFrames.length} frames. ${selectedFrames.length} match the selected device and channel.`) }}
            </p>
          </div>
          <DataTemplateBar category="telemetry" />
        </div>

        <ElAlert v-if="pointsState === 'ready' && !points.length" type="info" :closable="false"
          :title="t('当前工程暂无已登记测点。', 'This project has no registered points.')">
          <RouterLink to="/data/registry">{{ t('前往工程台账', 'Open registry') }}</RouterLink>
        </ElAlert>

        <ElCard shadow="never" class="sampling-form">
          <template #header><h2 class="card-title">{{ t('设备通道与产品', 'Channel and product') }}</h2></template>
          <div v-if="genericPreset" class="sampling-preset">
            <span>{{ t('工程匹配', 'Project match') }} <code>{{ genericPreset.pointId }}</code> · <code>{{ genericPreset.product.productId }} · v{{ genericPreset.product.version }}</code></span>
            <ElButton size="small" :disabled="genericBusy" data-testid="p08-apply-project" @click="applyGenericPreset">
              {{ t('使用工程配置', 'Use project configuration') }}
            </ElButton>
          </div>
          <div class="generic-grid">
            <label class="case-field">{{ t('设备编号', 'Device ID') }}<ElInput v-model.trim="genericForm.deviceId" :disabled="genericBusy" data-testid="p08-gen-device" /></label>
            <label class="case-field">{{ t('通道编码', 'Channel') }}<ElInput v-model.trim="genericForm.channel" :disabled="genericBusy" data-testid="p08-gen-channel" /></label>
            <label class="case-field">{{ t('绑定台账测点', 'Target point') }}
              <ElSelect v-model="genericForm.pointId" filterable :disabled="genericBusy || !canIot" :placeholder="t('选择测点', 'Select point')" data-testid="p08-gen-point">
                <ElOption v-for="p in points" :key="String(p.objectId)" :value="String(p.objectId)" :label="`${p.objectId} · ${p.name}`" />
              </ElSelect>
            </label>
            <label class="case-field">{{ t('物联产品版本', 'IoT product version') }}
              <ElSelect v-model="genericForm.productKey" filterable :disabled="genericBusy || !canIot || productState !== 'ready'"
                :placeholder="t('选择产品版本', 'Select a product version')" data-testid="p08-gen-product"
                :no-data-text="t('本工程暂无已登记产品。', 'This project has no registered products.')">
                <ElOption v-for="item in registeredProducts" :key="productKey(item)" :value="productKey(item)"
                  :label="`${item.name || item.productId} · ${item.productId} v${item.version}`" />
              </ElSelect>
            </label>
          </div>
          <div class="sampling-preset" role="status" data-testid="p08-inherited-template">
            <span v-if="genericTemplate">{{ t('继承换算模板', 'Inherited conversion template') }}
              <code>{{ genericTemplate.templateId }} · v{{ genericTemplate.version }}</code> ·
              <code>{{ genericTemplate.field }}</code> · {{ genericTemplate.sourceUnit }} → {{ genericTemplate.targetUnit }}
              · × {{ genericTemplate.factor }} + ({{ genericTemplate.offset }})
            </span>
            <template v-else-if="productState === 'ready' && !registeredProducts.length">
              <span>{{ t('本工程暂无已登记产品。', 'This project has no registered products.') }}</span>
              <RouterLink to="/iot/products">{{ t('打开产品与网关', 'Open products and gateways') }}</RouterLink>
            </template>
            <span v-else>{{ t('选择产品后显示其换算模板。', 'Select a product to view its conversion template.') }}</span>
          </div>
          <div class="sampling-actions">
            <div>
              <ElButton type="primary" size="small" :loading="genericActivity === 'preview'" :disabled="genericBusy || !!genericPreviewBlock"
                aria-describedby="sampling-preview-hint" data-testid="p08-gen-preview" @click="runGenericPreview">
                {{ t('1. 执行试采预览', '1. Preview') }}
              </ElButton>
              <p id="sampling-preview-hint" class="sampling-caption" role="status">
                {{ genericPreviewBlock || t('核对表单后查看换算结果。', 'Review the form to preview conversion.') }}
              </p>
            </div>
            <div>
              <ElButton size="small" :loading="genericActivity === 'activate'" :disabled="genericBusy || !!genericActivateBlock"
                aria-describedby="sampling-activate-hint" data-testid="p08-gen-activate" @click="runGenericActivate">
                {{ t('2. 激活通道绑定', '2. Activate binding') }}
              </ElButton>
              <p id="sampling-activate-hint" class="sampling-caption" role="status">
                {{ genericActivateBlock || t('确认换算结果后激活。', 'Activate after checking the conversion.') }}
              </p>
            </div>
            <div v-if="replayAvailable">
              <ElButton size="small" :loading="genericActivity === 'replay'" :disabled="genericBusy || !!genericIngestBlock"
                aria-describedby="sampling-ingest-hint" data-testid="p08-gen-ingest" @click="runGenericIngest">
                {{ t('3. 批量回放（内网）', '3. Replay frames (LAN)') }}
              </ElButton>
              <p id="sampling-ingest-hint" class="sampling-caption" role="status">
                {{ genericIngestBlock || t('核对通道已激活后上报。', 'Confirm the channel is active, then submit.') }}
              </p>
            </div>
          </div>
          <ElAlert v-if="genericError" :title="genericError" type="error" show-icon :closable="false" style="margin-top: 10px;" />
        </ElCard>

        <ElCard shadow="never">
          <template #header>
            <div class="is3-card-head">
              <h2>{{ t(`待试采 / 回放报文（${genericFrames.length} 条）`, `Loaded frames (${genericFrames.length})`) }}</h2>
              <ElTag v-if="genericActivation" type="success" size="small">{{ t('绑定已激活', 'Binding active') }}</ElTag>
            </div>
          </template>
          <ViewportTable :data="genericFrames" size="small" data-testid="p08-loaded-frames">
            <ElTableColumn prop="deviceId" :label="t('设备', 'Device')" min-width="105" />
            <ElTableColumn prop="channel" :label="t('通道', 'Ch')" width="64" />
            <ElTableColumn prop="seq" :label="t('序号', 'Seq')" width="58" />
            <ElTableColumn prop="sampledAt" :label="t('采样时间', 'Sampled At')" min-width="155" />
            <ElTableColumn :label="t('原始载荷', 'Payload')" min-width="115">
              <template #default="{ row }"><code>{{ JSON.stringify(row.payload) }}</code></template>
            </ElTableColumn>
          </ViewportTable>
          <div v-if="genericPreview?.samples.length" style="margin-top: 10px;">
            <p class="case-caption">{{ t('试采换算结果预览：', 'Preview conversion results:') }}</p>
            <ElTag v-for="(s, idx) in genericPreview.samples" :key="idx" size="small" type="success" style="margin: 4px 6px 0 0;">
              {{ s.pointId }}: {{ s.rawValue ?? 'null' }} {{ s.rawUnit }} → {{ s.value ?? 'null' }} {{ s.unit }} ({{ s.quality }})
            </ElTag>
          </div>
          <div v-if="genericReceipts.length" style="margin-top: 10px;">
            <p class="case-caption">{{ t('实库上报回执：', 'Ingest receipts:') }}</p>
            <ElTag v-for="(r, idx) in genericReceipts" :key="idx" size="small" data-testid="p08-import-receipt"
              :type="r.outcome === 'conflict' ? 'danger' : 'success'" style="margin: 4px 6px 0 0;">
              #{{ r.frame.seq }} · {{ outcomeLabel(r.outcome) }}
            </ElTag>
          </div>
        </ElCard>
      </div>
      <template #footer>
        <ElButton @click="sandboxOpen = false">{{ t('关闭', 'Close') }}</ElButton>
      </template>
    </ElDialog>
    </template>
  </article>
</template>

<style scoped>
.card-title { margin: 0; font-size: var(--type-panel); font-weight: 600; }
.binding-cards { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; margin-bottom: 12px; }
.binding-tile {
  display: grid; gap: 4px; padding: 10px 12px;
  border: 1px solid var(--line); border-radius: 8px; background: var(--panel-raised);
}
.conversion {
  display: flex; align-items: center; justify-content: space-between; padding: 12px 14px;
  border: 1px solid var(--line); border-radius: 8px; background: var(--panel-raised);
}
.conversion div { display: grid; gap: 4px; }
.conversion div:last-child { text-align: right; }
.conversion span { color: var(--muted); font-size: var(--type-meta); }
.conversion strong { font-size: var(--type-title); font-weight: 650; overflow-wrap: anywhere; min-width: 0; font-variant-numeric: tabular-nums; }
.conversion div:last-child strong { color: var(--success); }
.generic-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.sampling-content {
  display: grid; align-content: start; gap: 12px; min-width: 0;
  max-height: calc(90dvh - 108px); overflow-y: auto; padding: 2px;
}
.sampling-toolbar { margin-bottom: 0; }
.sampling-form .case-field { display: grid; gap: 4px; min-width: 0; }
.sampling-preset {
  display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 8px; padding: 8px 10px;
  margin-bottom: 12px; border: 1px solid var(--line); border-radius: 6px; background: var(--accent-soft);
  color: var(--text); overflow-wrap: anywhere;
}
.sampling-actions { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px; margin-top: 12px; }
.sampling-actions > div { display: grid; align-content: start; justify-items: start; min-width: 0; gap: 4px; }
.sampling-actions .el-button { min-width: 0; max-width: 100%; height: auto; min-height: 24px; white-space: normal; }
.sampling-caption { margin: 0; font-size: var(--type-meta); line-height: 1.45; color: var(--muted); overflow-wrap: anywhere; }
@media (max-width: 760px) { .generic-grid, .binding-cards { grid-template-columns: 1fr; } }
@media (max-width: 650px) { .sampling-actions { grid-template-columns: 1fr; } }
</style>
