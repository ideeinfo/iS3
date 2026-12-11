import { randomUUID } from 'node:crypto'
import { expect, request, test, type APIResponse, type Page } from '@playwright/test'
import { asBrowser, openAvatar, projectIds } from './official-runtime'

const prefix = process.env.IS3_R1_VERIFY_PUBLIC_ALIAS ? '/api/v1' : '/poc/v1'
const official = projectIds.water
const unique = () => randomUUID().split('-')[0]!
const newPassword = () => 'R1' + randomUUID()
function field(page: Page, id: string) {
  const testId = '[data-testid="' + id + '"]'
  return page.locator('input' + testId + ', textarea' + testId + ', ' + testId + ' input, ' + testId + ' textarea')
}
async function body<T>(response: APIResponse, status: number): Promise<T> {
  expect(response.status()).toBe(status)
  return response.json() as Promise<T>
}

test('R1 正式接口与工作台共享会话及退出状态', async ({ page, baseURL }) => {
  test.skip(prefix !== '/api/v1', '此用例需要启用 13B 正式接口')
  await asBrowser(page, baseURL!)
  const sessionCookiePaths = async () => (await page.context().cookies())
    .filter(cookie => cookie.name === 'IS3_SESSION')
    .map(({ path, httpOnly, secure, sameSite }) => ({ path, httpOnly, secure, sameSite }))
    .sort((left, right) => left.path.localeCompare(right.path))
  expect(await sessionCookiePaths()).toEqual([
    { path: '/api/v1', httpOnly: true, secure: true, sameSite: 'Lax' },
    { path: '/poc/v1', httpOnly: true, secure: true, sameSite: 'Lax' },
  ])
  await body(await page.request.post('/api/v1/auth/login', { data: { mode: 'context', projectId: official } }), 200)
  for (const endpoint of ['/api/v1/auth/me', '/poc/v1/auth/me']) await body(await page.request.get(endpoint), 200)
  expect((await page.request.post('/api/v1/auth/logout')).status()).toBe(204)
  expect(await sessionCookiePaths()).toEqual([])
  for (const endpoint of ['/api/v1/auth/me', '/poc/v1/auth/me']) await body(await page.request.get(endpoint), 401)
})

test('R1 用户组织、岗位、令牌及个人密码', async ({ page, baseURL }) => {
  const tag = unique()
  const username = 'r1-acceptance-' + tag
  const orgName = 'R1 验收部门 ' + tag
  const password = newPassword()
  const admin = await asBrowser(page, baseURL!)
  expect(admin.isPlatformAdmin).toBe(true)
  await page.goto('/settings/users-and-access')
  await expect(page.getByTestId('p28-page')).toBeVisible({ timeout: 25_000 })
  await page.getByTestId('p28-create-org').click()
  await field(page, 'p28-org-name').fill(orgName)
  await page.getByTestId('p28-org-save').click()
  await page.getByText(orgName, { exact: true }).click()
  await page.getByTestId('p28-create-user').click()
  await field(page, 'p28-username').fill(username)
  await field(page, 'p28-display-name').fill(username)
  await field(page, 'p28-initial-password').fill(password)
  await page.getByTestId('p28-account-role-operator').click()
  await expect(page.getByTestId('p28-account-role-authorizer').getByRole('checkbox')).toBeDisabled()
  await page.getByTestId('p28-user-save').click()
  await expect(page.getByRole('row').filter({ hasText: username })).toBeVisible()
  const listing = await body<{ items: { accountId: string; orgId: string }[] }>(
    await page.request.get(prefix + '/admin/users', { params: { q: username } }), 200)
  const user = listing.items[0]!
  await page.getByRole('tab', { name: '工程岗位矩阵' }).click()
  await page.getByTestId('p28-inherit-' + user.accountId).click()
  await page.getByTestId('p28-role-' + user.accountId + '-operator').click()
  await page.getByTestId('p28-matrix-save-' + user.accountId).click()
  await expect(page.getByText('工程岗位已保存', { exact: true })).toBeVisible()
  const violation = await body<{ code: string }>(await page.request.put(prefix + '/project-members/' + user.accountId + '/roles', {
    headers: { 'X-Project-Id': official }, data: { projectRoles: ['operator', 'authorizer'] },
  }), 400)
  expect(violation.code).toBe('SOD_VIOLATION')

  const userBrowser = await page.context().browser()!.newContext()
  try {
    const viewer = await userBrowser.newPage()
    const login = (value: string) => viewer.request.post(prefix + '/auth/login', {
      data: { mode: 'password', username, password: value, projectId: official },
    })
    expect((await body<{ allowedRoles: string[] }>(await login(password), 200)).allowedRoles).toEqual(['viewer'])
    await viewer.goto('/settings/users-and-access')
    await expect(viewer).toHaveURL(/\/projects\/list$/)
    await openAvatar(viewer)
    await viewer.getByTestId('change-password').click()
    const rotated = newPassword()
    await field(viewer, 'current-password').fill(password)
    await field(viewer, 'new-password').fill(rotated)
    await field(viewer, 'confirm-password').fill(rotated)
    await viewer.getByTestId('submit-password-change').click()
    await expect(viewer).toHaveURL(/\/login$/)
    expect((await login(password)).status()).toBe(401)
    expect((await login(rotated)).status()).toBe(200)
  } finally { await userBrowser.close() }

  await page.getByRole('tab', { name: '服务令牌' }).click()
  await page.getByTestId('p28-token-create').click()
  await field(page, 'p28-token-name').fill(username)
  await page.getByTestId('p28-token-account').click()
  await page.getByRole('option').filter({ hasText: username }).click()
  await page.getByTestId('p28-token-submit').click()
  const tokenField = field(page, 'p28-plain-token')
  await expect(tokenField).toBeVisible()
  const bearer = await tokenField.inputValue()
  expect(bearer.startsWith('is3_svc_')).toBe(true)
  const service = await request.newContext({ baseURL, extraHTTPHeaders: { Authorization: 'Bearer ' + bearer } })
  try {
    expect((await service.get(prefix + '/projects')).status()).toBe(200)
    expect((await service.get(prefix + '/admin/users')).status()).toBe(403)
    await page.getByRole('button', { name: '完成', exact: true }).click()
    const row = page.getByRole('row').filter({ hasText: username })
    await row.getByRole('button', { name: '吊销', exact: true }).click()
    await page.getByRole('button', { name: '吊销令牌', exact: true }).click()
    await expect(row).toContainText('已吊销')
    expect((await service.get(prefix + '/projects')).status()).toBe(401)
  } finally { await service.dispose() }

  await page.getByRole('tab', { name: '单点登录与安全' }).click()
  await expect(page.getByTestId('p28-oidc')).toBeVisible()
  const previousOidc = await body<Record<string, unknown>>(await page.request.get(prefix + '/admin/sso/oidc'), 200)
  const testIssuer = process.env.IS3_R1_OIDC_ISSUER
  if (testIssuer && !previousOidc.hasClientSecret && !previousOidc.enabled) {
    await field(page, 'p28-oidc-issuer').fill(testIssuer)
    await page.getByTestId('p28-oidc-save').click()
    await expect(page.getByText('OIDC 配置已保存', { exact: true })).toBeVisible()
    try {
      await page.getByTestId('p28-oidc-test').click()
      await expect(page.getByTestId('p28-oidc-result')).toBeVisible({ timeout: 20_000 })
    } finally {
      const { hasClientSecret: _, clientSecretMask: __, ...saved } = previousOidc
      expect((await page.request.put(prefix + '/admin/sso/oidc', { data: saved })).status()).toBe(200)
    }
  }

  expect((await page.request.post(prefix + '/admin/users/' + user.accountId + '/status', { data: { status: 'disabled' } })).status()).toBe(204)
  expect((await page.request.put(prefix + '/admin/users/' + user.accountId, {
    data: { displayName: username, orgId: null, defaultRole: 'viewer', allowedRoles: ['viewer'] },
  })).status()).toBe(204)
  expect((await page.request.delete(prefix + '/admin/orgs/' + user.orgId)).status()).toBe(204)
})

test('R1 工程归档、对象引用拦截与 S3 文件回收站', async ({ page, baseURL }) => {
  await asBrowser(page, baseURL!)
  const tag = unique().toUpperCase()
  const projectId = 'PRJ-R1-' + tag
  const projectName = 'R1 验收工程 ' + tag
  const protectedResponse = await body<{ code: string }>(
    await page.request.post(prefix + '/projects/' + official + '/archive'), 403)
  expect(protectedResponse.code).toBe('PROTECTED_PROJECT')

  await body(await page.request.post(prefix + '/projects', { data: {
    projectId, name: projectName, nameEn: 'R1 acceptance ' + tag, caseId: 'R1',
    originLon: 121.5, originLat: 31.2, localCrs: 'EPSG:4326', verticalDatum: 'local',
  } }), 201)
  await body(await page.request.post(prefix + '/auth/login', { data: { mode: 'context', projectId } }), 200)
  await page.goto('/projects/list')
  await page.getByTestId('p01-edit-project').click()
  await field(page, 'p01-edit-name').fill(projectName + ' 已编辑')
  await field(page, 'p01-edit-description').fill('项目生命周期验证')
  await page.getByTestId('p01-edit-save').click()
  await expect(page.getByTestId('p01-current-project')).toContainText('项目生命周期验证')
  await page.getByTestId('p01-archive-project').click()
  await page.getByRole('button', { name: '归档工程', exact: true }).last().click()
  await expect(page.getByTestId('p01-archived-projects')).toContainText(projectId)
  const list = await body<{ items: { projectId: string }[] }>(await page.request.get(prefix + '/projects'), 200)
  expect(list.items.some(row => String(row.projectId) === projectId)).toBe(false)
  await page.getByTestId('p01-restore-' + projectId).click()
  await page.getByRole('button', { name: '恢复工程', exact: true }).last().click()
  await expect(page.getByTestId('p01-current-project')).toContainText('已编辑')

  await page.goto('/data/registry')
  await page.getByTestId('registry-open-create').click()
  const parent = 'R1-PARENT-' + tag
  await field(page, 'registry-direct-id').fill(parent)
  await field(page, 'registry-direct-name').fill('R1 上级对象')
  await page.locator('button[form="registry-direct-form"]').click()
  await expect(page.getByText(parent, { exact: true }).last()).toBeVisible()
  const child = 'R1-CHILD-' + tag
  await body(await page.request.post(prefix + '/objects', { data: { objectId: child, kind: 'point', name: 'R1 下属对象', parentId: parent } }), 201)
  const cycle = await body<{ code: string }>(await page.request.put(prefix + '/objects/' + parent, { data: { name: '环路', parentId: child } }), 400)
  expect(cycle.code).toBe('CYCLE_DETECTED')
  await page.reload()
  await field(page, 'registry-catalog-search').fill(parent)
  await page.getByTestId('registry-catalog-edit-' + parent).click()
  await field(page, 'registry-direct-description').fill('直编已核验')
  await page.locator('button[form="registry-direct-form"]').click()
  await page.getByTestId('registry-archive-' + parent).click()
  await expect(page.getByTestId('reference-check')).toContainText('409 REFERENCED_OBJECT')
  await expect(page.getByTestId('reference-check-table')).toContainText(child)
  await expect(page.getByTestId('reference-check-confirm')).toBeDisabled()
  await page.getByRole('button', { name: '关闭', exact: true }).click()
  await field(page, 'registry-catalog-search').fill(child)
  await page.getByTestId('registry-archive-' + child).click()
  await page.getByTestId('reference-check-confirm').click()
  await page.getByTestId('registry-archived-open').click()
  await page.getByTestId('registry-restore-' + child).click()
  await expect(page.getByTestId('registry-restore-' + child)).toBeHidden()

  await page.goto('/data/explorer')
  await expect(page.getByTestId('p06-storage')).toContainText('SeaweedFS / S3')
  const folder = 'r1-' + tag.toLowerCase()
  await page.getByTestId('p06-folder-create').click()
  await field(page, 'p06-folder-name').fill(folder)
  await page.getByTestId('p06-folder-save').click()
  await expect(page.getByRole('button', { name: folder, exact: true })).toBeVisible()
  const asset = 'R1-FILE-' + tag
  const payload = Buffer.from('iS3 R1 文件收发测试')
  const direct = process.env.IS3_R1_VERIFY_PUBLIC_ALIAS ? prefix + '/assets' : '/poc/v1/assets'
  await body(await page.request.post(direct, { headers: { 'Content-Type': 'application/octet-stream',
    'X-Asset-Id': asset, 'X-Asset-Version': '1', 'X-Asset-Media-Type': 'text/plain', 'X-Asset-Filename': 'test.txt' },
  data: payload }), 201)
  const contentPath = prefix + '/assets/' + asset + '/versions/1/content'
  const download = await page.request.get(contentPath)
  expect(download.status()).toBe(200)
  expect((await download.body()).equals(payload)).toBe(true)
  await page.reload()
  await page.getByTestId('p06-asset-' + asset).click()
  await page.getByTestId('p06-edit-file').click()
  await field(page, 'p06-file-name').fill('renamed.txt')
  await page.getByTestId('p06-file-folder').click()
  await page.getByRole('option', { name: '/' + folder, exact: true }).click()
  await page.getByTestId('p06-file-save').click()
  await expect(page.getByTestId('p06-asset-' + asset)).toContainText('renamed.txt')
  await page.getByTestId('p06-recycle-file').click()
  await page.getByTestId('reference-check-confirm').click()
  await page.getByTestId('p06-recycle').click()
  await page.getByTestId('p06-restore-' + asset).click()
  await expect(page.getByTestId('p06-restore-' + asset)).toBeHidden()
  expect((await page.request.get(contentPath)).status()).toBe(200)

  expect((await page.request.post(prefix + '/projects/' + projectId + '/archive')).status()).toBe(200)
  await body(await page.request.post(prefix + '/auth/login', { data: { mode: 'context', projectId: official } }), 200)
  const setup = await body<{ currentVersion: string }>(await page.request.get('/poc/v1/project-setup'), 200)
  const locked = await body<{ code: string; details: { references: unknown[] } }>(await page.request.delete(
    prefix + '/assets/PROJECT-SETUP/versions/' + setup.currentVersion, { params: { dryRun: true } }), 409)
  expect(locked.code).toBe('ASSET_IN_USE')
  expect(locked.details.references.length).toBeGreaterThan(0)
})

for (const [scenario, projectId] of Object.entries(projectIds) as [keyof typeof projectIds, string][]) {
  test('R1 官方示范工程回读 ' + projectId, async ({ page, baseURL }) => {
    await asBrowser(page, baseURL!, { role: 'viewer', project: scenario })
    const projects = await body<{ items: { projectId: string; status: string; isProtected: boolean }[] }>(
      await page.request.get(prefix + '/projects'), 200)
    expect(projects.items.find(item => String(item.projectId) === String(projectId)))
      .toMatchObject({ status: 'active', isProtected: true })
    const state = await body<{ currentVersion: string; generation: number }>(await page.request.get('/poc/v1/project-setup'), 200)
    expect(state.generation).toBeGreaterThan(0)
    const content = await body<Record<string, unknown>>(await page.request.get(prefix + '/assets/PROJECT-SETUP/versions/'
      + encodeURIComponent(state.currentVersion) + '/content'), 200)
    expect(Object.keys(content).length).toBeGreaterThan(0)
    const revision = await body<Record<string, unknown>>(await page.request.get(prefix + '/project-setup/revisions/'
      + encodeURIComponent(state.currentVersion)), 200)
    expect(revision).toEqual(content)
    await page.goto('/scenes/cockpit')
    await expect(page).toHaveURL(/\/scenes\/cockpit$/, { timeout: 25_000 })
    await expect(page.getByTestId('p17-view')).toBeVisible({ timeout: 25_000 })
  })
}
