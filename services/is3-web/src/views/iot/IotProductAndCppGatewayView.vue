<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import IotDefinitionCatalog from './IotDefinitionCatalog.vue'
import { ElDrawer, ElForm, ElFormItem, ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components, operations } from '../../generated/platform.openapi'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { useWorkbench } from '../../workbench/context'
import { useClientList } from '../../workbench/useClientList'
import type { DefinitionRef } from './iotDirectory'

type Task = components['schemas']['IotTaskRequest']
type StoredTask = components['schemas']['IotTaskRecord']
type TaskResult = operations['upsertIotTask']['responses'][200]['content']['application/json']
type Workspace = components['schemas']['IotTwinWorkspace']
type TwinProduct = components['schemas']['IotTwinProduct']
type ConversionTemplate = components['schemas']['Template']
type CreateProductBody = components['schemas']['CreateIotProductRequest']
type Command = { body: Task & { protocol: StoredTask['protocol'] }; key: string }
type Scope = 'all' | 'registered' | 'reference'

import type { ProductReference as ProductEntry } from '../../stores/projectSetup'

const { api, auth, bearer, project, t } = useWorkbench()

const storedProducts = ref<TwinProduct[]>([])
const loadingProducts = ref(false)
const productReadError = ref(false)
const channelBindings = ref<Workspace['channelBindings']>([])
const templates = ref<ConversionTemplate[]>([])
const templateState = ref<'idle' | 'loading' | 'ready' | 'error'>('idle')
type CatalogView = 'products' | 'templates' | 'measurements' | 'gateway'
const route = useRoute()
const view = ref<CatalogView>('products')
const showDefinitions = computed(() => auth.session?.iotDirectoryAvailable === true)
const definitionView = computed(() => view.value === 'products' || view.value === 'measurements'
  ? view.value : undefined)
watch([showDefinitions, () => route.query.catalog], ([available, requested]) => {
  if (available && requested === 'measurements') view.value = 'measurements'
  else if (requested === 'gateway' || requested === 'templates') view.value = requested
  else if (requested === 'versions' || (!available && view.value === 'measurements')) view.value = 'products'
}, { immediate: true })
const channelKey = (row: Workspace['channelBindings'][number]) => JSON.stringify([row.deviceId, row.channelCode])
const templateVersionKey = (rule: ConversionTemplate) => JSON.stringify([rule.templateId, rule.version])
const templateList = useClientList(templates, {
  text: item => [item.templateId, item.version, item.field, item.sourceUnit, item.targetUnit],
  sortFields: { templateId: item => item.templateId },
})
const { query: templateQuery, items: templateItems, total: templateTotal, page: templatePage,
  pageSize: templatePageSize } = templateList
const selectedKey = ref('')
const scope = ref<Scope>('all')
const order = ref<'ascending' | 'descending'>('ascending')

const allProducts = computed<ProductEntry[]>(() => {
  const presets = project.setup?.iot?.productReferences ?? []
  const registered = storedProducts.value.map<ProductEntry>(product => {
    const preset = presets.find(item => item.id === product.productId && item.version === product.version)
    const name = product.name ?? product.productId
    return {
      key: preset?.key ?? `${product.productId}@${product.version}`,
      registered: true,
      name: preset?.name ?? [name, name],
      id: product.productId,
      version: product.version,
      dictionary: product.dictionaryCode,
      topic: product.topic ?? preset?.topic,
      field: product.template.field,
      units: `${product.template.sourceUnit} → ${product.template.targetUnit}`,
      detail: preset?.detail,
    }
  })
  return [...registered, ...presets.filter(preset => !registered.some(item => item.key === preset.key))]
})

const selected = computed(() => allProducts.value.find(item => item.key === selectedKey.value) ?? allProducts.value[0])
const selectedProduct = computed(() => storedProducts.value.find(item =>
  item.productId === selected.value?.id && item.version === selected.value.version))
const productBindings = computed(() => channelBindings.value.filter(item =>
  selectedProduct.value && item.productId === selectedProduct.value.productId && item.productVersion === selectedProduct.value.version))
const gatewayId = computed(() => project.setup?.iot?.gatewayId)
const catalog = computed(() => allProducts.value.filter(item =>
  scope.value === 'all' || (scope.value === 'registered' ? item.registered : !item.registered),
))
const { query, items, page, pageSize, total, sortBy } = useClientList(catalog, {
  defaultSort: { prop: 'name', order: 'ascending' },
  text: item => [...item.name, item.id, item.topic],
  sortFields: { name: item => t(item.name[0], item.name[1]) },
})
watch(scope, () => { page.value = 1 })
watch(order, value => sortBy({ prop: 'name', order: value }))

const host = ref('')
const port = ref<number>()
const topic = ref('')
const protocol = ref<StoredTask['protocol']>('mqtt')
const taskCode = ref('')
const selectedCode = ref('')
const tasks = ref<StoredTask[]>([])
const productTasks = computed(() => {
  const prod = selected.value
  if (!prod?.registered || !prod.id) return []
  return tasks.value.filter(item => item.productId === prod.id && item.productVersion === prod.version)
})
const { query: taskQuery, items: taskItems, total: taskTotal, page: taskPage, pageSize: taskPageSize,
  sortBy: sortTasks } = useClientList(productTasks, {
  text: item => [item.taskCode, item.endpoint.host, item.endpoint.topic, stateLabel(displayState(item))],
  sortFields: { taskCode: item => item.taskCode, topic: item => item.endpoint.topic, state: item => stateLabel(displayState(item)) },
  defaultSort: { prop: 'taskCode', order: 'ascending' },
})
const receipt = ref<{ result: TaskResult; command: Command }>()
const busy = ref(false)
const issue = ref('')
const taskReadError = ref(false)
const loadingTasks = ref(false)
const replayed = ref(false)
const stopOpen = ref(false)
const command = ref<Command>()
const canWrite = computed(() => auth.session?.role === 'iot_engineer')
const canCreateProduct = computed(() => auth.session?.role === 'iot_engineer' || auth.session?.role === 'project_admin')
const canRead = computed(() => canWrite.value || auth.session?.role === 'project_admin')
const activeTask = computed(() => productTasks.value.find(item => item.taskCode === selectedCode.value))
const requestedOnline = computed(() => activeTask.value?.state === 'online')
const connected = computed(() => activeTask.value && displayState(activeTask.value) === 'online')
const canChange = computed(() => canWrite.value && !busy.value && !loadingTasks.value && !taskReadError.value)

const productDrawerOpen = ref(false)
const creatingProduct = ref(false)
const productError = ref('')
const blankProductForm = () => ({
  productId: '',
  version: '',
  name: '',
  dictionaryCode: '',
  topic: '',
  templateKey: '',
})
const productForm = ref(blankProductForm())
const selectedRule = computed(() => templates.value.find(rule => templateVersionKey(rule) === productForm.value.templateKey))
const blankTemplateForm = () => ({
  templateId: '', version: '1', field: '', sourceUnit: '', targetUnit: '',
  factor: 1 as number | undefined, offset: 0 as number | undefined,
})
const templateForm = ref(blankTemplateForm())
const templateFormOpen = ref(false)
const publishingTemplate = ref(false)
const templateError = ref('')

function openNewProduct() {
  productForm.value = blankProductForm()
  productError.value = ''
  productDrawerOpen.value = true
}

function openTemplateForm() {
  templateForm.value = blankTemplateForm()
  templateError.value = ''
  templateFormOpen.value = true
}

function goToTemplates() {
  productDrawerOpen.value = false
  view.value = 'templates'
}

async function readTemplates(signal?: AbortSignal) {
  const session = bearer.value
  if (!session || templateState.value === 'loading') return
  templateState.value = 'loading'
  try {
    const list = await api.json<ConversionTemplate[]>('/iot/templates', { signal })
    if (session !== bearer.value || signal?.aborted) return
    if (!Array.isArray(list)) throw new Error('Invalid template catalog')
    templates.value = list
    templateState.value = 'ready'
  } catch {
    if (session === bearer.value && !signal?.aborted) templateState.value = 'error'
  }
}

async function publishTemplate() {
  if (!canCreateProduct.value || publishingTemplate.value) return
  const { templateId, version, field, sourceUnit, targetUnit, factor, offset } = templateForm.value
  if (![templateId, version, field, sourceUnit, targetUnit].every(value => value.trim())
    || factor === undefined || offset === undefined || !Number.isFinite(factor) || !Number.isFinite(offset)) {
    templateError.value = t('请完整填写模板编号、版本、载荷字段、单位和系数。', 'Complete the template identity, field, units and coefficients.')
    return
  }
  const session = bearer.value
  publishingTemplate.value = true
  templateError.value = ''
  try {
    const body: ConversionTemplate = { templateId, version, field, sourceUnit, targetUnit, factor, offset, timeField: 'sampledAt' }
    const rule = await api.json<ConversionTemplate>('/iot/templates', { method: 'POST', body })
    if (session !== bearer.value) return
    await readTemplates()
    if (session !== bearer.value) return
    templateFormOpen.value = false
    ElMessage.success(t(`模板 ${rule.templateId} v${rule.version} 已发布`, `Template ${rule.templateId} v${rule.version} published`))
  } catch (error) {
    if (session === bearer.value) templateError.value = error instanceof PlatformError ? error.message
      : t('模板发布失败，请重试。', 'Could not publish the template. Try again.')
  } finally {
    if (session === bearer.value) publishingTemplate.value = false
  }
}

function displayState(task: StoredTask) {
  if (task.protocol !== 'mqtt' || task.state !== 'online') return task.state
  return task.listenerState ?? 'pending'
}

function stateLabel(state: ReturnType<typeof displayState>) {
  if (state === 'pending') return t('等待订阅确认', 'Awaiting subscription')
  if (state === 'failed') return t('订阅失败', 'Subscription failed')
  if (state === 'online') return t('在线', 'Online')
  if (state === 'stopped') return t('已停止', 'Stopped')
  return t('草稿', 'Draft')
}

function resetFeedback() {
  receipt.value = undefined
  command.value = undefined
  replayed.value = false
  issue.value = ''
  stopOpen.value = false
}

function selectTask(task: StoredTask) {
  selectedCode.value = task.taskCode
  taskCode.value = task.taskCode
  protocol.value = task.protocol
  host.value = task.endpoint.host
  port.value = task.endpoint.port
  topic.value = task.endpoint.topic
  resetFeedback()
}

function startNew() {
  selectedCode.value = ''
  taskCode.value = ''
  protocol.value = 'mqtt'
  host.value = ''
  port.value = undefined
  topic.value = selected.value?.topic ?? ''
  resetFeedback()
}

function selectProduct(entry?: ProductEntry) {
  selectedKey.value = entry?.key ?? ''
  const first = productTasks.value[0]
  if (first) selectTask(first)
  else startNew()
}

function openGateway(ref: DefinitionRef) {
  view.value = 'gateway'
  selectProduct(allProducts.value.find(item => item.id === ref.code && item.version === ref.version))
}

async function readProducts(signal?: AbortSignal) {
  const canQueryWorkspace = canRead.value || auth.session?.role === 'project_admin'
    || auth.session?.role === 'viewer' || auth.session?.allowedRoles.includes('viewer')
  if (!canQueryWorkspace || loadingProducts.value) return
  const session = bearer.value
  loadingProducts.value = true
  productReadError.value = false
  try {
    const ws = await api.json<Workspace>('/iot/twin-bindings', { signal })
    if (session !== bearer.value || signal?.aborted) return
    storedProducts.value = ws.products ?? []
    channelBindings.value = ws.channelBindings ?? []
  } catch {
    if (session === bearer.value && !signal?.aborted) productReadError.value = true
  } finally {
    if (session === bearer.value && !signal?.aborted) loadingProducts.value = false
  }
}

let taskRead = 0
async function readTasks(signal?: AbortSignal, initial = false, background = false) {
  if (!canRead.value || loadingTasks.value) return
  const session = bearer.value
  const request = ++taskRead
  if (!background) loadingTasks.value = true
  if (!background) taskReadError.value = false
  try {
    const result = await api.json<StoredTask[]>('/iot/tasks', { signal })
    if (request !== taskRead || session !== bearer.value || signal?.aborted) return
    if (!Array.isArray(result)) throw new Error('LISTENER_CATALOG')
    tasks.value = result
    taskReadError.value = false
    if (initial) {
      const firstTask = productTasks.value[0]
      if (firstTask) selectTask(firstTask)
    }
  } catch {
    if (request === taskRead && session === bearer.value && !signal?.aborted) {
      taskReadError.value = true
      tasks.value = tasks.value.map(task => task.protocol === 'mqtt' ? { ...task, listenerState: undefined } : task)
    }
  } finally {
    if (!background && session === bearer.value && !signal?.aborted) loadingTasks.value = false
  }
}

watch(bearer, async (session, _, onCleanup) => {
  busy.value = false
  loadingProducts.value = false
  productReadError.value = false
  loadingTasks.value = false
  taskReadError.value = false
  productDrawerOpen.value = false
  creatingProduct.value = false
  tasks.value = []
  storedProducts.value = []
  channelBindings.value = []
  templates.value = []
  templateState.value = 'idle'
  templateFormOpen.value = false
  publishingTemplate.value = false
  templateError.value = ''
  selectProduct(allProducts.value[0])
  if (!session) return
  const controller = new AbortController()
  let polling = false
  const timer = window.setInterval(async () => {
    if (polling || busy.value || loadingTasks.value || !tasks.value.some(task => task.protocol === 'mqtt' && task.state === 'online')) return
    polling = true
    try { await readTasks(controller.signal, false, true) } finally { polling = false }
  }, 2000)
  onCleanup(() => { controller.abort(); window.clearInterval(timer) })
  await Promise.all([readProducts(controller.signal), readTemplates(controller.signal)])
  if (controller.signal.aborted) return
  selectProduct(allProducts.value.find(p => p.registered) ?? allProducts.value[0])
  await readTasks(controller.signal, true)
}, { immediate: true, flush: 'sync' })

watch(() => selected.value?.topic, (next, previous) => {
  if (!selectedCode.value && topic.value === (previous ?? '')) topic.value = next ?? ''
})

async function submitNewProduct() {
  if (!canCreateProduct.value || creatingProduct.value) return
  const f = productForm.value
  const rule = selectedRule.value
  if (![f.productId, f.version, f.name, f.dictionaryCode, f.topic].every(value => value.trim()) || !rule) {
    productError.value = t('请填写产品信息并选择已发布的换算模板。', 'Complete product details and choose a published template.')
    return
  }
  const session = bearer.value
  creatingProduct.value = true
  productError.value = ''
  try {
    const body: CreateProductBody = {
      productId: f.productId.trim(),
      version: f.version.trim(),
      name: f.name.trim(),
      dictionaryCode: f.dictionaryCode.trim(),
      topic: f.topic.trim(),
      templateRef: { templateId: rule.templateId, version: rule.version },
    }
    const created = await api.json<TwinProduct>('/iot/products', { method: 'POST', body })
    if (session !== bearer.value) return
    storedProducts.value = [
      { ...created, name: created.name ?? body.name, topic: created.topic ?? body.topic },
      ...storedProducts.value.filter(p => !(p.productId === created.productId && p.version === created.version)),
    ]
    selectProduct(allProducts.value.find(item => item.id === created.productId && item.version === created.version))
    productDrawerOpen.value = false
    ElMessage.success(t(`网关接入版本 ${created.productId} v${created.version} 已登记`, `Gateway version ${created.productId} v${created.version} registered`))
  } catch (error) {
    if (session === bearer.value) productError.value = error instanceof PlatformError ? `${error.code} · ${error.message}`
      : t('网关接入版本登记失败，请重试。', 'Failed to register the gateway version.')
  } finally {
    if (session === bearer.value) creatingProduct.value = false
  }
}

async function submit(next: Task['desiredState'] | 'replay') {
  const prod = selected.value
  if (!prod?.registered || !prod.id || !prod.version || !prod.dictionary || !canChange.value) return
  const previous = command.value
  const saved = activeTask.value
  if (next === 'stopped' && saved?.state !== 'online') return
  if (next === 'online') {
    if (port.value == null || !Number.isInteger(port.value) || port.value < 1 || port.value > 65535
      || !host.value.trim() || !topic.value.trim() || !taskCode.value.trim()) {
      issue.value = t('请填写有效的主机、端口、主题和任务编号。', 'Enter a valid host, port, topic and task ID.')
      return
    }
    if (!saved && tasks.value.some(item => item.taskCode === taskCode.value.trim())) {
      issue.value = t('任务编号已存在，请从监听任务列表打开后编辑。', 'This task ID exists. Open it in the listener task list to edit it.')
      return
    }
  }
  issue.value = ''
  replayed.value = false
  let request: Command
  if (next === 'replay') {
    if (!previous) return
    request = previous
  } else {
    const body: Command['body'] = {
      taskCode: next === 'stopped' ? saved!.taskCode : taskCode.value.trim(),
      productId: prod.id, productVersion: prod.version, targetDictCode: prod.dictionary,
      protocol: next === 'stopped' ? saved!.protocol : protocol.value,
      endpoint: next === 'stopped' ? saved!.endpoint : { host: host.value.trim(), port: Number(port.value), topic: topic.value.trim() },
      desiredState: next,
    }
    request = { body, key: previous && JSON.stringify(previous.body) === JSON.stringify(body) ? previous.key : crypto.randomUUID() }
  }
  command.value = request
  ++taskRead
  const session = bearer.value
  busy.value = true
  try {
    const result = await api.json<TaskResult>('/iot/tasks', {
      method: 'POST', body: request.body, idempotencyKey: request.key,
    })
    if (session !== bearer.value) return
    if (result.taskCode !== request.body.taskCode || result.state !== request.body.desiredState) {
      throw new Error('LISTENER_RECEIPT')
    }
    const { desiredState: _desiredState, ...config } = request.body
    const task: StoredTask = { ...config, state: result.state }
    if (next !== 'replay') {
      tasks.value = [task, ...tasks.value.filter(item => item.taskCode !== task.taskCode)]
      if (selected.value?.key !== prod.key) return
      selectedCode.value = result.taskCode
      taskCode.value = result.taskCode
      if (next === 'stopped') {
        host.value = task.endpoint.host
        port.value = task.endpoint.port
        topic.value = task.endpoint.topic
      }
    } else {
      await readTasks()
    }
    if (session !== bearer.value || selected.value?.key !== prod.key) return
    receipt.value = { result, command: request }
    replayed.value = next === 'replay'
  } catch (error) {
    if (session === bearer.value && selected.value?.key === prod.key) issue.value = error instanceof PlatformError ? `${error.code} · ${error.status}`
      : t('监听任务未更新。', 'The listener task was not updated.')
  } finally { if (session === bearer.value) busy.value = false }
}
function confirmStop() {
  stopOpen.value = false
  void submit('stopped')
}
</script>

<template>
  <article class="case-page" data-testid="p07-page">
    <Teleport defer to="#is3-page-actions">
      <ElButton v-if="view === 'gateway' && canCreateProduct" type="primary" size="small"
        data-testid="p07-register-gateway" @click="openNewProduct">
        {{ t('登记网关接入版本', 'Register gateway version') }}
      </ElButton>
      <ElButton v-else-if="view === 'templates'" type="primary" size="small" :disabled="!canCreateProduct" data-testid="p07-new-template" @click="openTemplateForm">
        {{ t('+ 发布换算模板', '+ Publish template') }}
      </ElButton>
    </Teleport>
    <div class="case-row" role="group" :aria-label="t('物联配置', 'IoT configuration')">
      <ElButton size="small" :type="view === 'products' ? 'primary' : undefined" :aria-pressed="view === 'products'"
        @click="view = 'products'">{{ t('物联产品', 'Products') }}</ElButton>
      <ElButton v-if="showDefinitions" size="small" :type="view === 'measurements' ? 'primary' : undefined"
        data-testid="p07-measurement-tab" :aria-pressed="view === 'measurements'" @click="view = 'measurements'">
        {{ t('测量项', 'Measurements') }}
      </ElButton>
      <ElButton size="small" :type="view === 'templates' ? 'primary' : undefined" :aria-pressed="view === 'templates'"
        data-testid="p07-template-tab" @click="view = 'templates'">{{ t('换算模板', 'Conversion templates') }}</ElButton>
      <ElButton size="small" :type="view === 'gateway' ? 'primary' : undefined" :aria-pressed="view === 'gateway'"
        data-testid="p07-gateway-tab" @click="view = 'gateway'">{{ t('网关监听', 'Gateway listeners') }}</ElButton>
    </div>
    <IotDefinitionCatalog v-if="definitionView" :mode="definitionView" :gateway-products="storedProducts"
      :gateway-busy="loadingProducts" :gateway-read-failed="productReadError"
      @refresh="readProducts()" @measurements="view = 'measurements'" @templates="view = 'templates'"
      @gateway="openGateway" />
    <section v-else-if="view === 'templates'" class="is3-panel case-panel" data-testid="p07-template-catalog">
      <RoleActionGuard :required-roles="['iot_engineer', 'project_admin']"
        action-label-zh="发布换算模板" action-label-en="publishing conversion templates" />
      <ElForm v-if="templateFormOpen" class="template-edit" label-position="top" @submit.prevent="publishTemplate">
        <div class="template-fields">
          <ElFormItem :label="t('模板编号', 'Template ID')" required><ElInput v-model.trim="templateForm.templateId" data-testid="p07-template-id" /></ElFormItem>
          <ElFormItem :label="t('版本', 'Version')" required><ElInput v-model.trim="templateForm.version" data-testid="p07-template-version" /></ElFormItem>
          <ElFormItem :label="t('载荷数值字段', 'Payload field')" required><ElInput v-model.trim="templateForm.field" data-testid="p07-template-field" /></ElFormItem>
          <ElFormItem :label="t('源单位', 'Source unit')" required><ElInput v-model.trim="templateForm.sourceUnit" data-testid="p07-template-source" /></ElFormItem>
          <ElFormItem :label="t('目标单位', 'Target unit')" required><ElInput v-model.trim="templateForm.targetUnit" data-testid="p07-template-target" /></ElFormItem>
          <ElFormItem :label="t('乘法系数', 'Factor')" required><ElInputNumber v-model="templateForm.factor" :step="0.001" data-testid="p07-template-factor" /></ElFormItem>
          <ElFormItem :label="t('偏置量', 'Offset')" required><ElInputNumber v-model="templateForm.offset" :step="0.001" data-testid="p07-template-offset" /></ElFormItem>
        </div>
        <ElAlert v-if="templateError" :title="templateError" type="error" show-icon :closable="false" data-testid="p07-template-error" />
        <div class="case-row">
          <ElButton :disabled="publishingTemplate" @click="templateFormOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
          <ElButton type="primary" native-type="submit" :disabled="!canCreateProduct" :loading="publishingTemplate"
            data-testid="p07-template-submit">{{ t('发布模板版本', 'Publish template version') }}</ElButton>
        </div>
      </ElForm>
      <div class="case-row product-filters">
        <ElInput v-model="templateQuery" clearable class="is3-list-search" :aria-label="t('查找换算模板', 'Find conversion templates')"
          :placeholder="t('编号、版本、字段或单位', 'ID, version, field or unit')" />
        <ElButton size="small" :disabled="templateState === 'loading'" @click="readTemplates()">{{ t('刷新', 'Refresh') }}</ElButton>
      </div>
      <ElAlert v-if="templateState === 'error'" type="error" :closable="false"
        :title="t('换算模板读取失败，请刷新。', 'Could not load conversion templates. Refresh to retry.')" />
      <ViewportTable v-else fill v-loading="templateState === 'loading'" :data="templateItems" :row-key="templateVersionKey"
        :empty-text="t('没有匹配的已发布模板。', 'No matching published templates.')">
        <ElTableColumn :label="t('模板编号与版本', 'Template and version')" min-width="170" show-overflow-tooltip>
          <template #default="{ row }"><code>{{ row.templateId }} · v{{ row.version }}</code></template>
        </ElTableColumn>
        <ElTableColumn prop="field" :label="t('载荷字段', 'Payload field')" min-width="115" show-overflow-tooltip />
        <ElTableColumn :label="t('单位换算', 'Unit conversion')" min-width="115">
          <template #default="{ row }">{{ row.sourceUnit }} → {{ row.targetUnit }}</template>
        </ElTableColumn>
        <ElTableColumn :label="t('系数 / 偏置', 'Factor / offset')" min-width="130">
          <template #default="{ row }">{{ row.factor }} / {{ row.offset }}</template>
        </ElTableColumn>
      </ViewportTable>
      <ElPagination v-model:current-page="templatePage" v-model:page-size="templatePageSize" :total="templateTotal"
        :page-sizes="[10, 20, 50]" :pager-count="5" size="small" layout="total, sizes, ->, prev, pager, next" class="is3-list-pagination" />
    </section>
    <template v-else>
    <RoleActionGuard
      :required-roles="['iot_engineer']"
      action-label-zh="启停协议监听任务"
      action-label-en="starting or stopping protocol listeners"
    />
    <ElAlert v-if="productReadError" :title="t('网关接入版本读取失败。', 'Could not read gateway versions.')"
      type="error" :closable="false">
      <ElButton size="small" link @click="readProducts()">{{ t('刷新', 'Refresh') }}</ElButton>
    </ElAlert>
    <div class="case-split">
      <section class="is3-panel case-panel">
        <div class="case-row" style="justify-content: space-between; margin-bottom: 8px;">
          <h2 style="margin: 0;">{{ t('网关接入版本', 'Gateway versions') }}</h2>
          <ElTag size="small" :type="gatewayId ? 'info' : 'warning'" data-testid="p07-configured-gateway">
            {{ gatewayId ? `${t('工程网关', 'Project gateway')} · ${gatewayId}` : t('网关未配置', 'Gateway unconfigured') }}
          </ElTag>
        </div>
        <div class="case-row product-filters">
          <ElInput v-model="query" clearable class="is3-list-search" :aria-label="t('查找产品', 'Find products')"
            :placeholder="t('名称、编号或主题', 'Name, ID or topic')" />
          <ElSelect v-model="scope" :aria-label="t('登记范围', 'Registration scope')" data-testid="p07-scope">
            <ElOption value="all" :label="t('本工程与现场参考', 'Project and field reference')" />
            <ElOption value="registered" :label="t('仅已登记', 'Registered only')" />
            <ElOption value="reference" :label="t('未登记或现场参考', 'Unregistered or field reference')" />
          </ElSelect>
          <ElSelect v-model="order" :aria-label="t('排序', 'Sort order')" data-testid="p07-sort">
            <ElOption value="ascending" :label="t('名称升序', 'Name ascending')" />
            <ElOption value="descending" :label="t('名称降序', 'Name descending')" />
          </ElSelect>
        </div>
        <ViewportTable fill :data="items" row-key="key" :empty-text="t('没有匹配产品。', 'No matching products.')" data-testid="p07-catalog">
          <ElTableColumn :label="t('产品', 'Product')" min-width="115">
            <template #default="{ row }">
              <ElButton link type="primary" :aria-pressed="selectedKey === row.key" :data-testid="`p07-select-${row.key}`"
                @click="selectProduct(row)">{{ t(row.name[0], row.name[1]) }}</ElButton>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('登记状态', 'Registration')" min-width="106">
            <template #default="{ row }">
              <ElTag size="small" :type="row.registered ? 'success' : 'info'">
                {{ row.registered ? t('已登记', 'Registered') : t('项目参考', 'Project reference') }}
              </ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('编号或主题', 'ID or topic')" min-width="150" show-overflow-tooltip>
            <template #default="{ row }"><code>{{ row.id ?? row.topic ?? '—' }}</code></template>
          </ElTableColumn>
        </ViewportTable>
        <ElPagination v-model:current-page="page" v-model:page-size="pageSize" :total="total" :page-sizes="[10, 20, 50]"
          :pager-count="5" size="small" layout="total, sizes, ->, prev, pager, next" class="is3-list-pagination"
          data-testid="p07-pagination" />
      </section>
      <div class="case-stack">
        <ElCard v-if="selectedProduct" shadow="never" data-testid="p07-product-bindings">
          <template #header><div class="case-row listener-title">
            <h2>{{ t('产品通道绑定', 'Product channel bindings') }}</h2>
            <code>{{ selectedProduct.template.templateId }} · v{{ selectedProduct.template.version }}</code>
          </div></template>
          <ViewportTable :data="productBindings" :max-height="240" :row-key="channelKey"
            :empty-text="t('暂无通道绑定。', 'No bound channels.')">
            <ElTableColumn prop="deviceId" :label="t('设备', 'Device')" min-width="120" show-overflow-tooltip />
            <ElTableColumn prop="channelCode" :label="t('通道', 'Channel')" min-width="90" show-overflow-tooltip />
            <ElTableColumn prop="pointId" :label="t('测点', 'Monitoring point')" min-width="105" show-overflow-tooltip />
          </ViewportTable>
        </ElCard>
        <ElCard v-if="selected?.registered && canRead" shadow="never">
          <template #header><div class="case-row listener-title">
            <h2>{{ t('已保存的监听任务', 'Saved listener tasks') }}</h2>
            <ElButton size="small" :disabled="busy || loadingTasks" data-testid="p07-refresh-tasks" @click="readTasks()">
              {{ t('刷新', 'Refresh') }}
            </ElButton>
            <ElButton size="small" type="primary" :disabled="!canChange" data-testid="p07-new-task" @click="startNew()">
              {{ t('新建监听任务', 'New listener task') }}
            </ElButton>
          </div></template>
          <ElAlert v-if="taskReadError" type="warning" :closable="false" data-testid="p07-task-read-error"
            :title="t('监听任务暂不可用。请刷新重试。', 'Listener tasks are unavailable. Refresh to try again.')" />
          <template v-else>
            <ElInput v-model="taskQuery" clearable class="is3-list-search" :aria-label="t('搜索监听任务', 'Find listener tasks')"
              :placeholder="t('任务编号、主机、主题或状态', 'Task ID, host, topic or status')" data-testid="p07-task-search" />
            <ViewportTable v-loading="loadingTasks" :data="taskItems" row-key="taskCode" data-testid="p07-tasks" @sort-change="sortTasks"
              :empty-text="t('没有匹配的监听任务。', 'No matching listener tasks.')">
              <ElTableColumn prop="taskCode" :label="t('任务编号', 'Task ID')" sortable="custom" min-width="145" />
              <ElTableColumn prop="topic" :label="t('主题', 'Topic')" sortable="custom" min-width="130" show-overflow-tooltip>
                <template #default="{ row }">{{ row.endpoint.topic }}</template>
              </ElTableColumn>
              <ElTableColumn prop="state" :label="t('状态', 'State')" sortable="custom" min-width="87">
                <template #default="{ row }"><ElTag size="small" :type="displayState(row) === 'online' ? 'success' : displayState(row) === 'failed' ? 'danger' : 'info'">{{ stateLabel(displayState(row)) }}</ElTag></template>
              </ElTableColumn>
              <ElTableColumn :label="t('操作', 'Action')" width="65">
                <template #default="{ row }"><ElButton link type="primary" :aria-pressed="row.taskCode === selectedCode"
                  :disabled="busy" @click="selectTask(row)">{{ canWrite ? t('编辑', 'Edit') : t('查看', 'View') }}</ElButton></template>
              </ElTableColumn>
            </ViewportTable>
            <ElPagination v-model:current-page="taskPage" v-model:page-size="taskPageSize" :total="taskTotal"
              :page-sizes="[10, 20, 50]" :pager-count="5" size="small" layout="total, sizes, prev, pager, next"
              class="is3-list-pagination" />
          </template>
        </ElCard>
        <ElForm v-if="selected?.registered" class="is3-panel case-panel" label-position="top" @submit.prevent="submit('online')">
          <h2>{{ t('监听配置', 'Listener configuration') }}</h2>
          <label class="case-field">{{ t('产品版本', 'Product version') }}
            <ElTag data-testid="p07-product" size="small">{{ selected.id }} · v{{ selected.version }}</ElTag>
          </label>
          <p>{{ t('入库字典', 'Target dictionary') }} · <code>{{ selected.dictionary }}</code></p>
          <p class="case-caption">{{ t('采集字段', 'Reading field') }} · <code>{{ selected.field }} · {{ selected.units }}</code></p>
          <div class="case-row">
            <label class="case-field" style="flex: 1;">{{ t('任务编号', 'Task ID') }}
              <ElInput v-model.trim="taskCode" :readonly="!canChange || !!selectedCode" required data-testid="p07-task-code" /></label>
            <label class="case-field" style="width: 120px;">{{ t('协议', 'Protocol') }}
              <ElSelect v-model="protocol" :disabled="!canChange">
                <ElOption value="mqtt" label="MQTT" />
                <ElOption value="http" label="HTTP" />
              </ElSelect>
            </label>
          </div>
          <div class="case-row">
            <label class="case-field">{{ t('网关主机', 'Broker / host') }}<ElInput v-model.trim="host" :readonly="!canChange" required data-testid="p07-host" /></label>
            <label class="case-field">{{ t('端口', 'Port') }}<ElInputNumber v-model="port" :min="1" :max="65535" :disabled="!canChange" data-testid="p07-port" /></label>
          </div>
          <label class="case-field">{{ t('订阅主题 / 路由（Topic）', 'Subscription topic') }}
            <ElInput v-model.trim="topic" :readonly="!canChange" required data-testid="p07-topic" /></label>
          <div class="case-row">
            <ElButton type="primary" native-type="submit" :disabled="!canChange" data-testid="p07-online">{{ t('保存并上线', 'Save and go online') }}</ElButton>
            <ElButton :disabled="!canChange || !requestedOnline" data-testid="p07-stop" @click="stopOpen = true">{{ t('停止监听', 'Stop listener') }}</ElButton>
            <ElButton :disabled="!canChange || !command" data-testid="p07-retry" @click="submit('replay')">{{ t('用同一请求复核', 'Replay the same request') }}</ElButton>
          </div>
          <p v-if="!canWrite" class="case-caption">{{ t('启停任务由设备接入岗位操作。', 'The IoT operator starts and stops tasks.') }}</p>
          <p v-if="issue" class="case-error" role="alert">{{ issue }}</p>
        </ElForm>
        <section v-else class="is3-panel case-panel">
          <h2>{{ t('监听配置', 'Listener configuration') }}</h2>
          <p role="status">{{ selected ? t('该参考样例尚未登记。', 'This reference is unregistered.')
            : t('本工程尚无物联产品。', 'This project has no IoT products.') }}</p>
          <p v-if="selected?.topic">{{ t('受控报文主题', 'Controlled sample topic') }} · <code>{{ selected.topic }}</code></p>
          <p v-if="selected?.detail" class="case-caption">{{ t(selected.detail[0], selected.detail[1]) }}</p>
        </section>
        <section v-if="selected?.registered && canRead" class="is3-panel case-panel">
          <h2>{{ t('任务回执', 'Task receipt') }}</h2>
          <p v-if="activeTask" :data-state="displayState(activeTask)" data-testid="p07-state" role="status">
            {{ activeTask.taskCode }} · {{ stateLabel(displayState(activeTask)) }}
          </p>
          <p v-else class="case-caption">{{ t('等待监听任务回执。', 'Awaiting a listener task receipt.') }}</p>
          <p v-if="connected && activeTask" data-testid="p07-active-topic">
            {{ t('在线任务主题', 'Online task topic') }} · <code>{{ activeTask.endpoint.topic }}</code>
          </p>
          <p v-if="replayed" class="case-success" data-testid="p07-replayed">{{ t('相同请求已返回任务记录', 'The same request returned the task record') }}</p>
          <details v-if="receipt" class="product-request">
            <summary>{{ t('查看已提交参数', 'View submitted parameters') }}</summary>
            <pre>{{ JSON.stringify(receipt.command.body, null, 2) }}</pre>
          </details>
        </section>
      </div>
    </div>

    </template>

    <ElDialog v-model="stopOpen" :title="t('停止监听', 'Stop listener')" width="min(455px, 94vw)" append-to-body>
      <p v-if="activeTask"><strong>{{ activeTask.taskCode }}</strong> · {{ activeTask.endpoint.topic }}</p>
      <p>{{ t('任务配置继续保留，可再次上线。', 'The configuration is retained and can be restarted.') }}</p>
      <template #footer>
        <ElButton @click="stopOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="danger" :disabled="!canChange || !requestedOnline" data-testid="p07-stop-confirm" @click="confirmStop">
          {{ t('确认停止', 'Stop task') }}
        </ElButton>
      </template>
    </ElDialog>

    <ElDrawer v-model="productDrawerOpen" :title="t('登记网关接入版本', 'Register gateway version')" size="min(480px, 95vw)">
      <ElForm label-position="top" @submit.prevent="submitNewProduct">
        <div class="case-row" style="gap: 10px;">
          <ElFormItem :label="t('产品编号 (productId)', 'Product ID')" required style="flex: 1;">
            <ElInput v-model.trim="productForm.productId" data-testid="p07-prod-id" />
          </ElFormItem>
          <ElFormItem :label="t('版本', 'Version')" required style="width: 90px;">
            <ElInput v-model.trim="productForm.version" data-testid="p07-prod-ver" />
          </ElFormItem>
        </div>
        <ElFormItem :label="t('产品名称', 'Product name')" required>
          <ElInput v-model.trim="productForm.name" data-testid="p07-prod-name" />
        </ElFormItem>
        <ElFormItem :label="t('入库时序字典编码 (dictionaryCode)', 'Target timeseries dictionary')" required>
          <ElInput v-model.trim="productForm.dictionaryCode" data-testid="p07-prod-dict" />
          <small class="case-caption">{{ t('若当前工程尚未建立该字典，服务端将自动创建标准三标签时序字典。', 'Auto-creates a compliant 3-tag timeseries dictionary if absent.') }}</small>
        </ElFormItem>
        <ElFormItem :label="t('默认订阅主题 (Topic)', 'Default topic')" required>
          <ElInput v-model.trim="productForm.topic" data-testid="p07-prod-topic" />
        </ElFormItem>
        <ElFormItem :label="t('换算模板版本', 'Conversion template version')" required>
          <ElSelect v-model="productForm.templateKey" filterable :disabled="templateState !== 'ready'"
            :placeholder="t('选择已发布模板', 'Select a published template')" data-testid="p07-prod-template">
            <ElOption v-for="rule in templates" :key="templateVersionKey(rule)" :value="templateVersionKey(rule)"
              :label="`${rule.templateId} · v${rule.version}`" />
          </ElSelect>
          <small v-if="selectedRule" class="case-caption rule-summary"><code>{{ selectedRule.field }}</code> ·
            {{ selectedRule.sourceUnit }} → {{ selectedRule.targetUnit }} · × {{ selectedRule.factor }} + ({{ selectedRule.offset }})</small>
          <ElButton v-else-if="templateState === 'ready' && !templates.length" link type="primary" @click="goToTemplates">
            {{ t('先发布换算模板', 'Publish a template first') }}
          </ElButton>
          <ElButton v-else-if="templateState === 'error'" link type="primary" @click="readTemplates()">{{ t('重新读取模板', 'Retry loading templates') }}</ElButton>
        </ElFormItem>
        <ElAlert v-if="productError" :title="productError" type="error" show-icon :closable="false" style="margin-bottom: 10px;" />
        <div class="case-row">
          <ElButton @click="productDrawerOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
          <ElButton type="primary" native-type="submit" :loading="creatingProduct" :disabled="!selectedRule || !canCreateProduct" data-testid="p07-prod-submit">
            {{ t('保存网关接入版本', 'Save gateway version') }}
          </ElButton>
        </div>
      </ElForm>
    </ElDrawer>
  </article>
</template>

<style scoped>
.template-edit { padding: 12px; margin-bottom: 10px; border: 1px solid var(--line); border-radius: 6px; }
.template-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(180px, 100%), 1fr)); gap: 0 10px; }
.template-fields .el-input-number { width: 100%; }
.template-edit .el-alert { margin-bottom: 10px; }
.rule-summary, .listener-title code { overflow-wrap: anywhere; }
.rule-summary { display: block; margin-top: 4px; }
.listener-title h2 { margin: 0; font-size: 14px; }
.product-filters { margin-bottom: 8px; }
.product-filters .el-select { width: 9rem; }
.product-request summary { cursor: pointer; }
.product-request pre { white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
