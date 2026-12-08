<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import type { components } from '../../generated/platform.openapi'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { useWorkbench } from '../../workbench/context'
import { parseFrameFile } from './telemetryTrial'
import { definitionLabel, useIotDirectoryCommands, type DeviceChannel } from './iotDirectory'

type Frame = components['schemas']['Raw']
type TrialGroup = components['schemas']['IotTrialGroup']
type TrialResult = components['schemas']['IotTrialResult']
type ChannelCommand = components['schemas']['IotChannelCommandResult']
const { api, auth, sessionKey, t } = useWorkbench()
const { execute } = useIotDirectoryCommands()
const route = useRoute()
const channels = ref<DeviceChannel[]>([])
const selected = ref('')
const frames = ref<Frame[]>([])
const uploadName = ref('')
const inputHash = ref('')
const fileInput = ref<HTMLInputElement>()
const results = ref<TrialResult[]>([])
const activated = ref(new Set<string>())
const issue = ref('')
const reading = ref(false)
const directoryReady = ref(false)
const pending = ref(false)
const work = ref(false)
const write = computed(() => auth.session?.iotDirectoryAvailable && auth.session?.role === 'iot_engineer')
const matchKey = (deviceId: string, wireChannel: string) => JSON.stringify([deviceId, wireChannel])
const channelByWire = computed(() => new Map(channels.value.filter(channel => channel.wireChannel)
  .map(channel => [matchKey(channel.deviceId, channel.wireChannel!), channel])))
const channelById = computed(() => new Map(channels.value.map(channel => [channel.channelId, channel])))
const chosen = computed(() => channelById.value.get(selected.value))
const groups = computed<TrialGroup[]>(() => {
  const seen = new Map<string, TrialGroup>()
  for (const frame of frames.value) {
    const key = matchKey(frame.deviceId, frame.channel)
    const channel = channelByWire.value.get(key)
    const group = seen.get(key) ?? { deviceId: frame.deviceId, wireChannel: frame.channel,
      channelId: channel?.channelId, expectedRevision: channel?.channelRevision, frames: [] }
    group.frames.push(frame)
    seen.set(key, group)
  }
  return Array.from(seen.values())
})
const selectedGroup = computed(() => groups.value.find(group => group.channelId === selected.value))
const groupsToTrial = computed(() => selectedGroup.value ? [selectedGroup.value] : groups.value)
const eligibleForReplay = computed(() => auth.session?.telemetryReplayAvailable === true
  && !!selectedGroup.value?.frames.length && !!chosen.value?.currentRevision)
const outcomes = {
  passed: ['通过', 'Passed'], failed: ['失败', 'Failed'], stale: ['已变更', 'Changed'],
  unbound: ['待绑定', 'Unbound'], unmatched: ['未匹配', 'Unmatched'],
} as const
const qualities = {
  good: ['有效', 'Valid'], missing: ['缺测', 'Missing'], late: ['迟到', 'Late'],
  duplicate: ['重复', 'Duplicate'], conflict: ['冲突', 'Conflict'],
} as const
const replaySummary = ref('')
let controller: AbortController | undefined
let fileGeneration = 0

async function readChannels() {
  controller?.abort()
  const request = new AbortController()
  controller = request
  reading.value = true
  directoryReady.value = false
  try {
    const loaded = await api.json<DeviceChannel[]>('/iot/device-channels', { signal: request.signal })
    if (request.signal.aborted) return
    channels.value = loaded
    if (typeof route.query.channelId === 'string' && channelById.value.has(route.query.channelId)) selected.value = route.query.channelId
    directoryReady.value = true
  } catch {
    if (!request.signal.aborted) issue.value = t('无法读取已登记通道。', 'Could not load registered channels.')
  } finally { if (!request.signal.aborted) reading.value = false }
}

watch(sessionKey, (_, _old, cleanup) => {
  ++fileGeneration
  channels.value = []
  selected.value = ''
  frames.value = []
  results.value = []
  activated.value = new Set()
  inputHash.value = ''
  uploadName.value = ''
  issue.value = ''
  replaySummary.value = ''
  pending.value = false
  work.value = false
  void readChannels()
  cleanup(() => controller?.abort())
}, { immediate: true, flush: 'sync' })

async function loadFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  const generation = ++fileGeneration
  pending.value = true
  issue.value = ''
  results.value = []
  frames.value = []
  inputHash.value = ''
  uploadName.value = ''
  replaySummary.value = ''
  try {
    if (file.size > 4 * 1024 * 1024) throw new Error(t('报文文件须小于等于 4 MiB', 'The frame file must be 4 MiB or smaller'))
    const bytes = await file.arrayBuffer()
    const decoded = parseFrameFile(file.name, new TextDecoder().decode(bytes))
    if (decoded.length > 1000) throw new Error(t('一次最多导入 1000 条报文', 'Import up to 1000 frames at a time'))
    const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
    if (generation !== fileGeneration) return
    frames.value = decoded
    inputHash.value = Array.from(digest, value => value.toString(16).padStart(2, '0')).join('')
    uploadName.value = file.name
  } catch (error) {
    if (generation === fileGeneration) issue.value = t('无法读取报文。请核对设备编号、通道、时区、序号及 JSON 载荷，并确认文件不超过 4 MiB 或 1000 条。',
      'Check device IDs, channels, time zones, sequence numbers and JSON payloads. Files may contain up to 1000 frames and 4 MiB.')
  } finally { if (generation === fileGeneration) pending.value = false }
}

async function preview(allChannels: boolean) {
  if (!write.value || !directoryReady.value || !inputHash.value || work.value) return
  const target = allChannels ? groups.value : groupsToTrial.value
  if (!target.length || target.length > 32 || target.some(group => group.frames.length > 500)) {
    issue.value = t('每批最多 32 路，每路最多 500 条。', 'Use up to 32 channels per batch and 500 frames per channel.')
    return
  }
  const scope = sessionKey.value
  issue.value = ''
  results.value = []
  work.value = true
  try {
    const result = await execute<components['schemas']['IotTrialResults']>('/iot/channel-trials', 'POST',
      { source: 'field_file', inputSHA256: inputHash.value, groups: target })
    if (scope === sessionKey.value) {
      results.value = result.items
      if (result.items.some(item => item.outcome === 'stale')) await readChannels()
    }
  } catch (error) {
    if (scope === sessionKey.value) issue.value = error instanceof Error ? error.message : t('试采失败', 'Sampling failed')
  } finally { if (scope === sessionKey.value) work.value = false }
}

async function enable(result: TrialResult) {
  if (!write.value || !result.channelId || !result.receiptId || work.value || result.outcome !== 'passed') return
  const channel = channelById.value.get(result.channelId)
  if (!channel || channel.draftRevision !== result.bindingRevision) return
  const scope = sessionKey.value
  try {
    await ElMessageBox.confirm(
      t(`启用 ${result.deviceId} / ${result.wireChannel} 到测点 ${channel.draftPointId}？`,
        `Enable ${result.deviceId} / ${result.wireChannel} at point ${channel.draftPointId}?`),
      t('启用当前修订', 'Enable this revision'), { type: 'warning' })
  } catch { return }
  if (scope !== sessionKey.value) return
  work.value = true
  issue.value = ''
  try {
    await execute<ChannelCommand>('/iot/device-channels/{channelId}/activate', 'POST',
      { expectedRevision: channel.channelRevision, receiptId: result.receiptId }, { channelId: result.channelId })
    if (scope !== sessionKey.value) return
    activated.value = new Set([...activated.value, result.channelId])
    await readChannels()
  } catch (error) {
    if (scope === sessionKey.value) {
      issue.value = error instanceof Error ? error.message : t('启用失败', 'Could not enable')
      await readChannels()
    }
  } finally { if (scope === sessionKey.value) work.value = false }
}

async function replay() {
  if (!write.value || !directoryReady.value || !selectedGroup.value || !eligibleForReplay.value || work.value) return
  const scope = sessionKey.value
  work.value = true
  issue.value = ''
  replaySummary.value = ''
  let accepted = 0
  let duplicates = 0
  let rejected = 0
  try {
    for (const body of selectedGroup.value.frames) {
      if (scope !== sessionKey.value) return
      try {
        const result = await api.json<components['schemas']['IngestObservation200Response']>('/iot/telemetry-replays',
          { method: 'POST', body })
        if (result.outcome === 'duplicate') duplicates++
        else accepted++
      } catch (error) {
        rejected++
        if (error instanceof Error && !issue.value) issue.value = error.message
      }
    }
    if (scope === sessionKey.value) replaySummary.value = t(
      `入库 ${accepted} 条，重复 ${duplicates} 条，拒绝 ${rejected} 条`,
      `Stored ${accepted}, duplicates ${duplicates}, rejected ${rejected}`)
  } finally { if (scope === sessionKey.value) work.value = false }
}
</script>

<template>
  <div class="registered-sampling" data-testid="p08-registered-sampling">
    <RoleActionGuard :required-roles="['iot_engineer']"
      action-label-zh="对已登记通道试采并启用" action-label-en="sampling and enabling registered channels" />
    <ElAlert v-if="issue" type="error" :closable="false" :title="issue" />
    <div class="sampling-grid">
      <section class="is3-panel sampling-panel">
        <header class="is3-card-head">
          <h2>{{ t('试采报文', 'Sampling frames') }}</h2>
          <RouterLink to="/iot/channels">{{ t('设备与通道', 'Devices and Channels') }}</RouterLink>
        </header>
        <ElForm label-position="top">
          <ElFormItem :label="t('已登记通道', 'Registered channels')">
            <ElSelect v-model="selected" filterable clearable :disabled="reading || work" data-testid="p08-registered-channel">
              <ElOption v-for="item in channels.filter(row => row.wireChannel)" :key="item.channelId" :value="item.channelId"
                :label="`${item.deviceId} / ${item.wireChannel} · ${item.draftPointId ?? item.currentPointId ?? '—'}`" />
            </ElSelect>
          </ElFormItem>
        </ElForm>
        <dl v-if="chosen" class="sampling-details">
          <dt>{{ t('工程测点', 'Registered point') }}</dt><dd>{{ chosen.draftPointId ?? chosen.currentPointId ?? '—' }}</dd>
          <dt>{{ t('测量项', 'Measurement') }}</dt><dd>{{ definitionLabel(chosen.measurement) }}</dd>
          <dt>{{ t('载荷取值', 'Payload field') }}</dt><dd>{{ chosen.payloadField }} · {{ chosen.sourceUnit }} → {{ chosen.unit }}</dd>
        </dl>
        <p v-if="!reading && !channels.some(item => item.draftRevision || item.currentRevision)" class="case-caption">
          {{ t('请先在设备目录登记原始通道号和台账测点。', 'Set the wire channel and registered point in the device directory first.') }}
        </p>
        <input ref="fileInput" type="file" accept=".ndjson,.jsonl,.csv" hidden data-testid="p08-registered-file" @change="loadFile" />
        <div v-if="write" class="case-row">
          <ElButton size="small" :loading="pending" :disabled="work" @click="fileInput?.click()">
            {{ t('选择 NDJSON / CSV 报文', 'Choose NDJSON / CSV frames') }}
          </ElButton>
          <small v-if="uploadName">{{ uploadName }} · {{ t(`${frames.length} 条 / ${groups.length} 路`, `${frames.length} frames / ${groups.length} channels`) }}</small>
        </div>
        <template v-if="frames.length && write">
          <div class="case-row">
            <ElButton size="small" type="primary" :loading="work" :disabled="!directoryReady || !selectedGroup?.frames.length" data-testid="p08-trial-selected" @click="preview(false)">
              {{ t('试采所选通道', 'Sample selected channel') }}
            </ElButton>
            <ElButton size="small" :disabled="work || !directoryReady" data-testid="p08-trial-all" @click="preview(true)">
              {{ t('按通道分组试采', 'Sample all channel groups') }}
            </ElButton>
            <ElButton v-if="eligibleForReplay" size="small" :disabled="work || !directoryReady" data-testid="p08-replay-registered" @click="replay">
              {{ t('回放所选已启用通道', 'Replay selected enabled channel') }}
            </ElButton>
          </div>
          <p v-if="replaySummary" role="status" data-testid="p08-registered-replay-result">{{ replaySummary }}</p>
        </template>
      </section>
      <section class="is3-panel sampling-panel">
        <h2>{{ t('试采结果', 'Sampling results') }}</h2>
        <ElEmpty v-if="!results.length" :image-size="42" :description="t('尚未生成试采回执', 'No sampling receipts yet')" />
        <div v-else class="sampling-results">
          <section v-for="(item,index) in results" :key="item.receiptId ?? index" class="sampling-result" data-testid="p08-trial-result">
            <div class="is3-card-head">
              <strong>{{ item.deviceId }} / {{ item.wireChannel }}</strong>
              <ElTag :type="item.outcome === 'passed' ? 'success' : 'info'" size="small">{{ t(outcomes[item.outcome][0], outcomes[item.outcome][1]) }}</ElTag>
            </div>
            <small v-if="item.reason">{{ item.reason }}</small>
            <ElTable v-if="item.samples?.length" :data="item.samples" size="small" max-height="230">
              <ElTableColumn prop="seq" :label="t('序号', 'Seq.')" width="66" />
              <ElTableColumn :label="t('原始值', 'Raw value')" min-width="92">
                <template #default="{ row }">{{ row.rawValue ?? '—' }} {{ row.rawUnit }}</template>
              </ElTableColumn>
              <ElTableColumn :label="t('工程值', 'Engineering value')" min-width="95">
                <template #default="{ row }">{{ row.value ?? '—' }} {{ row.unit }}</template>
              </ElTableColumn>
              <ElTableColumn :label="t('质量', 'Quality')" min-width="80">
                <template #default="{ row }">{{ t(qualities[row.quality as keyof typeof qualities][0], qualities[row.quality as keyof typeof qualities][1]) }}</template>
              </ElTableColumn>
            </ElTable>
            <div v-if="item.receiptId" class="case-row">
              <small>{{ t('修订', 'Revision') }} {{ item.bindingRevision }} · <code>{{ item.receiptId }}</code></small>
              <ElTag v-if="item.channelId && activated.has(item.channelId)" type="success" size="small">{{ t('已启用', 'Enabled') }}</ElTag>
              <ElButton v-else-if="write && item.outcome === 'passed' && item.channelId && channelById.get(item.channelId)?.draftRevision === item.bindingRevision"
                size="small" type="primary" :disabled="work" data-testid="p08-enable-registered" @click="enable(item)">
                {{ t('确认启用', 'Enable') }}
              </ElButton>
            </div>
          </section>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.registered-sampling { display: flex; flex: 1; flex-direction: column; gap: 10px; min-height: 0; }
.sampling-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); flex: 1; min-height: 0; gap: 12px; }
.sampling-panel { display: flex; flex-direction: column; gap: 12px; min-height: 0; min-width: 0; padding: 16px; }
.sampling-details { margin: 0; display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 6px 16px; }
.sampling-details dd { margin: 0; overflow-wrap: anywhere; }
.sampling-details dt, .sampling-panel small { color: var(--el-text-color-secondary); }
.sampling-results { min-height: 0; overflow: auto; }
.sampling-result { display: flex; flex-direction: column; gap: 8px; margin-bottom: 12px; padding-bottom: 12px;
  border-bottom: 1px solid var(--el-border-color-lighter); overflow-wrap: anywhere; }
@media (max-width: 820px) {
  .sampling-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
