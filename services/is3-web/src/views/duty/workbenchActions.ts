import { ref } from 'vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'

type Translation = (zh: string, en: string) => string
export type Model<T extends keyof components['schemas']> = components['schemas'][T]

export function usePageActions() {
  const { t } = useWorkbench()
  const busy = ref('')
  const fault = ref<unknown>(null)
  async function run(label: string, effect: () => Promise<void>) {
    if (busy.value) return
    busy.value = label
    fault.value = null
    try {
      await effect()
    } catch (error) {
      fault.value = error
    } finally {
      busy.value = ''
    }
  }
  return { busy, fault, run, describe: (error: unknown) => describeError(error, t) }
}

function describeError(error: unknown, t: Translation): string {
  if (!(error instanceof PlatformError)) return t('无法完成核对，请重试或检查当前工作台。', 'Could not complete the check. Retry or check the current workbench.')
  const detail = error.status === 401 ? t('请恢复或切换会话。', 'Restore or switch the session.')
    : error.status === 403 ? t('当前会话的岗位或对象范围不允许此操作。', 'The current role or object scope does not permit this action.')
    : error.status === 404 ? t('项目里尚无该版本记录。', 'There is no matching version in this project.')
    : error.status === 409 ? t('编号、版本或当前状态与已有记录冲突。', 'The identifier, version, or state conflicts with an existing record.')
    : error.code === 'EXPIRED' ? t('当前模拟时间已超过有效期。', 'The simulation time is past the validity period.')
    : error.status === 422 ? t('输入、材料或凭证未满足提交条件。', 'The inputs, files, or evidence did not meet the requirements.')
    : t('暂时无法完成平台操作。', 'The platform could not complete the action.')
  return `${error.status} ${error.code} · ${detail}`
}

export function keyFor(action: string, reference: string) {
  return `r3-${action}-${reference}-${crypto.randomUUID()}`
}

