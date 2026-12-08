<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { useMeasurementPage } from './measurementPage'
import PointDirectory from './PointDirectory.vue'
import { definitionKey, definitionLabel, productRef, useIotDirectoryCommands, type DeviceChannel,
  type IotDevice, type IotProductDefinition } from './iotDirectory'

type Edit = 'device' | 'wire' | 'point' | 'source' | 'stop'
const { api, auth, sessionKey, t } = useWorkbench()
const { execute } = useIotDirectoryCommands()
const route = useRoute()
const points = useMeasurementPage()
const pointRows = computed(() => points.data.value.items.map(item => ({
  id: item.objectId, name: item.name, category: item.category, context: item.parentName,
})))
const devices = ref<IotDevice[]>([])
const channels = ref<DeviceChannel[]>([])
const legacyChannels = ref<components['schemas']['LegacyDeviceChannel'][] | undefined>()
const products = ref<IotProductDefinition[]>([])
const selectedDevice = ref('')
const selectedChannel = ref('')
const query = ref('')
const status = ref<DeviceChannel['state'] | ''>('')
const loading = ref(false)
const problem = ref('')
const edit = ref<Edit>()
const submitting = ref(false)
const editProblem = ref('')
const form = reactive({ device: '', product: '', wire: '', point: '', siteId: '', gatewayId: '', address: '', reason: '' })
const canRead = computed(() => auth.session?.iotDirectoryAvailable === true)
const canWrite = computed(() => canRead.value && auth.session?.role === 'iot_engineer')
const rowsByDevice = computed(() => {
  const result = new Map<string, DeviceChannel[]>()
  for (const item of channels.value) {
    if (!result.has(item.deviceId)) result.set(item.deviceId, [])
    result.get(item.deviceId)!.push(item)
  }
  return result
})
const visibleDevices = computed(() => {
  const term = query.value.trim().toLocaleLowerCase()
  return devices.value.filter(device => (rowsByDevice.value.get(device.deviceId) ?? []).some(item =>
    (!status.value || item.state === status.value) &&
    [device.deviceId, definitionLabel(device.product), item.standardCode, item.wireChannel, item.draftPointId, item.currentPointId]
      .some(text => text?.toLocaleLowerCase().includes(term))))
})
const visibleLegacy = computed(() => {
  if (status.value) return []
  const term = query.value.trim().toLocaleLowerCase()
  return (legacyChannels.value ?? []).filter(row =>
    [row.deviceId, row.wireChannel, row.pointId].some(text => text.toLocaleLowerCase().includes(term)))
})
const activeDevice = computed(() => visibleDevices.value.find(item => item.deviceId === selectedDevice.value) ?? visibleDevices.value[0])
const activeRows = computed(() => activeDevice.value ? rowsByDevice.value.get(activeDevice.value.deviceId) ?? [] : [])
const activeChannel = computed(() => activeRows.value.find(item => item.channelId === selectedChannel.value) ?? activeRows.value[0])
const chosenProduct = computed(() => products.value.find(item => definitionKey(productRef(item)) === form.product))
const hasReason = computed(() => !!form.reason.trim())
const ready = computed(() => {
  if (!canWrite.value) return false
  switch (edit.value) {
    case 'device': return !!form.device && !!chosenProduct.value
    case 'source': return !!form.siteId && !!form.gatewayId && hasReason.value
    case 'wire': return !!form.wire && hasReason.value
    case 'point': return !!form.point
    case 'stop': return hasReason.value
    default: return false
  }
})
const stateName = (key: DeviceChannel['state']) => ({
  unbound: t('待绑定', 'Unbound'), draft: t('待试采', 'Awaiting trial'),
  enabled: t('已启用', 'Enabled'), stopped: t('已停止', 'Stopped'),
})[key]
const dialogTitle = computed(() => {
  switch (edit.value) {
    case 'device': return t('登记设备', 'Register device')
    case 'wire': return t('登记原始通道', 'Set wire channel')
    case 'point': return t('选择台账测点', 'Select a registered point')
    case 'source': return t('配置来源网关', 'Configure source gateway')
    case 'stop': return t('停止采集', 'Stop collection')
    default: return ''
  }
})
const dialogOpen = computed({ get: () => !!edit.value, set: (value: boolean) => { if (!value) edit.value = undefined } })

let loadRequest: AbortController | undefined
async function read() {
  loadRequest?.abort()
  if (!canRead.value) return
  const request = new AbortController()
  loadRequest = request
  const { signal } = request
  loading.value = true
  problem.value = ''
  try {
    const [knownDevices, knownChannels, publishedProducts, pendingChannels] = await Promise.all([
      api.json<IotDevice[]>('/iot/devices', { signal }),
      api.json<DeviceChannel[]>('/iot/device-channels', { signal }),
      api.json<IotProductDefinition[]>('/iot/product-versions', { signal }),
      api.json<components['schemas']['LegacyDeviceChannel'][]>('/iot/legacy-device-channels', { signal }).catch(() => undefined),
    ])
    if (signal.aborted) return
    devices.value = knownDevices
    channels.value = knownChannels
    products.value = publishedProducts
    legacyChannels.value = pendingChannels
  } catch {
    if (!signal.aborted) problem.value = t('设备目录读取失败。请刷新后重试。', 'Could not load devices. Refresh and try again.')
  } finally { if (!signal.aborted) loading.value = false }
}
watch(sessionKey, (_, _old, cleanup) => {
  devices.value = []
  channels.value = []
  legacyChannels.value = undefined
  products.value = []
  selectedDevice.value = ''
  selectedChannel.value = ''
  edit.value = undefined
  submitting.value = false
  void read()
  cleanup(() => loadRequest?.abort())
}, { immediate: true, flush: 'sync' })
watch([canWrite, () => route.query.product, () => route.query.version, () => route.query.create], ([permitted, product, version, create]) => {
  if (permitted && create === '1' && typeof product === 'string' && typeof version === 'string') {
    open('device')
    form.product = definitionKey({ code: product, version })
  }
}, { immediate: true })

function selectDevice(id: string) {
  selectedDevice.value = id
  selectedChannel.value = ''
}
function open(kind: Edit) {
  editProblem.value = ''
  const source = activeDevice.value?.source
  Object.assign(form, { device: '', product: '', wire: activeChannel.value?.wireChannel ?? '',
    point: activeChannel.value?.draftPointId ?? activeChannel.value?.currentPointId ?? '',
    siteId: source?.siteId ?? '', gatewayId: source?.gatewayId ?? '', address: source?.protocolAddress ?? '', reason: '' })
  edit.value = kind
}

async function save() {
  if (!ready.value || submitting.value) return
  const scope = sessionKey.value
  const device = activeDevice.value
  const channel = activeChannel.value
  submitting.value = true
  editProblem.value = ''
  try {
    if (edit.value === 'device' && chosenProduct.value) {
      const created = await execute<IotDevice>('/iot/devices', 'POST', {
        deviceId: form.device.trim(), product: productRef(chosenProduct.value),
      })
      if (scope !== sessionKey.value) return
      query.value = ''
      status.value = ''
      selectDevice(created.deviceId)
    } else if (edit.value === 'source' && device) {
      await execute('/iot/devices/{deviceId}/source', 'PUT', { expectedRevision: device.revision, reason: form.reason.trim(),
        source: { siteId: form.siteId.trim(), gatewayId: form.gatewayId.trim(), protocolAddress: form.address.trim() || undefined },
      }, { deviceId: device.deviceId })
    } else if (channel) {
      const params = { channelId: channel.channelId }
      const expectedRevision = channel.channelRevision
      if (edit.value === 'wire') {
        await execute('/iot/device-channels/{channelId}/wire-alias', 'PUT',
          { expectedRevision, wireChannel: form.wire.trim(), evidenceRef: form.reason.trim() }, params)
      } else if (edit.value === 'point') {
        await execute('/iot/device-channels/{channelId}/draft', 'PUT', { expectedRevision, pointId: form.point }, params)
      } else if (edit.value === 'stop') {
        await execute('/iot/device-channels/{channelId}/stop', 'POST', { expectedRevision, reason: form.reason.trim() }, params)
      }
    }
    if (scope !== sessionKey.value) return
    edit.value = undefined
    ElMessage.success(t('配置已保存', 'Configuration saved'))
    await read()
  } catch (failure) {
    if (scope === sessionKey.value) editProblem.value = failure instanceof Error ? failure.message : t('保存失败', 'Could not save')
  } finally { if (scope === sessionKey.value) submitting.value = false }
}
</script>

<template>
  <article class="case-page device-directory" data-testid="p25-page">
    <ElAlert v-if="!canRead" type="info" :closable="false"
      :title="t('当前岗位无权查看设备与通道', 'Your current role cannot view devices and channels')" />
    <template v-else>
      <RoleActionGuard :required-roles="['iot_engineer']"
        action-label-zh="登记设备与设置通道" action-label-en="registering devices and configuring channels" />
      <ElAlert v-if="problem" type="error" :closable="false" :title="problem" />
      <div class="directory-grid" v-loading="loading">
        <section class="is3-panel directory-panel">
          <div class="is3-card-head">
            <h2>{{ t('设备目录', 'Device directory') }}</h2>
            <div class="case-row">
              <ElButton size="small" link @click="read">{{ t('刷新', 'Refresh') }}</ElButton>
              <ElButton v-if="canWrite" type="primary" size="small" data-testid="p25-register" @click="open('device')">
                {{ t('登记设备', 'Register device') }}
              </ElButton>
            </div>
          </div>
          <ElInput v-model="query" clearable data-testid="p25-search"
            :aria-label="t('搜索设备、通道或测点', 'Search devices, channels or points')"
            :placeholder="t('搜索设备、通道或测点', 'Search devices, channels or points')" />
          <ElSelect v-model="status" :empty-values="[null, undefined]" :aria-label="t('筛选通道状态', 'Filter channel state')">
            <ElOption value="" :label="t('全部状态', 'All states')" />
            <ElOption v-for="key in (['unbound','draft','enabled','stopped'] as const)" :key="key" :value="key" :label="stateName(key)" />
          </ElSelect>
          <div v-if="visibleDevices.length" class="directory-list">
            <button v-for="device in visibleDevices" :key="device.deviceId" type="button" class="directory-row"
              :data-testid="'p25-device-' + device.deviceId" :aria-pressed="device.deviceId === activeDevice?.deviceId"
              @click="selectDevice(device.deviceId)">
              <span><strong>{{ device.deviceId }}</strong><small>{{ definitionLabel(device.product) }}</small></span>
              <small>{{ t(`${rowsByDevice.get(device.deviceId)?.length ?? 0} 路`, `${rowsByDevice.get(device.deviceId)?.length ?? 0} channels`) }}</small>
            </button>
          </div>
          <ElEmpty v-else-if="!loading && !visibleLegacy.length" :image-size="42"
            :description="devices.length ? t('没有匹配的设备', 'No matching devices') : t('本工程暂无已建档设备', 'No devices registered in this project')" />
          <section v-if="visibleLegacy.length" class="legacy-directory" data-testid="p25-legacy-devices"
            :aria-label="t('待补全设备', 'Devices pending registration')">
            <h3>{{ t('待补全设备', 'Devices pending registration') }}</h3>
            <p class="case-caption">{{ t('已有通道和测点关系，待核对产品版本和标准通道。', 'Existing channel-to-point links. Product versions and standard channels await confirmation.') }}</p>
            <ul>
              <li v-for="row in visibleLegacy" :key="JSON.stringify([row.deviceId, row.wireChannel])">
                <strong>{{ row.deviceId }}</strong><code>{{ row.wireChannel }} → {{ row.pointId }}</code>
              </li>
            </ul>
          </section>
          <p v-else-if="!loading && !problem && legacyChannels === undefined" class="case-caption" role="status">
            {{ t('待补全设备读取失败，请刷新后重试。', 'Could not load devices pending registration. Refresh and try again.') }}
          </p>
        </section>
        <section class="is3-panel directory-panel" data-testid="p25-detail">
          <template v-if="activeDevice">
            <header class="is3-card-head">
              <h2>{{ activeDevice.deviceId }}</h2><code>{{ definitionLabel(activeDevice.product) }}</code>
            </header>
            <div v-if="canWrite" class="is3-card-head">
              <span v-if="activeDevice.source">{{ activeDevice.source.siteId }} · {{ activeDevice.source.gatewayId }}</span>
              <span v-else>{{ t('来源网关待登记', 'Source gateway pending') }}</span>
              <ElButton size="small" data-testid="p25-source" @click="open('source')">{{ t('配置来源网关', 'Configure source gateway') }}</ElButton>
            </div>
            <div class="channel-list">
              <button v-for="channel in activeRows" :key="channel.channelId" type="button" class="directory-row channel-row"
                :aria-pressed="channel.channelId === activeChannel?.channelId" :data-testid="'p25-channel-' + channel.standardCode"
                @click="selectedChannel = channel.channelId">
                <strong>{{ channel.standardCode }}</strong>
                <span>{{ channel.currentPointId ?? '—' }}<small v-if="channel.draftPointId">{{ t('候选', 'Candidate') }} {{ channel.draftPointId }}</small></span>
                <ElTag size="small" :type="channel.state === 'enabled' ? 'success' : 'info'">{{ stateName(channel.state) }}</ElTag>
              </button>
            </div>
            <template v-if="activeChannel">
              <dl class="channel-details">
                <dt>{{ t('原始通道', 'Wire channel') }}</dt><dd>{{ activeChannel.wireChannel || t('待登记', 'Not set') }}</dd>
                <dt>{{ t('测量项', 'Measurement') }}</dt><dd>{{ definitionLabel(activeChannel.measurement) }} · {{ activeChannel.unit }}</dd>
                <dt>{{ t('载荷字段', 'Payload field') }}</dt><dd>{{ activeChannel.payloadField }} · {{ activeChannel.sourceUnit }} → {{ activeChannel.unit }}</dd>
                <dt>{{ t('当前 / 候选修订', 'Active / candidate revision') }}</dt><dd>{{ activeChannel.currentRevision ?? '—' }} / {{ activeChannel.draftRevision ?? '—' }}</dd>
              </dl>
              <div v-if="canWrite" class="case-row">
                <ElButton size="small" data-testid="p25-wire" :disabled="!!activeChannel.currentRevision" @click="open('wire')">{{ t('登记原始通道', 'Set wire channel') }}</ElButton>
                <ElButton size="small" data-testid="p25-binding" :disabled="!activeChannel.wireChannel" @click="open('point')">{{ t('选择测点', 'Select point') }}</ElButton>
                <RouterLink v-if="activeChannel.draftRevision" :to="{ path: '/iot/onboarding', query: { channelId: activeChannel.channelId } }"
                  data-testid="p25-trial">{{ t('去试采', 'Run sampling') }}</RouterLink>
                <ElButton v-if="activeChannel.currentRevision" size="small" data-testid="p25-stop" @click="open('stop')">{{ t('停止采集', 'Stop collection') }}</ElButton>
              </div>
            </template>
          </template>
          <ElEmpty v-else-if="!loading" :image-size="42" :description="t('请选择设备', 'Select a device')" />
        </section>
      </div>
    </template>

    <ElDialog v-model="dialogOpen" :title="dialogTitle" width="min(560px, 92vw)" :close-on-click-modal="!submitting" data-testid="p25-dialog">
      <ElForm v-if="edit" label-position="top" @submit.prevent="save">
        <ElAlert v-if="editProblem" type="error" :closable="false" :title="editProblem" />
        <template v-if="edit === 'device'">
          <ElFormItem :label="t('设备编号', 'Device ID')" required><ElInput v-model.trim="form.device" data-testid="p25-device-id" /></ElFormItem>
          <ElFormItem :label="t('产品版本', 'Product version')" required>
            <ElSelect v-model="form.product" filterable data-testid="p25-product">
              <ElOption v-for="item in products" :key="definitionKey(productRef(item))"
                :label="item.name + ' · ' + definitionLabel(productRef(item))" :value="definitionKey(productRef(item))" />
            </ElSelect>
          </ElFormItem>
          <p v-if="!products.length"><RouterLink to="/iot/products">{{ t('发布带标准通道的产品版本', 'Publish a product version with standard channels') }}</RouterLink></p>
          <p v-if="chosenProduct" data-testid="p25-slot-preview">{{ t('将生成', 'Channels to generate') }} {{ chosenProduct.standardChannels.map(item => item.standardCode).join('、') }}</p>
        </template>
        <ElFormItem v-else-if="edit === 'wire'" :label="t('报文原始通道号', 'Wire channel ID')" required>
          <ElInput v-model.trim="form.wire" data-testid="p25-wire-id" />
        </ElFormItem>
        <PointDirectory v-else-if="edit === 'point'" :entries="pointRows" :controls="points.controls.value"
          :selected="form.point" :loading="points.loading.value" :issue="points.error.value"
          :disabled="submitting" @select="form.point = $event" @retry="points.reload" />
        <template v-else-if="edit === 'source'">
          <ElFormItem :label="t('站点标识', 'Site ID')" required><ElInput v-model.trim="form.siteId" data-testid="p25-site-id" /></ElFormItem>
          <ElFormItem :label="t('网关标识', 'Gateway ID')" required><ElInput v-model.trim="form.gatewayId" data-testid="p25-gateway-id" /></ElFormItem>
          <ElFormItem :label="t('协议地址', 'Protocol address')"><ElInput v-model.trim="form.address" /></ElFormItem>
        </template>
        <ElFormItem v-if="edit === 'source' || edit === 'wire' || edit === 'stop'" :label="t('配置依据', 'Reason or reference')" required>
          <ElInput v-model.trim="form.reason" data-testid="p25-reason" />
        </ElFormItem>
        <div class="case-row directory-actions">
          <ElButton :disabled="submitting" @click="edit = undefined">{{ t('取消', 'Cancel') }}</ElButton>
          <ElButton native-type="submit" type="primary" :loading="submitting" :disabled="!ready" data-testid="p25-save">{{ t('确认', 'Confirm') }}</ElButton>
        </div>
      </ElForm>
    </ElDialog>
  </article>
</template>

<style scoped>
.device-directory { min-height: 0; }
.directory-grid { display: grid; grid-template-columns: minmax(230px, 1fr) minmax(0, 2fr); flex: 1; min-height: 0; gap: 12px; }
.directory-panel { display: flex; min-width: 0; min-height: 0; flex-direction: column; gap: 12px; padding: 16px; }
.directory-list, .channel-list { min-height: 0; overflow: auto; }
.directory-list { flex: 1; }
.legacy-directory { border-top: 1px solid var(--line); padding-top: 10px; }
.legacy-directory h3 { margin: 0; font-size: var(--type-body); }
.legacy-directory ul { list-style: none; padding: 0; margin: 0; max-height: 28vh; overflow: auto; }
.legacy-directory li { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 5px 10px; padding: 6px 0; overflow-wrap: anywhere; }
.directory-row { width: 100%; display: flex; gap: 8px; justify-content: space-between; align-items: center;
  text-align: start; padding: 10px 12px; border: 1px solid var(--el-border-color-lighter); border-radius: 6px;
  color: var(--el-text-color-primary); background: var(--el-bg-color); font: inherit; cursor: pointer; overflow-wrap: anywhere; }
.directory-row + .directory-row { margin-top: 4px; }
.directory-row[aria-pressed="true"] { background: var(--el-color-primary-light-9); border-color: var(--el-color-primary-light-5); }
.directory-row small { display: block; color: var(--el-text-color-secondary); }
.channel-row { display: grid; grid-template-columns: minmax(60px, 1fr) minmax(90px, 2fr) minmax(70px, auto); }
.channel-details { display: grid; grid-template-columns: minmax(85px, auto) minmax(0, 1fr); gap: 8px 14px; margin: 0; }
.channel-details dd { margin: 0; min-width: 0; overflow-wrap: anywhere; }
.channel-details dt { color: var(--el-text-color-secondary); }
.directory-actions { justify-content: flex-end; margin-top: 14px; }
@media (max-width: 820px) {
  .directory-grid { grid-template-columns: minmax(0, 1fr); }
  .directory-list { max-height: 28vh; }
}
</style>
