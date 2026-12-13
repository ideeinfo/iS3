// 在已按图解手册重建的三个测试工程中，直接使用网页提供的蓝图做双账号验收。
const { chromium, expect } = require('../services/is3-web/node_modules/@playwright/test')
const fs = require('node:fs')
const path = require('node:path')

const origin = process.env.IS3_GUIDE_WEB || 'http://127.0.0.1:28380'
const prefix = process.env.IS3_GUIDE_PREFIX
const report = process.env.IS3_GUIDE_REPORT
const password = process.env.IS3_AUTH_SEED_PASSWORD
const serial = process.env.IS3_DAG_SERIAL || Date.now().toString(36).toUpperCase()
if (!prefix || !report || !password || !/^[A-Z0-9-]+$/.test(serial)) {
  throw Error('请指定测试工程前缀、证据目录、环境口令及有效的复测批次')
}

async function openStudio(browser, projectId, username, role) {
  const page = await browser.newPage({ viewport: { width: 1500, height: 960 }, locale: 'zh-CN' })
  const response = await page.request.post(origin + '/poc/v1/auth/login', {
    headers: { Origin: origin }, data: { mode: 'password', username, password, projectId, role },
  })
  expect(response.status(), projectId + ' · ' + role + ' 登录').toBe(200)
  await page.goto(origin + '/agent/studio?view=advanced')
  return page
}

async function press(page, button, endpoint, status) {
  const [reply] = await Promise.all([
    page.waitForResponse(r => new URL(r.url()).pathname === '/poc/v1' + endpoint && r.request().method() === 'POST'),
    page.getByTestId(button).click(),
  ])
  const body = await reply.json()
  if (reply.status() !== status) throw Error(`${endpoint} 返回 ${reply.status()}，预计 ${status}：${body.code || ''} ${body.message || ''}`)
  return body
}

async function fillDraft(page, draft) {
  await page.locator('textarea').fill(JSON.stringify(draft, null, 2))
}

async function confirm(page) {
  for (const check of await page.getByTestId('p23-confirm-item').all()) await check.click()
  await page.getByTestId('p23-human-confirm').click()
}

async function verifyCase(browser, key) {
  const project = prefix + '-' + key.toUpperCase()
  const assistant = await openStudio(browser, project, 'assistant', 'config_assistant')
  const reviewer = await openStudio(browser, project, 'data', 'data')
  const manual = await browser.newPage()
  try {
    await manual.goto(origin + '/help/index.html#dag-' + key)
    const example = manual.locator('#dag-' + key)
    await expect(example).toHaveJSProperty('open', true)
    const input = await example.locator('pre code').textContent()
    const draft = JSON.parse(input.replaceAll('DAG-' + key.toUpperCase() + '-01', 'DAG-' + key.toUpperCase() + '-' + serial))
    const graph = assistant.getByTestId('p23-dag')
    await fillDraft(assistant, draft)
    const preview = await press(assistant, 'p23-preview', '/blueprints/dry-run', 200)
    expect(preview.state, JSON.stringify(preview.pendingConfirmations)).toBe('dryRunPassed')
    expect(preview.matchedModelObjects).toBe(key === 'energy' ? 4 : 1)
    for (const [branch, label] of [['data', draft.dictionaries[0].dictCode], ['model', draft.modelJobs[0].jobId], ['iot', draft.iotTasks[0].taskCode]]) {
      await expect(graph.locator('[data-branch="' + branch + '"]')).toContainText(label)
    }
    await expect(graph).toContainText(draft.twinGroups[0].groupId)
    await expect(graph).toContainText(draft.sceneDraft.sceneId)
    const resources = assistant.getByTestId('p23-resource-graph')
    await resources.locator('summary').click()
    await expect(resources).toContainText(draft.modelJobs[0].sourceAsset.assetId)
    expect(preview.resourceGraph.projectId).toBe(project)
    expect(preview.resourceGraph.edges.some(e => e.relation === 'source' && e.target.kind === 'model')).toBeTruthy()
    expect(preview.resourceGraph.nodes.some(n => n.resource.kind === 'asset' && /^[0-9a-f]{64}$/.test(n.sha256))).toBe(true)
    await expect(assistant.getByTestId('p23-commit')).toBeDisabled()
    await assistant.screenshot({ path: path.join(report, 'dag-' + key + '-preview.png') })
    if (key === 'water') {
      const blocked = structuredClone(draft)
      blocked.blueprintId += '-CHECK'
      blocked.modelJobs[0].sourceAsset.assetId += '-ABSENT'
      await fillDraft(assistant, blocked)
      await expect(assistant.getByTestId('p23-stale')).toBeVisible()
      expect((await press(assistant, 'p23-preview', '/blueprints/dry-run', 200)).state).toBe('blocked')
      await expect(assistant.getByTestId('p23-blockers')).toContainText('-ABSENT')
      await expect(assistant.getByTestId('p23-commit')).toBeDisabled()
      await assistant.screenshot({ path: path.join(report, 'dag-water-blocked.png') })
    }
    await fillDraft(reviewer, draft)
    const second = await press(reviewer, 'p23-preview', '/blueprints/dry-run', 200)
    expect(preview.reviewAction.allowed).toBe(false)
    expect(second.reviewAction.allowed).toBe(true)
    expect(second.resourceGraph).toEqual(preview.resourceGraph)
    await expect(reviewer.getByTestId('p23-commit')).toBeDisabled()
    await confirm(reviewer)
    const result = await press(reviewer, 'p23-commit', '/blueprints/' + draft.blueprintId + '/commit', 201)
    expect(result).toMatchObject({ state: 'committed', sceneId: draft.sceneDraft.sceneId,
      parallelBranches: ['data:published', 'model:published', 'iot:online', 'twin:published'] })
    await expect(reviewer.getByTestId('p23-committed')).toContainText(result.sceneId)
    expect(result.resourceGraph).toEqual(preview.resourceGraph)
    if (key === 'water') await reviewer.screenshot({ path: path.join(report, 'dag-water-committed.png') })
    return { project, blueprint: draft.blueprintId, matched: preview.matchedModelObjects, result }
  } finally {
    await Promise.all([assistant.close(), reviewer.close(), manual.close()])
  }
}

async function main() {
  fs.mkdirSync(report, { recursive: true })
  const browser = await chromium.launch()
  try {
    const results = []
    for (const key of ['water', 'bridge', 'energy']) {
      const result = await verifyCase(browser, key)
      results.push(result)
      console.log(result.project, result.matched, result.result.state, result.result.sceneId)
    }
    fs.writeFileSync(path.join(report, 'dag-results.json'), JSON.stringify(results, null, 2) + '\n')
  } finally { await browser.close() }
}
main().catch(error => { console.error(error.stack || error.message); process.exitCode = 1 })
