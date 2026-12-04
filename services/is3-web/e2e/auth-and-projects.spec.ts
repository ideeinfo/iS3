import { expect, test } from '@playwright/test'
import { zhCN } from '../src/locales/zh-CN'
import { accounts, fixtureSession, isAccountRoute, openAvatar, projectIds, requiredEnv, setLocale, setTheme, switchBrowserProject, switchBrowserRole } from './official-runtime'

test('登录页的两种主题共用装饰图，窄屏可阅读表单', async ({ page }) => {
  await page.goto('/login')
  const artwork = page.locator('.sign-in-context')
  const picture = artwork.locator('img')
  await expect(artwork).toHaveText('')
  await expect(artwork).toHaveAttribute('aria-hidden', 'true')
  await expect(picture).toHaveAttribute('alt', '')
  await expect(picture).toHaveAttribute('src', /^data:image\/webp;/)
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'light')
  expect(await picture.evaluate(async img => {
    await img.decode()
    return img.naturalWidth
  })).toBeGreaterThan(0)

  const preferences = page.getByRole('button', { name: `${zhCN.theme} / ${zhCN.language}` })
  await preferences.click()
  await page.getByTestId('theme-options').getByText(zhCN.dark, { exact: true }).click()
  await expect(page.locator('html')).toHaveClass(/\bdark\b/)
  await expect(picture).toBeVisible()
  await preferences.click()

  await page.setViewportSize({ width: 390, height: 820 })
  await expect(artwork).toHaveCSS('height', '168px')
  await expect(page.getByRole('heading', { name: zhCN.loginTitle })).toBeVisible()
  await expect(page.getByTestId('login-username')).toBeEditable()
})

test('登录守卫、帐号快捷填入、项目和岗位切换、头像偏好与退出', async ({ page }) => {
  await page.goto('/projects/list')
  await expect(page).toHaveURL(/\/login\?redirect=/)
  expect(new URL(page.url()).searchParams.get('redirect')).toBe('/projects/list')
  await expect(page.locator('body')).not.toContainText('演练', { useInnerText: true })

  await page.getByRole('tab', { name: zhCN.ssoTab }).click()
  await expect(page.getByText(zhCN.ssoDescription, { exact: true })).toBeVisible()
  await page.getByRole('tab', { name: zhCN.passwordTab }).click()
  await page.getByRole('button', { name: /张卫东/ }).click()
  await expect(page.getByTestId('login-username')).toHaveValue(accounts.integrator)
  const password = page.getByTestId('login-password')
  await expect(password).toHaveValue('')
  await password.fill(requiredEnv('IS3_AUTH_SEED_PASSWORD'))
  await page.getByTestId('login-submit').click()
  await expect(page).toHaveURL(/\/projects\/list$/)
  await expect(page.getByTestId('user-menu')).toContainText('张卫东')
  await expect(page.locator('.shell-topbar')).toHaveCSS('height', '48px')
  await expect(page.locator('#workspace-navigation')).toHaveCSS('width', '212px')
  await expect(page.locator('.page-compact-header h1')).toHaveCSS('font-size', '15px')

  const cookies = await page.context().cookies(new URL('/poc/v1/auth/me', page.url()).href)
  expect(cookies.find(cookie => cookie.name === 'IS3_SESSION')).toMatchObject({ httpOnly: true, sameSite: 'Lax' })
  await expect(page.getByTestId('site-status')).toContainText('固定端')
  const node = await page.request.get('/poc/v1/auth/me', { headers: { 'X-Site': 'vehicle' } })
  expect(await node.json()).toMatchObject({ siteMode: 'fixed', projectId: projectIds.water })
  expect(await page.evaluate(() => sessionStorage.getItem('is3.session.r3'))).toBeNull()

  const projects = [
    ['bridge', '121.5000° E · 31.2800° N', 'AREA-BRIDGE'],
    ['energy', '121.4956° E · 31.2854° N', 'AREA-SPL'],
    ['water', '114.1917° E · 22.3819° N', 'AREA-01'],
  ] as const
  for (const [project, origin, root] of projects) {
    await switchBrowserProject(page, project)
    await expect(page.getByTestId('p01-origin')).toContainText(origin)
    const objects = await page.request.get('/poc/v1/objects')
    expect(objects.status()).toBe(200)
    const ids = (await objects.json() as { objectId: string }[]).map(item => item.objectId)
    expect(projects.map(([, , id]) => id).filter(id => ids.includes(id))).toEqual([root])
  }

  await switchBrowserRole(page, 'viewer')
  await expect(page.getByTestId('workspace-role-viewer')).toHaveAttribute('aria-pressed', 'true')
  await setTheme(page, 'light')
  await expect(page.locator('html')).not.toHaveClass(/\bdark\b/)
  await setTheme(page, 'dark')
  await expect(page.locator('html')).toHaveClass(/\bdark\b/)
  await setLocale(page, 'en-US')
  await expect(page.getByRole('heading', { name: 'Projects & Coordinates', exact: true })).toBeVisible()
  await setLocale(page, 'zh-CN')
  await expect(page.getByRole('heading', { name: '项目与坐标基准', exact: true })).toBeVisible()
  await page.goto('/scenes/studio')
  await expect(page.locator('#workspace-navigation')).toHaveCSS('width', '54px')
  await page.getByTestId('navigation-toggle').click()
  await expect(page.locator('#workspace-navigation')).toHaveCSS('width', '212px')

  await openAvatar(page)
  await page.getByTestId('logout').click()
  await expect(page).toHaveURL(/\/login$/)
  expect((await page.request.get('/poc/v1/auth/me')).status()).toBe(401)
  await page.goto('/scenes/studio')
  await expect(page).toHaveURL(/\/login\?redirect=/)
  expect(new URL(page.url()).searchParams.get('redirect')).toBe('/scenes/studio')
})

test('工作台按职责显示获授权岗位，窄屏换行，切岗失败时保留原岗位', async ({ page }) => {
  const grants = ['integrator', 'data', 'iot', 'adapter', 'research', 'duty', 'field', 'viewer']
  const session = await fixtureSession(page, grants)
  await page.route('**/poc/v1/**', async route => {
    const path = new URL(route.request().url()).pathname
    return isAccountRoute(path) ? route.fallback() : route.fulfill({ json: [] })
  })
  let releaseRejection = () => {}
  const rejection = new Promise<void>(resolve => { releaseRejection = resolve })
  const attempts: unknown[] = []
  await page.route('**/poc/v1/auth/login', async route => {
    attempts.push(route.request().postDataJSON())
    if (attempts.length > 1) return route.fallback()
    await rejection
    await route.fulfill({ status: 403, json: { code: 'FORBIDDEN_SCOPE' } })
  })

  await page.goto('/data/explorer')
  const bar = page.getByTestId('workspace-rolebar')
  const options = bar.getByRole('button')
  await expect(options).toHaveCount(4)
  await expect(page.getByTestId('workspace-role-authorizer')).toHaveCount(0)
  await expect(page.getByTestId('theme-options')).toBeHidden()
  await expect(bar.getByTestId('active-role')).toHaveText(zhCN.integrator)
  await setLocale(page, 'en-US')
  await setTheme(page, 'dark')
  await expect(bar.getByTestId('active-role')).toHaveText('Systems Integrator')

  for (const width of [1440, 760, 390, 320]) {
    await page.setViewportSize({ width, height: 720 })
    const sizes = await page.locator('.shell-topbar, .shell-rolebar, .role-option').evaluateAll(elements =>
      elements.map(element => {
        const bounds = element.getBoundingClientRect()
        return { target: element.getAttribute('data-testid') ?? element.className,
          left: bounds.left, right: bounds.right, top: bounds.top, width: element.clientWidth, contentWidth: element.scrollWidth }
      }))
    expect(sizes.filter(box => box.left < 0 || box.right > width + 1 || box.contentWidth > box.width + 1), `${width}px viewport`).toEqual([])
    if (width === 390) expect(new Set(sizes.slice(2).map(box => box.top)).size).toBeGreaterThan(1)
  }

  const projectRoles = page.locator('#is3-role-group-project')
  await projectRoles.click()
  const data = page.getByTestId('workspace-role-data')
  const group = page.getByTestId('authorized-role')
  await data.focus()
  await data.press('Enter')
  await expect(group).toHaveAttribute('aria-busy', 'true')
  await expect(data).toBeDisabled()
  await data.press('Enter')
  releaseRejection()
  await expect(page.getByText('Could not switch. Check your permissions for the project and role.')).toBeVisible()
  expect(attempts).toEqual([{ mode: 'context', projectId: projectIds.water, role: 'data' }])
  await expect(bar.getByTestId('active-role')).toHaveText('Systems Integrator')

  await switchBrowserRole(page, 'data')
  expect(attempts).toHaveLength(2)
  await expect(projectRoles).toBeFocused()
  await page.reload()
  await expect(bar.getByTestId('active-role')).toHaveAttribute('data-role', 'data')
  expect(session).toMatchObject({ accountId: 'UI-CONTRACT', projectId: projectIds.water, role: 'data' })
})

test('只有一个授权岗位时，顶栏直接显示当前岗位', async ({ page }) => {
  await fixtureSession(page, ['viewer'])
  await page.route('**/poc/v1/**', async route => {
    const path = new URL(route.request().url()).pathname
    return isAccountRoute(path) ? route.fallback() : route.fulfill({ json: [] })
  })
  await page.goto('/data/explorer')
  await expect(page.getByTestId('active-role')).toHaveText(zhCN.viewer)
  await expect(page.getByTestId('workspace-rolebar').getByRole('button')).toHaveCount(0)
  await openAvatar(page)
  await expect(page.getByTestId('logout')).toBeVisible()
  await expect(page.getByTestId('active-role')).toBeVisible()
})
