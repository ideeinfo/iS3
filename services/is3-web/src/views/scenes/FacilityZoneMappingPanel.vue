<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import type { SurveyedFacility } from './sceneProfiles'

type MappingState = components['schemas']['FacilityZoneMappingState']
const props = defineProps<{ facility: SurveyedFacility }>()
const { api, sessionKey, t } = useWorkbench()

const expanded = ref(false)
const state = ref<MappingState>()
const draft = ref<Record<string, string>>({})
const migrationBasis = ref('')
const loading = ref(false)
const saving = ref(false)
const saved = ref(false)
const error = ref('')

const scope = computed(() => JSON.stringify([sessionKey.value, props.facility.id, props.facility.replay?.assetId, props.facility.replay?.version]))
const rows = computed(() => (state.value?.mappings ?? []).map(item => ({
  ...item,
  selectedZoneObjectId: draft.value[item.sourceZoneId] ?? item.zoneObjectId ?? '',
})))
const valid = computed(() => {
  if (!state.value?.canPublish || !rows.value.length || loading.value || saving.value) return false
  const selected = rows.value.map(r => r.selectedZoneObjectId).filter(Boolean)
  return selected.length > 0 && new Set(selected).size === selected.length
})

async function load() {
  loading.value = true
  error.value = ''
  saved.value = false
  try {
    const res = await api.json<MappingState>('/scenes/facility-zone-mappings')
    state.value = res
    draft.value = Object.fromEntries(res.mappings.map(m => [m.sourceZoneId, m.zoneObjectId ?? '']))
    migrationBasis.value = res.migrationBasis ?? ''
  } catch (err) {
    error.value = err instanceof PlatformError && err.status === 403
      ? t('当前岗位无权读取设施分区映射。', 'This role cannot read facility zone mappings.')
      : t('无法读取设施模拟分区映射，请确认模拟资产已登记。', 'Could not load facility zone mappings.')
  } finally {
    loading.value = false
  }
}

watch(scope, () => {
  state.value = undefined
  draft.value = {}
  error.value = ''
  saved.value = false
  if (expanded.value) void load()
})

function onToggle(event: Event) {
  expanded.value = (event.target as HTMLDetailsElement).open
  if (expanded.value && !state.value && !loading.value) void load()
}

function updateTarget(sourceZoneId: string, zoneObjectId: string) {
  saved.value = false
  error.value = ''
  draft.value = { ...draft.value, [sourceZoneId]: zoneObjectId }
}

async function publish() {
  if (!state.value || !valid.value) return
  saving.value = true
  error.value = ''
  saved.value = false
  try {
    const mappings = rows.value
      .filter(r => r.selectedZoneObjectId)
      .map(r => ({ sourceZoneId: r.sourceZoneId, zoneObjectId: r.selectedZoneObjectId }))
    const res = await api.json<MappingState>('/scenes/facility-zone-mappings', {
      method: 'PUT',
      body: {
        facilityId: state.value.facilityId,
        source: state.value.source,
        expectedRevision: state.value.revision,
        ...(migrationBasis.value.trim() ? { migrationBasis: migrationBasis.value.trim() } : {}),
        mappings,
      },
    })
    state.value = res
    draft.value = Object.fromEntries(res.mappings.map(m => [m.sourceZoneId, m.zoneObjectId ?? '']))
    migrationBasis.value = res.migrationBasis ?? ''
    saved.value = true
  } catch (err) {
    if (err instanceof PlatformError && err.code === 'ZONE_MAPPING_CONFLICT') {
      error.value = t('分区映射修订已变更，请刷新后重试。', 'Zone mapping revision changed. Refresh and retry.')
    } else if (err instanceof PlatformError && err.status === 403) {
      error.value = t('发布设施分区映射需要工程与数据管理员岗位。', 'Publishing zone mappings requires the Project & Data Administrator role.')
    } else {
      error.value = err instanceof PlatformError ? err.message : t('发布分区映射失败。', 'Failed to publish zone mappings.')
    }
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <details class="zone-mapping-panel" data-testid="p16-facility-zone-mapping" :data-revision="state?.revision" @toggle="onToggle">
    <summary data-testid="p16-facility-zone-mapping-toggle">
      <span>{{ t('设施分区成果映射', 'Facility zone result mapping') }}</span>
      <ElTag v-if="state" size="small" :type="state.revision > 0 ? 'success' : 'info'">
        {{ state.revision > 0 ? `rev.${state.revision}` : t('未发布', 'Unpublished') }}
      </ElTag>
    </summary>
    <div class="zone-mapping-body">
      <p class="hint">
        {{ t('设施', 'Facility') }} <code>{{ facility.id }}</code> ·
        <code>{{ facility.replay?.assetId }} @ {{ facility.replay?.version }}</code>
        <template v-if="state"> · {{ state.sourceKind }} ({{ state.unit }})</template>
      </p>
      <p v-if="loading" class="hint" role="status">{{ t('正在读取设施分区映射…', 'Loading facility zone mappings…') }}</p>
      <ElAlert v-else-if="error" type="warning" :closable="false" :title="error" />
      <template v-else-if="state">
        <p v-if="!state.availableZones.length" class="hint">
          {{ t('该设施下尚未登记台账分区（zone）对象，请先在「工程台账」新增设施分区。', 'No zone objects registered under this facility yet. Create them in Registry first.') }}
        </p>
        <table v-else class="zone-map-table">
          <thead>
            <tr>
              <th>{{ t('源分区', 'Source') }}</th>
              <th>{{ t('台账分区对象', 'Zone object') }}</th>
              <th>{{ t('关联测点', 'Linked point') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in rows" :key="row.sourceZoneId" :data-source-zone="row.sourceZoneId">
              <td><code>{{ row.sourceZoneId }}</code><br><small>{{ t(row.sourceNameZh || row.sourceZoneId, row.sourceNameEn || row.sourceZoneId) }}</small></td>
              <td>
                <select v-if="state.canPublish" :value="row.selectedZoneObjectId" :disabled="saving"
                  :data-testid="`p16-zone-map-select-${row.sourceZoneId}`"
                  @change="updateTarget(row.sourceZoneId, ($event.target as HTMLSelectElement).value)">
                  <option value="">{{ t('未映射', 'Unmapped') }}</option>
                  <option v-for="z in state.availableZones" :key="z.objectId" :value="z.objectId"
                    :disabled="rows.some(other => other.sourceZoneId !== row.sourceZoneId && other.selectedZoneObjectId === z.objectId)">
                    {{ z.objectId }} · {{ z.name }}
                  </option>
                </select>
                <code v-else>{{ row.zoneObjectId || '—' }}</code>
              </td>
              <td><code>{{ row.pointId || '—' }}</code></td>
            </tr>
          </tbody>
        </table>
        <label v-if="state.canPublish && state.availableZones.length" class="zone-basis">
          <span>{{ t('迁移/映射说明', 'Mapping basis') }}</span>
          <ElInput v-model="migrationBasis" size="small" :placeholder="t('如：NS23 首次设施分区对象统一映射', 'e.g., NS23 zone object migration')"
            data-testid="p16-zone-map-basis" />
        </label>
        <div class="zone-map-actions">
          <ElButton size="small" :disabled="loading || saving" @click="load">{{ t('刷新', 'Refresh') }}</ElButton>
          <ElButton v-if="state.canPublish && state.availableZones.length" type="primary" size="small"
            :loading="saving" :disabled="!valid" data-testid="p16-zone-map-publish" @click="publish">
            {{ t('发布分区映射', 'Publish zone mapping') }}
          </ElButton>
        </div>
        <ElAlert v-if="saved" type="success" :closable="false" data-testid="p16-zone-map-saved"
          :title="t(`设施分区成果映射已发布（修订 ${state.revision}）。`, `Facility zone mapping published (rev.${state.revision}).`)" />
      </template>
    </div>
  </details>
</template>

<style scoped>
.zone-mapping-panel { margin-top: 12px; border-top: 1px solid var(--line); padding-top: 10px; }
.zone-mapping-panel summary { cursor: pointer; display: flex; align-items: center; justify-content: space-between; gap: 8px; font-weight: 600; font-size: 13px; }
.zone-mapping-body { display: grid; gap: 8px; margin-top: 8px; }
.hint { color: var(--muted); font-size: 12px; margin: 0; }
.zone-map-table { width: 100%; border-collapse: collapse; font-size: 12px; }
.zone-map-table th, .zone-map-table td { padding: 5px 4px; border-bottom: 1px solid var(--line); text-align: start; vertical-align: top; }
.zone-map-table select { width: 100%; min-height: 28px; font: inherit; background: var(--panel); color: var(--text); border: 1px solid var(--line); border-radius: 4px; padding: 2px 4px; }
.zone-basis { display: grid; gap: 4px; font-size: 12px; color: var(--muted); }
.zone-map-actions { display: flex; gap: 8px; flex-wrap: wrap; }
</style>
