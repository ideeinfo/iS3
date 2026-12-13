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

const checklist = '请根据已发布的场景，列出查看沙田北入口积水深度需要核对的对象、图层和数据'

async function collectRequests(page: Page) {
  const sent: {question: string, focus: string}[] = []
  await page.route('**/api/v1/scenes', route => route.fulfill({ json: [{ state: 'published' }] }))
  await page.route('**/api/v1/assistant/chat', route => {
    sent.push(route.request().postDataJSON())
    return route.fulfill({ contentType: 'text/event-stream',
      body: 'event: delta\ndata: {"text":"SC-W 版本 1"}\n\nevent: done\ndata: {}\n\n' })
  })
  return sent
}

test('原句自动检查场景，显式仅查询不改原文，手动起草仍可用', async ({ page }) => {
  const { panel, draft, send, guide } = await openAssistant(page, 'water')
  const sent = await collectRequests(page)
  const box = page.getByTestId('assistant-question')
  await box.fill(checklist)
  await expect(guide).toContainText('1 个')
  await expect(panel).toContainText('将生成蓝图')
  expect(sent).toHaveLength(0)
  await send.click()
  await expect.poll(() => sent.length).toBe(1)
  expect(sent[0]).toMatchObject({ question: checklist, focus: 'blueprint' })
  await box.fill(checklist)
  await panel.getByRole('button', { name: '仅查询' }).click()
  await expect(box).toHaveValue(checklist)
  await expect(guide).toHaveCount(0)
  await expect(panel).toContainText('查询已发布场景，不生成蓝图')
  await send.click()
  await expect.poll(() => sent.length).toBe(2)
  expect(sent[1]).toMatchObject({ question: checklist, focus: 'chat' })
  await box.fill('请帮我看一下入口')
  await draft.click()
  await expect(box).toHaveValue('请帮我看一下入口')
  await expect(guide).toContainText('1 个')
})

test('普通查询、解释和否定句不误起草，中英文明确请求均能识别', async ({ page }) => {
  const { guide, send } = await openAssistant(page, 'water')
  const sent = await collectRequests(page)
  const input = page.getByTestId('assistant-question')
  for (const text of ['已发布场景有哪些图层？', '不要生成蓝图，' + checklist, '如何生成蓝图？', 'Do not draft a blueprint. List layers.']) {
    await input.fill(text)
    await expect(guide).toHaveCount(0)
    await send.click()
    await expect.poll(() => sent.at(-1)?.question).toBe(text)
    expect(sent.at(-1)?.focus).toBe('chat')
  }
  await input.fill('请生成一份监测蓝图')
  await expect(guide).toContainText('1 个')
  await setTheme(page, 'dark')
  await setLocale(page, 'en-US')
  await input.fill('List objects, layers and data to check in the published scene.')
  await expect(page.getByTestId('assistant-intent')).toContainText('Will draft')
  await input.fill('Draft a blueprint for this entrance')
  await expect(guide).toContainText('available')
})

test('只读用户只能查询，不能从链接进入高级配置', async ({ page }) => {
  const { guide, send } = await openAssistant(page, 'water', 'viewer')
  const sent = await collectRequests(page)
  await page.getByTestId('assistant-question').fill(checklist)
  await expect(guide).toHaveCount(0)
  await send.click()
  await expect.poll(() => sent[0]?.focus).toBe('chat')
  await page.goto('/agent/studio?view=advanced')
  await expect(page.getByTestId('assistant-panel')).toBeVisible()
  await expect(page.getByTestId('p23-switch-view')).toHaveCount(0)
  await expect(page.getByTestId('p23-blueprint')).toHaveCount(0)
})

test('高级配置独立显示，返回对话保留原问题和历史记录', async ({ page }) => {
  const { send, panel } = await openAssistant(page, 'water')
  await collectRequests(page)
  const box = page.getByTestId('assistant-question')
  const toggle = page.getByTestId('p23-switch-view')
  await expect(page.getByText(/MCP 能力清单|草案内容 JSON|下载蓝图 JSON 模板|人工复核与提交/)).toHaveCount(0)
  await box.fill('有什么已发布的场景？')
  await send.click()
  await expect(panel).toContainText('SC-W')
  await box.fill(checklist)
  await toggle.click()
  await expect(panel).toHaveCount(0)
  for (const id of ['p23-manifest', 'p23-blueprint', 'p23-commit']) await expect(page.getByTestId(id)).toBeVisible()
  await expect(page.getByText('下载蓝图 JSON 模板')).toBeVisible()
  await toggle.click()
  await expect(box).toHaveValue(checklist)
  await expect(panel).toContainText('SC-W')
  await expect(page.getByTestId('p23-blueprint')).toHaveCount(0)
})

test('从起草改为查场景时收起旧方案，仍可从历史回复打开', async ({ page }) => {
  const { panel, send } = await openAssistant(page, 'water')
  const draft = { blueprintId: 'BP-AI-SAMPLE', sceneDraft: { sceneId: 'SC-AI-SAMPLE', version: '1' },
    intentSummary: '核对入口', modelJobs: [], dictionaries: [], iotTasks: [], twinGroups: [], needsHumanConfirm: [] }
  await page.route('**/api/v1/scenes', route => route.fulfill({ json: [{ state: 'published' }] }))
  await page.route('**/api/v1/assistant/chat', route => {
    const answer = route.request().postDataJSON().focus === 'blueprint'
      ? 'event: blueprint\ndata: ' + JSON.stringify(draft) : 'event: delta\ndata: {"text":"SC-W"}'
    return route.fulfill({ contentType: 'text/event-stream', body: answer + '\n\nevent: done\ndata: {}\n\n' })
  })
  const box = page.getByTestId('assistant-question')
  await box.fill(checklist)
  await send.click()
  await expect(page.getByTestId('assistant-preview')).toBeVisible()
  await box.fill('已发布场景用到了哪些图层？')
  await send.click()
  await expect(page.getByTestId('assistant-answer')).toContainText('SC-W')
  await expect(page.getByTestId('assistant-blueprint')).toHaveCount(0)
  await panel.getByRole('button', { name: '打开蓝图' }).click()
  await expect(page.getByTestId('assistant-preview')).toBeVisible()
})

test('对话记录随可用高度伸缩，较小屏幕和蓝图提示下仍能直接发送', async ({ page }) => {
  const { send, guide } = await openAssistant(page, 'water')
  const log = page.getByTestId('assistant-conversation')
  const height = () => log.evaluate(element => element.clientHeight)
  await page.setViewportSize({ width: 1512, height: 982 })
  await page.evaluate(() => document.fonts.ready)
  const original = await height()
  await page.setViewportSize({ width: 1512, height: 1282 })
  expect(Math.abs(await height() - original - 300)).toBeLessThan(3)
  await collectRequests(page)
  await page.getByTestId('assistant-question').fill(checklist)
  await expect(guide).toContainText('1 个')
  for (const [width, height] of [[1920, 1080], [1366, 768], [1280, 720], [820, 1024]]) {
    await page.setViewportSize({ width, height })
    const bottom = await send.evaluate(element => Math.round(element.getBoundingClientRect().bottom))
    expect(bottom).toBeLessThanOrEqual(height)
    expect(bottom).toBeGreaterThan(height - 56)
    await expect(log).toBeInViewport({ ratio: 0.98 })
  }
})

test('长回复只滚动记录区，回看历史后发送新问题会回到最新一轮', async ({ page }) => {
  const { send } = await openAssistant(page, 'water')
  const box = page.getByTestId('assistant-question')
  const log = page.getByTestId('assistant-conversation')
  const answer = '北入口水尺观测记录\n'.repeat(80)
  await page.route('**/api/v1/assistant/chat', route => route.fulfill({ contentType: 'text/event-stream',
    body: 'event: delta\ndata: ' + JSON.stringify({ text: answer }) + '\n\nevent: done\ndata: {}\n\n' }))
  const sendTop = () => send.evaluate(element => element.getBoundingClientRect().top)
  const original = await sendTop()
  for (const question of ['查询入口水深', '再查询一次']) {
    await box.fill(question)
    await send.click()
    await expect(log.getByTestId('assistant-answer').last()).toContainText('水尺观测记录')
    await expect(send).toBeVisible()
    await expect.poll(() => log.evaluate(el => el.scrollHeight - el.clientHeight - el.scrollTop)).toBeLessThan(2)
    expect(await log.evaluate(el => el.scrollTop)).toBeGreaterThan(300)
    expect(Math.abs(await sendTop() - original)).toBeLessThan(2)
    await log.evaluate(el => { el.scrollTop = 0 })
    await expect(log.locator('article').first().locator('.assistant-user')).toBeInViewport()
  }
  await expect(log.locator('article')).toHaveCount(2)
})
