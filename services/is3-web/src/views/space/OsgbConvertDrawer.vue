<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { ElAlert, ElButton, ElCollapse, ElCollapseItem, ElDrawer, ElForm, ElFormItem, ElInput, ElInputNumber, ElMessage, ElOption, ElSelect, ElTag } from 'element-plus'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import type { FileMeta } from '../projects/projectCatalog'
import { nextAssetVersion } from '../../utils/autoIdentifier'

type ConvertResponse = components['schemas']['ConvertOsgbAssetResponse']

const props = defineProps<{
  modelValue: boolean
  files: FileMeta[]
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'converted'): void
}>()

const { api, auth, t } = useWorkbench()
const canConvert = computed(() => auth.session?.role === 'project_admin')

const selectedKey = ref('')
const outputAssetId = ref('OSGB-3DTILES-01')
const outputVersion = ref('1')
const maxTiles = ref(12)
const converting = ref(false)
const errorMsg = ref('')
const result = ref<ConvertResponse>()
const advancedOpen = ref<string[]>([])

watch(selectedKey, key => {
  if (!key) return
  const [srcId] = key.split('@')
  if (srcId) {
    const clean = srcId.replace(/-OSGB$/i, '')
    outputAssetId.value = `${clean}-3DTILES`.slice(0, 32)
    outputVersion.value = nextAssetVersion(props.files, outputAssetId.value)
  }
})

const candidateAssets = computed(() => {
  const zips = props.files.filter(f =>
    (f.mediaType || '').includes('zip') || (f.fileName || '').toLowerCase().endsWith('.zip') || String(f.assetId).toUpperCase().includes('OSGB'),
  )
  return zips.length ? zips : props.files
})

async function runConvert() {
  if (!canConvert.value) return
  if (!selectedKey.value) {
    errorMsg.value = t('请先选择已上传的 OSGB ZIP 源资产', 'Select an uploaded OSGB ZIP source asset first')
    return
  }
  const [assetId, version] = selectedKey.value.split('@')
  if (!assetId || !version || !outputAssetId.value.trim() || !outputVersion.value.trim()) {
    errorMsg.value = t('请填写完整的目标 3D Tiles 资产编号与版本', 'Enter target 3D Tiles asset ID and version')
    return
  }
  converting.value = true
  errorMsg.value = ''
  result.value = undefined
  try {
    result.value = await api.json<ConvertResponse>('/assets/{assetId}/versions/{version}/convert-osgb', {
      method: 'POST',
      params: { assetId, version },
      body: {
        outputAssetId: outputAssetId.value.trim(),
        outputVersion: outputVersion.value.trim(),
        maxTiles: maxTiles.value,
      },
    })
    ElMessage.success(t('原生 OSGB 已成功转换为受控 3D Tiles 1.0 资产包', 'OSGB converted to controlled 3D Tiles 1.0 bundle'))
    emit('converted')
  } catch (err) {
    errorMsg.value = err instanceof Error ? err.message : t('OSGB 转换失败', 'OSGB conversion failed')
  } finally {
    converting.value = false
  }
}
</script>

<template>
  <ElDrawer
    :model-value="props.modelValue"
    :title="t('原生 OSGB → 3D Tiles 1.0 转换', 'Native OSGB → 3D Tiles 1.0 Conversion')"
    size="min(520px, 95vw)"
    @update:model-value="v => emit('update:modelValue', v)"
  >
    <div class="osgb-drawer" data-testid="p02-osgb-drawer">
      <ElAlert
        type="info"
        :closable="false"
        :title="t('开源转换引擎：Debian OpenSceneGraph (osgconv, OSGPL/LGPL-2.1) + iS3 3D Tiles 1.0 打包器。自动解析 metadata.xml（ENU / EPSG）并生成带精确 ECEF 变换矩阵的 tileset.json 与 .b3dm 瓦片，转换完毕临时盘自动归零。', 'Open-source engine: OpenSceneGraph (OSGPL/LGPL-2.1) + 3D Tiles 1.0 packer. Parses metadata.xml (ENU/EPSG) and registers controlled tileset.json + .b3dm assets with automatic scratch cleanup.')"
        style="margin-bottom: 14px;"
      />

      <ElForm label-position="top" size="small" @submit.prevent="runConvert">
        <ElFormItem :label="t('源 OSGB 压缩包资产（含 metadata.xml 与 .osgb）', 'Source OSGB ZIP Asset')">
          <ElSelect
            v-model="selectedKey"
            filterable
            style="width: 100%;"
            :placeholder="t('请选择已上传的 OSGB ZIP 资产', 'Select uploaded OSGB ZIP asset')"
            data-testid="p02-osgb-source"
          >
            <ElOption
              v-for="item in candidateAssets"
              :key="`${item.assetId}@${item.version}`"
              :value="`${item.assetId}@${item.version}`"
              :label="`${item.assetId}@${item.version} · ${item.fileName || item.mediaType}`"
            />
          </ElSelect>
        </ElFormItem>

        <p class="osgb-meta" style="margin-bottom: 10px;">
          {{ t('自动输出目标', 'Auto output') }}：<code>{{ outputAssetId }}</code> · <code>v{{ outputVersion }}</code>
        </p>

        <ElCollapse v-model="advancedOpen" style="margin-bottom: 12px;">
          <ElCollapseItem name="advanced" :title="t('高级选项（自定义输出编号与版本）', 'Advanced (custom output ID & version)')">
            <div class="osgb-row">
              <ElFormItem :label="t('目标 3D Tiles 编号', 'Target 3D Tiles ID')" style="flex: 1;">
                <ElInput v-model="outputAssetId" data-testid="p02-osgb-out-id" />
              </ElFormItem>
              <ElFormItem :label="t('版本', 'Version')" style="width: 90px;">
                <ElInput v-model="outputVersion" data-testid="p02-osgb-out-ver" />
              </ElFormItem>
            </div>
          </ElCollapseItem>
        </ElCollapse>

        <ElFormItem :label="t('最大转换 LOD 瓦片数（保护 384 MiB 容器预算）', 'Max LOD tiles (384 MiB container budget)')">
          <ElInputNumber v-model="maxTiles" :min="1" :max="48" />
        </ElFormItem>

        <div class="osgb-row">
          <ElButton
            type="primary"
            native-type="submit"
            :disabled="!canConvert"
            :loading="converting"
            data-testid="p02-osgb-submit"
          >
            {{ t('执行 OSGB → 3D Tiles 转换', 'Convert OSGB to 3D Tiles') }}
          </ElButton>
        </div>
      </ElForm>

      <ElAlert v-if="errorMsg" type="error" :closable="false" :title="errorMsg" style="margin-top: 12px;" />

      <div v-if="result" class="osgb-result" data-testid="p02-osgb-result">
        <ElAlert
          type="success"
          :closable="false"
          :title="t(`转换成功并已登记受控资产 ${result.derivedAsset.assetId}@${result.derivedAsset.version}`, `Converted and registered ${result.derivedAsset.assetId}@${result.derivedAsset.version}`)"
        />
        <div class="osgb-tags">
          <ElTag size="small" type="success">{{ result.convertedTileCount }} / {{ result.sourceOsgbCount }} 瓦片</ElTag>
          <ElTag size="small" type="info">{{ result.totalTriangles.toLocaleString() }} 三角面片</ElTag>
          <ElTag size="small" type="info">{{ result.elapsedMs }} ms · 峰值 {{ result.peakRssMb }} MiB</ElTag>
        </div>
        <p class="osgb-meta">
          <strong>SRS：</strong><code>{{ result.sourceSrs }}</code><br>
          <strong>WGS84 原点：</strong><code>{{ result.originLon }}°E, {{ result.originLat }}°N ({{ result.originHeightM }} m)</code><br>
          <strong>入口文件键：</strong><code>{{ result.tilesetEntryKey }}</code>（共 {{ result.entryCount }} 个受控瓦片文件）
        </p>
        <RouterLink class="el-button el-button--primary el-button--small" :to="{ name: 'P16' }">
          {{ t('前往 P16 场景装配加载此 3D Tiles', 'Open P16 Scene Studio to mount 3D Tiles') }}
        </RouterLink>
      </div>
    </div>
  </ElDrawer>
</template>

<style scoped>
.osgb-row {
  display: flex;
  gap: 10px;
  align-items: flex-end;
}
.osgb-result {
  margin-top: 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.osgb-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.osgb-meta {
  font-size: 12px;
  line-height: 1.7;
  margin: 0;
  color: var(--el-text-color-secondary);
}
</style>
