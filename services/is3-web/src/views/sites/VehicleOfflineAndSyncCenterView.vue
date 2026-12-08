<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { useWorkbench } from '../../workbench/context'
import { keyFor, usePageActions, type Model } from '../duty/workbenchActions'

const { api, auth, t, project } = useWorkbench()
const { busy, fault, run, describe } = usePageActions()
const workflow = computed(() => project.setup?.workflows?.offline)
const canSync = computed(() => auth.session?.role === 'operator')
const ledger = shallowRef<Model<'Package'> | null>(null)
const batch = shallowRef<Model<'SyncState'> | null>(null)
const included = ref(true)
const batchId = ref('')
const localResult = ref('')
const samples = shallowRef<Model<'Sample'>[]>([])
const attachment = shallowRef<File | null>(null)
const attachmentSha = ref('')
const chosen = computed(() => batch.value?.missing[0])
const selectedMeta = computed(() => workflow.value?.transfer.files.find(file =>
  file.assetId === chosen.value?.assetId && file.version === chosen.value?.version))
const verifiedSha = computed(() => !!selectedMeta.value && attachmentSha.value === selectedMeta.value.sha256
  && attachment.value?.size === selectedMeta.value.byteSize)
const samplePosition = computed(() => {
  const sample = workflow.value?.sample
  if (sample?.gridPoint) return [sample.gridPoint.row, sample.gridPoint.col].join(', ')
  return String(sample?.node ?? sample?.objectId ?? '')
})
let requests = new AbortController()
watch([workflow, () => auth.sessionContext], () => {
  requests.abort()
  requests = new AbortController()
  ledger.value = null
  batch.value = null
  samples.value = []
  included.value = true
  batchId.value = workflow.value?.transfer.batchId ?? ''
  localResult.value = workflow.value?.localResultId ?? workflow.value?.transfer.resultManifest.resultId ?? ''
  attachment.value = null
  attachmentSha.value = ''
  fault.value = null
}, { immediate:true, flush:'sync' })
watch(batchId, () => { batch.value = null })
watch(chosen, () => { attachment.value = null; attachmentSha.value = '' })
onBeforeUnmount(() => requests.abort())

function preparePackage() {
  return run('prepare', async () => {
    const spec = workflow.value, signal = requests.signal
    if (!spec || !canSync.value) return
    const result = await api.json<Model<'Package'>>('/offline/packages', {
      method:'POST', body:spec.prepare, signal, idempotencyKey:keyFor('offline-package', spec.prepare.originNode),
    })
    if (!signal.aborted) ledger.value = result
  })
}

function download() {
  if (!ledger.value) return
  const url = URL.createObjectURL(new Blob([JSON.stringify(ledger.value, null, 2)], { type:'application/json' }))
  const link = document.createElement('a')
  link.download = ledger.value.packageId + '.json'
  link.href = url
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

function readLocal() {
  return run('local', async () => {
    const spec = workflow.value, signal = requests.signal, resultId = localResult.value.trim()
    if (!spec || !resultId) return
    const manifest = spec.transfer.resultManifest
    const rows = await Promise.all(manifest.files.map(frame => api.json<Model<'Sample'>>('/results/{resultId}/values', {
      params:{resultId}, signal, query:{simulationTime:frame.simulationTime, objectId:spec.sample.objectId ?? spec.transfer.objectId,
        gridVersion:manifest.gridVersion, node:spec.sample.node, ...spec.sample.gridPoint},
    })))
    if (!signal.aborted && resultId === localResult.value.trim()) samples.value = rows
  })
}

function declareSelection() {
  return run('declare', async () => {
    const spec = workflow.value, signal = requests.signal, id = batchId.value.trim()
    if (!spec || !canSync.value || !id || !included.value) return
    const next = await api.json<Model<'SyncState'>>('/offline/imports', {
      method:'POST', signal, body:{...spec.transfer, batchId:id}, idempotencyKey:keyFor('offline-sync', id),
    })
    if (!signal.aborted && id === batchId.value.trim()) batch.value = next
  })
}

function checkStatus() {
  return run('status', async () => {
    const id = batchId.value.trim(), signal = requests.signal
    if (!id) return
    const result = await api.json<Model<'SyncState'>>('/offline/imports/{batchId}', {params:{batchId:id},signal})
    if (!signal.aborted && id === batchId.value.trim()) batch.value = result
  })
}

async function selectFile(file: File | null) {
  attachment.value = file
  attachmentSha.value = ''
  if (!file || file.size > 8 * 1024 * 1024) return
  const digest = await crypto.subtle.digest('SHA-256', await file.arrayBuffer())
  if (attachment.value === file) attachmentSha.value = Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2,'0')).join('')
}

function handleFile(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0] ?? null
  return run('choose', () => selectFile(file))
}

function useRegisteredFile() {
  return run('choose', async () => {
    const file = selectedMeta.value, signal = requests.signal
    if (!file || file.byteSize > 8 * 1024 * 1024) return
    const response = await api.readFile(file, signal)
    const blob = await response.blob()
    if (!signal.aborted && file === selectedMeta.value) {
      await selectFile(new File([blob], file.assetId, {type:file.mediaType}))
    }
  })
}

function uploadSelected() {
  return run('upload', async () => {
    const reference = chosen.value, file = attachment.value, active = batch.value, signal = requests.signal
    if (!canSync.value || !reference || !file || !active) return
    const result = await api.putFile<Model<'SyncState'>>(
      {batchId:active.batchId, assetId:reference.assetId, version:reference.version}, file, signal)
    if (!signal.aborted && active.batchId === batchId.value.trim()) batch.value = result
  })
}

function stateLabel(status: Model<'SyncState'>['state']) {
  switch (status) {
    case 'waitingFiles': return t('等待补件', 'Waiting for files')
    case 'accepted': return t('摘要校验通过，已归档', 'Checksums verified and archived')
    case 'alreadyReceived': return t('已接收该批次', 'Batch already received')
  }
}
</script>

<template>
  <section class="view">
    <RoleActionGuard
      :required-roles="['operator']"
      action-label-zh="生成离线包与回传同步批次"
      action-label-en="preparing offline packages and syncing batches"
    />
    <template v-if="workflow">
    <header class="heading"><div><p class="muted">{{ t('车载站点 / 装置 2-2', 'Vehicle site / Apparatus 2-2') }}</p></div>
      <span class="badge">{{ t('视图', 'View') }} · {{ project.site === 'vehicle' ? t('车载端', 'Vehicle') : t('中心端', 'Fixed site') }}</span></header>
    <div class="notice">{{ t('断网自治须在独立车载软件实例验证。站点视图不模拟链路状态或实体设备验收。',
      'Verify offline operation in a separate vehicle software instance. This view does not simulate connection status or hardware acceptance.') }}</div>
    <p v-if="fault" class="fault" role="alert" data-testid="p22-error">{{ describe(fault) }}</p>
    <div class="grid three">
      <section class="panel"><div class="panel-title"><h2>{{ t('离线作业包', 'Offline work package') }}</h2><span class="badge mono">{{ workflow.prepare.originNode }}</span></div>
        <p class="hint">{{ t('限定对象与服务版本', 'Scoped objects and service version') }} · <code>{{ workflow.prepare.scope.join(' / ') }} · {{ workflow.prepare.allowedServices.join(' / ') }}</code></p>
        <div class="actions"><ElButton type="primary" class="control primary" :disabled="!!busy || !canSync" data-testid="p22-prepare" @click="preparePackage">{{ t('签发离线清单', 'Issue offline package') }}</ElButton>
          <ElButton v-if="ledger" class="control" @click="download">{{ t('导出清单', 'Export manifest') }}</ElButton></div>
        <div v-if="ledger" class="list records" data-testid="p22-package"><strong>{{ ledger.packageId }}</strong><span class="muted">{{ t('有效至', 'Valid until') }} · {{ ledger.validUntil }}</span>
          <div v-for="asset in ledger.assets" :key="`${asset.assetId}:${asset.version}`" class="list-entry"><code>{{ asset.assetId }} v{{ asset.version }}</code>
            <span class="digest mono" :title="asset.sha256">SHA-256 {{ asset.sha256 }}</span></div></div></section>

      <section class="panel"><div class="panel-title"><h2>{{ t('本地成果核查', 'Local result check') }}</h2><span class="badge">{{ samplePosition }}</span></div>
        <label class="field">{{ t('本机已接收的成果编号', 'Result ID available on this instance') }}<ElInput v-model="localResult" data-testid="p22-local-result" /></label>
        <div class="actions"><ElButton class="control" :disabled="!!busy || !localResult.trim()" data-testid="p22-vehicle-read" @click="readLocal">{{ t('查询本机成果', 'Read local result') }}</ElButton></div>
        <ViewportTable v-if="samples.length" :data="samples" class="records" size="small" data-testid="p22-local-values">
          <ElTableColumn :label="t('样点时间', 'Sample time')" min-width="160">
            <template #default="{ row }"><code>{{ row.simulationTime }}</code></template>
          </ElTableColumn>
          <ElTableColumn :label="t('样点值', 'Sample value')">
            <template #default="{ row }"><code>{{ row.displayValue === null ? '—' : `${row.displayValue.toFixed(2)} ${row.displayUnit}` }}</code></template>
          </ElTableColumn>
        </ViewportTable>
        <p class="hint">{{ t('沿用本机平台的成果与已核对的文件版本。', 'Reads the local platform result and its verified file version.') }}</p></section>

      <section class="panel"><div class="panel-title"><h2>{{ t('重联选传', 'Reconnect and sync') }}</h2></div>
        <label class="field">{{ t('批次编号', 'Batch ID') }}<ElInput v-model="batchId" data-testid="p22-batch-id" /></label>
        <ElCheckbox v-model="included" class="check"><span v-for="file in workflow.transfer.files" :key="file.assetId + file.version" class="file-entry"><code>{{ file.assetId }} v{{ file.version }}</code> · {{ file.byteSize }} B</span></ElCheckbox>
        <div class="actions"><ElButton type="primary" class="control primary" :disabled="!!busy || !canSync || !included || !batchId.trim()" data-testid="p22-declare" @click="declareSelection">{{ t('提交选传清单', 'Declare selected files') }}</ElButton>
          <ElButton class="control" :disabled="!!busy || !batchId.trim()" data-testid="p22-status" @click="checkStatus">{{ t('核对批次', 'Check batch') }}</ElButton></div>
        <div v-if="batch" class="list-entry records" role="status" data-testid="p22-batch" :data-state="batch.state">
          <strong>{{ batch.batchId }} · {{ stateLabel(batch.state) }}</strong><span class="muted">{{ t('已核对文件', 'Verified files') }} {{ batch.verifiedFiles }}</span>
          <span v-if="chosen" class="mono">{{ t('待补', 'Missing') }} {{ chosen.assetId }} v{{ chosen.version }}</span></div>
        <div v-if="chosen" class="records upload"><label class="field">{{ t('选择上传文件', 'Select file to upload') }}<input type="file" :disabled="!!busy" data-testid="p22-file" @change="handleFile" /></label>
          <p v-if="attachment" class="hint" :data-sha-matches="verifiedSha">{{ attachment.name }} · {{ attachment.size }} B{{ attachmentSha ? verifiedSha ? t(' · 与清单摘要一致', ' · matches manifest checksum') : t(' · 与清单摘要不一致', ' · checksum differs from manifest') : '' }}</p>
          <div class="actions"><ElButton class="control" :disabled="!!busy" data-testid="p22-use-sample" @click="useRegisteredFile">{{ t('选取已登记文件', 'Select registered file') }}</ElButton>
            <ElButton type="primary" class="control primary" :disabled="!!busy || !canSync || !attachment || attachment.size > 8 * 1024 * 1024" data-testid="p22-upload" @click="uploadSelected">{{ t('上传待补文件', 'Upload missing file') }}</ElButton></div></div>
      </section>
    </div>
    </template>
    <ElEmpty v-else :description="t('当前工程项目暂无此功能所需的资料。', 'This project has no inputs for this view.')" />
  </section>
</template>

<style scoped>.records,.check { margin-top:10px; }.check { display:flex; align-items:center; gap:5px; }.file-entry {display:inline-block;margin-inline-end:8px}.digest { font-size:11px; display:block; overflow-wrap:anywhere; }.upload { border-top:1px solid var(--line); padding-top:9px; }</style>
