<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  ElAlert, ElButton, ElDrawer, ElForm, ElFormItem, ElInput, ElInputNumber,
  ElMessage, ElOption, ElProgress, ElSelect, ElTable, ElTableColumn, ElTag,
} from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import type { FileMeta } from '../projects/projectCatalog'

type AssetQuota = components['schemas']['AssetQuota']
type UploadSessionState = components['schemas']['UploadSessionState']
type UploadKind = UploadSessionState['kind']
type ProcessResp = components['schemas']['ProcessSpatialAssetResponse']

const props = defineProps<{ modelValue: boolean; allowed: boolean; defaultKind?: UploadKind }>()
const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  registered: [asset: FileMeta]
}>()

const { api, t } = useWorkbench()
const open = computed({
  get: () => props.modelValue,
  set: value => emit('update:modelValue', value),
})

const quota = ref<AssetQuota>()
const assetId = ref('')
const version = ref('1')
const kind = ref<UploadKind>(props.defaultKind ?? 'tileset_3d')
const scope = ref<'shared' | 'project' | 'private'>('shared')
const entryPath = ref('')
const chunkSize = 1024 * 1024 // 1 MiB

interface LocalEntry {
  logicalPath: string
  file: File
}
const pickedFiles = ref<LocalEntry[]>([])
const session = ref<UploadSessionState>()
const uploading = ref(false)
const paused = ref(false)
const committing = ref(false)
const errorMsg = ref('')
const missingDeps = ref<string[]>([])
const committedAsset = ref<FileMeta>()

// Spatial raster derivation (DEM / Ortho GeoTIFF)
const deriveId = ref('')
const deriveVersion = ref('1')
const verticalDatum = ref<'EGM2008' | 'WGS84' | 'HKPD'>('EGM2008')
const customGeoidOffset = ref<number | undefined>(undefined)
const deriveCredit = ref('')
const processing = ref(false)
const derivedResult = ref<ProcessResp>()

const quotaPercent = computed(() => {
  if (!quota.value || !quota.value.quotaBytes) return 0
  return Math.min(100, Math.round((quota.value.usedBytes / quota.value.quotaBytes) * 1000) / 10)
})
const totalPickedBytes = computed(() => pickedFiles.value.reduce((sum, f) => sum + f.file.size, 0))
const uploadPercent = computed(() => {
  if (!session.value || session.value.totalBytes === 0) return session.value?.state === 'committed' ? 100 : 0
  const rec = session.value.files.reduce((sum, f) => sum + f.receivedBytes, 0)
  return Math.min(100, Math.round((rec / session.value.totalBytes) * 100))
})
const isRasterKind = computed(() => kind.value === 'dem_geotiff' || kind.value === 'ortho_geotiff')

async function loadQuota() {
  try {
    quota.value = await api.json<AssetQuota>('/assets/quota')
  } catch {
    quota.value = undefined
  }
}

watch(open, value => {
  if (value) {
    if (props.defaultKind) kind.value = props.defaultKind
    void loadQuota()
  }
}, { immediate: true })

function stripCommonPrefix(paths: string[]): string[] {
  if (paths.length <= 1) return paths.map(p => p.replace(/^\/+/, ''))
  const split = paths.map(p => p.replace(/\\/g, '/').replace(/^\/+/, '').split('/'))
  if (split.every(parts => parts.length > 1 && parts[0] === split[0][0])) {
    return split.map(parts => parts.slice(1).join('/'))
  }
  return split.map(parts => parts.join('/'))
}

function collectFiles(list: FileList | null, appendMissing = false) {
  if (!list || !list.length) return
  const rawFiles = Array.from(list)
  const rawPaths = rawFiles.map(f => (f as File & { webkitRelativePath?: string }).webkitRelativePath || f.name)
  const normPaths = stripCommonPrefix(rawPaths)
  const entries: LocalEntry[] = rawFiles.map((file, idx) => ({ logicalPath: normPaths[idx], file }))

  if (appendMissing && session.value && session.value.state === 'open') {
    void appendAndResume(entries)
    return
  }

  pickedFiles.value = entries
  session.value = undefined
  committedAsset.value = undefined
  derivedResult.value = undefined
  missingDeps.value = []
  errorMsg.value = ''

  if (!assetId.value && entries.length) {
    const stem = entries[0].file.name.replace(/\.[^.]+$/, '').replace(/[^A-Za-z0-9_-]+/g, '-').toUpperCase().slice(0, 24)
    if (stem) assetId.value = stem
  }
  if (kind.value === 'tileset_3d') {
    const root = entries.find(e => e.logicalPath.toLowerCase().endsWith('tileset.json'))
    entryPath.value = root?.logicalPath ?? ''
  } else if (kind.value === 'gltf_bundle') {
    const gltf = entries.find(e => /\.(gltf|glb)$/i.test(e.logicalPath))
    entryPath.value = gltf?.logicalPath ?? ''
  } else {
    entryPath.value = entries[0]?.logicalPath ?? ''
  }
}

async function sha256Hex(blob: Blob): Promise<string> {
  const buf = await blob.arrayBuffer()
  const hash = await crypto.subtle.digest('SHA-256', buf)
  return Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, '0')).join('')
}

async function startOrResumeUpload() {
  if (!props.allowed || !assetId.value.trim() || !version.value.trim() || !pickedFiles.value.length) return
  errorMsg.value = ''
  missingDeps.value = []
  paused.value = false
  uploading.value = true
  try {
    if (!session.value || session.value.state !== 'open') {
      session.value = await api.json<UploadSessionState>('/assets/upload-sessions', {
        method: 'POST',
        body: {
          assetId: assetId.value.trim(),
          version: version.value.trim(),
          kind: kind.value,
          scope: scope.value,
          entryPath: entryPath.value.trim() || undefined,
          chunkSize,
          files: pickedFiles.value.map(e => ({
            logicalPath: e.logicalPath,
            byteSize: e.file.size,
            mediaType: e.file.type || undefined,
          })),
        },
      })
    } else {
      session.value = await api.json<UploadSessionState>('/assets/upload-sessions/{sessionId}', {
        params: { sessionId: session.value.sessionId },
      })
    }
    await uploadPendingChunks()
  } catch (err) {
    errorMsg.value = err instanceof PlatformError ? err.message : t('上传会话失败', 'Upload session failed')
  } finally {
    uploading.value = false
  }
}

async function uploadPendingChunks() {
  if (!session.value) return
  const byPath = new Map(pickedFiles.value.map(e => [e.logicalPath, e.file]))
  for (const fileState of session.value.files) {
    const file = byPath.get(fileState.logicalPath)
    if (!file) continue
    const doneSet = new Set(fileState.uploadedChunks)
    for (let idx = 0; idx < fileState.totalChunks; idx++) {
      if (paused.value) return
      if (doneSet.has(idx)) continue
      const start = idx * session.value.chunkSize
      const slice = file.slice(start, Math.min(file.size, start + session.value.chunkSize))
      const hash = await sha256Hex(slice)
      const updated = await api.json<UploadSessionState['files'][number]>(
        '/assets/upload-sessions/{sessionId}/files/{fileKey}/chunks/{chunkIndex}',
        {
          method: 'PUT',
          params: { sessionId: session.value.sessionId, fileKey: fileState.fileKey, chunkIndex: idx },
          headers: { 'X-IS3-Chunk-Sha256': hash },
          binary: slice,
        },
      )
      const i = session.value.files.findIndex(f => f.fileKey === updated.fileKey)
      if (i >= 0) session.value.files[i] = updated
    }
  }
}

async function appendAndResume(extra: LocalEntry[]) {
  if (!session.value) return
  errorMsg.value = ''
  uploading.value = true
  paused.value = false
  try {
    const existing = new Set(pickedFiles.value.map(e => e.logicalPath))
    const newEntries = extra.filter(e => !existing.has(e.logicalPath))
    if (!newEntries.length) return
    pickedFiles.value = [...pickedFiles.value, ...newEntries]
    session.value = await api.json<UploadSessionState>('/assets/upload-sessions/{sessionId}/files', {
      method: 'POST',
      params: { sessionId: session.value.sessionId },
      body: {
        files: newEntries.map(e => ({
          logicalPath: e.logicalPath,
          byteSize: e.file.size,
          mediaType: e.file.type || undefined,
        })),
      },
    })
    await uploadPendingChunks()
    missingDeps.value = []
    ElMessage.success(t('缺失文件已补传，请点击提交文件集合。', 'Missing files uploaded. Click Commit bundle.'))
  } catch (err) {
    errorMsg.value = err instanceof PlatformError ? err.message : t('补传失败', 'Append upload failed')
  } finally {
    uploading.value = false
  }
}

async function commitSession() {
  if (!session.value) return
  committing.value = true
  errorMsg.value = ''
  missingDeps.value = []
  try {
    const res = await api.json<UploadSessionState>('/assets/upload-sessions/{sessionId}/commit', {
      method: 'POST',
      params: { sessionId: session.value.sessionId },
    })
    session.value = res
    if (res.asset) {
      committedAsset.value = res.asset
      emit('registered', res.asset)
      deriveId.value = res.asset.assetId + (kind.value === 'dem_geotiff' ? '-TERRAIN' : '-ORTHO')
      deriveVersion.value = '1'
      ElMessage.success(t(`文件集合 ${res.asset.assetId} v${res.asset.version} 已提交登记`, `Bundle ${res.asset.assetId} v${res.asset.version} committed`))
      void loadQuota()
    }
  } catch (err) {
    if (err instanceof PlatformError) {
      errorMsg.value = err.message
      if (err.code === 'MISSING_DEPENDENCY' && err.fields?.length) {
        missingDeps.value = err.fields
      }
    } else {
      errorMsg.value = t('提交失败', 'Commit failed')
    }
  } finally {
    committing.value = false
  }
}

async function abortSession() {
  if (!session.value) return
  paused.value = true
  try {
    session.value = await api.json<UploadSessionState>('/assets/upload-sessions/{sessionId}', {
      method: 'DELETE',
      params: { sessionId: session.value.sessionId },
    })
    ElMessage.info(t('已取消上传并清理临时分片。', 'Upload aborted and temporary chunks cleaned.'))
  } catch (err) {
    errorMsg.value = err instanceof PlatformError ? err.message : t('取消失败', 'Abort failed')
  }
}

async function runSpatialProcess() {
  if (!committedAsset.value || !deriveId.value.trim() || !deriveVersion.value.trim()) return
  processing.value = true
  errorMsg.value = ''
  try {
    const res = await api.json<ProcessResp>('/assets/{assetId}/versions/{version}/process-spatial', {
      method: 'POST',
      params: { assetId: committedAsset.value.assetId, version: committedAsset.value.version },
      body: {
        kind: kind.value === 'dem_geotiff' ? 'dem' : 'ortho',
        outputAssetId: deriveId.value.trim(),
        outputVersion: deriveVersion.value.trim(),
        verticalDatum: kind.value === 'dem_geotiff' ? verticalDatum.value : undefined,
        geoidOffsetM: kind.value === 'dem_geotiff' && customGeoidOffset.value !== undefined ? customGeoidOffset.value : undefined,
        credit: deriveCredit.value.trim() || undefined,
      },
    })
    derivedResult.value = res
    emit('registered', res.derivedAsset)
    ElMessage.success(t(`派生空间资产 ${res.derivedAsset.assetId} v${res.derivedAsset.version} 已就绪`, `Derived spatial asset ready`))
    void loadQuota()
  } catch (err) {
    errorMsg.value = err instanceof PlatformError ? err.message : t('空间处理失败', 'Spatial processing failed')
  } finally {
    processing.value = false
  }
}

function fmtBytes(bytes: number) {
  if (bytes >= 1024 ** 3) return (bytes / 1024 ** 3).toFixed(2) + ' GiB'
  if (bytes >= 1024 ** 2) return (bytes / 1024 ** 2).toFixed(2) + ' MiB'
  if (bytes >= 1024) return (bytes / 1024).toFixed(1) + ' KiB'
  return bytes + ' B'
}
</script>

<template>
  <ElDrawer v-model="open" :title="t('空间原件与大目录分片续传', 'Spatial Assets & Resumable Directory Upload')" size="min(680px, 96vw)">
    <div v-if="quota" class="quota-bar" data-testid="p06-quota-bar">
      <div class="quota-head">
        <span>{{ t('工程存储配额', 'Project quota') }} · <strong>{{ fmtBytes(quota.usedBytes) }} / {{ fmtBytes(quota.quotaBytes) }}</strong></span>
        <ElTag size="small" type="info">{{ t('1 MiB 分片 · 未提交 24h 自动清理', '1 MiB chunks · 24h GC') }}</ElTag>
      </div>
      <ElProgress :percentage="quotaPercent" :stroke-width="6" />
    </div>

    <ElForm label-position="top" size="small">
      <div class="grid-2">
        <ElFormItem :label="t('空间资产用途', 'Spatial asset kind')" required>
          <ElSelect v-model="kind" :disabled="uploading || !!session" style="width: 100%;" data-testid="p06-spatial-kind">
            <ElOption value="tileset_3d" :label="t('现成 3D Tiles 目录（tileset.json + b3dm/glb）', '3D Tiles directory (tileset.json + b3dm/glb)')" />
            <ElOption value="gltf_bundle" :label="t('普通三维模型（GLB / glTF + .bin + 纹理）', 'Standard 3D model (GLB / glTF + .bin + textures)')" />
            <ElOption value="dem_geotiff" :label="t('自有测绘 DEM GeoTIFF（地形）', 'Owned DEM GeoTIFF (Terrain)')" />
            <ElOption value="ortho_geotiff" :label="t('自有测绘正射 GeoTIFF（影像）', 'Owned Orthophoto GeoTIFF (Imagery)')" />
            <ElOption value="generic" :label="t('其他文件集合', 'Generic file bundle')" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('共享范围', 'Scope')">
          <ElSelect v-model="scope" :disabled="uploading || !!session" style="width: 100%;">
            <ElOption value="shared" label="shared" />
            <ElOption value="project" label="project" />
            <ElOption value="private" label="private" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('资产编号 (assetId)', 'Asset ID')" required>
          <ElInput v-model.trim="assetId" :disabled="uploading || !!session" data-testid="p06-spatial-asset-id" />
        </ElFormItem>
        <ElFormItem :label="t('版本号 (version)', 'Version')" required>
          <ElInput v-model.trim="version" :disabled="uploading || !!session" data-testid="p06-spatial-version" />
        </ElFormItem>
      </div>

      <ElFormItem :label="t('选择文件或原始目录（自动保留相对路径与 ASCII 瓦片映射）', 'Choose files or directory')">
        <div class="picker-row">
          <label class="picker-btn">
            <span>{{ t('选择文件（可多选）', 'Choose files') }}</span>
            <input type="file" multiple data-testid="p06-spatial-files-input" @change="e => collectFiles((e.target as HTMLInputElement).files)" />
          </label>
          <label class="picker-btn">
            <span>{{ t('选择整个目录', 'Choose folder') }}</span>
            <input type="file" webkitdirectory directory multiple data-testid="p06-spatial-dir-input" @change="e => collectFiles((e.target as HTMLInputElement).files)" />
          </label>
          <span v-if="pickedFiles.length" class="suite-muted">
            {{ pickedFiles.length }} {{ t('个文件', 'files') }} · {{ fmtBytes(totalPickedBytes) }}
          </span>
        </div>
      </ElFormItem>

      <ElFormItem v-if="pickedFiles.length > 1" :label="t('入口相对路径 (entryPath)', 'Entry relative path')">
        <ElSelect v-model="entryPath" filterable style="width: 100%;" :disabled="uploading || !!session">
          <ElOption v-for="item in pickedFiles" :key="item.logicalPath" :value="item.logicalPath" :label="item.logicalPath" />
        </ElSelect>
      </ElFormItem>
    </ElForm>

    <ElTable v-if="session?.files.length || pickedFiles.length" :data="session ? session.files : pickedFiles.map(e => ({ logicalPath: e.logicalPath, fileKey: '—', byteSize: e.file.size, receivedBytes: 0, state: 'pending' }))" size="small" max-height="200" style="margin-bottom: 10px;">
      <ElTableColumn prop="logicalPath" :label="t('相对路径', 'Logical path')" min-width="180" show-overflow-tooltip />
      <ElTableColumn prop="fileKey" :label="t('ASCII 文件键', 'ASCII key')" min-width="130" show-overflow-tooltip>
        <template #default="{ row }"><code>{{ row.fileKey }}</code></template>
      </ElTableColumn>
      <ElTableColumn :label="t('大小', 'Size')" width="88">
        <template #default="{ row }">{{ fmtBytes(row.byteSize) }}</template>
      </ElTableColumn>
      <ElTableColumn :label="t('状态', 'Status')" width="96">
        <template #default="{ row }">
          <ElTag size="small" :type="row.state === 'committed' || row.state === 'uploaded' ? 'success' : row.state === 'uploading' ? 'warning' : 'info'">
            {{ row.state }}
          </ElTag>
        </template>
      </ElTableColumn>
    </ElTable>

    <ElProgress v-if="session" :percentage="uploadPercent" style="margin-bottom: 10px;" />

    <ElAlert v-if="errorMsg" type="error" :title="errorMsg" :closable="false" show-icon style="margin-bottom: 10px;" data-testid="p06-spatial-error">
      <div v-if="missingDeps.length" style="margin-top: 6px;">
        <p style="margin: 0 0 4px;">{{ t('缺少以下相对依赖（已传分片保留，可直接补选后重试提交）：', 'Missing relative dependencies (completed chunks preserved):') }}</p>
        <code v-for="dep in missingDeps" :key="dep" style="display: block;">{{ dep }}</code>
        <label class="picker-btn" style="margin-top: 6px; display: inline-flex;">
          <span>{{ t('补选缺失文件并续传', 'Upload missing files') }}</span>
          <input type="file" multiple data-testid="p06-spatial-append-input" @change="e => collectFiles((e.target as HTMLInputElement).files, true)" />
        </label>
      </div>
    </ElAlert>

    <div class="action-row">
      <ElButton type="primary" :loading="uploading" :disabled="!allowed || !pickedFiles.length || !assetId || !version || session?.state === 'committed'"
        data-testid="p06-spatial-start" @click="startOrResumeUpload">
        {{ session && session.state === 'open' ? t('断点续传分片', 'Resume chunks') : t('开始分片上传', 'Start chunked upload') }}
      </ElButton>
      <ElButton v-if="uploading" @click="paused = true">{{ t('暂停', 'Pause') }}</ElButton>
      <ElButton type="success" :loading="committing" :disabled="!session || session.state !== 'open' || uploading"
        data-testid="p06-spatial-commit" @click="commitSession">
        {{ t('提交文件集合', 'Commit bundle') }}
      </ElButton>
      <ElButton v-if="session && session.state === 'open'" type="danger" plain @click="abortSession">
        {{ t('取消并清理', 'Abort') }}
      </ElButton>
    </div>

    <section v-if="committedAsset && isRasterKind" class="derive-box" data-testid="p06-spatial-derive-panel">
      <h3>{{ t('空间处理与高程基准换算', 'Spatial processing & vertical datum conversion') }}</h3>
      <ElForm label-position="top" size="small">
        <div class="grid-2">
          <ElFormItem :label="t('派生资产编号', 'Derived asset ID')" required>
            <ElInput v-model.trim="deriveId" data-testid="p06-derive-id" />
          </ElFormItem>
          <ElFormItem :label="t('派生版本', 'Derived version')" required>
            <ElInput v-model.trim="deriveVersion" data-testid="p06-derive-version" />
          </ElFormItem>
          <ElFormItem v-if="kind === 'dem_geotiff'" :label="t('源高程基准', 'Source vertical datum')">
            <ElSelect v-model="verticalDatum" style="width: 100%;" data-testid="p06-derive-datum">
              <ElOption value="EGM2008" label="EGM2008（自动估算 geoidOffsetM）" />
              <ElOption value="WGS84" label="WGS84 椭球高（偏移 0 m）" />
              <ElOption value="HKPD" label="HKPD（-3.214 m）" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem v-if="kind === 'dem_geotiff'" :label="t('实测 geoidOffsetM（可选覆盖，单位 m）', 'Explicit geoidOffsetM (m, optional)')">
            <ElInputNumber v-model="customGeoidOffset" :precision="3" :step="0.1" :min="-120" :max="120" style="width: 100%;" />
          </ElFormItem>
        </div>
        <ElFormItem :label="t('资料署名', 'Credit / attribution')">
          <ElInput v-model.trim="deriveCredit" :placeholder="t('例如：自有测绘航飞成果', 'e.g. Owned survey dataset')" />
        </ElFormItem>
        <ElButton type="primary" :loading="processing" data-testid="p06-derive-submit" @click="runSpatialProcess">
          {{ t('执行空间重投影并生成可渲染资产', 'Reproject & generate renderable asset') }}
        </ElButton>
      </ElForm>

      <ElAlert v-if="derivedResult" type="success" :closable="false" show-icon style="margin-top: 10px;" data-testid="p06-derive-success"
        :title="t(`已生成 ${derivedResult.derivedAsset.assetId} v${derivedResult.derivedAsset.version}`, `Generated ${derivedResult.derivedAsset.assetId} v${derivedResult.derivedAsset.version}`)">
        <p style="margin: 2px 0;">WGS84 范围：<code>{{ derivedResult.bounds.join(', ') }}</code></p>
        <p v-if="derivedResult.geoidOffsetM != null" style="margin: 2px 0;">
          {{ t('高程基准换算', 'Datum conversion') }}：<code>{{ derivedResult.verticalDatum }} → WGS84</code> ·
          <code>geoidOffsetM = {{ derivedResult.geoidOffsetM }} m</code> ({{ derivedResult.geoidSource }})
        </p>
      </ElAlert>
    </section>
  </ElDrawer>
</template>

<style scoped>
.quota-bar { margin-bottom: 12px; padding: 8px 10px; border: 1px solid var(--line); border-radius: 6px; background: var(--panel-raised); }
.quota-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 6px; margin-bottom: 6px; font-size: 12px; }
.grid-2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: 0 12px; }
.picker-row { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.picker-btn { display: inline-flex; align-items: center; padding: 5px 10px; border: 1px solid var(--line); border-radius: 5px; cursor: pointer; font-size: 12px; background: var(--panel-raised); }
.picker-btn input { display: none; }
.action-row { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 12px; }
.derive-box { margin-top: 14px; padding-top: 12px; border-top: 1px solid var(--line); }
.derive-box h3 { margin: 0 0 8px; font-size: 14px; }
</style>
