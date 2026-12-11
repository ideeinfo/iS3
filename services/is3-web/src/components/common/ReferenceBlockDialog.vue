<script setup lang="ts">
import type { ResourceReference } from '../../api/r1Errors'
import { useWorkbench } from '../../workbench/context'

defineProps<{
  modelValue: boolean
  title: string
  message: string
  label: string
  action: string
  pending?: boolean
  blocked?: boolean
  references: ResourceReference[]
}>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; confirm: [] }>()
const { t } = useWorkbench()
const types: Record<string, [string, string]> = {
  child: ['下属对象', 'Child object'],
  channelBinding: ['测点绑定', 'Point binding'],
  deviceChannel: ['设备通道', 'Device channel'],
  businessRun: ['运行任务', 'Business run'],
  publication: ['签发记录', 'Publication'],
  publicationReceipt: ['签发回执', 'Publication receipt'],
  scene: ['已发布场景', 'Published scene'],
  modelRegistration: ['模型登记', 'Model registration'],
  projectConfiguration: ['工程配置', 'Project configuration'],
  runInput: ['运行输入', 'Run input'],
  runResult: ['运行成果', 'Run result'],
  zoneBoundary: ['分区边界', 'Zone boundary'],
  zoneResultMapping: ['分区成果映射', 'Zone result mapping'],
  zoneBindings: ['分区绑定', 'Zone bindings'],
}
</script>

<template>
  <ElDialog :model-value="modelValue" :title="title" width="min(620px, 94vw)" destroy-on-close
    data-testid="reference-check" @update:model-value="emit('update:modelValue', $event)">
    <div v-loading="pending" class="reference-check-body">
      <p v-if="label"><strong>{{ label }}</strong></p>
      <ElAlert v-if="message" :title="message" :type="blocked ? 'warning' : 'info'" :closable="false" show-icon />
      <ElTable v-if="references.length" :data="references" size="small" max-height="260" data-testid="reference-check-table">
        <ElTableColumn :label="t('引用类型', 'Reference type')" min-width="135">
          <template #default="{ row }"><ElTag size="small" effect="plain">{{ types[row.type] ? t(...types[row.type]!) : row.type }}</ElTag></template>
        </ElTableColumn>
        <ElTableColumn prop="id" :label="t('编号', 'ID')" min-width="105" show-overflow-tooltip />
        <ElTableColumn prop="label" :label="t('名称', 'Name')" min-width="160" show-overflow-tooltip />
      </ElTable>
    </div>
    <template #footer>
      <ElButton @click="emit('update:modelValue', false)">{{ t('关闭', 'Close') }}</ElButton>
      <ElButton type="danger" :disabled="blocked || pending" :loading="pending" data-testid="reference-check-confirm"
        @click="emit('confirm')">{{ action }}</ElButton>
    </template>
  </ElDialog>
</template>

<style scoped>
.reference-check-body { min-height: 84px; display: grid; gap: 10px; }
.reference-check-body p { margin: 0; }
</style>
