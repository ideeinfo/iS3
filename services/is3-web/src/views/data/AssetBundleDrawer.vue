<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, onBeforeUnmount, onMounted, ref, toRaw } from 'vue'
import { ElDrawer } from 'element-plus'
import type { components } from '../../generated/platform.openapi'
import { setupAssetId } from '../../stores/projectSetup'
import { useWorkbench } from '../../workbench/context'
import type { FileMeta } from '../projects/projectCatalog'
import { readAssetBundle, type BundleAsset } from './assetBundle'
import { readDraft, saveDraft, type BundleDraft, type DraftArchive, type DraftAsset } from './bundleDraft'
type BundleChange = components['schemas']['SetupDifference']

const open = defineModel<boolean>({ required: true })
const props = defineProps<{ allowed: boolean }>()
const emit = defineEmits<{ registered: [file: FileMeta] }>()
const { api, auth, project, t } = useWorkbench()
const scope = JSON.stringify([auth.session?.accountId, project.currentProjectId])
const lifetime = new AbortController()
const signal = lifetime.signal
onBeforeUnmount(() => lifetime.abort())
const draft = ref<BundleDraft>()
let files: BundleAsset[] | undefined
const checked = ref<{ generation: number; current: string | null; version: string; changes: BundleChange[] }>()
const busy = ref(true)
const error = ref('')
const staged = computed(() => !!draft.value?.rows.length && draft.value.rows.every(row => row.state === 'staged'))
const setup = computed(() => draft.value?.rows.find(row => row.assetId === setupAssetId))
const active = computed(() => !!setup.value && setup.value.version === project.setupState?.currentVersion)
const canPublish = computed(() => checked.value && checked.value.generation === project.setupState?.generation && !active.value)
async function restore() {
  busy.value = true
  try { draft.value = await readDraft<BundleDraft>(scope, 'batches') }
  catch { error.value = t('无法读取浏览器中的资料草稿。','Could not read this browser’s bundle draft.') }
  finally { busy.value = false }
}
onMounted(restore)

async function requireCurrent(batch: BundleDraft) {
  const saved = await readDraft<BundleDraft>(scope, 'batches')
  if (saved?.id !== batch.id || saved.revision !== batch.revision) throw new Error('DRAFT_CHANGED')
}
async function persist(batch: BundleDraft, archive?: File | null) {
  await saveDraft(scope, toRaw(batch), archive)
}
function failureMessage(failure: unknown) {
  const code = failure instanceof Error ? failure.message : ''
  if (code === 'DRAFT_CHANGED') return t('草稿已在其他窗口更改。重新打开以继续。','Draft changed in another window. Reopen to continue.')
  if (code === 'BUNDLE_DIGEST') return t('文件摘要与清单不一致。','File digest differs from the manifest.')
  if (code === 'BUNDLE_SIZE') return t('资料包超出大小限制，单文件上限为 64 MiB。','Bundle too large. Each file must fit within 64 MiB.')
  if (code === 'BUNDLE_INVALID' || failure instanceof SyntaxError) return t('资料清单无效，请检查压缩包。','Invalid manifest. Check the archive.')
  return code || t('操作失败，请重试。','Operation failed. Try again.')
}
async function choose(event: Event) {
  const input = event.target as HTMLInputElement
  const archive = input.files?.[0]
  input.value = ''
  if (!archive || busy.value || !props.allowed) return
  busy.value = true
  error.value = ''
  checked.value = undefined
  try {
    const parsed = await readAssetBundle(archive, project.currentProjectId)
    if (signal.aborted) return
    if (parsed.filter(row => row.assetId === setupAssetId).length > 1) throw new Error(t('每个资料包只能包含一个配置修订。','Only one configuration revision is allowed per bundle.'))
    const batch: BundleDraft = { id: crypto.randomUUID(), revision: 0, name: archive.name, issue: '',
      rows: parsed.map(({assetId, version, path, mediaType}) => ({ assetId, version, path, mediaType, state: 'pending' })) }
    await persist(batch, archive)
    if (signal.aborted) return
    draft.value = batch
    files = parsed
  } catch (failure) { error.value = failureMessage(failure) }
  finally { busy.value = false }
}
async function register() {
  const batch = draft.value
  if (!props.allowed || busy.value || !batch || staged.value) return
  busy.value = true
  error.value = ''
  checked.value = undefined
  let current: DraftAsset | undefined
  try {
    await requireCurrent(batch)
    if (!files) {
      const archive = await readDraft<DraftArchive>(scope, 'archives')
      if (!archive) throw new Error(t('请重新选择原资料包。','Select the original bundle again.'))
      if (archive.batchId !== batch.id) throw new Error('DRAFT_CHANGED')
      files = await readAssetBundle(archive.file, project.currentProjectId)
    }
    for (const row of batch.rows) {
      if (signal.aborted) return
      if (row.state === 'staged') continue
      current = row
      const source = files.find(file => file.assetId === row.assetId && file.version === row.version)
      if (!source) throw new Error('DRAFT_CHANGED')
      const metadata = await api.uploadAsset(row, source.content, { mediaType: row.mediaType, scope: 'project', fileName: row.path.split('/').at(-1), signal })
      row.state = 'staged'
      batch.issue = ''
      await persist(batch)
      emit('registered', metadata)
      current = undefined
    }
    await persist(batch, null)
    files = undefined
  } catch (failure) {
    if (signal.aborted) return
    error.value = failureMessage(failure)
    if (current) {
      current.state = 'failed'
      batch.issue = current.assetId + ' · ' + error.value
      await persist(batch).catch(() => undefined)
    }
  } finally { busy.value = false }
}
async function preflight() {
  const item = setup.value
  const batch = draft.value
  if (!props.allowed || busy.value || !item || !batch || !staged.value) return
  busy.value = true
  checked.value = undefined
  error.value = ''
  try {
    await requireCurrent(batch)
    await project.reloadSetup()
    const head = project.setupState
    if (!head || signal.aborted) throw new Error(t('无法读取当前配置修订。','Current configuration revision unavailable.'))
    const report = await api.json<components['schemas']['SetupCheck']>('/project-setup/preview', {
      method: 'POST', body: { version: item.version, expectedGeneration: head.generation }, signal })
    if (!report.valid) throw new Error(report.issues.map(issue => issue.field + ' · ' + issue.message).join('、'))
    if (signal.aborted) return
    checked.value = { generation: head.generation, current: head.currentVersion ?? null, version: item.version, changes: report.changes }
    batch.issue = ''
    await persist(batch)
  } catch (failure) {
    if (!signal.aborted) {
      checked.value = undefined
      batch.issue = t('预检失败','Preflight failed') + ' · ' + failureMessage(failure)
      await persist(batch).catch(() => undefined)
    }
  } finally { busy.value = false }
}
async function publish() {
  const review = checked.value
  const batch = draft.value
  if (!props.allowed || busy.value || !canPublish.value || !review || !batch) return
  busy.value = true
  error.value = ''
  try {
    await requireCurrent(batch)
    await api.json('/project-setup/publications', { method: 'POST', body: { version: review.version, expectedGeneration: review.generation }, signal })
  } catch (failure) { if (!signal.aborted) error.value = failureMessage(failure) }
  finally {
    checked.value = undefined
    if (!signal.aborted) await project.reloadSetup()
    busy.value = false
  }
}
const groupText = (key: BundleChange['group']) => ({layers: t('图层','Layers'), points: t('测点','Points'), rules: t('规则','Rules')})[key]
const changeText = (key: BundleChange['action']) => ({added: t('新增','Added'), changed: t('修改','Changed'), removed: t('移除','Removed')})[key]
</script>

<template>
  <ElDrawer v-model="open" :title="t('批量登记资料', 'Register asset bundle')" size="min(640px, 95vw)"
    :show-close="!busy" :close-on-press-escape="!busy" :close-on-click-modal="!busy">
    <div class="case-stack" data-testid="p06-bundle-panel">
      <span>{{ t('当前工程','Current project') }} · <code>{{ project.currentProjectId }}</code></span>
      <label class="case-field">{{ t('资料压缩包','Asset bundle') }}
        <input type="file" accept=".zip,application/zip" data-testid="p06-bundle-file" :disabled="busy || !allowed" @change="choose">
      </label>
      <ElAlert v-if="error || draft?.issue" type="error" :title="error || draft?.issue" :closable="false" data-testid="p06-bundle-error" />
      <template v-if="draft">
        <span class="case-caption">{{ draft.name }} · {{ draft.rows.length }}</span>
        <ViewportTable :data="draft.rows" data-testid="p06-bundle-list">
          <ElTableColumn prop="assetId" :label="t('资产编号','Asset ID')" min-width="120" show-overflow-tooltip />
          <ElTableColumn prop="version" :label="t('版本','Version')" min-width="65" show-overflow-tooltip />
          <ElTableColumn prop="path" :label="t('文件','File')" min-width="110" show-overflow-tooltip />
          <ElTableColumn :label="t('登记状态','Status')" width="90"><template #default="{row}">
            {{ row.state === 'failed' ? t('失败','Failed') : row.state === 'pending' ? t('待登记','Pending') : row.assetId === setupAssetId && active ? t('已生效','Active') : t('已暂存','Staged') }}
          </template></ElTableColumn>
        </ViewportTable>
        <p v-if="staged" role="status" data-testid="p06-bundle-done">{{ active ? t('配置已生效','Configuration active') : t('资料已暂存','Assets staged') }}</p>
        <section v-if="checked" data-testid="p06-bundle-diff">
          <h3 class="card-title">{{ t('与生效配置的差异','Changes to active configuration') }}</h3>
          <p><code>{{ checked.current ?? '—' }} → {{ checked.version }}</code></p>
          <ViewportTable v-if="checked.changes.length" :data="checked.changes">
            <ElTableColumn :label="t('类型','Type')" width="75"><template #default="{row}">{{ groupText(row.group) }}</template></ElTableColumn>
            <ElTableColumn prop="id" :label="t('标识','ID')" min-width="140" show-overflow-tooltip />
            <ElTableColumn :label="t('变更','Change')" width="80"><template #default="{row}">{{ changeText(row.action) }}</template></ElTableColumn>
          </ViewportTable>
          <p v-else>{{ t('图层、测点及规则相同。','Layers, points and rules match.') }}</p>
        </section>
      </template>
      <div class="case-row bundle-actions">
        <ElButton :disabled="busy" @click="open = false">{{ t('关闭','Close') }}</ElButton>
        <ElButton :type="staged ? 'default' : 'primary'" :disabled="!allowed || busy || !draft || staged" data-testid="p06-bundle-submit" @click="register">{{ t('确认登记','Register') }}</ElButton>
        <ElButton v-if="setup" :disabled="!allowed || busy || !staged || active" data-testid="p06-bundle-preview" @click="preflight">{{ t('预检配置','Preflight') }}</ElButton>
        <ElButton v-if="setup" type="primary" :disabled="!allowed || busy || !canPublish" data-testid="p06-bundle-publish" @click="publish">{{ t('发布配置','Publish') }}</ElButton>
      </div>
    </div>
  </ElDrawer>
</template>
<style scoped>
.bundle-actions {flex-wrap: wrap; gap: .5rem}
.bundle-actions :deep(.el-button + .el-button) {margin-inline-start: 0}
</style>
