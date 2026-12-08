<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { ElMessage } from 'element-plus'
import type { components } from '../../generated/platform.openapi'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { useWorkbench } from '../../workbench/context'
import { definitionKey, definitionLabel, measurementRef, productRef, useIotDirectoryCommands,
  type DefinitionRef, type IotMeasurementVersion, type IotProductDefinition } from './iotDirectory'

type Dictionary = components['schemas']['MetaDictionary']
type ConversionTemplate = components['schemas']['Template']
type ChannelForm = { id: number; code: string; measurementKey: string; templateKey: string; field: string }

const props = defineProps<{ mode: 'versions' | 'measurements' }>()
const { api, auth, sessionKey, t } = useWorkbench()
const { execute } = useIotDirectoryCommands()
const measurements = ref<IotMeasurementVersion[]>([])
const products = ref<IotProductDefinition[]>([])
const dictionaries = ref<Dictionary[]>([])
const templates = ref<ConversionTemplate[]>([])
const loading = ref(false)
const issue = ref('')
const query = ref('')
const activeKey = ref('')
const open = ref(false)
const submitting = ref(false)
const formIssue = ref('')
const model = reactive({ code: '', version: '', name: '', dictionary: '', field: '', template: '' })
let channelSequence = 0
const newChannel = (): ChannelForm => ({ id: ++channelSequence, code: '', measurementKey: '', templateKey: '', field: '' })
const channels = ref<ChannelForm[]>([newChannel()])
const canPublish = computed(() => auth.session?.role === 'project_admin' || auth.session?.role === 'iot_engineer')
const measurementMode = computed(() => props.mode === 'measurements')
const numeric = new Set(['integer', 'long', 'float', 'double', 'number', 'decimal'])
const templateRef = (rule: ConversionTemplate): DefinitionRef => ({ code: rule.templateId, version: rule.version })
const dictionaryRef = (dictionary: Dictionary): DefinitionRef => ({ code: dictionary.dictCode, version: dictionary.version })
const templateByKey = computed(() => new Map(templates.value.map(item => [definitionKey(templateRef(item)), item])))
const measurementsByKey = computed(() => new Map(measurements.value.map(item => [definitionKey(measurementRef(item)), item])))
const selectedDictionary = computed(() => dictionaries.value.find(item => definitionKey(dictionaryRef(item)) === model.dictionary))
const fields = computed(() => selectedDictionary.value?.fields.filter(field =>
  field.tag === 'ts_field' && numeric.has(field.dataType) && !!field.unit?.trim()) ?? [])
const field = computed(() => fields.value.find(item => item.code === model.field))
const selectedRule = computed(() => templateByKey.value.get(model.template))
const catalog = computed(() => measurementMode.value
  ? measurements.value.map(value => ({ ref: measurementRef(value), label: value.label, hint: value.unit }))
  : products.value.map(value => ({ ref: productRef(value), label: value.name,
    hint: t(`${value.standardChannels.length} 路标准通道`, `${value.standardChannels.length} standard channels`) })))
const visible = computed(() => catalog.value.filter(entry => (entry.label + ' ' + definitionLabel(entry.ref))
  .toLocaleLowerCase().includes(query.value.trim().toLocaleLowerCase())))
const selected = computed(() => visible.value.find(entry => definitionKey(entry.ref) === activeKey.value) ?? visible.value[0])
const selectedProduct = computed(() => products.value.find(item => selected.value
  && definitionKey(productRef(item)) === definitionKey(selected.value.ref)))
const selectedMeasurement = computed(() => selected.value ? measurementsByKey.value.get(definitionKey(selected.value.ref)) : undefined)
const ready = computed(() => {
  if (!canPublish.value || !model.code || !model.name || !model.version) return false
  if (measurementMode.value) return !!field.value && selectedRule.value?.targetUnit === field.value.unit
  const codes = channels.value.map(row => row.code)
  return codes.length > 0 && new Set(codes).size === codes.length
    && channels.value.every(row => row.code && measurementsByKey.value.has(row.measurementKey))
})

let request: AbortController | undefined
async function read() {
  request?.abort()
  request = new AbortController()
  const { signal } = request
  issue.value = ''
  loading.value = true
  try {
    const data = await Promise.all([
      api.json<IotMeasurementVersion[]>('/iot/measurement-versions', { signal }),
      api.json<IotProductDefinition[]>('/iot/product-versions', { signal }),
      api.json<Dictionary[]>('/dictionaries', { signal }),
      api.json<ConversionTemplate[]>('/iot/templates', { signal }),
    ])
    if (signal.aborted) return
    measurements.value = data[0]
    products.value = data[1]
    dictionaries.value = data[2].filter(item => item.kind === 'timeseries')
    templates.value = data[3]
  } catch {
    if (!signal.aborted) issue.value = t('物联定义读取失败。请刷新。', 'Could not load IoT definitions. Refresh to try again.')
  } finally { if (!signal.aborted) loading.value = false }
}

watch(sessionKey, (_, _before, cleanup) => {
  open.value = false
  submitting.value = false
  measurements.value = []
  products.value = []
  dictionaries.value = []
  templates.value = []
  activeKey.value = ''
  void read()
  cleanup(() => request?.abort())
}, { immediate: true, flush: 'sync' })
watch(() => props.mode, () => { query.value = ''; open.value = false })

function start(existing?: IotProductDefinition) {
  Object.assign(model, { code: existing?.productId ?? '', version: '', name: existing?.name ?? '', dictionary: '', field: '', template: '' })
  channels.value = existing ? existing.standardChannels.map(row => ({ id: ++channelSequence, code: row.standardCode,
    measurementKey: definitionKey(row.measurement), templateKey: row.templateOverride ? definitionKey(row.templateOverride) : '',
    field: row.payloadFieldOverride ?? '' })) : [newChannel()]
  formIssue.value = ''
  open.value = true
}
function updateField() {
  model.template = ''
}
function optionTemplates(measurementRefKey: string) {
  const unit = measurementsByKey.value.get(measurementRefKey)?.unit
  return templates.value.filter(item => item.targetUnit === unit)
}
function resolvedRule(channel: IotProductDefinition['standardChannels'][number]) {
  const measurement = measurementsByKey.value.get(definitionKey(channel.measurement))
  const reference = channel.templateOverride ?? measurement?.template
  return reference ? templateByKey.value.get(definitionKey(reference)) : undefined
}
function dictionaryField(channel: IotProductDefinition['standardChannels'][number]) {
  const measurement = measurementsByKey.value.get(definitionKey(channel.measurement))
  return measurement ? definitionLabel(measurement.dictionary) + ' · ' + measurement.fieldCode : '—'
}
async function publish() {
  if (!ready.value || submitting.value) return
  formIssue.value = ''
  const scope = sessionKey.value
  submitting.value = true
  try {
    if (measurementMode.value && selectedDictionary.value && field.value && selectedRule.value) {
      const saved = await execute<IotMeasurementVersion>('/iot/measurement-versions', 'POST', {
        measurementCode: model.code, version: model.version, label: model.name, dictionary: dictionaryRef(selectedDictionary.value),
        fieldCode: field.value.code, unit: field.value.unit, template: templateRef(selectedRule.value),
      })
      if (scope !== sessionKey.value) return
      activeKey.value = definitionKey(measurementRef(saved))
    } else {
      const standardChannels = channels.value.map(row => ({
        standardCode: row.code, measurement: measurementRef(measurementsByKey.value.get(row.measurementKey)!),
        templateOverride: row.templateKey ? templateRef(templateByKey.value.get(row.templateKey)!) : undefined,
        payloadFieldOverride: row.field || undefined,
      }))
      const saved = await execute<IotProductDefinition>('/iot/product-versions', 'POST', {
        productId: model.code, version: model.version, name: model.name, standardChannels,
      })
      if (scope !== sessionKey.value) return
      activeKey.value = definitionKey(productRef(saved))
    }
    query.value = ''
    open.value = false
    ElMessage.success(t('版本已发布', 'Version published'))
    await read()
  } catch (error) {
    if (scope === sessionKey.value) formIssue.value = error instanceof Error ? error.message : t('发布失败', 'Could not publish')
  } finally { if (scope === sessionKey.value) submitting.value = false }
}
</script>

<template>
  <div class="iot-definition-catalog" data-testid="p07-definition-catalog">
    <RoleActionGuard :required-roles="['project_admin','iot_engineer']"
      action-label-zh="发布物联定义" action-label-en="publishing IoT definitions" />
    <ElAlert v-if="issue" :title="issue" type="error" :closable="false" />
    <div class="definition-grid" v-loading="loading">
      <section class="is3-panel definition-panel">
        <div class="is3-card-head">
          <h2>{{ measurementMode ? t('测量项目录', 'Measurements') : t('产品目录', 'Products') }}</h2>
          <div class="case-row">
            <ElButton size="small" link @click="read">{{ t('刷新', 'Refresh') }}</ElButton>
            <ElButton v-if="canPublish" type="primary" size="small" data-testid="p07-publish-definition" @click="start()">
              {{ measurementMode ? t('新建测量项', 'New measurement') : t('新建产品版本', 'New product version') }}
            </ElButton>
          </div>
        </div>
        <ElInput v-model="query" clearable :aria-label="t('搜索物联定义', 'Search IoT definitions')"
          :placeholder="t('搜索名称、编号或版本', 'Search name, code or version')" />
        <ElEmpty v-if="!loading && !visible.length" :image-size="42"
          :description="query ? t('没有匹配的版本', 'No matching versions') : t('本工程暂无已发布版本', 'No published versions in this project')" />
        <div v-else class="definition-list">
          <button v-for="item in visible" :key="definitionKey(item.ref)" class="definition-entry" type="button"
            :aria-pressed="selected?.ref.code === item.ref.code && selected?.ref.version === item.ref.version"
            @click="activeKey = definitionKey(item.ref)">
            <span><strong>{{ item.label }}</strong><small>{{ definitionLabel(item.ref) }}</small></span>
            <small>{{ item.hint }}</small>
          </button>
        </div>
      </section>
      <section class="is3-panel definition-panel">
        <template v-if="measurementMode && selectedMeasurement">
          <h2>{{ selectedMeasurement.label }}</h2>
          <dl class="definition-details">
            <dt>{{ t('测量项版本', 'Measurement version') }}</dt><dd>{{ definitionLabel(measurementRef(selectedMeasurement)) }}</dd>
            <dt>{{ t('字典字段', 'Dictionary field') }}</dt><dd>{{ definitionLabel(selectedMeasurement.dictionary) }} · {{ selectedMeasurement.fieldCode }}</dd>
            <dt>{{ t('工程单位', 'Engineering unit') }}</dt><dd>{{ selectedMeasurement.unit }}</dd>
            <dt>{{ t('换算模板', 'Conversion template') }}</dt><dd>{{ definitionLabel(selectedMeasurement.template) }}</dd>
          </dl>
        </template>
        <template v-else-if="!measurementMode && selectedProduct">
          <div class="is3-card-head">
            <h2>{{ selectedProduct.name }}</h2>
            <ElButton v-if="canPublish" size="small" @click="start(selectedProduct)">{{ t('基于此版本新建', 'Create from version') }}</ElButton>
          </div>
          <code>{{ definitionLabel(productRef(selectedProduct)) }}</code>
          <ElTable :data="selectedProduct.standardChannels" data-testid="p07-standard-channels">
            <ElTableColumn prop="standardCode" :label="t('通道编码', 'Channel code')" min-width="95" />
            <ElTableColumn :label="t('测量项', 'Measurement')" min-width="135">
              <template #default="{ row }">{{ definitionLabel(row.measurement) }}</template>
            </ElTableColumn>
            <ElTableColumn :label="t('字典字段', 'Dictionary field')" min-width="150">
              <template #default="{ row }">{{ dictionaryField(row) }}</template>
            </ElTableColumn>
            <ElTableColumn :label="t('载荷字段与公式', 'Payload and conversion')" min-width="175">
              <template #default="{ row }">
                <div v-if="resolvedRule(row)" class="channel-formula">
                  <code>{{ row.payloadFieldOverride ?? resolvedRule(row)?.field }} × {{ resolvedRule(row)?.factor }} + {{ resolvedRule(row)?.offset }}</code>
                  <small>{{ resolvedRule(row)?.sourceUnit }} → {{ resolvedRule(row)?.targetUnit }}</small>
                </div>
              </template>
            </ElTableColumn>
          </ElTable>
          <div class="case-row">
            <RouterLink v-if="auth.session?.role === 'iot_engineer'"
              :to="{ path: '/iot/channels', query: { product: selectedProduct.productId, version: selectedProduct.version, create: '1' } }">
              {{ t('按此版本登记设备', 'Register from this version') }}
            </RouterLink>
            <RouterLink to="/iot/channels">{{ t('查看设备目录', 'View device directory') }}</RouterLink>
          </div>
        </template>
        <ElEmpty v-else-if="!loading" :image-size="42" :description="t('请选择版本', 'Select a version')" />
      </section>
    </div>

    <ElDialog v-model="open" :title="measurementMode ? t('发布测量项', 'Publish measurement') : t('发布产品版本', 'Publish product version')"
      width="min(770px, 92vw)" :close-on-click-modal="!submitting">
      <ElForm label-position="top" @submit.prevent="publish">
        <ElAlert v-if="formIssue" type="error" :closable="false" :title="formIssue" />
        <div class="definition-fields">
          <ElFormItem :label="t('编号', 'Code')" required><ElInput v-model.trim="model.code" data-testid="p07-definition-id" /></ElFormItem>
          <ElFormItem :label="t('版本', 'Version')" required><ElInput v-model.trim="model.version" data-testid="p07-definition-version" /></ElFormItem>
          <ElFormItem :label="t('名称', 'Name')" required><ElInput v-model.trim="model.name" data-testid="p07-definition-name" /></ElFormItem>
        </div>
        <template v-if="measurementMode">
          <ElFormItem :label="t('已发布时序字典', 'Published time-series dictionary')" required>
            <ElSelect v-model="model.dictionary" filterable data-testid="p07-measure-dictionary" @change="model.field = ''; updateField()">
              <ElOption v-for="item in dictionaries" :key="definitionKey(dictionaryRef(item))"
                :value="definitionKey(dictionaryRef(item))" :label="definitionLabel(dictionaryRef(item))" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('数值量测字段', 'Numeric measurement field')" required>
            <ElSelect v-model="model.field" :disabled="!fields.length" data-testid="p07-measure-field" @change="updateField">
              <ElOption v-for="item in fields" :key="item.code" :value="item.code" :label="item.code + ' · ' + item.unit" />
            </ElSelect>
            <RouterLink v-if="!fields.length" to="/data/dictionaries">{{ t('在字典中登记数值字段与单位', 'Register a numeric dictionary field and unit') }}</RouterLink>
          </ElFormItem>
          <ElFormItem :label="t('默认换算模板', 'Default conversion template')" required>
            <ElSelect v-model="model.template" :disabled="!field" data-testid="p07-measure-template">
              <ElOption v-for="item in templates.filter(rule => rule.targetUnit === field?.unit)" :key="definitionKey(templateRef(item))"
                :value="definitionKey(templateRef(item))" :label="definitionLabel(templateRef(item))" />
            </ElSelect>
          </ElFormItem>
        </template>
        <template v-else>
          <fieldset v-for="(channel,index) in channels" :key="channel.id" class="standard-channel" :data-testid="'p07-standard-' + index">
            <legend>{{ t('标准通道', 'Standard channel') }} {{ index + 1 }}</legend>
            <ElFormItem :label="t('通道编码', 'Channel code')" required><ElInput v-model.trim="channel.code" data-testid="p07-standard-code" /></ElFormItem>
            <ElFormItem :label="t('测量项版本', 'Measurement version')" required>
              <ElSelect v-model="channel.measurementKey" filterable data-testid="p07-standard-measurement" @change="channel.templateKey = ''">
                <ElOption v-for="item in measurements" :key="definitionKey(measurementRef(item))"
                  :value="definitionKey(measurementRef(item))" :label="definitionLabel(measurementRef(item)) + ' · ' + item.unit" />
              </ElSelect>
            </ElFormItem>
            <ElFormItem :label="t('覆盖换算模板', 'Conversion template override')">
              <ElSelect v-model="channel.templateKey" clearable :disabled="!channel.measurementKey">
                <ElOption v-for="item in optionTemplates(channel.measurementKey)" :key="definitionKey(templateRef(item))"
                  :value="definitionKey(templateRef(item))" :label="definitionLabel(templateRef(item))" />
              </ElSelect>
            </ElFormItem>
            <ElFormItem :label="t('覆盖载荷字段', 'Payload field override')"><ElInput v-model.trim="channel.field" data-testid="p07-standard-override" /></ElFormItem>
            <ElButton v-if="channels.length > 1" link type="danger" @click="channels.splice(index, 1)">{{ t('移除通道', 'Remove channel') }}</ElButton>
          </fieldset>
          <ElButton :disabled="channels.length >= 64" data-testid="p07-add-standard" @click="channels.push(newChannel())">
            {{ t('添加标准通道', 'Add standard channel') }}
          </ElButton>
        </template>
        <div class="case-row definition-actions">
          <ElButton :disabled="submitting" @click="open = false">{{ t('取消', 'Cancel') }}</ElButton>
          <ElButton native-type="submit" type="primary" :disabled="!ready" :loading="submitting" data-testid="p07-save-definition">
            {{ t('发布版本', 'Publish version') }}
          </ElButton>
        </div>
      </ElForm>
    </ElDialog>
  </div>
</template>

<style scoped>
.iot-definition-catalog { display: flex; flex-direction: column; flex: 1; min-height: 0; gap: 10px; }
.definition-grid { display: grid; grid-template-columns: minmax(230px, 1fr) minmax(0, 2fr); gap: 12px; flex: 1; min-height: 0; }
.definition-panel { display: flex; flex-direction: column; min-width: 0; min-height: 0; gap: 12px; padding: 16px; }
.definition-list { overflow-y: auto; min-height: 0; flex: 1; }
.definition-entry { display: flex; align-items: center; justify-content: space-between; width: 100%; gap: 8px;
  padding: 10px; margin-bottom: 4px; font: inherit; color: var(--el-text-color-primary); text-align: start;
  background: var(--el-bg-color); border: 1px solid var(--el-border-color-lighter); border-radius: 6px; cursor: pointer; overflow-wrap: anywhere; }
.definition-entry[aria-pressed="true"] { border-color: var(--el-color-primary-light-5); background: var(--el-color-primary-light-9); }
.definition-entry small, .channel-formula small { display: block; color: var(--el-text-color-secondary); }
.channel-formula code { overflow-wrap: anywhere; }
.definition-details { margin: 0; display: grid; grid-template-columns: minmax(80px, auto) minmax(0, 1fr); gap: 9px 15px; }
.definition-details dd { margin: 0; overflow-wrap: anywhere; }
.definition-details dt { color: var(--el-text-color-secondary); }
.definition-fields, .standard-channel { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 155px), 1fr)); gap: 0 12px; }
.standard-channel { border: 1px solid var(--el-border-color-lighter); border-radius: 6px; margin: 0 0 10px; padding: 8px 12px; min-width: 0; }
.standard-channel legend { padding-inline: 6px; }
.definition-actions { justify-content: flex-end; margin-top: 14px; }
@media (max-width: 820px) {
  .definition-grid { grid-template-columns: minmax(0, 1fr); }
  .definition-list { max-height: 28vh; }
}
</style>
