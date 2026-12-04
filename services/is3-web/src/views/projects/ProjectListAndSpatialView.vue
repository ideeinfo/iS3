<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, ref, watch } from 'vue'
import { ElDrawer, ElForm, ElFormItem, ElMessage, type FormInstance } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import ProjectMembers from './ProjectMembers.vue'
import ProjectSetupEditor from './ProjectSetupEditor.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { useWorkbench } from '../../workbench/context'
import { useClientList } from '../../workbench/useClientList'
import { assetCatalog, assetLabel, type FileMeta, type ListedObject } from './projectCatalog'

type CreateProjectBody = components['schemas']['CreateProjectRequest']
type ProjectSummary = components['schemas']['ProjectSummary']

const { api, auth, sessionKey, project, t } = useWorkbench()
const current = computed(() => project.activeProject)
const selected = computed(() => current.value?.spatial)
const catalog = ref<ListedObject[]>([])
const files = ref<FileMeta[]>([])
const objectsList = useClientList(catalog, {
  text: row => [row.objectId, row.name, row.kind, row.parentId],
  sortFields: {
    objectId: row => row.objectId,
    name: row => row.name,
    kind: row => row.kind,
    parentId: row => row.parentId,
  },
})
const fileList = useClientList(files, {
  text: row => [row.assetId, row.version, assetLabel(row), row.sha256],
  sortFields: {
    assetId: row => row.assetId,
    filename: assetLabel,
    byteSize: row => row.byteSize,
  },
})
const { query: objectsQuery, page: objectsPage, pageSize: objectsPageSize, total: objectsTotal, items } = objectsList
const { query: assetsQuery, page: assetsPage, pageSize: assetsPageSize, total: assetsTotal, items: assetRows } = fileList
const objectsUnavailable = ref(false)
const objectsLoading = ref(false)
const assetState = ref<'idle' | 'loading' | 'ready' | 'forbidden' | 'unavailable'>('idle')
const assetReload = ref(0)
const drawer = ref(false)
const point = ref({ lon: '', lat: '' })
const form = ref<FormInstance>()
const verified = ref(false)
const mode = ref<'cards' | 'table'>('table')
const modeOptions = computed(() => [{ label: t('表格视图', 'Table view'), value: 'table' }, { label: t('卡片视图', 'Card view'), value: 'cards' }])
const canRead = computed(() => auth.session?.allowedRoles.includes('viewer') || auth.session?.role === 'viewer')
const canReadAssets = computed(() => auth.session?.role === 'integrator')
const canCreateProject = computed(() => auth.session?.role === 'integrator' || auth.session?.role === 'data')

const membersOpen = ref(false)
const createOpen = ref(false)
const createFormRef = ref<FormInstance>()
const creating = ref(false)
const createError = ref('')
const createdProject = ref<ProjectSummary>()
const newProject = ref({
  projectId: '',
  name: '',
  nameEn: '',
  caseId: '',
  originLon: '',
  originLat: '',
  localCrs: '',
  verticalDatum: '',
  cellSizeM: '',
})

const enu = computed(() => {
  const origin = selected.value
  if (!verified.value || !origin) return undefined
  const rad = Math.PI / 180
  const xyz = (lon: number, lat: number) => {
    const longitude = lon * rad
    const latitude = lat * rad
    const sinLatitude = Math.sin(latitude)
    const radius = 6378137 / Math.sqrt(1 - 0.0066943799901413165 * sinLatitude ** 2)
    return [radius * Math.cos(latitude) * Math.cos(longitude), radius * Math.cos(latitude) * Math.sin(longitude),
      radius * (1 - 0.0066943799901413165) * sinLatitude]
  }
  const [x, y, z] = xyz(Number(point.value.lon), Number(point.value.lat))
  const [x0, y0, z0] = xyz(origin.originLon, origin.originLat)
  const lon = origin.originLon * rad
  const lat = origin.originLat * rad
  const e = -Math.sin(lon) * (x - x0) + Math.cos(lon) * (y - y0)
  const n = -Math.sin(lat) * (Math.cos(lon) * (x - x0) + Math.sin(lon) * (y - y0)) + Math.cos(lat) * (z - z0)
  return { e: e.toFixed(2), n: n.toFixed(2) }
})

watch(sessionKey, async (session, _, onCleanup) => {
  const request = new AbortController()
  onCleanup(() => request.abort())
  objectsUnavailable.value = false
  catalog.value = []
  objectsLoading.value = Boolean(session && canRead.value)
  if (!objectsLoading.value) return
  try {
    const objects = await api.json<ListedObject[]>('/objects', { signal: request.signal })
    if (!request.signal.aborted) catalog.value = objects
  } catch {
    if (!request.signal.aborted) objectsUnavailable.value = true
  } finally {
    if (!request.signal.aborted) objectsLoading.value = false
  }
}, { immediate: true })

watch([sessionKey, assetReload], async ([session], [previousSession], onCleanup) => {
  const request = new AbortController()
  onCleanup(() => request.abort())
  files.value = []
  if (session !== previousSession) fileList.reset()
  assetState.value = 'idle'
  if (!session || !canReadAssets.value) return
  assetState.value = 'loading'
  try {
    const assets = await assetCatalog(api, request.signal)
    if (request.signal.aborted) return
    files.value = assets
    assetState.value = 'ready'
  } catch (error) {
    if (request.signal.aborted) return
    assetState.value = error instanceof PlatformError && error.status === 403 ? 'forbidden' : 'unavailable'
  }
}, { immediate: true })

function coordinateRule(limit: number) {
  return (_: unknown, value: string, done: (error?: Error) => void) => {
    if (value.trim() && Number.isFinite(Number(value)) && Math.abs(Number(value)) <= limit) done()
    else done(new Error(t(`请填写 -${limit} 至 ${limit} 的坐标值`, `Enter a coordinate from -${limit} to ${limit}`)))
  }
}
function projectIdRule(_: unknown, value: string, done: (error?: Error) => void) {
  if (/^[A-Z0-9][A-Z0-9_-]{2,31}$/.test(value.trim())) done()
  else done(new Error(t('需为 3～32 位大写字母、数字、短横线或下划线（如 PRJ-METRO-01）', 'Use 3-32 uppercase letters, digits, - or _')))
}
function openCheck() {
  if (!selected.value) return
  point.value = { lon: String(selected.value.originLon), lat: String(selected.value.originLat) }
  verified.value = false
  drawer.value = true
}
function openCreate() {
  createError.value = ''
  createdProject.value = undefined
  newProject.value.caseId = ''
  newProject.value.localCrs = ''
  newProject.value.verticalDatum = ''
  createFormRef.value?.clearValidate()
  createOpen.value = true
}
async function verify() {
  verified.value = await form.value?.validate().catch(() => false) ?? false
}
async function submitCreateProject() {
  if (!canCreateProject.value || creating.value) return
  const valid = await createFormRef.value?.validate().catch(() => false)
  if (!valid) return
  creating.value = true
  createError.value = ''
  try {
    const cellVal = newProject.value.cellSizeM.trim()
    const body: CreateProjectBody = {
      projectId: newProject.value.projectId.trim().toUpperCase(),
      name: newProject.value.name.trim(),
      nameEn: newProject.value.nameEn.trim() || newProject.value.name.trim(),
      caseId: newProject.value.caseId.trim(),
      originLon: Number(newProject.value.originLon),
      originLat: Number(newProject.value.originLat),
      localCrs: newProject.value.localCrs.trim(),
      verticalDatum: newProject.value.verticalDatum.trim(),
      cellSizeM: cellVal ? Number(cellVal) : null,
      defaultView: { center: [0, 0, 20], zoom: 16 },
    }
    const created = await api.json<ProjectSummary>('/projects', { method: 'POST', body })
    createdProject.value = created
    await auth.restore(true)
    await project.loadProjects()
    ElMessage.success(t(`工程项目 ${created.projectId} 已创建并初始化根区域`, `Project ${created.projectId} created`))
  } catch (error) {
    createError.value = error instanceof PlatformError ? `${error.code} · ${error.message}` : t('创建项目失败，请重试。', 'Failed to create project.')
  } finally {
    creating.value = false
  }
}
async function switchToCreated() {
  if (!createdProject.value) return
  await auth.switchContext({ projectId: String(createdProject.value.projectId) })
  createOpen.value = false
}
</script>

<template>
  <article class="case-page" data-testid="p01-page">
    <Teleport defer to="#is3-page-actions">
      <ElButton type="primary" size="small" :disabled="!canCreateProject" data-testid="p01-create-project" @click="openCreate">
        {{ t('+ 新建工程项目', '+ New project') }}
      </ElButton>
      <ElButton size="small" :disabled="!canCreateProject" :aria-expanded="membersOpen" data-testid="p01-members" @click="membersOpen = !membersOpen">{{ t('工程成员', 'Project members') }}</ElButton>
      <ElSegmented v-model="mode" :options="modeOptions" size="small" :aria-label="t('对象视图', 'Object view')" />
    </Teleport>
    <RoleActionGuard
      :required-roles="['integrator', 'data']"
      action-label-zh="新建工程项目与配置空间基准"
      action-label-en="creating projects and spatial references"
    />
    <ProjectMembers v-if="membersOpen && canCreateProject" :key="sessionKey" />
    <ElCard v-if="current" shadow="never" class="selected-project" data-testid="p01-current-project">
      <div class="case-row current-project">
        <div>
          <div class="case-row">
            <strong>{{ t(current.name, current.nameEn) }}</strong>
            <ElTag type="success" size="small">{{ current.projectId }}</ElTag>
            <ElTag size="small" effect="plain">{{ current.caseId }}</ElTag>
          </div>
          <p class="case-caption">{{ current.spatial.originLon.toFixed(4) }}° E, {{ current.spatial.originLat.toFixed(4) }}° N</p>
        </div>
        <div class="case-row spatial-links" :aria-label="t('当前项目空间预览', 'Current project spatial views')">
          <RouterLink class="el-button" :to="{ name: 'P17', query: { view: 'model' } }">{{ t('查看原模型', 'Open source model') }}</RouterLink>
          <RouterLink class="el-button" :to="{ name: 'P17', query: { view: 'map' } }">{{ t('查看正射地图', 'Open orthophoto') }}</RouterLink>
          <RouterLink class="el-button" :to="{ name: 'P17', query: { view: 'terrain' } }">{{ t('查看地形', 'Open terrain') }}</RouterLink>
        </div>
      </div>
    </ElCard>
    <ProjectSetupEditor :key="sessionKey" :manage="canCreateProject" />
    <div class="case-split project-detail">
      <div class="case-stack">
        <ElCard shadow="never" v-loading="objectsLoading">
          <template #header><div class="case-row"><h2>{{ t('当前项目工程对象目录', 'Current project objects') }}</h2>
            <ElTag size="small" effect="plain">{{ catalog.length }}</ElTag></div></template>
          <ElAlert v-if="objectsUnavailable" type="warning" :closable="false"
            :title="t('暂时无法读取项目对象。', 'Project objects are temporarily unavailable.')" />
          <ElInput v-model="objectsQuery" class="is3-list-search" clearable :placeholder="t('搜索项目对象', 'Search project objects')"
            :aria-label="t('搜索项目对象', 'Search project objects')" data-testid="p01-object-search" />
          <div v-if="mode === 'cards'" class="project-summaries" data-testid="p01-objects">
            <ElCard v-for="item in items" :key="String(item.objectId)" shadow="never">
              <strong>{{ item.name }}</strong><p><code>{{ item.objectId }}</code> · {{ item.parentId ?? '—' }}</p>
            </ElCard>
            <ElEmpty v-if="!objectsTotal" :image-size="42" :description="t('没有匹配的项目对象。', 'No matching project objects.')" />
          </div>
          <ViewportTable v-else :data="items" row-key="objectId" data-testid="p01-objects"
           :empty-text="t('没有匹配的项目对象。', 'No matching project objects.')" @sort-change="objectsList.sortBy">
            <ElTableColumn prop="objectId" sortable="custom" :label="t('对象编码', 'Object ID')" min-width="106" />
            <ElTableColumn prop="name" sortable="custom" :label="t('对象名称', 'Name')" min-width="150" />
            <ElTableColumn prop="kind" sortable="custom" :label="t('类别', 'Type')" min-width="95" />
            <ElTableColumn prop="parentId" sortable="custom" :label="t('上级对象', 'Parent')" min-width="92" />
          </ViewportTable>
          <ElPagination v-model:current-page="objectsPage" v-model:page-size="objectsPageSize" :total="objectsTotal"
            :page-sizes="[10, 20, 50]" :pager-count="5" layout="total, sizes, prev, pager, next" small
            class="is3-list-pagination" data-testid="p01-object-pagination" />
        </ElCard>
        <ElCard shadow="never">
          <template #header><div class="case-row">
            <h2>{{ t('项目受控数据资产', 'Controlled project assets') }}</h2>
            <ElTag size="small" :type="assetState === 'ready' ? 'primary' : 'info'" data-testid="p01-assets">
              {{ assetState === 'ready' ? files.length : t('未读取', 'Not loaded') }}
            </ElTag>
          </div></template>
          <p v-if="!canReadAssets" class="case-caption">
            {{ t('受控资产目录可由系统集成师读取。', 'Systems integrators can read the controlled asset directory.') }}
          </p>
          <p v-else-if="assetState === 'loading'" class="case-caption" role="status">
            {{ t('正在读取受控资产目录…', 'Loading the controlled asset directory…') }}
          </p>
          <ElAlert v-else-if="assetState === 'forbidden'" type="warning" :closable="false"
            :title="t('当前会话无权读取此项目的受控资产目录。', 'The current session cannot read this project’s controlled asset directory.')" />
          <ElAlert v-else-if="assetState === 'unavailable'" type="warning" :closable="false"
            :title="t('暂时无法读取受控资产目录，请重试。', 'The controlled asset directory could not be read. Please try again.')">
            <ElButton size="small" data-testid="p01-asset-retry" @click="assetReload++">{{ t('重试', 'Retry') }}</ElButton>
          </ElAlert>
          <p v-else-if="assetState === 'ready' && !files.length" class="case-caption" role="status">
            {{ t('当前项目暂无已登记的受控资产，可前往「数据与资产」上传登记。', 'This project has no registered controlled assets yet.') }}
          </p>
          <template v-else-if="assetState === 'ready'">
            <ElInput v-model="assetsQuery" class="is3-list-search" clearable :placeholder="t('搜索受控资产', 'Search controlled assets')"
              :aria-label="t('搜索受控资产', 'Search controlled assets')" data-testid="p01-asset-search" />
            <ViewportTable :data="assetRows" @sort-change="fileList.sortBy"
              :empty-text="t('没有匹配的受控资产。', 'No matching controlled assets.')">
              <ElTableColumn prop="assetId" sortable="custom" :label="t('资产标识', 'Asset ID')" min-width="110" />
              <ElTableColumn prop="filename" sortable="custom" :label="t('文件名', 'Filename')" min-width="150">
                <template #default="{ row }">{{ assetLabel(row) }}</template>
              </ElTableColumn>
              <ElTableColumn prop="byteSize" sortable="custom" :label="t('字节数', 'Bytes')" min-width="84" />
              <ElTableColumn prop="sha256" label="SHA-256" min-width="120" show-overflow-tooltip />
            </ViewportTable>
            <ElPagination v-model:current-page="assetsPage" v-model:page-size="assetsPageSize" :total="assetsTotal"
              :page-sizes="[10, 20, 50]" :pager-count="5" layout="total, sizes, prev, pager, next" small
              class="is3-list-pagination" data-testid="p01-asset-pagination" />
          </template>
        </ElCard>
      </div>
      <ElCard shadow="never">
        <template #header><h2>{{ t('空间坐标基准详情', 'Spatial reference details') }}</h2></template>
        <ElDescriptions v-if="selected" :column="1" size="small">
          <ElDescriptionsItem :label="t('项目标识', 'Project ID')">{{ project.currentProjectId }}</ElDescriptionsItem>
          <ElDescriptionsItem :label="t('WGS84 原点', 'WGS84 origin')">
            <span data-testid="p01-origin">{{ selected.originLon.toFixed(4) }}° E · {{ selected.originLat.toFixed(4) }}° N</span>
          </ElDescriptionsItem>
          <ElDescriptionsItem :label="t('局部坐标系', 'Local reference')">{{ selected.localCrs }}</ElDescriptionsItem>
          <ElDescriptionsItem :label="t('高程基准', 'Vertical datum')">{{ selected.verticalDatum }}</ElDescriptionsItem>
        </ElDescriptions>
        <div class="case-row" style="margin-top: 10px;">
          <ElButton data-testid="p01-check" :disabled="!selected" @click="openCheck">{{ t('检查项目坐标', 'Check project coordinates') }}</ElButton>
          <ElButton type="primary" plain :disabled="!canCreateProject" @click="openCreate">{{ t('新建工程项目', 'New project') }}</ElButton>
        </div>
      </ElCard>
    </div>

    <ElDrawer v-model="drawer" :title="t('项目坐标预检', 'Project coordinates check')" size="min(420px, 95vw)">
      <ElForm ref="form" :model="point" label-position="top" @submit.prevent="verify">
        <ElFormItem prop="lon" :label="t('经度', 'Longitude')" :rules="[{ validator: coordinateRule(180) }]">
          <ElInput v-model="point.lon" data-testid="p01-longitude" inputmode="decimal" @input="verified = false" />
        </ElFormItem>
        <ElFormItem prop="lat" :label="t('纬度', 'Latitude')" :rules="[{ validator: coordinateRule(90) }]">
          <ElInput v-model="point.lat" data-testid="p01-latitude" inputmode="decimal" @input="verified = false" />
        </ElFormItem>
        <ElButton type="primary" native-type="submit" data-testid="p01-validate">{{ t('核对坐标', 'Validate coordinates') }}</ElButton>
      </ElForm>
      <ElAlert v-if="enu" :title="t('经纬度符合范围。', 'Longitude and latitude are within range.')" type="success" :closable="false">
        <p>E {{ enu.e }} m · N {{ enu.n }} m</p>
      </ElAlert>
    </ElDrawer>

    <ElDrawer v-model="createOpen" :title="t('新建工程项目与空间基准', 'Create Engineering Project')" size="min(500px, 95vw)">
      <ElForm ref="createFormRef" :model="newProject" label-position="top" @submit.prevent="submitCreateProject">
        <ElFormItem prop="projectId" :label="t('项目编号 (Project ID)', 'Project ID')" :rules="[{ required: true, validator: projectIdRule }]">
          <ElInput v-model.trim="newProject.projectId" placeholder="PRJ-TUNNEL-01" data-testid="p01-new-id" />
        </ElFormItem>
        <ElFormItem prop="name" :label="t('项目中文名称', 'Project name (ZH)')" :rules="[{ required: true, message: t('请填写中文名称', 'Required') }]">
          <ElInput v-model.trim="newProject.name" placeholder="城市综合管廊示范工程" data-testid="p01-new-name" />
        </ElFormItem>
        <ElFormItem prop="nameEn" :label="t('项目英文名称', 'Project name (EN)')">
          <ElInput v-model.trim="newProject.nameEn" placeholder="Urban Utility Tunnel Demo" data-testid="p01-new-name-en" />
        </ElFormItem>
        <ElFormItem prop="caseId" :label="t('业务标签', 'Business label')" :rules="[{ required: true, whitespace: true, message: t('请输入业务标签', 'Enter a business label') }]">
          <ElInput v-model.trim="newProject.caseId" maxlength="80" data-testid="p01-new-case" />
        </ElFormItem>
        <div class="case-row" style="gap: 10px;">
          <ElFormItem prop="originLon" :label="t('WGS84 原点经度 (°E)', 'Origin lon')" :rules="[{ validator: coordinateRule(180) }]" style="flex: 1;">
            <ElInput v-model.trim="newProject.originLon" data-testid="p01-new-lon" />
          </ElFormItem>
          <ElFormItem prop="originLat" :label="t('WGS84 原点纬度 (°N)', 'Origin lat')" :rules="[{ validator: coordinateRule(90) }]" style="flex: 1;">
            <ElInput v-model.trim="newProject.originLat" data-testid="p01-new-lat" />
          </ElFormItem>
        </div>
        <div class="case-row" style="gap: 10px;">
          <ElFormItem prop="localCrs" :rules="[{ required: true, whitespace: true, message: t('请输入局部坐标系', 'Enter a local coordinate system') }]" :label="t('局部坐标系 (Local CRS)', 'Local CRS')" style="flex: 1;">
            <ElInput v-model.trim="newProject.localCrs" data-testid="p01-new-crs" />
          </ElFormItem>
          <ElFormItem prop="verticalDatum" :rules="[{ required: true, whitespace: true, message: t('请输入高程基准', 'Enter a vertical datum') }]" :label="t('高程基准', 'Vertical datum')" style="flex: 1;">
            <ElInput v-model.trim="newProject.verticalDatum" data-testid="p01-new-datum" />
          </ElFormItem>
        </div>
        <ElFormItem prop="cellSizeM" :label="t('默认栅格分辨率 (m，可选)', 'Grid cell size (m, optional)')">
          <ElInput v-model.trim="newProject.cellSizeM" placeholder="5.0" />
        </ElFormItem>
        <ElAlert v-if="createError" :title="createError" type="error" show-icon :closable="false" style="margin-bottom: 12px;" />
        <ElAlert v-if="createdProject" type="success" show-icon :closable="false" style="margin-bottom: 12px;" data-testid="p01-created-alert"
          :title="t(`项目 ${createdProject.projectId} 创建成功，已自动初始化根区域 AREA-${createdProject.projectId}`, `Created ${createdProject.projectId}`)">
          <ElButton type="primary" size="small" style="margin-top: 6px;" data-testid="p01-switch-created" @click="switchToCreated">
            {{ t('立即切换至该项目', 'Switch to project now') }}
          </ElButton>
        </ElAlert>
        <div class="case-row">
          <ElButton @click="createOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
          <ElButton type="primary" native-type="submit" :loading="creating" data-testid="p01-new-submit">
            {{ t('创建项目', 'Create project') }}
          </ElButton>
        </div>
      </ElForm>
    </ElDrawer>
  </article>
</template>

<style scoped>
.project-summaries { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; }
.selected-project { border-color: var(--accent); background: var(--accent-soft); }
.current-project { justify-content: space-between; flex-wrap: wrap; gap: 12px; }
.current-project .case-caption { margin: 5px 0 0; }
.spatial-links { flex-wrap: wrap; }
.spatial-links .el-button + .el-button { margin-left: 0; }
.project-detail { grid-template-columns: minmax(0, 1.8fr) minmax(230px, 1fr); }
.project-detail h2 { margin: 0; font-size: 14px; }
@media (max-width: 760px) { .project-summaries, .project-detail { grid-template-columns: 1fr; } }
</style>
