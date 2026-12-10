<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElButton, ElDialog, ElMessage, ElTable, ElTableColumn, ElTag } from 'element-plus'
import { useWorkspaceStore } from '../stores/workspace'
import {
  TEMPLATE_SPECS,
  buildBlueprintJson,
  buildDictionaryJson,
  buildGisSceneJson,
  buildPlansCsv,
  buildPlansJson,
  buildRegistryCsv,
  buildRegistryXlsxBytes,
  buildTelemetryCsv,
  buildTelemetryNdjson,
  triggerFileDownload,
  type TemplateCategory,
  type TemplateContext,
} from '../utils/dataTemplates'

const props = defineProps<{
  category: TemplateCategory
  context?: TemplateContext
}>()

const workspace = useWorkspaceStore()
const dialogOpen = ref(false)
const spec = computed(() => TEMPLATE_SPECS[props.category])
const mergedContext = computed<TemplateContext>(() => ({
  projectId: workspace.currentProjectId,
  originLon: workspace.activeProject?.spatial.originLon,
  originLat: workspace.activeProject?.spatial.originLat,
  localCrs: workspace.activeProject?.spatial.localCrs,
  ...props.context,
}))

function download(kind: string) {
  const ctx = mergedContext.value
  const tag = ctx.projectId || 'is3'
  if (kind === 'registry-csv') {
    triggerFileDownload(buildRegistryCsv(ctx), `is3-registry-template-${tag}.csv`, 'text/csv;charset=utf-8')
  } else if (kind === 'registry-xlsx') {
    triggerFileDownload(
      buildRegistryXlsxBytes(ctx),
      `is3-registry-template-${tag}.xlsx`,
      'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
    )
  } else if (kind === 'dict-general') {
    triggerFileDownload(buildDictionaryJson('general'), `is3-dict-general-${tag}.json`, 'application/json;charset=utf-8')
  } else if (kind === 'dict-timeseries') {
    triggerFileDownload(buildDictionaryJson('timeseries'), `is3-dict-timeseries-${tag}.json`, 'application/json;charset=utf-8')
  } else if (kind === 'dict-low-lying') {
    triggerFileDownload(buildDictionaryJson('low_lying_point'), `is3-dict-low_lying_point-${tag}.json`, 'application/json;charset=utf-8')
  } else if (kind === 'dict-resilience') {
    triggerFileDownload(buildDictionaryJson('building_resilience_valuation'), `is3-dict-building_resilience_valuation-${tag}.json`, 'application/json;charset=utf-8')
  } else if (kind === 'gis-scene') {
    triggerFileDownload(buildGisSceneJson(ctx), `is3-gis-scene-${tag}.json`, 'application/json;charset=utf-8')
  } else if (kind === 'telemetry-ndjson') {
    triggerFileDownload(buildTelemetryNdjson(ctx), `is3-telemetry-${tag}.ndjson`, 'application/x-ndjson;charset=utf-8')
  } else if (kind === 'telemetry-csv') {
    triggerFileDownload(buildTelemetryCsv(), `is3-telemetry-${tag}.csv`, 'text/csv;charset=utf-8')
  } else if (kind === 'plan-json') {
    triggerFileDownload(buildPlansJson(ctx), `is3-plans-${tag}.json`, 'application/json;charset=utf-8')
  } else if (kind === 'plan-csv') {
    triggerFileDownload(buildPlansCsv(ctx), `is3-plans-${tag}.csv`, 'text/csv;charset=utf-8')
  } else if (kind === 'blueprint-json') {
    triggerFileDownload(buildBlueprintJson(ctx), `is3-blueprint-${tag}.json`, 'application/json;charset=utf-8')
  }
  ElMessage.success(workspace.t('标准模板已开始下载', 'Template download started'))
}
</script>

<template>
  <div class="template-bar" :data-testid="`template-bar-${category}`">
    <template v-if="category === 'registry'">
      <ElButton size="small" data-testid="tpl-registry-csv" @click="download('registry-csv')">
        {{ workspace.t('下载 CSV 模板', 'CSV Template') }}
      </ElButton>
      <ElButton size="small" data-testid="tpl-registry-xlsx" @click="download('registry-xlsx')">
        {{ workspace.t('下载 XLSX 模板 (5行表头)', 'XLSX Template (5-row)') }}
      </ElButton>
    </template>

    <template v-else-if="category === 'dictionary'">
      <ElButton size="small" data-testid="tpl-dict-general" @click="download('dict-general')">
        {{ workspace.t('下载常规字典 JSON', 'General Dict JSON') }}
      </ElButton>
      <ElButton size="small" data-testid="tpl-dict-ts" @click="download('dict-timeseries')">
        {{ workspace.t('下载时序字典 JSON', 'Timeseries Dict JSON') }}
      </ElButton>
      <ElButton size="small" data-testid="tpl-dict-low-lying" @click="download('dict-low-lying')">
        {{ workspace.t('防汛低洼点模板', 'low_lying_point') }}
      </ElButton>
      <ElButton size="small" data-testid="tpl-dict-resilience" @click="download('dict-resilience')">
        {{ workspace.t('建筑抗震韧性模板', 'building_resilience_valuation') }}
      </ElButton>
    </template>

    <template v-else-if="category === 'asset'">
      <ElButton size="small" data-testid="tpl-gis-scene" @click="download('gis-scene')">
        {{ workspace.t('下载 GIS-SCENE 模板', 'GIS-SCENE JSON') }}
      </ElButton>
    </template>

    <template v-else-if="category === 'telemetry'">
      <ElButton size="small" data-testid="tpl-telemetry-ndjson" @click="download('telemetry-ndjson')">
        {{ workspace.t('下载 NDJSON 模板', 'NDJSON Template') }}
      </ElButton>
      <ElButton size="small" data-testid="tpl-telemetry-csv" @click="download('telemetry-csv')">
        {{ workspace.t('下载 CSV 模板', 'CSV Template') }}
      </ElButton>
    </template>

    <template v-else-if="category === 'plan'">
      <ElButton size="small" data-testid="tpl-plan-json" @click="download('plan-json')">
        {{ workspace.t('下载预案 JSON 模板', 'Plan JSON Template') }}
      </ElButton>
      <ElButton size="small" data-testid="tpl-plan-csv" @click="download('plan-csv')">
        {{ workspace.t('下载预案 CSV 模板', 'Plan CSV Template') }}
      </ElButton>
    </template>

    <template v-else-if="category === 'blueprint'">
      <ElButton size="small" data-testid="tpl-blueprint-json" @click="download('blueprint-json')">
        {{ workspace.t('下载蓝图 JSON 模板', 'Blueprint JSON') }}
      </ElButton>
    </template>

    <ElButton size="small" plain data-testid="tpl-spec-btn" @click="dialogOpen = true">
      {{ workspace.t('格式与字段说明', 'Format & Fields') }}
    </ElButton>

    <ElDialog
      v-model="dialogOpen"
      :title="workspace.t(spec.titleZh, spec.titleEn)"
      width="720px"
      append-to-body
      destroy-on-close
    >
      <p class="tpl-summary">{{ workspace.t(spec.summaryZh, spec.summaryEn) }}</p>
      <ElTable :data="spec.fields" size="small" border>
        <ElTableColumn prop="field" :label="workspace.t('字段 / 列名', 'Field / Column')" min-width="150" />
        <ElTableColumn prop="type" :label="workspace.t('类型', 'Type')" width="95" />
        <ElTableColumn :label="workspace.t('必填', 'Required')" width="78">
          <template #default="{ row }">
            <ElTag size="small" :type="row.required ? 'danger' : 'info'">
              {{ row.required ? workspace.t('必填', 'Yes') : workspace.t('可选', 'No') }}
            </ElTag>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="workspace.t('填报规则与约束', 'Rules & Constraints')" min-width="200">
          <template #default="{ row }">{{ workspace.t(row.ruleZh, row.ruleEn) }}</template>
        </ElTableColumn>
        <ElTableColumn prop="example" :label="workspace.t('示例值', 'Example')" min-width="130" />
      </ElTable>
      <template #footer>
        <ElButton type="primary" @click="dialogOpen = false">{{ workspace.t('知道了', 'Close') }}</ElButton>
      </template>
    </ElDialog>
  </div>
</template>

<style scoped>
.template-bar {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.tpl-summary {
  margin: 0 0 12px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--el-text-color-regular);
}
</style>
