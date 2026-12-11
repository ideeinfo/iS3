import { readFileSync } from 'node:fs'
import { expect, test, type Page } from '@playwright/test'
import { fixtureSetup, sampleRequest, setupPath, setupStateFixture, type Model } from './official-runtime'

test('多标签同步工程项目与退出，旧项目的写操作不重放', async ({ context }) => {
  const ids = ['PRJ-SHATIN', 'PRJ-BRIDGE']
  const names = ['同名配置样本', '同名配置样本']
  const projectLabels = ids.map((id, index) => names[index] + ' · ' + id)
  const items = [
    { projectId: ids[0], name: names[0], nameEn: 'Sha Tin', caseId: 'water',
      spatial: { originLon: 114.1917, originLat: 22.3819, localCrs: 'SHATIN-ENU', verticalDatum: 'HKPD', cellSizeM: 5, defaultView: {} } },
    { projectId: ids[1], name: names[1], nameEn: 'Urban Bridge', caseId: 'bridge',
      spatial: { originLon: 121.50, originLat: 31.28, localCrs: 'BRIDGE-ENU', verticalDatum: 'LOCAL', cellSizeM: null, defaultView: {} } },
  ]
  const seed = { accountId: 'A01', username: 'local.fixture', displayName: '宋物联', orgUnit: '本地样例',
    role: 'iot_engineer', allowedRoles: ['iot_engineer', 'viewer'], projectId: ids[0], projectIds: ids, siteMode: 'fixed' }
  let active: typeof seed | null = seed
  const { desiredState: _desiredState, ...listener } = sampleRequest<Model<'IotTaskRequest'>>('upsertIotTask')
  const { bindingTemplate } = JSON.parse(readFileSync(new URL('../../../samples/case.json', import.meta.url), 'utf8'))
  const product = { productId: listener.productId, version: listener.productVersion, dictionaryCode: listener.targetDictCode,
    template: bindingTemplate }
  const failedWrites: (string | undefined)[] = []
  const authHeaders: (string | undefined)[] = []

  await context.route('**/{api,poc}/v1/**', async intercept => {
    const request = intercept.request()
    const { pathname } = new URL(request.url())
    const scope = request.headers()['x-is3-session-context']
    if (pathname.startsWith('/poc/v1/auth/')) authHeaders.push(scope)
    if (pathname.endsWith('/auth/me')) {
      return intercept.fulfill(active ? { json: active } : { status: 401, json: { code: 'UNAUTHENTICATED' } })
    }
    if (pathname.endsWith('/auth/login')) {
      const body = request.postDataJSON()
      active = { ...seed, ...active, projectId: body.projectId, role: body.role }
      return intercept.fulfill({ json: active })
    }
    if (pathname.endsWith('/auth/logout')) {
      active = null
      return intercept.fulfill({ status: 204 })
    }
    const expected = active && `${active.accountId}:${active.projectId}:${active.role}`
    if (scope !== expected) {
      if (request.method() === 'POST') failedWrites.push(scope)
      return intercept.fulfill({ status: 409, json: { code: 'STALE_CONTEXT' } })
    }
    if (pathname.endsWith('/projects')) return intercept.fulfill({ json: { items } })
    if (pathname === '/api/v1/project-setup') return intercept.fulfill({ json: setupStateFixture(active!.projectId) })
    if (setupPath.test(pathname)) return intercept.fulfill({ json: fixtureSetup(active!.projectId) })
    if (pathname.endsWith('/objects')) return intercept.fulfill({ json: [] })
    if (pathname.endsWith('/iot/twin-bindings')) {
      return intercept.fulfill({ json: { products: active!.projectId === ids[0] ? [product] : [], bindings: [], channelBindings: [] } })
    }
    if (pathname === '/api/v1/iot/templates' && request.method() === 'GET') return intercept.fulfill({ json: [] })
    if (pathname === '/api/v1/iot/tasks' && request.method() === 'GET') {
      return intercept.fulfill({ json: active!.projectId === ids[0] ? [{ ...listener, state: 'draft' }] : [] })
    }
    throw new Error(`意外平台请求：${pathname}`)
  })

  const first = await context.newPage()
  const second = await context.newPage()
  await first.goto('/projects/list')
  await second.goto('/iot/products?catalog=gateway')

  async function chooseProject(page: Page, name: string) {
    await page.getByTestId('current-project').click()
    await page.getByRole('option', { name, exact: true }).click()
  }

  await chooseProject(first, projectLabels[1])
  await expect(second.getByTestId('current-project')).toContainText(projectLabels[1])
  await expect(second.getByTestId('p07-catalog')).toContainText('裂缝计')
  await chooseProject(first, projectLabels[0])
  await expect(second.getByTestId('current-project')).toContainText(projectLabels[0])
  await second.goto('/iot/products?catalog=gateway')
  await expect(second.getByTestId('p07-task-code')).toHaveValue(listener.taskCode)
  await expect(second.getByTestId('p07-online')).toBeEnabled()

  // 模拟其他客户端已经换了工程项目，当前标签页仍持有旧的项目上下文。
  active = { ...seed, projectId: ids[1] }
  const [blocked] = await Promise.all([
    second.waitForResponse(response => response.url().endsWith('/iot/tasks') && response.request().method() === 'POST'),
    second.getByTestId('p07-online').click(),
  ])
  expect(blocked.status()).toBe(409)
  await expect(second.getByTestId('current-project')).toContainText(projectLabels[1])
  await second.goto('/iot/products?catalog=gateway')
  await expect(second.getByTestId('p07-catalog')).toContainText('裂缝计')
  expect(failedWrites).toEqual(['A01:PRJ-SHATIN:iot_engineer'])

  await first.getByTestId('user-menu').click()
  await first.getByTestId('logout').click()
  await expect(second).toHaveURL(/\/login\?redirect=\/iot\/products/)
  expect(authHeaders.every(header => header === undefined)).toBe(true)
})
