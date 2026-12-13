import { expect, test, type Page } from '@playwright/test'
import { fixtureSession, setLocale, setTheme, switchBrowserProject, type ProjectCase, type Role } from './official-runtime'

async function openAssistant(page: Page, project: ProjectCase, role: Role = 'project_admin') {
  const requests: string[] = []
  await page.route('**/api/v1/**', route => {
    const resource = new URL(route.request().url()).pathname.slice('/api/v1/'.length)
    requests.push(resource)
    const data: Record<string, unknown> = {
      'assistant/models': [{ configured: true, enabled: true, preferred: true, provider: 'cloudflare_ai', model: 'test' }],
      'assistant/knowledge': { indexedSources: 0 },
      objects: [{ objectId: 'NS23', name: '隧道' }],
      scenes: [],
    }
    return route.fulfill({ json: data[resource] ?? [] })
  })
  await fixtureSession(page, [role], 'fixed', project)
  await page.goto('/agent/studio')
  const panel = page.getByTestId('assistant-panel')
  await expect(panel).toContainText('已配置')
  expect(requests).not.toContain('scenes')
  return {
    requests, panel, guide: page.getByTestId('assistant-scene-guide'),
    draft: panel.getByRole('button', { name: '生成蓝图', exact: true }),
    send: page.getByTestId('assistant-send'),
  }
}

test('组合模型无独立场景时说明原因，不引导用户去找发布按钮', async ({ page }) => {
  const { panel, draft, guide, send, requests } = await openAssistant(page, 'bridge')
  await draft.click()
  await expect(guide).toContainText('组合模型')
  await expect(guide.getByRole('link')).toHaveAttribute('href', '/help/index.html#blueprint-dag')
  await expect(guide.getByText('前往场景视图配置')).toHaveCount(0)
  await expect(send).toBeDisabled()
  await expect(panel).not.toContainText(/\bP\d\d\b/)
  await setTheme(page, 'dark')
  await setLocale(page, 'en-US')
  await expect(guide).toContainText('composite model')
  await expect(send).toBeDisabled()
  expect(requests).not.toContain('assistant/chat')
})

test('读取失败可重查，只有场景草稿时管理员可以前往场景视图配置', async ({ page }) => {
  const { draft, guide, send } = await openAssistant(page, 'water')
  let attempt = 0
  await page.route('**/api/v1/scenes', route => ++attempt === 1
    ? route.fulfill({ status: 503, json: { code: 'UNAVAILABLE' } })
    : route.fulfill({ json: [{ state: 'draft' }] }))
  await draft.click()
  await expect(guide).toContainText('暂时无法读取')
  await expect(send).toBeDisabled()
  await guide.getByRole('button', { name: '重新检查' }).click()
  await expect(guide).toContainText('数字孪生 → 场景视图配置')
  await expect(send).toBeDisabled()
  await guide.getByRole('button', { name: '前往场景视图配置' }).click()
  await expect(page).toHaveURL(/\/scenes\/studio/)
})

test('业务运行员不能代替管理员发布，只读岗位不能起草', async ({ page }) => {
  const { guide, draft, send } = await openAssistant(page, 'water', 'operator')
  await draft.click()
  await expect(guide).toContainText('工程与数据管理员')
  await expect(guide.getByText('前往场景视图配置')).toHaveCount(0)
  await expect(send).toBeDisabled()
  const viewer = await openAssistant(page, 'water', 'viewer')
  await expect(viewer.panel).toContainText('当前岗位可以查询')
  await expect(viewer.draft).toBeDisabled()
  expect(viewer.requests).not.toContain('scenes')
})

test('场景与对象不匹配时保留问题，提示更换或清空对象，隐藏无效重试', async ({ page }) => {
  const { panel, guide, draft, send } = await openAssistant(page, 'water')
  await page.route('**/api/v1/scenes', route => route.fulfill({ json: [{ state: 'published' }, { state: 'draft' }] }))
  await page.route('**/api/v1/assistant/chat', route => {
    expect(route.request().postDataJSON()).toMatchObject({ focus: 'blueprint', objectId: 'NS23' })
    return route.fulfill({ contentType: 'text/event-stream',
      body: 'event: failure\ndata: {"code":"AI_PUBLISHED_SCENE_REQUIRED","message":"P16"}\n\nevent: done\ndata: {}\n\n' })
  })
  await draft.click()
  await expect(guide).toContainText('1 个')
  await page.getByTestId('assistant-object').click()
  await page.getByRole('option', { name: /NS23/ }).click()
  const prompt = '帮我核对隧道场景'
  await page.getByTestId('assistant-question').fill(prompt)
  await send.click()
  await expect(panel.getByRole('alert')).toContainText('先清空')
  await expect(page.getByTestId('assistant-question')).toHaveValue(prompt)
  await expect(panel.getByText('重试', { exact: true })).toHaveCount(0)
  await expect(panel).not.toContainText('P16')
})

test('切换工程时丢弃上个工程迟到的场景列表', async ({ page }) => {
  const { panel, draft, guide, send } = await openAssistant(page, 'water')
  let release!: () => void
  const pending = new Promise<void>(resolve => { release = resolve })
  await page.route('**/api/v1/scenes', async route => {
    await pending
    await route.fulfill({ json: [{ state: 'published' }] })
  }, { times: 1 })
  await draft.click()
  await expect(guide).toContainText('正在检查')
  await expect(send).toBeDisabled()
  try {
    await switchBrowserProject(page, 'bridge')
    await expect(guide).toHaveCount(0)
    await expect(panel).toContainText('PRJ-BRIDGE')
  } finally { release() }
  await draft.click()
  await expect(guide).toContainText('组合模型')
  await expect(send).toBeDisabled()
})
