<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  ElAlert, ElButton, ElCollapse, ElCollapseItem, ElDrawer, ElForm, ElFormItem,
  ElInput, ElMessage, ElOption, ElProgress, ElSelect, ElSwitch, ElTag,
} from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import type { FileMeta } from '../projects/projectCatalog'
import { generateAssetIdFromFileName, nextAssetVersion } from '../../utils/autoIdentifier'
import { detectFileProfile, MEDIA_TYPE_OPTIONS, type UploadKind } from '../../utils/fileTypeDetector'

type AssetQuota = components['schemas']['AssetQuota']
type UploadSessionState = components['schemas']['UploadSessionState']
type ProcessResp = components['schemas']['ProcessSpatialAssetResponse']

const props = defineProps<{
  modelValue: boolean
  allowed: boolean
  existingFiles: Array<Pick<FileMeta, 'assetId' | 'version'>>
  defaultTitleZh?: string
  defaultTitleEn?: string
  acceptHint?: string
  preferModel?: boolean
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  registered: [asset: FileMeta]
}>()

const { api, locale, t } = useWorkbench()

const open = computed({
  get: () => props.modelValue,
  set: value => emit('update:modelValue', value),
})

interface LocalEntry {
  logicalPath: string
  file: File
}

const quota = ref<AssetQuota>()
const pickedFiles = ref<LocalEntry[]>([])
const assetId = ref('')
const version = ref('1')
const mediaType = ref('application/octet-stream')
const uploadKind = ref<UploadKind>('generic')
const scope = ref<'shared' | 'project' | 'private'>('shared')
const autoConvertSpatial = ref(true)
const verticalDatum = ref<'EGM2008' | 'WGS84' | 'HKPD'>('EGM2008')
const advancedOpen = ref<string[]>([])
const userEditedId = ref(false)
const userEditedVersion = ref(false)

const uploading = ref(false)
const progressPercent = ref(0)
const statusText = ref('')
const errorMsg = ref('')
const uploadedMeta = ref<FileMeta>()
const derivedResult = ref<ProcessResp>()

const detectedProfile = computed(() =>
  detectFileProfile(
    pickedFiles.value.map(e => e.file),
    pickedFiles.value.map(e => e.logicalPath),
  ),
)

const totalBytes = computed(() => pickedFiles.value.reduce((sum, e) => sum + e.file.size, 0))
const quotaPercent = computed(() => {
  if (!quota.value || !quota.value.quotaBytes) return 0
  return Math.min(100, Math.round((quota.value.usedBytes / quota.value.quotaBytes) * 1000) / 10)
})

async function loadQuota() {
  try {
    quota.value = await api.json<AssetQuota>('/assets/quota')
  } catch {
    quota.value = undefined
  }
}

function resetState() {
  pickedFiles.value = []
  assetId.value = ''
  version.value = '1'
  mediaType.value = props.preferModel ? 'model/gltf-binary' : 'application/octet-stream'
  uploadKind.value = 'generic'
  scope.value = 'shared'
  autoConvertSpatial.value = true
  userEditedId.value = false
  userEditedVersion.value = false
  uploading.value = false
  progressPercent.value = 0
  statusText.value = ''
  errorMsg.value = ''
  uploadedMeta.value = undefined
  derivedResult.value = undefined
}

watch(open, val => {
  if (val) {
    resetState()
    void loadQuota()
  }
})

watch(assetId, newId => {
  if (!userEditedVersion.value && newId.trim()) {
    version.value = nextAssetVersion(props.existingFiles, newId)
  }
})

function stripCommonPrefix(paths: string[]): string[] {
  if (paths.length <= 1) return paths.map(p => p.replace(/^\/+/, ''))
  const split = paths.map(p => p.replace(/\\/g, '/').replace(/^\/+/, '').split('/'))
  if (split.every(parts => parts.length > 1 && parts[0] === split[0][0])) {
    return split.map(parts => parts.slice(1).join('/'))
  }
  return split.map(parts => parts.join('/'))
}

function handlePickedList(list: FileList | null) {
  if (!list || !list.length) return
  const rawFiles = Array.from(list)
  const rawPaths = rawFiles.map(f => (f as File & { webkitRelativePath?: string }).webkitRelativePath || f.name)
  const normPaths = stripCommonPrefix(rawPaths)
  pickedFiles.value = rawFiles.map((file, idx) => ({ logicalPath: normPaths[idx], file }))
  errorMsg.value = ''
  uploadedMeta.value = undefined
  derivedResult.value = undefined

  const profile = detectFileProfile(rawFiles, normPaths)
  mediaType.value = profile.mediaType
  uploadKind.value = profile.uploadKind

  const primaryName = rawPaths[0]?.includes('/') ? rawPaths[0].split('/')[0] : rawFiles[0].name
  if (!userEditedId.value) {
    assetId.value = generateAssetIdFromFileName(primaryName, props.preferModel ? 'MODEL' : 'FILE')
  }
  if (!userEditedVersion.value) {
    version.value = nextAssetVersion(props.existingFiles, assetId.value)
  }
}

function onPickSingle(event: Event) {
  handlePickedList((event.target as HTMLInputElement).files)
}

function onPickDirectory(event: Event) {
  handlePickedList((event.target as HTMLInputElement).files)
}

async function sha256Hex(blob: Blob): Promise<string> {
  const buf = await blob.arrayBuffer()
  const hash = await crypto.subtle.digest('SHA-256', buf)
  return Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, '0')).join('')
}

async function submitUpload() {
  if (!props.allowed || uploading.value || !pickedFiles.value.length) return
  const finalId = assetId.value.trim() || generateAssetIdFromFileName(pickedFiles.value[0].file.name, props.preferModel ? 'MODEL' : 'FILE')
  const finalVer = version.value.trim() || nextAssetVersion(props.existingFiles, finalId)
  assetId.value = finalId
  version.value = finalVer

  uploading.value = true
  errorMsg.value = ''
  uploadedMeta.value = undefined
  derivedResult.value = undefined
  progressPercent.value = 10

  try {
    let meta: FileMeta | undefined
    const profile = detectedProfile.value

    if (!profile.shouldUseChunked && pickedFiles.value.length === 1) {
      statusText.value = t('正在上传文件并校验完整性…', 'Uploading file and verifying checksum…')
      const single = pickedFiles.value[0].file
      meta = await api.uploadAsset(
        { assetId: finalId, version: finalVer },
        single,
        {
          mediaType: mediaType.value || 'application/octet-stream',
          scope: scope.value,
          fileName: single.name,
        },
      )
      progressPercent.value = 100
    } else {
      statusText.value = t('正在分片上传大文件/目录…', 'Uploading via resumable chunks…')
      const chunkSize = 1024 * 1024
      let entryPath = pickedFiles.value[0].logicalPath
      if (profile.isTilesetDir) {
        entryPath = pickedFiles.value.find(e => e.logicalPath.toLowerCase().endsWith('tileset.json'))?.logicalPath ?? entryPath
      } else if (uploadKind.value === 'gltf_bundle') {
        entryPath = pickedFiles.value.find(e => /\.(gltf|glb)$/i.test(e.logicalPath))?.logicalPath ?? entryPath
      }

      const session = await api.json<UploadSessionState>('/assets/upload-sessions', {
        method: 'POST',
        body: {
          assetId: finalId,
          version: finalVer,
          kind: uploadKind.value,
          scope: scope.value,
          entryPath,
          chunkSize,
          files: pickedFiles.value.map(e => ({
            logicalPath: e.logicalPath,
            byteSize: e.file.size,
            mediaType: e.file.type || mediaType.value || undefined,
          })),
        },
      })

      const byPath = new Map(pickedFiles.value.map(e => [e.logicalPath, e.file]))
      let uploadedBytes = 0
      const total = Math.max(1, session.totalBytes)

      for (const fileState of session.files) {
        const file = byPath.get(fileState.logicalPath)
        if (!file) continue
        for (let idx = 0; idx < fileState.totalChunks; idx++) {
          const start = idx * session.chunkSize
          const slice = file.slice(start, Math.min(file.size, start + session.chunkSize))
          const hash = await sha256Hex(slice)
          await api.json('/assets/upload-sessions/{sessionId}/files/{fileKey}/chunks/{chunkIndex}', {
            method: 'PUT',
            params: { sessionId: session.sessionId, fileKey: fileState.fileKey, chunkIndex: idx },
            headers: { 'X-IS3-Chunk-Sha256': hash },
            binary: slice,
          })
          uploadedBytes += slice.size
          progressPercent.value = Math.min(92, Math.round((uploadedBytes / total) * 90))
        }
      }

      statusText.value = t('正在完成目录打包与登记…', 'Finalizing registration…')
      const committed = await api.json<UploadSessionState>('/assets/upload-sessions/{sessionId}/commit', {
        method: 'POST',
        params: { sessionId: session.sessionId },
      })
      meta = committed.asset
      progressPercent.value = 100
    }

    if (meta) {
      uploadedMeta.value = meta
      emit('registered', meta)
      void loadQuota()

      if (autoConvertSpatial.value && profile.isGeoTiff) {
        statusText.value = t('正在自动转换为三维场景可用图层…', 'Converting GeoTIFF for 3D scene…')
        const isTerrain = uploadKind.value === 'dem_geotiff'
        const derivedId = `${meta.assetId}-${isTerrain ? 'TERRAIN' : 'ORTHO'}`
        const derivedVer = nextAssetVersion(props.existingFiles, derivedId)
        try {
          derivedResult.value = await api.json<ProcessResp>('/assets/{assetId}/versions/{version}/process-spatial', {
            method: 'POST',
            params: { assetId: meta.assetId, version: meta.version },
            body: {
              kind: isTerrain ? 'dem' : 'ortho',
              outputAssetId: derivedId,
              outputVersion: derivedVer,
              verticalDatum: isTerrain ? verticalDatum.value : undefined,
              maxGridDim: isTerrain ? 512 : undefined,
            },
          })
          if (derivedResult.value?.derivedAsset) {
            emit('registered', derivedResult.value.derivedAsset)
          }
        } catch (convErr) {
          ElMessage.warning(
            convErr instanceof Error
              ? t(`文件已上传成功，但自动图层转换未完成：${convErr.message}`, `Uploaded, but auto spatial conversion skipped: ${convErr.message}`)
              : t('文件已上传成功，自动图层转换未完成', 'Uploaded, auto spatial conversion skipped'),
          )
        }
      }

      ElMessage.success(t(`文件 ${meta.fileName || meta.assetId}（v${meta.version}）已上传成功`, `Uploaded ${meta.fileName || meta.assetId} (v${meta.version})`))
    }
  } catch (err) {
    errorMsg.value = err instanceof PlatformError
      ? `${err.code} · ${err.message}`
      : err instanceof Error ? err.message : t('文件上传失败，请重试。', 'Upload failed.')
  } finally {
    uploading.value = false
    statusText.value = ''
  }
}
</script>

<template>
  <ElDrawer
    v-model="open"
    :title="t(props.defaultTitleZh || '上传项目文件', props.defaultTitleEn || 'Upload Project File')"
    size="min(520px, 95vw)"
  >
    <div class="unified-upload" data-testid="p06-unified-upload-drawer">
      <div v-if="quota" class="quota-bar">
        <div class="quota-row">
          <span>{{ t('项目存储配额', 'Project storage quota') }}</span>
          <span>{{ (quota.usedBytes / 1048576).toFixed(1) }} / {{ (quota.quotaBytes / 1048576).toFixed(0) }} MiB</span>
        </div>
        <ElProgress :percentage="quotaPercent" :stroke-width="6" :show-text="false" />
      </div>

      <ElAlert
        type="info"
        :closable="false"
        :title="t('支持直接上传三维模型（GLB/glTF/FBX/3D Tiles 目录）、地形影像（GeoTIFF/WebP/PNG）、矢量数据（GeoJSON）及业务表格。编号、版本号与文件类型将自动识别，大文件自动分片续传。', 'Upload 3D models (GLB/glTF/FBX/3D Tiles), terrain/imagery (GeoTIFF/WebP/PNG), vectors (GeoJSON), or tables. IDs, versions, and file types are auto-detected.')"
        style="margin-bottom: 14px;"
      />

      <ElForm label-position="top" size="small" @submit.prevent="submitUpload">
        <ElFormItem :label="t('1. 选择本地文件或模型目录', '1. Choose local file or folder')" required>
          <div class="pick-row">
            <label class="pick-btn">
              <input
                type="file"
                :accept="props.acceptHint"
                data-testid="p06-upload-file"
                @change="onPickSingle"
              >
              <span>{{ t('选择单个文件', 'Choose file') }}</span>
            </label>
            <label class="pick-btn secondary">
              <input
                type="file"
                webkitdirectory
                directory
                multiple
                data-testid="p06-upload-dir"
                @change="onPickDirectory"
              >
              <span>{{ t('选择目录（3D Tiles / 含贴图模型）', 'Choose folder (3D Tiles / glTF)') }}</span>
            </label>
          </div>
          <div v-if="pickedFiles.length" class="picked-summary" data-testid="p06-picked-summary">
            <ElTag size="small" type="success">{{ t(detectedProfile.labelZh, detectedProfile.labelEn) }}</ElTag>
            <span>
              {{ pickedFiles.length === 1 ? pickedFiles[0].file.name : t(`共 ${pickedFiles.length} 个文件`, `${pickedFiles.length} files`) }}
              · {{ totalBytes.toLocaleString(locale) }} B
            </span>
            <ElTag v-if="detectedProfile.shouldUseChunked" size="small" type="info" effect="plain">
              {{ t('自动分片续传', 'Chunked upload') }}
            </ElTag>
          </div>
        </ElFormItem>

        <ElFormItem :label="t('2. 文件类型（自动识别，可下拉调整）', '2. File type (auto-detected)')">
          <ElSelect
            v-model="mediaType"
            filterable
            allow-create
            style="width: 100%;"
            data-testid="p06-upload-type"
          >
            <ElOption
              v-for="opt in MEDIA_TYPE_OPTIONS"
              :key="opt.value"
              :value="opt.value"
              :label="`${t(opt.labelZh, opt.labelEn)} (${opt.value})`"
            />
          </ElSelect>
        </ElFormItem>

        <ElFormItem v-if="detectedProfile.isGeoTiff" :label="t('空间图层自动转换', 'Automatic 3D Layer Conversion')">
          <div class="auto-conv-row">
            <ElSwitch v-model="autoConvertSpatial" />
            <span>{{ t('上传后自动转为三维场景可用图层', 'Auto-convert to 3D scene layer after upload') }}</span>
          </div>
          <ElSelect
            v-if="autoConvertSpatial && uploadKind === 'dem_geotiff'"
            v-model="verticalDatum"
            style="width: 100%; margin-top: 8px;"
          >
            <ElOption value="EGM2008" :label="t('高程基准：EGM2008 似大地水准面', 'Vertical Datum: EGM2008')" />
            <ElOption value="WGS84" :label="t('高程基准：WGS84 椭球高', 'Vertical Datum: WGS84 Ellipsoidal')" />
            <ElOption value="HKPD" :label="t('高程基准：香港主水平基准 (HKPD)', 'Vertical Datum: HKPD')" />
          </ElSelect>
        </ElFormItem>

        <ElFormItem :label="t('共享范围', 'Visibility Scope')">
          <ElSelect v-model="scope" style="width: 100%;">
            <ElOption value="shared" :label="t('项目共享（支持三维场景与分析服务调用）', 'Project shared (recommended)')" />
            <ElOption value="project" :label="t('仅当前项目内部', 'Current project only')" />
            <ElOption value="private" :label="t('受限访问', 'Restricted')" />
          </ElSelect>
        </ElFormItem>

        <div v-if="assetId" class="auto-id-preview" data-testid="p06-auto-id-preview">
          <span>{{ t('系统已自动分配', 'Auto-assigned') }}：<code>{{ assetId }}</code> · <code>v{{ version }}</code></span>
        </div>

        <ElCollapse v-model="advancedOpen" class="advanced-collapse">
          <ElCollapseItem name="advanced" :title="t('高级选项（自定义文件编号与版本号）', 'Advanced (custom ID & version)')">
            <ElFormItem :label="t('文件逻辑编号（自动生成，可覆盖）', 'File ID (auto-generated)')">
              <ElInput
                v-model.trim="assetId"
                data-testid="p06-upload-id"
                @input="userEditedId = true"
              />
            </ElFormItem>
            <ElFormItem :label="t('版本号（同名自动递增，可覆盖）', 'Version (auto-incremented)')">
              <ElInput
                v-model.trim="version"
                data-testid="p06-upload-version"
                @input="userEditedVersion = true"
              />
            </ElFormItem>
          </ElCollapseItem>
        </ElCollapse>

        <div v-if="uploading" class="upload-progress">
          <ElProgress :percentage="progressPercent" :stroke-width="8" />
          <p class="case-caption">{{ statusText }}</p>
        </div>

        <ElAlert v-if="errorMsg" :title="errorMsg" type="error" show-icon :closable="false" style="margin: 10px 0;" />

        <ElAlert
          v-if="uploadedMeta"
          type="success"
          show-icon
          :closable="false"
          style="margin: 10px 0;"
          data-testid="p06-upload-success"
          :title="t(`上传成功：${uploadedMeta.fileName || uploadedMeta.assetId}（${uploadedMeta.assetId} v${uploadedMeta.version}）`, `Uploaded ${uploadedMeta.assetId} v${uploadedMeta.version}`)"
        >
          <span v-if="derivedResult">
            {{ t(`已同步生成三维图层：${derivedResult.derivedAsset.assetId} v${derivedResult.derivedAsset.version}`, `Derived 3D layer: ${derivedResult.derivedAsset.assetId} v${derivedResult.derivedAsset.version}`) }}
          </span>
        </ElAlert>

        <div class="drawer-actions">
          <ElButton @click="open = false">{{ t('关闭', 'Close') }}</ElButton>
          <ElButton
            type="primary"
            native-type="submit"
            :loading="uploading"
            :disabled="!props.allowed || !pickedFiles.length"
            data-testid="p06-upload-submit"
          >
            {{ t('立即上传', 'Upload now') }}
          </ElButton>
        </div>
      </ElForm>
    </div>
  </ElDrawer>
</template>

<style scoped>
.quota-bar {
  margin-bottom: 12px;
}
.quota-row {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 4px;
}
.pick-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.pick-btn {
  position: relative;
  display: inline-flex;
  align-items: center;
  padding: 6px 12px;
  border-radius: 6px;
  border: 1px solid var(--el-color-primary);
  color: var(--el-color-primary);
  cursor: pointer;
  font-size: 12px;
}
.pick-btn.secondary {
  border-color: var(--el-border-color);
  color: var(--el-text-color-regular);
}
.pick-btn input[type="file"] {
  position: absolute;
  inset: 0;
  opacity: 0;
  cursor: pointer;
}
.picked-summary {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 8px;
  font-size: 12px;
}
.auto-conv-row {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}
.auto-id-preview {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 10px;
}
.advanced-collapse {
  margin-bottom: 12px;
}
.upload-progress {
  margin: 10px 0;
}
.drawer-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 12px;
}
</style>
