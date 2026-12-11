<script setup lang="ts">
import type { components } from '../../generated/platform.openapi'

type Field = components['schemas']['MetaDictionary']['fields'][number]
type Scalar = string | number | boolean | null
const props = defineProps<{
  fields: Field[]
  modelValue: Record<string, Scalar>
  disabled?: boolean
  locale: 'zh-CN' | 'en-US'
}>()
const emit = defineEmits<{ 'update:modelValue': [Record<string, Scalar>] }>()

function label(field: Field) {
  const name = props.locale === 'en-US' ? field.nameEn || field.name : field.name
  return field.unit ? name + ' (' + field.unit + ')' : name
}

function numeric(code: string) {
  const value = props.modelValue[code]
  return typeof value === 'number' ? value : undefined
}

function text(code: string) {
  const value = props.modelValue[code]
  return typeof value === 'string' ? value : ''
}

function update(code: string, value: unknown) {
  const next = { ...props.modelValue }
  if (value === undefined || value === null || value === '') Reflect.deleteProperty(next, code)
  else if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') next[code] = value
  emit('update:modelValue', next)
}
</script>

<template>
  <div class="dictionary-values">
    <ElFormItem v-for="field in fields" :key="field.code" :label="label(field)" :required="field.required">
      <ElInputNumber
        v-if="field.dataType === 'double' || field.dataType === 'integer'"
        :model-value="numeric(field.code)"
        :precision="field.dataType === 'integer' ? 0 : undefined"
        :controls="false"
        :disabled="disabled"
        :data-testid="'dictionary-value-' + field.code"
        @update:model-value="update(field.code, $event)"
      />
      <ElSelect
        v-else-if="field.dataType === 'boolean'"
        :model-value="typeof modelValue[field.code] === 'boolean' ? modelValue[field.code] as boolean : undefined"
        :disabled="disabled"
        clearable
        :data-testid="'dictionary-value-' + field.code"
        @update:model-value="update(field.code, $event)"
      >
        <ElOption :label="locale === 'en-US' ? 'Yes' : '是'" :value="true" />
        <ElOption :label="locale === 'en-US' ? 'No' : '否'" :value="false" />
      </ElSelect>
      <ElInput
        v-else
        :model-value="text(field.code)"
        :disabled="disabled"
        :placeholder="field.dataType === 'timestamp' ? '2026-12-11T09:30:00+08:00' : undefined"
        :maxlength="4096"
        :data-testid="'dictionary-value-' + field.code"
        @update:model-value="update(field.code, $event)"
      />
    </ElFormItem>
  </div>
</template>

<style scoped>
.dictionary-values { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(160px, 100%), 1fr)); gap: 0 14px; }
.dictionary-values :deep(.el-input-number) { width: 100%; }
</style>
