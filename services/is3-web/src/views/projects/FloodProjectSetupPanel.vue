<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { assetLabel, type FileMeta, type ListedObject } from './projectCatalog'
import { FloodFrameTableError, floodFrameHeaders, floodRasterLimit, readFloodFrameTable, type FloodFrameRow } from './floodFrameTable'
import FloodSiteSourcesPanel from './FloodSiteSourcesPanel.vue'

type Request = components['schemas']['FloodGridSetupRequest']
type Check = components['schemas']['FloodGridSetupCheck']

const props = defineProps<{ objects: ListedObject[]; assets: FileMeta[] }>()
const emit = defineEmits<{ registered: [] }>()
const { api, auth, project, locale, t } = useWorkbench()
const abort = new AbortController()
onBeforeUnmount(() => abort.abort())

const expanded = ref(false)
const tableInput = ref<HTMLInputElement>()
const rasterInput = ref<HTMLInputElement>()
const rows = ref<FloodFrameRow[]>([])
let tableEdited = false
const uploaded = ref<FileMeta[]>([])
const sourceOptions = ref<Record<string, string>>({})
const checked = ref<{ key: string; report: Check }>()
const optionalSources = shallowRef<Pick<Request, 'site' | 'leadMinutes'> | undefined>({})
const published = ref('')
const issue = ref('')
const pending = ref<'table' | 'upload' | 'preview' | 'publish'>()
const uploadCount = ref(0)
const draft = reactive({
  areaId: '', objectId: '', pointId: '', model: '',
  eastingM: undefined as number | undefined, northingM: undefined as number | undefined,
  groundM: undefined as number | undefined, sillM: undefined as number | undefined, thresholdM: 0.3,
  timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC',
})

const saved = computed(() => project.setupDocument?.flood?.gridAnalysis)
const canEdit = computed(() => auth.session?.role === 'project_admin' && !project.activeProject?.isProtected)
const assets = computed(() => Array.from(new Map(
  [...props.assets, ...uploaded.value].map(asset => [assetKey(asset), asset]),
).values()))
const models = computed(() => assets.value.filter(asset => ['model/gltf-binary', 'model/gltf+json'].includes(asset.mediaType)))
const objects = computed(() => new Map(props.objects.map(object => [String(object.objectId), object])))
const areas = computed(() => props.objects.filter(object => object.kind === 'area'))
const targets = computed(() => props.objects.filter(object => object.kind !== 'point' && belongsTo(object, draft.areaId)))
const points = computed(() => props.objects.filter(object => object.kind === 'point' && belongsTo(object, draft.objectId)))
const facilities = computed(() => props.objects.filter(object => object.kind === 'facility' && belongsTo(object, draft.areaId)))

function belongsTo(object: ListedObject, parent: string) {
  const visited = new Set<string>([String(object.objectId)])
  let next = object.parentId == null ? '' : String(object.parentId)
  while (next && !visited.has(next)) {
    if (next === parent) return true
    visited.add(next)
    next = String(objects.value.get(next)?.parentId ?? '')
  }
  return false
}

function assetKey(asset: components['schemas']['AssetRef']) {
  return JSON.stringify([String(asset.assetId), String(asset.version)])
}

function alternatives(name: string) {
  return assets.value.filter(asset => asset.fileName === name && /\.asc$/i.test(name)
    && ['text/plain', 'application/octet-stream'].includes(asset.mediaType))
}

function matched(name: string) {
  const choices = alternatives(name)
  return choices.find(asset => assetKey(asset) === sourceOptions.value[name]) ?? (choices.length === 1 ? choices[0] : undefined)
}

const payload = computed<Request | undefined>(() => {
  const model = models.value.find(asset => assetKey(asset) === draft.model)
  const { areaId, objectId, pointId, eastingM, northingM, groundM, sillM, thresholdM, timeZone } = draft
  const frames = rows.value.flatMap(row => {
    const asset = matched(row.name)
    return asset ? [{ simulationTime: row.time, asset: { assetId: asset.assetId, version: asset.version } }] : []
  })
  if (!optionalSources.value || !model || !areaId || !objectId || !pointId || eastingM == null || northingM == null
    || groundM == null || sillM == null || thresholdM == null || !timeZone.trim() || !frames.length || frames.length !== rows.value.length)
    return undefined
  return { areaId, objectId, pointId, eastingM, northingM, groundM, sillM, thresholdM, timeZone: timeZone.trim(),
    model: { assetId: model.assetId, version: model.version }, frames, expectedGeneration: project.setupState?.generation ?? 0,
    ...optionalSources.value }
})

const preview = computed(() => checked.value?.key === JSON.stringify(payload.value) ? checked.value?.report : undefined)

watch(saved, setup => {
  if (!setup) return
  Object.assign(draft, {
    areaId: String(setup.areaId), objectId: String(setup.objectId), pointId: String(setup.pointId),
    model: assetKey(setup.model), eastingM: setup.eastingM, northingM: setup.northingM,
    groundM: setup.groundM, sillM: setup.sillM, thresholdM: setup.thresholdM, timeZone: setup.timeZone,
  })
}, { immediate: true })

watch([saved, () => props.assets], ([setup]) => {
  if (!setup || tableEdited) return
  rows.value = setup.frames.map(frame => {
    const asset = assets.value.find(candidate => assetKey(candidate) === assetKey(frame.asset))
    const name = asset ? assetLabel(asset) : frame.asset.assetId
    sourceOptions.value[name] = assetKey(frame.asset)
    return { time: frame.simulationTime, name }
  })
}, { immediate: true })

function changeArea() {
  draft.objectId = ''
  draft.pointId = ''
}

function downloadTemplate() {
  const csv = '\uFEFF' + floodFrameHeaders.join(',') + '\r\n'
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([csv], { type: 'text/csv;charset=utf-8' }))
  link.download = 'flood-frames.csv'
  link.click()
  window.setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}

async function importTable(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || !canEdit.value || pending.value) return
  issue.value = ''
  published.value = ''
  pending.value = 'table'
  try {
    rows.value = await readFloodFrameTable(file)
    tableEdited = true
    checked.value = undefined
  } catch (error) {
    const row = error instanceof FloodFrameTableError ? error.row : undefined
    issue.value = row ? t(`第 ${row} 行有误，请核对时区、ASC 文件名和重复时次。`,
      `Check the time zone, ASC filename and repeated times on row ${row}.`)
      : t('无法读取时次表。请按模板填写 UTF-8 CSV 或 Excel 首个工作表。', 'Use the template to fill a UTF-8 CSV or the first Excel worksheet.')
  } finally { pending.value = undefined }
}

async function uploadRasters(event: Event) {
  const input = event.target as HTMLInputElement
  const files = Array.from(input.files ?? [])
  input.value = ''
  if (!files.length || !canEdit.value || pending.value) return
  issue.value = ''
  published.value = ''
  const referencedNames = new Set(rows.value.map(row => row.name))
  if (new Set(files.map(file => file.name)).size !== files.length || files.some(file =>
    !referencedNames.has(file.name) || !/\.asc$/i.test(file.name) || file.size < 1 || file.size > floodRasterLimit)) {
    issue.value = t('请按时次表选择同名 ASC 原件，每件最多 8 MiB。', 'Select matching ASC sources listed in the table, up to 8 MiB each.')
    return
  }
  pending.value = 'upload'
  uploadCount.value = 0
  let current = ''
  try {
    for (const file of files) {
      current = file.name
      const hash = await crypto.subtle.digest('SHA-256', await file.arrayBuffer())
      const sha256 = Array.from(new Uint8Array(hash), value => value.toString(16).padStart(2, '0')).join('')
      // 同名同内容重试复用已登记版本。
      const identity = new TextEncoder().encode(file.name + '\n' + sha256)
      const digest = await crypto.subtle.digest('SHA-256', identity)
      const key = Array.from(new Uint8Array(digest).slice(0, 16), value => value.toString(16).padStart(2, '0')).join('')
      const ref = { assetId: 'FLOOD-ASC-' + key, version: '1' }
      const asset = assets.value.find(item => assetKey(item) === assetKey(ref)) ??
        await api.uploadAsset(ref, file, { mediaType: 'text/plain', scope: 'project', fileName: file.name, signal: abort.signal })
      if (asset.sha256 !== sha256 || asset.byteSize !== file.size) throw Error('ASSET_INTEGRITY_MISMATCH')
      uploaded.value.push(asset)
      sourceOptions.value[file.name] = assetKey(asset)
      uploadCount.value++
    }
    emit('registered')
  } catch (error) {
    if (!abort.signal.aborted) issue.value = t(`上传 ${current} 失败。已登记的原件可继续使用，请重试。`,
      `Upload failed for ${current}. Registered sources are available. Try again.`) + (error instanceof PlatformError ? ' · ' + error.code : '')
  } finally { pending.value = undefined }
}

function apiIssue(error: unknown) {
  if (abort.signal.aborted) return
  if (error instanceof PlatformError && error.code === 'VERSION_CONFLICT') {
    checked.value = undefined
    issue.value = t('工程配置已更新。请刷新后重新预检。', 'Project setup changed. Refresh and validate again.')
    return
  }
  issue.value = error instanceof PlatformError && locale.value.startsWith('zh') ? error.message
    : t('操作未完成。请核对工程对象、ASC 网格与核值点后重试。', 'Check the project objects, ASC grids and verification point, then try again.')
}

async function validate() {
  const request = payload.value
  published.value = ''
  checked.value = undefined
  issue.value = ''
  if (!request || !canEdit.value || pending.value) return
  pending.value = 'preview'
  try {
    const report = await api.json<Check>('/project-setup/flood-grid/preview', { method: 'POST', body: request, signal: abort.signal })
    checked.value = { report, key: JSON.stringify(request) }
  } catch (error) { apiIssue(error) }
  finally { pending.value = undefined }
}

async function publish() {
  const request = payload.value
  if (!request || !preview.value || pending.value || !canEdit.value) return
  issue.value = ''
  pending.value = 'publish'
  try {
    const active = await api.json<components['schemas']['SetupState']>('/project-setup/flood-grid/publications', { method: 'POST', body: request, signal: abort.signal })
    published.value = active.currentVersion ?? ''
    checked.value = undefined
    await project.reloadSetup()
    emit('registered')
    ElMessage.success(t('防洪工程配置已发布', 'Flood project setup published'))
  } catch (error) { apiIssue(error) }
  finally { pending.value = undefined }
}
</script>

<template>
  <ElCard v-if="project.activeProject" shadow="never" data-testid="p01-flood-setup">
    <template #header>
      <div class="case-row flood-between">
        <h2>{{ t('防洪工程配置', 'Flood project setup') }}</h2>
        <ElButton size="small" :aria-expanded="expanded" data-testid="flood-setup-toggle" @click="expanded = !expanded">
          {{ expanded ? t('收起', 'Collapse') : t('展开配置', 'Show setup') }}
        </ElButton>
      </div>
    </template>
    <div v-if="expanded" class="case-stack">
      <ElAlert v-if="!canEdit" type="info" :closable="false" :title="project.activeProject.isProtected
        ? t('受保护的示范工程可查看已有配置。', 'Existing setup is available for this protected demonstration project.')
        : t('工程与数据管理员可预检和发布配置。', 'Project administrators can validate and publish the setup.')" />
      <ElForm label-position="top" :disabled="!canEdit || !!pending">
        <h3>{{ t('业务参数', 'Business parameters') }}</h3>
        <div class="flood-fields">
          <ElFormItem :label="t('分析区域', 'Analysis area')">
            <ElSelect v-model="draft.areaId" data-testid="flood-area" @change="changeArea">
              <ElOption v-for="item in areas" :key="item.objectId" :label="item.objectId + ' · ' + item.name" :value="String(item.objectId)" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('核值对象', 'Verification object')">
            <ElSelect v-model="draft.objectId" data-testid="flood-object" @change="draft.pointId = ''">
              <ElOption v-for="item in targets" :key="item.objectId" :label="item.objectId + ' · ' + item.name" :value="String(item.objectId)" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('观测测点', 'Observation point')">
            <ElSelect v-model="draft.pointId" data-testid="flood-point">
              <ElOption v-for="item in points" :key="item.objectId" :label="item.objectId + ' · ' + item.name" :value="String(item.objectId)" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('场景模型', 'Scene model')">
            <ElSelect v-model="draft.model" data-testid="flood-model">
              <ElOption v-for="asset in models" :key="assetKey(asset)" :label="assetLabel(asset) + ' · v' + asset.version" :value="assetKey(asset)" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('局部东坐标 (m)', 'Local easting (m)')">
            <ElInputNumber v-model="draft.eastingM" :controls="false" data-testid="flood-easting" />
          </ElFormItem>
          <ElFormItem :label="t('局部北坐标 (m)', 'Local northing (m)')">
            <ElInputNumber v-model="draft.northingM" :controls="false" data-testid="flood-northing" />
          </ElFormItem>
          <ElFormItem :label="t('地坪高程 (m)', 'Ground elevation (m)')">
            <ElInputNumber v-model="draft.groundM" :controls="false" data-testid="flood-ground" />
          </ElFormItem>
          <ElFormItem :label="t('入口槛高 (m)', 'Sill elevation (m)')">
            <ElInputNumber v-model="draft.sillM" :controls="false" data-testid="flood-sill" />
          </ElFormItem>
          <ElFormItem :label="t('深水阈值 (m)', 'Deep water threshold (m)')">
            <ElInputNumber v-model="draft.thresholdM" :controls="false" :min="0" data-testid="flood-threshold" />
          </ElFormItem>
          <ElFormItem :label="t('显示时区', 'Display time zone')">
            <ElInput v-model="draft.timeZone" placeholder="Asia/Shanghai" data-testid="flood-time-zone" />
          </ElFormItem>
        </div>
        <p class="case-caption">{{ project.activeProject.spatial.localCrs }} · {{ project.activeProject.spatial.verticalDatum }}</p>
      </ElForm>
      <section class="case-stack">
        <h3>{{ t('栅格时次与原件', 'Raster frames and source files') }}</h3>
        <p class="case-caption">{{ t('在模板中填写含时区的时刻及 ASC 文件名。批量选择同名的水深原件，系统匹配登记版本。',
          'Enter times with offsets and ASC filenames in the template. Select matching depth rasters to register their versions.') }}</p>
        <div class="case-row">
          <ElButton size="small" :disabled="!canEdit" @click="downloadTemplate">{{ t('下载时次模板', 'Download frame template') }}</ElButton>
          <ElButton size="small" :disabled="!canEdit || !!pending" @click="tableInput?.click()">{{ t('导入 CSV / Excel', 'Import CSV / Excel') }}</ElButton>
          <ElButton size="small" :disabled="!canEdit || !!pending || !rows.length" @click="rasterInput?.click()">{{ t('批量选择 ASC', 'Select ASC files') }}</ElButton>
          <input ref="tableInput" type="file" accept=".csv,.xlsx" hidden data-testid="flood-frames-file" @change="importTable">
          <input ref="rasterInput" type="file" accept=".asc" multiple hidden data-testid="flood-asc-files" @change="uploadRasters">
          <span v-if="pending === 'upload'" role="status">{{ t('已登记原件', 'Registered sources') }} {{ uploadCount }}</span>
        </div>
        <ElTable :data="rows" data-testid="flood-frame-table" :empty-text="t('导入时次表后显示源帧。', 'Import a frame table to list source rasters.')">
          <ElTableColumn prop="time" :label="t('模拟时次', 'Simulation time')" min-width="235" />
          <ElTableColumn prop="name" :label="t('原件文件名', 'Source filename')" min-width="180" />
          <ElTableColumn :label="t('版本匹配', 'Version match')" min-width="185">
            <template #default="{ row }">
              <ElSelect v-if="alternatives(row.name).length > 1" v-model="sourceOptions[row.name]" size="small"
                :disabled="!canEdit || !!pending" :placeholder="t('选择登记版本', 'Select registered version')">
                <ElOption v-for="asset in alternatives(row.name)" :key="assetKey(asset)"
                  :label="asset.assetId + ' · v' + asset.version" :value="assetKey(asset)" />
              </ElSelect>
              <ElTag v-else-if="matched(row.name)" type="success">{{ t('已匹配', 'Matched') }} · v{{ matched(row.name)?.version }}</ElTag>
              <ElTag v-else type="warning">{{ t('缺少 ASC 原件', 'Missing ASC source') }}</ElTag>
            </template>
          </ElTableColumn>
        </ElTable>
      </section>
      <FloodSiteSourcesPanel :assets="assets" :facilities="facilities" :saved="saved"
        :disabled="!canEdit || !!pending" @change="value => optionalSources = value" />
      <ElAlert v-if="issue" type="error" :title="issue" :closable="false" data-testid="flood-setup-error" />
      <ElAlert v-if="preview" type="success" :closable="false" data-testid="flood-setup-preview"
        :title="t(`预检通过。${preview.frameCount} 帧使用同一 ${preview.cellSizeM} 米网格，核值点为第 ${preview.row} 行、第 ${preview.column} 列。`,
          `Validation passed. ${preview.frameCount} frames share a ${preview.cellSizeM} m grid. Verification cell is row ${preview.row}, column ${preview.column}.`)">
        <p v-if="preview.site?.online">{{ t('在线地形和影像版本已核对。', 'Online terrain and imagery versions verified.') }}</p>
        <p v-if="preview.site?.terrainRows">
          {{ t('测绘高程格网', 'Survey elevation grid') }} {{ preview.site.terrainColumns }} × {{ preview.site.terrainRows }} ·
          {{ t('周边建筑', 'Buildings') }} {{ preview.site.buildingCount }}
        </p>
        <p v-if="preview.site?.facilityFrameCount">
          {{ t('设施分区', 'Facility zones') }} {{ preview.site.facilityZoneCount }} ·
          {{ t('复演时次', 'Replay timestamps') }} {{ preview.site.facilityFrameCount }}
        </p>
      </ElAlert>
      <ElAlert v-if="published" type="success" :closable="false" data-testid="flood-setup-published"
        :title="t('工程配置已发布。切换业务运行员，在场景视图配置中提交分析。', 'Setup published. Switch to an operator to submit analysis in Scene Views.')">
        <p>{{ published }} · <RouterLink :to="{ name: 'P16' }">{{ t('打开场景视图配置', 'Open Scene Views') }}</RouterLink></p>
      </ElAlert>
      <div class="case-row flood-between">
        <p class="case-caption">{{ t('平台按当前工程生成分析与场景配置。', 'The workbench generates analysis and scene configuration for this project.') }}</p>
        <div class="case-row">
          <ElButton :disabled="!canEdit || !payload || !!pending" :loading="pending === 'preview'" data-testid="flood-preview" @click="validate">
            {{ t('预检配置', 'Validate setup') }}
          </ElButton>
          <ElButton type="primary" :disabled="!canEdit || !preview || !!pending" :loading="pending === 'publish'" data-testid="flood-publish" @click="publish">
            {{ t('发布工程配置', 'Publish project setup') }}
          </ElButton>
        </div>
      </div>
    </div>
  </ElCard>
</template>

<style scoped>
.flood-between { justify-content: space-between; }
h3 { margin: 0; font-size: 14px; }
.flood-fields { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 0 14px; margin-top: 10px; }
.flood-fields :deep(.el-input-number), .flood-fields :deep(.el-select) { width: 100%; }
@media (max-width: 800px) { .flood-fields { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 450px) { .flood-fields { grid-template-columns: minmax(0, 1fr); } }
</style>
