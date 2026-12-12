<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import {
  ElAlert, ElButton, ElCard, ElCheckbox, ElCollapse, ElCollapseItem, ElDatePicker, ElForm, ElFormItem, ElInput, ElInputNumber,
  ElMessage, ElSelect, ElOption, ElTable, ElTableColumn, ElTag,
} from 'element-plus'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { deriveBoundsFromRadius } from './spatialExtent'

type SearchResponse = components['schemas']['OnlineGisSearchResponse']
type FetchResponse = components['schemas']['OnlineGisFetchResponse']

const emit = defineEmits<{ (e: 'fetched'): void }>()

const { api, auth, project, t } = useWorkbench()
const canManage = computed(() => auth.session?.role === 'project_admin')

const west = ref('')
const south = ref('')
const east = ref('')
const north = ref('')
const startDate = ref('2026-06-01')
const endDate = ref('2026-12-31')
const maxCloudCover = ref(30)
const fetchDem = ref(true)
const fetchSentinel2 = ref(true)
const demAssetId = ref('COPERNICUS-DEM')
const demVersion = ref('1')
const imageryAssetId = ref('SENTINEL2-RGB')
const imageryVersion = ref('1')
const verticalDatum = ref('EGM2008')
const advancedOpen = ref<string[]>([])

const searching = ref(false)
const fetching = ref(false)
const searchError = ref('')
const fetchError = ref('')
const searchResult = ref<SearchResponse>()
const fetchResult = ref<FetchResponse>()

function fillExtentFromProject() {
  const published = project.setup?.geography?.extent?.bounds
  if (published && published.length === 4) {
    west.value = published[0].toFixed(5)
    south.value = published[1].toFixed(5)
    east.value = published[2].toFixed(5)
    north.value = published[3].toFixed(5)
    return
  }
  const sp = project.activeProject?.spatial
  if (sp) {
    const derived = deriveBoundsFromRadius(sp.originLon, sp.originLat, 1500)
    if (derived) {
      west.value = derived[0].toFixed(5)
      south.value = derived[1].toFixed(5)
      east.value = derived[2].toFixed(5)
      north.value = derived[3].toFixed(5)
    }
  }
}

watch(
  () => [project.currentProjectId, project.setup?.geography?.extent?.bounds?.join(',')],
  () => {
    fillExtentFromProject()
    searchResult.value = undefined
    fetchResult.value = undefined
    searchError.value = ''
    fetchError.value = ''
  },
  { immediate: true },
)

function parseBbox(): number[] | null {
  const nums = [Number(west.value), Number(south.value), Number(east.value), Number(north.value)]
  if (nums.some(n => !Number.isFinite(n))) return null
  if (!(nums[0] < nums[2] && nums[1] < nums[3])) return null
  return nums
}

async function runSearch() {
  if (!canManage.value) return
  const bbox = parseBbox()
  if (!bbox) {
    searchError.value = t('请输入有效的 WGS84 范围 [西, 南, 东, 北]', 'Enter valid WGS84 bounds [W, S, E, N]')
    return
  }
  searching.value = true
  searchError.value = ''
  try {
    searchResult.value = await api.json<SearchResponse>('/spatial/online-gis/search', {
      method: 'POST',
      body: {
        bbox,
        startDate: startDate.value.trim() || '2026-06-01',
        endDate: endDate.value.trim() || '2026-12-31',
        maxCloudCover: maxCloudCover.value,
        limit: 8,
      },
    })
  } catch (err) {
    searchError.value = err instanceof Error ? err.message : t('在线 GIS 检索失败', 'Online GIS search failed')
  } finally {
    searching.value = false
  }
}

async function runFetch() {
  if (!canManage.value) return
  const bbox = parseBbox()
  if (!bbox) {
    fetchError.value = t('请输入有效的 WGS84 范围 [西, 南, 东, 北]', 'Enter valid WGS84 bounds [W, S, E, N]')
    return
  }
  if (!fetchDem.value && !fetchSentinel2.value) {
    fetchError.value = t('请至少勾选地形或卫星影像之一', 'Select at least DEM or Sentinel-2 imagery')
    return
  }
  fetching.value = true
  fetchError.value = ''
  try {
    fetchResult.value = await api.json<FetchResponse>('/spatial/online-gis/fetch', {
      method: 'POST',
      body: {
        bbox,
        fetchDem: fetchDem.value,
        fetchSentinel2: fetchSentinel2.value,
        demAssetId: demAssetId.value.trim() || 'COPERNICUS-DEM',
        demVersion: demVersion.value.trim() || '1',
        imageryAssetId: imageryAssetId.value.trim() || 'SENTINEL2-RGB',
        imageryVersion: imageryVersion.value.trim() || '1',
        verticalDatum: verticalDatum.value,
        startDate: startDate.value.trim() || '2026-06-01',
        endDate: endDate.value.trim() || '2026-12-31',
        maxCloudCover: maxCloudCover.value,
        width: 512,
        height: 512,
      },
    })
    ElMessage.success(t('在线地形与卫星影像已拉取并登记为本工程受控资产', 'Online GIS assets fetched and registered'))
    emit('fetched')
  } catch (err) {
    fetchError.value = err instanceof Error ? err.message : t('在线获取失败', 'Online GIS fetch failed')
  } finally {
    fetching.value = false
  }
}
</script>

<template>
  <ElCard shadow="never" data-testid="p01-online-gis-panel">
    <template #header>
      <div class="case-row">
        <h2>{{ t('在线获取真实地形与卫星影像（Copernicus）', 'Online Terrain & Satellite Imagery (Copernicus)') }}</h2>
        <div class="case-row" style="gap: 8px;">
          <ElTag size="small" type="primary" effect="plain">GLO-30 DEM · 30m</ElTag>
          <ElTag size="small" type="success" effect="plain">Sentinel-2 L2A · 10m</ElTag>
          <RouterLink class="el-button el-button--small" :to="{ name: 'P26' }">
            {{ t('配置外部数据源凭据', 'Configure Data Sources') }}
          </RouterLink>
        </div>
      </div>
    </template>

    <ElAlert
      type="info"
      :closable="false"
      :title="t('适用边界：Copernicus GLO-30 为 30m 表层高程（DSM），Sentinel-2 为 10m 光学底图，适用于工程大场景快速起步；高精度积水淹没与精细建构筑物请前往 P06 上传自有裸地 DTM 与高清正射 GeoTIFF。', 'Scope note: Copernicus GLO-30 is a 30m DSM and Sentinel-2 is 10m optical imagery for rapid regional startup. Upload surveyed bare-earth DTM / high-res ortho GeoTIFFs in P06 for high-precision flood modeling.')"
      style="margin-bottom: 12px;"
    />

    <ElForm label-position="top" size="small">
      <div class="gis-grid">
        <ElFormItem :label="t('西经 West (°E)', 'West (°E)')">
          <ElInput v-model="west" data-testid="p01-gis-west" />
        </ElFormItem>
        <ElFormItem :label="t('南纬 South (°N)', 'South (°N)')">
          <ElInput v-model="south" data-testid="p01-gis-south" />
        </ElFormItem>
        <ElFormItem :label="t('东经 East (°E)', 'East (°E)')">
          <ElInput v-model="east" data-testid="p01-gis-east" />
        </ElFormItem>
        <ElFormItem :label="t('北纬 North (°N)', 'North (°N)')">
          <ElInput v-model="north" data-testid="p01-gis-north" />
        </ElFormItem>
        <ElFormItem :label="t('起始日期', 'Start date')">
          <ElDatePicker v-model="startDate" type="date" value-format="YYYY-MM-DD" style="width: 100%;" />
        </ElFormItem>
        <ElFormItem :label="t('结束日期', 'End date')">
          <ElDatePicker v-model="endDate" type="date" value-format="YYYY-MM-DD" style="width: 100%;" />
        </ElFormItem>
        <ElFormItem :label="t('最大云量 (%)', 'Max cloud (%)')">
          <ElInputNumber v-model="maxCloudCover" :min="0" :max="100" style="width: 100%;" />
        </ElFormItem>
        <ElFormItem :label="t('高程基准', 'Vertical datum')">
          <ElSelect v-model="verticalDatum" style="width: 100%;">
            <ElOption value="EGM2008" label="EGM2008（推荐）" />
            <ElOption value="WGS84-ELLIPSOID" label="WGS84 椭球高" />
          </ElSelect>
        </ElFormItem>
      </div>

      <div class="case-row" style="gap: 14px; margin: 4px 0 8px;">
        <ElCheckbox v-model="fetchDem">{{ t('获取地形高程 (DEM)', 'Fetch DEM') }}</ElCheckbox>
        <ElCheckbox v-model="fetchSentinel2">{{ t('获取卫星影像 (Sentinel-2)', 'Fetch Sentinel-2') }}</ElCheckbox>
      </div>

      <ElCollapse v-model="advancedOpen" style="margin-bottom: 10px;">
        <ElCollapseItem name="advanced" :title="t('高级选项（自定义保存文件编号与版本）', 'Advanced (custom saved file IDs & versions)')">
          <div class="gis-grid">
            <ElFormItem :label="t('地形文件编号 / 版本', 'DEM File ID / Version')">
              <div class="case-row" style="gap: 6px; width: 100%;">
                <ElInput v-model="demAssetId" :disabled="!fetchDem" style="flex: 1;" data-testid="p01-gis-dem-id" />
                <ElInput v-model="demVersion" :disabled="!fetchDem" style="width: 68px;" />
              </div>
            </ElFormItem>
            <ElFormItem :label="t('卫星影像文件编号 / 版本', 'Imagery File ID / Version')">
              <div class="case-row" style="gap: 6px; width: 100%;">
                <ElInput v-model="imageryAssetId" :disabled="!fetchSentinel2" style="flex: 1;" data-testid="p01-gis-img-id" />
                <ElInput v-model="imageryVersion" :disabled="!fetchSentinel2" style="width: 68px;" />
              </div>
            </ElFormItem>
          </div>
        </ElCollapseItem>
      </ElCollapse>

      <div class="case-row" style="gap: 8px; margin-top: 4px;">
        <ElButton
          :disabled="!canManage"
          :loading="searching"
          data-testid="p01-gis-search"
          @click="runSearch"
        >
          {{ t('检索候选数据', 'Search Copernicus candidates') }}
        </ElButton>
        <ElButton
          type="primary"
          :disabled="!canManage"
          :loading="fetching"
          data-testid="p01-gis-fetch"
          @click="runFetch"
        >
          {{ t('拉取并登记为本工程受控资产', 'Fetch & register as project assets') }}
        </ElButton>
        <ElButton text @click="fillExtentFromProject">
          {{ t('重置为当前工程范围', 'Reset to project extent') }}
        </ElButton>
      </div>
    </ElForm>

    <ElAlert v-if="searchError" type="error" :closable="false" :title="searchError" style="margin-top: 12px;" />
    <ElAlert v-if="fetchError" type="error" :closable="false" :title="fetchError" style="margin-top: 12px;" />

    <div v-if="searchResult" class="gis-result-box" data-testid="p01-gis-search-result">
      <p class="case-caption">
        <strong>{{ t('地形瓦片', 'Terrain tiles') }} {{ searchResult.demCandidate.tileNames?.length ?? 1 }}</strong>
        <code v-for="tile in searchResult.demCandidate.tileNames ?? [searchResult.demCandidate.tileName]" :key="String(tile)"> {{ tile }} </code> ·
        {{ searchResult.demCandidate.product }} ({{ searchResult.demCandidate.verticalDatum }})
      </p>
      <ElAlert v-if="searchResult.warning" type="warning" :closable="false" :title="searchResult.warning" style="margin: 8px 0;" />
      <ElTable
        v-if="searchResult.sentinel2Candidates.length"
        :data="searchResult.sentinel2Candidates"
        size="small"
        style="margin-top: 8px;"
      >
        <ElTableColumn prop="id" :label="t('Sentinel-2 景编号', 'Scene ID')" min-width="260" show-overflow-tooltip />
        <ElTableColumn prop="datetime" :label="t('成像时间 (UTC)', 'Acquired')" min-width="160" />
        <ElTableColumn prop="cloudCover" :label="t('云量 (%)', 'Cloud %')" width="96" />
        <ElTableColumn prop="platform" :label="t('卫星', 'Platform')" width="110" />
      </ElTable>
    </div>

    <div v-if="fetchResult" class="gis-result-box" data-testid="p01-gis-fetch-result">
      <ElAlert
        type="success"
        :closable="false"
        :title="t(`拉取任务 ${fetchResult.jobId} 已完成并登记至当前工程受控资产库`, `Fetch job ${fetchResult.jobId} completed and registered`)"
      />
      <ul class="summary-list">
        <li v-if="fetchResult.demAsset && fetchResult.demSummary">
          <strong>DEM：</strong>
          <code>{{ fetchResult.demAsset.assetId }}@{{ fetchResult.demAsset.version }}</code> ·
          <template v-if="fetchResult.demSummary.tileNames?.length">
            {{ t('已拼接', 'Mosaic complete') }} {{ fetchResult.demSummary.tileNames.length }} {{ t('幅', 'tiles') }} ·
          </template>
          {{ fetchResult.demSummary.heightEncoding === 'int32-le-cm' ? 32 : 16 }} {{ t('位有符号整数（厘米）', 'bit signed (cm)') }} ·
          {{ fetchResult.demSummary.columns }}×{{ fetchResult.demSummary.rows }} ·
          {{ fetchResult.demSummary.verticalDatum }} (N={{ fetchResult.demSummary.geoidOffsetM }} m) ·
          {{ t('原高程', 'Native') }} {{ fetchResult.demSummary.nativeRangeM.join(' ~ ') }} m ·
          {{ fetchResult.demSummary.credit }}
        </li>
        <li v-if="fetchResult.imageryAsset && fetchResult.imagerySummary">
          <strong>{{ t('影像：', 'Imagery:') }}</strong>
          <code>{{ fetchResult.imageryAsset.assetId }}@{{ fetchResult.imageryAsset.version }}</code> ·
          {{ fetchResult.imagerySummary.outputWidth }}×{{ fetchResult.imagerySummary.outputHeight }} px ·
          {{ Math.round(fetchResult.imagerySummary.pngBytes / 1024) }} KB ·
          {{ fetchResult.imagerySummary.credit }}
        </li>
      </ul>
      <div class="case-row" style="margin-top: 8px;">
        <RouterLink class="el-button el-button--primary el-button--small" :to="{ name: 'P16' }">
          {{ t('前往 P16 场景装配加载新图层', 'Open P16 Scene Studio to mount layers') }}
        </RouterLink>
      </div>
    </div>
  </ElCard>
</template>

<style scoped>
.gis-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 8px 12px;
}
.gis-result-box {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--el-border-color-lighter);
}
.summary-list {
  margin: 8px 0 0;
  padding-left: 18px;
  font-size: 13px;
  line-height: 1.7;
}
</style>
