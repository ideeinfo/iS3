import { readFileSync } from 'node:fs'
import { randomUUID } from 'node:crypto'
import { expect, request, test, type APIRequestContext } from '@playwright/test'
import { accepted, asBrowser, requiredEnv, setTheme, type Model, type Role } from './official-runtime'

const { pages } = JSON.parse(readFileSync(new URL('../../../ui-routes-spec.json', import.meta.url), 'utf8')) as {
  pages: { pageId: string; routePath: string }[]
}
const themes = ['dark', 'light'] as const
const locales = ['zh-CN', 'en-US'] as const
const pageRoles: Partial<Record<string, Role>> = {
  P01: 'project_admin', P05: 'project_admin', P06: 'project_admin', P28: 'project_admin', P11: 'operator', P12: 'operator', P13: 'operator',
  P14: 'operator', P19: 'operator', P20: 'operator', P21: 'operator', P22: 'operator', P23: 'project_admin', P24: 'project_admin',
}
const colorPairs = [
  ['--text', '--bg'], ['--text', '--panel'], ['--muted', '--panel'],
  ['--accent', '--panel'], ['--accent-contrast', '--accent'],
  ['--success', '--panel'], ['--warning', '--panel'], ['--danger', '--panel'],
] as const

const production = Boolean(process.env.IS3_E2E_ADMIN_USERNAME)
const browserAccounts = new Map<Role, { username: string; password: string; projectId: string }>()
const accountIds: string[] = []
let administration: APIRequestContext | undefined

test.beforeAll(async ({ baseURL }) => {
  if (!production) return
  administration = await request.newContext({ baseURL, ignoreHTTPSErrors: process.env.IS3_E2E_LOCAL_TLS === '1' })
  const session = await accepted<Model<'AuthSession'>>(await administration.post('/api/v1/auth/login', { data: {
    mode: 'password', username: requiredEnv('IS3_E2E_ADMIN_USERNAME'), password: requiredEnv('IS3_E2E_ADMIN_PASSWORD'),
    projectId: process.env.IS3_E2E_ADMIN_PROJECT,
  } }), 200)
  for (const role of ['viewer', 'operator'] as const) {
    const username = 'r5-matrix-' + role + '-' + randomUUID().slice(0, 8)
    const password = 'Matrix5-' + randomUUID()
    const user = await accepted<{ accountId: string }>(await administration.post('/api/v1/admin/users', { data: {
      username, displayName: username, principalType: 'human', defaultRole: role,
      allowedRoles: role === 'operator' ? ['operator', 'viewer'] : ['viewer'],
      initialPassword: password, projectIds: [session.projectId],
    } }), 201)
    accountIds.push(user.accountId)
    browserAccounts.set(role, { username, password, projectId: session.projectId })
  }
})

test.afterAll(async () => {
  if (!administration) return
  try {
    for (const id of accountIds) {
      const result = await administration.post('/api/v1/admin/users/' + id + '/status', { data: { status: 'disabled' } })
      expect(result.status()).toBe(204)
    }
  } finally {
    await administration.dispose()
  }
})

function luminance(hex: string) {
  const digits = hex.replace(/^#/, '')
  const rgb = (digits.length === 3 ? digits.replace(/(.)/g, '$1$1') : digits).match(/.{2}/g)
  if (!rgb || rgb.length !== 3 || !/^[\da-f]+$/i.test(digits)) throw new Error(`Invalid color: ${hex}`)
  const linear = rgb.map(digit => {
    const s = parseInt(digit, 16) / 255
    return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4
  })
  return 0.2126 * linear[0]! + 0.7152 * linear[1]! + 0.0722 * linear[2]!
}

for (const { pageId, routePath } of pages) {
  for (const theme of themes) {
    for (const locale of locales) {
      test(`${pageId} ${routePath} · ${theme} · ${locale}`, async ({ page, baseURL }) => {
        const role = pageRoles[pageId] ?? 'viewer'
        await asBrowser(page, baseURL!, { theme, locale, role,
          ...(production ? { clock: null, ...browserAccounts.get(role) } : { project: pageId === 'P22' ? 'bridge' : 'water' }) })
        const errors: string[] = []
        const disallowed: string[] = []
        page.on('pageerror', error => errors.push(error.message))
        page.on('console', message => { if (message.type() === 'error') errors.push(message.text()) })
        page.on('request', request => {
          if (!['fetch', 'xhr'].includes(request.resourceType())) return
          const url = new URL(request.url())
          const sameSite = url.origin === new URL(page.url()).origin
          if (url.protocol === 'blob:' && sameSite) return
          const platform = /^\/(?:api|poc)\/v1\//.test(url.pathname)
          const cesium = /^\/assets\/cesium\/(Assets|ThirdParty|Widgets|Workers)\//u.test(url.pathname)
          if (!sameSite || (!platform && !cesium)) disallowed.push(url.pathname)
        })
        await page.goto(routePath)
        expect(new URL(page.url()).pathname).toBe(routePath)
        const root = page.locator('html')
        await expect(root).toHaveAttribute('data-theme', theme)
        await expect(root).toHaveAttribute('lang', locale)
        const main = page.getByRole('main')
        await expect(main.getByRole('heading', { level: 1 })).toBeVisible()
        await expect(main.locator('.shell-page > :first-child')).toBeVisible()
        const headings = await main.getByRole('heading', { level: 1 }).allTextContents()
        expect(headings).toHaveLength(1)
        expect(headings[0]).toMatch(locale === 'zh-CN' ? /\p{Script=Han}/u : /[a-z]/i)
        if (locale === 'en-US') expect(headings[0]).not.toMatch(/\p{Script=Han}/u)
        const interfaceLabels = await main.locator('h1:visible,h2:visible,h3:visible, button:visible, label:visible')
          .evaluateAll(elements => elements.map(element => {
            const copy = element.cloneNode(true) as HTMLElement
            copy.querySelectorAll('[data-is3-source-label]').forEach(sourceLabel => sourceLabel.remove())
            return copy.textContent?.trim() ?? ''
          }))
        expect(interfaceLabels.filter(value => /\{\{.+\}\}|^(?:common|nav|scene|duty|workbench|page|errors)\.[\w.]+$/.test(value))).toEqual([])
        if (locale === 'en-US') {
          expect(interfaceLabels.filter(value => /\p{Script=Han}/u.test(value))).toEqual([])
        }
        if (['P19', 'P20', 'P21'].includes(pageId)) {
          await expect(main.getByTestId('r3-operational')).toBeVisible()
          await expect(main.getByTestId('r3-sandbox')).toBeVisible()
          await expect(main.locator('.shell-page')).not.toContainText(/演练|\b(?:exercise|training)\b/i, { useInnerText: true })
        } else {
          await expect(page.locator('body')).not.toContainText(/演练|\b(?:exercise|training)\b/i, { useInnerText: true })
        }
        const visibleLabels = await page.locator('h1:visible,h2:visible,h3:visible,button:visible,[role="menuitem"]:visible,[aria-label*="readcrumb"] a:visible').allTextContents()
        expect(visibleLabels.filter(value => /^\s*P(?:0[1-9]|1\d|2[0-4])\b/.test(value))).toEqual([])

        const tokens = await root.evaluate((element, pairs) => {
          const styles = getComputedStyle(element)
          return Object.fromEntries([...new Set(pairs.flat())].map(name => [name, styles.getPropertyValue(name).trim()]))
        }, colorPairs)
        for (const [foreground, background] of colorPairs) {
          const levels = [luminance(tokens[foreground]), luminance(tokens[background])].sort((a, b) => b - a)
          expect((levels[0]! + 0.05) / (levels[1]! + 0.05), `${foreground} on ${background}`).toBeGreaterThanOrEqual(4.5)
        }

        const chart = main.locator('[data-is3-chart]').first()
        if (pageId === 'P10') {
          const refresh = main.getByTestId('p10-refresh')
          if (production && !await refresh.count()) {
            await expect(main.getByTestId('r3-series-query')).toBeDisabled()
          } else {
            await refresh.click()
            await expect(chart).toBeVisible()
          }
        }
        if (await chart.count()) {
          const palette = () => root.evaluate(element => {
            const styles = getComputedStyle(element)
            return ['--accent', '--success', '--warning', '--danger'].map(key => styles.getPropertyValue(key).trim()).join(',')
          })
          const previous = await palette()
          await expect(chart).toHaveAttribute('data-theme-palette', previous)
          await expect(chart.locator('canvas').first()).toBeVisible()
          await setTheme(page, theme === 'dark' ? 'light' : 'dark')
          await expect(root).toHaveAttribute('data-theme', theme === 'dark' ? 'light' : 'dark')
          const updated = await palette()
          expect(updated).not.toBe(previous)
          await expect(chart).toHaveAttribute('data-theme-palette', updated)
        }
        expect(errors).toEqual([])
        expect(disallowed).toEqual([])
      })
    }
  }
}
