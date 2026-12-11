<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElAlert, ElButton, ElCard, ElDialog, ElEmpty, ElForm, ElFormItem, ElInput, ElInputNumber, ElOption, ElSelect, ElSwitch, ElTable, ElTableColumn } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import type { ListedObject } from '../projects/projectCatalog'

type Rule = components['schemas']['MonitoringRule']
type Change = components['schemas']['MonitoringRuleChange']
type Measurement = components['schemas']['IotMeasurementVersion']
const props = defineProps<{ points: ListedObject[] }>()
const { api, auth, bearer, t } = useWorkbench()
const rules = ref<Rule[]>([])
const measurements = ref<Measurement[]>([])
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const note = ref('')
const open = ref(false)
const editId = ref('')
const scope = ref<'point' | 'measurement'>('point')
const metric = ref('')
const blank = (): Change => ({ name: '', pointId: '', kind: 'threshold', severity: 'warning', direction: 'above',
  limit: undefined, unit: '', enabled: true })
const form = ref<Change>(blank())
const canWrite = computed(() => auth.session?.role === 'project_admin' || auth.session?.role === 'iot_engineer')
const kinds = computed(() => ({ threshold: t('阈值', 'Threshold'), rate: t('变化速率', 'Rate of change'), offline: t('断线超时', 'Offline timeout') }))
const levels = computed(() => ({ notice: t('注意', 'Advisory'), warning: t('预警', 'Warning'), alarm: t('告警', 'Alarm'), critical: t('危急', 'Critical') }))
const metricKey = (item: Measurement) => JSON.stringify([String(item.measurementCode), String(item.version)])
const selectedMetric = computed(() => measurements.value.find(item => metricKey(item) === metric.value))
watch(selectedMetric, value => { if (scope.value === 'measurement' && value) form.value.unit = value.unit })

async function load(signal?: AbortSignal) {
  loading.value = true
  error.value = ''
  try {
    rules.value = await api.json<Rule[]>('/monitoring/alert-rules', { signal })
  } catch (failure) {
    if (!signal?.aborted) error.value = failure instanceof PlatformError ? failure.message : t('读取告警配置失败。', 'Failed to load alert rules.')
  } finally {
    if (!signal?.aborted) loading.value = false
  }
}
watch(bearer, (session, _, cleanup) => {
  const request = new AbortController()
  cleanup(() => request.abort())
  rules.value = []; measurements.value = []; open.value = false; note.value = ''
  if (!session) return
  void load(request.signal)
  if (canWrite.value) {
    void api.json<Measurement[]>('/iot/measurement-versions', { signal: request.signal })
      .then(rows => { if (!request.signal.aborted) measurements.value = rows })
      .catch(() => {})
  }
}, { immediate: true })

function show(item?: Rule) {
  error.value = ''; note.value = ''
  editId.value = item?.ruleId ?? ''
  scope.value = item?.measurementCode ? 'measurement' : 'point'
  metric.value = item?.measurementCode ? JSON.stringify([String(item.measurementCode), String(item.measurementVersion)]) : ''
  form.value = item ? { name: item.name, pointId: item.pointId ?? '', expectedRevision: item.revision, kind: item.kind,
    severity: item.severity, direction: item.direction ?? 'above', limit: item.limit ?? undefined, unit: item.unit ?? '',
    windowSeconds: item.windowSeconds ?? undefined, enabled: item.enabled } : { ...blank(), pointId: props.points[0]?.objectId ? String(props.points[0].objectId) : '' }
  open.value = true
}
async function save() {
  error.value = ''; note.value = ''
  const { kind, severity, direction, limit, unit, windowSeconds, enabled, expectedRevision, name, pointId } = form.value
  const scoped = scope.value === 'point' ? { pointId } : { measurementCode: selectedMetric.value?.measurementCode,
    measurementVersion: selectedMetric.value?.version }
  const body: Change = {
    name: name.trim(), kind, severity, enabled, expectedRevision, ...scoped,
    direction: kind === 'offline' ? undefined : direction,
    limit: kind === 'offline' ? undefined : limit,
    unit: kind === 'offline' ? undefined : unit?.trim(),
    windowSeconds: kind === 'threshold' ? undefined : windowSeconds,
  }
  if (!body.name || (!body.pointId && !body.measurementCode)
    || kind !== 'offline' && (!Number.isFinite(body.limit) || !body.unit)
    || kind !== 'threshold' && (!Number.isInteger(body.windowSeconds) || Number(body.windowSeconds) < 1)) {
    error.value = t('请填写范围和有效的规则参数。', 'Enter a scope and valid rule parameters.')
    return
  }
  saving.value = true
  try {
    await (editId.value
      ? api.json<Rule>('/monitoring/alert-rules/{ruleId}', { method: 'PUT', params: { ruleId: editId.value }, body })
      : api.json<Rule>('/monitoring/alert-rules', { method: 'POST', body }))
    open.value = false
    await load()
    note.value = t('规则已保存。', 'Rule saved.')
  } catch (failure) {
    error.value = failure instanceof PlatformError ? failure.message : t('保存规则失败。', 'Failed to save rule.')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <ElCard shadow="never">
    <template #header>
      <div class="rules-header">
        <h2>{{ t('告警规则', 'Alert rules') }}</h2>
        <ElButton v-if="canWrite" type="primary" data-testid="r3-add-rule" @click="show()">{{ t('新增规则', 'Add rule') }}</ElButton>
      </div>
    </template>
    <ElAlert v-if="error && !open" type="error" :title="error" :closable="false" />
    <p v-if="note" role="status">{{ note }}</p>
    <ElEmpty v-if="!rules.length && !loading" :description="t('尚无告警规则。', 'No alert rules yet.')" />
    <ElTable v-else v-loading="loading" :data="rules" row-key="ruleId" data-testid="r3-rules">
      <ElTableColumn prop="name" :label="t('规则名称', 'Rule name')" min-width="150" />
      <ElTableColumn :label="t('作用范围', 'Scope')" min-width="125">
        <template #default="{ row }">{{ row.pointId ?? `${row.measurementCode} @ ${row.measurementVersion}` }}</template>
      </ElTableColumn>
      <ElTableColumn :label="t('类型', 'Type')" min-width="118"><template #default="{ row }">{{ kinds[(row as Rule).kind] }}</template></ElTableColumn>
      <ElTableColumn :label="t('等级', 'Severity')"><template #default="{ row }">{{ levels[(row as Rule).severity] }}</template></ElTableColumn>
      <ElTableColumn :label="t('状态', 'Status')">
        <template #default="{ row }">{{ row.enabled ? t('已启用', 'Enabled') : t('已停用', 'Disabled') }}</template>
      </ElTableColumn>
      <ElTableColumn v-if="canWrite" :label="t('操作', 'Actions')" width="110">
        <template #default="{ row }"><ElButton size="small" @click="show(row as Rule)">{{ t('编辑', 'Edit') }}</ElButton></template>
      </ElTableColumn>
    </ElTable>
  </ElCard>
  <ElDialog v-model="open" append-to-body :title="t('规则配置', 'Rule configuration')" width="min(95vw, 580px)">
    <ElAlert v-if="error" type="error" :title="error" :closable="false" />
    <ElForm class="rule-form" label-position="top" @submit.prevent="save">
      <ElFormItem :label="t('规则名称', 'Rule name')" required><ElInput v-model="form.name" data-testid="r3-rule-name" maxlength="120" /></ElFormItem>
      <ElFormItem :label="t('作用范围', 'Scope')">
        <ElSelect v-model="scope" data-testid="r3-rule-scope">
          <ElOption value="point" :label="t('按测点', 'By point')" />
          <ElOption value="measurement" :label="t('按测量项', 'By measurement type')" :disabled="!measurements.length" />
        </ElSelect>
      </ElFormItem>
      <ElFormItem v-if="scope === 'point'" :label="t('测点', 'Point')" required>
        <ElSelect v-model="form.pointId" filterable data-testid="r3-rule-point">
          <ElOption v-for="item in points" :key="String(item.objectId)" :value="String(item.objectId)" :label="item.name + ' · ' + item.objectId" />
        </ElSelect>
      </ElFormItem>
      <ElFormItem v-else :label="t('测量项版本', 'Measurement version')" required>
        <ElSelect v-model="metric" filterable>
          <ElOption v-for="item in measurements" :key="metricKey(item)" :label="item.label + ' @ ' + item.version" :value="metricKey(item)" />
        </ElSelect>
      </ElFormItem>
      <ElFormItem :label="t('规则类型', 'Rule type')">
        <ElSelect v-model="form.kind" data-testid="r3-rule-kind">
          <ElOption v-for="(label, id) in kinds" :key="id" :label="label" :value="id" />
        </ElSelect>
      </ElFormItem>
      <ElFormItem :label="t('告警等级', 'Severity')">
        <ElSelect v-model="form.severity"><ElOption v-for="(label, id) in levels" :key="id" :label="label" :value="id" /></ElSelect>
      </ElFormItem>
      <ElFormItem v-if="form.kind !== 'offline'" :label="t('比较方向', 'Direction')">
        <ElSelect v-model="form.direction"><ElOption value="above" :label="t('达到或超过', 'At or above')" />
          <ElOption value="below" :label="t('达到或低于', 'At or below')" /></ElSelect>
      </ElFormItem>
      <ElFormItem v-if="form.kind !== 'offline'" :label="form.kind === 'rate' ? t('窗口内变化量', 'Change over window') : t('阈值', 'Limit')" required>
        <ElInputNumber v-model="form.limit" :controls="false" data-testid="r3-rule-limit" />
      </ElFormItem>
      <ElFormItem v-if="form.kind !== 'offline'" :label="t('标准单位', 'Canonical unit')" required>
        <ElInput v-model="form.unit" :disabled="scope === 'measurement'" data-testid="r3-rule-unit" />
      </ElFormItem>
      <ElFormItem v-if="form.kind !== 'threshold'" :label="form.kind === 'offline' ? t('断线秒数', 'Offline seconds') : t('变化窗口秒数', 'Window seconds')" required>
        <ElInputNumber v-model="form.windowSeconds" :min="1" :max="604800" :precision="0" :controls="false" data-testid="r3-rule-window" />
      </ElFormItem>
      <ElFormItem :label="t('启用规则', 'Enable rule')"><ElSwitch v-model="form.enabled" /></ElFormItem>
    </ElForm>
    <template #footer><ElButton @click="open = false">{{ t('取消', 'Cancel') }}</ElButton>
      <ElButton type="primary" :loading="saving" data-testid="r3-rule-save" @click="save">{{ t('保存规则', 'Save rule') }}</ElButton>
    </template>
  </ElDialog>
</template>

<style scoped>
.rules-header { display: flex; justify-content: space-between; align-items: center; gap: .6rem; }
.rules-header h2 { font-size: 1.05rem; margin: 0; }
.rule-form { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 0 .75rem; margin-top: .65rem; }
@media(max-width: 570px) { .rule-form { grid-template-columns: 1fr; } }
</style>
