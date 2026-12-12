import { createHash } from 'node:crypto'
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { expect, test, type BrowserContext, type Download, type Locator, type Page, type Route } from '@playwright/test'
import type { components } from '../src/generated/platform.openapi'
import { depthHighlightMask, rasterPosition, readAsciiGrid, sampleRaster } from '../src/adapters/rasterGrid'
import type { RasterFrame } from '../src/adapters/SceneEngineAdapter'
import type { ProjectSetup } from '../src/stores/projectSetup'
import { buildFloodReplay } from '../src/views/scenes/floodReplay'
import { fixtureSession, fixtureSetup, isAccountRoute, pointPageFixture, projectIds, requiredEnv, setLocale, setTheme, setupPath, setupStateFixture, switchBrowserProject, switchBrowserRole, switchCockpitView } from './official-runtime'

type Run = components['schemas']['RunRequest']
type RunState = components['schemas']['RunState']
type Manifest = components['schemas']['Manifest']
type Sample = components['schemas']['Sample']
type PublicationDelivery = components['schemas']['PubState']['delivery']
const firstFrame = '2026-11-16T08:15:00+08:00'
const lastFrame = '2026-11-16T08:30:00+08:00'
const fixture = (file: string) => readFileSync(new URL(`../../../samples/${file}`, import.meta.url))
const json = <T>(file: string): T => JSON.parse(fixture(file).toString())
const scene = json('requests/saveScene.json')
const waterGrid = [readAsciiGrid(fixture('files/depth-0815.asc').toString()), readAsciiGrid(fixture('files/depth-0830.asc').toString())]
const manifests: Record<string, Manifest> = Object.fromEntries(['example-manifest', 'manifest-bridge', 'manifest-energy',
  'manifest-crack', 'manifest-interior'].map(file => json<Manifest>(file + '.json')).map(manifest => [manifest.resultId, manifest]))
const fileNames = new Map(json<{ assetId:string; version:string; file:string }[]>('assets.json')
  .map(asset => [asset.assetId + '@' + asset.version, asset.file.split('/').at(-1)]))
for (const result of Object.values(manifests)) {
  for (const frame of result.files) frame.fileName = fileNames.get(frame.file.assetId + '@' + frame.file.version)
}
manifests['RES-W02'] = { ...manifests['RES-W01'], resultId: 'RES-W02' }
const assets: Record<string, [string, string]> = {
  W15: ['depth-0815.asc', 'text/plain'], W30: ['depth-0830.asc', 'text/plain'],
  TERRAIN: ['terrain.json', 'application/json'], DISPLAY: ['display.gltf', 'model/gltf+json'],
  'GIS-GLOBE': ['case-spatial/shatin/globe.json', 'application/json'],
  'GIS-AERIAL': ['case-spatial/shatin/aerial-wgs84.webp', 'image/webp'],
  'GIS-WHITE': ['case-spatial/shatin/reference-buildings.glb', 'model/gltf-binary'],
  'DUTY-MAP': ['case-spatial/shatin/duty-map.json', 'application/json'],
  'SHATIN-NS23-REPLAY': ['case-spatial/shatin/ns23/replay.json', 'application/json'],
  'SHATIN-NS23-GLB': ['case-spatial/shatin/ns23/ns23.glb', 'model/gltf-binary'],
  PLAN: ['plan.json', 'application/json'],
}
const waterGeography = (fixtureSetup(projectIds.water) as ProjectSetup).geography!
const waterRegion = waterGeography.region!
const waterRegionalPaths = new Set(waterRegion.imagery.map(({ asset }) =>
  '/poc/v1/assets/' + asset.assetId + '/versions/' + asset.version + '/content'))
const geographicRefs = [waterGeography.scene, waterGeography.image, ...waterRegion.imagery.map(layer => layer.asset), waterRegion.terrain!.asset]
const scopedAssets = json<Record<string, { scopedAssets: {
  assetId: string; version: string; file: string; mediaType: string
}[] }>>('project-assets.json')[projectIds.water].scopedAssets
const geographicFiles = new Map(geographicRefs.map(ref => {
  const entry = scopedAssets.find(item => item.assetId === ref.assetId && item.version === ref.version)!
  return ['/assets/' + ref.assetId + '/versions/' + ref.version + '/content', entry] as const
}))
const officialModels: Record<string, string> = {
  'BUILDINGS-FBX': '02_建筑能耗官方案例/四平路建筑.FBX',
  'BRIDGE-FBX': '01_桥梁监测官方案例/桥梁.fbx',
  'BRIDGE-CRACK-FBX': '01_桥梁监测官方案例/裂缝监测点.FBX',
}
const metricValues: Record<string, Record<string, number>> = {
  'RES-ENERGY-01': Object.fromEntries(json<{ items: { objectId: string; value: number }[] }>('files/building-energy-metrics.json').items
    .map(item => [item.objectId, item.value])),
  'RES-CRACK-01': Object.fromEntries(json<{ items: { objectId: string; crackWidth: number }[] }>('files/bridge-crack-metrics.json').items
    .map(item => [item.objectId, item.crackWidth])),
}
const waterRun = json<Run>('requests/createRun.json')
const bridgeFrames = json<{ frames: [string, number][] }>('files/bridge-values.json').frames
const indoorFrames = json<{ frames: [string, number][] }>('files/inside-curve.json').frames
const plan = json<{ validUntil: string; text: string }>('files/plan.json')

async function routeStory(context: BrowserContext, options: {
  collected?: boolean; sceneState?: 'draft' | 'published'; readOnly?: boolean; officialModels?: boolean; publicationDelivery?: () => PublicationDelivery | null;
  roles?: string[]
} = {}) {
  const session = await fixtureSession(context, options.roles ?? (options.readOnly ? ['viewer'] : ['operator', 'project_admin', 'viewer']))
  const objects = {
    [projectIds.water]: [{ objectId: 'ENT-01', parentId: 'FAC-001', kind: 'entrance', name: '北入口-01' }],
    [projectIds.bridge]: [{ objectId: 'BRG-01', parentId: 'AREA-BRIDGE', kind: 'facility', name: '监测桥梁' }],
    [projectIds.energy]: [{ objectId: 'SPL_088', parentId: 'CAMPUS-SIPING', kind: 'building', name: '衷和楼' }],
  }
  const calls: { path: string; method: string; query: URLSearchParams; clock?: string; key?: string; body?: object }[] = []
  const runs = new Map<string, { request: Run; state: RunState }>()
  const checkCommands = new Map<string, object>()
  let latestCheckPassed = false
  let sceneState = options.sceneState ?? 'published'
  function record(request: Run, result?: string) {
    const missing = request.runId === 'R-S01' ? ['BOUND', 'ROOM'] : []
    const state: RunState = {
      runId: request.runId, taskId: null, compute: missing.length ? 'needsInput' : 'succeeded', ingest: result ? 'ready' : 'pending',
      display: 'unmapped', missing, resultIds: result ? [result] : [],
    }
    runs.set(request.runId, { request, state })
    return state
  }
  if (options.collected) record(waterRun, 'RES-W01')
  const catalog = [
    ['A04-M-01', 'demo.1'], ['A04-S-01', 'demo.1'], ['STRUCT-DEMO', 'demo.1'],
    ['ALGO-BRIDGE-CRACK', 'mock.1'], ['ALGO-BLDG-ENERGY', 'mock.1'],
  ].map(([serviceId, serviceVersion]) => ({ serviceId, serviceVersion, mode: 'fixture', requiredInputs: [] }))
  function answer(route: Route, data: unknown, status = 200) { return route.fulfill({ status, json: data }) }
  async function routePlatform(route: Route) {
    const req = route.request()
    const { pathname, searchParams: query } = new URL(req.url())
    if (isAccountRoute(pathname)) return route.fallback()
    const path = pathname.slice('/poc/v1'.length)
    const method = req.method()
    const { 'x-demo-clock': clock, 'idempotency-key': key } = req.headers()
    const body = req.postData() ? req.postDataJSON() : undefined
    calls.push({ path, method, query, clock, key, body })
    if (options.readOnly && method === 'POST' && path !== '/plans/search') {
      return answer(route, { code: 'FORBIDDEN_SCOPE', message: 'Read-only fixtures cannot submit writes' }, 403)
    }
    if (path === '/objects') return answer(route, objects[session.projectId as keyof typeof objects] ?? [])
    if (path === '/measurement-points') return answer(route, pointPageFixture(objects[session.projectId as keyof typeof objects] ?? []))
    if (path === '/services') return answer(route, catalog)
    if (path === '/scenes' && method === 'GET') {
      const id = query.get('sceneId')
      return answer(route, session.projectId === projectIds.water && (!id || id === 'SC-W')
        ? [{ sceneId: 'SC-W', version: '1', state: sceneState }] : [])
    }
    if (path === '/results' && method === 'GET') {
      const visible = session.projectId === projectIds.water ? ['RES-W01','RES-S02']
        : session.projectId === projectIds.bridge ? ['RES-B01','RES-CRACK-01'] : ['RES-ENERGY-01']
      const id = query.get('resultId')
      return answer(route, visible.filter(key => manifests[key] && (!id || id === key)).map(key => ({
        resultId: key, runId: 'R-' + manifests[key].taskId, gridVersion: manifests[key].gridVersion, unit: manifests[key].unit,
      })))
    }
    if (path === '/runs' && method === 'GET') {
      const id = query.get('runId')
      const event = json<components['schemas']['Event']>('requests/createEvent.json')
      const term = (query.get('search') ?? '').toLowerCase()
      return answer(route, { items: [...runs.values()].filter(row => (!id || id === row.request.runId)
        && [row.request.runId, event.summary].some(value => value.toLowerCase().includes(term))).map(row => ({
        ...row, event: { ...event, eventId: row.request.eventId }, inputFiles: [], offeredResultIds: row.state.resultIds,
      })), nextCursor: null })
    }
    if (path === '/events') return answer(route, body, 201)
    if (path === '/runs' && method === 'POST') return answer(route, record(body), 202)
    const run = path.match(/^\/runs\/([^/]+)(?:\/(collect|replay|display-checks))?$/)
    if (run) {
      const saved = runs.get(run[1])
      if (!saved) return answer(route, { code: 'NOT_FOUND' }, 404)
      if (run[2] === 'collect') {
        saved.state = { ...saved.state, ingest: 'ready', resultIds: [body.resultId] }
        return answer(route, saved.state)
      }
      if (run[2] === 'replay') return answer(route, {
        run: saved.request, state: saved.state,
        timeline: [
          { at: '2026-11-16T08:00:00+08:00', action: 'analysis.submitting' },
          { at: '2026-11-16T08:00:02+08:00', action: 'analysis.succeeded' },
        ],
      })
      if (run[2] === 'display-checks') {
        const previous = key && checkCommands.get(key)
        if (previous) return answer(route, previous)
        const valid = body.samples.length === 2 && body.samples.every((value: { displayValue: number }, index: number) =>
          Math.abs(value.displayValue - [0.14, 0.31][index]) <= 0.005)
        saved.state = { ...saved.state, display: valid ? 'ready' : 'unmapped' }
        const result = { outcome: valid ? 'verified' : 'mismatch', runState: saved.state }
        if (key) checkCommands.set(key, result)
        latestCheckPassed = valid
        return answer(route, result)
      }
      return answer(route, saved.state)
    }
    const result = path.match(/^\/results\/([^/]+)\/(manifest|values)$/)
    if (result && manifests[result[1]]) {
      const manifest = manifests[result[1]]
      if (result[2] === 'manifest') return answer(route, manifest)
      const objectId = query.get('objectId')!
      const time = query.get('simulationTime')!
      const index = Date.parse(time) === Date.parse(firstFrame) ? 0 : 1
      const row = Number(query.get('row')), col = Number(query.get('col'))
      const grid = waterGrid[index]
      const raw = grid.values[(row - 1) * grid.columns + col - 1]
      const sourceValue = manifest.indexKind === 'raster' ? raw === grid.noData ? null : raw
        : manifest.indexKind === 'node' ? bridgeFrames[index][1]
          : manifest.indexKind === 'curve' ? indoorFrames[index][1] : metricValues[manifest.resultId]?.[objectId] ?? null
      const sample: Sample = {
        resultId: manifest.resultId, objectId, simulationTime: time, gridVersion: manifest.gridVersion, quantity: manifest.quantity,
        sourceValue, displayValue: sourceValue !== null && manifest.indexKind === 'node' ? sourceValue * 1000 : sourceValue,
        sourceUnit: manifest.unit, displayUnit: manifest.indexKind === 'node' ? 'mm' : manifest.unit,
        quality: sourceValue === null ? 'noData' : 'valid', indexLabel: `${row},${col}`,
      }
      return answer(route, sample)
    }
    if (path === '/plans/search') return answer(route, clock && Date.parse(clock) >= Date.parse(plan.validUntil)
      ? { status: 'expired', items: [] }
      : { status: 'matched', items: [{ planId: 'PLAN-TRAIN-01', version: '1', clause: '北入口越槛达到 0.100 m 时复核入口通行',
        source: 'plan.json', condition: '0.100 m', validUntil: plan.validUntil }] })
    if (path === '/plans' && method === 'GET') return answer(route, session.projectId === projectIds.water
      ? fixtureSetup(projectIds.water)?.workflows?.duty?.referencePlans ?? []
      : [])
    if (path === '/observations') return answer(route, [
      { pointId: 'PT-01', deviceId: 'DEV-02', channel: 'h', sequence: 1, sampledAt: firstFrame, value: 0.45, unit: 'm', quality: 'good' },
      { pointId: 'PT-01', deviceId: 'DEV-01', channel: 'h', sequence: 2, sampledAt: lastFrame, value: null, unit: 'm', quality: 'missing' },
      { pointId: 'PT-01', deviceId: 'DEV-01', channel: 'h', sequence: 1, sampledAt: firstFrame, value: 0.12, unit: 'm', quality: 'good' }])
    if (path === '/iot/twin-bindings') return answer(route, { bindings: [], products: [] })
    if (path === '/twins/groups/TWIN-ENT-GROUP/instances') return answer(route, { instances: [{ objectId: 'ENT-01', label: '北入口' }] })
    if (path === '/scenes/SC-W/versions') return answer(route, scene, 201)
    if (path === '/scenes/SC-W/versions/1') return answer(route, scene)
    if (path === '/scenes/SC-W/versions/1/publish') {
      if (!latestCheckPassed) return answer(route, { code: 'DISPLAY_NOT_VERIFIED' }, 409)
      sceneState = 'published'
      return answer(route, { state: sceneState })
    }
    if (path === '/publications/PUB-01') {
      const delivery = options.publicationDelivery ? options.publicationDelivery() : 'evidenced'
      if (delivery === null) return answer(route, { code: 'NOT_FOUND', message: 'Publication not found' }, 404)
      return answer(route, { publicationId: 'PUB-01', version: '1', approval: 'approved', delivery, mode: 'sandbox' })
    }
    const regional = geographicFiles.get(path)
    if (regional && session.projectId === projectIds.water) {
      return route.fulfill({ contentType: regional.mediaType, body: fixture('files/' + regional.file) })
    }
    const asset = path.match(/^\/assets\/([^/]+)\/versions\/1\/content$/)
    if (asset && assets[asset[1]]) {
      const [name, contentType] = assets[asset[1]]
      return route.fulfill({ contentType, body: fixture(`files/${name}`) })
    }
    if (asset && options.officialModels && officialModels[asset[1]]) {
      const model = join(requiredEnv('IS3_E2E_OFFICIAL_CASE_ROOT'), officialModels[asset[1]])
      return route.fulfill({ contentType: 'application/octet-stream', body: readFileSync(model) })
    }
    return answer(route, { code: 'NOT_FOUND' }, 404)
  }
  await context.route('**/{api,poc}/v1/**', routePlatform)
  return calls
}

test('P11 uses platform commands and samples every energy object', async ({ page, context }) => {
  const calls = await routeStory(context)
  const professionalCalls: string[] = []
  page.on('request', request => { if (/\/(mock|internal|pro)\//.test(new URL(request.url()).pathname)) professionalCalls.push(request.url()) })
  await page.goto('/tasks/algorithms')
  await switchBrowserProject(page, 'energy')
  await page.getByTestId('algorithm-ALGO-BLDG-ENERGY').click()
  await page.getByTestId('algorithm-run').click()
  await expect(page.getByTestId('algorithm-state')).toContainText('succeeded / ready')
  await expect(page.getByTestId('algorithm-manifest')).toContainText('RES-ENERGY-01')
  const fileSearch = page.getByTestId('manifest-file-search')
  await fileSearch.fill('building-energy-metrics.json')
  await expect(page.getByTestId('algorithm-manifest')).toContainText('ENERGY-OUT')
  await fileSearch.fill('no-matching-file')
  await expect(page.getByText('没有匹配的成果文件。', { exact: true })).toBeVisible()
  await expect(page.getByTestId('algorithm-ALGO-BLDG-ENERGY')).toBeVisible()
  expect(calls.find(call => call.path === '/runs' && call.method === 'POST')).toMatchObject({ key: 'ENERGY-01-v1',
    body: { serviceId: 'ALGO-BLDG-ENERGY', objectId: 'AREA-SPL' } })
  await expect.poll(() => calls.filter(call => call.path === '/results/RES-ENERGY-01/values').length).toBe(4)
  expect(professionalCalls).toEqual([])
})

test('P11 按完整结果排序，分页后搜索会返回第一页', async ({ page, context }) => {
  await routeStory(context)
  await page.route('**/{api,poc}/v1/services', route => route.fulfill({
    json: Array.from({ length: 12 }, (_, index) => ({
      serviceId: `CAT-${String(12 - index).padStart(2, '0')}`,
      serviceVersion: 'demo.1', mode: 'fixture', requiredInputs: [],
    })),
  }))
  await page.goto('/tasks/algorithms')
  const entries = page.getByTestId(/^algorithm-CAT-/)
  const next = page.getByTestId('algorithm-pagination').locator('.btn-next')
  await expect(entries).toHaveCount(10)
  await expect(entries.first()).toHaveText('CAT-12')
  await page.getByRole('columnheader', { name: '算子编号' }).click()
  await expect(entries.first()).toHaveText('CAT-01')
  await next.click()
  await expect(entries).toHaveCount(2)
  await expect(entries.first()).toHaveText('CAT-11')
  await page.getByTestId('algorithm-search').fill('cat-03 demo.1')
  await expect(entries).toHaveCount(1)
  await expect(entries.first()).toHaveText('CAT-03')
  await expect(next).toBeDisabled()
  await page.getByTestId('algorithm-search').fill('no-matching-service')
  await expect(page.getByText('没有匹配的算子。')).toBeVisible()
})

test('P11 reflects a forbidden write for a read-only session', async ({ page, context }) => {
  const calls = await routeStory(context, { readOnly: true })
  await page.goto('/tasks/algorithms')
  await switchBrowserProject(page, 'energy')
  await page.getByTestId('algorithm-ALGO-BLDG-ENERGY').click()
  await page.getByTestId('algorithm-run').click()
  await expect(page.getByText('当前岗位或项目范围不允许该操作。', { exact: true })).toBeVisible()
  expect(calls.some(call => call.path === '/runs' && call.method === 'POST')).toBe(false)
})

async function downloadedBytes(download: Download, destination: string) {
  await download.saveAs(destination)
  return readFileSync(destination)
}

test('P12 collects the main run and requires BOUND and ROOM for its child', async ({ page, context }, info) => {
  const calls = await routeStory(context)
  await page.goto('/tasks/runs')
  const tree = page.getByTestId('runs-tree')
  const parent = tree.getByRole('treeitem', { name: /R-W01/ })
  const child = tree.getByRole('button', { name: 'R-S02', exact: true })
  await expect(parent).toHaveAttribute('aria-expanded', 'true')
  await expect(parent).toContainText('R-S01')
  await expect(parent).toContainText('R-S02')
  const expand = parent.locator('.el-tree-node__expand-icon').first()
  await expand.click()
  await expect(child).not.toBeVisible()
  await expand.click()
  await child.press('Enter')
  await expect(page.getByRole('heading', { name: /运行进度.*R-S02/ })).toBeVisible()
  await tree.getByRole('button', { name: 'R-W01', exact: true }).click()
  await page.getByTestId('runs-start-water').click()
  await expect(page.getByTestId('runs-compute-state')).toHaveAttribute('data-state', 'succeeded')
  await expect(page.getByTestId('runs-compute-state')).toHaveText('计算完成')
  await page.route('**/{api,poc}/v1/runs/R-W01/collect', route => route.fulfill({ json: {
    runId: 'R-W01', taskId: null, compute: 'succeeded', ingest: 'failed', display: 'unmapped', missing: [], resultIds: [],
  } }), { times: 1 })
  await page.getByTestId('runs-collect').click()
  await expect(page.getByTestId('runs-collect')).toHaveText('重新接收成果')
  await expect(page.getByTestId('runs-manifest')).toHaveCount(0)
  await page.getByTestId('runs-collect').click()
  await expect(page.getByTestId('runs-manifest')).toContainText('depth-0815.asc')
  await expect(page.getByTestId('runs-display-state')).toHaveAttribute('data-state', 'unmapped')
  await expect(page.getByTestId('runs-display-state')).toHaveText('未核对')
  await page.getByTestId('runs-start-missing').click()
  await expect(page.getByTestId('runs-missing')).toContainText('BOUND / ROOM')
  await expect(page.getByTestId('runs-collect')).toBeDisabled()
  await page.getByTestId('runs-start-interior').click()
  await expect(page.getByTestId('runs-collect')).toBeEnabled()
  await page.getByTestId('runs-collect').click()
  await expect(page.getByTestId('runs-manifest')).toContainText('inside-curve.json')
  const source = fixture('files/inside-curve.json')
  const changed = Buffer.from(source)
  changed[changed.length - 1] ^= 1
  let attempts = 0
  const saved: string[] = []
  page.on('download', file => saved.push(file.suggestedFilename()))
  await page.route('**/{api,poc}/v1/assets/INSIDE/versions/1/content', route => {
    const body = [source.subarray(0, -1), changed, source][attempts++]
    return route.fulfill({ contentType: 'application/octet-stream', body, headers: { 'Content-Length': String(body.length) } })
  })
  const download = page.getByTestId('runs-download-INSIDE')
  for (let rejected = 0; rejected < 2; rejected++) {
    await download.click()
    await expect(page.getByTestId('runs-download-error')).toContainText('字节数或 SHA-256 与清单不一致')
    await expect(download).toHaveText('重新下载')
    expect(saved).toHaveLength(0)
  }
  const ready = page.waitForEvent('download')
  await download.click()
  const file = await ready
  expect(file.suggestedFilename()).toBe('inside-curve.json')
  expect(await downloadedBytes(file, info.outputPath('inside-curve.json'))).toEqual(source)
  await expect(page.getByTestId('runs-download-error')).toHaveCount(0)
  const manifestReady = page.waitForEvent('download')
  await page.getByTestId('runs-export').click()
  const exported = await manifestReady
  expect(exported.suggestedFilename()).toBe('RES-S02-manifest.json')
  const exportedManifest = await downloadedBytes(exported, info.outputPath('RES-S02-manifest.json'))
  expect(JSON.parse(exportedManifest.toString('utf8'))).toEqual(manifests['RES-S02'])
  await expect(page.getByTestId('runs-empty')).toHaveCount(0)
  const search = page.getByRole('searchbox', { name: '查找运行' })
  await search.fill('NO-SUCH-RUN')
  await expect(page.getByTestId('runs-empty')).toHaveText('没有匹配的运行。')
  await expect(tree).toHaveCount(0)
  await expect(page.getByTestId('runs-manifest')).toHaveCount(0)
  await expect(page.getByRole('heading', { name: '运行进度 · —' })).toBeVisible()
  await search.fill('R-W01')
  await expect(tree.getByRole('button', { name: 'R-W01', exact: true })).toBeVisible()
  await expect(page.getByTestId('runs-empty')).toHaveCount(0)
  expect(calls.map(call => call.body)).toContainEqual(expect.objectContaining({
    runId: 'R-S02', parentRunId: 'R-W01', inputs: [{ assetId: 'BOUND', version: '1' }, { assetId: 'ROOM', version: '1' }],
  }))
})

test('P12 成果文件跨页排序、检索和下载时保留原始摘要', async ({ page, context }, info) => {
  await routeStory(context)
  const reference = manifests['RES-W01']
  const supplemental = Array.from({ length: 10 }, (_, index) => ({
    ...reference.files[0],
    file: { ...reference.files[0].file, assetId: `PART-${String(10 - index).padStart(2, '0')}` },
  }))
  const fullManifest = { ...reference, files: [...reference.files, ...supplemental] }
  await page.route('**/{api,poc}/v1/results/RES-W01/manifest', route => route.fulfill({ json: fullManifest }))
  await page.goto('/tasks/runs')
  await page.getByTestId('runs-start-water').click()
  await expect(page.getByTestId('runs-compute-state')).toHaveAttribute('data-state', 'succeeded')
  await page.getByTestId('runs-collect').click()

  const section = page.getByTestId('runs-manifest')
  const assetCells = section.locator('tbody tr td:first-child')
  const pagination = section.getByTestId('manifest-file-pagination')
  await expect(assetCells).toHaveCount(10)
  await expect(assetCells.first()).toHaveText('W15')
  await section.getByRole('button', { name: '按 资产 排序', exact: true }).press('Enter')
  await expect(assetCells.first()).toHaveText('PART-01')
  await pagination.locator('.btn-next').click()
  await expect(assetCells).toHaveText(['W15', 'W30'])
  await section.getByTestId('manifest-file-search').fill('depth-0830.asc')
  await expect(assetCells).toHaveText(['W30'])
  await expect(pagination.locator('.btn-next')).toBeDisabled()
  const download = page.waitForEvent('download')
  await section.getByTestId('runs-download-W30').click()
  expect(await downloadedBytes(await download, info.outputPath('depth-0830.asc'))).toEqual(fixture('files/depth-0830.asc'))
  const exportDownload = page.waitForEvent('download')
  await section.getByTestId('runs-export').click()
  const exportedManifest = await downloadedBytes(await exportDownload, info.outputPath('RES-W01-manifest.json'))
  expect(JSON.parse(exportedManifest.toString('utf8'))).toEqual(fullManifest)
})

test('raster markers use the active grid bounds and omit out-of-coverage coordinates', () => {
  const grid = { xul: 410, yul: 820, rows: 10, columns: 20, cellSize: 5, noData: -9999, values: new Float64Array(200) }
  expect(rasterPosition(grid, [425, 812.5])).toEqual({ left: 15, top: 15 })
  expect(rasterPosition(grid, [495, 777.5])).toEqual({ left: 85, top: 85 })
  expect(rasterPosition({ ...grid, xul: 480, yul: 785 }, [495, 777.5])).toEqual({ left: 15, top: 15 })
  expect(rasterPosition(grid, [510, 810])).toBeUndefined()
  expect(rasterPosition(grid, [420, Number.NaN])).toBeUndefined()
})

test('P14 selects the configured result even when received second and reports a missing result', async ({ page, context }) => {
  await routeStory(context, { collected: true })
  let ids = ['RES-AUX', 'RES-W01']
  const requested: string[] = []
  await page.route('**/{api,poc}/v1/runs/R-W01', route => route.fulfill({ json: {
    runId: 'R-W01', taskId: null, compute: 'succeeded', ingest: 'ready',
    display: 'unmapped', missing: [], resultIds: ids,
  } }))
  page.on('request', req => {
    const name = /results\/([^/]+)\/manifest$/.exec(new URL(req.url()).pathname)
    if (name) requested.push(name[1])
  })
  await page.goto('/tasks/edge-monitor')
  await page.getByTestId('edge-load').click()
  await expect(page.getByTestId('edge-result')).toContainText('RES-W01')
  await expect(page.getByTestId('edge-indicators')).toContainText('0.310 m')
  expect(requested).toContain('RES-W01')
  expect(requested).not.toContain('RES-AUX')
  ids = ['RES-AUX']
  await page.getByTestId('edge-load').click()
  await expect(page.getByRole('status').filter({ hasText: '缺少 RES-W01' })).toBeVisible()
  await expect(page.getByTestId('edge-readings')).toHaveCount(0)
  expect(requested).not.toContain('RES-AUX')
})

test('P13 uses the manifest direction, frame count and project reporting precision', async ({ page, context }) => {
  await routeStory(context, { collected: true })
  const setup = structuredClone(fixtureSetup(projectIds.bridge))
  setup.comparison = { ...setup.comparison, decimals: 5, sourceDecimals: 8 }
  const source = structuredClone(manifests['RES-B01'])
  source.index.positive = 'up'
  source.files.push({ ...source.files[1], simulationTime: '2028-08-01T04:22:00Z' })
  await page.route(setupPath, route => route.fulfill({ json: setup }))
  await page.route('**/{api,poc}/v1/results/RES-B01/manifest', route => route.fulfill({ json: source }))
  await page.route('**/{api,poc}/v1/results/RES-B01/values?**', route => {
    const query = new URL(route.request().url()).searchParams
    return route.fulfill({ json: { resultId: source.resultId, objectId: source.objectId,
      simulationTime: query.get('simulationTime'), quantity: source.quantity, gridVersion: source.gridVersion,
      sourceValue: 0.00123457, displayValue: 1.23457, sourceUnit: 'm', displayUnit: 'mm', quality: 'valid', indexLabel: '7' } })
  })
  await page.goto('/tasks/fem-compare')
  await switchBrowserProject(page, 'bridge')
  await page.getByTestId('fem-sample').click()
  await expect(page.getByText('竖直向上为正', { exact: true })).toBeVisible()
  await expect(page.getByText('3 帧', { exact: true })).toBeVisible()
  const values = page.getByTestId('fem-displacement')
  await expect(values.locator('figure')).toHaveCount(3)
  await expect(values).toContainText('0.00123457 m')
  await expect(values).toContainText('1.23457 mm')
  await expect(page.getByTestId('fem-snapshot')).toContainText('1.23457 mm')
  delete source.index.positive
  await page.getByTestId('fem-sample').click()
  await expect(page.getByText('竖直向上为正', { exact: true })).toHaveCount(0)
  await expect(page.getByText('竖直向下为正', { exact: true })).toHaveCount(0)
})

test('P13 preserves the source metres and original snapshot after a derived run', async ({ page, context }) => {
  const calls = await routeStory(context, { collected: true })
  await page.goto('/tasks/fem-compare')
  await switchBrowserProject(page, 'bridge')
  await page.getByTestId('fem-sample').click()
  const result = page.getByTestId('fem-displacement')
  await expect(result).toContainText('2.00 mm')
  await expect(result).toContainText('0.0020 m')
  await expect(result).toContainText('3.20 mm')
  await switchBrowserProject(page, 'water')
  let finishReplay!: () => void
  const releaseReplay = new Promise<void>(resolve => { finishReplay = resolve })
  await page.route('**/{api,poc}/v1/runs/R-W02/replay', async route => {
    await releaseReplay
    await route.fallback()
  })
  const replayRequest = page.waitForRequest(url => new URL(url.url()).pathname === '/api/v1/runs/R-W02/replay')
  try {
    await page.getByTestId('fem-recompute').click()
    await replayRequest
    await expect(page.getByTestId('fem-recompute')).toBeDisabled()
    await page.getByTestId('fem-replay').click()
    await expect(page.getByTestId('fem-current-replay')).toContainText('R-W01')
  } finally {
    finishReplay()
  }
  await expect(page.getByTestId('fem-snapshot')).toContainText(waterRun.snapshotId)
  await expect(page.getByTestId('fem-snapshot')).toContainText('0.310 m')
  await expect(page.getByTestId('fem-derived')).toContainText('R-W02 ← R-W01 · SNAP-W2')
  await expect(page.getByTestId('fem-current-replay')).toContainText('R-W01')
  await page.getByTestId('fem-replay-derived').click()
  await expect(page.getByTestId('fem-current-replay')).toContainText('R-W02')
  await expect(page.getByTestId('fem-snapshot')).toContainText(waterRun.snapshotId)
  expect(calls.filter(call => call.path === '/results/RES-B01/values').map(call => call.query.get('node'))).toEqual(['128', '128'])
})

test('P14 reads platform timings and transfers both references to triage', async ({ page, context }) => {
  await routeStory(context, { collected: true })
  const directCalls: string[] = []
  page.on('request', request => { if (/\/(mock|internal|pro)\//.test(new URL(request.url()).pathname)) directCalls.push(request.url()) })
  await page.goto('/tasks/edge-monitor')
  await page.getByTestId('edge-load').click()
  const indicators = page.getByTestId('edge-indicators')
  await expect(indicators).toContainText('succeeded / ready')
  await expect(indicators).toContainText('2.00 s')
  await expect(indicators).toContainText('0.310 m')
  await expect(page.getByTestId('edge-hardware-boundary')).toContainText('待机房实联验收')
  await page.getByTestId('edge-handoff').click()
  await expect(page).toHaveURL(/\/duty\/triage\?runId=R-W01&eventId=E-W01$/)
  expect(directCalls).toEqual([])
})

test('P15 highlights a matching plan and displays server-side expiration', async ({ page, context }) => {
  const calls = await routeStory(context)
  await page.goto('/knowledge/graph')
  await switchBrowserRole(page, 'operator')
  await page.getByTestId('graph-search').click()
  await expect(page.getByTestId('graph-match')).toContainText('PLAN-TRAIN-01')
  const record = fixtureSetup(projectIds.water).workflows.duty.referencePlans[0]
  await expect(page.getByTestId('graph-match')).toContainText(record.bodyText)
  await page.getByTestId('graph-clock').fill('10:01')
  await expect(page.getByTestId('graph-match')).toHaveCount(0)
  await page.getByTestId('graph-search').click()
  await expect(page.getByTestId('graph-expired')).toContainText('预案超期')
  expect(calls.filter(call => call.path === '/plans/search').map(call => call.clock))
    .toEqual(['2026-11-16T08:35:00+08:00', '2026-11-16T10:01:00+08:00'])
  expect(calls.find(call => call.path === '/plans/search')?.body).toMatchObject({ resultId: 'RES-W01' })
})

test('P15 uses the active project plan query, preserves its date and offset, and respects read-only roles', async ({ page, context }) => {
  const session = await fixtureSession(context, ['operator', 'viewer'], 'fixed', 'bridge', null)
  const original = setupStateFixture(projectIds.water).dutyWorkflow
  const asOf = '2028-03-10T23:52:00+05:30'
  const query = { objectId: 'SUM-17', hazard: 'sump-level', asOf, eventId: 'PUMP-E17', resultId: 'PUMP-R17' }
  const record = {
    planId: 'PUMP-17', version: '4', objectId: 'SUM-17', hazard: 'sump-level', clause: 'Verify sump',
    condition: 'Level > 0.90 m', source: 'Response procedure', bodyText: 'Verify gauge and drainage pump.',
    validFrom: asOf, validUntil: '2028-03-11T00:30:00+05:30',
  }
  await context.route('**/{api,poc}/v1/project-setup', route => route.fulfill({ json: session.projectId === projectIds.bridge
    ? { ...setupStateFixture(projectIds.bridge), dutyWorkflow: { ...original, query, referencePlans: [record],
      hazards: [{ code: query.hazard, labelZh: '自定义泵站灾种', labelEn: 'Pump hazard', aliases: ['pump failure'] }] } }
    : { generation: 0, currentVersion: null, canReadDocument: false, capabilities: [], history: [] } }))
  await context.route('**/{api,poc}/v1/objects', route => route.fulfill({ json: session.projectId === projectIds.bridge
    ? [{ objectId: 'SUM-17', kind: 'facility', name: 'Sump at pump 17' }] : [] }))
  await context.route('**/{api,poc}/v1/plans', route => route.fulfill({ json: session.projectId === projectIds.bridge ? [record] : [] }))
  const searches: typeof query[] = []
  await context.route('**/{api,poc}/v1/plans/search', async route => {
    const body = route.request().postDataJSON() as typeof query
    searches.push(body)
    await route.fulfill({ json: Date.parse(body.asOf) < Date.parse(record.validUntil)
      ? { status: 'matched', items: [record] } : { status: 'expired', items: [] } })
  })
  await page.goto('/knowledge/graph')
  await expect(page.getByTestId('p15-hazard')).toContainText('自定义泵站灾种')
  await expect(page.getByTestId('p15-object')).toContainText('SUM-17 · Sump at pump 17')
  await expect(page.getByTestId('graph-date')).toHaveValue('2028-03-10')
  await expect(page.getByTestId('graph-clock')).toHaveValue('23:52')
  await page.getByTestId('graph-search').click()
  await expect(page.getByTestId('graph-match')).toContainText(record.bodyText)
  await expect(page.getByTestId('graph-match')).toContainText('UTC+05:30')
  await page.getByTestId('graph-date').fill('2028-03-11')
  await page.getByTestId('graph-clock').fill('00:44')
  await page.getByTestId('graph-search').click()
  await expect(page.getByTestId('graph-expired')).toBeVisible()
  expect(searches).toEqual([
    { ...query, asOf: '2028-03-10T23:52:00+05:30' },
    { ...query, asOf: '2028-03-11T00:44:00+05:30' },
  ])
  await switchBrowserRole(page, 'viewer')
  await expect(page.getByTestId('p15-search-restricted')).toBeVisible()
  await expect(page.getByTestId('graph-search')).toBeDisabled()
  await expect(page.getByTestId('graph-expired')).toHaveCount(0)
  await switchBrowserProject(page, 'energy')
  await expect(page.getByTestId('p15-plan-table')).toContainText('当前项目尚无预案条款。')
  await expect(page.getByTestId('p15-object')).not.toContainText('SUM-17')
  expect(searches).toHaveLength(2)
})

async function verifyCesiumMouseControls(page: Page, canvas: Locator) {
  await expect(canvas).toHaveAttribute('data-camera', /,/)
  const box = (await canvas.boundingBox())!
  const x = box.x + box.width * .48
  const y = box.y + box.height * .54
  const read = async () => (await canvas.getAttribute('data-camera'))!.split(',').map(Number)
  const readSettled = () => canvas.evaluate(element => new Promise<number[]>((resolve, reject) => {
    const deadline = performance.now() + 3000
    let value = element.getAttribute('data-camera')!
    let changedAt = performance.now()
    function sample(now: number) {
      const camera = element.getAttribute('data-camera')!
      if (camera !== value) {
        value = camera
        changedAt = now
      }
      if (now - changedAt >= 180) resolve(value.split(',').map(Number))
      else if (now > deadline) reject(new Error('Cesium 相机没有稳定'))
      else requestAnimationFrame(sample)
    }
    requestAnimationFrame(sample)
  }))
  const drag = async (button: 'left' | 'right') => {
    await page.mouse.move(x, y)
    await page.mouse.down({ button })
    await page.mouse.move(x + box.width * .07, y + box.height * .055, { steps: 7 })
    await page.mouse.up({ button })
  }

  const initial = await readSettled()
  await drag('left')
  await expect.poll(async () => (await read()).slice(3)).not.toEqual(initial.slice(3))
  const rotated = await readSettled()
  expect(rotated.slice(0, 3)).not.toEqual(initial.slice(0, 3))
  await drag('right')
  await expect.poll(async () => (await read()).slice(0, 3)).not.toEqual(rotated.slice(0, 3))
  const panned = await readSettled()
  expect(panned.slice(3)).toEqual(rotated.slice(3))
  const projectedMovement = (from: number[], to: number[]) =>
    to.slice(0, 3).reduce((sum, position, axis) => sum + (position - from[axis]) * from[axis + 3], 0)
  const distance = Math.hypot(...panned.slice(0, 3).map((position, axis) => position - rotated[axis]))
  expect(Math.abs(projectedMovement(rotated, panned)) / distance).toBeLessThan(.00001)
  await page.mouse.move(x, y)
  await page.mouse.wheel(0, -140)
  await expect.poll(async () => projectedMovement(panned, await read())).toBeGreaterThan(.1)
  const closer = await readSettled()
  await page.mouse.wheel(0, 140)
  await expect.poll(async () => projectedMovement(closer, await read())).toBeLessThan(-.1)
}

async function verifyShatinFlight(viewport: Locator, button: Locator, target: 'local' | 'earth') {
  const page = viewport.page()
  const canvas = viewport.locator('canvas')
  const radius = async () => Math.hypot(...(await canvas.getAttribute('data-camera'))!.split(',').slice(0, 3).map(Number))
  // 留出渲染线程接收暂停命令的时间。跳转发生在虚拟时钟中。
  await page.clock.pauseAt(await page.evaluate(() => Date.now() + 60_000))
  try {
    const start = await radius()
    await button.click()
    await expect(viewport).toHaveAttribute('data-flight', target)
    await page.clock.fastForward(16)
    await page.clock.fastForward(1200)
    await expect(viewport).toHaveAttribute('data-flight', target)
    const midpoint = await radius()
    expect(Math.abs(midpoint - start)).toBeGreaterThan(1000)
    await page.clock.fastForward(1300)
    await expect(viewport).not.toHaveAttribute('data-flight', target)
    const end = await radius()
    expect(Math.abs(end - midpoint)).toBeGreaterThan(1000)
    if (target === 'earth') expect(end).toBeGreaterThan(16_000_000)
    else expect(end).toBeLessThan(7_000_000)
  } finally {
    await page.clock.resume()
  }
}

async function verifyWaterDisplay(page: Page, outcome: 'verified' | 'mismatch') {
  const [response] = await Promise.all([
    page.waitForResponse(reply => /\/runs\/[^/]+\/display-checks$/.test(new URL(reply.url()).pathname)
      && reply.request().method() === 'POST', { timeout: 45_000 }),
    page.getByTestId('p16-verify').click(),
  ])
  expect(response.status()).toBe(200)
  expect(await response.json()).toMatchObject({ outcome })
}

test('P16 distinguishes six source grid samples and only publishes verified readings', async ({ page, context }, info) => {
  test.setTimeout(300_000)
  const calls = await routeStory(context, { collected: true, sceneState: 'draft' })
  const renderErrors: string[] = []
  page.on('pageerror', error => renderErrors.push(error.stack ?? error.message))
  page.on('console', message => {
    if (message.type() === 'error') renderErrors.push(message.text())
  })
  // 使用同覆盖范围的高对比色，避免区域影像与待测图层颜色相同。
  const tile = await page.evaluate(() => {
    const canvas = document.createElement('canvas')
    canvas.width = canvas.height = 32
    const painter = canvas.getContext('2d')!
    painter.fillStyle = '#f000d0'
    painter.fillRect(0, 0, canvas.width, canvas.height)
    return canvas.toDataURL('image/png').split(',')[1]
  })
  await page.route('**/assets/GIS-AERIAL/versions/1/content', route => route.fulfill({
    contentType: 'image/png', body: Buffer.from(tile, 'base64'),
  }))
  await page.goto('/scenes/studio')
  const viewport = page.getByTestId('p16-viewport')
  await expect(viewport).toHaveAttribute('data-buildings', '715', { timeout: 25_000 })
  await expect(viewport).toHaveAttribute('data-geography', 'ready')
  await expect(viewport.locator('.scene-credits')).toHaveAttribute('data-basemap', 'regional')
  const comparison = page.getByTestId('p16-comparison')
  await expect(comparison).toContainText('0.140 m', { timeout: 30_000 })
  await expect(comparison).toContainText('0.310 m')
  await expect(page.getByTestId('p16-layer-tree').getByText('航空影像', { exact: true })).toBeVisible()
  const canvas = viewport.locator('canvas')
  const bounds = (await canvas.boundingBox())!
  const main = (await page.getByRole('main').boundingBox())!
  expect(bounds.height / main.height).toBeGreaterThan(.8)
  // 只截取中部视口，排除左右操作翼板和图层控件本身。
  const view = () => page.screenshot({ clip: {
    x: bounds.x + bounds.width * 0.24, y: bounds.y + bounds.height * 0.18,
    width: bounds.width * 0.54, height: bounds.height * 0.64,
  } })
  const aerialVisible = async () => page.evaluate(async base64 => {
    const bytes = Uint8Array.from(atob(base64), byte => byte.charCodeAt(0))
    const image = await createImageBitmap(new Blob([bytes], { type: 'image/png' }))
    const capture = document.createElement('canvas')
    capture.width = image.width
    capture.height = image.height
    const painter = capture.getContext('2d')!
    painter.drawImage(image, 0, 0)
    image.close()
    const data = painter.getImageData(0, 0, capture.width, capture.height).data
    let pixels = 0
    for (let i = 0; i < data.length; i += 4) {
      if (data[i] > 140 && data[i + 1] < 65 && data[i + 2] > 120) pixels++
    }
    return pixels > 100
  }, (await view()).toString('base64'))
  const aerial = page.getByTestId('p16-layer-aerial')
  const aerialToggle = aerial.getByRole('checkbox')
  const rasterLayer = page.getByTestId('p16-layer-raster')
  const rasterToggle = rasterLayer.getByRole('checkbox')
  await rasterLayer.click()
  await expect(rasterToggle).not.toBeChecked()
  await expect(aerialToggle).toBeChecked()
  try {
    await expect.poll(aerialVisible, { message: '航空影像完成绘制', timeout: 20_000 }).toBe(true)
  } catch (error) {
    writeFileSync(info.outputPath('aerial-render-errors.log'), renderErrors.join('\n'))
    await page.screenshot({ path: info.outputPath('aerial-render.png') })
    throw error
  }
  await aerial.click()
  await expect(aerialToggle).not.toBeChecked()
  await expect.poll(aerialVisible, { message: '隐藏航空影像后像素消失', timeout: 20_000 }).toBe(false)
  await aerial.click()
  await expect(aerialToggle).toBeChecked()
  await expect.poll(aerialVisible, { message: '重新显示航空影像后像素恢复', timeout: 20_000 }).toBe(true)
  await rasterLayer.click()
  await expect(rasterToggle).toBeChecked()

  const originalCanvas = await canvas.elementHandle()
  for (const layer of ['surroundings', 'raster', 'gauge']) {
    const control = page.getByTestId(`p16-layer-${layer}`)
    const toggle = control.getByRole('checkbox')
    await expect(toggle).toBeChecked()
    const shown = await view()
    await control.click()
    await expect(toggle).not.toBeChecked()
    if (layer === 'raster') await expect(page.getByTestId('p16-verify')).toBeDisabled()
    const changed = (before: Buffer, message: string) =>
      expect.poll(async () => (await view()).equals(before), { message, timeout: 20_000 }).toBe(false)
    await changed(shown, `隐藏 ${layer} 后中央视口变化`)
    const hidden = await view()
    await control.click()
    await expect(toggle).toBeChecked()
    await changed(hidden, `显示 ${layer} 后中央视口变化`)
    expect(await originalCanvas?.evaluate(element => element.isConnected)).toBe(true)
  }
  await expect(viewport.getByText('左键旋转 · 右键平移 · 滚轮缩放', { exact: true })).toBeVisible()
  await verifyCesiumMouseControls(page, canvas)
  await viewport.getByRole('button', { name: '回到沙田', exact: true }).click()
  await page.getByTestId('p16-check-probes').click()
  const probes = page.locator('tr.p16-probe-value')
  await expect(probes).toHaveCount(6)
  for (const [index, [coordinate, cell, value]] of [
    ['267.6, -295', '284, 381', '0.310 m'], ['267.4, -295', '284, 380', '0.313 m'],
    ['270, -292.6', '284, 381', '0.310 m'], ['270, -292.4', '283, 381', '0.312 m'],
    ['-1630, 1120', '1, 1', 'NoData'], ['-1630, -295', '284, 1', '0.000 m'],
  ].entries()) {
    await expect(probes.nth(index)).toContainText(coordinate)
    await expect(probes.nth(index)).toContainText(cell)
    await expect(probes.nth(index)).toContainText(value)
  }
  await expect(probes.nth(0)).toContainText('42, 18')
  await switchBrowserRole(page, 'project_admin')
  const publish = page.getByTestId('p16-publish')
  await expect(publish).toBeDisabled()
  await verifyWaterDisplay(page, 'verified')
  await expect(publish).toBeEnabled({ timeout: 25_000 })
  await page.getByTestId('p16-override-depth').fill('0.500')
  await expect(publish).toBeDisabled()
  await verifyWaterDisplay(page, 'mismatch')
  await expect(page.getByTestId('p16-publish-state')).toContainText('无法发布', { timeout: 25_000 })
  await expect(publish).toBeDisabled()
  await page.getByTestId('p16-override-depth').clear()
  await verifyWaterDisplay(page, 'verified')
  await expect(publish).toBeEnabled({ timeout: 25_000 })
  await publish.click()
  await expect(page.getByTestId('p16-publish-state')).toHaveText('场景已发布', { timeout: 25_000 })
  expect(calls.filter(call => call.path === '/results/RES-W01/values')).toHaveLength(6)
  expect(calls.filter(call => call.path.endsWith('/display-checks')).map(call => call.body))
    .toEqual([0.31, 0.50, 0.31].map(displayValue => expect.objectContaining({ samples: [
      expect.objectContaining({ displayValue: 0.14, row: 284, col: 381 }),
      expect.objectContaining({ displayValue, row: 284, col: 381 }),
    ] })))
  expect(new Set(calls.filter(call => call.path.endsWith('/display-checks')).map(call => call.key)).size).toBe(3)
})

test('P16 核对三个跨日源帧，并在成果缺帧时锁定发布', async ({ page, context }) => {
  await routeStory(context, { collected: true, sceneState: 'draft' })
  const configuration = fixtureSetup(projectIds.water) as ProjectSetup
  const times = ['2028-03-10T23:52:00+08:00', '2028-03-10T23:59:00+08:00', '2028-03-11T00:13:00+08:00']
  configuration.flood!.times = times
  configuration.flood!.sourceFrames = [
    ...configuration.flood!.sourceFrames!, configuration.flood!.sourceFrames![0],
  ]
  await page.route(setupPath, route => route.fulfill({ json: configuration }))
  const source = manifests['RES-W01']
  const files = times.map((simulationTime, index) => ({ ...source.files[index % 2], simulationTime }))
  let complete = false
  await page.route('**/{api,poc}/v1/results/RES-W01/manifest', route =>
    route.fulfill({ json: { ...source, files: complete ? files : files.slice(0, 2) } }))
  await page.goto('/scenes/studio')
  await expect(page.getByTestId('p16-publish-state')).toContainText('2028-03-11 00:13')
  await expect(page.getByTestId('p16-verify')).toBeDisabled()
  await expect(page.getByTestId('p16-publish')).toBeDisabled()

  complete = true
  await page.route('**/{api,poc}/v1/runs/R-W01/display-checks', async route => {
    const samples = route.request().postDataJSON().samples
    expect(samples.map((sample: { simulationTime: string }) => sample.simulationTime)).toEqual(times)
    expect(samples.map((sample: { displayValue: number }) => sample.displayValue)).toEqual([0.14, 0.31, 0.14])
    await route.fulfill({ json: { checkedAt: '2028-03-11T00:14:00+08:00', outcome: 'verified', mismatches: [],
      runState: { display: 'ready' } } })
  })
  await page.reload()
  await switchBrowserRole(page, 'project_admin')
  await expect(page.getByTestId('p16-verify')).toBeEnabled({ timeout: 25_000 })
  await verifyWaterDisplay(page, 'verified')
  await expect(page.getByTestId('p16-publish')).toBeEnabled({ timeout: 25_000 })
  await expect(page.getByTestId('p16-comparison')).toContainText('2028-03-11 00:13')
})

test('P17 粗地形按测区高程复核，屋顶、空区和向外射线保留原命中', async () => {
  const { Cartesian3, Cartographic, Ray } = await import('cesium')
  const { surveyPick } = await import('../src/adapters/surveyPick')
  const point = (height: number) => Cartesian3.fromDegrees(114.19, 22.3827, height)
  const origin = Cartesian3.fromDegrees(114.192, 22.37, 2100)
  const ray = new Ray(origin, Cartesian3.subtract(point(20), origin, new Cartesian3()))
  const coarse = Ray.getPoint(ray, Cartesian3.distance(origin, point(20)) + 2000)
  const roof = Ray.getPoint(ray, Cartesian3.distance(origin, point(20)) - 15)
  const corrected = surveyPick(ray, coarse, () => 20)!
  expect(Cartesian3.distance(corrected, point(20))).toBeLessThan(.01)
  expect(Cartographic.fromCartesian(surveyPick(ray, undefined, () => -5)!).height).toBeCloseTo(-5, 2)
  expect(surveyPick(ray, roof, () => 20)).toBe(roof)
  expect(surveyPick(ray, coarse, () => undefined)).toBe(coarse)
  expect(surveyPick(ray, undefined, () => Number.NaN)).toBeUndefined()
  const away = new Ray(origin, Cartesian3.negate(ray.direction, new Cartesian3()))
  expect(surveyPick(away, undefined, () => 20)).toBeUndefined()
})

test('P17 三维场景直接点选同版计算区和两栋建筑', async ({ page, context }) => {
  await routeStory(context, { readOnly: true })
  const asset = (assetId: string) => ({ assetId, version: '1' })
  const region = {
    objectId: 'QA-AREA', model: asset('QA-MODEL'), boundary: asset('QA-BOUNDARY'),
    footprints: asset('QA-FOOTPRINTS'), terrain: asset('QA-TERRAIN'), verticalDatum: 'HKPD', featureIdField: 'source',
    objects: [
      { objectId: 'QA-A', featureIds: ['feature-a'] },
      { objectId: 'QA-B', featureIds: ['feature-b'] },
    ],
  }
  const archived: ProjectSetup = { ...fixtureSetup(projectIds.water), spatialRegions: [region] }
  const current: ProjectSetup = { ...archived, spatialRegions: [{ ...region, boundary: asset('QA-NEW-BOUNDARY') }] }
  const objects = [
    { objectId: 'QA-AREA', parentId: null, name: '测试计算区', kind: 'area' },
    { objectId: 'QA-A', parentId: 'QA-AREA', name: '测试建筑 A', kind: 'facility' },
    { objectId: 'QA-B', parentId: 'QA-AREA', name: '测试建筑 B', kind: 'facility' },
  ]
  function rectangle(id: string, west: number, south: number, east: number, north: number) {
    return { type: 'Feature', properties: { source: id }, geometry: {
      type: 'Polygon', coordinates: [[[west, south], [east, south], [east, north], [west, north], [west, south]]],
    } }
  }
  const runId = 'QA-SPATIAL-RUN'
  const revision = 'qa-computed'
  const response = {
    runId, configurationVersion: revision, regionId: region.objectId, model: region.model, crs: 'EPSG:2326',
    verticalDatum: region.verticalDatum, inputs: [region.boundary, region.footprints],
    ground: { coverage: 1, meanGroundM: 30 },
    depth: { coverage: 1, sampledAt: '2026-11-16T00:30:00Z', maxDepthM: .25, inundatedAreaM2: 225 },
  }
  const requested: [string, string | null][] = []
  const versions: string[] = []
  let releaseSlow: () => void
  const slow = new Promise<void>(resolve => { releaseSlow = resolve })
  let statusA: 'slow' | 'ready' | 'denied' | 'missing' = 'slow'
  await page.route('**/{api,poc}/v1/assets/GIS-AERIAL/versions/1/content', route => route.fulfill({
    contentType: 'application/octet-stream', body: fixture('files/case-spatial/shatin/aerial-wgs84.webp'),
  }))
  await page.route(/\/(?:api|poc)\/v1\/(?:project-setup|objects|spatial-results|assets\/(?:PROJECT-SETUP|QA-[^/]+))(?:[/?]|$)/, async route => {
    const { pathname, searchParams } = new URL(route.request().url())
    if (pathname.endsWith('/project-setup')) return route.fulfill({
      json: { ...setupStateFixture(projectIds.water), currentVersion: 'qa-current' },
    })
    if (pathname.endsWith('/objects')) return route.fulfill({ json: objects })
    if (setupPath.test(pathname)) {
      const old = pathname.endsWith('/' + revision)
      if (old) versions.push(revision)
      return route.fulfill({ json: old ? archived : current })
    }
    if (pathname.includes('/assets/QA-')) {
      const id = pathname.split('/')[4]
      versions.push(id)
      if (id === 'QA-NEW-BOUNDARY') return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } })
      const features = id === 'QA-BOUNDARY' ? [rectangle('', 114.184, 22.374, 114.198, 22.389)] : [
        rectangle('feature-a', 114.186, 22.379, 114.187, 22.380),
        rectangle('feature-b', 114.195, 22.385, 114.196, 22.386),
      ]
      return route.fulfill({ json: { type: 'FeatureCollection', features } })
    }
    const id = searchParams.get('objectId')!
    requested.push([id, searchParams.get('runId')])
    if (id === 'QA-AREA') return route.fulfill({ json: { ...response, objectId: id, featureIds: [], areaM2: 4_020_025 } })
    if (id === 'QA-A') {
      if (statusA === 'slow') {
        await slow
        return route.fulfill({ json: { ...response, objectId: id, areaM2: 63.7, featureIds: ['feature-a'] } }).catch(() => {})
      }
      if (statusA === 'denied') return route.fulfill({ status: 403, json: { code: 'FORBIDDEN_SCOPE' } })
      if (statusA === 'missing') return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } })
      return route.fulfill({ json: { ...response, objectId: id, areaM2: 63.7, featureIds: ['feature-a'] } })
    }
    return route.fulfill({ json: {
      ...response, objectId: id, areaM2: 309.93, featureIds: ['feature-b'],
      ground: { coverage: 0, meanGroundM: null },
      depth: { ...response.depth, maxDepthM: 0, inundatedAreaM2: 0 },
    } })
  })

  await page.goto('/scenes/cockpit')
  const viewport = page.getByTestId('p17-water-viewport')
  await expect(viewport).toHaveAttribute('data-spatial-objects', 'QA-AREA,QA-A,QA-B', { timeout: 30_000 })
  await expect(viewport).toHaveAttribute('data-geography', 'ready')
  const canvas = viewport.locator('canvas')
  await expect(canvas).toHaveAttribute('data-camera', /,/)
  const panel = page.getByTestId('p17-spatial-panel')
  const metrics = panel.getByTestId('p17-spatial-metrics')
  const surfaces = { 'QA-AREA': [114.190, 22.3827, 20], 'QA-A': [114.1865, 22.3795, 35], 'QA-B': [114.1955, 22.3855, 20] }
  async function clickSurface(id: keyof typeof surfaces) {
    const [longitude, latitude, altitude] = surfaces[id]
    const fov = waterGeography.overview?.fovDeg ?? 60
    // Project a fixture position with the live camera and send an ordinary canvas click.
    const { x, y } = await canvas.evaluate((element, { longitude, latitude, altitude, fov }) => {
      const radians = (degrees: number) => degrees * Math.PI / 180
      function normal(lon: number, lat: number) {
        return [Math.cos(radians(lat)) * Math.cos(radians(lon)),
          Math.cos(radians(lat)) * Math.sin(radians(lon)), Math.sin(radians(lat))]
      }
      const dot = (a: number[], b: number[]) => a.reduce((sum, value, index) => sum + value * b[index], 0)
      const cross = ([a, b, c]: number[], [d, e, f]: number[]) => [b * f - c * e, c * d - a * f, a * e - b * d]
      const unit = (point: number[]) => point.map(value => value / Math.hypot(...point))
      const vector = normal(longitude, latitude)
      const e2 = .0066943799901413165
      const radius = 6378137 / Math.sqrt(1 - e2 * vector[2] ** 2)
      const world = vector.map((value, index) => value * (radius * (index === 2 ? 1 - e2 : 1) + altitude))
      const [ex, ey, ez, dx, dy, dz] = (element.getAttribute('data-camera') ?? '').split(',').map(Number)
      const direction = unit([dx, dy, dz])
      const right = unit(cross(direction, normal(114.1917, 22.3819)))
      const up = cross(right, direction)
      const offset = [world[0] - ex, world[1] - ey, world[2] - ez]
      const bounds = element.getBoundingClientRect()
      const scale = Math.max(bounds.width, bounds.height) / (2 * Math.tan(radians(fov / 2))) / dot(offset, direction)
      return { x: bounds.left + bounds.width / 2 + scale * dot(offset, right),
        y: bounds.top + bounds.height / 2 - scale * dot(offset, up) }
    }, { longitude, latitude, altitude, fov })
    await page.mouse.click(x, y)
  }
  await clickSurface('QA-AREA')
  await expect(canvas).toHaveAttribute('data-spatial-pick', 'surface')
  await expect(metrics.locator('[data-metric="area"]')).toHaveText('4,020,025.00 m²')
  await expect(metrics.locator('[data-metric="inundation"]')).toHaveText('225.00 m²')
  expect(versions).toEqual(expect.arrayContaining([revision, 'QA-BOUNDARY', 'QA-FOOTPRINTS']))
  expect(versions).not.toContain('QA-NEW-BOUNDARY')

  try {
    await clickSurface('QA-A')
    await expect(panel.getByTestId('p17-spatial-selected')).toContainText('测试建筑 A')
    await expect(panel.getByRole('status')).toHaveText('正在读取对象成果…')
    await expect(metrics).toHaveCount(0)
    await clickSurface('QA-B')
    await expect(canvas).toHaveAttribute('data-spatial-pick', 'surface')
    await expect(metrics.locator('[data-metric="area"]')).toHaveText('309.93 m²')
    await expect(metrics.locator('[data-metric="ground"]')).toHaveText('—')
    await expect(metrics.locator('[data-metric="depth"]')).toHaveText('0.00 m')
  } finally { releaseSlow!() }
  expect(requested).toEqual([['QA-AREA', null], ['QA-A', runId], ['QA-B', runId]])
  await expect(panel.getByTestId('p17-spatial-selected')).toContainText('测试建筑 B')
  await expect(metrics).toHaveAttribute('data-run-id', runId)
  await expect(metrics).toHaveAttribute('data-revision', revision)
  await expect(panel.getByRole('link', { name: '查看运行与输入版本' }))
    .toHaveAttribute('href', '/tasks/runs?view=spatial&regionId=QA-AREA&objectId=QA-B&runId=' + runId)

  statusA = 'ready'
  await clickSurface('QA-A')
  await expect(metrics.locator('[data-metric="area"]')).toHaveText('63.70 m²')
  statusA = 'denied'
  await clickSurface('QA-B')
  await clickSurface('QA-A')
  await expect(panel.getByRole('alert')).toHaveText('当前会话无权读取这项成果。')
  await expect(metrics).toHaveCount(0)
  statusA = 'missing'
  await clickSurface('QA-B')
  await clickSurface('QA-A')
  await expect(panel.getByRole('status')).toHaveText('当前对象暂无空间成果。')
  await expect(metrics).toHaveCount(0)
})

test('P17 picks precise RGB values and distinguishes flood observations from model output', async ({ page, context }) => {
  test.setTimeout(360_000)
  await page.clock.install()
  const calls = await routeStory(context, { readOnly: true, officialModels: true })
  await page.goto('/scenes/cockpit')
  await switchBrowserProject(page, 'energy')
  const buildingsModel = page.locator('[data-asset="BUILDINGS-FBX"]')
  await expect(buildingsModel).toHaveAttribute('data-state', 'ready', { timeout: 25_000 })
  await expect(buildingsModel.locator('canvas')).toBeVisible()
  await page.getByTestId('p17-view-menu').click()
  await expect(page.getByTestId('p17-view-options').getByRole('menuitem')).toHaveText(['三维场景', '正射影像', '地形'])
  await expect(page.getByTestId('p17-model-mode')).toHaveAttribute('aria-current', 'true')
  await page.getByTestId('p17-model-mode').click()
  expect(calls.some(call => call.path.includes('BRIDGE-FBX'))).toBe(false)
  for (const [id, value, rgb] of [
    ['SPL_088', '80.0', 'rgb(0,255,0)'], ['SPL_092', '92.0', 'rgb(0,0,255)'],
    ['SPL_093', '110.0', 'rgb(255,0,0)'], ['SPL_094', '93.0', 'rgb(0,0,255)'],
  ]) {
    const building = page.getByTestId(`p17-building-${id}`)
    await expect(building).toHaveAttribute('data-rgb', rgb)
    await building.click()
    await expect(page.getByTestId('p17-details')).toContainText(value)
  }
  const view = page.getByTestId('p17-view')
  const initialAngle = (await view.getAttribute('data-view-angle'))!
  await page.getByTestId('p17-details').getByRole('button', { name: '收起面板', exact: true }).click()
  await page.getByTestId('p17-layer-panel').click()
  await page.getByTestId('p17-rotate').click()
  await expect(view).not.toHaveAttribute('data-view-angle', initialAngle)
  const angle = (await view.getAttribute('data-view-angle'))!
  const initialCanvas = await buildingsModel.locator('canvas').elementHandle()
  await setTheme(page, 'light')
  await setLocale(page, 'en-US')
  await expect(view).toHaveAttribute('data-view-angle', angle)
  expect(await initialCanvas?.evaluate(element => element.isConnected)).toBe(true)

  await switchBrowserProject(page, 'water')
  await switchCockpitView(page, 'ortho')
  await expect(page.getByTestId('p17-view-menu')).toHaveText('Orthophoto')
  await expect(page.getByTestId('p17-ortho-viewport')).toBeVisible()
  await expect(page.getByTestId('p17-details')).toContainText('ENT-01')
  await expect(page.getByTestId('p17-water-viewport')).toBeHidden()
  await switchCockpitView(page, 'model')
  await expect(page.getByTestId('p17-water-viewport')).toHaveAttribute('data-state', 'ready', { timeout: 25_000 })
  const waterViewport = page.getByTestId('p17-water-viewport')
  await expect(waterViewport).toHaveAttribute('data-geography', 'ready')
  await expect(waterViewport).toHaveAttribute('data-buildings', '715')
  await waterViewport.getByTestId('p17-layer-panel').click()
  const deepWaterControl = waterViewport.getByTestId('p17-layer-depthHighlight')
  const floodDepthControl = waterViewport.getByTestId('p17-layer-raster')
  const deepWater = deepWaterControl.getByRole('checkbox', { name: 'Water at least 0.30 m deep', exact: true })
  const floodDepth = floodDepthControl.getByRole('checkbox', { name: 'Flood depth', exact: true })
  await expect(deepWater).toBeChecked()
  await deepWaterControl.click()
  await expect(deepWater).not.toBeChecked()
  await expect(floodDepth).toBeChecked()
  await deepWaterControl.click()
  await floodDepthControl.click()
  await expect(deepWater).toBeDisabled()
  await floodDepthControl.click()
  await expect(deepWater).toBeEnabled()
  await expect(deepWater).toBeChecked()
  const cesium = waterViewport.locator('canvas')
  const waterCanvas = await cesium.elementHandle()
  expect((await waterViewport.boundingBox())!.height / (await page.getByRole('main').boundingBox())!.height).toBeGreaterThan(.85)
  await expect(waterViewport.getByText('Left-drag to orbit · Right-drag to pan · Scroll to zoom', { exact: true })).toBeVisible()
  await verifyCesiumMouseControls(page, cesium)
  const earth = waterViewport.getByRole('button', { name: 'Earth overview', exact: true })
  const local = waterViewport.getByRole('button', { name: 'Back to Sha Tin', exact: true })
  await verifyShatinFlight(waterViewport, earth, 'earth')
  await verifyCesiumMouseControls(page, cesium)
  await verifyShatinFlight(waterViewport, local, 'local')
  await page.emulateMedia({ reducedMotion: 'reduce' })
  const facility = waterViewport.getByRole('button', { name: 'NS23 Subway', exact: true })
  await facility.click()
  await expect(waterViewport).toHaveAttribute('data-facility-state', 'ready', { timeout: 30000 })
  await expect(waterViewport).toContainText('NS23 · Tai Chung Kiu Road')
  await expect(page.getByTestId('p17-entrance')).toBeHidden()
  await verifyCesiumMouseControls(page, cesium)
  await earth.click()
  await expect(waterViewport).toHaveAttribute('data-perspective', 'earth')
  await expect(waterViewport).not.toHaveAttribute('data-flight', 'earth')
  await local.click()
  await expect(waterViewport).toHaveAttribute('data-perspective', 'local')
  await expect(waterViewport).not.toHaveAttribute('data-flight', 'local')
  await page.getByTestId('p17-entrance').click()
  const details = page.getByTestId('p17-details')
  await page.getByRole('button', { name: '08:15', exact: true }).click()
  await expect(details).toContainText('3.340 m')
  await expect(details).toContainText('Below sill')
  await expect(page.getByTestId('p17-measured')).toHaveText('0.120 m')
  await page.getByRole('button', { name: '08:30', exact: true }).click()
  await expect(details).toContainText('3.510 m')
  await expect(details).toContainText('0.110 m')
  await expect(page.getByTestId('p17-measured')).toHaveText('Missing')
  await switchCockpitView(page, 'ortho')
  await expect(page.getByTestId('p17-ortho-viewport')).toBeVisible()
  await expect(page.getByTestId('p17-water-viewport')).toBeHidden()
  await switchCockpitView(page, 'model')
  await expect(page.getByTestId('p17-ortho-viewport')).toHaveCount(0)
  await expect(page.getByTestId('p17-water-viewport')).toBeVisible()
  await expect(details).toContainText('3.510 m')
  await expect(page.getByTestId('p17-measured')).toHaveText('Missing')
  expect(await waterCanvas?.evaluate(element => element.isConnected)).toBe(true)
  await switchBrowserProject(page, 'bridge')
  const compositeBridge = page.locator('[data-asset="BRIDGE-CRACK-FBX"][data-base-asset="BRIDGE-FBX"][data-composite="true"]')
  await expect(compositeBridge).toHaveAttribute('data-state', 'ready', { timeout: 25_000 })
  await expect(compositeBridge.locator('canvas')).toBeVisible()
  const pointDirectory = page.getByTestId('p17-point-list')
  const point = pointDirectory.getByTestId('point-row-C01')
  await pointDirectory.getByRole('textbox', { name: 'Search point IDs or names' }).fill('C01')
  await expect(pointDirectory.getByTestId('point-row-C03')).toHaveCount(0)
  await point.click()
  await expect(point).toHaveAttribute('aria-pressed', 'true')
  await expect(details).toContainText('0.14 mm')
  await expect(compositeBridge.getByTestId('model-focus')).toBeVisible()
})

test('P17 切换指标后定位另一个构件并复用模型视口', async ({ page, context }) => {
  await routeStory(context, { readOnly: true, officialModels: true })
  const setup = fixtureSetup(projectIds.energy)
  const original = setup.profile.resultBinding
  const first = original.objects[0]
  const second = original.objects.at(-1)
  const resultId = 'RES-ENERGY-SECONDARY'
  setup.profile.resultBindings = [
    { ...original, objects: [first] },
    { ...original, resultId, metricLabelZh: '年度复核', metricLabelEn: 'Annual review', objects: [second] },
  ]
  const version = setupStateFixture(projectIds.energy).currentVersion
  await page.route(`**/project-setup/revisions/${version}`, route => route.fulfill({ json: setup }))
  const manifest = manifests['RES-ENERGY-01']
  await page.route('**/{api,poc}/v1/results?**', route => new URL(route.request().url()).searchParams.get('resultId') === resultId
    ? route.fulfill({ json: [{ resultId, runId: 'R-ENERGY-SECONDARY', gridVersion: manifest.gridVersion, unit: manifest.unit }] })
    : route.fallback())
  await page.route(`**/{api,poc}/v1/results/${resultId}/manifest`, route => route.fulfill({ json: { ...manifest, resultId } }))
  await page.route(`**/{api,poc}/v1/results/${resultId}/values?**`, route => route.fulfill({ json: {
    resultId, objectId: second.id, quantity: manifest.quantity, displayValue: 93, displayUnit: 'kWh/m²',
  } }))
  await page.goto('/scenes/cockpit')
  await switchBrowserProject(page, 'energy')
  const viewport = page.getByTestId('p17-fbx')
  await expect(viewport).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  const canvas = await viewport.locator('canvas').elementHandle()
  const list = page.getByTestId('p17-point-list')
  await list.getByTestId(first.testIdPrefix + first.id).click()
  const ring = viewport.getByTestId('model-focus')
  await expect(ring).toHaveAttribute('data-object', first.id)
  await page.getByTestId('p17-metric-select').click()
  await page.getByRole('option', { name: /年度复核/ }).click()
  await list.getByTestId(second.testIdPrefix + second.id).click()
  await expect(page.getByTestId('p17-details')).toContainText('93.0 kWh/m²')
  await expect(ring).toHaveAttribute('data-object', second.id)
  expect(await canvas?.evaluate(element => element.isConnected)).toBe(true)
})

test('P17 同址测点优先显示选中标签并使用独立观测', async ({ page, context }) => {
  await routeStory(context, { collected: true, readOnly: true })
  await page.route('**/{api,poc}/v1/objects', route => route.fulfill({ json: [
    { objectId: 'ENT-01', parentId: 'FAC-001', kind: 'entrance', name: '北入口-01' },
    { objectId: 'PT-01', parentId: 'ENT-01', kind: 'point', name: '主水尺' },
    { objectId: 'PT-02', parentId: 'ENT-01', kind: 'point', name: '备用水尺' },
  ] }))
  await page.route('**/{api,poc}/v1/measurement-points?**', route=>route.fulfill({json:pointPageFixture([
    { objectId: 'ENT-01', parentId: 'FAC-001', kind: 'entrance', name: '北入口-01' },
    { objectId: 'PT-01', parentId: 'ENT-01', kind: 'point', name: '主水尺' },
    { objectId: 'PT-02', parentId: 'ENT-01', kind: 'point', name: '备用水尺' },
  ])}))
  await page.route('**/{api,poc}/v1/observations?**', route => route.fulfill({
    json: new URL(route.request().url()).searchParams.get('pointId') === 'PT-01'
      ? [{ pointId: 'PT-01', deviceId: 'DEV-01', channel: 'h', sequence: 1, sampledAt: firstFrame, value: 0.12, unit: 'm', quality: 'good' }] : [],
  }))
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.goto('/scenes/cockpit')
  const view = page.getByTestId('p17-water-viewport')
  await expect(view).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  await page.getByRole('button', { name: '08:15', exact: true }).click()
  const list = view.getByTestId('p17-point-list')
  const labels = view.locator('canvas[data-point-marker-ids]')
  await list.getByTestId('point-row-PT-01').click()
  await expect(labels).toHaveAttribute('data-point-marker-ids', 'PT-01')
  await expect(page.getByTestId('p17-point-reading')).toHaveText('0.12 m')
  await list.getByTestId('point-row-PT-02').click()
  await expect(labels).toHaveAttribute('data-point-marker-ids', 'PT-02')
  await expect(page.getByTestId('p17-point-reading')).toHaveText('当前时段无记录')
  await expect(list.getByTestId('point-row-PT-01')).toBeVisible()
  await expect(list.getByTestId('point-row-PT-02')).toHaveAttribute('aria-pressed', 'true')
})

test('P17 工程图层关闭后仍绘制区域底图，影像缺失时可退回地球并恢复', async ({ page, context }) => {
  await routeStory(context, { collected: true })
  const regionalPhotos = (url: URL) => waterRegionalPaths.has(url.pathname.replace(/^\/api\//, '/poc/'))
  await page.route(regionalPhotos, route => route.fulfill({ status: 503, body: '' }))
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.goto('/scenes/cockpit')
  const view = page.getByTestId('p17-water-viewport')
  const credit = view.locator('.scene-credits')
  await expect(credit).toHaveAttribute('data-basemap', 'world', { timeout: 30_000 })
  await expect(view).toHaveAttribute('data-geography', 'partial')
  const earth = view.getByRole('button', { name: '地球全景', exact: true })
  await earth.click()
  await expect(view).toHaveAttribute('data-perspective', 'earth')
  await page.unroute(regionalPhotos)
  await view.getByRole('button', { name: '重试', exact: true }).click()
  await expect(credit).toHaveAttribute('data-basemap', 'regional', { timeout: 30_000 })
  await view.getByRole('button', { name: '回到沙田', exact: true }).click()
  await view.getByTestId('p17-layer-panel').click()
  for (const id of ['aerial', 'surroundings', 'raster', 'terrain']) {
    const control = page.getByTestId(`p17-layer-${id}`)
    await control.click()
    await expect(control.getByRole('checkbox')).not.toBeChecked()
  }
  // 这里只剩下地球底图。在无控件的地面区域取样，检查画面中确有影像纹理。
  const box = (await view.locator('canvas').boundingBox())!
  const clip = { x: box.x + box.width * .30, y: box.y + box.height * .24,
    width: box.width * .35, height: box.height * .24 }
  await expect.poll(async () => {
    const png = await page.screenshot({ clip })
    return page.evaluate(async src => {
      const img = new Image()
      img.src = src
      await img.decode()
      const sample = document.createElement('canvas')
      sample.width = 80
      sample.height = 40
      const ctx = sample.getContext('2d')!
      ctx.drawImage(img, 0, 0, 80, 40)
      const rgba = ctx.getImageData(0, 0, 80, 40).data
      const levels: number[] = []
      for (let i = 0; i < rgba.length; i += 4) levels.push((rgba[i] + rgba[i + 1] + rgba[i + 2]) / 3)
      levels.sort((a, b) => a - b)
      return levels[Math.floor(levels.length * .9)] - levels[Math.floor(levels.length * .1)]
    }, 'data:image/png;base64,' + png.toString('base64'))
  }, { timeout: 15_000 }).toBeGreaterThan(15)
})

test('P17 分别提示缺少成果和未发布场景，按岗位定位对应运行', async ({ page, context }) => {
  const calls = await routeStory(context, { roles: ['operator', 'project_admin', 'viewer'] })
  await page.route('**/{api,poc}/v1/results?*', route => route.fulfill({ json: [] }))
  await page.route('**/{api,poc}/v1/scenes?*', route => route.fulfill({
    json: [{ sceneId: 'SC-W', version: '2', state: 'published' }],
  }))
  await page.goto('/scenes/cockpit')
  const diagnostics = page.getByTestId('p17-replay-diagnostics')
  const run = diagnostics.getByRole('link', { name: '打开任务与成果' })
  await expect(diagnostics).toContainText('模拟成果尚未接收')
  await expect(diagnostics).toContainText('模拟场景尚未发布')
  await expect(diagnostics).toContainText('成果接收后才能核对并发布场景')
  await expect(page.getByTestId('p17-play-toggle')).toBeDisabled()
  await expect(run).toHaveAttribute('href', '/tasks/runs?runId=R-W01')
  await expect(diagnostics.getByRole('link', { name: '打开场景装配' })).toHaveCount(0)

  await switchBrowserRole(page, 'viewer')
  await expect(diagnostics).toContainText('由业务运行员检查运行并接收成果')
  await expect(diagnostics).toContainText('由工程与数据管理员核对并发布')
  await expect(diagnostics.getByRole('link')).toHaveCount(0)
  expect(calls.some(call => call.path === '/results/RES-W01/manifest')).toBe(false)

  await switchBrowserRole(page, 'operator')
  await run.click()
  await expect(page).toHaveURL(/\/tasks\/runs\?runId=R-W01$/)
  await expect(page.getByRole('searchbox', { name: '查找运行' })).toHaveValue('R-W01')
  await expect(page.getByRole('heading', { name: '运行进度 · R-W01' })).toBeVisible()
})

test('P17 成果就绪时仍须发布场景草稿，管理员可进入场景装配', async ({ page, context }) => {
  const calls = await routeStory(context, { roles: ['project_admin'], sceneState: 'draft', collected: true })
  await page.goto('/scenes/cockpit')
  const diagnostics = page.getByTestId('p17-replay-diagnostics')
  await expect(diagnostics).toContainText('模拟场景尚未发布')
  await expect(diagnostics).toContainText('SC-W')
  await expect(diagnostics).not.toContainText('模拟成果尚未接收')
  await expect(page.getByTestId('p17-play-toggle')).toBeDisabled()
  expect(calls.some(call => call.path === '/scenes/SC-W/versions/1')).toBe(false)
  await diagnostics.getByRole('link', { name: '打开场景装配' }).click()
  await expect(page).toHaveURL(/\/scenes\/studio$/)
  await expect(page.getByTestId('page-P16')).toBeVisible()
})

test('P17 清单缺时次时指出已接收成果缺少源帧', async ({ page, context }) => {
  await routeStory(context, { roles: ['operator'], collected: true })
  const { files, ...manifest } = manifests['RES-W01']
  await page.route('**/{api,poc}/v1/results/RES-W01/manifest', route => route.fulfill({ json: { ...manifest, files: files.slice(0, 1) } }))
  await page.goto('/scenes/cockpit')
  const diagnostics = page.getByTestId('p17-replay-diagnostics')
  await expect(diagnostics).toContainText('已接收成果缺少源帧')
  await expect(diagnostics).not.toContainText('模拟场景尚未发布')
  await expect(diagnostics.getByRole('link', { name: '打开任务与成果' })).toBeVisible()
  await expect(page.getByTestId('p17-play-toggle')).toBeDisabled()
})

test('P17 未接收防洪成果时仍可定位测绘设施并重试模型读取', async ({ page, context }) => {
  await routeStory(context, { readOnly: true })
  await page.route('**/{api,poc}/v1/results?*', route => route.fulfill({ json: [] }))
  let interrupted = true
  await page.route('**/assets/SHATIN-NS23-GLB/versions/1/content', route =>
    interrupted ? route.fulfill({ status: 503, json: { message: '模型暂时不可用' } }) : route.fallback())
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.goto('/scenes/cockpit')
  const viewport = page.getByTestId('p17-water-viewport')
  await expect(viewport).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  await expect(page.getByTestId('p17-replay-diagnostics')).toContainText('模拟成果尚未接收')
  await expect(page.getByTestId('p17-replay-diagnostics')).not.toContainText('模拟场景尚未发布')
  await expect(page.getByTestId('p17-play-toggle')).toBeDisabled()
  await viewport.getByRole('button', { name: 'NS23 行人隧道', exact: true }).click()
  await expect(viewport).toHaveAttribute('data-facility-state', 'failed')
  interrupted = false
  await viewport.getByRole('button', { name: '重试', exact: true }).click()
  await expect(viewport).toHaveAttribute('data-facility-state', 'ready', { timeout: 30_000 })
  await expect(viewport).toContainText('NS23 · 大涌桥路')
  const independent = page.getByTestId('p17-facility-replay')
  await independent.getByRole('button', {name:'08:55'}).click()
  await expect(page.getByTestId('p17-facility-volume')).toHaveText('27.08 m³')
  await expect(viewport).toHaveAttribute('data-wet-zones','3')
  await expect(page.getByTestId('p17-entrance')).toBeHidden()
})

test('P17 设施模拟只为匹配的有效通道显示分区关联和模型标记', async ({ page, context }) => {
  await routeStory(context, { readOnly: true })
  const facility = (fixtureSetup(projectIds.water) as ProjectSetup).profile.surveyedFacility!
  await page.route('**/{api,poc}/v1/iot/facility-zone-bindings', route => route.fulfill({
    json: { facilityId: facility.id, model: facility.model, source: facility.replay, revision: 1, canWrite: false, choices: [],
      links: [{ zoneId: 'NW', channel: { pointId: 'P-SIM-NW', deviceId: 'SIM-FACILITY', wireChannel: 'north' } },
        { zoneId: 'MID' }, { zoneId: 'SE' }] },
  }))
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.goto('/scenes/cockpit')
  const view = page.getByTestId('p17-water-viewport')
  await expect(view).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  await view.getByRole('button', { name: 'NS23 行人隧道', exact: true }).click()
  await expect(view).toHaveAttribute('data-facility-state', 'ready', { timeout: 30_000 })
  const replay = page.getByTestId('p17-facility-replay')
  const depths = page.getByTestId('p17-facility-depths')
  await expect(depths.locator('[data-linked-zone="NW"]')).toContainText('SIM-FACILITY / north')
  await expect(depths.locator('[data-linked-zone]')).toHaveCount(1)
  await expect(depths.getByText('当前通道关联不可用', { exact: true })).toHaveCount(2)
  await expect(depths).not.toContainText(/P-SIM-MID|P-SIM-SE/)
  await replay.getByRole('button', { name: '08:45', exact: true }).click()
  await expect(depths.locator('[data-zone="NW"]')).toHaveText('0.346 m')
  await expect(view.locator('canvas')).toHaveAttribute('data-facility-point-ids', 'P-SIM-NW')
  await view.getByRole('button', { name: '回到沙田', exact: true }).click()
  await expect(view.locator('canvas')).not.toHaveAttribute('data-facility-point-ids', 'P-SIM-NW')
})

test('P09 保存设施分区后独立回读，冲突时保留选择', async ({ page, context }) => {
  const calls = await routeStory(context, { roles: ['iot_engineer', 'viewer'] })
  const facility = (fixtureSetup(projectIds.water) as ProjectSetup).profile.surveyedFacility!
  const channel = { channelId: '3257011e-758d-417a-a1dd-359c352ec733', deviceId: 'SIM-METER', wireChannel: 'depth', pointId: 'PT-NORTH' }
  let revision = 0
  let links: { zoneId: string; channel: typeof channel }[] = []
  let conflict = true
  let readOnly = false
  await page.route('**/{api,poc}/v1/iot/facility-zone-bindings', async route => {
    if (route.request().method() === 'PUT') {
      expect(route.request().headers()['idempotency-key']).toBeTruthy()
      expect(route.request().postDataJSON()).toEqual({ facilityId: facility.id, source: facility.replay,
        expectedRevision: revision, links: [{ zoneId: 'NW', pointId: channel.pointId, channelId: channel.channelId }] })
      if (conflict) return route.fulfill({ status: 409, json: { code: 'FACILITY_BINDING_CONFLICT', message: 'Conflict' } })
      revision += 1
      links = [{ zoneId: 'NW', channel }]
    }
    return route.fulfill({ json: { facilityId: facility.id, model: facility.model, source: facility.replay,
      choices: [channel], revision, canWrite: !readOnly, links } })
  })
  await page.goto('/iot/twin-unify')
  const form = page.getByTestId('p09-facility-bindings')
  const save = form.getByTestId('p09-facility-save')
  const point = form.getByLabel('西北段测点', { exact: true })
  const wire = form.getByLabel('西北段设备通道', { exact: true })
  await form.getByTestId('p09-simulation-time').selectOption('6')
  await expect(form.locator('[data-zone=NW]')).toContainText('0.346 m')
  await point.selectOption(channel.pointId)
  await expect(save).toBeDisabled()
  await wire.selectOption(channel.channelId)
  await save.click()
  await expect(form.getByRole('alert')).toContainText('刷新后再保存')
  await expect(wire).toHaveValue(channel.channelId)
  await expect(save).toBeDisabled()
  conflict = false
  await form.getByRole('button', { name: '刷新', exact: true }).click()
  await point.selectOption(channel.pointId)
  await wire.selectOption(channel.channelId)
  await save.click()
  await expect(form.getByTestId('p09-facility-saved')).toBeVisible()
  await expect(form).toHaveAttribute('data-revision', '1')
  readOnly = true
  await page.reload()
  await expect(form.locator('[data-zone=NW]')).toContainText('SIM-METER / depth')
  await expect(save).toHaveCount(0)
  expect(calls.filter(call => call.path.startsWith('/project-setup') && call.method !== 'GET')).toEqual([])
})

test('P17 隧道与区域分别回放并记住时次，隧道缺件可恢复', async ({ page, context }) => {
  test.setTimeout(150_000)
  await page.clock.install()
  await routeStory(context, { readOnly: true })
  const assetPath = '**/assets/SHATIN-NS23-REPLAY/versions/1/content'
  let failure = 404
  await page.route(assetPath, route => {
    if (failure === -1) return route.fulfill({json: { ...json<object>('files/case-spatial/shatin/ns23/replay.json'), objectId: 'ENT-01' }})
    return failure ? route.fulfill({status: failure, json: {message: '测试数据读取'} }) : route.fallback()
  })
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.goto('/scenes/cockpit')
  const view = page.getByTestId('p17-water-viewport')
  const macro = page.getByTestId('p17-replay')
  const micro = page.getByTestId('p17-facility-replay')
  const play = page.getByTestId('p17-play-toggle')
  const enter = view.getByRole('button', {name:'NS23 行人隧道', exact:true})
  const back = view.getByRole('button', {name:'回到沙田', exact:true})
  await expect(view).toHaveAttribute('data-state', 'ready', {timeout:30000})
  await macro.getByRole('button', {name:'08:40'}).click()
  await enter.click()
  await expect(micro).toContainText('设施模拟文件暂不可用')
  await expect(view).toHaveAttribute('data-facility-state', 'ready', { timeout: 30_000 })
  await expect(play).toBeDisabled()
  failure = 403
  await micro.getByRole('button', {name:'重试'}).click()
  await expect(micro).toContainText('当前岗位无权读取')
  await expect(view).toHaveAttribute('data-wet-zones','0')
  failure = -1
  await micro.getByRole('button', { name: '重试' }).click()
  await expect(micro).toContainText('请检查文件和模型版本')
  await expect(page.getByTestId('p17-facility-depths')).toBeHidden()
  failure = 0
  await micro.getByRole('button', {name:'重试'}).click()
  await expect(micro.getByRole('button')).toHaveCount(10)
  await expect(micro).toHaveAttribute('data-frame','08:15')
  await page.clock.pauseAt(await page.evaluate(() => Date.now() + 60_000))
  const advanceFrame = () => page.clock.fastForward(1500)
  await play.click()
  await advanceFrame()
  await expect(micro).toHaveAttribute('data-frame','08:20')
  await play.click()
  await micro.getByRole('button',{name:'08:50'}).click()
  await expect(page.getByTestId('p17-facility-volume')).toHaveText('31.79 m³')
  await expect(page.getByTestId('p17-facility-depths').locator('[data-zone="NW"]')).toHaveText('0.376 m')
  await expect(view).toHaveAttribute('data-wet-zones','3')
  await back.click()
  await expect(macro).toHaveAttribute('data-frame','08:40')
  await expect(view).toHaveAttribute('data-wet-zones','0')
  await enter.click()
  await expect(micro).toHaveAttribute('data-frame','08:50')
  await play.click()
  await advanceFrame()
  await expect(micro).toHaveAttribute('data-frame','08:55')
  await advanceFrame()
  await expect(micro).toHaveAttribute('data-frame','09:00')
  await expect(play).toHaveText('播放设施模拟')
  await expect(page.getByTestId('p17-facility-volume')).toHaveText('19.65 m³')
  await expect(view).toHaveAttribute('data-perspective','facility')
  await play.click()
  await expect(micro).toHaveAttribute('data-frame','08:15')
  await switchCockpitView(page, 'ortho', true)
  await expect(micro).toBeHidden()
  await play.click()
  await expect(view).toHaveAttribute('data-perspective','local')
  await expect(macro).toHaveAttribute('data-frame','08:40')
  await expect(play).toHaveText('暂停播放')
  await play.click()
  await page.clock.resume()
  await enter.click()
  await expect(micro).toHaveAttribute('data-frame','08:15')
  await expect(play).toHaveText('播放设施模拟')
})

test('P17 区域与隧道的首个时次靠左对齐，窄屏仍能选择末帧', async ({ page, context }) => {
  await routeStory(context, { readOnly: true })
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.goto('/scenes/cockpit')
  const view = page.getByTestId('p17-water-viewport')
  await expect(view).toHaveAttribute('data-state', 'ready', { timeout: 30000 })
  const macro = page.getByTestId('p17-replay')
  const micro = page.getByTestId('p17-facility-replay')

  async function firstTickX(row: Locator) {
    const first = row.getByRole('button', { name: '08:15', exact: true })
    await expect(first).toBeVisible()
    const x = await first.evaluate(el => el.getBoundingClientRect().left)
    const left = await row.evaluate(el => el.getBoundingClientRect().left)
    expect(x - left).toBeGreaterThanOrEqual(0)
    expect(x - left).toBeLessThan(140)
    return x
  }

  for (const width of [1920, 1024, 570]) {
    await page.setViewportSize({ width, height: 920 })
    const macroX = await firstTickX(macro)
    expect(await view.evaluate(el => el.clientWidth)).toBeGreaterThan(width * 0.6)
    await view.getByRole('button', { name: 'NS23 行人隧道', exact: true }).click()
    expect(Math.abs(await firstTickX(micro) - macroX)).toBeLessThanOrEqual(1)
    await micro.getByRole('button', { name: '08:45', exact: true }).click()
    await expect(page.getByTestId('p17-facility-depths').locator('dd')).toHaveText(['0.346 m', '0.192 m', '0.201 m'])
    await expect(page.getByTestId('p17-facility-volume')).toHaveText('30.25 m³')
    await micro.getByRole('button', { name: '09:00', exact: true }).click()
    await expect(micro).toHaveAttribute('data-frame', '09:00')
    await view.getByRole('button', { name: '回到沙田', exact: true }).click()
  }
})

test('P17 外推保持原始栅格和无数据掩膜，逐帧改变深度分级与积水范围', () => {
  const raster = (grid: RasterFrame['grid']): RasterFrame => ({
    kind: 'raster', grid, elevation: 3.2, breaks: [0.05, 0.15, 0.30, 0.50],
    colors: ['#DBEFF5', '#A7D9ED', '#5AA9CB', '#2879A9', '#174D79'],
  })
  const [first, last] = waterGrid.map(raster)
  const range = [firstFrame, lastFrame]
  const policy = { thresholdM: .30, initialIndex: 1, leadMinutes: [5, 10, 15, 20, 25, 30], timeZone: 'Asia/Hong_Kong' }
  const timeline = buildFloodReplay([first, last], range, [270, -295], policy)
  expect(timeline.map(item => item.displayValue)).toEqual([0.14, 0.31, 0.367, 0.423, 0.48, 0.537, 0.593, 0.65])
  expect(timeline.slice(2).map(item => Date.parse(item.simulationTime) - Date.parse(lastFrame)))
    .toEqual([5, 10, 15, 20, 25, 30].map(minutes => minutes * 60_000))
  expect(timeline.slice(1).map(item => item.floodedAreaM2)).toEqual([61675, 129000, 208050, 290500, 373950, 451650, 515500])
  expect(timeline[0].raster).toBe(first)
  expect(timeline[1].raster).toBe(last)
  expect(sampleRaster(timeline[2].raster.grid, -1630, 1120)?.value).toBeNull()
  expect(sampleRaster(timeline[2].raster.grid, -1630, -295)?.value).toBe(0)
  const colorBand = (depth: number) => depth <= 0 ? -1 : first.breaks.filter(boundary => depth >= boundary).length
  const highlights = timeline.map(item => depthHighlightMask(item.raster.grid, 0.30))
  for (const [index, mask] of highlights.entries()) {
    expect(mask.filter(Boolean).length * timeline[index].raster.grid.cellSize ** 2).toBe(timeline[index].floodedAreaM2)
  }
  for (let index = 2; index < timeline.length; index++) {
    const previous = timeline[index - 1].raster.grid.values
    const current = timeline[index].raster.grid.values
    let changed = 0
    let deepWaterChanged = 0
    for (let cell = 0; cell < current.length; cell++) {
      if (colorBand(previous[cell]) !== colorBand(current[cell])) changed++
      if (Boolean(highlights[index - 1][cell]) !== Boolean(highlights[index][cell])) deepWaterChanged++
    }
    expect(changed).toBeGreaterThan(5000)
    expect(deepWaterChanged).toBeGreaterThan(2500)
  }
  const testGrid = { ...last.grid, rows: 3, columns: 4,
    values: Float64Array.of(.3, .4, .3, .299, .3, .5, .3, -9999, .3, .3, .3, 0) }
  expect([...depthHighlightMask(testGrid, .30)]).toEqual([2, 2, 2, 0, 2, 1, 2, 0, 2, 2, 2, 0])
  expect(() => buildFloodReplay([first, raster({ ...last.grid, xul: last.grid.xul + 2.5 })], range, [270, -295], policy))
    .toThrow('Flood grids do not align')
})

test('P17 从地图页眉启动沙田 08:30 后播放，同步取值、暂停、重播与权限恢复', async ({ page, context }) => {
  test.setTimeout(150_000)
  await page.clock.install()
  const calls = await routeStory(context, { readOnly: true })
  const axis = page.getByTestId('p17-replay')
  const play = page.locator('#is3-page-actions').getByTestId('p17-play-toggle')
  let denied = true
  await page.route('**/assets/W30/versions/1/content', route => denied
    ? route.fulfill({ status: 403, json: { code: 'FORBIDDEN_SCOPE', message: 'Forbidden' } })
    : route.fallback())
  await page.goto('/scenes/cockpit?view=map')
  await expect(play).toBeVisible()
  await play.click()
  await expect(page.getByRole('alert')).toContainText('当前岗位或项目范围不允许该操作')
  await expect(axis.getByTestId('p17-replay-diagnostics')).toHaveCount(0)
  await expect(play).toBeDisabled()
  denied = false
  await page.getByRole('alert').getByRole('button', { name: '重试' }).click()
  await expect(axis).toHaveAttribute('data-frame', '08:30', { timeout: 25_000 })
  const camera = page.getByTestId('p17-water-viewport').locator('canvas')
  await expect(camera).toHaveAttribute('data-camera', /,/)
  const viewpoint = (await camera.getAttribute('data-camera'))!
  const measured = page.getByTestId('p17-measured')
  const simulated = page.getByTestId('p17-simulated')
  await expect(simulated).toHaveText('0.310 m')
  await expect(measured).toHaveText('缺测')
  await expect(page.getByTestId('p17-details')).toContainText('3.510 m')
  await expect(page.getByTestId('p17-flooded-area')).toHaveText('6.17 ha')
  const reads = () => calls.filter(call => /^\/assets\/W(15|30)\/versions\/1\/content$/.test(call.path)).length
  const sourceReads = reads()
  await page.clock.pauseAt(await page.evaluate(() => Date.now() + 60_000))
  const advanceFrame = () => page.clock.fastForward(1500)
  await play.click()
  await advanceFrame()
  await expect(axis).toHaveAttribute('data-frame', '08:35')
  await play.click()
  await expect(play).toHaveText('播放模拟')
  await advanceFrame()
  await expect(axis).toHaveAttribute('data-frame', '08:35')
  await expect(axis).toContainText('外推模拟')
  await expect(simulated).toHaveText('0.367 m')
  await expect(page.getByTestId('p17-flooded-area')).toHaveText('12.90 ha')
  await expect(measured).toHaveText('超出原始帧范围，暂无实测')
  await play.click()
  for (const [time, depth, area] of [['08:40', '0.423', '20.80'], ['08:45', '0.480', '29.05'],
    ['08:50', '0.537', '37.40'], ['08:55', '0.593', '45.16'], ['09:00', '0.650', '51.55']]) {
    await advanceFrame()
    await expect(axis).toHaveAttribute('data-frame', time)
    await expect(simulated).toHaveText(depth + ' m')
    await expect(page.getByTestId('p17-flooded-area')).toHaveText(area + ' ha')
    await expect(measured).toHaveText('超出原始帧范围，暂无实测')
  }
  await expect(play).toHaveText('播放模拟')
  await expect(page.getByTestId('p17-details')).toContainText('3.850 m')
  await expect(camera).toHaveAttribute('data-camera', viewpoint)
  expect(reads()).toBe(sourceReads)
  expect(calls.filter(call => call.method !== 'GET')).toEqual([])
  await play.click()
  await expect(axis).toHaveAttribute('data-frame', '08:30')
  await switchCockpitView(page, 'ortho', true)
  await expect(axis).toBeHidden()
  await expect(play).toHaveText('播放模拟')
  await play.click()
  await expect(axis).toHaveAttribute('data-frame', '08:30')
  await expect(play).toHaveText('暂停播放')
  await axis.getByRole('button', { name: '08:15', exact: true }).click()
  await expect(axis).toHaveAttribute('data-frame', '08:15')
  await expect(simulated).toHaveText('0.140 m')
  await expect(measured).toHaveText('0.120 m')
  await play.click()
  await advanceFrame()
  await expect(axis).toHaveAttribute('data-frame', '08:30')
  await play.click()
  await axis.getByRole('button', { name: '08:50', exact: true }).click()
  await expect(axis).toHaveAttribute('data-frame', '08:50')
  await expect(simulated).toHaveText('0.537 m')
  await page.setViewportSize({ width: 390, height: 844 })
  await expect(play).toBeInViewport()
  expect((await play.boundingBox())!.y).toBeLessThan(260)
  await expect.poll(() => page.getByRole('main').evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
})

test('P17 三维不可用时，俯视栅格仍随时次显示深水轮廓', async ({ page, context }) => {
  await page.addInitScript(() => {
    const original = HTMLCanvasElement.prototype.getContext
    HTMLCanvasElement.prototype.getContext = function (type: string, ...args: unknown[]) {
      if (type.startsWith('webgl') || type === 'experimental-webgl') return null
      return Reflect.apply(original, this, [type, ...args])
    } as typeof original
  })
  await routeStory(context, { readOnly: true })
  await page.goto('/scenes/cockpit')
  const viewport = page.getByTestId('p17-water-viewport')
  const axis = page.getByTestId('p17-replay')
  const overlay = viewport.locator('.flood-canvas canvas[aria-hidden=true]')
  const count = () => overlay.evaluate(element => {
    const canvas = element as HTMLCanvasElement
    const { data } = canvas.getContext('2d')!.getImageData(0, 0, canvas.width, canvas.height)
    let total = 0
    for (let alpha = 3; alpha < data.length; alpha += 4) if (data[alpha]) total++
    return total
  })
  await expect(viewport).toHaveAttribute('data-state', 'unavailable')
  await expect(axis).toHaveAttribute('data-frame', '08:30')
  expect(await count()).toBe(2467)
  await axis.getByRole('button', { name: '09:00', exact: true }).click()
  await expect(axis).toHaveAttribute('data-frame', '09:00')
  expect(await count()).toBe(20620)
})

test('P17 和 P18 使用工程场景名、台账对象名和跨日时刻', async ({ page, context }) => {
  await routeStory(context, { collected: true })
  const setup = fixtureSetup(projectIds.water) as ProjectSetup
  const flood = setup.flood!
  const times = ['2028-03-10T18:28:00Z', '2028-03-10T18:34:00Z']
  flood.times = times
  flood.replay!.timeZone = 'Asia/Kolkata'
  setup.profile.sceneTitleZh = '河谷排水工程'
  const source = manifests['RES-W01']
  const files = source.files.map((file, i) => ({ ...file, simulationTime: times[i] }))
  await page.route(setupPath, route => route.fulfill({ json: setup }))
  await page.route('**/{api,poc}/v1/results/RES-W01/manifest', route => route.fulfill({ json: { ...source, files } }))
  await page.route('**/{api,poc}/v1/objects', route => route.fulfill({ json: [
    { objectId: flood.scene.objectId, parentId: null, kind: 'entrance', name: '南岸出水口' },
  ] }))

  await page.goto('/scenes/cockpit')
  const replay = page.getByTestId('p17-replay')
  await expect(replay.getByText('河谷排水工程', { exact: true })).toBeVisible()
  const first = replay.getByRole('button', { name: /23:58/ })
  await expect(first).toHaveAttribute('title', /23:58 · 原始基准$/)
  await expect(replay.getByRole('button', { name: /00:04/ })).toBeVisible()

  await page.goto('/scenes/quad-sync')
  await page.getByTestId('p18-load-evidence').click()
  await expect(page.getByTestId('p18-select-entrance')).toHaveText('选择 南岸出水口')
  const clock = page.getByTestId('page-P18').locator('output')
  await expect(clock).toContainText(/03\D+10\D+23:58/)
  await page.getByRole('slider').press('End')
  await expect(clock).toContainText(/03\D+11\D+00:04/)
})

test('P18 sends time and entrance selection to all four panels in another browser page', async ({ page, context }) => {
  let delivery: PublicationDelivery | null = 'awaitingEvidence'
  await routeStory(context, { publicationDelivery: () => delivery })
  await page.setViewportSize({ width: 1200, height: 630 })
  const path = '/scenes/quad-sync?publication=PUB-01&interior=RES-S02'
  await page.goto(path)
  const popup = page.waitForEvent('popup')
  await page.getByTestId('p18-new-window').click()
  const second = await popup
  await Promise.all([page.getByTestId('p18-load-evidence').click(), second.getByTestId('p18-load-evidence').click()])
  await expect.poll(() => page.getByTestId('p18-quadrant').evaluateAll(cards =>
    cards.length === 4 && cards.every(card => card.getBoundingClientRect().bottom <= innerHeight),
  )).toBe(true)
  await expect(second.getByTestId('p18-level')).toHaveText('3.340 m')
  const receipt = second.getByTestId('p18-receipt')
  await expect(receipt).toContainText('等待终端证明')
  await expect(receipt).not.toContainText(/已送达|已实显/)
  await page.getByRole('slider').press('End')
  await page.getByTestId('p18-select-entrance').click()
  const panels = second.getByTestId('p18-quadrant')
  await expect(panels).toHaveCount(4)
  for (const panel of await panels.all()) {
    await expect(panel).toHaveAttribute('data-frame', lastFrame)
    await expect(panel).toHaveAttribute('data-object', 'ENT-01')
  }
  await expect(second.getByTestId('p18-level')).toHaveText('3.510 m')
  await expect(second.getByTestId('p18-above')).toHaveText('0.110 m')
  await expect(second.getByTestId('p18-indoor-depth')).toHaveText('0.025 m')
  await expect(receipt).toContainText('等待终端证明')
  await expect(second.getByTestId('p18-sync-state')).toHaveAttribute('data-latency', /^\d+$/)
  expect(Number(await second.getByTestId('p18-sync-state').getAttribute('data-latency'))).toBeLessThan(150)

  await setLocale(second, 'en-US')
  await expect(receipt).toContainText('Awaiting terminal evidence')
  await expect(receipt).not.toContainText(/delivered|displayed/i)
  delivery = 'evidenced'
  await second.getByTestId('p18-load-evidence').click()
  await expect(receipt).toContainText('Displayed on sandbox terminal')

  delivery = null
  const missing = second.waitForResponse(response =>
    new URL(response.url()).pathname === '/api/v1/publications/PUB-01' && response.request().method() === 'GET',
  )
  await second.getByTestId('p18-load-evidence').click()
  expect((await missing).status()).toBe(404)
  await expect(receipt).toHaveCount(0)
  await expect(second.getByText('No sandbox receipt is available to this session.', { exact: true })).toBeVisible()
  await second.close()
})

test('P17 跨页重用建筑模型前重新鉴权，收到拒绝时丢弃旧字节', async ({ page, context }) => {
  test.setTimeout(145_000)
  await routeStory(context, { collected: true, readOnly: true })
  const model = fixture('files/case-spatial/shatin/reference-buildings.glb')
  const etag = 'W/"is3-' + createHash('sha256').update(model).digest('hex') + '"'
  const conditions: (string | undefined)[] = []
  await page.route('**/assets/GIS-WHITE/versions/1/content', async route => {
    const headers = route.request().headers()
    expect(headers.accept).toContain('model/gltf-binary')
    conditions.push(headers['if-none-match'])
    if (conditions.length === 3) return route.fulfill({ status: 403, json: {} })
    if (headers['if-none-match']) return route.fulfill({ status: 304, headers: { etag } })
    await route.fulfill({ contentType: 'application/octet-stream', body: model, headers: { etag } })
  })
  const navigate = async (title: string) => {
    const toggle = page.getByTestId('navigation-toggle')
    if (await toggle.getAttribute('aria-expanded') === 'false') await toggle.click()
    await page.locator('.shell-nav .el-menu-item[title="' + title + '"]').click()
  }
  await page.goto('/scenes/cockpit')
  const viewport = page.getByTestId('p17-water-viewport')
  for (let pass = 0; pass < 4; pass++) {
    if (pass) {
      await navigate('多屏同步联动矩阵')
      await expect(page.getByTestId('p18-load-evidence')).toBeVisible()
      await navigate('综合态势驾驶舱')
    }
    await expect(viewport).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
    await expect.poll(() => conditions.length).toBe(pass + 1)
    if (pass === 2) await expect(viewport).not.toHaveAttribute('data-buildings', '715')
    else await expect(viewport).toHaveAttribute('data-buildings', '715', { timeout: 20_000 })
  }
  expect(conditions).toEqual([undefined, etag, etag, undefined])
})

test('P18 相邻帧预读失败后首帧仍可用，切换时重试并显示同一时次', async ({ page, context }) => {
  await routeStory(context, { collected: true })
  let attempts = 0
  await page.route('**/assets/W30/versions/1/content', async route => {
    attempts++
    if (attempts === 1) return route.fulfill({ status: 503, json: {} })
    return route.fallback()
  })
  await page.goto('/scenes/quad-sync')
  await page.getByTestId('p18-load-evidence').click()
  const canvas = page.locator('.flood-grid[data-status=ready] canvas')
  await expect(canvas).toHaveCount(1)
  await expect.poll(() => attempts).toBe(1)
  const before = await canvas.evaluate(node => (node as HTMLCanvasElement).toDataURL())
  await page.getByTestId('p18-time').getByRole('slider').press('End')
  await expect.poll(() => attempts).toBe(2)
  await expect(canvas).toHaveCount(1)
  expect(await canvas.evaluate(node => (node as HTMLCanvasElement).toDataURL()) === before).toBe(false)
  await expect(page.getByTestId('p18-level')).toHaveText('3.510 m')
})


test('P18 四屏往返复用已读栅格，刷新重新鉴权，拒绝时不复用旧画布', async ({ page, context }) => {
  const calls = await routeStory(context, { collected: true })
  await page.goto('/scenes/quad-sync')
  const load = page.getByTestId('p18-load-evidence')
  const slider = page.getByTestId('p18-time').getByRole('slider')
  const panels = page.getByTestId('p18-quadrant')
  const canvas = page.locator('.flood-grid[data-status=ready] canvas')
  const count = (part: string) => calls.filter(c => c.path.includes(part)).length
  await load.click()
  await expect(canvas).toHaveCount(1)
  const signature = () => canvas.evaluate(el => (el as HTMLCanvasElement).toDataURL())
  const first = await signature()
  await expect.poll(() => count('/assets/W30/')).toBe(1)
  for (let i = 0; i < 6; ++i) {
    await slider.press(i % 2 ? 'Home' : 'End')
    await expect(page.getByTestId('p18-level')).toHaveText(i % 2 ? '3.340 m' : '3.510 m')
    await expect(canvas).toHaveCount(1)
    expect(await signature() === first).toBe(Boolean(i % 2))
    expect(await panels.evaluateAll(items => items.map(item => item.dataset.frame)))
      .toEqual(Array(4).fill(i % 2 ? firstFrame : lastFrame))
  }
  expect(count('/results/RES-W01/manifest')).toBe(1)
  expect(count('/assets/W15/')).toBe(1)
  expect(count('/assets/W30/')).toBe(1)
  await page.route('**/assets/W15/versions/1/content', route => route.fulfill({ status: 403, json: {} }), { times: 1 })
  await load.click()
  await expect(page.locator('.flood-grid')).toHaveAttribute('data-status', 'unavailable')
  await expect(page.locator('.flood-grid canvas')).toHaveCount(0)
  await load.click()
  await expect(canvas).toHaveCount(1)
  expect(count('/results/RES-W01/manifest')).toBe(3)
  expect(await signature() === first).toBe(true)
})

test('P17 局部建筑与区域地形并行，测区被拒时不加载其下属文件', async ({ page, context }) => {
  const calls = await routeStory(context, { collected: true, readOnly: true })
  const terrain = waterRegion.terrain!.asset
  const viewport = page.getByTestId('p17-water-viewport')
  const buildings = page.waitForRequest('**/assets/GIS-WHITE/versions/1/content', { timeout: 15_000 })
  let delayedTerrain = false
  await page.route(`**/assets/${terrain.assetId}/versions/${terrain.version}/content`, async route => {
    await buildings
    delayedTerrain = true
    const file = geographicFiles.get(`/assets/${terrain.assetId}/versions/${terrain.version}/content`)!
    await route.fulfill({ contentType: file.mediaType, body: fixture('files/' + file.file) })
  }, { times: 1 })
  await page.goto('/scenes/cockpit')
  await buildings
  await expect(viewport).toHaveAttribute('data-geography', 'ready', { timeout: 30_000 })
  expect(delayedTerrain).toBe(true)
  const reads = () => calls.filter(call => /\/assets\/GIS-(?:AERIAL|WHITE)\//.test(call.path)).length
  expect(reads()).toBe(2)
  await page.route('**/assets/GIS-GLOBE/versions/1/content', route => route.fulfill({ status: 403, json: {} }))
  await page.reload()
  await expect(viewport).toHaveAttribute('data-geography', 'denied', { timeout: 30_000 })
  await expect(viewport).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  expect(reads()).toBe(2)
})

test('P17 往返两帧复用同一视口内的水深纹理，保留原始水深', async ({ page, context }) => {
  await routeStory(context, { collected: true, readOnly: true })
  await page.addInitScript(() => {
    const upload = WebGL2RenderingContext.prototype.texImage2D
    WebGL2RenderingContext.prototype.texImage2D = function (...args: unknown[]) {
      const source = args.at(-1)
      if (source instanceof HTMLCanvasElement && source.width === 577 && source.height === 479) {
        const root = document.documentElement
        root.dataset.rasterUploads = String(Number(root.dataset.rasterUploads ?? 0) + 1)
      }
      return Reflect.apply(upload, this, args)
    }
    const encode = HTMLCanvasElement.prototype.toDataURL
    HTMLCanvasElement.prototype.toDataURL = function (...args) {
      if (this.width === 577 && this.height === 479 && args[0] === 'image/png') {
        const root = document.documentElement
        root.dataset.rasterEncodes = String(Number(root.dataset.rasterEncodes ?? 0) + 1)
      }
      return encode.apply(this, args)
    }
  })
  await page.goto('/scenes/cockpit')
  const axis = page.getByTestId('p17-replay')
  const simulated = page.getByTestId('p17-simulated')
  await expect(axis).toHaveAttribute('data-frame', '08:30', { timeout: 30_000 })
  await expect(page.getByTestId('p17-water-viewport')).toHaveAttribute('data-state', 'ready')
  const root = page.locator('html')
  // 08:30 的深水区明显大于 08:15。取实际三维视口的高亮色，防止只更新了数字。
  const highlightedPixels = async () => {
    const png = await page.getByTestId('p17-water-viewport').locator('canvas').screenshot()
    return page.evaluate(async src => {
      const img = new Image()
      img.src = src
      await img.decode()
      const canvas = document.createElement('canvas')
      canvas.width = img.width
      canvas.height = img.height
      const ctx = canvas.getContext('2d')!
      ctx.drawImage(img, 0, 0)
      const rgba = ctx.getImageData(0, 0, img.width, img.height).data
      let pixels = 0
      for (let i = 0; i < rgba.length; i += 4) {
        if (rgba[i] > 180 && rgba[i + 1] > 120 && rgba[i + 2] < 105 && rgba[i] > rgba[i + 1] + 12) pixels++
      }
      return pixels
    }, 'data:image/png;base64,' + png.toString('base64'))
  }
  await expect(root).toHaveAttribute('data-raster-uploads', '2', { timeout: 15_000 })
  await expect.poll(highlightedPixels, { timeout: 15_000 }).toBeGreaterThan(100)
  const initial = await highlightedPixels()
  for (let n = 0; n < 6; n++) {
    const time = n % 2 ? '08:30' : '08:15'
    await axis.getByRole('button', { name: time, exact: true }).click()
    await expect(axis).toHaveAttribute('data-frame', time)
    await expect(simulated).toHaveText(n % 2 ? '0.310 m' : '0.140 m')
    await expect(root).toHaveAttribute('data-raster-uploads', '4', { timeout: 15_000 })
    await expect(root).not.toHaveAttribute('data-raster-encodes', /\d+/)
    if (n % 2 === 0) await expect.poll(highlightedPixels, { timeout: 15_000 }).toBeLessThan(initial / 3)
    else await expect.poll(highlightedPixels, { timeout: 15_000 }).toBeGreaterThan(initial * .8)
  }
})

test('P18 场景与清单并行，清单被拒绝时不请求资产或显示旧帧', async ({ page, context }) => {
  await routeStory(context, { collected: true })
  await page.goto('/scenes/quad-sync')
  const load = page.getByTestId('p18-load-evidence')
  await expect(load).toBeVisible()
  const grid = page.locator('.flood-grid')
  const source = page.waitForRequest('**/assets/W15/versions/1/content')
  const manifest = page.waitForRequest('**/results/RES-W01/manifest', { timeout: 5000 })
  await page.route('**/scenes/*/versions/*', async route => {
    await manifest
    await route.fulfill({ json: scene })
  }, { times: 1 })
  await load.click()
  await expect(grid).toHaveAttribute('data-status', 'ready')
  expect((await source).headers().accept).toContain('text/plain')
  let downloads = 0
  page.on('request', r => { if (r.url().includes('/assets/W15/')) downloads++ })
  await page.route('**/results/RES-W01/manifest', route => route.fulfill({ status: 403, json: {} }), { times: 1 })
  await load.click()
  await expect(grid).toHaveAttribute('data-status', 'unavailable')
  await expect(grid.locator('canvas')).toHaveCount(0)
  expect(downloads).toBe(0)
  await load.click()
  await expect(grid).toHaveAttribute('data-status', 'ready')
  expect(downloads).toBe(1)
})

test('P17 离开驾驶舱后同一文档中不再持有旧 WebGL 实例', async ({ page, context, browserName }) => {
  test.skip(browserName !== 'chromium', '需要 Chromium 的堆回收和对象查询')
  await routeStory(context, { collected: true, readOnly: true })
  const dev = await context.newCDPSession(page)
  async function contexts() {
    await dev.send('HeapProfiler.collectGarbage')
    let count = 0
    for (const name of ['WebGLRenderingContext', 'WebGL2RenderingContext']) {
      const objectGroup = 'is3-renderer-test'
      try {
        const { result } = await dev.send('Runtime.evaluate', { expression: name + '.prototype', objectGroup })
        const { objects } = await dev.send('Runtime.queryObjects', { prototypeObjectId: result.objectId!, objectGroup })
        const answer = await dev.send('Runtime.callFunctionOn', {
          objectId: objects.objectId!, objectGroup, returnByValue: true,
          functionDeclaration: 'function () { return this.filter(item => item.canvas).length }',
        })
        expect(answer.exceptionDetails).toBeUndefined()
        count += answer.result.value
      } finally {
        await dev.send('Runtime.releaseObjectGroup', { objectGroup })
      }
    }
    return count
  }
  await page.goto('/scenes/cockpit')
  const origin = await page.evaluate(() => performance.timeOrigin)
  for (const title of ['多屏同步联动矩阵', '综合态势驾驶舱', '多屏同步联动矩阵']) {
    const wall = title === '多屏同步联动矩阵'
    if (wall) {
      await expect(page.getByTestId('p17-water-viewport')).toHaveAttribute('data-state', 'ready', { timeout: 30000 })
      expect(await contexts()).toBeGreaterThan(0)
    }
    const toggle = page.getByTestId('navigation-toggle')
    if (await toggle.getAttribute('aria-expanded') === 'false') await toggle.click()
    await page.locator('.shell-nav .el-menu-item[title="' + title + '"]').click()
    if (wall) {
      await expect(page.getByTestId('p18-load-evidence')).toBeVisible()
      await expect.poll(contexts, { timeout: 12000 }).toBe(0)
    }
    expect(await page.evaluate(() => performance.timeOrigin)).toBe(origin)
  }
})
