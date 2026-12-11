<script setup lang="ts">
import { computed, reactive, ref, shallowRef, watch } from 'vue'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { assetLabel, type FileMeta, type ListedObject } from './projectCatalog'
import { facilityHeaders, readFacilityTable } from './floodFacilityTable'
import { FloodFrameTableError } from './floodFrameTable'

type Site = components['schemas']['FloodSceneSources']
type AssetRef = components['schemas']['AssetRef']
type Request = components['schemas']['FloodGridSetupRequest']
type ReplayRow = components['schemas']['FloodFacilityReplayRow']
type SiteInput = Pick<Request, 'site' | 'leadMinutes'>
const props = defineProps<{ assets: FileMeta[]; facilities: ListedObject[]; saved?: SiteInput; disabled: boolean }>()
const emit = defineEmits<{ change: [input: SiteInput | undefined] }>()
const { t } = useWorkbench()
const opened = ref(false)
const importing = ref(false)
const tableIssue = ref('')
const tableName = ref('')
const tableInput = ref<HTMLInputElement>()
const rows = shallowRef<ReplayRow[]>([])
const levels = reactive({ online: false, survey: false, facility: false })
const leads = ref('')
const draft = reactive({
  onlineTerrain: '', onlineImagery: '',
  terrain: '', image: '', buildings: '', credit: '',
  buildingCount: undefined as number | undefined, modelOriginHeightM: undefined as number | undefined,
  facilityId: '', model: '', nameEn: '',
  longitude: undefined as number | undefined, latitude: undefined as number | undefined, heightM: undefined as number | undefined,
})

const key = (item?: AssetRef) => item ? JSON.stringify([String(item.assetId), String(item.version)]) : ''
const asset = (id: string) => {
  const found = props.assets.find(item => key(item) === id)
  return found && { assetId: found.assetId, version: found.version }
}
const types = {
  onlineTerrain: (item: FileMeta) => item.mediaType === 'application/json' && !!item.fileName?.endsWith('-copernicus-dem.json'),
  onlineImagery: (item: FileMeta) => item.mediaType === 'image/png' && !!item.fileName?.endsWith('-sentinel2.png'),
  terrain: (item: FileMeta) => item.mediaType === 'application/json' && !!item.fileName?.endsWith('-terrain.json'),
  image: (item: FileMeta) => ['image/png', 'image/webp', 'image/jpeg'].includes(item.mediaType),
  buildings: (item: FileMeta) => item.mediaType === 'model/gltf-binary',
  model: (item: FileMeta) => item.mediaType === 'model/gltf-binary',
}
const groups = computed(() => ({
  online: [
    { id: 'onlineTerrain' as const, label: t('在线地形', 'Online elevation') },
    { id: 'onlineImagery' as const, label: t('在线影像', 'Online imagery') },
  ],
  survey: [
    { id: 'terrain' as const, label: t('已处理的测绘地形', 'Processed survey elevation') },
    { id: 'image' as const, label: t('同范围正射影像', 'Orthophoto with matching bounds') },
    { id: 'buildings' as const, label: t('周边建筑 GLB', 'Building model GLB') },
  ],
}))
const siteInput = computed<SiteInput | undefined>(() => {
  if (importing.value) return
  const times = leads.value.trim() ? leads.value.trim().split(/[\s,，]+/).map(Number) : []
  if (times.length > 18 || times.some((value, index) =>
    !Number.isInteger(value) || value < 1 || value > 180 || index > 0 && times[index - 1] >= value)) return
  const request: SiteInput = times.length ? { leadMinutes: times } : {}
  const site: Site = {}
  if (levels.online) {
    const onlineTerrain = asset(draft.onlineTerrain), onlineImagery = asset(draft.onlineImagery)
    if (!onlineTerrain || !onlineImagery) return
    Object.assign(site, { onlineTerrain, onlineImagery })
  }
  if (levels.survey) {
    const terrain = asset(draft.terrain), image = asset(draft.image), buildings = asset(draft.buildings)
    const { buildingCount, modelOriginHeightM, credit } = draft
    if (!terrain || !image || !buildings || buildingCount == null || buildingCount < 1 || modelOriginHeightM == null || !credit.trim()) return
    site.survey = { terrain, image, buildings, buildingCount, modelOriginHeightM, credit: credit.trim() }
  }
  if (levels.facility) {
    const model = asset(draft.model)
    const { facilityId, nameEn, longitude, latitude, heightM } = draft
    if (!site.survey || !model || !facilityId || !nameEn.trim() || longitude == null || latitude == null || heightM == null
      || !rows.value.length || tableIssue.value) return
    site.facility = { facilityId, model, nameEn: nameEn.trim(), longitude, latitude, heightM, rows: rows.value }
  }
  if (Object.keys(site).length || props.saved?.site) request.site = site
  return request
})

watch(() => props.saved, saved => {
  if (!saved) return
  const site = saved.site
  leads.value = saved.leadMinutes?.join(', ') ?? ''
  if (!site) return
  opened.value = true
  levels.online = !!site.onlineTerrain
  levels.survey = !!site.survey
  levels.facility = !!site.facility
  Object.assign(draft, {
    onlineTerrain: key(site.onlineTerrain), onlineImagery: key(site.onlineImagery),
    terrain: key(site.survey?.terrain), image: key(site.survey?.image), buildings: key(site.survey?.buildings),
    buildingCount: site.survey?.buildingCount, modelOriginHeightM: site.survey?.modelOriginHeightM, credit: site.survey?.credit ?? '',
    facilityId: site.facility?.facilityId ?? '', model: key(site.facility?.model), nameEn: site.facility?.nameEn ?? '',
    longitude: site.facility?.longitude, latitude: site.facility?.latitude, heightM: site.facility?.heightM,
  })
  rows.value = site.facility?.rows ?? []
  tableName.value = ''
  tableIssue.value = ''
}, { immediate: true })
watch(siteInput, value => emit('change', value), { immediate: true })

function downloadTemplate() {
  const blob = new Blob(['\uFEFF' + facilityHeaders.join(',') + '\r\n'], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = 'facility-replay.csv'
  link.click()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}

async function importTable(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || props.disabled || importing.value) return
  tableIssue.value = ''
  importing.value = true
  try {
    rows.value = await readFacilityTable(file)
    tableName.value = file.name
  } catch (failure) {
    rows.value = []
    tableName.value = ''
    const row = failure instanceof FloodFrameTableError ? failure.row : undefined
    tableIssue.value = row
      ? t('设施复演表第 ' + row + ' 行有误，请核对时次、分区及水面坐标。',
        'Check time, zone and coordinates on replay table row ' + row + '.')
      : t('请按模板填写 UTF-8 CSV 或 Excel 首个工作表。', 'Use the template to fill a UTF-8 CSV or the first Excel worksheet.')
  } finally { importing.value = false }
}
</script>

<template>
  <section class="site-panel" data-testid="flood-site-panel">
    <div class="site-header">
      <h3>{{ t('实景与设施复演', 'Geography and facility replay') }}</h3>
      <ElButton size="small" :aria-expanded="opened" data-testid="flood-site-toggle" @click="opened = !opened">
        {{ opened ? t('折叠', 'Collapse') : t('展开', 'Expand') }}
      </ElButton>
    </div>
    <ElForm v-if="opened" label-position="top" :disabled="disabled">
      <div class="site-grid">
        <ElFormItem :label="t('区域推演时次（分钟，可选）', 'Regional forecast steps (minutes, optional)')">
          <ElInput v-model="leads" data-testid="flood-site-leads" placeholder="5, 10, 15, 20, 25, 30" />
        </ElFormItem>
      </div>
      <ElCheckbox v-model="levels.online" data-testid="flood-site-online">{{ t('叠加在线区域资料', 'Use online regional layers') }}</ElCheckbox>
      <div v-if="levels.online" class="site-grid">
        <ElFormItem v-for="item in groups.online" :key="item.id" :label="item.label" required>
          <ElSelect v-model="draft[item.id]" :data-testid="'flood-site-' + item.id" filterable>
            <ElOption v-for="source in assets.filter(types[item.id])" :key="key(source)" :label="assetLabel(source) + ' · v' + source.version" :value="key(source)" />
          </ElSelect>
        </ElFormItem>
      </div>
      <div class="site-block">
        <ElCheckbox v-model="levels.survey" data-testid="flood-site-survey">{{ t('加入本地测绘资料', 'Use local survey layers') }}</ElCheckbox>
        <template v-if="levels.survey">
          <div class="site-grid">
            <ElFormItem v-for="item in groups.survey" :key="item.id" :label="item.label" required>
              <ElSelect v-model="draft[item.id]" :data-testid="'flood-site-' + item.id" filterable>
                <ElOption v-for="source in assets.filter(types[item.id])" :key="key(source)" :label="assetLabel(source) + ' · v' + source.version" :value="key(source)" />
              </ElSelect>
            </ElFormItem>
            <ElFormItem :label="t('建筑数量', 'Building count')" required>
              <ElInputNumber v-model="draft.buildingCount" :min="1" :max="200000" :precision="0" :controls="false" data-testid="flood-site-building-count" />
            </ElFormItem>
            <ElFormItem :label="t('模型原点高程 (m)', 'Model origin elevation (m)')" required>
              <ElInputNumber v-model="draft.modelOriginHeightM" :min="-12000" :max="12000" :controls="false" data-testid="flood-site-model-height" />
            </ElFormItem>
            <ElFormItem :label="t('资料署名', 'Attribution')" required>
              <ElInput v-model="draft.credit" maxlength="150" data-testid="flood-site-credit" />
            </ElFormItem>
          </div>
          <p class="site-note">{{ t('测绘视图沿用地形登记的高程基准。在线影像用于区域背景。', 'The survey view uses its terrain datum. Online imagery provides regional context.') }}</p>
        </template>
      </div>
      <div class="site-block">
        <ElCheckbox v-model="levels.facility" data-testid="flood-site-facility">{{ t('登记设施复演', 'Set up facility replay') }}</ElCheckbox>
        <template v-if="levels.facility">
          <div class="site-grid">
            <ElFormItem :label="t('台账设施', 'Registered facility')" required>
              <ElSelect v-model="draft.facilityId" data-testid="flood-site-facility-id" filterable>
                <ElOption v-for="item in facilities" :key="String(item.objectId)" :value="String(item.objectId)" :label="item.objectId + ' · ' + item.name" />
              </ElSelect>
            </ElFormItem>
            <ElFormItem :label="t('设施模型 GLB', 'Facility model GLB')" required>
              <ElSelect v-model="draft.model" data-testid="flood-site-facility-model" filterable>
                <ElOption v-for="source in assets.filter(types.model)" :key="key(source)" :label="assetLabel(source) + ' · v' + source.version" :value="key(source)" />
              </ElSelect>
            </ElFormItem>
            <ElFormItem :label="t('锚点经度 (°E)', 'Anchor longitude (°E)')" required>
              <ElInputNumber v-model="draft.longitude" :min="-180" :max="180" :controls="false" data-testid="flood-site-facility-lon" />
            </ElFormItem>
            <ElFormItem :label="t('锚点纬度 (°N)', 'Anchor latitude (°N)')" required>
              <ElInputNumber v-model="draft.latitude" :min="-90" :max="90" :controls="false" data-testid="flood-site-facility-lat" />
            </ElFormItem>
            <ElFormItem :label="t('锚点高程 (m)', 'Anchor elevation (m)')" required>
              <ElInputNumber v-model="draft.heightM" :min="-12000" :max="12000" :controls="false" data-testid="flood-site-facility-height" />
            </ElFormItem>
            <ElFormItem :label="t('设施英文名', 'Facility name in English')" required>
              <ElInput v-model="draft.nameEn" maxlength="100" data-testid="flood-site-facility-en" />
            </ElFormItem>
          </div>
          <div class="site-file-row">
            <ElButton size="small" @click="downloadTemplate">{{ t('下载设施模板', 'Download replay template') }}</ElButton>
            <ElButton size="small" :loading="importing" data-testid="flood-site-table-button" @click="tableInput?.click()">
              {{ t('导入 CSV / Excel', 'Import CSV / Excel') }}
            </ElButton>
            <input ref="tableInput" type="file" accept=".csv,.xlsx" hidden data-testid="flood-site-table-file" @change="importTable">
            <span v-if="rows.length" role="status" data-testid="flood-site-table-count">
              {{ tableName ? tableName + ' · ' : '' }}{{ rows.length }} {{ t('条分区时序记录', 'zone readings') }}
            </span>
          </div>
          <ElAlert v-if="!levels.survey || tableIssue" type="warning" :closable="false"
            :title="tableIssue || t('请先选择与设施锚点同基准的测绘地形。', 'Select survey terrain in the facility anchor datum.')" />
        </template>
      </div>
      <ElAlert v-if="!siteInput && !importing && !tableIssue" type="info" :closable="false"
        :title="t('补齐已选资料的字段。区域推演分钟数须为 1 至 180 的升序整数。', 'Complete selected sources. Forecast steps are increasing whole minutes from 1 to 180.')" />
    </ElForm>
  </section>
</template>

<style scoped>
.site-panel { border: 1px solid var(--el-border-color-lighter); border-radius: 6px; padding: 12px; }
.site-header, .site-file-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.site-header { justify-content: space-between; }
.site-header h3 { margin: 0; font-size: 15px; }
.site-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 5px 12px; }
.site-grid :deep(.el-select), .site-grid :deep(.el-input-number) { width: 100%; }
.site-block { border-top: 1px solid var(--el-border-color-lighter); margin-top: 8px; padding-top: 8px; }
.site-note { color: var(--el-text-color-secondary); margin: 0; }
.site-file-row { margin-bottom: 8px; }
@media (max-width: 760px) { .site-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 520px) { .site-grid { grid-template-columns: 1fr; } }
</style>
