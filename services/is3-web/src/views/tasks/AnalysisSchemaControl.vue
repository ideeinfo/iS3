<script setup lang="ts">
import { computed } from 'vue'
import { ElButton, ElFormItem, ElInput, ElInputNumber, ElOption, ElSelect } from 'element-plus'
import { useWorkbench } from '../../workbench/context'
import { recordValue, schemaDefault, type AnalysisField } from './analysisSchema'

const { t } = useWorkbench()
const props = defineProps<{ field: AnalysisField; modelValue?: unknown; label?: string }>()
const emit = defineEmits<{ 'update:modelValue': [unknown] }>()
const row = computed(() => recordValue(props.modelValue))
const array = computed<unknown[]>(() => Array.isArray(props.modelValue) ? props.modelValue : [])
const scalar = computed(() => typeof props.modelValue === 'boolean' || typeof props.modelValue === 'number'
  || typeof props.modelValue === 'string' ? props.modelValue : undefined)

function change(index: number, value: unknown) {
  const next = array.value.slice()
  next[index] = value
  emit('update:modelValue', next)
}
function add() {
  const item = props.field.items
  if (!item) return
  const value = schemaDefault(item) ?? (item.type === 'array' ? [] : null)
  emit('update:modelValue', [...array.value, value])
}
</script>

<template>
  <div v-if="field.type === 'object'" class="analysis-fields">
    <ElFormItem v-for="(child, key) in field.properties" :key="String(key)"
      :label="t(child.title || String(key), child.titleEn || child.title || String(key))"
      :required="field.required?.includes(String(key))">
      <AnalysisSchemaControl :field="child" :model-value="row[String(key)]"
        :label="t(child.title || String(key), child.titleEn || child.title || String(key))"
        @update:model-value="emit('update:modelValue', { ...row, [String(key)]: $event })" />
    </ElFormItem>
  </div>
  <div v-else-if="field.type === 'array'" class="analysis-fields">
    <div v-for="(item, index) in array" :key="index" class="analysis-item">
      <AnalysisSchemaControl v-if="field.items" :field="field.items" :model-value="item" :label="label"
        @update:model-value="change(index, $event)" />
      <ElButton :aria-label="t('移除参数项', 'Remove item')" @click="emit('update:modelValue', array.filter((_, i) => i !== index))">{{ t('移除', 'Remove') }}</ElButton>
    </div>
    <ElButton :disabled="array.length >= (field.maxItems ?? 96)" @click="add">{{ t('添加参数项', 'Add item') }}</ElButton>
  </div>
  <ElSelect v-else-if="field.enum || field.type === 'boolean'" :model-value="scalar" :aria-label="label" clearable
    @update:model-value="emit('update:modelValue', $event === '' ? undefined : $event)">
    <ElOption v-for="option in field.enum ?? [true, false]" :key="String(option)" :value="option"
      :label="typeof option === 'boolean' ? (option ? t('是', 'Yes') : t('否', 'No')) : String(option)" />
  </ElSelect>
  <ElInputNumber v-else-if="field.type === 'number' || field.type === 'integer'" :aria-label="label"
    :model-value="typeof scalar === 'number' ? scalar : undefined" :min="field.minimum" :max="field.maximum"
    :step="field.type === 'integer' ? 1 : 0.1" :precision="field.type === 'integer' ? 0 : undefined"
    @update:model-value="emit('update:modelValue', $event)" />
  <ElInput v-else :aria-label="label" :model-value="typeof scalar === 'string' ? scalar : ''" :maxlength="field.maxLength"
    @update:model-value="emit('update:modelValue', $event)" />
</template>

<style scoped>
.analysis-fields { display: grid; gap: 0.5rem; width: 100%; }
.analysis-fields :deep(.el-form-item) { margin-block-end: 0.25rem; }
.analysis-item { display: flex; align-items: center; gap: 0.5rem; }
</style>
