import { readFileSync, writeFileSync } from 'node:fs'
import { basename, dirname, join } from 'node:path'
import { expect, test, type APIRequestContext } from '@playwright/test'
import type { operations } from '../src/generated/platform.openapi'
import { registerBridgeAndEnergyCases } from './official-bridge-energy'
import {
  accepted, api, asBrowser, computeAndCollect, fixedCompose, fixedEvidence, projectIds, requiredEnv, sampleRequest, switchBrowserProject, waitApi, type Model, type ProjectCase,
} from './official-runtime'

registerBridgeAndEnergyCases()

test('三项目的坐标页、真实正射影像和三维地形按当前工程读取', async ({ page, baseURL }, info) => {
  await asBrowser(page, baseURL!, { project: 'water' })
  await page.goto('/projects/list')
  for (const [caseId, datum] of [['water', 'HKPD'], ['bridge', 'EGM2008'], ['energy', 'EGM2008']] as const) {
    const selected = projectIds[caseId]
    if (caseId !== 'water') await switchBrowserProject(page, caseId satisfies ProjectCase)
    const card = page.getByTestId('p01-current-project')
    await expect(card).toContainText(selected)
    for (const other of Object.values(projectIds).filter(id => id !== selected)) await expect(card).not.toContainText(other)
    const catalog = await accepted<Model<'FileMeta'>[]>(await page.request.get(new URL('/poc/v1/open/assets', baseURL!).href, {
      headers: { 'X-Project-Id': selected },
    }), 200)
    const modelAsset = { water: 'DISPLAY', bridge: 'BRIDGE-FBX', energy: 'BUILDINGS-FBX' }[caseId]
    expect(catalog.map(file => file.assetId)).toEqual(expect.arrayContaining([modelAsset, 'GIS-MAP', 'GIS-DEM']))
    await expect(page.getByTestId('p01-assets')).toHaveText(String(catalog.length))
    await card.getByRole('link', { name: '查看正射地图' }).click()
    const view = page.getByTestId('p17-geographic-view')
    await expect(view).toHaveAttribute('data-project', selected)
    await expect(view).toHaveAttribute('data-state', 'ready')
    await expect(page.getByTestId('p17-ortho-viewport').locator('image')).toHaveAttribute('href', /^blob:/)
    await expect(page.getByTestId('p17-geographic-footprints')).toHaveAttribute('d', /^M/)
    await page.screenshot({ path: info.outputPath(selected + '-orthophoto.png') })
    await page.getByTestId('p17-terrain-mode').click()
    await expect(view).toHaveAttribute('data-state', 'ready')
    await expect(view).toContainText(datum)
    await expect(page.getByTestId('p17-terrain-canvas')).toBeVisible({ timeout: 20000 })
    await page.screenshot({ path: info.outputPath(selected + '-terrain.png') })
    await page.goto('/projects/list')
  }
})

const northFrames = ['2026-11-16T08:15:00+08:00', '2026-11-16T08:30:00+08:00']
type Replay = operations['replayRun']['responses'][200]['content']['application/json']
const post = (client: APIRequestContext, path: string, data: unknown, key: string, clock?: string) =>
  client.post(`/poc/v1${path}`, { data, headers: { 'Idempotency-Key': key, ...(clock ? { 'X-Demo-Clock': clock } : {}) } })

test('Case 3 · Sha Tin gauges, regional and secondary simulation, evacuation evidence and dual-control publication', async ({ page, baseURL }) => {
  test.setTimeout(120_000)
  const fixed = await api(baseURL!)
  const drafter = await api(baseURL!, 'IS3_TEST_DRAFTER_FILE')
  const approver = await api(baseURL!, 'IS3_TEST_APPROVER_FILE')
  const worker = await api(baseURL!, 'IS3_TEST_WORKER_FILE')
  const terminal = await api(baseURL!, 'IS3_TEST_ADAPTER_FILE')
  const selfSigner = await api(baseURL!, 'IS3_TEST_SELF_SIGNER_FILE')
  try {
    const run = await accepted<Model<'RunState'>>(await fixed.get('/poc/v1/runs/R-W01'), 200)
    expect(run).toMatchObject({ compute: 'succeeded', ingest: 'ready', resultIds: ['RES-W01'] })
    const scene = await accepted<Model<'Scene'>>(await fixed.get('/poc/v1/scenes/SC-W/versions/1'), 200)
    expect(scene.gridVersion).toBe('G-W1')
    const sceneState = fixedEvidence('scene-state')
    expect(sceneState).toBe('published')
    const gauge = async (pointId: string) => accepted<Model<'Observation'>[]>(await fixed.get('/poc/v1/observations', {
      params: { pointId, from: '2026-11-16T08:00:00+08:00', to: northFrames[1] },
    }), 200)
    const observed = await gauge('PT-01')
    expect(observed.map(item => [item.rawValue, item.value, item.unit, item.quality])).toEqual(expect.arrayContaining([
      [120, 0.12, 'm', 'good'], [90, 0.09, 'm', 'late'], [null, null, 'm', 'missing'],
    ]))
    expect(observed).toHaveLength(3)
    expect(observed.some(item => Date.parse(item.sampledAt) === Date.parse(northFrames[1]))).toBe(false)
    expect(await gauge('PT-02')).toEqual([expect.objectContaining({ rawValue: 80, value: 0.08, unit: 'm', templateVersion: '1' })])

    await asBrowser(page, baseURL!, { role: 'operator' })
    await page.goto('/duty/triage')
    await page.getByTestId('p19-inspect').click()
    await expect(page.getByTestId('p19-frame-0815')).toContainText('3.340 m')
    await expect(page.getByTestId('p19-frame-0815')).toContainText('未越槛')
    await expect(page.getByTestId('p19-frame-0830')).toContainText('3.510 m')
    await expect(page.getByTestId('p19-frame-0830')).toContainText('0.110 m')
    await expect(page.getByTestId('p19-frame-0830')).toContainText('—')
    await page.goto('/iot/signal-lab')
    await page.getByTestId('p10-refresh').click()
    await expect(page.getByTestId('p10-chart').locator('canvas').first()).toBeVisible()
    const gap = page.getByTestId('p10-PT-01-08:30')
    await expect(gap).toHaveAttribute('data-state', 'missing')

    const missing = await accepted<Model<'RunState'>>(await post(
      fixed, '/runs', sampleRequest('secondary-missing'), 'S01-v1',
    ), 202)
    expect(missing).toMatchObject({ compute: 'needsInput', missing: expect.arrayContaining(['BOUND', 'ROOM']) })
    expect(missing.taskId ?? null).toBeNull()
    const child = await computeAndCollect(fixed, sampleRequest<Model<'RunRequest'>>('secondary-complete'), 'RES-S02', 'S02-v1')
    expect(child.runId).toBe('R-S02')
    const curve = await fixed.get('/poc/v1/assets/INSIDE/versions/1/content')
    expect(curve.status()).toBe(200)
    expect(await curve.json()).toMatchObject({ objectId: 'ENT-01', quantity: 'interiorDepth', frames: [[northFrames[0], 0], [northFrames[1], 0.025]] })

    await page.goto('/duty/plans')
    await page.getByTestId('p20-search').click()
    await expect(page.getByTestId('p20-plan')).toContainText('PLAN-TRAIN-01')
    await page.getByTestId('p20-route-beta').click()
    await expect(page.getByTestId('p20-map')).toHaveAttribute('data-route', 'beta')
    await expect(page.getByTestId('shatin-map')).toBeVisible()
    await page.getByTestId('p20-confirm-plan').click()
    await expect(page.getByTestId('p20-confirm-plan').getByRole('checkbox')).toBeChecked()
    await page.getByTestId('p20-opinion').fill('已核对北入口两帧水位、室内曲线及疏散路线。')
    await page.getByTestId('p20-create-draft').click()
    await expect(page.getByTestId('p20-draft-state')).toContainText('PUB-01')

    const pub = '/publications/PUB-01'
    const self = await accepted<Model<'Error'>>(await post(selfSigner, `${pub}/approve`, sampleRequest('approvePublication'), 'e2e-pub-self'), 403)
    expect(self).toMatchObject({ code: 'FORBIDDEN_SCOPE', message: expect.stringContaining('草拟人') })
    const approved = await accepted<Model<'PubState'>>(await post(approver, `${pub}/approve`, sampleRequest('approvePublication'), 'e2e-pub-approve'), 200)
    expect(approved.approval).toBe('approved')
    const expired = await accepted<Model<'Error'>>(await post(
      worker, `${pub}/dispatch`, sampleRequest('dispatchSimulated'), 'e2e-pub-expired', '2026-11-16T09:05:00+08:00',
    ), 422)
    expect(expired.code).toBe('EXPIRED')
    const dispatched = await accepted<Model<'PubState'>>(await post(worker, `${pub}/dispatch`, sampleRequest('dispatchSimulated'), 'e2e-pub-dispatched'), 200)
    expect(dispatched.delivery).toBe('awaitingEvidence')

    await page.goto('/scenes/quad-sync?publication=PUB-01&interior=RES-S02')
    const loadWallEvidence = page.getByTestId('p18-load-evidence')
    const wallReceipt = page.getByTestId('p18-receipt')
    await loadWallEvidence.click()
    await expect(wallReceipt).toBeVisible()
    await expect(wallReceipt).toContainText('等待终端证明')
    await expect(wallReceipt).not.toContainText(/已送达|已实显/)

    const delivered = await accepted<Model<'PubState'>>(await post(terminal, `${pub}/receipts`, sampleRequest('recordReceipt'), 'e2e-pub-delivered'), 200)
    expect(delivered.delivery).toBe('awaitingEvidence')
    const displayed = await accepted<Model<'PubState'>>(await post(terminal, `${pub}/receipts`, sampleRequest('receiptWithEvidence'), 'e2e-pub-displayed'), 200)
    expect(displayed.delivery).toBe('evidenced')
    await loadWallEvidence.click()
    await expect(wallReceipt).toContainText('沙箱终端已实显')

    const revoked = await accepted<Model<'PubState'>>(await post(approver, `${pub}/revoke`, sampleRequest('revokePublication'), 'e2e-pub-revoked'), 200)
    expect(revoked.approval).toBe('revoked')
    const receipts = fixedEvidence('publication-receipts')
    expect(receipts.split('\n')).toEqual(['ACK-01:delivered:', 'ACK-02:displayed:PROOF'])

    await asBrowser(page, baseURL!, { role: 'authorizer' })
    await page.goto('/duty/issuance?publication=PUB-01')
    await page.getByTestId('p21-version').fill('1')
    const readBack = page.waitForResponse(response => response.request().method() === 'GET'
      && new URL(response.url()).pathname === '/poc/v1/publications/PUB-01/versions/1/details')
    await page.getByTestId('p21-load').click()
    const detail = await readBack
    expect(detail.status()).toBe(200)
    expect(detail.headers()['cache-control']).toContain('no-store')
    await expect(page.getByTestId('p21-content')).toContainText('[route=beta]')
    await expect(page.getByTestId('p21-approval')).toHaveAttribute('data-state', 'revoked')
    await expect(page.getByTestId('p21-receipt-delivered')).toContainText('ACK-01')
    await expect(page.getByTestId('p21-receipt-displayed')).toContainText('PROOF v1')
  } finally {
    await Promise.all([fixed.dispose(), drafter.dispose(), approver.dispose(), worker.dispose(), terminal.dispose(), selfSigner.dispose()])
  }
})

test('Negative 1 · Configuration assistant receives 403 on a platform write', async ({ baseURL }) => {
  const assistant = await api(baseURL!, 'IS3_TEST_ASSISTANT_FILE')
  try {
    const writes = [
      ['/dictionaries', 'publishDictionary'],
      ['/blueprints/BP-01/commit', 'commitBlueprint'],
      ['/iot/twin-bindings:unify', 'unifyIotTwinBinding'],
    ] as const
    for (const [path, sample] of writes) {
      const denied = await accepted<Model<'Error'>>(await post(assistant, path, sampleRequest(sample), `e2e-assistant-${sample}`), 403)
      expect(denied.code).toBe('FORBIDDEN_SCOPE')
    }
  } finally { await assistant.dispose() }
})

test('Negative 2 · One corrupted result byte fails ingestion, then original bytes allow retry', async ({ baseURL }) => {
  const fixed = await api(baseURL!)
  const sampleRoot = requiredEnv('IS3_TEST_SAMPLES')
  expect(basename(sampleRoot)).toBe('samples')
  expect(basename(dirname(sampleRoot))).toMatch(/^\.is3-step12\.[a-zA-Z0-9]+$/)
  const file = join(sampleRoot, 'files', 'depth-0830.asc')
  const original = readFileSync(file)
  const changed = Buffer.from(original)
  changed[changed.length - 2] ^= 1
  try {
    await accepted<Model<'RunState'>>(await post(fixed, '/runs', sampleRequest('recompute'), 'W02-v1'), 202)
    await expect.poll(async () => {
      const run = await accepted<Model<'RunState'>>(await fixed.get('/poc/v1/runs/R-W02'), 200)
      return run.compute
    }, { timeout: 45_000 }).toBe('succeeded')
    writeFileSync(file, changed)
    const failed = await accepted<Model<'RunState'>>(await post(fixed, '/runs/R-W02/collect', { resultId: 'RES-W02' }, 'e2e-W02-tampered'), 200)
    expect(failed).toMatchObject({ compute: 'succeeded', ingest: 'failed', resultIds: [] })
    expect((await fixed.get('/poc/v1/results/RES-W02/manifest')).status()).toBe(404)
    writeFileSync(file, original)
    const ready = await accepted<Model<'RunState'>>(await post(fixed, '/runs/R-W02/collect', { resultId: 'RES-W02' }, 'e2e-W02-restored'), 200)
    expect(ready).toMatchObject({ compute: 'succeeded', ingest: 'ready', resultIds: ['RES-W02'] })
  } finally {
    writeFileSync(file, original)
    await fixed.dispose()
  }
})

test('Negative 3 · A repeated idempotency key rejects a different request body with 409', async ({ baseURL }) => {
  const fixed = await api(baseURL!)
  const event = { ...sampleRequest<Model<'Event'>>('createEvent'), eventId: 'E-SEC-IDEM' }
  try {
    const original = await accepted<Model<'Event'>>(await post(fixed, '/events', event, 'e2e-sec-idem'), 201)
    const conflict = await accepted<Model<'Error'>>(await post(fixed, '/events', { ...event, summary: '异文' }, 'e2e-sec-idem'), 409)
    expect(conflict.code).toBe('IDEMPOTENCY_CONFLICT')
    expect(await accepted<Model<'Event'>>(await post(fixed, '/events', event, 'e2e-sec-idem'), 201)).toEqual(original)
  } finally { await fixed.dispose() }
})

test('Negative 4 · Simulated time never enters real UTC audit timestamps', async ({ baseURL }) => {
  const fixed = await api(baseURL!)
  try {
    const event = { ...sampleRequest<Model<'Event'>>('createEvent'), eventId: 'E-SEC-UTC' }
    const now = Date.now()
    const created = await post(fixed, '/events', event, 'e2e-sec-utc', '2026-11-16T08:41:00+08:00')
    await accepted<Model<'Event'>>(created, 201)
    const recorded = fixedCompose(['exec', '-T', 'stub-data-pg', 'psql', '-U', 'is3', '-d', 'is3_poc', '-XqAt', '-c',
      "SELECT occurred_at FROM audit_event WHERE project_id='PRJ-SHATIN' AND business_ref='E-SEC-UTC' AND action='createEvent'"])
    expect(recorded).toMatch(/(?:Z|\+00(?::00)?)$/)
    const iso = recorded.replace(' ', 'T').replace(/\+00$/, 'Z')
    expect(Math.abs(Date.parse(iso) - now)).toBeLessThan(30_000)
    expect(Math.abs(Date.parse(created.headers().date) - now)).toBeLessThan(30_000)
  } finally { await fixed.dispose() }
})

test('Negative 5 · R-W01 and R-W02 replay histories persist after the platform container restarts', async ({ baseURL }) => {
  test.setTimeout(150_000)
  const fixed = await api(baseURL!)
  try {
    const playback = () => Promise.all(['R-W01', 'R-W02'].map(async runId =>
      accepted<Replay>(await fixed.get(`/poc/v1/runs/${runId}/replay`), 200)))
    const before = await playback()
    expect(before.map(item => item.manifestIds)).toEqual([['RES-W01'], ['RES-W02']])
    expect(before.map(item => item.run.snapshotId)).toEqual(['SNAP-W1', 'SNAP-W2'])
    fixedCompose(['restart', 'is3-base-api'])
    await waitApi(requiredEnv('IS3_E2E_API_URL'))
    expect(await playback()).toEqual(before)
  } finally { await fixed.dispose() }
})

test('三案例从原模型选测点、试采、真实关联且刷新回读', async ({ page, baseURL }, info) => {
  test.setTimeout(300_000)
  const errors: string[] = []
  page.on('pageerror', error => errors.push(error.message))
  await asBrowser(page, baseURL!, { role: 'iot_engineer', project: 'water' })
  await page.goto('/iot/twin-unify')
  const model = page.getByTestId('p09-geometry')
  const canvas = model.locator('canvas')
  const camera = model.locator('.fbx-canvas')
  const cameraDistance = (view: string) => {
    const values = view.split(',').map(Number)
    return Math.hypot(...values.slice(0, 3).map((position, axis) => position - values[axis + 3]))
  }
  const cases = [
    { project: 'water', asset: 'DISPLAY', pick: 'ENT-01', component: 'BIM-ENT-NORTH-01', point: 'PT-01', reading: '0.120 m', device: 'DEV-01', field: 'h' },
    { project: 'bridge', asset: 'BRIDGE-CRACK-FBX', pick: 'C01', component: 'C01', point: 'C01', reading: '0.14 mm', device: 'C_censor01', field: 'crack' },
    { project: 'energy', asset: 'BUILDINGS-FBX', pick: 'SPL_088', component: 'SPL_088', point: 'METER-SPL_088', reading: '423.39 kWh', device: 'SPL_088', field: 'electricity' },
  ] as const
  for (const entry of cases) {
    await test.step(`${entry.project} 模型、布点和持久化关联`, async () => {
      if (entry.project !== 'water') await switchBrowserProject(page, entry.project)
      await expect(model).toHaveAttribute('data-asset', entry.asset)
      await expect(model).toHaveAttribute('data-state', 'ready', { timeout: 50_000 })
      await expect(page.getByTestId('p09-component')).toHaveText('—')
      await expect(camera).toHaveAttribute('data-camera', /,/)
      const initial = (await camera.getAttribute('data-camera'))!
      const box = (await canvas.boundingBox())!
      const main = (await page.getByRole('main').boundingBox())!
      expect(box.height / main.height).toBeGreaterThan(.82)
      await page.mouse.move(box.x + box.width * .48, box.y + box.height * .63)
      await page.mouse.down()
      await page.mouse.move(box.x + box.width * .55, box.y + box.height * .67, { steps: 7 })
      await page.mouse.up()
      await expect(camera).not.toHaveAttribute('data-camera', initial)
      const rotated = (await camera.getAttribute('data-camera'))!
      expect(rotated.split(',').slice(3)).toEqual(initial.split(',').slice(3))
      await page.mouse.wheel(0, -140)
      await expect(camera).not.toHaveAttribute('data-camera', rotated)
      const zoomed = (await camera.getAttribute('data-camera'))!
      expect(cameraDistance(zoomed)).toBeLessThan(cameraDistance(rotated))
      await page.mouse.down({ button: 'right' })
      await page.mouse.move(box.x + box.width * .6, box.y + box.height * .65, { steps: 5 })
      await page.mouse.up({ button: 'right' })
      await expect(camera).not.toHaveAttribute('data-camera', zoomed)
      const panned = (await camera.getAttribute('data-camera'))!
      expect(panned.split(',').slice(3)).not.toEqual(zoomed.split(',').slice(3))
      expect(cameraDistance(panned)).toBeCloseTo(cameraDistance(zoomed), 3)
      await model.getByRole('button', { name: '重置视点', exact: true }).click()
      await expect(camera).toHaveAttribute('data-camera', initial)

      await page.getByTestId('p09-geometry-point-' + entry.pick).click()
      await expect(page.getByTestId('p09-component')).toHaveText(entry.component)
      await page.getByTestId('p09-preview').click()
      await expect(page.getByTestId('p09-value')).toContainText(entry.reading)
      const submit = page.getByTestId('p09-submit')
      if (entry.project === 'water') {
        await expect(submit).toBeDisabled()
        const place = page.getByTestId('p09-place')
        await expect(place).toBeEnabled()
        await place.click()
        const focus = await model.getByTestId('model-focus').boundingBox()
        expect(focus, '北入口构件聚焦位置').not.toBeNull()
        const center = [focus!.x + focus!.width / 2, focus!.y + focus!.height / 2]
        for (const [dx, dy] of [[0, 0], [0, 10], [0, -10], [10, 0], [-10, 0]]) {
          await page.mouse.click(center[0] + dx, center[1] + dy)
          if (await submit.isEnabled()) break
        }
      }
      await expect(page.getByTestId('p09-component')).toHaveText(entry.component)
      await expect(submit).toBeEnabled()
      const [submitted] = await Promise.all([
        page.waitForResponse(response => response.url().endsWith('/iot/twin-bindings:unify') && response.request().method() === 'POST'),
        submit.click(),
      ])
      expect(submitted.status()).toBe(200)
      await expect(page.getByTestId('p09-result')).toContainText('已生效')
      await expect(page.getByTestId('p09-result')).toContainText('"device_id": "' + entry.device + '"')
      await page.screenshot({ path: info.outputPath(projectIds[entry.project] + '-测点关联.png') })
      const expectedId = ['UNI', entry.point, entry.device, entry.field].join('-')
      await page.reload()
      await expect(page.getByTestId('p09-component')).toHaveText(entry.component)
      await expect(page.getByTestId('p09-result')).toContainText(expectedId)
      const saved = await accepted<Model<'IotTwinWorkspace'>>(await page.request.get('/poc/v1/iot/twin-bindings'), 200)
      expect(saved.bindings).toEqual([expect.objectContaining({ bindingId: expectedId,
        pointId: entry.point, bimElementId: entry.component, status: 'active' })])
      const marker = saved.bindings[0]!.markerCoord
      expect(marker.placement).toMatchObject({ method: entry.project === 'water' ? 'model-surface' : 'configured-anchor',
        configurationVersion: expect.any(String),
        asset: { assetId: entry.asset, version: '1' } })
      expect(marker.crs).toBe(entry.asset + ':v1/XYZ')
      expect([marker.e, marker.n, marker.u].every(Number.isFinite)).toBe(true)

      await page.goto('/space/models')
      const registration = page.getByTestId('p02-viewport')
      await expect(registration).toHaveAttribute('data-state', 'ready', { timeout: 50_000 })
      await expect(registration).toHaveAttribute('data-asset', entry.project === 'energy' ? 'BUILDINGS-FBX' : 'DISPLAY')
      const view = (await registration.locator('canvas').boundingBox())!
      expect(view.height / main.height).toBeGreaterThan(.8)
      await page.goto('/iot/twin-unify')
    }, { timeout: 95_000 })
  }
  expect(errors).toEqual([])
})

