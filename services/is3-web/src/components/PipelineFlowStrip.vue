<script setup lang="ts">
import { ElTag } from 'element-plus'
import { useWorkbench } from '../workbench/context'

export interface PipelineStepState {
  inputStatus?: 'ready' | 'pending' | 'warning'
  algoStatus?: 'ready' | 'running' | 'catalog_only' | 'offline' | 'failed'
  storageStatus?: 'ready' | 'pending' | 'failed'
  twinStatus?: 'ready' | 'pending'
  inputParam?: string
  outputParam?: string
  targetTable?: string
}

const props = withDefaults(defineProps<PipelineStepState>(), {
  inputStatus: 'ready',
  algoStatus: 'ready',
  storageStatus: 'pending',
  twinStatus: 'pending',
  inputParam: 'pluginDataConfig',
  outputParam: 'records',
  targetTable: 'analysis_result',
})

const { t } = useWorkbench()

function tagType(state: string): 'success' | 'warning' | 'danger' | 'info' {
  if (state === 'ready') return 'success'
  if (state === 'running') return 'info'
  if (state === 'catalog_only' || state === 'warning') return 'warning'
  if (state === 'offline' || state === 'failed') return 'danger'
  return 'info'
}
</script>

<template>
  <div class="pipeline-strip" data-testid="pipeline-flow-strip">
    <div class="pipeline-node">
      <ElTag size="small" :type="tagType(props.inputStatus)" effect="plain">
        1. {{ t('输入 / 物联', 'Input / IoT') }}
      </ElTag>
    </div>
    <span class="pipeline-arrow">→</span>
    <div class="pipeline-node">
      <ElTag size="small" :type="tagType(props.algoStatus)">
        2. {{ t('算法节点', 'Algorithm') }} ({{ props.inputParam }} → {{ props.outputParam }})
      </ElTag>
    </div>
    <span class="pipeline-arrow">→</span>
    <div class="pipeline-node">
      <ElTag size="small" :type="tagType(props.storageStatus)" effect="plain">
        3. {{ t('通用写表', 'Storage') }} ({{ props.targetTable }})
      </ElTag>
    </div>
    <span class="pipeline-arrow">→</span>
    <div class="pipeline-node">
      <ElTag size="small" :type="tagType(props.twinStatus)" effect="plain">
        4. {{ t('孪生消费', 'Twin') }}
      </ElTag>
    </div>
  </div>
</template>

<style scoped>
.pipeline-strip {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  border: 1px solid var(--el-border-color-lighter);
}
.pipeline-arrow {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
