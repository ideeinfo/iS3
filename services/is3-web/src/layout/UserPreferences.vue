<script setup lang="ts">
import { computed } from 'vue'
import { useWorkbench } from '../workbench/context'
import { zhCN } from '../locales/zh-CN'
import { enUS } from '../locales/en-US'

const { theme, locale } = useWorkbench()
const copy = computed(() => locale.value === 'zh-CN' ? zhCN : enUS)
const themes = computed(() => [{ label: copy.value.light, value: 'light' }, { label: copy.value.dark, value: 'dark' }])
const languages = [{ label: '简体中文', value: 'zh-CN' }, { label: 'English', value: 'en-US' }]
</script>

<template>
  <div class="is3-preference">
    <span>{{ copy.theme }}</span>
    <ElSegmented v-model="theme" :options="themes" size="small" :aria-label="copy.theme" data-testid="theme-options" />
  </div>
  <div class="is3-preference">
    <span>{{ copy.language }}</span>
    <ElSegmented v-model="locale" :options="languages" size="small" :aria-label="copy.language" data-testid="language-options" />
  </div>
</template>
