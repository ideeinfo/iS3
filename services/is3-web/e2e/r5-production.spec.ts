import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import { accepted, accounts, asBrowser, projectIds, requiredEnv, type Model } from './official-runtime'

test('R5 正式管理员登录、双前缀会话和 P28 入口', async ({ page, baseURL }) => {
  test.skip(!process.env.IS3_E2E_ADMIN_USERNAME, '需要正式安装的验收账号')
  const session = await asBrowser(page, baseURL!, { clock: null })
  expect(session.isPlatformAdmin).toBe(true)
  if (process.env.IS3_R5_FRESH === '1') {
    expect(session.projectId).toBe('PRJ-WORKSPACE')
    expect(session.projectIds).toContain('PRJ-WORKSPACE')
    expect(session.projectIds.filter(project => Object.values(projectIds).some(id => id === project))).toEqual([])
    const content = await page.request.get('/api/v1/open/assets')
    expect(content.status()).toBe(200)
    expect(await content.json()).toEqual([])
    const setup = await page.request.get('/api/v1/project-setup')
    expect(setup.status()).toBe(200)
    expect(await setup.json()).toMatchObject({ generation: 0 })
  }

  const cookiePaths = async () => (await page.context().cookies())
    .filter(item => item.name === 'IS3_SESSION').map(item => item.path).sort()
  expect(await cookiePaths()).toEqual(['/api/v1', '/poc/v1'])
  expect((await page.request.get('/poc/v1/auth/me')).status()).toBe(200)
  expect((await page.request.get('/api/v1/auth/me')).status()).toBe(200)
  const request = page.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/admin/users')
  await page.goto('/settings/users-and-access')
  await expect(page.getByTestId('p28-page')).toBeVisible({ timeout: 30_000 })
  expect((await request).status()).toBe(200)

  expect((await page.request.post('/api/v1/auth/logout')).status()).toBe(204)
  expect(await cookiePaths()).toEqual([])
  for (const prefix of ['/api/v1', '/poc/v1']) {
    expect((await page.request.get(prefix + '/auth/me')).status()).toBe(401)
  }
  if (process.env.IS3_R5_PRIOR_TRIAL_PASSWORD) {
    expect((await page.request.post('/api/v1/auth/login', { data: {
      mode: 'password', username: accounts.viewer, password: requiredEnv('IS3_R5_PRIOR_TRIAL_PASSWORD'),
    } })).status()).toBe(401)
  }
})

test('R5 用独立正式只读账号从公网回读三个官方工程', async ({ page, browser, baseURL }) => {
  test.skip(process.env.IS3_R5_VERIFY_OFFICIAL !== '1', '只在带现有官方工程的固定端运行')
  test.setTimeout(150_000)
  await asBrowser(page, baseURL!, { clock: null })
  const username = 'r5-official-viewer-' + randomUUID().slice(0, 8)
  const password = 'Viewer5-' + randomUUID()
  const ids = Object.values(projectIds)
  const account = await accepted<{ accountId: string }>(await page.request.post('/api/v1/admin/users', { data: {
    username, displayName: username, principalType: 'human', defaultRole: 'viewer', allowedRoles: ['viewer'],
    initialPassword: password, projectIds: ids,
  } }), 201)
  const readOnly = await browser.newContext({ ignoreHTTPSErrors: process.env.IS3_E2E_LOCAL_TLS === '1' })
  try {
    const viewer = await readOnly.newPage()
    for (const projectId of ids) {
      await asBrowser(viewer, baseURL!, { role: 'viewer', username, password, projectId, clock: null })
      const projects = await accepted<Model<'ProjectList'>>(await viewer.request.get('/api/v1/projects'), 200)
      expect(projects.items.find(item => String(item.projectId) === String(projectId)))
        .toMatchObject({ status: 'active', isProtected: true })
      const state = await accepted<{ currentVersion: string; generation: number }>(
        await viewer.request.get('/api/v1/project-setup'), 200)
      expect(state.generation).toBeGreaterThan(0)
      const version = encodeURIComponent(state.currentVersion)
      const document = await accepted<Record<string, unknown>>(
        await viewer.request.get('/api/v1/assets/PROJECT-SETUP/versions/' + version + '/content'), 200)
      expect(Object.keys(document).length).toBeGreaterThan(0)
      const effective = await accepted<Record<string, unknown>>(
        await viewer.request.get('/api/v1/project-setup/revisions/' + version), 200)
      expect(effective).toEqual(document)
      await viewer.goto(new URL('/scenes/cockpit', baseURL).href)
      await expect(viewer.getByTestId('p17-view')).toBeVisible({ timeout: 30_000 })
    }
  } finally {
    await readOnly.close()
    expect((await page.request.post('/api/v1/admin/users/' + account.accountId + '/status',
      { data: { status: 'disabled' } })).status()).toBe(204)
  }
})
