<script setup lang="ts">
import { computed } from 'vue'
import { useWorkbench } from '../../workbench/context'
import type { components } from '../../generated/platform.openapi'

const props = defineProps<{ draft: components['schemas']['TwinBlueprint']; graph?: components['schemas']['BlueprintResourceGraph'] }>()
const { t } = useWorkbench()
const branches = computed(() => [
  {
    id: 'data', label: t('数据字典', 'Data dictionaries'),
    entries: props.draft.dictionaries.map(item => `${item.dictCode} v${item.version}`),
  },
  {
    id: 'model', label: t('模型转换', 'Model conversion'),
    entries: props.draft.modelJobs.map(item => `${item.jobId} · ${item.modelId}`),
  },
  {
    id: 'iot', label: t('物联采集', 'IoT collection'),
    entries: props.draft.iotTasks.map(item => `${item.taskCode} → ${item.targetDictCode}`),
  },
])
const kinds: Record<string, [string, string]> = {
  asset: ['原件', 'Asset'], dictionary: ['字典', 'Dictionary'], model: ['模型', 'Model'], product: ['产品', 'Product'],
  iotTask: ['采集任务', 'IoT task'], twinGroup: ['孪生组', 'Twin group'], result: ['成果', 'Result'], scene: ['场景', 'Scene'], point: ['测点', 'Point'],
}
const states: Record<string, [string, string]> = {
  planned: ['待写入', 'Planned'], registered: ['已登记', 'Registered'], missing: ['缺少前置', 'Missing prerequisite'], deferred: ['等待成果', 'Awaiting result'],
}
const relations: Record<string, [string, string]> = {
  source: ['源文件', 'Source file'], configuration: ['配置引用', 'Configuration reference'], observation: ['测点引用', 'Measurement reference'],
}
function resourceLabel(key: components['schemas']['BlueprintResourceKey']) {
  return [t(...(kinds[key.kind] ?? [key.kind, key.kind] as [string, string])), key.resourceId, key.version && 'v' + key.version].filter(Boolean).join(' · ')
}
</script>

<template>
  <section class="blueprint-dag" :aria-label="t('蓝图依赖拓扑', 'Blueprint dependency graph')" data-testid="p23-dag">
    <div class="graph-heading">
      <h3>{{ t('蓝图依赖', 'Blueprint dependencies') }}</h3>
      <span>{{ t('三路配置 → 孪生组 → 场景草案', 'Three branches → twin groups → scene draft') }}</span>
    </div>
    <div class="graph-branches">
      <div v-for="branch in branches" :key="branch.id" class="graph-node" :data-branch="branch.id">
        <strong>{{ branch.label }}</strong>
        <ul v-if="branch.entries.length">
          <li v-for="(entry, index) in branch.entries" :key="index"><code>{{ entry }}</code></li>
        </ul>
        <span v-else>{{ t('本次无变更', 'No change in this draft') }}</span>
      </div>
    </div>
    <svg class="graph-connector" viewBox="0 0 300 14" preserveAspectRatio="none" aria-hidden="true" focusable="false">
      <path d="M50 0V7H250V0 M150 0V14" vector-effect="non-scaling-stroke" />
    </svg>
    <div class="graph-node graph-merge">
      <strong>{{ t('孪生组', 'Twin groups') }}</strong>
      <ul v-if="draft.twinGroups.length">
        <li v-for="(group, index) in draft.twinGroups" :key="index"><code>{{ group.groupId }}</code></li>
      </ul>
      <span v-else>{{ t('本次无变更', 'No change in this draft') }}</span>
    </div>
    <div class="graph-arrow" aria-hidden="true">↓</div>
    <div class="graph-node graph-merge graph-scene">
      <strong>{{ t('场景草案', 'Scene draft') }}</strong>
      <code>{{ draft.sceneDraft.sceneId }} v{{ draft.sceneDraft.version }}</code>
    </div>
  <details v-if="graph" class="resource-details" data-testid="p23-resource-graph">
      <summary>{{ t('资源依赖明细', 'Resource dependencies') }} · {{ graph.projectId }}</summary>
      <ul><li v-for="edge in graph.edges" :key="JSON.stringify(edge)">
        <code>{{ resourceLabel(edge.source) }} → {{ resourceLabel(edge.target) }}</code> · {{ t(...(relations[edge.relation] ?? [edge.relation,edge.relation])) }}
      </li></ul>
      <dl><template v-for="node in graph.nodes" :key="JSON.stringify(node.resource)">
        <dt>{{ resourceLabel(node.resource) }}</dt><dd>{{ t(...(states[node.state] ?? [node.state,node.state])) }}
          <code v-if="node.sha256">SHA-256 {{ node.sha256 }}</code></dd>
      </template></dl>
    </details>
  </section>
</template>

<style scoped>
.blueprint-dag { padding: 10px; border: 1px solid var(--line); border-radius: 6px; background: var(--panel-raised); }
.graph-heading { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 4px 8px; margin-bottom: 8px; }
.graph-heading h3 { margin: 0; font-size: 13px; }
.graph-heading span { color: var(--muted); font-size: 11px; }
.graph-branches { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 7px; }
.graph-node { display: grid; gap: 5px; min-width: 0; padding: 7px; background: var(--panel); border: 1px solid var(--line); border-radius: 5px; }
.graph-node strong { font-size: 12px; }
.graph-node code, .graph-node span { color: var(--text); font-size: 11px; overflow-wrap: anywhere; }
.graph-node ul { margin: 0; padding: 0; list-style: none; }
.graph-node li + li { margin-top: 3px; }
.graph-connector { display: block; width: 100%; height: 14px; stroke: var(--accent); fill: none; }
.graph-merge { width: fit-content; max-width: 100%; min-width: min(180px, 100%); margin: auto; text-align: center; }
.graph-scene { border-color: var(--accent); }
.graph-arrow { color: var(--accent); line-height: 14px; text-align: center; font-weight: 700; }
.resource-details { margin-top: 12px; overflow-wrap: anywhere; }
.resource-details summary { cursor: pointer; font-weight: 600; }.resource-details dl { display: grid; grid-template-columns: auto 1fr; gap: 4px 12px; }.resource-details dd { margin: 0; }.resource-details dd code { display: block; }
</style>
