<script setup lang="ts">
import EmergencyWorkbench from './EmergencyWorkbench.vue'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { computed, ref, shallowRef, watch } from 'vue'
import { RouterLink } from 'vue-router'
import type { RasterFrame } from '../../adapters/SceneEngineAdapter'
import { useWorkbench } from '../../workbench/context'
import ShatinEvidenceMap from './ShatinEvidenceMap.vue'
import { evidenceRaster, sourceFrames, useDutyWorkflow } from './dutyEvidence'
import { keyFor, usePageActions, type Model } from './workbenchActions'

const { api, t, auth, project, demoClock } = useWorkbench()
const duty = useDutyWorkflow()
const planQuery = computed(() => duty.value?.query)
const draftTemplate = computed(() => duty.value?.publication)
const { busy, fault, run, describe } = usePageActions()
const matches = ref<Model<'PlanMatches'> | null>(null)
const selected = ref('')
const confirmed = ref(false)
const opinion = ref('')
const publicationId = ref('')
const draft = ref<Model<'PubState'> | null>(null)
const displayedRoute = ref('')
const raster = shallowRef<RasterFrame | null>(null)
const selectedPlan = computed(() => matches.value?.items.find(item => `${item.planId}:${item.version}` === selected.value))
const role = computed(() => auth.session?.role)
const canDraft = computed(() => role.value === 'operator')
const canSearch = computed(() => canDraft.value || role.value === 'operator')
const canReview = computed(() => canDraft.value && Boolean(selectedPlan.value) && !busy.value)
const canSubmit = computed(() => canReview.value && confirmed.value && draftTemplate.value?.mode === 'sandbox' && !draft.value
  && Boolean(opinion.value.trim() && publicationId.value.trim()))

function resetReview() {
  confirmed.value = false
  draft.value = null
}

watch([duty, () => project.currentProjectId], () => {
  matches.value = null; selected.value = ''; opinion.value = ''; raster.value = null
  publicationId.value = draftTemplate.value?.publicationId ?? ''
  displayedRoute.value = duty.value?.routes?.[0]?.id ?? ''
  resetReview()
}, { immediate: true, flush: 'sync' })
watch([selected, displayedRoute], resetReview, { flush: 'sync' })
watch(publicationId, () => { draft.value = null }, { flush: 'sync' })
watch([role, demoClock], () => {
  matches.value = null
  selected.value = ''
  resetReview()
}, { flush: 'sync' })

function search() {
  const query = planQuery.value
  if (!query || !canSearch.value) return
  return run('search', async () => {
    const asOf = demoClock.value || query.asOf
    const searchingRole = role.value
    matches.value = null
    selected.value = ''
    resetReview()
    const result = await api.json<Model<'PlanMatches'>>('/plans/search', {
      method: 'POST', body: { ...query, asOf },
    })
    if (query !== planQuery.value || role.value !== searchingRole || (demoClock.value || query.asOf) !== asOf) return
    matches.value = result
    const candidate = result.items[0]
    selected.value = candidate ? `${candidate.planId}:${candidate.version}` : ''
  })
}

function overlay(show: string) {
  if (busy.value) return
  displayedRoute.value = show
}

function loadWater() {
  const spec = duty.value?.triage, workflow = duty.value
  if (!spec) return
  return run('layers', async () => {
    const manifest = await api.json<Model<'Manifest'>>('/results/{resultId}/manifest', { params: { resultId: spec.resultId } })
    if (manifest.indexKind !== 'raster' || manifest.gridVersion !== spec.gridVersion) throw new Error('Incompatible raster')
    const frames = sourceFrames(manifest, spec.timeZone)
    const cutoff = Date.parse(demoClock.value || planQuery.value?.asOf || '')
    const frame = frames.filter(value => Date.parse(value.time) <= cutoff).at(-1)
    if (!frame) throw new Error('No frame at selected time')
    const map = await evidenceRaster(api, frame.file, spec.threshold, project.setup?.flood?.scene)
    if (duty.value === workflow) raster.value = map
  })
}

function createDraft() {
  const candidate = selectedPlan.value
  const template = draftTemplate.value
  if (!candidate || !canSubmit.value || !template) return
  return run('draft', async () => {
    const id = publicationId.value.trim()
    const body: Model<'Publication'> = {
      ...template, publicationId: id,
      content: `[${candidate.planId} v${candidate.version} · ${candidate.clause}] ${displayedRoute.value ? `[route=${displayedRoute.value}] ` : ''}${opinion.value.trim()}`,
    }
    draft.value = await api.json<Model<'PubState'>>('/publications', {
      method: 'POST', body, idempotencyKey: keyFor('plan-draft', id),
    })
  })
}
</script>

<template>
  <section class="view map-page map-page-plans">
    <EmergencyWorkbench step="plans">
    <RoleActionGuard
      :required-roles="['operator']"
      action-label-zh="生成模拟预警发布草稿"
      action-label-en="drafting sandbox warning publications"
    />
    <template v-if="planQuery">
    <Teleport to="#is3-page-actions">
      <ElButton type="primary" :disabled="!!busy || !canSearch" data-testid="p20-search" @click="search">{{ t('匹配候选预案', 'Match candidate plans') }}</ElButton>
      <ElButton v-for="choice in duty?.routes" :key="choice.id" :aria-pressed="displayedRoute === choice.id"
        :type="displayedRoute === choice.id ? 'primary' : 'default'" :disabled="!!busy" :data-testid="`p20-route-${choice.id}`" @click="overlay(choice.id)">
        {{ t(choice.zh, choice.en) }}
      </ElButton>
      <ElButton v-if="duty?.mapAsset && duty.triage?.index.row != null" :disabled="!!busy" @click="loadWater">{{ t('叠加水深', 'Overlay water depth') }}</ElButton>
    </Teleport>
    <p v-if="fault" class="fault" role="alert" data-testid="p20-error">{{ describe(fault) }}</p>
    <div class="grid three evidence-layout" :class="{ 'viewport-layout': duty?.mapAsset, 'plan-summary': !duty?.mapAsset }">
      <FloatingGlassWing :title="t('匹配依据', 'Matching evidence')">
        <section class="panel"><div class="panel-title"><h2>{{ t('匹配依据', 'Matching evidence') }}</h2><span class="badge">{{ planQuery.eventId || planQuery.objectId }}</span></div>
        <p v-if="!canSearch" class="hint">{{ t('当前岗位可查看已有证据。', 'This role can view evidence.') }}</p>
        <p v-else-if="!matches" class="hint">{{ t('按所选对象和成果匹配有效预案。', 'Match active plans to this object and result.') }}</p>
        <p v-else-if="matches.status !== 'matched'" class="hint" role="status">{{ matches.status === 'expired' ? t('匹配预案已过有效期。', 'Matching plans have expired.') : t('没有匹配的标准预案。', 'No matching reference plans.') }}</p>
        <fieldset v-else class="candidates"><legend class="muted">{{ t('适用条款', 'Applicable clauses') }}</legend>
          <ElRadioGroup v-model="selected" class="plan-choices" :disabled="!!busy">
          <div v-for="item in matches.items" :key="`${item.planId}:${item.version}`" class="list-entry" data-testid="p20-plan">
            <ElRadio :value="`${item.planId}:${item.version}`"><strong>{{ item.planId }} v{{ item.version }}</strong></ElRadio>
            <span>{{ item.clause }}</span><span>{{ item.condition }}</span>
            <span class="muted">{{ t('来源', 'Source') }} · {{ item.source }}</span>
            <span class="muted">{{ t('有效至', 'Valid until') }} <time :datetime="item.validUntil">{{ item.validUntil }}</time></span>
          </div>
          </ElRadioGroup>
        </fieldset></section>
      </FloatingGlassWing>
      <section class="panel evidence-map-panel"><div class="panel-title"><h2>{{ duty?.mapAsset ? t('疏散路线叠加','Evacuation route overlay') : t('匹配范围','Matching scope') }}</h2><span class="badge">{{ planQuery.objectId }}</span></div>
        <div v-if="duty?.mapAsset" class="evidence-map-wrapper" :data-route="displayedRoute" data-testid="p20-map"><ShatinEvidenceMap :asset="duty.mapAsset" interactive :route="displayedRoute" :raster="raster" /></div>
        <dl v-else class="values"><dt>{{ t('对象','Object') }}</dt><dd>{{ planQuery.objectId }}</dd><dt>{{ t('成果','Result') }}</dt><dd>{{ planQuery.resultId || '—' }}</dd><dt>{{ t('灾情','Hazard') }}</dt><dd>{{ planQuery.hazard }}</dd></dl>
        <p v-if="raster"  class="hint"><span class="badge warning">{{ t('受阻筛查参考', 'Access screening threshold') }} · {{ duty?.triage?.threshold }} {{ duty?.triage?.unit }}</span></p>
        <p v-if="duty?.routes?.length" class="hint">{{ t('折线来自受控步行路网样本，末端圆点为示例目标。', 'Lines use the controlled pedestrian network sample. The endpoint dot marks the example destination.') }}</p></section>
      <FloatingGlassWing v-if="draftTemplate" side="right" :title="t('形成模拟草稿', 'Prepare a sandbox draft')">
        <ElForm class="panel" label-position="top" @submit.prevent="createDraft"><div class="panel-title"><h2>{{ t('形成模拟草稿', 'Prepare a sandbox draft') }}</h2></div>
        <label class="field">{{ t('草稿编号', 'Draft ID') }}<ElInput v-model="publicationId" :disabled="!canReview" required data-testid="p20-draft-id" /></label>
        <label class="field">{{ t('人工研判意见', 'Operator assessment') }}<ElInput type="textarea" v-model="opinion" :disabled="!canReview" rows="4" required data-testid="p20-opinion" /></label>
        <ElCheckbox v-model="confirmed" class="confirm" :disabled="!canReview" data-testid="p20-confirm-plan">
          {{ duty?.routes?.length ? t('已核对所选条款和路线限制','Reviewed the selected clause and route limits') : t('已核对所选条款与适用范围','Reviewed the selected clause and scope') }}
        </ElCheckbox>
        <p v-if="!canDraft" class="hint">{{ t('仅值守岗可生成模拟草稿。', 'Only duty officers can create sandbox drafts.') }}</p>
        <p class="hint">{{ t('目标为隔离沙箱终端', 'Target: isolated sandbox terminal') }} <code>{{ draftTemplate.target }}</code></p>
        <div class="actions"><ElButton type="primary" native-type="submit" class="control primary" :disabled="!canSubmit" data-testid="p20-create-draft">{{ t('生成模拟草稿', 'Create sandbox draft') }}</ElButton>
          <RouterLink v-if="draft" class="control" :to="{ path: '/duty/issuance', query: { publication: draft.publicationId } }">{{ t('打开授权签发', 'Open authorization') }} →</RouterLink></div>
        <p v-if="draft" class="hint" role="status" data-testid="p20-draft-state" :data-state="draft.approval">{{ draft.publicationId }} v{{ draft.version }} · {{ t('草稿待审 · 受控沙箱', 'Awaiting approval · Sandbox') }}</p>
      </ElForm>
      </FloatingGlassWing>
    </div>
    </template>
    <ElEmpty v-else :description="t('当前工程项目暂无此功能所需的资料。', 'This project has no inputs for this view.')" />
    </EmergencyWorkbench>
  </section>
</template>

<style scoped>.plan-choices { display: grid; width: 100%; }.candidates { margin:0; padding:0; border:0; min-width:0; }.candidates .list-entry { margin-top:7px; }.confirm { display:flex; gap:5px; align-items:center; margin-top:8px; }.layers { margin:0 0 8px; }
.map-page { height: 100%; display: flex; flex-direction: column; min-height: 0; }
.evidence-layout { position: relative; min-height: 390px; }
.evidence-map-panel { height: 100%; min-height: 0; display: flex; flex-direction: column; }
.evidence-map-panel > .panel-title { padding-inline: min(31%, 285px); }
@media (max-width: 720px) {
  .map-page, .evidence-layout, .evidence-map-panel { height: auto; }
  .evidence-map-panel > .panel-title { padding-inline: 0; }
  .evidence-layout > :deep(.floating-glass-wing) { position: relative; width: auto; inset: auto; }
}

.map-page-plans .evidence-layout { flex: 1; }
.plan-summary { align-items: start; }
.plan-summary .evidence-map-panel { height: auto; }
.plan-summary .evidence-map-panel > .panel-title { padding-inline: 0; }
.plan-summary > :deep(.floating-glass-wing) { position: static; width: auto; max-width: none; }
.evidence-map-wrapper { flex: 1; display: flex; min-height: 0; }
</style>
