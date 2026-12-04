<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ChevronDown } from 'lucide-vue-next'
import loginBackground from '../../assets/login-background.webp?inline'
import UserPreferences from '../../layout/UserPreferences.vue'
import { useWorkbench } from '../../workbench/context'
import { authenticatedRedirect } from '../../router/routes'
import { zhCN } from '../../locales/zh-CN'
import { enUS } from '../../locales/en-US'

const { auth, locale, theme, t } = useWorkbench()
const route = useRoute()
const router = useRouter()
const copy = computed(() => locale.value === 'zh-CN' ? zhCN : enUS)
const form = ref({ username: '', password: '', ssoProof: '' })
const tab = ref('password')
const error = ref<'loginFailed' | 'loginUnavailable'>()
const ready = computed(() => tab.value === 'password'
  ? form.value.username.trim() && form.value.password
  : auth.loginOptions.ssoEnabled && form.value.ssoProof.trim())

async function refresh(force: boolean) {
  error.value = undefined
  try {
    await auth.restore(force)
    if (auth.session) await router.replace(authenticatedRedirect(route.query.redirect))
  } catch {
    error.value = 'loginUnavailable'
  }
}

onMounted(() => refresh(false))

async function signIn() {
  if (!ready.value || auth.busy) return
  error.value = undefined
  try {
    await auth.login(tab.value === 'password'
      ? { mode: 'password', username: form.value.username.trim(), password: form.value.password }
      : { mode: 'sso', ssoProof: form.value.ssoProof.trim() })
    await router.replace(authenticatedRedirect(route.query.redirect))
  } catch {
    error.value = 'loginFailed'
  } finally {
    form.value.password = ''
    form.value.ssoProof = ''
  }
}

function fillAccount(username: string) {
  form.value.username = username
  form.value.password = ''
  error.value = undefined
}
</script>

<template>
  <main class="sign-in">
    <div class="sign-in-context" aria-hidden="true">
      <img :src="loginBackground" alt="" />
    </div>
    <section class="sign-in-panel">
      <ElDropdown trigger="click" :hide-on-click="false" class="login-preferences">
        <ElButton round size="small" :aria-label="copy.theme + ' / ' + copy.language">
          {{ theme === 'dark' ? copy.dark : copy.light }} · {{ locale === 'zh-CN' ? '中文' : 'English' }}
          <ChevronDown :size="13" />
        </ElButton>
        <template #dropdown>
          <div class="is3-profile-panel"><UserPreferences /></div>
        </template>
      </ElDropdown>
      <div class="login-form">
        <h1>{{ copy.loginTitle }}</h1>
        <p>{{ copy.loginSubtitle }}</p>
        <ElTabs v-model="tab" stretch @tab-change="error = undefined">
          <ElTabPane name="password" :label="copy.passwordTab" />
          <ElTabPane name="sso" :label="copy.ssoTab" />
        </ElTabs>
        <ElAlert v-if="error" :title="copy[error]" type="error" show-icon :closable="false" role="alert">
          <ElButton v-if="error === 'loginUnavailable'" link @click="refresh(true)">{{ copy.retry }}</ElButton>
        </ElAlert>
        <ElForm label-position="top" :model="form" @submit.prevent="signIn">
          <template v-if="tab === 'password'">
            <ElFormItem :label="copy.username" prop="username">
              <ElInput v-model="form.username" name="username" autocomplete="username" data-testid="login-username" />
            </ElFormItem>
            <ElFormItem :label="copy.password" prop="password">
              <ElInput v-model="form.password" name="password" autocomplete="current-password" type="password"
                show-password data-testid="login-password" />
            </ElFormItem>
          </template>
          <template v-else>
            <p class="sso-description">{{ copy.ssoDescription }}</p>
            <ElAlert v-if="!auth.loginOptions.ssoEnabled" :title="copy.ssoUnavailable" type="info" :closable="false" />
            <ElFormItem v-else :label="copy.ssoProof" prop="ssoProof">
              <ElInput v-model="form.ssoProof" type="password" autocomplete="off" show-password data-testid="login-sso-proof" />
            </ElFormItem>
          </template>
          <ElButton v-if="tab === 'password' || auth.loginOptions.ssoEnabled" class="login-submit" type="primary" native-type="submit"
            :loading="auth.busy" :disabled="!ready" data-testid="login-submit">{{ copy.login }}</ElButton>
        </ElForm>
        <div v-if="tab === 'password' && auth.loginOptions.testAccounts.length" class="quick-fill">
          <p>{{ copy.quickFill }}</p>
          <div class="test-accounts">
            <ElButton v-for="account in auth.loginOptions.testAccounts" :key="account.username" size="small"
              @click="fillAccount(account.username)">
              <strong>{{ account.displayName }}</strong>
              <span>{{ copy[account.role as keyof typeof copy] ?? account.role }}</span>
            </ElButton>
          </div>
        </div>
      </div>
    </section>
  </main>
</template>

<style scoped>
.sign-in { min-height: 100dvh; display: grid; grid-template-columns: minmax(0, 7fr) minmax(0, 5fr); }
.sign-in-context { position: relative; overflow: hidden; background: var(--bg); }
.sign-in-context img { position: absolute; inset: 0; display: block; width: 100%; height: 100%; object-fit: cover; }
.sign-in-panel { position: relative; display: flex; justify-content: center; align-items: center; min-width: 0;
  padding: 72px clamp(26px, 4.5vw, 70px) 40px; background: var(--panel); border-left: 1px solid var(--line); }
.login-preferences { position: absolute; inset: 26px 36px auto auto; }
.login-preferences button { gap: 5px; }
.login-form { width: 100%; max-width: 440px; }
.login-form h1 { font-size: 21px; margin: 0 0 4px; }
.login-form p { color: var(--muted); margin: 0 0 13px; }
.login-form .el-alert { margin-bottom: 13px; }
.login-form .el-form-item { margin-bottom: 13px; }
.login-form .el-select, .login-submit { width: 100%; }
.login-submit { min-height: 37px; }
.quick-fill { margin-top: 15px; padding-top: 11px; border-top: 1px solid var(--line); }
.quick-fill p { margin-bottom: 8px; }
.test-accounts { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 5px; }
.test-accounts button { height: auto; min-height: 27px; min-width: 0; margin: 0; }
.test-accounts button :deep(> span) { width: 100%; gap: 5px; justify-content: space-between; white-space: normal; }
.test-accounts button :deep(span span) { color: var(--accent); font-size: 11px; }
@media (max-width: 920px) {
  .sign-in { grid-template-columns: minmax(0, 1fr); grid-template-rows: auto 1fr; }
  .sign-in-context { height: clamp(168px, 32vw, 260px); }
  .sign-in-context img { object-position: center 60%; }
  .sign-in-panel { border-left: 0; border-top: 1px solid var(--line); padding-top: 62px; }
}
</style>
