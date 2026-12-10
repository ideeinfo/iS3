<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import legacyHazards from '../../../../is3-base-java/src/main/resources/terminology/legacy-hazards.json'
import { ElDatePicker, ElDrawer, ElForm, ElFormItem, ElMessage } from 'element-plus'
import { generateShortRunId } from '../../utils/autoIdentifier'
import type { components } from '../../generated/platform.openapi'
import { PlatformError } from '../../api/platformClient'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import DataTemplateBar from '../../components/DataTemplateBar.vue'
import { useDutyWorkflow } from '../duty/dutyEvidence'
import { useAnalysisWorkflow } from '../tasks/analysisWorkflow'

type Matches = components['schemas']['PlanMatches']
type PlanQuery = components['schemas']['PlanQuery']
type PlanRecord = components['schemas']['EmergencyPlanRecord']
type CreatePlanBody = components['schemas']['CreatePlanRequest']
type ListedObject = components['schemas']['ListedObject']

const { t, api, auth, project, perform, busy, error, demoClock, signal, explain } = useAnalysisWorkflow()
const workflow = useDutyWorkflow()
const defaults = computed(() => workflow.value?.query)
const activeContext = computed(() => [auth.sessionContext, project.setupState?.generation, project.setupReady].join('/'))
const current = ref<Matches>()
const storedPlans = ref<PlanRecord[]>([])
const objects = ref<ListedObject[]>([])
const registryLoading = ref(false)
const registryError = ref('')
const hazard = ref('')
const selectedObjectId = ref('*')
const point = ref('hazard')
const role = computed(() => auth.session?.role)
const canSearch = computed(() => role.value === 'operator')
const canCreatePlan = canSearch
const now = () => new Date().toISOString().replace(/\.\d+Z$/, 'Z')
const defaultTime = ref(now())
const referenceTime = computed(() => demoClock.value || defaultTime.value)
const offset = (time: string) => time.match(/(Z|[+-]\d{2}:\d{2})$/)?.[0] ?? 'Z'
const utcLabel = (time: string) => 'UTC' + (offset(time) === 'Z' ? '' : offset(time))
const date = computed({ get: () => referenceTime.value.slice(0, 10), set: value => {
  if (/^\d{4}-\d{2}-\d{2}$/.test(value)) demoClock.value = value + referenceTime.value.slice(10)
} })
const time = computed({ get: () => referenceTime.value.slice(11, 16), set: value => {
  if (/^\d{2}:\d{2}$/.test(value)) demoClock.value = date.value + 'T' + value + ':00' + offset(referenceTime.value)
} })
const canRun = computed(() => canSearch.value && project.setupReady && !registryLoading.value
  && Boolean(hazard.value.trim() && selectedObjectId.value && Number.isFinite(Date.parse(referenceTime.value))))
const selected = computed(() => current.value?.status === 'matched' ? current.value.items[0] : undefined)
const clause = computed(() => storedPlans.value.find(plan => plan.planId === selected.value?.planId && plan.version === selected.value?.version))
const hazardTerms = computed(() => workflow.value?.hazards ?? legacyHazards)
const hazardOptions = computed(() => [...new Set([...(workflow.value?.hazards ?? []).map(term => term.code),
  defaults.value?.hazard, ...storedPlans.value.map(plan => plan.hazard)]
  .filter((value): value is string => !!value))])
const objectOptions = computed(() => {
  const options = new Map<string, string>([['*', t('全工程', 'Project-wide')]])
  if (defaults.value?.objectId) options.set(defaults.value.objectId, options.get(defaults.value.objectId) ?? defaults.value.objectId)
  for (const plan of storedPlans.value) {
    if (!options.has(plan.objectId)) options.set(plan.objectId, plan.objectId)
  }
  for (const object of objects.value) options.set(String(object.objectId), object.objectId + ' · ' + object.name)
  return options
})
function hazardLabel(value: string) {
  const name = value.trim().toLowerCase()
  const term = hazardTerms.value.find(term => [term.code, term.labelZh, term.labelEn, ...(term.aliases ?? [])]
    .some(label => label.trim().toLowerCase() === name))
  return term ? t(term.labelZh, term.labelEn) : value
}

const createOpen = ref(false)
const importOpen = ref(false)
const savingPlan = ref(false)
const planFormError = ref('')
const importInputRef = ref<HTMLInputElement>()
const planForm = ref<CreatePlanBody>({
  planId: '', version: '1', hazard: '', objectId: '*', clause: '',
  condition: '', source: '', bodyText: '', validFrom: '', validUntil: '',
})
const requiredPlanFields = ['planId', 'version', 'hazard', 'objectId', 'clause', 'condition', 'source',
  'bodyText', 'validFrom', 'validUntil'] as const
const validPlan = (plan: unknown): plan is CreatePlanBody => {
  if (!plan || typeof plan !== 'object') return false
  const row = plan as Partial<CreatePlanBody>
  return requiredPlanFields.every(key => typeof row[key] === 'string' && row[key].trim())
    && Date.parse(row.validFrom!) < Date.parse(row.validUntil!)
}
const items = computed(() => [
  { id: 'hazard', title: t('灾种', 'Hazard'), detail: hazardLabel(hazard.value) || '—' },
  { id: 'asset', title: t('承灾体对象', 'Asset at risk'), detail: objectOptions.value.get(selectedObjectId.value) ?? selectedObjectId.value },
  { id: 'threshold', title: t('触发判据', 'Trigger criteria'), detail: selected.value?.condition ?? '—' },
  { id: 'plan', title: t('应急预案条款', 'Emergency plan clause'), detail: selected.value?.planId ?? '—' },
])

let registryRequest: AbortController | undefined
async function loadPlansAndObjects() {
  registryRequest?.abort()
  const request = new AbortController()
  registryRequest = request
  registryError.value = ''
  registryLoading.value = true
  const canListObjects = role.value === 'viewer' || auth.session?.allowedRoles.includes('viewer')
  try {
    const [planList, objList] = await Promise.all([
      api.json<PlanRecord[]>('/plans', { signal: request.signal }),
      canListObjects ? api.json<ListedObject[]>('/objects', { signal: request.signal }).catch(() => []) : [],
    ])
    if (request.signal.aborted) return
    storedPlans.value = planList
    objects.value = objList
  } catch (failure) {
    if (!request.signal.aborted) registryError.value = explain(failure)
  } finally {
    if (!request.signal.aborted) registryLoading.value = false
  }
}
onBeforeUnmount(() => registryRequest?.abort())

watch(activeContext, () => {
  registryRequest?.abort()
  registryError.value = ''
  registryLoading.value = false
  storedPlans.value = []
  objects.value = []
  createOpen.value = false
  importOpen.value = false
  defaultTime.value = now()
  hazard.value = defaults.value?.hazard ?? ''
  selectedObjectId.value = defaults.value?.objectId ?? '*'
  if (project.setupReady && auth.session) void loadPlansAndObjects()
}, { immediate: true })

let searchRevision = 0
watch([hazard, selectedObjectId, referenceTime, activeContext], () => {
  searchRevision += 1
  error.value = ''
  current.value = undefined
  point.value = 'hazard'
}, { flush: 'sync' })

async function search() {
  if (!canRun.value) return
  const revision = searchRevision
  const objectId = selectedObjectId.value
  const selectedHazard = hazard.value.trim()
  const reference = defaults.value
  const binding = reference?.objectId === objectId && reference.hazard === selectedHazard
    ? { eventId: reference.eventId, resultId: reference.resultId } : {}
  const query: PlanQuery = { ...binding, objectId, hazard: selectedHazard, asOf: referenceTime.value }
  current.value = undefined
  try {
    const result = await api.json<Matches>('/plans/search', { method: 'POST', signal, body: query })
    if (revision !== searchRevision || signal.aborted) return
    current.value = result
    point.value = result.status === 'matched' ? 'plan' : 'hazard'
  } catch (failure) {
    if (revision === searchRevision) throw failure
  }
}

function openPlanForm() {
  const fromIso = referenceTime.value || new Date().toISOString()
  const untilDate = new Date(Date.parse(fromIso) + 365 * 86400_000)
  planForm.value = {
    planId: generateShortRunId('PLAN'), version: '1', hazard: hazard.value, objectId: selectedObjectId.value, clause: '',
    condition: '', source: '', bodyText: '', validFrom: fromIso, validUntil: untilDate.toISOString(),
  }
  planFormError.value = ''
  createOpen.value = true
}

async function submitNewPlan() {
  if (!canCreatePlan.value || savingPlan.value || !validPlan(planForm.value)) return
  const context = activeContext.value
  savingPlan.value = true
  planFormError.value = ''
  try {
    const saved = await api.json<PlanRecord>('/plans', { method: 'POST', body: planForm.value, signal })
    if (activeContext.value !== context || signal.aborted) return
    storedPlans.value = [saved, ...storedPlans.value.filter(p => !(p.planId === saved.planId && p.version === saved.version))]
    hazard.value = saved.hazard
    selectedObjectId.value = saved.objectId
    createOpen.value = false
    ElMessage.success(t('预案条款已保存', 'Plan clause saved'))
    await loadPlansAndObjects()
  } catch (err) {
    if (activeContext.value === context && !signal.aborted)
      planFormError.value = err instanceof PlatformError ? err.message : t('预案保存失败。', 'Failed to save plan.')
  } finally {
    savingPlan.value = false
  }
}

async function importPlansFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || !canCreatePlan.value || savingPlan.value) return
  const context = activeContext.value
  savingPlan.value = true
  let imported = 0
  try {
    const text = (await file.text()).replace(/^\uFEFF/, '').trim()
    let records: unknown[]
    if (file.name.toLowerCase().endsWith('.csv')) {
      const [header, ...lines] = text.split(/\r?\n/).filter(Boolean)
      const fields = (header ?? '').split(',').map(value => value.trim())
      records = lines.map(line => {
        const cells = line.split(',').map(value => value.trim())
        return cells.length === fields.length ? Object.fromEntries(fields.map((field, index) => [field, cells[index]])) : null
      })
    } else {
      const parsed: unknown = JSON.parse(text)
      records = Array.isArray(parsed) ? parsed : [parsed]
    }
    if (!records.length || !records.every(validPlan)) {
      ElMessage.error(t('预案文件需要填写全部必填列，生效时间必须早于失效时间。',
        'Fill every required field and make sure the start time precedes the expiry.'))
      return
    }
    for (const item of records) {
      if (context !== activeContext.value || signal.aborted) return
      await api.json<PlanRecord>('/plans', { method: 'POST', body: item, signal })
      imported += 1
    }
    if (context !== activeContext.value || signal.aborted) return
    importOpen.value = false
    ElMessage.success(t('已导入预案条款 ' + imported + ' 条', 'Imported ' + imported + ' plan clauses'))
  } catch (err) {
    if (context === activeContext.value && !signal.aborted)
      ElMessage.error(err instanceof PlatformError ? err.message : t('预案导入失败，请核对模板格式。', 'Plan import failed. Check the template format.'))
  } finally {
    savingPlan.value = false
    if (imported && context === activeContext.value && !signal.aborted) await loadPlansAndObjects()
  }
}

const localTime = (value: string) => value.slice(0, 16).replace('T', ' ') + ' ' + utcLabel(value)
</script>


<template>
  <section class="suite-page" data-testid="page-P15">
    <Teleport defer to="#is3-page-actions">
      <ElButton size="small" :disabled="!canCreatePlan" data-testid="p15-import" @click="importOpen = true">
        {{ t('批量导入预案', 'Batch import plans') }}
      </ElButton>
      <ElButton type="primary" size="small" :disabled="!canCreatePlan" data-testid="p15-new-plan" @click="openPlanForm">
        {{ t('+ 新建预案条款', '+ New plan clause') }}
      </ElButton>
    </Teleport>

    <RoleActionGuard
      :required-roles="['operator']"
      action-label-zh="新建或导入应急预案条款"
      action-label-en="creating or importing emergency plan clauses"
    />

    <p v-if="error" class="suite-banner suite-error" role="alert">{{ error }}</p>
    <div class="suite-columns">
      <aside class="is3-panel suite-stack plan-filters"><h2>{{ t('检索条件', 'Search conditions') }}</h2>
        <label class="suite-field">{{ t('灾种', 'Hazard') }}
          <ElSelect v-model="hazard" filterable allow-create default-first-option
            :placeholder="t('选择或输入灾种', 'Select or enter a hazard')" data-testid="p15-hazard" data-is3-source-label>
            <ElOption v-for="option in hazardOptions" :key="option" :value="option" :label="hazardLabel(option)" />
          </ElSelect>
        </label>
        <label class="suite-field">{{ t('承灾体对象', 'Asset at risk') }}
          <ElSelect v-model="selectedObjectId" filterable allow-create data-testid="p15-object"
            :data-is3-source-label="selectedObjectId !== '*' ? '' : undefined"
            :title="objectOptions.get(selectedObjectId) ?? selectedObjectId"
            :placeholder="t('选择或输入对象编号', 'Select or enter an object ID')">
            <ElOption v-for="[value, label] in objectOptions" :key="value" :value="value" :label="label" />
          </ElSelect>
        </label>
        <div class="plan-reference">
          <label class="suite-field">{{ t('基准日期', 'Reference date') }}<ElInput v-model="date" data-testid="graph-date" type="date" :disabled="busy" /></label>
          <label class="suite-field">{{ t('时刻', 'Time') }} {{ utcLabel(referenceTime) }}<ElInput v-model="time" data-testid="graph-clock" type="time" :disabled="busy" /></label>
        </div>
        <ElButton type="primary" native-type="button" class="is3-control primary" data-testid="graph-search"
          :loading="busy" :disabled="!canRun" @click="perform(search)">{{ t('检索预案', 'Search plans') }}</ElButton>
        <p v-if="!canSearch" class="suite-muted" data-testid="p15-search-restricted">{{ t('检索需要业务运行员岗位。', 'Search requires the Operations Operator role.') }}</p>
      </aside>
      <section class="is3-panel suite-stack plan-evidence"><h2>{{ t('预案关联', 'Plan relationships') }}</h2>
        <ol class="graph" :data-match="current?.status ?? 'idle'"><li v-for="item in items" :key="item.id">
          <button type="button" class="is3-control suite-select" :aria-pressed="point === item.id" @click="point = item.id">
            <b>{{ item.title }}</b><span data-is3-source-label>{{ item.detail }}</span>
          </button>
        </li></ol>
      </section>
      <aside class="is3-panel suite-stack plan-evidence" aria-live="polite"><h2>{{ t('条款依据（四态溯源）', 'Plan evidence (4-state provenance)') }}</h2>
        <div v-if="current?.status === 'expired'" class="suite-banner suite-warn" role="status" data-testid="graph-expired">
          <ElTag size="small" type="danger">{{ t('④ 已过期或受限拦截', 'Expired / Blocked') }}</ElTag>
          <p>{{ t('预案超期，不可直接自动引用。', 'The plan has expired and cannot be cited automatically.') }}</p>
          <p v-if="current.searchedScope" class="suite-muted">{{ t('已查范围：', 'Searched scope: ') }}{{ current.searchedScope }}</p>
        </div>
        <div v-else-if="current?.status === 'noMatch'" class="suite-banner" data-testid="graph-nomatch">
          <ElTag size="small" type="info">{{ t('③ 无匹配预案', 'No match') }}</ElTag>
          <p>{{ t('没有匹配的条款。', 'No matching clause.') }}</p>
          <p v-if="current.searchedScope" class="suite-muted">{{ t('已查范围：', 'Searched scope: ') }}{{ current.searchedScope }}</p>
        </div>
        <div v-else-if="selected" class="suite-stack" data-testid="graph-match">
          <div class="suite-actions">
            <ElTag size="small" :type="current?.concurrentOverlap ? 'warning' : 'success'">
              {{ current?.concurrentOverlap
                ? t(`② 多预案并发比选（命中 ${current.items.length} 条）`, `Concurrent (${current.items.length} matched)`)
                : t('① 已审定命中', 'Approved match') }}
            </ElTag>
            <ElTag v-if="selected.docNo" size="small" type="info" effect="plain">{{ t('文号', 'Doc') }}: {{ selected.docNo }}</ElTag>
          </div>
          <strong class="suite-true">{{ selected.planId }} · {{ selected.version }}</strong>
          <p>{{ selected.clause }} · {{ selected.source }}</p>
          <p v-if="selected.approvingAuthority" class="suite-muted">
            {{ t('审定单位：', 'Authority: ') }}{{ selected.approvingAuthority }} · {{ t('条款位置：', 'Clause: ') }}{{ selected.clauseRef || selected.clause }}
          </p>
          <p>{{ selected.condition }}</p>
          <p v-if="clause">{{ t('有效起始', 'Valid from') }} · {{ localTime(clause.validFrom) }}</p>
          <p>{{ t('有效截至', 'Valid until') }} · {{ localTime(selected.validUntil) }}</p>
          <p v-if="clause">{{ clause.bodyText }}</p>
          <div v-if="current?.concurrentOverlap && current.items.length > 1" class="suite-banner" data-testid="graph-concurrent">
            <strong>{{ t('并发候选条款对比：', 'Concurrent candidate clauses:') }}</strong>
            <ul>
              <li v-for="cand in current.items" :key="`${cand.planId}:${cand.version}`">
                <code>{{ cand.planId }}@{{ cand.version }}</code> · {{ cand.clause }}（{{ cand.condition }}）
              </li>
            </ul>
          </div>
        </div>
        <p v-else>{{ t('运行检索后查看条款及有效期。', 'Search to see the matching clause and validity.') }}</p>
      </aside>
    </div>

    <section class="is3-panel suite-stack plan-registry" :aria-busy="registryLoading">
      <div class="suite-actions">
        <h2>{{ t('预案条款库', 'Project plan registry') }}</h2>
        <ElTag v-if="!registryLoading && !registryError" size="small" type="info">{{ storedPlans.length }}</ElTag>
      </div>
      <div v-if="registryError" class="suite-banner suite-error suite-actions" role="alert">
        <span>{{ registryError }}</span>
        <ElButton size="small" @click="loadPlansAndObjects">{{ t('重试', 'Retry') }}</ElButton>
      </div>
      <ViewportTable v-else :data="storedPlans" size="small" data-testid="p15-plan-table" :empty-text="registryLoading
        ? t('正在读取预案库…', 'Loading plan registry…')
        : t('当前项目尚无预案条款。', 'No plans registered for this project.')">
        <ElTableColumn prop="planId" :label="t('预案编号', 'Plan ID')" min-width="130" />
        <ElTableColumn prop="version" :label="t('版本', 'Ver')" width="60" />
        <ElTableColumn prop="hazard" :label="t('灾种', 'Hazard')" min-width="100" />
        <ElTableColumn prop="objectId" :label="t('适用对象', 'Object')" min-width="100" />
        <ElTableColumn prop="clause" :label="t('条款名称', 'Clause')" min-width="140" />
        <ElTableColumn prop="condition" :label="t('触发判据', 'Condition')" min-width="160" show-overflow-tooltip />
        <ElTableColumn prop="validUntil" :label="t('失效时刻', 'Valid Until')" min-width="150">
          <template #default="{ row }">{{ localTime(row.validUntil) }}</template>
        </ElTableColumn>
      </ViewportTable>
    </section>

    <ElDialog
      v-model="importOpen"
      :title="t('批量导入应急预案（JSON / CSV）', 'Batch Import Emergency Plans')"
      width="min(580px, 94vw)"
      append-to-body
    >
      <div class="suite-stack">
        <p class="suite-muted">
          {{ t('下载标准预案 JSON / CSV 模板按规范填报后上传，系统将自动校验有效期并登记至当前项目预案库。',
            'Download a template and upload JSON or CSV clauses to batch-register into this project.') }}
        </p>
        <DataTemplateBar category="plan" :context="{ objectId: selectedObjectId }" />
        <input ref="importInputRef" type="file" accept=".json,.csv" hidden :disabled="!canCreatePlan" @change="importPlansFile">
      </div>
      <template #footer>
        <ElButton @click="importOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" :disabled="!canCreatePlan || savingPlan" data-testid="p15-import-pick" @click="importInputRef?.click()">
          {{ t('选择 JSON / CSV 文件并导入', 'Choose file & import') }}
        </ElButton>
      </template>
    </ElDialog>

    <ElDrawer v-model="createOpen" :title="t('新建应急预案条款', 'Create Emergency Plan Clause')" size="min(480px, 95vw)">
      <ElForm label-position="top" @submit.prevent="submitNewPlan">
        <div class="suite-actions" style="gap: 10px;">
          <ElFormItem :label="t('预案编号 (planId)', 'Plan ID')" required style="flex: 1;">
            <ElInput v-model.trim="planForm.planId" data-testid="p15-form-id" />
          </ElFormItem>
          <ElFormItem :label="t('版本', 'Version')" required style="width: 90px;">
            <ElInput v-model.trim="planForm.version" />
          </ElFormItem>
        </div>
        <div class="suite-actions" style="gap: 10px;">
          <ElFormItem :label="t('适用灾种', 'Hazard')" required style="flex: 1;">
            <ElInput v-model.trim="planForm.hazard" data-testid="p15-form-hazard" />
          </ElFormItem>
          <ElFormItem :label="t('适用对象（* 通配全工程）', 'Object ID (* for all)')" required style="flex: 1;">
            <ElInput v-model.trim="planForm.objectId" data-testid="p15-form-object" />
          </ElFormItem>
        </div>
        <ElFormItem :label="t('条款标题', 'Clause title')" required>
          <ElInput v-model.trim="planForm.clause" data-testid="p15-form-clause" />
        </ElFormItem>
        <ElFormItem :label="t('触发判据 / 阈值条件', 'Trigger condition')" required>
          <ElInput v-model.trim="planForm.condition" data-testid="p15-form-condition" />
        </ElFormItem>
        <ElFormItem :label="t('预案来源文档', 'Source document')" required>
          <ElInput v-model.trim="planForm.source" data-testid="p15-form-source" />
        </ElFormItem>
        <ElFormItem :label="t('处置正文', 'Action body')" required>
          <ElInput v-model="planForm.bodyText" type="textarea" :rows="3" data-testid="p15-form-body" />
        </ElFormItem>
        <div class="suite-actions" style="gap: 10px;">
          <ElFormItem :label="t('生效时间', 'Valid from')" required style="flex: 1;">
            <ElDatePicker v-model="planForm.validFrom" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss[Z]" style="width: 100%;" />
          </ElFormItem>
          <ElFormItem :label="t('失效时间', 'Valid until')" required style="flex: 1;">
            <ElDatePicker v-model="planForm.validUntil" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss[Z]" style="width: 100%;" data-testid="p15-form-until" />
          </ElFormItem>
        </div>
        <ElAlert v-if="planFormError" :title="planFormError" type="error" show-icon :closable="false" style="margin-bottom: 10px;" />
        <div class="suite-actions">
          <ElButton @click="createOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
          <ElButton type="primary" native-type="submit" :loading="savingPlan" :disabled="!validPlan(planForm)" data-testid="p15-form-submit">
            {{ t('保存预案条款', 'Save plan clause') }}
          </ElButton>
        </div>
      </ElForm>
    </ElDrawer>
  </section>
</template>

<style scoped>
.graph { display:grid; margin:0; gap:13px; padding:0 0 0 18px; list-style:none; }
.graph li { position:relative; }
.graph li:before { content:''; position:absolute; height:calc(100% + 13px); width:2px; background:var(--line); left:-10px; }
.graph li:last-child:before { height:50%; }
.graph li:after { content:''; position:absolute; top:50%; left:-14px; width:10px; height:10px; border-radius:100%; background:var(--panel); border:2px solid var(--line); }
.graph[data-match='matched'] li:before,.graph[data-match='matched'] li:after { border-color:var(--accent); background:var(--accent); }
.graph button { display:flex; flex-wrap:wrap; justify-content:space-between; gap:8px; width:100%; text-align:start; white-space:normal; }
.graph button span { color:var(--muted); font-size:var(--type-meta); overflow-wrap:anywhere; }
.plan-filters { container-type:inline-size; }
.plan-reference { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:8px; }
.plan-filters :deep(.el-input) { min-width:0; }
.plan-evidence { min-width:0; align-content:start; overflow-wrap:anywhere; }
.plan-registry { margin-block-start:var(--gap); }
.plan-registry h2 { margin:0; }
@container (max-width:264px) { .plan-reference { grid-template-columns:minmax(0,1fr); } }
</style>
