import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, test, type Locator } from '@playwright/test'
import { fixtureSession, fixtureSetup, pointPageFixture, sampleRequest, setLocale, setTheme, setupPath, setupStateFixture, switchCockpitView } from './official-runtime'

const draftState = { publicationId: 'PUB-01', version: '1', approval: 'draft', delivery: 'pending', mode: 'sandbox' }

test.beforeEach(async ({ page }) => {
  await page.route('**/{api,poc}/v1/**', async intercept => {
    const path = new URL(intercept.request().url()).pathname.replace(/^\/poc\/v1\//, '/api/v1/')
    if (path === '/api/v1/monitoring/alerts') return intercept.fulfill({ json: [] })
    if (path === '/api/v1/monitoring/alerts/stream') return intercept.fulfill({ contentType: 'text/event-stream', body: ': ok\n\n' })
    if (path === '/api/v1/project-setup') return intercept.fulfill({ json: setupStateFixture('PRJ-SHATIN') })
    if (setupPath.test(path)) {
      const setup = fixtureSetup('PRJ-SHATIN')
      return intercept.fulfill(setup ? { json: setup } : { status: 404, json: { code: 'NOT_FOUND' } })
    }
    if (path.endsWith('/auth/me')) {
      return intercept.fulfill({ json: {
        accountId: 'appearance-authorizer', username: 'reviewer.local', displayName: '王签发',
        orgUnit: '本地样例', role: 'authorizer', allowedRoles: ['authorizer'],
        projectId: 'PRJ-SHATIN', projectIds: ['PRJ-SHATIN'], siteMode: 'fixed',
      } })
    }
    if (path.endsWith('/projects')) {
      return intercept.fulfill({ json: { items: [{
        projectId: 'PRJ-SHATIN', name: '香港沙田防洪示范项目', nameEn: 'Sha Tin', caseId: 'water',
        spatial: { originLon: 114.1917, originLat: 22.3819, localCrs: 'SHATIN-ENU',
          verticalDatum: 'HKPD', cellSizeM: 5, defaultView: {} },
      }] } })
    }
    if (path === '/api/v1/results') return intercept.fulfill({ json: [{resultId:'RES-CRACK-01'}] })
    if (path === '/api/v1/iot/twin-bindings') return intercept.fulfill({ json: { bindings: [], products: [] } })
    if (path === '/api/v1/measurement-points' && intercept.request().method() === 'GET') {
      return intercept.fulfill({ json: pointPageFixture([]) })
    }
    if (path === '/api/v1/scenes' || path === '/api/v1/models/jobs') return intercept.fulfill({json:[]})
    if (path === '/api/v1/assets/DUTY-MAP/versions/1/content') {
      return intercept.fulfill({ path: resolve(process.cwd(), '../../samples/files/case-spatial/shatin/duty-map.json') })
    }
    if (path.endsWith('/publications/PUB-01')) {
      return intercept.fulfill({ json: draftState })
    }
    if (path.endsWith('/publications/PUB-01/versions/1/details')) {
      return intercept.fulfill({ json: {
        state: draftState, publication: sampleRequest('draftPublication'), draftBy: 'appearance-drafter', receipts: [],
      } })
    }
    if (path.endsWith('/GIS-SCENE/versions/1/content') || path.endsWith('/GIS-MAP/versions/1/content')
      || path.includes('/results/RES-')) {
      return intercept.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'stub' } })
    }
    throw new Error(`意外平台请求：${path}`)
  })
})

function luminance(cssColor: string) {
  const channels = cssColor.match(/[\d.]+/g)?.slice(0, 3).map(Number)
  if (channels?.length !== 3) throw new Error(`无法读取颜色 ${cssColor}`)
  const linear = channels.map(value => {
    const srgb = value / 255
    return srgb <= .04045 ? srgb / 12.92 : ((srgb + .055) / 1.055) ** 2.4
  })
  return .2126 * linear[0] + .7152 * linear[1] + .0722 * linear[2]
}

async function contrast(locator: Locator) {
  const [color, background, opacity] = await locator.evaluate(element => {
    const style = getComputedStyle(element)
    return [style.color, style.backgroundColor, style.opacity]
  })
  expect(opacity).toBe('1')
  const [high, low] = [luminance(color), luminance(background)].sort((a, b) => b - a)
  return (high + .05) / (low + .05)
}

test('签发主按钮、禁用态和状态标签在双主题保持可读', async ({ page }) => {
  await page.goto('/duty/issuance')
  const approve = page.getByTestId('p21-approve')
  for (const theme of ['dark', 'light'] as const) {
    await setTheme(page, theme)
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme)
    const revoke = page.getByTestId('p21-revoke')
    const reason = page.getByTestId('p21-reason')
    await reason.clear()
    await expect(revoke).toBeDisabled()
    expect(await contrast(revoke)).toBeGreaterThanOrEqual(4.5)
    await page.getByTestId('p21-load').click()
    await expect(approve).toBeEnabled()
    expect(await contrast(approve)).toBeGreaterThanOrEqual(4.5)
    await approve.hover()
    await expect(approve).toHaveCSS('background-color', theme === 'dark' ? 'rgb(118, 186, 255)' : 'rgb(9, 86, 158)')
    expect(await contrast(approve)).toBeGreaterThanOrEqual(4.5)
    await page.keyboard.press('Tab')
    await approve.focus()
    await expect(approve).toHaveCSS('outline-style', 'solid')
    await expect(approve).toHaveCSS('outline-width', '2px')
    const approval = page.getByTestId('p21-approval')
    await expect(approval).toHaveCSS('opacity', '1')
    expect(await contrast(approval)).toBeGreaterThanOrEqual(4.5)
    await reason.fill('本地对比度校验')
    await expect(revoke).toBeEnabled()
    expect(await contrast(revoke)).toBeGreaterThanOrEqual(4.5)
    await revoke.hover()
    await expect(revoke).toHaveCSS('background-color', theme === 'dark' ? 'rgb(255, 123, 123)' : 'rgb(185, 24, 44)')
    expect(await contrast(revoke)).toBeGreaterThanOrEqual(4.5)
  }
})

test('窄纵向视口展开全部导航时只滚动左栏', async ({ page }) => {
  await page.setViewportSize({ width: 1140, height: 510 })
  await page.goto('/duty/issuance')
  const sidebar = page.locator('#workspace-navigation')
  const menu = sidebar.locator('.shell-nav > .el-sub-menu')
  const readMain = () => page.locator('.shell-main').evaluate(element => element.scrollTop)
  const start = await readMain()
  for (const group of await menu.all()) {
    if (!(await group.getAttribute('class'))?.includes('is-opened')) {
      await group.locator(':scope > .el-sub-menu__title').click()
    }
  }
  await expect(sidebar.locator('.shell-nav > .el-sub-menu.is-opened')).toHaveCount(7)
  await expect(sidebar.locator('[aria-current="page"]')).toHaveText('预警签发')
  await expect(sidebar.locator('[aria-current="page"]')).toHaveAttribute('title', '双岗预警签发与终端回执')
  const sizes = await sidebar.evaluate(element => ({ actual: element.scrollHeight, visible: element.clientHeight,
    document: document.documentElement.scrollHeight, viewport: innerHeight }))
  expect(sizes.actual).toBeGreaterThan(sizes.visible)
  expect(sizes.document).toBe(sizes.viewport)
  expect(await readMain()).toBe(start)
  await sidebar.evaluate(element => { element.scrollTop = 0 })
  const groupLabel = await sidebar.locator('.nav-group-label').first().boundingBox()
  const itemLabel = await sidebar.locator('.nav-item-label:visible').first().boundingBox()
  expect((itemLabel?.x ?? 0) - (groupLabel?.x ?? 0)).toBeGreaterThanOrEqual(14)
  await sidebar.hover()
  await page.mouse.wheel(0, 150)
  await expect.poll(() => sidebar.evaluate(element => element.scrollTop)).toBeGreaterThan(0)
  await sidebar.evaluate(element => { element.scrollTop = element.scrollHeight })
  await sidebar.hover()
  await page.mouse.wheel(0, 550)
  expect(await readMain()).toBe(start)
  expect(await page.evaluate(() => scrollY)).toBe(0)
  await setLocale(page, 'en-US')
  await expect(sidebar.locator('[aria-current="page"]')).toHaveText('Issuance')
  await expect(page.getByRole('heading', { name: 'Issuance & Receipts', exact: true })).toBeVisible()
  await page.getByTestId('navigation-toggle').click()
  await expect(sidebar).toHaveCSS('width', '54px')
  await page.getByTestId('navigation-toggle').click()
  await expect(sidebar).toHaveCSS('width', '212px')
})

test('首页按全部工程对象先排序，再分页和检索', async ({ page }) => {
  await fixtureSession(page, ['viewer'], 'fixed', 'energy')
  await page.route('**/{api,poc}/v1/objects', route => route.fulfill({ json: Array.from({ length: 12 }, (_, index) => ({
    objectId: `OBJ-${String(index + 1).padStart(2, '0')}`,
    name: `楼宇 ${index + 1}`,
    kind: 'facility',
    parentId: 'AREA-SPL',
  })) }))
  await page.goto('/')
  const table = page.getByTestId('home-objects')
  const firstIdentifier = table.locator('tbody > tr > td:first-child').first()
  await expect(firstIdentifier).toHaveText('OBJ-01')
  await table.getByRole('columnheader', { name: /对象编码/ }).locator('.sort-caret.descending').click()
  await expect(firstIdentifier).toHaveText('OBJ-12')
  await page.getByRole('button', { name: '下一页', exact: true }).click()
  await expect(firstIdentifier).toHaveText('OBJ-02')
  const search = page.getByRole('textbox', { name: '搜索工程对象' })
  await search.fill('OBJ-11')
  await expect(firstIdentifier).toHaveText('OBJ-11')
  await search.fill('NO-SUCH-OBJECT')
  await expect(table).toContainText('没有匹配的工程对象。')
})


test('窄屏应急页的页眉动作可换行并完整显示', async ({ page }) => {
  await fixtureSession(page, ['operator'])
  const manifest = JSON.parse(readFileSync(resolve(process.cwd(), '../../samples/example-manifest.json'), 'utf8'))
  await page.route('**/runs/R-W01', route => route.fulfill({ json: { ingest:'ready', resultIds:[manifest.resultId] } }))
  await page.route('**/results/RES-W01/manifest', route => route.fulfill({ json:manifest }))
  await page.route('**/results/RES-W01/values?*', route => route.fulfill({ json: {
    sourceUnit:'m', sourceValue:0.12, quality:'valid', simulationTime:new URL(route.request().url()).searchParams.get('simulationTime'),
  } }))
  await page.route('**/observations?*', route => route.fulfill({ json:[] }))
  await page.route('**/assets/W15/versions/1/content', route => route.fulfill({ path:resolve(process.cwd(), '../../samples/files/depth-0815.asc'), contentType:'text/plain' }))
  for (const route of ['/duty/triage', '/duty/plans']) {
    await page.setViewportSize({ width: 1440, height: 980 })
    await page.goto(route)
    // 两页均以中文检查单行页眉，避免上一轮英文窄屏检查影响下一页。
    await setLocale(page, 'zh-CN')
    if (route === '/duty/triage') {
      await page.getByTestId('p19-inspect').click()
      await expect(page.getByTestId('p19-frame-0830')).toBeVisible()
    }
    const header = page.locator('.page-compact-header')
    const actions = header.locator('#is3-page-actions')
    await expect(actions.getByRole('button').first()).toBeVisible()
    await expect(header).toHaveCSS('height', '38px')

    await page.setViewportSize({ width: 390, height: 844 })
    for (const locale of ['zh-CN', 'en-US'] as const) {
      await setLocale(page, locale)
      await expect.poll(() => page.getByRole('main').evaluate(main => main.scrollWidth - main.clientWidth))
        .toBeLessThanOrEqual(1)
      const container = (await header.boundingBox())!
      for (const control of await actions.getByRole('button').all()) {
        const bounds = (await control.boundingBox())!
        expect(bounds.x + bounds.width).toBeLessThanOrEqual(container.x + container.width)
      }
    }
  }
})

test('V1.0.1 补丁：侧栏切换零报错、中等视口不折行、英文无 exercise 且大模型加载展示进度条', async ({ page }) => {
  const errors: string[] = []
  page.on('pageerror', error => errors.push(error.message))
  page.on('console', msg => { if (msg.type() === 'error') errors.push(msg.text()) })

  await fixtureSession(page, ['viewer'], 'fixed', 'bridge')
  await page.route('**/{api,poc}/v1/objects', route => route.fulfill({ json: [] }))
  await page.route('**/{api,poc}/v1/assets/BRIDGE/versions/1/content', route => route.fulfill({
    json: { frames: [['08:15', 0.002], ['08:30', 0.0032]] },
  }))
  await page.route('**/{api,poc}/v1/results/RES-CRACK-01/manifest', route => route.fulfill({
    json: { resultId: 'RES-CRACK-01', gridVersion: '1', modelVersion: '1', verticalDatum: 'LOCAL-Z', files: [] },
  }))
  const bridgeSpatialDir = resolve(process.cwd(), '../../samples/files/case-spatial/bridge')
  const bridgeScene = readFileSync(resolve(bridgeSpatialDir, 'scene.json'))
  const { crs, sources } = JSON.parse(bridgeScene.toString('utf8'))
  await page.route('**/{api,poc}/v1/assets/GIS-SCENE/versions/1/content', route => route.fulfill({
    status: 200,
    contentType: 'application/json',
    body: bridgeScene,
  }))
  await page.route('**/{api,poc}/v1/assets/GIS-MAP/versions/1/content', route => route.fulfill({
    status: 200,
    contentType: 'image/webp',
    body: readFileSync(resolve(bridgeSpatialDir, 'orthophoto.webp')),
  }))
  let releaseModel!: () => void
  const modelGate = new Promise<void>(resolve => { releaseModel = resolve })
  await page.route('**/{api,poc}/v1/assets/BRIDGE-FBX/versions/1/content', async route => {
    await modelGate
    await route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'stub' } })
  })
  await page.route('**/{api,poc}/v1/assets/BRIDGE-CRACK-FBX/versions/1/content', async route => {
    await modelGate
    await route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'stub' } })
  })

  await page.setViewportSize({ width: 1015, height: 900 })
  await page.goto('/')
  // 1. 连续折叠/展开侧栏不触发 el-menu indexPath 异常
  for (let i = 0; i < 4; i++) {
    await page.getByTestId('navigation-toggle').click()
  }
  // 2. 1015px 下首页统计卡标题保持单行不拆字
  const labelHeight = await page.locator('.home-statistics .stat-label').first().evaluate(el => el.getBoundingClientRect().height)
  expect(labelHeight).toBeLessThanOrEqual(28)

  // 3. P17 桥梁模型页眉不溢出、大模型下载态展示 Element Plus ElProgress 进度条
  await page.goto('/scenes/cockpit')
  const header = page.locator('.page-compact-header')
  const headerBox = (await header.boundingBox())!
  for (const btn of await header.locator('#is3-page-actions button').all()) {
    const box = (await btn.boundingBox())!
    expect(box.y + box.height).toBeLessThanOrEqual(headerBox.y + headerBox.height + 1)
  }
  await expect(page.getByTestId('fbx-progress').first()).toBeVisible()
  await expect(page.getByTestId('fbx-progress').first().locator('.el-progress')).toBeVisible()
  const floating = page.getByTestId('p17-details')
  await floating.getByRole('button', { name: '收起面板', exact: true }).click()
  await floating.getByRole('button', { name: '展开面板', exact: true }).click()
  releaseModel()

  // 切换语言后仍显示工程正射影像来源和坐标基准。
  await switchCockpitView(page, 'ortho')
  await setLocale(page, 'en-US')
  const geographic = page.getByTestId('p17-geographic-view')
  await expect(geographic).toHaveAttribute('data-state', 'ready')
  await expect(geographic).toContainText(`${sources.image} · ${crs}`)
  await expect(geographic).not.toContainText(/\bexercise\b/i)

  expect(errors.filter(e => e.includes('indexPath') || e.includes('TypeError'))).toEqual([])
})

test('页面右上角帮助入口在新窗口打开在线操作手册（登录页不显示）', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 })
  await page.goto('/duty/issuance')
  const helpBtn = page.getByTestId('topbar-help')
  const userMenu = page.getByTestId('user-menu')
  await expect(helpBtn).toBeVisible()
  await expect(helpBtn).toHaveText('帮助')
  await expect(helpBtn).toHaveAttribute('target', '_blank')
  await expect(helpBtn).toHaveAttribute('href', '/help/index.html')

  // 确认位于右上角（在用户菜单右侧且处于顶栏高度内）
  const topbarBox = (await page.locator('.shell-topbar').boundingBox())!
  const userBox = (await userMenu.boundingBox())!
  const helpBox = (await helpBtn.boundingBox())!
  expect(helpBox.x).toBeGreaterThanOrEqual(userBox.x + userBox.width)
  expect(helpBox.x + helpBox.width).toBeLessThanOrEqual(topbarBox.x + topbarBox.width)
  expect(helpBox.y + helpBox.height).toBeLessThanOrEqual(topbarBox.y + topbarBox.height)

  // 点击后在新窗口打开帮助页并成功渲染
  const [popup] = await Promise.all([
    page.waitForEvent('popup'),
    helpBtn.click(),
  ])
  await expect(popup).toHaveURL(url => url.pathname === '/help/index.html')
  await expect(popup.locator('h1')).toHaveText('正式版操作手册')
  const gettingStarted = popup.locator('section').filter({ has: popup.getByRole('heading', { name: '开始前', exact: true }) })
  const workbench = gettingStarted.getByRole('link', { name: 'iS3 工作台' })
  await expect(workbench).toHaveAttribute('href', '/login')
  expect(await workbench.evaluate((link: HTMLAnchorElement) => link.href)).toBe(new URL('/login', page.url()).href)
  await expect(gettingStarted).toContainText('每个案例各建一个工程')
  await expect(popup.locator('main')).not.toContainText(/docker compose|\.env\.example|部署步骤/i)
  await expect(popup.getByRole('link', { name: '下载配置 ZIP' })).toHaveCount(3)
  await popup.close()

  // 英文切换校验
  await setLocale(page, 'en-US')
  await expect(helpBtn).toHaveText('Help')
})
