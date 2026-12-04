<script setup lang="ts">
import { computed, provide, watch } from 'vue'
import { RouterView, useRoute, useRouter } from 'vue-router'
import { ElConfigProvider } from 'element-plus'
import elementEn from 'element-plus/es/locale/lang/en'
import elementZh from 'element-plus/es/locale/lang/zh-cn'
import GlobalAppShell from './layout/GlobalAppShell.vue'
import { createWorkbench, workbenchKey } from './workbench/context'

const workbench = createWorkbench()
provide(workbenchKey, workbench)
const route = useRoute()
const router = useRouter()
const elementLocale = computed(() => workbench.locale.value === 'zh-CN' ? elementZh : elementEn)

watch(() => workbench.auth.expired, expired => {
  if (expired && !route.meta.public) void router.replace({ name: 'login', query: { redirect: route.fullPath } })
})
</script>

<template>
  <ElConfigProvider :locale="elementLocale" size="default">
    <RouterView v-if="route.meta.public" />
    <GlobalAppShell v-else-if="workbench.auth.session" />
  </ElConfigProvider>
</template>
