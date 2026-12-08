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
type TwinProduct = components['schemas']['IotTwinProduct']
type ChannelForm = { id: number; code: string; measurementKey: string; templateKey: string; field: string }
type ProductVersion =
  | { ref: DefinitionRef; name: string; definition: IotProductDefinition; gateway?: never }
  | { ref: DefinitionRef; name: string; gateway: TwinProduct; definition?: never }

const props = defineProps<{
  mode: 'products' | 'measurements'
  gatewayProducts: TwinProduct[]
  gatewayBusy: boolean
  gatewayReadFailed: boolean
}>()
const emit = defineEmits<{
  refresh: []
  measurements: []
  templates: []
  gateway: [ref: DefinitionRef]
}>()
const { api, auth, project, sessionKey, t } = useWorkbench()
const { execute } = useIotDirectoryCommands()
const measurements = ref<IotMeasurementVersion[]>([])
const products = ref<IotProductDefinition[]>([])
const dictionaries = ref<Dictionary[]>([])
const templates = ref<ConversionTemplate[]>([])
const loading = ref(false)
const issue = ref('')
const query = ref('')
const activeKey = ref('')
const activeVersion = ref('')
const open = ref(false)
const submitting = ref(false)
const formIssue = ref('')
const base = ref<ProductVersion>()
const model = reactive({ code: '', version: '', name: '', dictionary: '', field: '', template: '' })
let channelSequence = 0
const newChannel = (): ChannelForm => ({ id: ++channelSequence, code: '', measurementKey: '', templateKey: '', field: '' })
const channels = ref<ChannelForm[]>([newChannel()])
const canReadDefinitions = computed(() => auth.session?.iotDirectoryAvailable === true)
const canPublish = computed(() => canReadDefinitions.value &&
  (auth.session?.role === 'project_admin' || auth.session?.role === 'iot_engineer'))
const measurementMode = computed(() => props.mode === 'measurements')
const busy = computed(() => loading.value || (!measurementMode.value && props.gatewayBusy))
const readFailed = computed(() => !!issue.value || (!measurementMode.value && props.gatewayReadFailed))
const needsMeasurement = computed(() => canPublish.value && !measurementMode.value &&
  !loading.value && !issue.value && !measurements.value.length)
const canStart = computed(() => canPublish.value && !busy.value && !readFailed.value && !needsMeasurement.value)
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
const versionOrder = new Intl.Collator(undefined, { numeric: true })
const productVersions = computed(() => {
  const versions = new Map<string, ProductVersion[]>()
  for (const definition of products.value) {
    const rows = versions.get(definition.productId) ?? []
    rows.push({ ref: productRef(definition), name: definition.name, definition })
    versions.set(definition.productId, rows)
  }
  for (const gateway of props.gatewayProducts) {
    const rows = versions.get(gateway.productId) ?? []
    if (rows.some(row => row.ref.version === gateway.version)) continue
    const reference = project.setup?.iot?.productReferences?.find(item =>
      item.id === gateway.productId && item.version === gateway.version)
    const name = gateway.name || (reference ? t(reference.name[0], reference.name[1]) : gateway.productId)
    rows.push({ ref: { code: gateway.productId, version: gateway.version }, name, gateway })
    versions.set(gateway.productId, rows)
  }
  for (const rows of versions.values()) rows.sort((a, b) => versionOrder.compare(b.ref.version, a.ref.version))
  return versions
})
const catalog = computed(() => measurementMode.value
  ? measurements.value.map(value => {
    const ref = measurementRef(value)
    return { key: definitionKey(ref), label: value.label, detail: definitionLabel(ref), hint: value.unit, search: '' }
  })
  : Array.from(productVersions.value, ([code, rows]) => ({
    key: code, label: rows[0].name, detail: code,
    hint: t(`${rows.length} 个版本`, rows.length === 1 ? '1 version' : `${rows.length} versions`),
    search: rows.map(row => `${row.name} ${row.ref.version} v${row.ref.version}`).join(' '),
  })))
const visible = computed(() => catalog.value.filter(entry => [entry.label, entry.detail, entry.search].join(' ')
  .toLocaleLowerCase().includes(query.value.trim().toLocaleLowerCase())))
const selected = computed(() => visible.value.find(entry => entry.key === activeKey.value) ?? visible.value[0])
const selectedVersions = computed(() => productVersions.value.get(selected.value?.key ?? '') ?? [])
const selectedVersion = computed(() => selectedVersions.value.find(row => row.ref.version === activeVersion.value)
  ?? selectedVersions.value[0])
const selectedProduct = computed(() => selectedVersion.value?.definition)
const selectedMeasurement = computed(() => measurementsByKey.value.get(selected.value?.key ?? ''))
const ready = computed(() => {
  if (!canStart.value || !model.code || !model.name || !model.version) return false
  if (measurementMode.value) return !!field.value && selectedRule.value?.targetUnit === field.value.unit
  const codes = channels.value.map(row => row.code)
  return codes.length > 0 && new Set(codes).size === codes.length
    && channels.value.every(row => row.code && measurementsByKey.value.has(row.measurementKey)
      && (!row.templateKey || optionTemplates(row.measurementKey).some(rule => definitionKey(templateRef(rule)) === row.templateKey)))
})

let request: AbortController | undefined
async function read() {
  request?.abort()
  if (!canReadDefinitions.value) {
    loading.value = false
    issue.value = ''
    return
  }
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

watch([sessionKey, canReadDefinitions], (_, _before, cleanup) => {
  open.value = false
  submitting.value = false
  measurements.value = []
  products.value = []
  dictionaries.value = []
  templates.value = []
  activeKey.value = ''
  activeVersion.value = ''
  void read()
  cleanup(() => request?.abort())
}, { immediate: true, flush: 'sync' })
watch(() => props.mode, () => { query.value = ''; open.value = false; activeKey.value = ''; activeVersion.value = '' })

function refresh() {
  if (!measurementMode.value) emit('refresh')
  void read()
}
function selectEntry(key: string) {
  activeKey.value = key
  activeVersion.value = ''
}
function start(existing?: ProductVersion) {
  if (!canStart.value) return
  base.value = existing
  Object.assign(model, {
    code: existing?.ref.code ?? '', version: measurementMode.value || existing ? '' : '1', name: existing?.name ?? '',
    dictionary: '', field: '', template: '',
  })
  channels.value = existing?.definition ? existing.definition.standardChannels.map(row => ({ id: ++channelSequence, code: row.standardCode,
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
  if (!measurementMode.value) {
    const history = productVersions.value.get(model.code) ?? []
    if (history.length && !base.value) {
      formIssue.value = t('该产品已存在。请在目录选中它，再点「新建版本」。', 'This product exists. Select the product and choose New version.')
      return
    }
    if (history.some(row => row.ref.version === model.version)) {
      formIssue.value = t('此版本号已使用，请填写新的版本号。', 'This version already exists. Enter a new version number.')
      return
    }
  }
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
      activeKey.value = saved.productId
      activeVersion.value = saved.version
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
      :action-label-zh="measurementMode ? '发布测量项' : '发布物联产品版本'"
      :action-label-en="measurementMode ? 'publishing measurements' : 'publishing product versions'" />
    <ElAlert v-if="issue" :title="issue" type="error" :closable="false" />
    <ElAlert v-if="!measurementMode && gatewayReadFailed"
      :title="t('网关接入版本读取失败，请刷新。', 'Could not read gateway versions. Refresh to try again.')"
      type="error" :closable="false" />
    <div v-if="needsMeasurement" class="case-row definition-prerequisite" role="status">
      <span>{{ t('发布带标准通道的产品版本前，请先发布测量项。', 'Publish a measurement before creating a product version with standard channels.') }}</span>
      <ElButton size="small" @click="emit('measurements')">{{ t('前往测量项', 'Go to measurements') }}</ElButton>
    </div>
    <div class="definition-grid" v-loading="busy">
      <section class="is3-panel definition-panel">
        <div class="is3-card-head">
          <h2>{{ measurementMode ? t('测量项目录', 'Measurements') : t('物联产品目录', 'Product catalog') }}</h2>
          <div class="case-row">
            <ElButton size="small" link :disabled="busy" @click="refresh">{{ t('刷新', 'Refresh') }}</ElButton>
            <ElButton v-if="canPublish" type="primary" size="small" :disabled="!canStart" data-testid="p07-publish-definition" @click="start()">
              {{ measurementMode ? t('新建测量项', 'New measurement') : t('新建物联产品', 'New IoT product') }}
            </ElButton>
          </div>
        </div>
        <ElInput v-model="query" clearable :aria-label="t('搜索物联定义', 'Search IoT definitions')"
          :placeholder="t('搜索名称、编号或版本', 'Search name, code or version')" />
        <ElEmpty v-if="!busy && !readFailed && !visible.length" :image-size="42"
          :description="query
            ? t('没有匹配记录', 'No matching records')
            : measurementMode ? t('本工程暂无已发布测量项', 'No published measurements in this project')
              : t('本工程尚无物联产品', 'No IoT products in this project')" />
        <div v-else class="definition-list">
          <button v-for="item in visible" :key="item.key" class="definition-entry" type="button"
            :aria-pressed="selected?.key === item.key" @click="selectEntry(item.key)">
            <span><strong data-is3-source-label>{{ item.label }}</strong><small>{{ item.detail }}</small></span>
            <small>{{ item.hint }}</small>
          </button>
        </div>
      </section>
      <section class="is3-panel definition-panel">
        <template v-if="measurementMode && selectedMeasurement">
          <h2><span data-is3-source-label>{{ selectedMeasurement.label }}</span></h2>
          <dl class="definition-details">
            <dt>{{ t('测量项版本', 'Measurement version') }}</dt><dd>{{ definitionLabel(measurementRef(selectedMeasurement)) }}</dd>
            <dt>{{ t('字典字段', 'Dictionary field') }}</dt><dd>{{ definitionLabel(selectedMeasurement.dictionary) }} · {{ selectedMeasurement.fieldCode }}</dd>
            <dt>{{ t('工程单位', 'Engineering unit') }}</dt><dd>{{ selectedMeasurement.unit }}</dd>
            <dt>{{ t('换算模板', 'Conversion template') }}</dt><dd>{{ definitionLabel(selectedMeasurement.template) }}</dd>
          </dl>
        </template>
        <template v-else-if="!measurementMode && selectedVersion">
          <div class="is3-card-head">
            <h2><span data-is3-source-label>{{ selectedVersion.name }}</span></h2>
            <ElButton v-if="canPublish" size="small" :disabled="!canStart" @click="start(selectedVersion)">
              {{ t('新建版本', 'New version') }}
            </ElButton>
          </div>
          <dl class="definition-details">
            <dt>{{ t('产品编号', 'Product ID') }}</dt><dd><code>{{ selectedVersion.ref.code }}</code></dd>
          </dl>
          <ElFormItem class="definition-version" label-position="top" :label="t('版本记录', 'Version history')">
            <ElSelect :model-value="selectedVersion.ref.version" :aria-label="t('版本记录', 'Version history')"
              data-testid="p07-version-history" @update:model-value="activeVersion = $event">
              <ElOption v-for="row in selectedVersions" :key="row.ref.version" :value="row.ref.version"
                :label="'v' + row.ref.version + ' · ' + (row.definition ? t('标准通道', 'Standard channels') : t('网关接入', 'Gateway'))" />
            </ElSelect>
          </ElFormItem>
          <div v-if="selectedVersion.gateway" class="case-row definition-prerequisite">
            <span>{{ t('此版本使用网关监听。登记设备时请选择带标准通道的版本。', 'This version uses gateway listeners. Choose a version with standard channels to register devices.') }}</span>
            <ElButton size="small" @click="emit('gateway', selectedVersion.ref)">{{ t('查看网关监听', 'View gateway listeners') }}</ElButton>
          </div>
          <template v-else-if="selectedProduct">
          <h3>{{ t('标准通道', 'Standard channels') }}</h3>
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
        </template>
        <ElEmpty v-else-if="!busy && !readFailed" :image-size="42"
          :description="measurementMode ? t('选择测量项查看详情', 'Select a measurement to view details')
            : t('选择产品查看版本记录', 'Select a product to view its version history')" />
      </section>
    </div>

    <ElDialog v-model="open" :title="measurementMode ? t('发布测量项', 'Publish measurement')
        : base ? t('新建版本', 'New version') : t('新建物联产品', 'New IoT product')"
      width="min(770px, 92vw)" :close-on-click-modal="!submitting">
      <ElForm label-position="top" @submit.prevent="publish">
        <ElAlert v-if="formIssue" type="error" :closable="false" :title="formIssue" />
        <div class="definition-fields">
          <ElFormItem :label="measurementMode ? t('测量项编号', 'Measurement ID') : t('产品编号', 'Product ID')" required>
            <ElInput v-model.trim="model.code" :readonly="!!base" data-testid="p07-definition-id" />
          </ElFormItem>
          <ElFormItem :label="measurementMode || base ? t('版本', 'Version') : t('首版版本号', 'First version')" required>
            <ElInput v-model.trim="model.version" data-testid="p07-definition-version" />
          </ElFormItem>
          <ElFormItem :label="measurementMode ? t('测量项名称', 'Measurement name') : t('产品名称', 'Product name')" required>
            <ElInput v-model.trim="model.name" data-testid="p07-definition-name" />
          </ElFormItem>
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
            <ElButton v-if="field && !templates.some(rule => rule.targetUnit === field?.unit)"
              link type="primary" @click="open = false; emit('templates')">
              {{ t('发布单位匹配的换算模板', 'Publish a conversion template with the matching unit') }}
            </ElButton>
          </ElFormItem>
        </template>
        <template v-else>
          <p v-if="base?.definition" class="case-caption">
            {{ t(`标准通道已从 v${base.ref.version} 带入。`, `Standard channels were copied from v${base.ref.version}.`) }}
          </p>
          <fieldset v-for="(channel,index) in channels" :key="channel.id" class="standard-channel" :data-testid="'p07-standard-' + index">
            <legend>{{ t('标准通道', 'Standard channel') }} {{ index + 1 }}</legend>
            <ElFormItem :label="t('通道编码', 'Channel code')" required><ElInput v-model.trim="channel.code" data-testid="p07-standard-code" /></ElFormItem>
            <ElFormItem :label="t('测量项版本', 'Measurement version')" required>
              <ElSelect v-model="channel.measurementKey" filterable data-testid="p07-standard-measurement" @change="channel.templateKey = ''">
                <ElOption v-for="item in measurements" :key="definitionKey(measurementRef(item))"
                  :value="definitionKey(measurementRef(item))"
                  :label="item.label + ' · ' + definitionLabel(measurementRef(item)) + ' · ' + item.unit" />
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
            {{ measurementMode || base ? t('发布版本', 'Publish version') : t('发布首版', 'Publish first version') }}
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
.definition-version { max-width: 22rem; margin-bottom: 0; }
.definition-panel h3 { margin: 0; }
.definition-prerequisite { padding: 10px 12px; border: 1px solid var(--el-border-color);
  border-radius: 6px; background: var(--el-fill-color-light); }
.definition-fields, .standard-channel { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 155px), 1fr)); gap: 0 12px; }
.standard-channel { border: 1px solid var(--el-border-color-lighter); border-radius: 6px; margin: 0 0 10px; padding: 8px 12px; min-width: 0; }
.standard-channel legend { padding-inline: 6px; }
.definition-actions { justify-content: flex-end; margin-top: 14px; }
@media (max-width: 820px) {
  .definition-grid { grid-template-columns: minmax(0, 1fr); }
  .definition-list { max-height: 28vh; }
}
</style>
