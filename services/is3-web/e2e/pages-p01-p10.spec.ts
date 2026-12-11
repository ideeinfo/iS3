import { createHash, randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { expect, test, type Page, type Route } from '@playwright/test'
import { spectrum } from '../src/views/iot/signalSpectrum'
import { asBrowser, fixtureSession, fixtureSetup, isAccountRoute, pointPageFixture, requiredEnv, setLocale, setTheme, setupPath, setupStateFixture, switchBrowserProject, switchBrowserRole, projectIds, type ProjectCase } from './official-runtime'

const sample = (path: string) => readFileSync(new URL(`../../../samples/${path}`, import.meta.url))
const geometry = sample('files/display.gltf')
const buildingHistory = sample('files/case-spatial/siping/building-electricity-history.json')
const registrySample = sample('files/case-spatial/shatin/registry-review.csv')
const depth = sample('files/depth-0815.asc')
const facilities = [
  { objectId: 'AREA-01', parentId: null, kind: 'area', name: '沙田' },
  { objectId: 'FAC-001', parentId: 'AREA-01', kind: 'facility', name: '北通道' },
  { objectId: 'ENT-01', parentId: 'FAC-001', kind: 'entrance', name: '北入口' },
  { objectId: 'PT-01', parentId: 'ENT-01', kind: 'monitor_point', name: '北入口水尺' },
  { objectId: 'PT-02', parentId: 'ENT-01', kind: 'monitor_point', name: '第二台水尺' },
  { objectId: 'SPAN-01', parentId: null, kind: 'span', name: '中跨' },
  { objectId: 'SPL_088', parentId: null, kind: 'facility', name: '衷和楼' },
]
const assets = JSON.parse(sample('assets.json').toString()) as { assetId: string; file: string; version: string; byteSize: number; sha256: string; mediaType: string }[]
const seeded = JSON.parse(sample('project-assets.json').toString()) as Record<string, {
  sampleAssetIds: string[]; scopedAssets: typeof assets
}>
function fixtureAssets(caseId: ProjectCase) {
  const entry = seeded[projectIds[caseId]]
  const shared = assets.filter(asset => entry.sampleAssetIds.includes(asset.assetId))
  const exact = new Map([...shared, ...entry.scopedAssets].map(asset => [asset.assetId + '@' + asset.version, asset]))
  return [...exact.values()].map(({ file, ...asset }) => ({ ...asset, fileName:file.split('/').at(-1) }))
}
const fixtureObjectIds: Record<ProjectCase, string[]> = {
  water: ['AREA-01', 'FAC-001', 'ENT-01', 'PT-01', 'PT-02'],
  bridge: ['SPAN-01'],
  energy: ['SPL_088'],
}

const entranceDictionary = {
  dictCode: 'facility_entrance', version: '1', kind: 'general', label: '入口台账',
  fields: [{ code: 'name', name: '名称', dataType: 'string', tag: 'attr' }],
}

const denied = { code: 'FORBIDDEN_SCOPE', message: 'Fixture denies the requested scope' }

async function expectFullWidthWithCollapsedWings(page: Page, id: 'p02' | 'p09') {
  const region = page.getByTestId(`${id}-page`)
  const canvas = region.getByTestId(id === 'p02' ? 'p02-viewport' : 'p09-geometry').locator('canvas')
  await expect(canvas).toBeVisible()
  const collapse = region.getByRole('button', { name: '收起面板', exact: true })
  await expect(collapse).toHaveCount(2)
  await collapse.first().click()
  await collapse.first().click()
  await expect(region.getByRole('button', { name: '展开面板', exact: true })).toHaveCount(2)
  await expect.poll(async () => {
    const [view, main] = await Promise.all([canvas.boundingBox(), page.getByRole('main').boundingBox()])
    return view && main ? view.width / main.width : 0
  }).toBeGreaterThanOrEqual(0.85)
}

type Handler = (route: Route, url: URL) => Promise<unknown> | undefined
async function platform(page: Page, handler: Handler) {
  await page.route('**/{api,poc}/v1/**', async route => {
    const request = route.request()
    const url = new URL(request.url())
    if (isAccountRoute(url.pathname)) return route.fallback()
    expect(request.headers().authorization).toBeUndefined()
    const intercepted = handler(route, url)
    if (intercepted) { await intercepted; return }
    if (request.method() === 'GET' && url.pathname === '/api/v1/models/jobs') { await route.fulfill({ json: [] }); return }
    if (url.pathname === '/api/v1/iot/templates' && request.method() === 'GET') { await route.fulfill({ json: [] }); return }
    if (url.pathname === '/api/v1/iot/twin-bindings') { await route.fulfill({ json: { bindings: [], products: [] } }); return }
    if (url.pathname === '/api/v1/measurement-points') { await route.fulfill({json:pointPageFixture(facilities)}); return }
    if (url.pathname === '/api/v1/objects') { await route.fulfill({ json: facilities }); return }
    if (url.pathname === '/api/v1/open/assets') {
      expect(url.searchParams.has('assetId')).toBe(false)
      await route.fulfill({ json: fixtureAssets('water') })
      return
    }
    if (url.pathname === '/api/v1/assets/DISPLAY/versions/1/content') {
      await route.fulfill({ body: geometry, headers: { 'Content-Length': String(geometry.length) } })
      return
    }
    throw new Error(`Unexpected platform request ${request.method()} ${url.pathname}`)
  })
}
function observation(pointId: string, minute: string, amount: number | null, unit: 'm' | 'mm' = 'm', late = false) {
  return { pointId, sampledAt: `2026-11-16T08:${minute}:00+08:00`, receivedAt: '2026-11-16T08:35:00+08:00',
    value: amount, rawValue: amount === null || unit === 'mm' ? amount : Math.round(amount * 1000),
    rawUnit: 'mm', unit, quality: amount === null ? 'missing' : late ? 'late' : 'good', templateVersion: '1' }
}

test('P01 switches all three cases and validates the coordinates locally', async ({ page }) => {
  const session = await fixtureSession(page, ['project_admin', 'viewer'])
  const queries: string[] = []
  await platform(page, (route, url) => {
    queries.push(url.pathname)
    const active = Object.entries(projectIds).find(([, id]) => id === session.projectId)![0] as ProjectCase
    if (url.pathname.endsWith('/open/assets')) return route.fulfill({ json: fixtureAssets(active) })
    if (!url.pathname.endsWith('/objects')) return
    const roots = new Set(fixtureObjectIds[active])
    return route.fulfill({ json: facilities.filter(object => roots.has(String(object.objectId))) })
  })
  const assetCount = (project: ProjectCase) => fixtureAssets(project).length
  const writes: string[] = []
  page.on('request', request => { if (request.method() === 'POST' && !isAccountRoute(new URL(request.url()).pathname)) writes.push(request.url()) })
  await page.goto('/projects/list')
  await expect(page.getByTestId('p01-objects')).toContainText('AREA-01')
  await expect(page.getByTestId('p01-assets')).toContainText(String(assetCount('water')))
  for (const [caseId, id, origin] of [['bridge', 'SPAN-01', '31.28'], ['energy', 'SPL_088', '31.2854'], ['water','AREA-01','22.3819']]) {
    await switchBrowserProject(page, caseId as ProjectCase)
    await expect(page.getByTestId('p01-objects')).toContainText(id)
    await expect(page.getByTestId('p01-origin')).toContainText(origin)
    const current = page.getByTestId('p01-current-project')
    await expect(current).toContainText(projectIds[caseId as ProjectCase])
    for (const other of Object.values(projectIds).filter(candidate => candidate !== projectIds[caseId as ProjectCase])) {
      await expect(current).not.toContainText(other)
    }
    await expect(page.getByTestId('p01-assets')).toContainText(String(assetCount(caseId as ProjectCase)))
  }
  await page.getByTestId('p01-check').click()
  await page.getByTestId('p01-latitude').fill('91')
  await page.getByTestId('p01-validate').click()
  await expect(page.getByText('请填写 -90 至 90 的坐标值')).toBeVisible()
  await page.getByTestId('p01-latitude').fill('22.3819')
  await page.getByTestId('p01-validate').click()
  await expect(page.getByText('经纬度符合范围。')).toBeVisible()
  expect(queries.filter(path => path.endsWith('/objects'))).toHaveLength(4)
  expect(writes).toEqual([])
})

test('P01 distinguishes application permissions, retries and an empty asset catalog', async ({ page }) => {
  await fixtureSession(page, ['project_admin', 'viewer'], 'fixed', 'energy')
  let state: 'forbidden' | 'unavailable' | 'empty' = 'forbidden'
  let objectReads = 0
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/objects')) objectReads++
    if (!url.pathname.endsWith('/open/assets')) return
    if (state === 'forbidden') return route.fulfill({ status: 403, json: denied })
    if (state === 'unavailable') return route.fulfill({ status: 503, contentType: 'text/html', body: '<h1>Unavailable</h1>' })
    return route.fulfill({ json: [] })
  })

  const assetsTag = page.getByTestId('p01-assets')
  const objects = page.getByTestId('p01-objects')
  await page.goto('/projects/list')
  await expect(objects).toContainText('SPL_088')
  await expect(page.getByText('部分项目数据不可用，请核对查看与开放资产权限。')).toHaveCount(0)
  await expect(assetsTag).toHaveText('未读取')
  await expect(page.getByText('当前会话无权读取此项目的受控资产目录。')).toBeVisible()
  await expect(page.getByTestId('p01-asset-search')).toHaveCount(0)
  await expect(page.getByTestId('p01-asset-retry')).toHaveCount(0)

  state = 'forbidden'
  await switchBrowserProject(page, 'bridge')
  await expect(page.getByText('当前会话无权读取此项目的受控资产目录。')).toBeVisible()
  await expect(assetsTag).toHaveText('未读取')
  await expect(page.getByText('公网入口不提供受控资产目录，请从内网打开同一地址。')).toHaveCount(0)

  state = 'unavailable'
  await switchBrowserProject(page, 'energy')
  await expect(page.getByText('暂时无法读取受控资产目录，请重试。')).toBeVisible()
  await expect(assetsTag).toHaveText('未读取')
  await expect(objects).toContainText('SPL_088')
  const readsBeforeRetry = objectReads
  state = 'empty'
  await page.getByTestId('p01-asset-retry').click()
  await expect(assetsTag).toHaveText('0')
  await expect(page.getByText(/当前项目暂无已登记的受控资产/)).toBeVisible()
  await expect(objects).toContainText('SPL_088')
  expect(objectReads).toBe(readsBeforeRetry)
})

test('P02 verifies SUITGP input, publishes a built-in job and renders checked glTF bytes', async ({ page }) => {
  await fixtureSession(page, ['project_admin', 'viewer'])
  let jobs = 0
  await platform(page, route => {
    if (!route.request().url().endsWith('/models/jobs') || route.request().method() !== 'POST') return
    jobs++
    const body = route.request().postDataJSON()
    expect(route.request().headers()['idempotency-key']).toBeTruthy()
    expect(body).toMatchObject({ engineMode: 'builtin', sourceAsset: { assetId: 'DISPLAY', version: '1' },
      spatialTransform: { originLonLat: [114.1917, 22.3819] } })
    return route.fulfill({ status: 202, json: { jobId: body.jobId, modelId: body.modelId, engineMode: 'builtin', state: 'published' } })
  })
  await page.goto('/space/models')
  await expect(page.getByRole('link', { name: '查看正射地图', exact: true })).toHaveAttribute('href', '/scenes/cockpit?view=map')
  await expect(page.getByRole('link', { name: '查看地形', exact: true })).toHaveAttribute('href', '/scenes/cockpit?view=terrain')
  await expect(page.getByText('工程高程基准', { exact: true })).toBeVisible()
  await page.getByTestId('p02-engine').click()
  await page.getByRole('option', { name: 'SUITGP', exact: true }).click()
  await page.getByTestId('p02-submit').click()
  await expect(page.getByRole('alert')).toContainText('SUITGP')
  expect(jobs).toBe(0)
  await page.getByTestId('p02-engine').click()
  await page.getByRole('option', { name: '内置 glTF / FBX', exact: true }).click()
  await page.getByTestId('p02-submit').click()
  await expect(page.getByTestId('p02-state')).toHaveAttribute('data-state', 'published')
  await expect(page.getByTestId('p02-bytes')).toContainText(`${geometry.length} B`)
  await expectFullWidthWithCollapsedWings(page, 'p02')
  await page.getByTestId('p02-projection-tab').click()
  await expect(page.getByTestId('p02-geometry').locator('polygon').first()).toBeVisible()
  await page.getByTestId('p02-compare').click()
  await expect(page.getByTestId('p02-residual')).toContainText('0.0245 m')
})

test('P02 直接预览已核验模型，区分内容拒绝与公网目录限制', async ({ page }) => {
  await fixtureSession(page, ['project_admin', 'viewer'])
  let directoryReads = 0
  let allowContent = true
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/open/assets')) {
      directoryReads++
      return route.fulfill({ status: 403, contentType: 'text/html', body: 'Forbidden' })
    }
    if (url.pathname.endsWith('/DISPLAY/versions/1/content') && !allowContent) {
      return route.fulfill({ status: 403, json: denied })
    }
    if (url.pathname.endsWith('/BUILDINGS-FBX/versions/1/content')) {
      return route.fulfill({ status: 404, json: { code: 'ASSET_NOT_FOUND', message: '缺少模型样本' } })
    }
  })
  await page.goto('/space/models')
  await expect(page.getByTestId('p02-viewport')).toHaveAttribute('data-state', 'ready')
  await expect(page.getByTestId('p02-bytes')).toContainText(`${geometry.length} B`)
  await expect(page.getByRole('button', { name: '重试读取目录' })).toBeVisible()
  expect(directoryReads).toBe(1)
  await expect(page.getByTestId('p02-model-link')).toBeDisabled()

  allowContent = false
  await page.getByTestId('p02-read-model').click()
  const model = page.getByTestId('p02-viewport')
  await expect(model).toHaveAttribute('data-state', 'unavailable')
  await expect(model).toContainText('当前会话无权读取模型文件')
  await expect(model.locator('canvas')).toHaveCount(0)
  allowContent = true
  await model.getByRole('button', { name: '重试读取' }).click()
  await expect(model).toHaveAttribute('data-state', 'ready')

  await switchBrowserProject(page, 'energy')
  await expect(model).toHaveAttribute('data-asset', 'BUILDINGS-FBX')
  await expect(model).toContainText('未找到已登记的模型文件')
})

test('P03 publishes a template group and resolves instance cards by string object ID', async ({ page }) => {
  let groupPublished = false
  await fixtureSession(page, ['project_admin', 'viewer'])
  await platform(page, (route, url) => {
    if (url.pathname === '/api/v1/dictionaries') {
      return route.fulfill({ json: [entranceDictionary, { ...entranceDictionary, version: '2' }] })
    }
    if (url.pathname === '/api/v1/twins/groups') {
      if (route.request().method() === 'GET') return route.fulfill({json: groupPublished ? [
        { groupId: 'TWIN-ENT-GROUP', modelId: 'DISPLAY', modelVersion: '1' }] : []})
      expect(route.request().postDataJSON()).toMatchObject({ templateCode: 'TPL-FLOOD-ENTRANCE', mainDictCode: 'facility_entrance', mainDictVersion: '2',
        filter: { kind: 'entrance', objectId: 'ENT-01' }, subBindings: expect.arrayContaining([expect.objectContaining({ subType: 'mon_water_depth' })]) })
      groupPublished = true
      return route.fulfill({ status: 201, json: { groupId: 'TWIN-ENT-GROUP', state: 'published', instanceCount: 1 } })
    }
    if (url.pathname === '/api/v1/models/jobs' && route.request().method() === 'GET')
      return route.fulfill({json:[{jobId:'DISPLAY-1',modelId:'DISPLAY',version:'1',sourceFormat:'gltf',state:'published'}]})
    if (url.pathname === '/api/v1/twins/groups/TWIN-ENT-GROUP/instances') {
      return route.fulfill({ json: { groupId: 'TWIN-ENT-GROUP', templateCode: 'TPL-FLOOD-ENTRANCE',
        instances: [{ objectId: 'ENT-01', label: 'Entrance', customModelId: 'BIM-ENT-NORTH-01', subTypes: ['mon_water_depth'] }] } })
    }
  })
  await page.goto('/space/twins')
  await page.getByTestId('p03-open-create').click()
  await page.getByTestId('p03-dictionary-version').click()
  await page.getByRole('option', { name: 'v2', exact: true }).click()
  await page.getByTestId('p03-object').click()
  await page.getByRole('option', { name: /ENT-01/ }).click()
  await page.getByTestId('p03-create').click()
  await expect(page.getByTestId('p03-state')).toContainText('已发布')
  await expect(page.getByTestId('p03-instances').getByRole('cell', { name: 'ENT-01', exact: true })).toBeVisible()
  await expect(page.getByTestId('p03-instances').getByRole('cell', { name: '北入口', exact: true })).toBeVisible()
  await expect(page.getByTestId('p03-instances')).toContainText('BIM-ENT-NORTH-01')
})

test('P02 uses renamed control points and registered model versions', async ({ page }) => {
  const context = await fixtureSession(page, ['viewer'], 'fixed', 'bridge')
  const ids = { asset: 'LIFT-MODEL', version: 'check.7', component: 'CAB-FRAME' }
  const file = JSON.parse(geometry.toString())
  for (const node of file.nodes) {
    if (!node.extras?.objectId) continue
    node.extras.objectId = ids.component
    node.translation = (node.translation ?? [0, 0, 0]).map((value: number) => value + 50000)
  }
  const source = Buffer.from(JSON.stringify(file))
  const requests: string[] = []
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/content')) requests.push(url.pathname)
    if (url.pathname.endsWith('/LIFT-MODEL/versions/check.7/content')) return route.fulfill({
      body: source, headers: { 'Content-Type': 'model/gltf+json', 'Content-Length': String(source.length) },
    })
    if (url.pathname.endsWith('/BUILDINGS-FBX/versions/1/content')) return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } })
  })
  await page.route(setupPath, route => {
    const setup = fixtureSetup(context.projectId)
    if (context.projectId === projectIds.bridge) {
      setup.profile.caseId = 'vertical-lift'
      Object.assign(setup.profile.registration, {
        primaryAssetId: ids.asset, primaryVersion: ids.version, isolateIds: [ids.component], supportsBuiltinJob: true,
        checkPoints: [
          { id: 'CONTROL-N7', target: [610,315,7.35], before: [611,315.25,7.10], after: [610.01,315.01,7.36], toleranceM: .07 },
          { id: 'CONTROL-S9', target: [612,319,7.35], before: [612.9,318,7.29], after: [612.06,319.08,7.35], toleranceM: .04 },
        ],
      })
    }
    return route.fulfill({ json: setup })
  })
  await page.goto('/space/models')
  await expect(page.getByTestId('p02-viewport')).toHaveAttribute('data-state', 'ready')
  await expect(page.getByTestId('p02-bytes')).toContainText(ids.asset + ' v' + ids.version)
  await page.getByTestId('p02-projection-tab').click()
  const vertices = (await page.getByTestId('p02-geometry').locator('polygon').first().getAttribute('points'))!.split(/[ ,]/).map(Number)
  expect(vertices.every((n,i) => n >= 0 && n <= (i % 2 ? 190 : 410))).toBeTruthy()
  await page.getByTestId('p02-compare').click()
  await expect(page.getByTestId('p02-residual')).toHaveText('0.0173 m')
  await expect(page.getByTestId('p02-check-status')).toHaveText('在允许范围内')
  await page.getByTestId('p02-check-point').click()
  await page.getByRole('option', { name: 'CONTROL-S9', exact: true }).click()
  await expect(page.getByTestId('p02-residual')).toHaveText('0.1000 m')
  await expect(page.getByTestId('p02-check-status')).toHaveText('超出允许范围')
  expect(requests.filter(path => path.includes('LIFT-MODEL'))).toEqual([
    '/poc/v1/assets/LIFT-MODEL/versions/check.7/content', '/poc/v1/assets/LIFT-MODEL/versions/check.7/content',
  ])
  await switchBrowserProject(page, 'energy')
  await page.getByTestId('p02-compare').click()
  await expect(page.getByTestId('p02-check-empty')).toBeVisible()
  await expect(page.getByTestId('p02-check-point')).toHaveCount(0)
})

test('P03 assembles a group from catalog data in a project without a twin preset', async ({ page }) => {
  const session = await fixtureSession(page, ['project_admin', 'viewer'], 'fixed', 'bridge')
  const groupId = 'LIFT-INSPECTION'
  let published = false
  let submitted: unknown
  await platform(page, (route, url) => {
    const method = route.request().method()
    if (url.pathname === '/api/v1/objects') return route.fulfill({ json: [
      { objectId: 'CAB-FRAME', parentId: null, kind: 'assembly', name: 'Carrier frame' },
      { objectId: 'VIB-B7', parentId: 'CAB-FRAME', kind: 'point', name: 'Vibration point' },
    ] })
    if (url.pathname === '/api/v1/models/jobs') return route.fulfill({ json: [
      { jobId: 'LIFT-JOB', modelId: 'LIFT-MODEL', version: 'r3', state: 'published', sourceFormat: 'gltf' },
    ] })
    if (url.pathname === '/api/v1/dictionaries') return route.fulfill({ json: [{ ...entranceDictionary, dictCode: 'lift_geometry', version: '7' }] })
    if (url.pathname === '/api/v1/twins/groups' && method === 'POST') {
      submitted = route.request().postDataJSON()
      published = true
      return route.fulfill({ status: 201, json: { groupId, state: 'published', instanceCount: 1 } })
    }
    if (url.pathname === '/api/v1/twins/groups') return route.fulfill({ json: published ? [{ groupId, modelId: 'LIFT-MODEL', modelVersion: 'r3' }] : [] })
    if (url.pathname.endsWith('/'+groupId+'/instances')) return route.fulfill({ json: { groupId, templateCode: 'LIFT-SAFETY',
      instances: [{ objectId: 'VIB-B7', label: 'Vibration point', customModelId: 'LIFT-SENSOR-NODE', subTypes: ['vibration_rms'] }] } })
  })
  await page.route(setupPath, route => {
    const setup = fixtureSetup(session.projectId)
    delete setup.twin
    setup.profile.caseId = 'vertical-lift'
    return route.fulfill({ json: setup })
  })
  await page.goto('/space/twins')
  await page.getByTestId('p03-open-create').click()
  await expect(page.getByTestId('p03-group')).toHaveValue('')
  await expect(page.getByTestId('p03-create')).toBeDisabled()
  await page.getByTestId('p03-group').fill(groupId)
  await page.getByTestId('p03-label').fill('Lift inspection')
  await page.getByTestId('p03-template').fill('LIFT-SAFETY')
  await page.getByTestId('p03-model').click()
  await page.getByRole('option', { name: 'LIFT-MODEL', exact: true }).click()
  await page.getByTestId('p03-dictionary').click()
  await page.getByRole('option', { name: 'lift_geometry', exact: true }).click()
  await page.getByTestId('p03-kind').click()
  await page.getByRole('option', { name: 'assembly', exact: true }).click()
  await page.getByTestId('p03-object').click()
  await expect(page.getByRole('option', { name: /VIB-B7/ })).toHaveCount(0)
  await page.getByRole('option', { name: /CAB-FRAME/ }).click()
  await page.getByTestId('p03-kind').click()
  await page.getByRole('option', { name: '测点', exact: true }).click()
  await page.getByTestId('p03-object').click()
  await page.getByRole('option', { name: /VIB-B7/ }).click()
  await page.getByTestId('p03-telemetry').fill('vibration_rms')
  await page.getByTestId('p03-create').click()
  await expect(page.getByTestId('p03-state')).toContainText(groupId)
  await expect(page.getByTestId('p03-instances')).toContainText('LIFT-SENSOR-NODE')
  expect(submitted).toMatchObject({
    groupId, templateCode: 'LIFT-SAFETY', label: 'Lift inspection', modelId: 'LIFT-MODEL', modelVersion: 'r3',
    mainDictCode: 'lift_geometry', mainDictVersion: '7', filter: { kind: 'point', objectId: 'VIB-B7' },
    subBindings: [{ category: 'telemetry', subType: 'vibration_rms' }],
  })
})

test('P04 validates field roles and versions, then catalogs the accepted release', async ({ page }) => {
  const session = await fixtureSession(page, ['project_admin'])
  const writes: string[] = []
  await platform(page, route => {
    if (!route.request().url().endsWith('/dictionaries')) return
    if (route.request().method() === 'GET') return route.fulfill({ json: session.projectId === projectIds.energy
      ? [{ ...entranceDictionary, dictCode: 'campus_fiber_catalog', label: '园区光纤台账' }] : [] })
    const body = route.request().postDataJSON()
    const key = route.request().headers()['idempotency-key']
    expect(key).toBeTruthy()
    writes.push(key!)
    expect(body.kind).toBe('timeseries')
    expect(body.fields.map((item: { tag: string }) => item.tag)).toEqual(['ts_identity', 'ts_time', 'ts_field'])
    if (body.version === '1') return route.fulfill({ status: 409, json: { code: 'CONFLICT', message: 'Dictionary version exists' } })
    return route.fulfill({ status: 201, json: { dictCode: body.dictCode, version: body.version, state: 'published' } })
  })
  await page.goto('/data/dictionaries')
  await expect(page.getByTestId('p04-catalog')).toContainText('本工程尚未发布字典。')
  await page.getByTestId('p04-import-json').click()
  await page.getByRole('dialog').locator('input[type=file]').setInputFiles({
    name: 'monitor.json', mimeType: 'application/json',
    buffer: Buffer.from(JSON.stringify({ dictCode: 'mon_water_depth', version: '2', label: '操作员字典', kind: 'timeseries', fields: [
      { code: 'deviceCode', name: '设备', dataType: 'string', tag: 'ts_identity' },
      { code: 'sampledAt', name: '时间', dataType: 'timestamp', tag: 'attr' },
      { code: 'depth', name: '读数', dataType: 'double', tag: 'ts_field' },
    ] })),
  })
  const publish = page.getByTestId('p04-publish')
  await expect(publish).toBeDisabled()
  await page.getByTestId('p04-check').click()
  await expect(page.getByTestId('p04-missing')).toContainText('ts_time')
  await page.getByTestId('p04-tag-1').click()
  await page.getByRole('option', { name: /ts_time/ }).click()
  await page.getByTestId('p04-type-1').click()
  await page.getByRole('option', { name: 'integer', exact: true }).click()
  await expect(publish).toBeDisabled()
  await expect(page.getByTestId('p04-time-invalid')).toContainText('timestamp')
  await page.getByTestId('p04-type-1').click()
  await page.getByRole('option', { name: 'timestamp', exact: true }).click()
  await page.getByTestId('p04-tag-0').click()
  await page.getByRole('option', { name: /ts_time/ }).click()
  await expect(page.getByTestId('p04-time-invalid')).toBeVisible()
  await page.getByTestId('p04-tag-0').click()
  await page.getByRole('option', { name: /ts_identity/ }).click()
  const timeCode = page.getByRole('textbox', { name: '字段编码 2' })
  await timeCode.fill('deviceCode')
  await expect(page.getByTestId('p04-duplicate')).toBeVisible()
  await expect(publish).toBeDisabled()
  await timeCode.clear()
  await expect(page.getByTestId('p04-incomplete')).toBeVisible()
  await expect(publish).toBeDisabled()
  expect(writes).toEqual([])
  await timeCode.fill('sampledAt')
  const version = page.getByTestId('p04-version')
  const catalog = page.getByTestId('p04-catalog')
  await version.fill('1')
  await publish.click()
  await expect(page.getByTestId('p04-error')).toContainText('409')
  await expect(page.getByTestId('p04-state')).toHaveCount(0)
  await version.fill('2')
  await publish.click()
  await expect(page.getByTestId('p04-state')).toContainText('mon_water_depth · v2')
  await expect(writes).toHaveLength(2)
  expect(writes[0]).not.toEqual(writes[1])
  for (let nextVersion = 3; nextVersion <= 12; nextVersion++) {
    await version.fill(String(nextVersion))
    await publish.click()
    await expect(page.getByTestId('p04-state').filter({ hasText: `· v${nextVersion} ·` })).toBeVisible()
  }
  await page.getByRole('button', { name: '关闭', exact: true }).click()
  const search = page.getByTestId('p04-search')
  await search.fill('mon_water_depth v2')
  await expect(catalog.locator('tbody tr')).toHaveCount(1)
  await expect(catalog.getByText('已发布 · v2')).toBeVisible()
  await search.fill('不存在')
  await expect(catalog.getByText('没有匹配的字典。')).toBeVisible()
  await search.clear()
  await expect(catalog.locator('tbody tr')).toHaveCount(10)
  await page.locator('[data-testid="p04-page"] .el-pagination .btn-next').click()
  await expect(catalog.locator('tbody tr')).toHaveCount(1)
  await search.fill('mon_water_depth v10')
  await expect(catalog.getByText('已发布 · v10', { exact: true })).toBeVisible()
  await switchBrowserProject(page, 'energy')
  await search.clear()
  await expect(catalog).toContainText('campus_fiber_catalog')
  await expect(catalog).not.toContainText('dict_building_info')
  await expect(catalog).not.toContainText('mon_water_depth')
})

test('P05 and P08 exercise workbook parsing, registry conflicts, template preview, and all six telemetry outcomes', async ({ page }) => {
  await fixtureSession(page, ['project_admin', 'viewer', 'iot_engineer'])
  const registryTemplate = JSON.parse(sample('requests/saveRegistryTemplate.json').toString())
  let registryReady = false
  const keys: string[] = []
  const packets: { deviceId: string; seq: number; payload: { depth_mm: number | null } }[] = []
  await platform(page, (route, url) => {
    const req = route.request()
    if (url.pathname === '/api/v1/objects') return route.fulfill({ json: registryReady ? facilities : facilities.filter(item => item.objectId !== 'ENT-01' && item.objectId !== 'PT-01') })
    if (url.pathname.endsWith('/REG-FACILITY/versions/1')) {
      if (req.method() === 'PUT') expect(req.postDataJSON()).toEqual(registryTemplate)
      return route.fulfill({ status: req.method() === 'PUT' ? 201 : 200, json: registryTemplate })
    }
    if (url.pathname.endsWith('/REGISTRY-REVIEW/versions/1/content')) return route.fulfill({ body: registrySample })
    if (url.pathname.endsWith('/imports/preview')) {
      const body = req.postDataJSON()
      const rows = body.sourceRows ?? body.rows
      expect(rows.length).toBeGreaterThan(2)
      expect(body.templateRef).toEqual({ templateId: 'REG-FACILITY', version: '1' })
      return route.fulfill({ json: { previewId: 'PREVIEW-TEST', items: rows.map(({ rowNo }: { rowNo: number }) => ({
        rowNo, status: rowNo === 4 && rows.some((row: { rowNo: number }) => row.rowNo === 5) || rowNo === 5 ? 'conflict' : rowNo === 6 ? 'missingParent' : 'ready',
        reason: rowNo === 6 ? 'BAD' : rowNo === 4 || rowNo === 5 ? 'PT-01' : '',
      })) } })
    }
    if (url.pathname.endsWith('/imports/PREVIEW-TEST/commit')) {
      const key = req.headers()['idempotency-key']
      expect(key).toBeTruthy()
      keys.push(key)
      expect(req.postDataJSON().approvedRows).toEqual([2, 3, 4])
      registryReady = true
      return route.fulfill({ status: 201, json: { batchId: 'REG-TEST', objectIds: ['FAC-001', 'ENT-01', 'PT-01'] } })
    }
    if (url.pathname.endsWith('/iot/twin-bindings')) {
      const config = fixtureSetup(projectIds.water).iot
      return route.fulfill({ json: { products: [{ productId: config.productId, version: '1',
        dictionaryCode: 'mon_water_depth', template: config.trial.template }], bindings: [], channelBindings: [] } })
    }
    if (url.pathname.endsWith('/iot/previews')) {
      expect(req.postDataJSON()).toMatchObject({ product: { productId: 'PROD-WATER-GAUGE', version: '1' },
        bindings: [{ deviceId: 'DEV-01', pointId: 'PT-01' }, { deviceId: 'DEV-02', pointId: 'PT-02' }] })
      return route.fulfill({ json: { previewId: 'IOT-P1', samples: [observation('PT-01', '15', .12)] } })
    }
    if (url.pathname.endsWith('/iot/bindings')) {
      expect(req.postDataJSON()).toEqual({ previewId: 'IOT-P1' })
      return route.fulfill({ status: 201, json: { templateId: 'DEPTH-MM', version: '1', count: 2 } })
    }
    if (url.pathname.endsWith('/iot/telemetry-replays') && req.method() === 'POST') {
      packets.push(req.postDataJSON())
      if (packets.length === 3) return route.fulfill({ status: 409, json: { code: 'OBSERVATION_CONFLICT' } })
      const outcome = ['stored', 'duplicate', 'conflict', 'late', 'missing', 'stored'][packets.length - 1]
      return route.fulfill({ json: { pointId: packets.length === 6 ? 'PT-02' : 'PT-01', outcome } })
    }
    if (url.pathname.endsWith('/observations') && req.method() === 'GET') {
      return route.fulfill({ json: url.searchParams.get('pointId') === 'PT-02' ? [observation('PT-02', '15', .08)]
        : [observation('PT-01', '10', .09, 'm', true), observation('PT-01', '15', .12), observation('PT-01', '20', null)] })
    }
  })
  await page.goto('/data/registry')
  await expect(page.getByTestId('registry-catalog-table')).toContainText('AREA-01')
  await expect(page.getByTestId('registry-missing-points')).toContainText('PT-01')
  await page.getByTestId('registry-open-import').click()
  const workbookName = '建筑数据.xlsx'
  const workbook = join(requiredEnv('IS3_E2E_OFFICIAL_CASE_ROOT'), '02_建筑能耗官方案例', workbookName)
  await page.locator('input[type=file]').setInputFiles({ name: workbookName,
    mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', buffer: readFileSync(workbook) })
  await expect(page.getByTestId('registry-row-6').locator('xpath=ancestor::tr').getByRole('cell', { name: 'SPL_088', exact: true })).toBeVisible()
  await expect(page.getByTestId('registry-row-9')).toBeVisible()
  await page.getByTestId('registry-default-parent').click()
  await page.getByRole('option', { name: /AREA-01/ }).click()
  await expect(page.getByTestId('registry-row-6').locator('xpath=ancestor::tr').getByRole('cell', { name: 'AREA-01', exact: true })).toBeVisible()
  await page.getByTestId('registry-load-sample').click()
  await page.getByTestId('registry-load-template').click()
  await page.getByTestId('registry-save-template').click()
  await page.getByTestId('registry-preview').click()
  await expect(page.getByTestId('registry-row-5')).toHaveAttribute('data-state', 'conflict')
  await expect(page.getByTestId('registry-row-6')).toHaveAttribute('data-state', 'missingParent')
  await page.getByTestId('registry-remove-conflicts').click()
  await page.getByTestId('registry-preview').click()
  await expect(page.getByTestId('registry-row-4')).toHaveAttribute('data-state', 'ready')
  const registrySearch = page.getByTestId('registry-search')
  await registrySearch.fill('ENT-01')
  await expect(page.getByTestId('registry-row-3')).toBeVisible()
  await expect(page.getByTestId('registry-row-6')).toHaveCount(0)
  await page.getByTestId('registry-approve-all').click()
  await expect(page.getByTestId('registry-approve-all').getByRole('checkbox')).toBeChecked()
  await page.getByTestId('registry-commit').click()
  await page.getByTestId('registry-retry').click()
  await expect.poll(() => keys.length).toBe(2)
  expect(keys[0]).toBe(keys[1])
  await page.getByRole('button', { name: '关闭导入窗口' }).click()
  await expect(page.getByTestId('registry-object-tree')).toContainText('PT-01')
  await expect(page.getByTestId('registry-catalog-table')).toContainText('PT-01')
  await expect(page.getByTestId('registry-missing-points')).toHaveCount(0)
  await page.getByTestId('registry-next').click()
  await expect(page.getByTestId('p08-preview')).toBeDisabled()
  await switchBrowserRole(page, 'iot_engineer')
  await page.getByTestId('p08-preview').click()
  await expect(page.getByTestId('p08-preview-value')).toContainText('0.120 m')
  const replay = page.getByTestId('p08-run-samples')
  await expect(replay).toBeDisabled()
  await page.getByTestId('p08-activate').click()
  await expect(replay).toBeEnabled()
  await replay.click()
  const frames = page.getByTestId('p08-frame')
  await expect(page.getByTestId('p08-value-5')).toHaveText('0.080 m')
  const outcomes = await frames.evaluateAll(rows => rows.map(row => row.getAttribute('data-outcome')))
  expect(outcomes).toEqual(['stored', 'duplicate', 'conflict', 'late', 'missing', 'stored'])
  expect(packets.map(packet => packet.payload.depth_mm)).toEqual([120, 120, 121, 90, null, 80])
})

test('P06 renders the authorized raster and reads versioned energy history for each building', async ({ page }) => {
  await fixtureSession(page, ['viewer'])
  let rangeChecked = false
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/open/assets')) return route.fulfill({ status: 403, json: denied })
    if (url.pathname.endsWith('/BUILDING-HISTORY/versions/1/content')) return route.fulfill({ body: buildingHistory })
    if (url.pathname.endsWith('/W15/versions/1/content')) {
      const range = route.request().headers().range
      if (range) {
        expect(range).toBe('bytes=0-255')
        rangeChecked = true
        return route.fulfill({ status: 206, headers: { 'content-range': `bytes 0-255/${depth.length}` }, body: depth.subarray(0, 256) })
      }
      return route.fulfill({ body: depth })
    }
  })
  await page.goto('/data/explorer')
  await page.getByTestId('p06-asset-W15').click()
  await expect(page.getByTestId('p06-preview')).toHaveAttribute('data-kind','graphic')
  await page.getByText('文件信息',{exact:true}).click()
  await expect(page.getByTestId('p06-range')).toBeVisible()
  await expect(page.getByTestId('p06-range')).toContainText('206 · bytes 0-255/')
  expect(rangeChecked).toBe(true)
  await expect(page.getByTestId('p06-sha')).toContainText(createHash('sha256').update(depth).digest('hex'))
  await switchBrowserProject(page, 'energy')
  await expect(page.getByTestId('p06-assets')).toHaveAttribute('aria-pressed', 'true')
  await page.getByTestId('p06-objects').click()
  await page.getByTestId('p06-object-SPL_088').click()
  const history = page.getByTestId('p06-dataset-table')
  await expect(history.getByRole('row').filter({ hasText: '3,791,680' })).toHaveCount(1)
  const latest = history.getByRole('row').filter({ hasText: '3,699,200' })
  await expect(latest).toContainText('46,240')
  await expect(latest).toContainText('80.0')
})

test('P06 links objects by the configured data field and keeps each project’s tab', async ({ page }) => {
  const session = await fixtureSession(page, ['viewer'], 'fixed', 'bridge')
  const reads: string[] = []
  await platform(page, (route, url) => {
    if (url.pathname === '/api/v1/objects') return route.fulfill({ json: [
      { objectId: 'INVERTER-H7', parentId: null, kind: 'facility', name: '南侧逆变单元' },
      { objectId: 'INVERTER-J8', parentId: null, kind: 'facility', name: '北侧逆变单元' },
    ] })
    if (url.pathname.endsWith('/CAL-SERIES/versions/r7/content')) {
      reads.push(url.pathname)
      return route.fulfill({ json: { rows: [{ unitId: 'INVERTER-H7', period: '2026-Q4', output: 17.25 }] } })
    }
  })
  await page.route(setupPath, route => {
    const setup = fixtureSetup(session.projectId)
    if (session.projectId === projectIds.bridge) {
      setup.profile.caseId = 'district-inverter'
      setup.objectDatasets = [{ id: 'output', labelZh: '季度回读', labelEn: 'Quarterly output',
        asset: { assetId: 'CAL-SERIES', version: 'r7' }, rowsField: 'rows', objectField: 'unitId',
        columns: [{ field: 'period', labelZh: '季度', labelEn: 'Quarter' },
          { field: 'output', labelZh: '发电量', labelEn: 'Energy generated', unit: 'MWh', decimals: 2 }] }]
    }
    return route.fulfill({ json: setup })
  })
  await page.goto('/data/explorer')
  await page.getByTestId('p06-objects').click()
  await page.getByRole('textbox', { name: '搜索对象' }).fill('H7')
  await expect(page.getByTestId('p06-object-INVERTER-J8')).toHaveCount(0)
  await page.getByTestId('p06-object-INVERTER-H7').click()
  await expect(page.getByTestId('p06-dataset-table')).toContainText('17.25')
  await expect(page.getByTestId('p06-dataset-table')).toContainText('MWh')
  await page.getByRole('textbox', { name: '搜索对象' }).clear()
  await page.getByTestId('p06-object-INVERTER-J8').click()
  await expect(page.getByText('所选对象在该数据集中无记录。')).toBeVisible()
  expect(reads).toHaveLength(1)
  await switchBrowserProject(page, 'water')
  await expect(page.getByTestId('p06-assets')).toHaveAttribute('aria-pressed', 'true')
  await page.getByTestId('p06-objects').click()
  await expect(page.getByTestId('p06-dataset-empty')).toBeVisible()
  await switchBrowserProject(page, 'bridge')
  await expect(page.getByTestId('p06-objects')).toHaveAttribute('aria-pressed', 'true')
  await expect(page.getByTestId('p06-dataset-table')).toHaveCount(0)
})

test('P08 reads both channels, non-default offset and times across midnight from a renamed project', async ({ page }) => {
  const session = await fixtureSession(page, ['iot_engineer', 'viewer'], 'fixed', 'bridge')
  const template = { templateId: 'T-ACCEL-42', version: 'cal.4', field: 'raw_accel',
    sourceUnit: 'g', targetUnit: 'm/s²', factor: 8, offset: .125, timeField: 'sampledAt' }
  const bindings = [{ deviceId: 'MOTOR-D4', channel: 'z', pointId: 'ACC-H7' },
    { deviceId: 'MOTOR-D4', channel: 'x', pointId: 'ACC-J8' }]
  const periods = { late: '2028-03-10T23:50:00+08:00', start: '2028-03-10T23:57:00+08:00',
    other: '2028-03-10T23:59:00+08:00', end: '2028-03-11T00:03:00+08:00' }
  const packet = (channel: string, seq: number, sampledAt: string, value: string | number | null) =>
    ({ deviceId: 'MOTOR-D4', channel, seq, sampledAt, payload: { raw_accel: value, region: 'Q7' } })
  const messages = [packet('z', 10, periods.start, '0.25'), packet('x', 10, periods.other, .5),
    packet('z', 10, new Date(periods.start).toISOString(), '0.25'), packet('z', 10, periods.start, .3),
    packet('z', 9, periods.late, .75), packet('x', 12, periods.end, null)]
  const measured = (point: string, sampledAt: string, rawValue: number | null, quality = rawValue === null ? 'missing' : 'good') =>
    ({ pointId:point, sampledAt, rawValue, receivedAt:periods.end, rawUnit:'g', unit:'m/s²', templateVersion:'cal.4',
      value:rawValue === null ? null : rawValue * 8 + .125, quality })
  const queries: string[] = []
  let count = 0
  await platform(page, (route, url) => {
    const request = route.request()
    if (url.pathname === '/api/v1/objects') return route.fulfill({ json: [
      { objectId: 'ACC-H7', parentId: null, kind: 'point', name: '振动 Z' },
      { objectId: 'ACC-J8', parentId: null, kind: 'monitor_point', name: '振动 X' },
    ] })
    if (url.pathname.endsWith('/iot/twin-bindings')) {
      return route.fulfill({ json: { products: [{ productId: 'ACCEL-METER', version: '1', dictionaryCode: 'vibration', template }],
        bindings: [], channelBindings: [] } })
    }
    if (url.pathname.endsWith('/iot/previews')) {
      expect(session.role).toBe('iot_engineer')
      expect(request.postDataJSON()).toEqual({ product: { productId: 'ACCEL-METER', version: '1' }, bindings, messages: [messages[0]] })
      return route.fulfill({ json: { previewId: 'ACCEL-P', samples: [measured('ACC-H7', periods.start, .25)] } })
    }
    if (url.pathname.endsWith('/iot/bindings')) return route.fulfill({status:201,json:{templateId:'T-ACCEL-42',version:'cal.4',count:2}})
    if (url.pathname.endsWith('/iot/telemetry-replays') && request.method() === 'POST') {
      expect(session.role).toBe('iot_engineer')
      const index = count++
      expect(request.postDataJSON()).toEqual(messages[index])
      if (index === 3) return route.fulfill({status:409,json:{code:'VERSION_CONFLICT'}})
      const matches = ['stored', 'stored', 'duplicate', 'conflict', 'late', 'missing']
      return route.fulfill({ json: { pointId: [1,5].includes(index) ? 'ACC-J8' : 'ACC-H7', outcome: matches[index] } })
    }
    if (!url.pathname.endsWith('/observations')) return
    const point = url.searchParams.get('pointId')
    queries.push(point!)
    expect(url.searchParams.get('from')).toBe(periods.late)
    expect(url.searchParams.get('to')).toBe(periods.end)
    return route.fulfill({ json: point === 'ACC-H7'
      ? [measured('ACC-H7', periods.start, .25), measured('ACC-H7', periods.late, .75, 'late')]
      : [measured('ACC-J8', periods.other, .5), measured('ACC-J8', periods.end, null)] })
  })
  await page.route(setupPath, route => {
    const setup = fixtureSetup(session.projectId)
    setup.profile.caseId = 'rotating-equipment'
    setup.iot.trial = {template, bindings, messages}
    setup.iot.productId = 'ACCEL-METER'
    delete setup.iot.channels
    return route.fulfill({ json: setup })
  })
  await page.goto('/iot/onboarding')
  await expect(page.getByTestId('p08-page')).toContainText('raw_accel')
  await expect(page.getByTestId('p08-page')).toContainText('2028-03-11 00:03:00+08:00')
  await page.getByTestId('p08-preview').click()
  await expect(page.getByTestId('p08-preview-value')).toHaveText('2.125 m/s²')
  const replay = page.getByTestId('p08-run-samples')
  await expect(replay).toBeDisabled()
  await page.getByTestId('p08-activate').click()
  await expect(replay).toBeEnabled()
  await replay.click()
  await expect(page.getByTestId('p08-next')).toHaveAttribute('href', '/scenes/studio')
  const outcomes = await page.getByTestId('p08-frame').evaluateAll(rows => rows.map(row=>row.getAttribute('data-outcome')))
  expect(outcomes).toEqual(['stored','stored','duplicate','conflict','late','missing'])
  expect(queries.sort()).toEqual(['ACC-H7','ACC-J8'])
})

test('P08 explains disabled actions and applies the registered project template to each matching file', async ({ page }) => {
  const session = await fixtureSession(page, ['iot_engineer'], 'fixed', 'water')
  const setup = fixtureSetup(session.projectId)
  const template = {
    templateId: 'TEST-SAMPLING-TEMPLATE', version: '1', field: 'depth_mm',
    sourceUnit: 'mm', targetUnit: 'm', factor: 0.001, offset: 0, timeField: 'sampledAt',
  }
  const product = { productId: 'TEST-PRODUCT', version: '1', dictionaryCode: 'water_depth', template }
  let products = [product]
  setup.iot = {
    ...setup.iot, productId: product.productId, channel: 'input', channels: undefined, productReferences: undefined,
    points: {
      'PT-01': { objectId: 'ENT-01', componentId: 'A', deviceId: 'TEST-PROBE-A', raw: 120 },
      'PT-02': { objectId: 'ENT-01', componentId: 'B', deviceId: 'TEST-PROBE-B', raw: 100 },
    },
  }
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/iot/twin-bindings')) return route.fulfill({ json: { bindings: [], products } })
    if (url.pathname.endsWith('/iot/previews')) {
      expect(route.request().postDataJSON()).toEqual({
        product: { productId: product.productId, version: product.version },
        bindings: [{ deviceId: 'TEST-PROBE-A', channel: 'input', pointId: 'PT-01' }],
        messages: [frame('TEST-PROBE-A', 120)],
      })
      return route.fulfill({ json: { previewId: 'checked-preview', samples: [observation('PT-01', '15', 0.12)] } })
    }
    if (url.pathname.endsWith('/iot/bindings')) {
      expect(route.request().postDataJSON()).toEqual({ previewId: 'checked-preview' })
      return route.fulfill({ status: 201, json: { templateId: template.templateId, version: template.version, count: 1 } })
    }
  })
  await page.route(setupPath, route => route.fulfill({ json: setup }))
  const frame = (deviceId: string, raw: number) => ({
    deviceId, channel: 'input', sampledAt: '2026-11-16T08:15:00+08:00', seq: 1, payload: { depth_mm: raw },
  })
  await page.goto('/iot/onboarding')
  const open = page.getByTestId('p08-open-sandbox')
  await open.click()
  const dialog = page.getByRole('dialog')
  const upload = (deviceId: string, raw: number) => dialog.locator('input[type=file]').setInputFiles({
    name: 'probe.ndjson', mimeType: 'application/x-ndjson', buffer: Buffer.from(JSON.stringify(frame(deviceId, raw))),
  })
  const preview = dialog.getByTestId('p08-gen-preview')
  const activate = dialog.getByTestId('p08-gen-activate')
  const ingest = dialog.getByTestId('p08-gen-ingest')
  const apply = dialog.getByTestId('p08-apply-project')
  await upload('TEST-PROBE-A', 120)
  await expect(dialog.getByTestId('p08-frame-count')).toHaveText('已读取 1 条报文，当前设备通道匹配 1 条。')
  await expect(preview).toBeDisabled()
  await expect(preview).toHaveAccessibleDescription('请补齐绑定台账测点、物联产品版本。')
  await expect(activate).toHaveAccessibleDescription('先完成试采预览。')
  await expect(ingest).toHaveAccessibleDescription('核对通道已激活后上报。')
  await apply.click()
  await expect(dialog.getByTestId('p08-gen-point')).toContainText('PT-01')
  await expect(dialog.getByTestId('p08-inherited-template')).toContainText(template.templateId)
  await expect(dialog.getByTestId('p08-inherited-template')).toContainText('× 0.001')
  await expect(dialog.getByLabel('乘法系数', { exact: true })).toHaveCount(0)
  await expect(activate).toBeDisabled()
  await preview.click()
  await expect(dialog.getByText(/PT-01: 120 mm → 0\.12 m/)).toBeVisible()
  await activate.click()
  await expect(activate).toHaveAccessibleDescription('绑定已激活。')
  await expect(activate).toBeDisabled()
  await expect(ingest).toBeEnabled()

  await upload('TEST-PROBE-B', 100)
  await expect(preview).toBeDisabled()
  await expect(dialog.getByTestId('p08-inherited-template')).not.toContainText(template.templateId)
  await apply.click()
  await expect(dialog.getByTestId('p08-gen-point')).toContainText('PT-02')
  await expect(preview).toBeEnabled()
  await expect(activate).toBeDisabled()

  products = [product, { ...product, version: '2', template: { ...template, version: '2' } }]
  await dialog.getByRole('button', { name: '关闭', exact: true }).last().click()
  await page.reload()
  await open.click()
  await upload('TEST-PROBE-A', 120)
  await expect(dialog.getByTestId('p08-frame-count')).toBeVisible()
  await expect(apply).toHaveCount(0)
  await expect(preview).toHaveAccessibleDescription('请补齐绑定台账测点、物联产品版本。')
})

test('P08 rejects incomplete imports and preserves the selected device and channel during ingest', async ({ page }) => {
  await fixtureSession(page, ['iot_engineer', 'viewer'], 'fixed', 'bridge')
  const transmitted: unknown[] = []
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/iot/telemetry-replays') && route.request().method() === 'POST') {
      transmitted.push(route.request().postDataJSON())
      return route.fulfill({ json: { pointId: 'SENSOR-A', outcome: 'stored' } })
    }
  })
  await page.goto('/iot/onboarding')
  await expect(page.getByTestId('p08-trial-empty')).toBeVisible()
  await page.getByTestId('p08-open-sandbox').click()
  const dialog = page.getByRole('dialog')
  const file = dialog.locator('input[type=file]')
  await file.setInputFiles({ name: 'incomplete.csv', mimeType: 'text/csv',
    buffer: Buffer.from('deviceId,channel,sampledAt,seq,field,value\nD-11,x,,2,velocity,17') })
  await expect(dialog.getByText(/报文格式无效/)).toBeVisible()
  await expect(page.getByTestId('p08-gen-ingest')).toBeDisabled()
  const frames = [{deviceId:'D-11', channel:'x', sampledAt:'2028-03-11T00:03:00+08:00', seq:2, payload:{velocity:17}},
    {deviceId:'D-11', channel:'y', sampledAt:'2028-03-11T00:04:00+08:00', seq:3, payload:{velocity:29}}]
  await file.setInputFiles({ name: 'channels.ndjson', mimeType: 'text/plain', buffer: Buffer.from(frames.map(item=>JSON.stringify(item)).join('\n')) })
  await page.getByTestId('p08-gen-device').fill('D-11')
  await page.getByTestId('p08-gen-channel').fill('y')
  await expect(dialog.getByTestId('p08-frame-count')).toHaveText('已读取 2 条报文，当前设备通道匹配 1 条。')
  await page.getByTestId('p08-gen-ingest').click()
  await expect.poll(()=>transmitted).toEqual([frames[1]])
})

test('P06 searches, sorts and paginates the authorized catalog', async ({ page }) => {
  await fixtureSession(page, ['project_admin', 'viewer'])
  let reads = 0
  await platform(page, (_route, url) => {
    if (url.pathname.endsWith('/open/assets')) reads++
  })
  await page.goto('/data/explorer')
  const table = page.getByTestId('p06-asset-table')
  const rows = table.locator('tbody tr')
  const pager = page.getByTestId('p06-asset-pagination')
  const search = page.getByRole('textbox', { name: '搜索资产' })
  const permitted = fixtureAssets('water')
  await expect(rows).toHaveCount(10)
  await expect(pager.locator('.el-pagination__total')).toContainText(String(permitted.length))
  await pager.locator('.btn-next').click()
  await expect(rows).toHaveCount(Math.min(10, permitted.length - 10))
  await pager.getByRole('combobox').press('Enter')
  await page.getByRole('option', { name: /50/ }).click()
  await expect(rows).toHaveCount(Math.min(50, permitted.length))
  const byBytes = [...permitted].sort((a, b) => a.byteSize - b.byteSize)
  await table.getByRole('button', { name: /字节数.*排序/ }).press('Enter')
  await expect(rows.first().getByTestId(`p06-asset-${byBytes[0].assetId}`)).toBeVisible()
  await table.getByRole('button', { name: /字节数.*排序/ }).press('Enter')
  await expect(rows.first().getByRole('cell', { name: byBytes.at(-1)!.byteSize.toLocaleString('zh-CN'), exact: true })).toBeVisible()
  await search.fill('w30')
  await expect(rows).toHaveCount(1)
  await expect(rows.first().getByTestId('p06-asset-W30')).toBeVisible()
  await search.fill('depth-0815.asc')
  await expect(rows).toHaveCount(1)
  await expect(rows.first().getByTestId('p06-asset-W15')).toBeVisible()
  await search.fill('无此文件')
  await expect(table.getByText('没有匹配的资产。')).toBeVisible()
  await search.clear()
  await expect(rows).toHaveCount(Math.min(50, permitted.length))
  expect(reads).toBe(1)
})

test('P07 使用服务端回执并保留原任务启停与重试参数', async ({ page }) => {
  await fixtureSession(page, ['iot_engineer'])
  const calls: { key: string; body: Record<string, unknown> }[] = []
  let stored: Record<string, unknown>[] = []
  await platform(page, route => {
    if (route.request().url().endsWith('/iot/twin-bindings')) return route.fulfill({ json: { products: [], bindings: [] } })
    if (!route.request().url().endsWith('/iot/tasks')) return
    if (route.request().method() === 'GET') return route.fulfill({ json: stored })
    const body = route.request().postDataJSON()
    expect(body).toMatchObject({ productId: 'PROD-WATER-GAUGE', targetDictCode: 'mon_water_depth', protocol: 'mqtt',
      endpoint: { topic: 'is3/poc/water_depth' } })
    calls.push({ key: route.request().headers()['idempotency-key'], body })
    const { desiredState, ...properties } = body
    if (calls.length === 1 || desiredState === 'stopped') stored = [{ ...properties, state: desiredState, listenerState: desiredState === 'online' ? 'pending' : 'stopped' }]
    return route.fulfill({ json: { taskCode: body.taskCode, state: desiredState } })
  })
  await page.goto('/iot/products?catalog=gateway')
  await expect(page.getByTestId('p07-task-code')).toHaveValue('')
  await expect(page.getByTestId('p07-host')).toHaveValue('')
  await expect(page.getByTestId('p07-port').locator('input')).toHaveValue('')
  await expect(page.getByTestId('p07-topic')).toHaveValue('is3/poc/water_depth')
  await page.getByTestId('p07-task-code').fill('LISTENER-CUSTOM-04')
  await page.getByTestId('p07-host').fill('broker.example.test')
  await page.getByTestId('p07-port').locator('input').fill('1891')
  await page.getByTestId('p07-online').click()
  await expect(page.getByTestId('p07-state')).toHaveAttribute('data-state', 'pending')
  await expect(page.getByTestId('p07-stop')).toBeEnabled()
  await expect(page.getByTestId('p07-active-topic')).toHaveCount(0)
  stored[0].listenerState = 'failed'
  await page.getByTestId('p07-refresh-tasks').click()
  await expect(page.getByTestId('p07-state')).toHaveAttribute('data-state', 'failed')
  stored[0].listenerState = 'online'
  await expect(page.getByTestId('p07-state')).toHaveAttribute('data-state', 'online')
  await expect(page.getByTestId('p07-active-topic')).toContainText('is3/poc/water_depth')
  await page.getByTestId('p07-topic').clear()
  await page.getByTestId('p07-retry').click()
  await expect(page.getByTestId('p07-replayed')).toBeVisible()
  expect(calls[1]).toEqual(calls[0])
  await page.getByTestId('p07-select-water').click()
  await expect(page.getByTestId('p07-state')).toHaveAttribute('data-state', 'online')
  await expect(page.getByTestId('p07-task-code')).not.toBeEditable()
  await expect(page.getByTestId('p07-retry')).toBeDisabled()
  await page.getByTestId('p07-stop').click()
  await expect(page.getByRole('dialog')).toContainText('LISTENER-CUSTOM-04')
  await page.getByTestId('p07-stop-confirm').click()
  await expect(page.getByTestId('p07-state')).toHaveAttribute('data-state', 'stopped')
  await expect(page.getByTestId('p07-active-topic')).toHaveCount(0)
  expect(calls[0]?.key).toBeTruthy()
  expect(calls[2]?.key).not.toBe(calls[0]?.key)
  expect(calls[2]?.body).toEqual({ ...calls[0]?.body, desiredState: 'stopped' })
  await page.getByTestId('p07-retry').click()
  await expect(page.getByTestId('p07-replayed')).toBeVisible()
  expect(calls[3]).toEqual(calls[2])
})

test('P07 仅本工程登记产品支持监听并可检索、排序和换页容量', async ({ page }) => {
  const session = await fixtureSession(page, ['iot_engineer', 'viewer'])
  await page.route(setupPath, route => {
    if (session.projectId !== projectIds.water) return route.fallback()
    const profile = fixtureSetup(session.projectId)
    profile.iot.gatewayId = 'GATEWAY-CUSTOM-25'
    profile.iot.productReferences.push({ key: 'aux', registered: false, name: ['电磁流量计', 'Flowmeter'] })
    return route.fulfill({ json: profile })
  })
  const taskRequests: string[] = []
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/iot/twin-bindings')) return route.fulfill({ json: { products: [], bindings: [] } })
    if (!url.pathname.endsWith('/iot/tasks')) return
    if (route.request().method() === 'GET') return route.fulfill({ json: [] })
    taskRequests.push(route.request().method())
    return route.fulfill({ status: 403, json: denied })
  })
  await page.goto('/iot/products?catalog=gateway')
  await expect(page.getByTestId('p07-configured-gateway')).toContainText('GATEWAY-CUSTOM-25')
  await expect(page.getByText('128 MiB', { exact: true })).toHaveCount(0)
  const rows = page.getByTestId('p07-catalog').locator('tbody tr')
  await expect(rows).toHaveCount(2)
  const ascendingFirst = await rows.first().innerText()
  await page.getByTestId('p07-sort').getByRole('combobox').press('Enter')
  await page.getByRole('option', { name: '名称降序', exact: true }).click()
  await expect(rows.first()).not.toHaveText(ascendingFirst)
  const search = page.getByRole('textbox', { name: '查找产品', exact: true })
  await search.fill('is3/poc/water_depth')
  await expect(rows).toHaveCount(1)
  await expect(rows.first()).toContainText('PROD-WATER-GAUGE')
  await search.clear()
  await page.getByTestId('p07-scope').getByRole('combobox').press('Enter')
  await page.getByRole('option', { name: '仅已登记', exact: true }).click()
  await expect(rows).toHaveCount(1)
  const pager = page.getByTestId('p07-pagination')
  await pager.getByRole('combobox').press('Enter')
  await page.getByRole('option', { name: /20/ }).click()
  await expect(pager.locator('.el-pagination__total')).toContainText('1')
  await search.fill('其他工程样例')
  await expect(page.getByText('没有匹配产品。')).toBeVisible()
  await switchBrowserProject(page, 'bridge')
  await expect(rows).toHaveCount(1)
  await expect(page.getByTestId('p07-select-aux')).toHaveCount(0)
  await expect(page.getByText(/该参考样例尚未登记/)).toBeVisible()
  await expect(page.getByText(/受控报文主题/)).toContainText('integrated_crack_meter')
  await expect(page.getByTestId('p07-online')).toHaveCount(0)
  await switchBrowserProject(page, 'energy')
  await expect(rows).toHaveCount(1)
  await expect(page.getByText(/该参考样例尚未登记/)).toBeVisible()
  await expect(page.getByText(/受控报文主题/)).toContainText('building_electricity_case')
  await expect(page.getByTestId('p07-online')).toHaveCount(0)
  await switchBrowserProject(page, 'water')
  session.role = 'viewer'
  await page.reload()
  await expect(page.getByTestId('p07-online')).toBeDisabled()
  await expect(page.getByTestId('p07-stop')).toBeDisabled()
  await expect(page.getByTestId('p07-retry')).toBeDisabled()
  expect(taskRequests).toEqual([])
})

test('P05 selects the actual registered template version and requests an explicit choice for multiple versions', async ({ page }) => {
  await fixtureSession(page, ['project_admin'])
  const setup = fixtureSetup(projectIds.water)
  const state = setupStateFixture(projectIds.water)
  const templateId = 'REG-PUMP-QA'
  let versions = ['7']
  await page.route(setupPath, route => route.fulfill({ json: { ...setup, registry: { templateId } } }))
  await page.route('**/{api,poc}/v1/project-setup', route => route.fulfill({ json: {
    ...state, registryTemplates: versions.map(version => ({ templateId, version })),
  } }))
  await page.route('**/{api,poc}/v1/objects', route => route.fulfill({ json: facilities }))
  await page.route('**/{api,poc}/v1/registry-templates/**', route => route.fulfill({ json: {
    ...JSON.parse(sample('requests/saveRegistryTemplate.json').toString()), templateId, version: '7',
  } }))
  await page.goto('/data/registry')
  await page.getByTestId('registry-open-import').click()
  await expect(page.getByTestId('registry-template-version')).toContainText('7')
  await Promise.all([page.waitForRequest('**/REG-PUMP-QA/versions/7'), page.getByTestId('registry-load-template').click()])
  versions = ['5', '7']
  await page.reload()
  await page.getByTestId('registry-open-import').click()
  await expect(page.getByTestId('registry-load-template')).toBeDisabled()
  await page.getByTestId('registry-template-version').click()
  await page.getByRole('option', { name: '7', exact: true }).click()
  await expect(page.getByTestId('registry-load-template')).toBeEnabled()
})

test('P05 多个根对象时由用户选择上级', async ({ page }) => {
  await fixtureSession(page, ['project_admin', 'viewer'])
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/objects')) return route.fulfill({ json: [
      { objectId: 'CLUSTER-A', parentId: null, kind: 'area', name: '甲工程片区' },
      { objectId: 'CLUSTER-B', parentId: null, kind: 'area', name: '乙工程片区' },
    ] })
  })
  await page.goto('/data/registry')
  const tree = page.getByTestId('registry-object-tree')
  await expect(tree.getByText('甲工程片区', { exact: false })).toBeVisible()
  const parent = page.getByTestId('registry-direct-parent')
  await page.getByTestId('registry-open-create').click()
  await expect(parent.getByRole('combobox')).toHaveValue('')
  await expect(parent).not.toContainText('CLUSTER-A')
  await page.getByRole('dialog').getByRole('button', { name: '取消', exact: true }).click()
  await tree.getByText('乙工程片区', { exact: false }).click()
  await page.getByTestId('registry-open-create').click()
  await expect(parent).toContainText('CLUSTER-B · 乙工程片区')
})

test('P02 and P09 use the registered facility model for its own measurement point', async ({ page }) => {
  const facility = fixtureSetup(projectIds.water).profile.surveyedFacility
  const pointId = 'PT-FACILITY-TEST'
  const pointPage = pointPageFixture([...facilities,
    { objectId: facility.id, kind: 'facility', name: facility.nameZh },
    { objectId: pointId, kind: 'point', name: '设施测试测点', parentId: facility.id },
  ])
  const modelPath = `/poc/v1/assets/${facility.model.assetId}/versions/${facility.model.version}/content`
  let facilityReads = 0
  let submitted = false
  await fixtureSession(page, ['project_admin', 'iot_engineer'])
  await platform(page, (route, url) => {
    if (url.pathname === modelPath) {
      facilityReads++
      return route.fulfill({ body: geometry, headers: { 'Content-Length': String(geometry.length) } })
    }
    if (facility.replay && url.pathname.endsWith('/' + facility.replay.assetId + '/versions/' + facility.replay.version + '/content')) {
      return route.fulfill({ contentType: 'application/json', body: sample('files/case-spatial/shatin/ns23/replay.json') })
    }
    if (url.pathname.endsWith('/iot/facility-zone-bindings')) return route.fulfill({
      status: 404, json: { code: 'NOT_FOUND', message: 'No facility bindings in this fixture' },
    })
    if (url.pathname.endsWith('/measurement-points')) return route.fulfill({ json: pointPage })
    if (url.pathname.endsWith('/point-placements/' + pointId)) {
      const input = route.request().postDataJSON()
      expect(input).toMatchObject({ expectedRevision: 0, coordinate: { placement: {
        method: 'model-surface', layerId: 'facility:' + facility.id, asset: facility.model,
      } } })
      submitted = true
      return route.fulfill({ json: { pointId, bimElementId: input.bimElementId, coordinate: input.coordinate, revision: 1 } })
    }
  })
  await page.goto('/space/models')
  const catalog = page.getByTestId('p02-model-directory')
  await catalog.getByRole('textbox', { name: '搜索工程模型' }).fill(facility.model.assetId)
  await catalog.getByRole('button', { name: new RegExp(facility.model.assetId) }).click()
  await expect(page.getByTestId('p02-viewport')).toHaveAttribute('data-asset', facility.model.assetId)
  await expect(page.getByTestId('p02-viewport').locator('canvas')).toBeVisible()
  expect(facilityReads).toBeGreaterThan(0)
  await switchBrowserRole(page, 'iot_engineer')
  await page.goto('/iot/twin-unify')
  await page.getByRole('button', { name: '构件布点', exact: true }).click()
  await page.getByTestId('point-row-' + pointId).click()
  const modelReference = page.getByTestId('placement-model-ref')
  await expect(modelReference).toContainText(facility.model.assetId)
  expect(await modelReference.evaluate(element => {
    const panel = element.closest('aside')!
    return element.getBoundingClientRect().right <= panel.getBoundingClientRect().right
  })).toBe(true)
  const viewport = page.getByTestId('p09-geometry')
  await expect(viewport).toHaveAttribute('data-asset', facility.model.assetId)
  const components = page.getByTestId('p09-part')
  await components.locator('summary').click()
  await components.getByRole('button').first().click()
  const focus = await viewport.getByTestId('model-focus').boundingBox()
  expect(focus).not.toBeNull()
  await page.getByTestId('p09-place').click()
  const selected = focus!
  await page.mouse.click(selected.x + selected.width / 2, selected.y + selected.height / 2)
  await expect(page.getByTestId('p09-placement-draft')).toBeVisible()
  await page.getByTestId('p09-submit').click()
  await expect(page.getByTestId('p09-result')).toContainText('v1')
  expect(submitted).toBe(true)
  await page.getByTestId('point-row-PT-01').click()
  await expect(page.getByTestId('placement-model-ref')).toContainText('DISPLAY')
})

test('P02 publishes a selected facility model version and P09 flags old model coordinates', async ({ page }) => {
  const initial = fixtureSetup(projectIds.water)
  const facility = initial.profile.surveyedFacility
  const nextModel = { ...facility.model, version: 'survey.2' }
  const areaModel = { assetId: 'REGION-DISPLAY', version: 'geo.1' }
  initial.spatialRegions = [{
    objectId: 'AREA-01', model: areaModel, boundary: { assetId: 'BOUND', version: '1' },
    footprints: { assetId: 'OUTLINES', version: '1' }, featureIdField: 'BuildingCSUID',
    terrain: { assetId: 'GIS-DEM', version: '1' }, verticalDatum: 'HKPD', objects: [],
  }]
  const pointId = 'PT-FACILITY-TEST'
  const objects = [...facilities,
    { objectId: facility.id, kind: 'facility', name: facility.nameZh, parentId: 'AREA-01' },
    { objectId: pointId, kind: 'point', name: '设施测试测点', parentId: facility.id },
  ]
  const state = setupStateFixture(projectIds.water)
  let configuration = initial
  let staleOnce = true
  let publications = 0
  await fixtureSession(page, ['project_admin', 'iot_engineer', 'viewer'])
  await page.route(setupPath, route => route.fulfill({ json: configuration }))
  await page.route('**/{api,poc}/v1/project-setup', route => route.fulfill({ json: state }))
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/objects')) return route.fulfill({ json: objects })
    if (url.pathname.endsWith('/open/assets')) return route.fulfill({ json: [
      ...fixtureAssets('water'), { ...nextModel, fileName: 'updated-model.glb', mediaType: 'model/gltf-binary' },
      { ...areaModel, fileName: 'regional-model.gltf', mediaType: 'model/gltf+json' },
    ] })
    if (url.pathname.endsWith('/project-setup/preview')) {
      const body = route.request().postDataJSON()
      expect(body.expectedGeneration).toBe(state.generation)
      expect(body.configuration).toEqual({ ...initial, profile: { ...initial.profile,
        facilityPlacementModels: [{ facilityId: facility.id, model: nextModel }],
      } })
      if (staleOnce) {
        staleOnce = false
        state.generation++
        return route.fulfill({ status: 409, json: { code: 'VERSION_CONFLICT', message: 'changed' } })
      }
      return route.fulfill({ json: { valid: true, issues: [], changes: [] } })
    }
    if (url.pathname.endsWith('/project-setup/publications')) {
      const body = route.request().postDataJSON()
      expect(body.expectedGeneration).toBe(state.generation)
      configuration = body.configuration
      state.currentVersion = body.version
      state.generation++
      publications++
      return route.fulfill({ json: state })
    }
    if (url.pathname.endsWith('/measurement-points')) return route.fulfill({ json: pointPageFixture(objects) })
    if (url.pathname.endsWith('/iot/twin-bindings')) return route.fulfill({ json: {
      bindings: [], products: [], pointLocations: [{ pointId, revision: 1, bimElementId: 'ENT-01', coordinate: {
        e: 2, n: 3, u: 1, crs: facility.model.assetId + ':v' + facility.model.version + '/XYZ',
        placement: { method: 'model-surface', asset: facility.model, layerId: 'facility:' + facility.id },
      } }],
    } })
    if ([facility.model.assetId, areaModel.assetId].some(assetId => url.pathname.includes('/assets/' + assetId + '/versions/')))
      return route.fulfill({ body: geometry, headers: { 'Content-Length': String(geometry.length) } })
    if (url.pathname.includes('/assets/' + facility.replay.assetId + '/versions/')) return route.fulfill({
      contentType: 'application/json', body: sample('files/case-spatial/shatin/ns23/replay.json'),
    })
    if (url.pathname.endsWith('/iot/facility-zone-bindings')) return route.fulfill({ status: 404, json: denied })
  })
  await page.goto('/space/models')
  const directory = page.getByTestId('p02-model-directory')
  const link = directory.getByTestId('p02-model-link')
  const dialog = page.getByRole('dialog')
  const placementMenuItem = page.getByTestId('p02-placement-purpose')
  const analysisMenuItem = page.getByTestId('p02-analysis-purpose')
  const openPlacement = async () => {
    await link.click()
    await placementMenuItem.click()
    await expect(dialog).toHaveAccessibleName('设施布点模型')
  }
  const target = dialog.getByRole('combobox', { name: '目标设施' })
  const save = dialog.getByTestId('p02-facility-model-save')
  const selectTarget = async (id: string) => {
    await target.click()
    await page.getByRole('option', { name: new RegExp(id) }).click()
  }
  const selectVersion = async (version: string, assetId = facility.model.assetId) => {
    await directory.getByRole('button', { name: new RegExp(assetId + ' · v' + version + '(?: |$)') }).click()
    await openPlacement()
    await expect(dialog.getByTestId('p02-selected-facility-model')).toContainText(assetId + ' · v' + version)
    await expect(dialog.getByRole('combobox')).toHaveCount(1)
    await expect(save).toBeDisabled()
  }
  await expect(link).toHaveCount(1)
  await expect(link).toHaveText('关联模型')
  await link.click()
  await expect(placementMenuItem).toBeVisible()
  await analysisMenuItem.click()
  await expect(dialog).toHaveAccessibleName('区域计算模型')
  await expect(dialog.getByTestId('spatial-link-region')).toBeVisible()
  await expect(dialog.getByTestId('spatial-link-save')).toBeDisabled()
  await dialog.getByRole('button', { name: '关闭', exact: true }).click()
  await selectVersion(facility.model.version)
  await selectTarget(facility.id)
  await expect(dialog.getByRole('status')).toContainText('该设施已使用此版本')
  await expect(save).toBeDisabled()
  await selectTarget('FAC-001')
  await expect(dialog.getByRole('status')).toContainText('直属测点')
  await expect(save).toBeEnabled()
  await dialog.getByRole('button', { name: '关闭', exact: true }).click()
  await directory.getByRole('textbox', { name: '搜索工程模型' }).fill('vsurvey.2')
  await selectVersion(nextModel.version)
  await selectTarget(facility.id)
  await expect(dialog.getByTestId('p02-current-facility-model')).toHaveText(facility.model.assetId + ' · v' + facility.model.version)
  await expect(save).toHaveText('替换关联')
  await save.click()
  await expect(dialog.getByTestId('p02-facility-model-error')).toContainText('工程配置已更新')
  await expect(save).toBeDisabled()
  expect(publications).toBe(0)
  await dialog.getByRole('button', { name: '重新读取', exact: true }).click()
  await expect(dialog.getByTestId('p02-selected-facility-model')).toContainText('vsurvey.2')
  await save.click()
  await expect(dialog.getByTestId('p02-facility-model-saved')).toBeVisible()
  await expect(save).toBeDisabled()
  expect(publications).toBe(1)
  await dialog.getByRole('button', { name: '关闭', exact: true }).click()
  await expect(directory.locator('button[aria-pressed="true"]')).toContainText('vsurvey.2')
  await openPlacement()
  await selectTarget(facility.id)
  await expect(dialog.getByRole('status')).toContainText('已使用此版本')
  await expect(save).toBeDisabled()
  await dialog.getByRole('button', { name: '关闭', exact: true }).click()
  await switchBrowserRole(page, 'iot_engineer')
  await page.goto('/iot/twin-unify')
  await page.getByRole('button', { name: '构件布点', exact: true }).click()
  await page.getByTestId('point-row-' + pointId).click()
  await expect(page.getByTestId('placement-model-ref')).toContainText('vsurvey.2')
  await expect(page.getByTestId('p09-placement-model-updated')).toContainText('需重新布点')
  await expect(page.getByTestId('p09-coordinate')).toHaveText('2.000 / 3.000 / 1.000')
  await page.getByTestId('point-row-PT-01').click()
  await expect(page.getByTestId('placement-model-ref')).toContainText('DISPLAY v1')
  await expect(page.getByTestId('p09-placement-model-updated')).toHaveCount(0)
  const catalogReads: string[] = []
  page.on('request', request => {
    if (new URL(request.url()).pathname.endsWith('/open/assets')) catalogReads.push(request.url())
  })
  await switchBrowserRole(page, 'viewer')
  await page.goto('/space/models')
  await selectVersion('1', 'DISPLAY')
  await selectTarget(facility.id)
  await expect(dialog).toContainText('仅工程与数据管理员可保存关联')
  await expect(save).toHaveText('替换关联')
  await expect(save).toBeDisabled()
  await dialog.getByRole('button', { name: '关闭', exact: true }).click()
  await directory.getByRole('button', { name: /REGION-DISPLAY · vgeo\.1/ }).click()
  await expect(directory.locator('button[aria-pressed="true"]')).toContainText('计算区域 · AREA-01')
  await expect(link).toHaveText('查看关联')
  await link.click()
  await analysisMenuItem.click()
  await expect(dialog).toHaveAccessibleName('区域计算模型')
  await dialog.getByTestId('spatial-link-region').click()
  await page.getByRole('option', { name: /\(AREA-01\)/ }).click()
  await expect(dialog.getByTestId('spatial-link-datum')).toHaveValue('HKPD')
  await expect(dialog.getByTestId('spatial-link-save')).toBeDisabled()
  expect(catalogReads).toHaveLength(0)
  expect(publications).toBe(1)
})

for (const role of ['iot_engineer', 'project_admin']) {
  test(`P09 拾取构件并核对 ${role} 岗位的布点权限`, async ({ page }) => {
    await fixtureSession(page, [role, 'viewer'])
    let submissions = 0
    const storedLocations: Record<string, unknown>[] = []
    const model = page.getByTestId('p09-geometry')
    await platform(page, (route, url) => {
      if (url.pathname.endsWith('/iot/facility-zone-bindings')) return route.fulfill({
        status: 404, json: { code: 'NOT_FOUND', message: 'No facility bindings in this fixture' },
      })
      if (url.pathname.endsWith('/assets/SHATIN-NS23-REPLAY/versions/1/content')) return route.fulfill({
        contentType: 'application/json', body: sample('files/case-spatial/shatin/ns23/replay.json'),
      })
      if (url.pathname.endsWith('/objects')) return route.fulfill({ json: [
        ...facilities,
        { objectId: 'PT-SPAN-01', parentId: 'SPAN-01', kind: 'point', name: '中跨测点' },
      ] })
      if (url.pathname.endsWith('/measurement-points')) return route.fulfill({json:pointPageFixture([
        ...facilities,
        { objectId: 'PT-SPAN-01', parentId: 'SPAN-01', kind: 'point', name: '中跨测点' },
      ])})
      if (url.pathname.endsWith('/iot/twin-bindings')) return route.fulfill({ json: {
        bindings: [], products: [], channelBindings: [], pointLocations: storedLocations,
      } })
      if (!url.pathname.endsWith('/iot/point-placements/PT-01')) return
      submissions++
      expect(route.request().postDataJSON()).toMatchObject({ expectedRevision: 0, bimElementId: 'BIM-ENT-NORTH-01', coordinate: {
          crs: 'DISPLAY:v1/XYZ', placement: { method: 'model-surface', configurationVersion: setupStateFixture(projectIds.water).currentVersion },
        } })
      const { coordinate, bimElementId } = route.request().postDataJSON()
      const location = { pointId: 'PT-01', coordinate, bimElementId, revision: 1 }
      storedLocations.push(location)
      return route.fulfill({ json: location })
    })
    await page.goto('/iot/twin-unify')
    await page.getByRole('button', { name: '构件布点', exact: true }).click()
    await expect(model).toHaveAttribute('data-state', 'ready')
    const directory = page.getByTestId('p09-point')
    const search = directory.getByRole('textbox', { name: '搜索测点编号或名称' })
    await directory.getByRole('combobox', { name: '测点分类' }).press('Enter')
    await page.getByRole('option', { name: '中跨', exact: true }).click()
    await expect(directory.getByTestId('point-row-PT-SPAN-01')).toBeVisible()
    await expect(directory.getByTestId('point-row-PT-01')).toHaveCount(0)
    await search.fill('no such point')
    await expect(directory.getByRole('status')).toContainText('没有匹配的测点')
    await directory.getByRole('button', { name: '清除筛选' }).click()
    await search.fill('北入口水尺')
    await expect(directory.getByTestId('point-row-PT-01')).toBeVisible()
    await expect(directory.getByTestId('point-row-PT-SPAN-01')).toHaveCount(0)
    await page.getByTestId('p09-geometry-point-ENT-01').click()
    await expect(directory.getByTestId('point-row-PT-01')).toHaveAttribute('aria-pressed', 'true')
    await expect(page.getByTestId('p09-component')).toHaveText('BIM-ENT-NORTH-01')
    if (role !== 'iot_engineer') {
      await expect(page.getByTestId('p09-place')).toHaveCount(0)
      await expect(page.getByTestId('p09-submit')).toHaveCount(0)
      expect(submissions).toBe(0)
      return
    }
    const submit = page.getByTestId('p09-submit')
    await expect(submit).toBeDisabled()
    const placement = page.getByTestId('p09-place')
    await placement.click()
    const canvas = (await model.locator('canvas').boundingBox())!
    const focus = await model.getByTestId('model-focus').boundingBox()
    const candidates = [
      ...(focus ? [[focus.x + focus.width / 2, focus.y + focus.height / 2]] : []),
      ...[[0, 0], [0, 12], [0, -12], [10, 0], [-10, 0]].map(([x, y]) =>
        [canvas.x + canvas.width / 2 + x, canvas.y + canvas.height / 2 + y]),
    ]
    for (const [x, y] of candidates) {
      await page.mouse.click(x, y)
      if (await submit.isEnabled()) break
    }
    await expect(submit).toBeEnabled()
    await submit.click()
    await expect(page.getByTestId('p09-result')).toContainText('位置已保存 · v1')
    await expect(placement).toHaveText('重新布点')
    expect(submissions).toBe(1)
    await expectFullWidthWithCollapsedWings(page, 'p09')
  })
}

test('P10 区分缺测，按设备映射读数，并分别核对最新值与窗口超限', async ({ page }) => {
  await fixtureSession(page, ['operator', 'viewer'])
  const requested: string[] = []
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/objects') && route.request().headers()['x-is3-session-context']?.includes('PRJ-BRIDGE')) {
      return route.fulfill({ json: ['C01', 'C02', 'C03', 'C04'].map(objectId => ({ objectId, kind: 'point', name: objectId })) })
    }
    if (!url.pathname.endsWith('/observations')) return
    const id = url.searchParams.get('pointId') ?? ''
    requested.push(id)
    expect([...url.searchParams.keys()].sort()).toEqual(['from', 'pointId', 'to'])
    expect(url.searchParams.get('from')).toBe(id.startsWith('PT-') ? '2026-11-16T08:10:00+08:00' : '2026-11-16T08:00:00+08:00')
    expect(url.searchParams.get('to')).toBe('2026-11-16T08:35:00+08:00')
    if (id === 'PT-01') return route.fulfill({ json: [observation(id, '10', .09), observation(id, '15', .12), observation(id, '20', null)] })
    if (id === 'PT-02') return route.fulfill({ json: [observation(id, '15', .08)] })
    if (id === 'C04') return route.fulfill({ json: ['00', '05', '10', '15'].map((minute, index) =>
      observation(id, minute, [.11, .098, .114, .1][index]!, 'mm')) })
    const bridge: Record<string, number | undefined> = { C01: .14, C02: .05, C03: .08, C04: .11 }
    const value = bridge[id]
    return route.fulfill({ json: ['00', '05', '10', '15'].map((minute, index) =>
      observation(id, minute, value === undefined ? null : value + (index % 2) * .001, 'mm')) })
  })
  await page.goto('/iot/signal-lab')
  await page.getByTestId('p10-refresh').click()
  await expect(page.getByTestId('p10-PT-01-08:15')).toContainText('0.120 m')
  await expect(page.getByTestId('p10-PT-01-08:20')).toHaveAttribute('data-state', 'missing')
  await expect(page.getByTestId('p10-PT-01-08:30')).toHaveAttribute('data-state', 'missing')
  await expect(page.getByTestId('p10-PT-01-08:20').locator('xpath=ancestor::tr')).toContainText('缺测 · 已记录')
  await expect(page.getByTestId('p10-PT-01-08:30').locator('xpath=ancestor::tr')).toContainText('缺测 · 未收到')
  const chart = page.getByTestId('p10-chart')
  await expect(chart.locator('canvas')).toBeVisible({ timeout: 15000 })
  await setTheme(page, 'dark')
  const dark = await chart.getAttribute('data-theme-palette')
  await setTheme(page, 'light')
  await expect(chart).not.toHaveAttribute('data-theme-palette', dark ?? '')
  await page.getByText('按设备', { exact: true }).click()
  await page.getByTestId('p10-device').getByRole('combobox').click()
  await page.getByRole('option', { name: 'DEV-02 / h · PT-02', exact: true }).click()
  await page.getByTestId('p10-refresh').click()
  await expect(page.getByTestId('p10-PT-02-08:15')).toContainText('0.080 m')
  await expect(page.getByTestId('p10-PT-01-08:15')).toHaveCount(0)
  await setLocale(page, 'en-US')
  await expect(page.getByRole('heading', { name: 'Time Series & Signals' })).toBeVisible()
  await switchBrowserProject(page, 'bridge')
  await page.getByTestId('p10-refresh').click()
  await expect(page.getByTestId('p10-point-C01')).toHaveAttribute('data-alarm', 'true')
  await expect(page.getByTestId('p10-point-C01')).toContainText('First · 0.14 mm')
  const c04 = page.getByTestId('p10-point-C04')
  await expect(c04).toHaveAttribute('data-alarm', 'false')
  await expect(c04).toHaveAttribute('data-window-alarm', 'true')
  await expect(c04).toContainText('First · 0.11 mm')
  await expect(c04).toContainText('Latest observation · 0.10 mm')
  await expect(c04).toContainText('Window peak · 0.11 mm')
  await expect(c04).toContainText('Above threshold in window')
  await expect(page.getByTestId('p10-point-C02')).toHaveAttribute('data-alarm', 'false')
  await expect(page.getByTestId('p10-point-C02')).toHaveAttribute('data-window-alarm', 'false')
  await expect(page.getByRole('img', { name: 'Mean-removed spectrum' }).locator('canvas')).toBeVisible()
  const table = page.getByTestId('p10-values')
  const rows = table.locator('tbody tr')
  const pager = page.getByTestId('p10-row-pagination')
  await expect(rows).toHaveCount(10)
  await pager.locator('.btn-next').click()
  await expect(rows.first()).toContainText('08:10')
  await page.getByRole('textbox', { name: 'Search time values' }).fill('C04')
  await expect(rows).toHaveCount(8)
  await table.getByRole('button', { name: 'Sort by Sample time', exact: true }).press('Enter')
  await table.getByRole('button', { name: 'Sort by Sample time', exact: true }).press('Enter')
  await expect(rows.first()).toContainText('08:35')
  expect(requested.sort()).toEqual(['C01', 'C02', 'C03', 'C04', 'PT-01', 'PT-02'])
})

test('P10 以工程时区和有效位数呈现跨午夜记录', async ({ page }) => {
  const session = await fixtureSession(page, ['viewer'])
  const from = '2028-03-10T22:52:00Z'
  const to = '2028-03-10T23:13:00Z'
  const pointId = 'FLUX-NORTH'
  await page.route(setupPath, route => {
    const profile = fixtureSetup(session.projectId)
    profile.iot.signal = { from, to, timeZone: 'Europe/Zurich', intervalMinutes: 1, useObservationTimes: true, decimals: 3 }
    return route.fulfill({ json: profile })
  })
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/objects')) return route.fulfill({ json: [{ objectId: pointId, kind: 'point', name: '北区流量' }] })
    if (!url.pathname.endsWith('/observations')) return
    expect(url.searchParams.get('pointId')).toBe(pointId)
    expect(url.searchParams.get('from')).toBe(from)
    expect(url.searchParams.get('to')).toBe(to)
    return route.fulfill({ json: [from, to].map((sampledAt, index) => ({
      ...observation(pointId, '10', index === 0 ? 0 : 1.127), sampledAt, unit: 'L/s',
    })) })
  })
  await page.goto('/iot/signal-lab')
  await setLocale(page, 'en-US')
  await expect(page.getByRole('heading', { name: /Observation series.*Europe\/Zurich/ })).toBeVisible()
  await page.getByTestId('p10-refresh').click()
  const rows = page.getByTestId('p10-values').getByRole('row')
  await expect(rows.filter({ hasText: '23:52' })).toContainText('03/10')
  await expect(rows.filter({ hasText: '23:52' })).toContainText('0.000 L/s')
  await expect(rows.filter({ hasText: '00:13' })).toContainText('03/11')
  await expect(rows.filter({ hasText: '00:13' })).toContainText('1.127 L/s')
})

test('P10 无设备映射或查看权限时不发送时序请求', async ({ page }) => {
  const session = await fixtureSession(page, ['operator', 'viewer'])
  let lookupCount = 0
  let observationCount = 0
  await platform(page, (route, url) => {
    if (url.pathname.endsWith('/objects')) {
      lookupCount++
      return route.fulfill({ json: [{ objectId: 'PT-OTHER', kind: 'monitor_point', parentId: null, name: '另一个测点' }] })
    }
    if (url.pathname.endsWith('/observations')) {
      observationCount++
      return route.fulfill({ json: [] })
    }
  })
  await page.goto('/iot/signal-lab')
  await page.getByText('按设备', { exact: true }).click()
  await expect(page.getByText('当前项目没有可读取的设备通道映射。')).toBeVisible()
  await expect(page.getByTestId('p10-refresh')).toBeDisabled()
  expect(lookupCount).toBe(1)
  session.allowedRoles = ['operator']
  await page.reload()
  await expect(page.getByText('当前账号没有查看监测时序的权限。')).toBeVisible()
  await expect(page.getByTestId('p10-refresh')).toHaveCount(0)
  expect(lookupCount).toBe(1)
  expect(observationCount).toBe(0)
})

test('P10 FFT preserves observed zero and excludes gaps from the computation', () => {
  const step = 1000
  const values = [0, 1, 0, -1, null, 200, 200].map((value, index) => ({ value, time: step * index }))
  const bins = spectrum(values, step)
  expect(bins).toHaveLength(2)
  expect(bins[0].hz).toBe(.25)
  expect(bins[0].amplitude).toBeCloseTo(1, 10)
  expect(bins[1].amplitude).toBeCloseTo(0, 10)
  expect(spectrum([{ time: 0, value: 1 }, { time: 2000, value: 1 }], step)).toEqual([])
})

test('字典从平台回读，新版本移除字段后旧版本仍完整', async ({ page, baseURL }, info) => {
  await asBrowser(page, baseURL!, { account: 'project_admin', role: 'project_admin' })
  await page.goto('/data/dictionaries')
  const code = `review_${randomUUID().slice(0, 8)}`
  const lookup = page.getByTestId('p04-search')
  const catalog = page.getByTestId('p04-catalog')
  await page.getByTestId('p04-new').click()
  await page.getByTestId('p04-code').fill(code)
  await page.getByTestId('p04-label').fill('资产维护验证字典')
  for (const [index, field] of [[1, 'assetCode'], [2, 'assetName']] as const) {
    if (index === 2) await page.getByTestId('p04-add-field').click()
    await page.getByRole('textbox', { name: `字段编码 ${index}`, exact: true }).fill(field)
    await page.getByRole('textbox', { name: `字段名称 ${index}`, exact: true }).fill(field)
  }
  await page.screenshot({ path: info.outputPath('新增字典与字段.png') })
  await page.getByTestId('p04-publish').click()
  await expect(page.getByTestId('p04-state')).toContainText(`${code} · v1`)
  await page.reload()
  await lookup.fill(code)
  const original = catalog.getByRole('row').filter({ hasText: code })
  await expect(original).toContainText('已发布 · v1')
  await original.getByRole('button', { name: '查看', exact: true }).click()
  await expect(page.locator('.dict-detail-card')).toContainText('assetName')
  await expect(page.getByRole('textbox', { name: '字段编码 2', exact: true })).toHaveCount(0)
  await original.getByTestId('p04-copy').click()
  await expect(page.getByTestId('p04-version')).toHaveValue('2')
  await page.getByTestId('p04-label').fill('资产维护验证字典新版')
  await page.getByRole('button', { name: '移除第 2 个草稿字段', exact: true }).click()
  await expect(page.getByRole('textbox', { name: '字段编码 2', exact: true })).toHaveCount(0)
  await page.getByTestId('p04-publish').click()
  await expect(page.getByTestId('p04-state')).toContainText(`${code} · v2`)
  const response = await page.request.get('/poc/v1/dictionaries')
  expect(response.status()).toBe(200)
  const releases = (await response.json()).filter((item: typeof entranceDictionary) => item.dictCode === code)
  expect(releases.map((item: typeof entranceDictionary) => [item.version, item.fields.length])).toEqual([['1', 2], ['2', 1]])
  await page.screenshot({ path: info.outputPath('已发布字典版本.png') })
  await switchBrowserProject(page, 'bridge')
  await lookup.fill(code)
  await expect(catalog.getByText('没有匹配的字典。')).toBeVisible()
  await switchBrowserProject(page, 'water')
  await asBrowser(page, baseURL!, { role: 'viewer' })
  await page.reload()
  await expect(page.getByTestId('p04-new')).toBeDisabled()
})

test('台账手工新增、移除确认、重新映射保留修订并提交对象变更', async ({ page, baseURL }, info) => {
  await asBrowser(page, baseURL!, { account: 'project_admin', role: 'project_admin' })
  await page.goto('/data/registry')
  await page.getByTestId('registry-open-import').click()
  const entry = `PT-REVIEW-${randomUUID().slice(0, 8)}`
  const dialog = page.getByRole('dialog').last()
  const preview = page.getByTestId('registry-preview')
  const row = page.getByRole('row', { name: /批准第/ }).filter({ hasText: entry })
  const tree = page.getByTestId('registry-object-tree')
  await page.getByTestId('registry-load-sample').click()
  await page.getByRole('button', { name: '移除第 5 行', exact: true }).click()
  await dialog.getByRole('button', { name: '取消', exact: true }).click()
  await expect(page.getByTestId('registry-row-5')).toBeVisible()
  await page.getByRole('button', { name: '移除第 5 行', exact: true }).click()
  await page.getByTestId('registry-remove-confirm').click()
  await expect(page.getByTestId('registry-row-5')).toHaveCount(0)
  await page.getByTestId('registry-add').click()
  await expect(page.getByTestId('registry-row-save')).toBeDisabled()
  await page.getByTestId('registry-row-id').fill(entry)
  await page.getByTestId('registry-row-name').fill('新增核对测点')
  await page.getByTestId('registry-row-parent').click()
  await page.getByRole('option', { name: /AREA-01/ }).click()
  await page.getByTestId('registry-row-kind').click()
  await page.getByRole('option', { name: '测点', exact: true }).click()
  await page.screenshot({ path: info.outputPath('新增台账行.png') })
  await page.getByTestId('registry-row-save').click()
  await expect(row).toContainText('新增核对测点')
  await page.getByTestId('registry-load-template').click()
  await expect(row).toContainText('新增核对测点')
  await expect(page.getByTestId('registry-row-5')).toHaveCount(0)
  const submitRow = async () => {
    await preview.click()
    await expect(row).toContainText('可提交')
    await row.locator('label.el-checkbox').click()
    await expect(row.getByRole('checkbox')).toBeChecked()
    await page.getByTestId('registry-commit').click()
    await expect(page.getByTestId('registry-receipt')).toContainText('已提交 1 条记录')
  }
  await submitRow()
  await page.getByRole('button', { name: '关闭导入窗口' }).click()
  await tree.getByText(`${entry} · 新增核对测点`).click()
  await page.getByTestId('registry-edit-object').click()
  await expect(page.getByTestId('registry-row-id')).not.toBeEditable()
  await page.getByTestId('registry-row-name').fill('已更新核对测点')
  await page.getByTestId('registry-row-save').click()
  await page.getByRole('button', { name: '应用字段对应', exact: true }).click()
  await expect(row).toContainText('已更新核对测点')
  await submitRow()
  await page.getByRole('button', { name: '关闭导入窗口' }).click()
  await expect(tree).toContainText(`${entry} · 已更新核对测点`)
  await expect(page.getByTestId('registry-catalog-table')).toContainText('已更新核对测点')
  const response = await page.request.get('/poc/v1/objects')
  expect(response.status()).toBe(200)
  expect(await response.json()).toEqual(expect.arrayContaining([
    expect.objectContaining({ objectId: entry, name: '已更新核对测点', parentId: 'AREA-01' }),
  ]))
  await asBrowser(page, baseURL!, { role: 'viewer' })
  await page.reload()
  await expect(page.getByTestId('registry-open-create')).toBeDisabled()
  await expect(page.getByTestId('registry-open-import')).toBeDisabled()
})

test('监听任务跨刷新新增、编辑、停止以及岗位限制', async ({ page, baseURL }, info) => {
  await asBrowser(page, baseURL!, { account: 'project_admin', role: 'iot_engineer' })
  await page.goto('/iot/products?catalog=gateway')
  const code = `IOT-REVIEW-${randomUUID().slice(0, 8)}`
  const list = page.getByTestId('p07-tasks')
  const row = list.getByRole('row').filter({ hasText: code })
  await page.getByTestId('p07-new-task').click()
  await page.getByTestId('p07-task-code').fill(code)
  await page.getByTestId('p07-host').fill('127.0.0.1')
  await page.getByTestId('p07-port').locator('input').fill('1883')
  await page.getByTestId('p07-topic').fill('is3/poc/review')
  await page.getByTestId('p07-online').click()
  await expect(row).toContainText('is3/poc/review')
  await page.reload()
  await row.getByRole('button', { name: '编辑', exact: true }).click()
  await expect(page.getByTestId('p07-task-code')).not.toBeEditable()
  await page.getByTestId('p07-topic').fill('is3/poc/review_edited')
  await page.getByTestId('p07-online').click()
  await expect(row).toContainText('is3/poc/review_edited')
  await page.getByTestId('p07-stop').click()
  const dialog = page.getByRole('dialog')
  await expect(dialog).toContainText(code)
  await dialog.getByRole('button', { name: '取消', exact: true }).click()
  // Allow the station and the browser to poll after the broker acknowledges the edited subscription.
  await expect(row).toContainText('在线', { timeout: 12_000 })
  await page.getByTestId('p07-stop').click()
  await page.getByTestId('p07-stop-confirm').click()
  await expect(row).toContainText('已停止')
  await page.reload()
  await page.getByTestId('p07-task-search').fill(code)
  await expect(row).toContainText('已停止')
  await expect(list.getByRole('row').filter({ hasText: 'is3/poc/review_edited' })).toHaveCount(1)
  await page.screenshot({ path: info.outputPath('监听任务回读.png') })
  await asBrowser(page, baseURL!, { role: 'project_admin' })
  await page.reload()
  await expect(row.getByRole('button', { name: '查看', exact: true })).toBeVisible()
  await expect(page.getByTestId('p07-new-task')).toBeDisabled()
  await asBrowser(page, baseURL!, { role: 'viewer' })
  await page.reload()
  await expect(page.getByTestId('p07-online')).toBeDisabled()
  expect((await page.request.get('/poc/v1/iot/tasks')).status()).toBe(403)
})
