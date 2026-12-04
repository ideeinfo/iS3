<script setup lang="ts">
import { computed } from 'vue'
import { geographicAssets } from './geographicScene'
import type { ShatinGeographyState } from '../../adapters/ShatinCesiumContext'
import { useWorkbench } from '../../workbench/context'

const props = defineProps<{ geography: ShatinGeographyState; ready: boolean; perspective?: 'local' | 'earth' | 'facility'; flight?: 'local' | 'earth' | 'facility' }>()
defineEmits<{ local: []; earth: []; retry: [] }>()
const { project, t } = useWorkbench()
const spatial = computed(() => geographicAssets(project.setup))
const placeName = computed(() => t(spatial.value?.viewpointZh || project.projectName, spatial.value?.viewpointEn || project.projectName))
const hasLocalLayers = computed(() => props.geography.basemap !== 'world' || props.geography.aerial || props.geography.terrain)
const attribution = computed(() => hasLocalLayers.value ? spatial.value?.attribution : undefined)
const creditUrl = computed(() => attribution.value?.url)
const creditLabel = computed(() => {
  if (attribution.value) return t(attribution.value.labelZh, attribution.value.labelEn)
  if (hasLocalLayers.value && spatial.value?.region) {
    const credits = new Set(spatial.value.region.imagery.map(item => item.credit))
    if (spatial.value.region.terrain && props.geography.terrain) credits.add(spatial.value.region.terrain.credit)
    return [...credits].join(' · ') || 'Natural Earth II'
  }
  return 'Natural Earth II'
})
</script>

<template>
  <div v-if="ready" class="scene-viewpoints" role="group" :aria-label="t('相机视点', 'Camera viewpoints')">
    <div class="scene-viewpoint-buttons">
      <ElButton size="small" :aria-pressed="perspective && perspective === 'local'" @click="$emit('local')">{{ t('回到' + placeName, 'Back to ' + placeName) }}</ElButton>
      <slot name="facility" />
      <ElButton size="small" :aria-pressed="perspective && perspective === 'earth'" @click="$emit('earth')">{{ t('地球全景', 'Earth overview') }}</ElButton>
    </div>
    <small v-if="flight" role="status">{{ flight === 'local' ? t('正在飞往' + placeName + '…', 'Flying to ' + placeName + '…')
      : flight === 'facility' ? t('正在定位设施…', 'Locating facility…') : t('正在拉远至地球全景…', 'Flying out to Earth overview…') }}</small>
    <small v-else class="scene-input-hint">{{ t('左键旋转 · 右键平移 · 滚轮缩放', 'Left-drag to orbit · Right-drag to pan · Scroll to zoom') }}</small>
  </div>
  <component v-if="geography.basemap" :is="creditUrl ? 'a' : 'span'" class="scene-credits" :data-basemap="geography.basemap"
    :href="creditUrl" :target="creditUrl ? '_blank' : undefined" :rel="creditUrl ? 'noopener noreferrer' : undefined">
    <img v-if="geography.logo" :src="geography.logo" alt="" />
    <span>{{ creditLabel }}</span>
  </component>
  <div v-if="ready && geography.status !== 'ready'" class="scene-context-status" role="status">
    {{ geography.status === 'loading' ? t('正在加载地理图层…', 'Loading geographic layers…')
      : geography.status === 'denied' ? t('当前会话无权读取地理图层。', 'This session cannot read the geographic layers.')
      : t('部分地理图层暂不可用。', 'Some geographic layers are unavailable.') }}
    <ElButton v-if="geography.status !== 'denied' && geography.status !== 'loading'" size="small" @click="$emit('retry')">{{ t('重试', 'Retry') }}</ElButton>
  </div>
</template>

<style scoped>
.scene-viewpoints, .scene-credits, .scene-context-status {
  position: absolute; z-index: 2; display: flex; align-items: center; gap: 5px;
  padding: 4px 6px; border: 1px solid var(--line); border-radius: 6px;
  background: color-mix(in srgb, var(--panel) 93%, transparent); color: var(--text);
}
.scene-viewpoints { inset-block-start: 10px; inset-inline-start: 50%; transform: translateX(-50%);
  display: grid; justify-items: center; width: max-content; max-width: calc(100% - 20px); }
.scene-viewpoint-buttons { display: flex; flex-wrap: wrap; justify-content: center; gap: 5px; }
.scene-viewpoint-buttons .el-button + .el-button { margin-left: 0; }
.scene-viewpoint-buttons .el-button[aria-pressed='true'] { border-color: var(--accent); color: var(--accent); }
.scene-input-hint { text-align: center; font-size: 11px; line-height: 1.35; }
.scene-credits {
  inset-block-end: 25px; inset-inline-start: 10px; max-width: calc(100% - 20px);
  font-size: 11px; text-decoration: none; flex-wrap: wrap;
}
.scene-credits img { height: 22px; width: auto; border-radius: 2px; }
.scene-credits span { min-width: 0; overflow-wrap: anywhere; }
.scene-context-status { inset-block-end: 63px; inset-inline-start: 50%; transform: translateX(-50%); }
@media (max-width: 1000px) {
  .scene-viewpoints { inset-block-start: auto; inset-block-end: 68px; }
  .scene-context-status { inset-block-end: 127px; width: max-content; max-width: calc(100% - 20px); }
}
@media (pointer: coarse) {
  .scene-input-hint { display: none; }
}
</style>
