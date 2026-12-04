<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { useWorkbench } from '../../workbench/context'
import { useDutyWorkflow } from './dutyEvidence'
import { keyFor, usePageActions, type Model } from './workbenchActions'

type Action = 'approve' | 'dispatch' | 'delivered' | 'displayed' | 'revoke'
const { api, auth, project, bearer, demoClock, t } = useWorkbench()
const route = useRoute()
const { busy, fault, run, describe } = usePageActions()
const duty = useDutyWorkflow()
const template = computed(() => duty.value?.publication)
const recipient = computed(() => details.value?.publication.target ?? template.value?.target)
const id = ref('')
watch([() => route.query.publication, template, () => project.currentProjectId], ([query, declaration]) => {
  id.value = typeof query === 'string' ? query : declaration?.publicationId ?? ''
}, { immediate: true })
const version = ref('')
const state = ref<Model<'PubState'> | null>(null)
const details = ref<Model<'PublicationDetails'> | null>(null)
const recordedDelivery = ref(false)
const reason = ref('')
const confirmRevoke = ref(false)
const includeProof = ref(true)
const identity = computed(() => auth.session)
const mayReadDetails = computed(() => identity.value?.role === 'duty' || identity.value?.role === 'authorizer')
const selectedVersion = computed(() => version.value.trim())
const mayRevoke = computed(() => mayReadDetails.value && !selectedVersion.value && state.value
  && state.value.approval !== 'revoked' && Boolean(reason.value.trim()))
const planReference = computed(() => details.value?.publication.content.match(
  /^\[([^\]\n]+ v[^\]\n]+ · [^\]\n]+)\](?: \[route=[^\]\n]+\])?/u,
)?.[1])
let lookupRevision = 0

function clearResult() {
  state.value = null
  details.value = null
  recordedDelivery.value = false
}

watch([bearer, id, version, demoClock], () => {
  lookupRevision += 1
  clearResult()
  fault.value = null
  reason.value = ''
  confirmRevoke.value = false
}, { flush: 'sync' })
onBeforeUnmount(() => { lookupRevision += 1 })

function readDetails(publicationId: string, publicationVersion: string) {
  return api.json<Model<'PublicationDetails'>>('/publications/{publicationId}/versions/{version}/details',
    { params: { publicationId, version: publicationVersion } })
}

function showDetails(result: Model<'PublicationDetails'>) {
  details.value = result
  state.value = result.state
}

function refresh() {
  return run('load', async () => {
    const publicationId = id.value.trim()
    if (!publicationId) return
    const revision = ++lookupRevision
    clearResult()
    try {
      if (selectedVersion.value) {
        const result = await readDetails(publicationId, selectedVersion.value)
        if (lookupRevision === revision) showDetails(result)
        return
      }
      const current = await api.json<Model<'PubState'>>('/publications/{publicationId}', { params: { publicationId } })
      if (lookupRevision !== revision) return
      if (mayReadDetails.value) {
        const result = await readDetails(current.publicationId, current.version)
        if (lookupRevision === revision) showDetails(result)
      } else {
        state.value = current
      }
    } catch (error) {
      if (lookupRevision === revision) throw error
    }
  })
}

function submit(action: Action) {
  return run(action, async () => {
    const previous = state.value
    if (!previous || selectedVersion.value) return
    const revision = lookupRevision
    const options = { method: 'POST' as const, params: { publicationId: previous.publicationId },
      idempotencyKey: keyFor(action, previous.publicationId) }
    const body = { version: previous.version }
    try {
      let result: Model<'PubState'>
      if (action === 'approve') {
        result = await api.json('/publications/{publicationId}/approve', { ...options, body })
      } else if (action === 'dispatch') {
        result = await api.json('/publications/{publicationId}/dispatch', { ...options, body })
      } else if (action === 'revoke') {
        if (!mayRevoke.value) return
        result = await api.json('/publications/{publicationId}/revoke', { ...options, body: { ...body, reason: reason.value.trim() } })
      } else {
        const recipe = action === 'delivered' ? duty.value?.delivered : duty.value?.displayed
        if (!recipe) return
        const { evidenceRef, ...data } = recipe
        const receipt = includeProof.value && evidenceRef ? recipe : data
        result = await api.json('/publications/{publicationId}/receipts', { ...options, body: receipt })
      }
      if (lookupRevision !== revision) return
      details.value = null
      state.value = result
      recordedDelivery.value ||= action === 'delivered'
      if (mayReadDetails.value) {
        const updated = await readDetails(result.publicationId, result.version)
        if (lookupRevision === revision) showDetails(updated)
      }
    } catch (error) {
      if (lookupRevision === revision) throw error
    }
  })
}

function revokeConfirmed() {
  confirmRevoke.value = false
  void submit('revoke')
}

const approvalTone = computed(() => {
  switch (state.value?.approval) {
    case 'approved': return 'success'
    case 'draft': return 'warning'
    case 'expired': return 'danger'
    default: return 'info'
  }
})
const approvalLabel = computed(() => {
  switch (state.value?.approval) {
    case 'draft': return t('草稿待审', 'Draft pending review')
    case 'approved': return t('已独立批准', 'Independently approved')
    case 'revoked': return t('已撤回', 'Revoked')
    case 'expired': return t('已超过有效期', 'Expired')
    default: return t('尚未读取', 'Not loaded')
  }
})
const deliveryLabel = computed(() => {
  switch (state.value?.delivery) {
    case 'evidenced': return t('沙箱终端已实显', 'Sandbox display verified')
    case 'awaitingEvidence': return recordedDelivery.value || details.value?.receipts.some(receipt => receipt.stage === 'delivered')
      ? t('已送达，待核实', 'Delivered, awaiting evidence') : t('等待终端证明', 'Awaiting terminal evidence')
    case 'failed': return t('终端处理失败', 'Terminal processing failed')
    default: return t('未分发', 'Not dispatched')
  }
})

const receiptSteps = computed(() => {
  const receipts = details.value?.receipts ?? []
  const stages = [
    { stage: 'accepted', title: t('分发已受理', 'Dispatch accepted'), empty: t('无分发受理记录', 'No dispatch acceptance recorded') },
    { stage: 'delivered', title: t('网络通道已送达', 'Delivered'), empty: t('无送达记录', 'No delivery record') },
    { stage: 'displayed', title: t('终端实显已核验', 'Display verified'), empty: t('无已核验实显凭证', 'No verified display evidence') },
    { stage: 'broadcast', title: t('终端播报已核验', 'Broadcast verified') },
    { stage: 'failed', title: t('终端处理失败', 'Terminal processing failed') },
  ]
  return stages.map(step => ({ ...step, records: receipts.filter(receipt => receipt.stage === step.stage) }))
    .filter(step => step.empty || step.records.length)
})
const canReceipt = computed(() => identity.value?.role === 'adapter' && !selectedVersion.value && state.value?.approval === 'approved' && state.value.delivery !== 'pending')
</script>

<template>
  <section class="view">
    <RoleActionGuard
      :required-roles="['authorizer']"
      action-label-zh="独立审批签发或撤回预警单"
      action-label-en="approving or revoking warning publications"
      dual-auth-notice-zh="根据双岗独立授权合规红线，审批签发（authorizer）必须由独立签发岗账号登录执行，禁止与草拟岗（duty）或 admin 同账号自审。"
      dual-auth-notice-en="Dual-control compliance requires a separate Authorizer account to approve or revoke publications."
    />
    <template v-if="template || typeof route.query.publication === 'string'">
    <Teleport to="#is3-page-actions">
      <RouterLink class="control" to="/duty/plans">{{ t('返回候选预案', 'Back to candidate plans') }}</RouterLink>
    </Teleport>
    <ElSteps class="publication-steps" :active="2" simple finish-status="success">
      <ElStep :title="t('灾情筛查', 'Screening')" />
      <ElStep :title="t('预案选定', 'Plan selected')" />
      <ElStep :title="t('授权签发', 'Authorization')" />
    </ElSteps>
    <ElAlert v-if="state?.mode === 'operational'" :title="t('正式发布通道', 'Operational publication channel')" :closable="false" show-icon />
    <ElAlert v-else :title="t('受控沙箱通道','Controlled sandbox channel') + (recipient ? ' · ' + recipient : '')" :closable="false" show-icon />
    <p v-if="fault" class="fault" role="alert" data-testid="p21-error">{{ describe(fault) }}</p>
    <div class="grid three issuance-grid">
      <section class="panel"><div class="panel-title"><h2>{{ t('签发单查询', 'Publication lookup') }}</h2></div>
        <ElForm label-position="top" @submit.prevent="refresh">
          <ElFormItem :label="t('签发单编号', 'Publication ID')">
            <ElInput v-model="id" :disabled="!!busy" data-testid="p21-publication" :placeholder="template?.publicationId" />
          </ElFormItem>
          <ElFormItem :label="t('版本', 'Version')">
            <ElInput v-model="version" :disabled="!!busy" data-testid="p21-version"
              :placeholder="t('留空查看最新版本', 'Leave blank for the latest version')" />
          </ElFormItem>
          <ElButton native-type="submit" :disabled="!!busy || !id.trim()" data-testid="p21-load">
            {{ t('查询', 'Look up') }}
          </ElButton>
        </ElForm>
        <div v-if="state" class="list-entry result">
          <strong>{{ state.publicationId }} · v{{ state.version }}</strong>
          <ElTag :type="approvalTone" data-testid="p21-approval" :data-state="state.approval">{{ approvalLabel }}</ElTag>
        </div>
        <p class="hint reference-time">{{ t('校验时间', 'Reference time') }} <code>{{ demoClock }}</code></p>
        <RouterLink class="control" to="/ops/audit-and-shells" data-testid="p21-sim-clock">{{ t('设置模拟时间', 'Set simulation time') }} →</RouterLink></section>

      <section class="panel"><div class="panel-title"><h2>{{ t('授权复核', 'Authorization review') }}</h2></div>
        <ElAlert v-if="details && selectedVersion" data-testid="p21-history" :closable="false" show-icon
          :title="t('指定版本仅供查看。留空可处理最新版本。', 'The selected version is read-only. Clear the version to work on the latest one.')" />
        <p class="hint">{{ t('草拟和批准须由两人分别完成。', 'Drafting and approval require two different people.') }}</p>
        <dl class="review-details">
          <template v-if="details">
            <dt>{{ t('草拟账号', 'Drafting account') }}</dt>
            <dd>{{ details.draftBy }}</dd>
          </template>
          <dt>{{ t('当前登录用户', 'Signed-in user') }}</dt>
          <dd>{{ identity?.displayName ?? '—' }}</dd>
          <template v-if="details">
            <dt>{{ t('签发账号', 'Approving account') }}</dt>
            <dd>{{ details.approvedBy ?? '—' }}</dd>
            <dt>{{ t('批准时间', 'Approval time') }}</dt>
            <dd><time v-if="details.approvedAt" :datetime="details.approvedAt">{{ details.approvedAt }}</time><span v-else>—</span></dd>
            <dt>{{ t('预案条款', 'Plan clause') }}</dt>
            <dd>{{ planReference ?? t('无已记录的预案条款', 'No recorded plan clause') }}</dd>
            <dt>{{ t('目标终端', 'Target terminal') }}</dt>
            <dd>{{ details.publication.target }}</dd>
            <dt>{{ t('有效期至', 'Valid until') }}</dt>
            <dd><time :datetime="details.publication.expiresAt">{{ details.publication.expiresAt }}</time></dd>
          </template>
          <template v-if="state">
            <dt>{{ t('签发单版本', 'Publication version') }}</dt>
            <dd>{{ state.publicationId }} · v{{ state.version }}</dd>
            <dt>{{ t('发布通道', 'Channel') }}</dt>
            <dd>{{ state.mode === 'operational' ? t('正式发布通道', 'Operational') : recipient ?? '—' }}</dd>
          </template>
        </dl>
        <div v-if="details" class="publication-content">
          <strong>{{ t('预警正文', 'Warning text') }}</strong>
          <p data-testid="p21-content">{{ details.publication.content }}</p>
        </div>
        <p v-else-if="state && !mayReadDetails" class="hint">
          {{ t('当前岗位可查看状态摘要。', 'Your role can view the status summary.') }}
        </p>
        <div class="actions"><ElButton type="primary" :disabled="!!busy || identity?.role !== 'authorizer' || !!selectedVersion || state?.approval !== 'draft'" data-testid="p21-approve" @click="submit('approve')">{{ t('批准此版本', 'Approve this version') }}</ElButton></div>
        <label class="field revoke">{{ t('撤回原因', 'Revocation reason') }}<ElInput v-model="reason" type="textarea" :autosize="{ minRows: 2, maxRows: 4 }"
          data-testid="p21-reason" :disabled="!!selectedVersion || !mayReadDetails || !!busy" /></label>
        <div class="actions"><ElButton type="danger" plain :disabled="!!busy || !mayRevoke" data-testid="p21-revoke" @click="confirmRevoke = true">{{ t('撤回预警指令', 'Revoke publication') }}</ElButton></div>
      </section>

      <section class="panel"><div class="panel-title"><h2>{{ t('终端回执', 'Terminal receipts') }}</h2></div>
        <p class="badge" role="status" data-testid="p21-delivery" :data-state="state?.delivery">{{ deliveryLabel }}</p>
        <div class="actions"><ElButton :disabled="!!busy || identity?.role !== 'worker' || !!selectedVersion || !state || state.approval === 'draft'" data-testid="p21-dispatch" @click="submit('dispatch')">
          {{ state?.approval === 'revoked' || state?.approval === 'expired' ? t('检查分发拦截', 'Check dispatch rejection') : t('模拟分发', 'Dispatch to simulator') }}</ElButton></div>
        <ElTimeline v-if="details" class="terminal">
          <ElTimelineItem v-for="step in receiptSteps" :key="step.stage"
            :type="step.records.length ? step.stage === 'failed' ? 'danger' : 'success' : 'info'" :hollow="!step.records.length"
            :data-testid="`p21-receipt-${step.stage}`" :data-recorded="String(!!step.records.length)">
            <template v-if="step.records.length">
              <strong>{{ step.title }}</strong>
              <ul class="receipt-records">
                <li v-for="receipt in step.records" :key="receipt.receiptId">
                  <span>{{ receipt.receiptId }}</span>
                  <time :datetime="receipt.occurredAt">{{ receipt.occurredAt }}</time>
                  <ElTag v-if="receipt.evidenceRef" type="success">{{ receipt.evidenceRef.assetId }} v{{ receipt.evidenceRef.version }}</ElTag>
                </li>
              </ul>
            </template>
            <span v-else>{{ step.empty }}</span>
          </ElTimelineItem>
        </ElTimeline>
        <RouterLink v-if="state?.delivery === 'evidenced' && !selectedVersion" class="control"
          :to="{ path: '/scenes/quad-sync', query: { publication: state.publicationId } }">
          {{ t('在联动视区核对实显', 'Review display in synchronized views') }}
        </RouterLink>
        <div class="list terminal"><div class="list-entry"><strong>{{ t('送达记录', 'Delivery receipt') }}</strong><span class="muted">{{ t('只有送达，仍需终端实显证明。', 'Delivery still requires proof of display.') }}</span>
          <ElButton :disabled="!!busy || !canReceipt || !duty?.delivered" data-testid="p21-delivered" @click="submit('delivered')">{{ t('登记送达', 'Record delivery') }}</ElButton></div>
          <div class="list-entry"><strong>{{ t('实显证明', 'Display evidence') }}</strong><ElCheckbox v-model="includeProof" data-testid="p21-proof" :disabled="!!selectedVersion">
            {{ t('附送终端证明','Attach terminal evidence') }}
            <small v-if="duty?.displayed?.evidenceRef">{{ duty.displayed.evidenceRef.assetId }} · v{{ duty.displayed.evidenceRef.version }}</small>
          </ElCheckbox>
            <ElButton type="primary" :disabled="!!busy || !canReceipt || !duty?.displayed" data-testid="p21-displayed" @click="submit('displayed')">{{ t('提交实显回执', 'Submit display receipt') }}</ElButton></div></div>
      </section>
    </div>
    </template>
    <ElEmpty v-else :description="t('当前工程项目暂无此功能所需的资料。', 'This project has no inputs for this view.')" />
    <ElDialog v-model="confirmRevoke" :title="t('确认撤回预警', 'Confirm revocation')" width="min(490px, 94vw)" append-to-body>
      <p v-if="state"><strong>{{ state.publicationId }} · v{{ state.version }}</strong></p>
      <p class="p21-revoke-reason">{{ reason }}</p>
      <p>{{ t('撤回后停止继续分发，原正文和回执保留。', 'Revocation stops further dispatch. The publication and receipts are retained.') }}</p>
      <template #footer>
        <ElButton @click="confirmRevoke = false">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="danger" :disabled="!mayRevoke || !!busy" data-testid="p21-revoke-confirm"
          @click="revokeConfirmed">{{ t('确认撤回', 'Revoke this version') }}</ElButton>
      </template>
    </ElDialog>
  </section>
</template>

<style scoped>
.p21-revoke-reason { white-space: pre-wrap; overflow-wrap: anywhere; }
.publication-steps { padding: 6px 12px; }
.view { container-type: inline-size; }
.view .issuance-grid { align-items: start; grid-template-columns: minmax(0, .85fr) minmax(0, 1.5fr) minmax(0, 1fr); }
.issuance-grid > .panel { min-width: 0; overflow-wrap: anywhere; }
.review-details { display: grid; grid-template-columns: minmax(0, .82fr) minmax(0, 1.18fr); gap: 6px 10px; margin: 10px 0; }
.reference-time { display: grid; gap: 2px; }
.terminal .el-checkbox { height: auto; min-height: 26px; align-items: flex-start; margin-inline-end: 0; }
.terminal :deep(.el-checkbox__label) { min-width: 0; white-space: normal; overflow-wrap: anywhere; line-height: 1.4; }
.terminal :deep(.el-checkbox__label small) { display: block; color: var(--muted); font-size: var(--type-meta); }
.review-details dt { color: var(--muted); }
.review-details dd { color: var(--text); font-weight: 550; margin: 0; overflow-wrap: anywhere; }
.publication-content { background: var(--accent-soft); border-radius: 6px; padding: 10px 12px; }
.publication-content p { margin: 4px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.receipt-records { margin: 4px 0 0; padding: 0; list-style: none; }
.receipt-records li { display: flex; flex-wrap: wrap; gap: 3px 7px; overflow-wrap: anywhere; }
.receipt-records time { color: var(--muted); }
.result { background: var(--accent-soft); display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.terminal.el-timeline { padding-inline-start: 12px; }
.terminal, .result, .revoke { margin-top: 10px; }
@container (max-width: 890px) {
  .view .issuance-grid { grid-template-columns: minmax(0, 1fr) minmax(0, 1.4fr); }
  .issuance-grid > .panel:last-child { grid-column: 1 / -1; }
}
@container (max-width: 610px) { .view .issuance-grid { grid-template-columns: minmax(0, 1fr); } }
</style>
