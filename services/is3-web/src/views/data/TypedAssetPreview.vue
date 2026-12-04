<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { Download } from 'lucide-vue-next'
import { PlatformError } from '../../api/platformClient'
import { useWorkbench } from '../../workbench/context'
import { assetLabel } from '../projects/projectCatalog'
import { loadAssetPreview, type PreviewFile, type PreviewInfo, type PreviewResult } from './assetPreview'
import type { ModelLayerSpec } from '../scenes/sceneProfiles'

const props = defineProps<{ file: PreviewFile }>()
const { api, auth, project, locale, t } = useWorkbench()
const OfficialFbxViewport = defineAsyncComponent(() => import('../scenes/OfficialFbxViewport.vue'))
const info = shallowRef<PreviewInfo>()
const result = shallowRef<PreviewResult>()
const status = ref<'loading'|'ready'|'unavailable'|'invalid'|'denied'>('loading')
const url = ref(''), retry = ref(0), downloading = ref(false), downloadFailed = ref(false)
let downloadRequest: AbortController | undefined
const name = computed(() => assetLabel(props.file))
const layers = computed<ModelLayerSpec[]>(() => [{
  id:props.file.assetId, assetId:props.file.assetId, version:props.file.version, role:'reference', labelZh:name.value,labelEn:name.value,
}])
watch([() => props.file, () => auth.sessionContext, () => project.currentProjectId, retry], async (_,__,cleanup) => {
  const controller = new AbortController()
  let objectUrl = ''
  cleanup(() => {
    controller.abort()
    downloadRequest?.abort()
    if (objectUrl) URL.revokeObjectURL(objectUrl)
  })
  url.value = ''; info.value = undefined; result.value = undefined
  status.value = 'loading'; downloading.value = false; downloadFailed.value = false
  try {
    const preview = await loadAssetPreview(api,props.file,controller.signal, meta => { if (!controller.signal.aborted) info.value = meta })
    if (controller.signal.aborted) return
    if ('blob' in preview) { objectUrl = URL.createObjectURL(preview.blob); url.value = objectUrl }
    result.value = preview
    status.value = 'ready'
  } catch (error) {
    if (controller.signal.aborted) return
    if (error instanceof Error && ['PREVIEW_LIMIT','WORKBOOK_LIMIT','UNSUPPORTED'].includes(error.message)) {
      result.value = { kind: error.message === 'UNSUPPORTED' ? 'unknown' : 'limit' }; status.value = 'ready'
    } else if (error instanceof PlatformError && [401,403].includes(error.status)) status.value = 'denied'
    else status.value = info.value && !(error instanceof PlatformError) && !(error instanceof TypeError && error.message.includes('fetch')) ? 'invalid' : 'unavailable'
  }
}, { immediate:true })

async function download() {
  if (downloading.value) return
  downloadRequest?.abort()
  const controller = new AbortController()
  downloadRequest = controller
  downloading.value = true; downloadFailed.value = false
  try {
    const response = await api.readFile(props.file, controller.signal)
    const blob = await response.blob()
    if (controller.signal.aborted) return
    const link = document.createElement('a')
    link.href = URL.createObjectURL(blob); link.download = name.value
    document.body.append(link); link.click(); link.remove()
    const address = link.href
    window.setTimeout(() => URL.revokeObjectURL(address), 1500)
    if (info.value && !info.value.sha && crypto.subtle) {
      const hash = await crypto.subtle.digest('SHA-256', await blob.arrayBuffer())
      if (!controller.signal.aborted && info.value) info.value = { ...info.value,
        sha: Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, '0')).join('') }
    }
  } catch { if (!controller.signal.aborted) downloadFailed.value = true }
  finally { if (!controller.signal.aborted) downloading.value = false }
}
onBeforeUnmount(() => downloadRequest?.abort())

const table = computed(() => {
  const value = result.value
  if (value?.kind === 'table') return value
  if (value?.kind === 'zip') return { columns:[t('文件路径','File path'),t('解压后字节数','Uncompressed bytes')],rows:value.rows }
  if (value?.kind === 'ifc') return { columns:[t('实体类型','Entity type'),t('数量','Count')],rows:value.rows }
})
const partial = computed(() => {
  const value = result.value
  return !!value && ('partial' in value ? value.partial : value.kind === 'zip' && value.rows.length < value.count)
})
</script>

<template>
  <div class="typed-preview" data-testid="p06-preview" :data-kind="result?.kind" :data-status="status">
    <header class="preview-header">
      <div><strong>{{ name }}</strong><small>{{ file.assetId }} · v{{ file.version }}<template v-if="info"> · {{ info.size.toLocaleString(locale) }} B</template></small></div>
      <ElButton v-if="info && status !== 'denied'" size="small" :icon="Download" :loading="downloading" @click="download">{{ t('下载原件','Download original') }}</ElButton>
    </header>
    <p v-if="downloadFailed" class="case-error" role="alert">{{ t('下载失败，请重试。','Download failed. Try again.') }}</p>
    <p v-if="status==='loading'" role="status">{{ t('正在读取预览…','Loading preview…') }}</p>
    <p v-else-if="status==='denied'" role="alert">{{ t('当前岗位无权读取此文件。','This role cannot read this file.') }}</p>
    <div v-else-if="status==='unavailable'" class="case-row" role="alert">{{ t('文件暂时无法读取。','The file is currently unavailable.') }}
      <ElButton size="small" @click="retry++">{{ t('重试','Retry') }}</ElButton></div>
    <p v-else-if="status==='invalid'" class="case-error" role="alert">{{ t('文件内容无效，无法预览。','The file contents are invalid or unreadable.') }}</p>
    <template v-else-if="result">
      <template v-if="result.kind==='model'">
        <OfficialFbxViewport class="preview-model" :layers="layers" :allowed-ids="[]" :colors="{}" selected="" :view-angle="0"
          :show-beacons="false" viewport-id="p06-model" immersive />
      </template>
      <figure v-else-if="result.kind==='image' || result.kind==='graphic'">
        <img :key="url" :src="url" :alt="name" @error="status='invalid'">
        <figcaption v-if="result.kind==='graphic'">{{ result.width }} × {{ result.height }}<template v-if="result.extent?.length"> · {{ t('值域','Range') }} {{ result.extent.map(x=>x.toLocaleString(locale,{maximumFractionDigits:3})).join(' – ') }}</template></figcaption>
      </figure>
      <object v-else-if="result.kind==='pdf'" class="preview-pdf" :data="url" type="application/pdf" :aria-label="name">
        {{ t('当前浏览器无法显示 PDF，可下载原件。','This browser cannot display PDF. Download the original to open it.') }}
      </object>
      <p v-else-if="result.kind==='unknown'" role="status">{{ t('此格式暂无在线预览。','Online preview is unavailable for this format.') }}</p>
      <p v-else-if="result.kind==='limit'" role="status">{{ t('文件超过在线预览上限，可下载原件。','This file exceeds the online preview limit. Download the original to open it.') }}</p>
      <p v-else-if="result.kind==='empty'" role="status">{{ t('文件为空。','The file is empty.') }}</p>
      <pre v-else-if="result.kind==='json' || result.kind==='text'" class="preview-text" tabindex="0">{{ result.text }}</pre>
      <template v-else-if="table">
        <div v-if="result.kind==='zip'" class="case-caption">{{ t('压缩包目录','Archive contents') }} · {{ result.count }}</div>
        <div v-if="result.kind==='ifc'" class="case-caption">IFC · {{ result.schema }}</div>
        <div v-if="result.kind==='table' && result.sheet" class="case-caption">{{ result.sheet }}</div>
        <div class="preview-table" tabindex="0"><table><thead><tr><th v-for="(h,i) in table.columns" :key="i">{{ h }}</th></tr></thead>
          <tbody><tr v-for="(row,r) in table.rows" :key="r"><td v-for="(cell,c) in row" :key="c">{{ cell }}</td></tr></tbody></table></div>
      </template>
      <p v-if="partial" class="case-caption" role="status">{{ t('仅显示部分内容。下载原件可查看全部。','Showing part of the file. Download the original for the complete contents.') }}</p>
    </template>
    <details v-if="info" class="preview-info"><summary>{{ t('文件信息','File details') }}</summary>
      <dl><template v-if="file.mediaType"><dt>{{ t('媒体类型','Media type') }}</dt><dd>{{ file.mediaType }}</dd></template>
        <dt>{{ t('文件大小','File size') }}</dt><dd>{{ info.size.toLocaleString(locale) }} B</dd>
        <template v-if="info.sha"><dt>SHA-256</dt><dd data-testid="p06-sha"><code>{{ info.sha }}</code></dd></template>
        <template v-if="info.range"><dt>HTTP</dt><dd data-testid="p06-range">206 · {{ info.range }}</dd></template>
      </dl>
    </details>
  </div>
</template>

<style scoped>
.typed-preview { min-height: 0; min-width: 0; flex: 1; display: flex; flex-direction: column; align-items: stretch; gap: 10px; }
.preview-header { display: flex; align-items: flex-start; justify-content: space-between; flex-wrap: wrap; gap: 8px; }
.preview-header div { min-width: 0; flex: 1 1 10em; overflow-wrap: anywhere; }
.preview-header small, figcaption { display: block; color: var(--muted); font-size: var(--type-meta); }
.preview-text,.preview-table,figure,.preview-pdf,.preview-model { flex: 1 1 auto; min-height: 0; min-width: 0; overflow: auto; }
.preview-text { font: var(--type-meta)/1.55 ui-monospace,monospace; tab-size: 2; }
figure { margin: 0; display: flex; flex-direction: column; gap: 6px; }
figure img { object-fit: contain; width: 100%; min-height: 0; flex: 1 1 0; background: var(--bg); }
.preview-table table { width: 100%; border-collapse: collapse; }
.preview-table :is(th,td) { padding: 6px 8px; border-bottom: 1px solid var(--line); text-align: start; overflow-wrap: anywhere; min-width: 4em; }
.preview-table th { position: sticky; top: 0; background: var(--panel-raised); }
.preview-info { flex: none; color: var(--muted); overflow-wrap: anywhere; }
.preview-info summary { cursor: pointer; }.preview-info dl { display: grid; grid-template-columns: auto minmax(0,1fr); gap: 4px 10px; }.preview-info dd { margin: 0; }
.preview-model,.preview-pdf { min-height: 180px; }.preview-model :deep(.fbx-canvas) { min-height: 180px; }
@media(max-width:900px) { .preview-text,.preview-table { max-height: 68dvh; } figure img { flex: none; max-height: 65dvh; }.preview-model,.preview-pdf { height: 56dvh; flex:none; } }
</style>
