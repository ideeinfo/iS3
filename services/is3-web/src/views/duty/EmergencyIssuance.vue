<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElAlert, ElButton, ElCard, ElDialog, ElEmpty, ElForm, ElFormItem, ElInput, ElOption, ElSelect, ElTag } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'

type Event = components['schemas']['EmergencyEvent']
type Pub = components['schemas']['PubState']
type Details = components['schemas']['PublicationDetails']
type Channel = components['schemas']['EmergencyChannel']
type Receipt = components['schemas']['EmergencyDeliveryReceipt']
type Delivery = components['schemas']['EmergencyDelivery']

const props = defineProps<{ event: Event }>()
const { api, auth, demoClock, sessionKey, t } = useWorkbench()
const entries = ref<Pub[]>([])
const details = ref<Details>()
const selected = ref('')
const channels = ref<Channel[]>([])
const channelId = ref('')
const content = ref('')
const draftId = ref('')
const delivery = ref<Receipt>()
const busy = ref(false)
const error = ref('')
const confirmation = ref(false)
const reference = ref('')
const revokeOpen = ref(false)
const reason = ref('')
const isSandbox = computed(() => props.event.mode === 'sandbox')
const isOperator = computed(() => auth.session?.role === 'operator')
const isAuthorizer = computed(() => auth.session?.role === 'authorizer')
const mayReadDetails = computed(() => isOperator.value || isAuthorizer.value)
const state = computed(() => entries.value.find(item => entryKey(item) === selected.value))
const selectedChannel = computed(() => channels.value.find(item => String(item.channelId) === String(channelId.value)))
const record = computed(() => delivery.value?.delivery)
const canDispatch = computed(() => isOperator.value && state.value?.approval === 'approved'
  && (isSandbox.value ? state.value.delivery === 'pending' : !record.value || record.value.state === 'failed'))
const deliveryLabel = computed(() => ({
  queued: t('已排队', 'Queued'), sending: t('发送中', 'Sending'), accepted: t('渠道已接收', 'Accepted by channel'),
  confirmed: t('接收方已确认', 'Recipient confirmed'), failed: t('发送失败', 'Delivery failed'),
  indeterminate: t('待核实发送结果', 'Outcome requires verification'), cancelled: t('已取消', 'Cancelled'),
}))
const approvalLabel = computed(() => ({
  draft: t('待独立签发', 'Awaiting independent approval'), approved: t('已签发', 'Approved'),
  revoked: t('已撤回', 'Revoked'), expired: t('已过期', 'Expired'),
}))
const entryKey = (entry: Pub) => JSON.stringify([String(entry.publicationId), String(entry.version)])
const paramsFor = (entry: Pub) => ({ publicationId: String(entry.publicationId), version: String(entry.version) })

function explain(failure: unknown) {
  return failure instanceof PlatformError ? failure.message : t('签发操作失败，请刷新核对状态。', 'Issuance failed. Refresh to check status.')
}

async function loadEntries(signal?: AbortSignal) {
  const current = props.event.eventId
  const rows = await api.json<Pub[]>('/emergency/events/{eventId}/publications', {
    params: { eventId: current }, query: { mode: props.event.mode }, signal,
  })
  if (signal?.aborted || current !== props.event.eventId) return
  entries.value = rows
  if (!rows.some(item => entryKey(item) === selected.value)) selected.value = rows[0] ? entryKey(rows[0]) : ''
}

watch([() => props.event.eventId, sessionKey], (_, __, cleanup) => {
  const request = new AbortController()
  cleanup(() => request.abort())
  channels.value = []; entries.value = []; details.value = undefined; delivery.value = undefined; selected.value = ''
  channelId.value = ''; draftId.value = ''; content.value = props.event.summary; error.value = ''
  if (sessionKey.value) {
    void loadEntries(request.signal).catch(failure => { if (!request.signal.aborted) error.value = explain(failure) })
    if (mayReadDetails.value && !isSandbox.value) {
      void api.json<Channel[]>('/emergency/channels', { signal: request.signal }).then(rows => {
        if (request.signal.aborted) return
        channels.value = rows; channelId.value = String(rows[0]?.channelId ?? '')
      }).catch(failure => { if (!request.signal.aborted) error.value = explain(failure) })
    }
  }
}, { immediate: true })

async function getReceipt(entry: Pub, signal?: AbortSignal) {
  const before = entryKey(entry)
  const response = await api.json<Receipt>('/emergency/publications/{publicationId}/versions/{version}/delivery',
    { params: paramsFor(entry), signal })
  if (!signal?.aborted && before === selected.value) delivery.value = response
}

watch([selected, sessionKey], (_, __, cleanup) => {
  const request = new AbortController()
  details.value = undefined; delivery.value = undefined
  const entry = state.value
  if (!entry || !mayReadDetails.value) return
  const params = paramsFor(entry)
  void api.json<Details>('/publications/{publicationId}/versions/{version}/details', { params, signal: request.signal })
    .then(data => { if (!request.signal.aborted) details.value = data })
    .catch(failure => { if (!request.signal.aborted) error.value = explain(failure) })
  if (!isSandbox.value) {
    void getReceipt(entry, request.signal).catch(() => {})
    const timer = setInterval(() => {
      if (record.value?.state === 'queued' || record.value?.state === 'sending' || state.value?.approval === 'approved' && !record.value) {
        void getReceipt(entry, request.signal).catch(() => {})
      }
    }, 1000)
    cleanup(() => { clearInterval(timer); request.abort() })
  } else cleanup(() => request.abort())
})

async function perform(action: () => Promise<unknown>) {
  busy.value = true; error.value = ''
  try { await action() } catch (failure) { error.value = explain(failure) } finally { busy.value = false }
}
function draft() {
  if (!content.value.trim() || (!isSandbox.value && !selectedChannel.value)) return
  const change = selectedChannel.value
  if (!draftId.value) draftId.value = 'WARN-' + crypto.randomUUID()
  const referenceTime = isSandbox.value && demoClock.value ? Date.parse(demoClock.value) : Date.now()
  const input = {
    eventId: props.event.eventId, objectId: props.event.objectId, publicationId: draftId.value, version: '1',
    content: content.value.trim(), target: isSandbox.value ? 'IS3-EXERCISE' : change?.channelId,
    channel: isSandbox.value ? 'display' : change?.kind, mode: props.event.mode,
    expiresAt: new Date(referenceTime + 3600_000).toISOString(),
  }
  void perform(async () => {
    const saved = await api.json<Pub>('/publications', { method: 'POST', idempotencyKey: draftId.value, body: input })
    draftId.value = ''; await loadEntries(); selected.value = entryKey(saved)
  })
}
function approve() {
  const entry = state.value
  if (!entry) return
  void perform(async () => {
    await api.json<Pub>('/publications/{publicationId}/approve', { method: 'POST', params: paramsFor(entry),
      idempotencyKey: crypto.randomUUID(), body: { version: entry.version } })
    await loadEntries()
  })
}
function dispatch() {
  const entry = state.value
  if (!entry) return
  void perform(async () => {
    if (isSandbox.value) {
      await api.json<Pub>('/emergency/publications/{publicationId}/versions/{version}/exercise',
        { method: 'POST', params: paramsFor(entry) })
    } else {
      const current = await api.json<Delivery>('/emergency/publications/{publicationId}/versions/{version}/dispatch',
        { method: 'POST', params: paramsFor(entry) })
      if (entryKey(entry) === selected.value) delivery.value = { delivery: current, attempts: delivery.value?.attempts ?? [] }
    }
    await loadEntries()
  })
}
function confirm() {
  const entry = state.value
  if (!entry || !reference.value.trim()) return
  void perform(async () => {
    await api.json<Delivery>('/emergency/publications/{publicationId}/versions/{version}/confirmation',
      { method: 'PUT', params: paramsFor(entry), body: { reference: reference.value.trim() } })
    confirmation.value = false; reference.value = ''; await getReceipt(entry); await loadEntries()
  })
}
function revoke() {
  const entry = state.value
  if (!entry || !reason.value.trim()) return
  void perform(async () => {
    await api.json<Pub>('/publications/{publicationId}/revoke', { method: 'POST', params: paramsFor(entry),
      idempotencyKey: crypto.randomUUID(), body: { version: entry.version, reason: reason.value.trim() } })
    revokeOpen.value = false; reason.value = ''
    await loadEntries()
    if (!isSandbox.value) await getReceipt(entry)
  })
}
</script>

<template>
  <section class="emergency-issuance">
    <ElAlert v-if="error" class="issuance-error" type="error" :title="error" :closable="false" />
    <ElCard shadow="never">
      <template #header><h2>{{ t('预警通知', 'Emergency notification') }}</h2></template>
      <ElForm label-position="top" @submit.prevent="draft">
        <ElFormItem v-if="entries.length" :label="t('通知版本', 'Notification version')">
          <ElSelect v-model="selected" :clearable="isOperator" data-testid="r3-publication">
            <ElOption v-for="entry in entries" :key="entryKey(entry)" :value="entryKey(entry)"
              :label="entry.publicationId + ' @ ' + entry.version + ' · ' + approvalLabel[entry.approval]" />
          </ElSelect>
        </ElFormItem>
        <template v-if="isOperator && !state">
          <ElFormItem v-if="!isSandbox" :label="t('发送渠道', 'Delivery channel')" required>
            <ElSelect v-model="channelId" data-testid="r3-delivery-channel">
              <ElOption v-for="item in channels" :key="item.channelId" :label="item.label + ' · ' + item.kind" :value="item.channelId" />
            </ElSelect>
          </ElFormItem>
          <ElAlert v-if="!isSandbox && !channels.length" type="info" :closable="false"
            :title="t('本工程未配置正式发送渠道。', 'No operational delivery channel is configured for this project.')" />
          <ElFormItem :label="t('通知正文', 'Message')" required>
            <ElInput v-model="content" type="textarea" maxlength="6000" data-testid="r3-publication-content" />
          </ElFormItem>
          <ElButton type="primary" native-type="submit" :disabled="!content.trim() || (!isSandbox && !selectedChannel)"
            :loading="busy" data-testid="r3-save-draft">{{ t('保存草稿', 'Save draft') }}</ElButton>
        </template>
      </ElForm>
      <template v-if="state">
        <p><ElTag size="small" data-testid="r3-approval-state" :data-state="state.approval">{{ approvalLabel[state.approval] }}</ElTag></p>
        <p v-if="details" class="publication-text">{{ details.publication.content }}</p>
        <ElButton v-if="state.approval === 'draft' && isAuthorizer" type="primary"
          :disabled="!details || details.draftBy === auth.session?.accountId" :loading="busy" data-testid="r3-approve" @click="approve">
          {{ t('独立签发', 'Approve with separate account') }}
        </ElButton>
        <ElButton v-if="canDispatch" type="primary" :loading="busy" data-testid="r3-dispatch" @click="dispatch">
          {{ record?.state === 'failed' ? t('重试发送', 'Retry delivery') : isSandbox ? t('下发演练通知', 'Dispatch exercise') : t('下发通知', 'Dispatch') }}
        </ElButton>
        <ElButton v-if="mayReadDetails && details && ['draft','approved'].includes(state.approval)" :disabled="busy" @click="revokeOpen = true">
          {{ t('撤回', 'Revoke') }}
        </ElButton>
      </template>
      <ElEmpty v-else-if="!isOperator" :description="t('值班员尚未保存草稿。', 'The operator has not prepared a draft.')" />
    </ElCard>
    <ElCard shadow="never">
      <template #header><h2>{{ t('渠道回执', 'Delivery receipts') }}</h2></template>
      <template v-if="record && !isSandbox">
        <ElTag :type="record.state === 'failed' ? 'danger' : 'info'" data-testid="r3-delivery" :data-state="record.state">
          {{ deliveryLabel[record.state] }}
        </ElTag>
        <p v-if="record.resultCode"><code>{{ record.resultCode }}</code></p>
        <p v-if="record.confirmationReference">{{ record.confirmationReference }}</p>
        <p v-if="record.state === 'indeterminate'">{{ t('核实渠道记录后，登记接收方确认。', 'Check the channel record before recording recipient confirmation.') }}</p>
        <ul v-if="delivery?.attempts.length" class="delivery-attempts">
          <li v-for="item in delivery.attempts" :key="item.attempt">#{{ item.attempt }} · {{ item.finishedAt ?? item.startedAt }} · {{ item.resultCode ?? '…' }}</li>
        </ul>
        <ElButton v-if="isOperator && ['accepted','indeterminate'].includes(record.state)" size="small"
          data-testid="r3-confirm-open" @click="confirmation = true">{{ t('记录接收确认', 'Record recipient confirmation') }}</ElButton>
      </template>
      <ElTag v-else-if="isSandbox && state?.delivery === 'awaitingEvidence'" type="warning" data-testid="r3-exercise-receipt">
        {{ t('演练终端已接收', 'Exercise terminal accepted') }}
      </ElTag>
      <p v-else>{{ t('等待独立签发与下发。', 'Waiting for independent approval and dispatch.') }}</p>
    </ElCard>
  </section>
  <ElDialog v-model="confirmation" append-to-body :title="t('接收确认', 'Recipient confirmation')" width="min(94vw, 500px)">
    <ElInput v-model="reference" maxlength="500" :placeholder="t('输入接收方凭证或记录编号', 'Enter recipient evidence or reference')"
      data-testid="r3-confirm-reference" />
    <template #footer><ElButton type="primary" :disabled="!reference.trim()" :loading="busy" data-testid="r3-confirm-save" @click="confirm">
      {{ t('保存确认', 'Save confirmation') }}
    </ElButton></template>
  </ElDialog>
  <ElDialog v-model="revokeOpen" append-to-body :title="t('撤回通知', 'Revoke notification')" width="min(94vw, 500px)">
    <ElInput v-model="reason" :placeholder="t('填写撤回原因', 'Enter the reason for revocation')" />
    <template #footer><ElButton type="danger" :disabled="!reason.trim()" :loading="busy" @click="revoke">{{ t('确认撤回', 'Revoke') }}</ElButton></template>
  </ElDialog>
</template>

<style scoped>
.emergency-issuance { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:.8rem; align-items:start; }
.issuance-error { grid-column:1/-1; }
.emergency-issuance h2 { margin:0; font-size:1rem; }
.publication-text { white-space:pre-wrap; }
.delivery-attempts { max-height:180px; overflow:auto; padding-inline-start:1rem; }
@media(max-width:820px) { .emergency-issuance { grid-template-columns:1fr; } }
</style>
