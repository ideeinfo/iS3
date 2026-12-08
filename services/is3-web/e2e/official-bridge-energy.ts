import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { strFromU8, unzipSync } from 'fflate'
import type { operations } from '../src/generated/platform.openapi'
import type { ProjectSetup } from '../src/stores/projectSetup'
import { accepted, api, asBrowser, computeAndCollect, ensureEvent, fixedEvidence, fixtureSetup, projectIds, requiredEnv, sampleRequest, trialVehicle, waitApi, type Model } from './official-runtime'

const BRIDGE_DIR = '01_桥梁监测官方案例'
const BUILDING_DIR = '02_建筑能耗官方案例'
const FBX_HEADER = 'Kaydara FBX Binary  \0\x1a\0'

type BridgePoint = { monCode: string; deviceCode: string; initCrackMm: number; expectedAlarm: 'High' | 'Normal' }
type Building = { buildingId: string; name: string; areaM2: number; elec2023Kwh: number; intensity: number; expectedColor: string }
type OfficialManifest = {
  cases: {
    case1_bridge: { points: BridgePoint[] }
    case2_building_energy: { buildings2023Check: Building[]; spatialReference: string }
  }
}
type Frame = {
  case: 'bridge' | 'building'; seq: number
  payload: Record<string, string | number>[]
}
type Workbook = { headers: { rowNo: number; label: string }[]; rows: { rowNo: number; values: Record<string, string> }[] }

function officialManifest(): OfficialManifest['cases'] {
  return JSON.parse(readFileSync(join(requiredEnv('IS3_E2E_OFFICIAL_CASE_ROOT'), 'DATASET_MANIFEST.json'), 'utf8')).cases
}

function hash(bytes: Uint8Array) {
  return createHash('sha256').update(bytes).digest('hex')
}

async function officialAsset(client: APIRequestContext, assetId: string, directory: string, name: string) {
  const expected = readFileSync(join(requiredEnv('IS3_E2E_OFFICIAL_CASE_ROOT'), directory, name))
  const registered = await accepted<Model<'FileMeta'>[]>(await client.get('/poc/v1/open/assets', { params: { assetId } }), 200)
  const metadata = registered.find(item => item.assetId === assetId && item.version === '1')
  expect(metadata).toMatchObject({ assetId, version: '1', byteSize: expected.byteLength, sha256: hash(expected) })
  const response = await client.get(`/poc/v1/assets/${assetId}/versions/1/content`, { timeout: 60_000 })
  expect(response.status(), `${assetId} content`).toBe(200)
  const body = await response.body()
  expect(body.byteLength).toBe(expected.byteLength)
  expect(hash(body)).toBe(hash(expected))
  return body
}

async function workbook(page: Page, body: Buffer): Promise<Workbook> {
  const parts = unzipSync(body, { filter: entry => ['xl/worksheets/sheet1.xml', 'xl/sharedStrings.xml'].includes(entry.name) })
  return page.evaluate(({ xml, stringsXml }) => {
    const parser = new DOMParser()
    const parse = (value: string) => parser.parseFromString(value, 'application/xml')
    const text = (element: Element) => Array.from(element.getElementsByTagNameNS('*', 't'), node => node.textContent).join('')
    const strings = stringsXml ? Array.from(parse(stringsXml).getElementsByTagNameNS('*', 'si'), text) : []
    const cells = Array.from(parse(xml).getElementsByTagNameNS('*', 'row'), row => {
      const rowNo = Number(row.getAttribute('r'))
      return { rowNo, columns: Object.fromEntries(Array.from(row.getElementsByTagNameNS('*', 'c'), cell => {
        const col = cell.getAttribute('r')?.replace(/\d+/g, '') ?? ''
        const value = cell.getElementsByTagNameNS('*', 'v')[0]?.textContent ?? ''
        const type = cell.getAttribute('t')
        return [col, type === 's' && value !== '' ? strings[Number(value)] : type === 'inlineStr' ? text(cell) : value]
      })) }
    })
    const columns = Object.entries(cells.find(row => row.rowNo === 1)?.columns ?? {}).filter(([col, name]) => col !== 'A' && name)
    return {
      headers: cells.filter(row => row.rowNo <= 5).map(row => ({ rowNo: row.rowNo, label: row.columns.A })),
      rows: cells.filter(row => row.rowNo >= 6 && columns.some(([col]) => row.columns[col]))
        .map(row => ({ rowNo: row.rowNo, values: Object.fromEntries(columns.map(([col, name]) => [name, row.columns[col] ?? ''])) })),
    }
  }, { xml: strFromU8(parts['xl/worksheets/sheet1.xml']), stringsXml: parts['xl/sharedStrings.xml'] ? strFromU8(parts['xl/sharedStrings.xml']) : '' })
}

function finiteStream(caseId: Frame['case']): Frame[] {
  const frames = readFileSync(requiredEnv('IS3_E2E_STREAM_FILE'), 'utf8').trim().split(/\r?\n/u)
    .map(line => JSON.parse(line) as Frame)
    .filter(frame => frame.case === caseId)
  expect(frames.map(frame => frame.seq)).toEqual([1, 2, 3, 4])
  return frames
}

async function ingest(client: APIRequestContext, productId: string, template: Model<'Template'>,
                      bindings: Model<'Binding'>[], frames: Model<'Raw'>[][]) {
  for (const group of frames) expect(group).toHaveLength(bindings.length)
  const preview = await accepted<{ previewId: string; samples: Model<'Observation'>[] }>(await client.post('/poc/v1/iot/previews', {
    data: { product: { productId, version: '1' }, bindings, messages: frames[0] },
  }), 200)
  expect(preview.samples.map(sample => sample.pointId).sort()).toEqual(bindings.map(binding => binding.pointId).sort())
  const activation = await accepted<{ templateId: string; version: string; count: number }>(await client.post('/poc/v1/iot/bindings', {
    data: { previewId: preview.previewId }, headers: { 'Idempotency-Key': `official-${template.templateId}-${preview.previewId}` },
  }), 201)
  expect(activation).toEqual({ templateId: template.templateId, version: template.version, count: bindings.length })
  for (const group of frames) {
    for (const message of group) {
      const reply = await accepted<{ pointId: string; outcome: string }>(await client.post('/poc/v1/iot/telemetry-replays', { data: message }), 200)
      const binding = bindings.find(item => item.deviceId === message.deviceId && item.channel === message.channel)
      expect(reply.pointId).toBe(binding?.pointId)
      expect(['stored', 'duplicate']).toContain(reply.outcome)
    }
  }
  for (const binding of bindings) {
    const observations = await accepted<Model<'Observation'>[]>(await client.get('/poc/v1/observations', { params: {
      pointId: binding.pointId, from: '2026-11-16T08:00:00+08:00', to: '2026-11-16T08:15:00+08:00',
    } }), 200)
    expect(observations.map(item => item.value)).toEqual(frames.map(group => group.find(frame => frame.deviceId === binding.deviceId)?.payload[template.field]))
    expect(observations.map(item => item.unit)).toEqual(frames.map(() => template.targetUnit))
    expect(observations.map(item => new Date(item.sampledAt).getTime())).toEqual(
      frames.map(group => new Date(group.find(frame => frame.deviceId === binding.deviceId)?.sampledAt ?? '').getTime()),
    )
  }
}

function templateFor(templateId: string, field: string, unit: string): Model<'Template'> {
  return { templateId, version: '1', field, sourceUnit: unit, targetUnit: unit, factor: 1, offset: 0, timeField: 'sampledAt' }
}

async function bridgeStream(client: APIRequestContext, points: BridgePoint[]) {
  const bindings = points.map(point => ({ deviceId: point.deviceCode, channel: 'crack', pointId: point.monCode }))
  const frames = finiteStream('bridge').map(frame => frame.payload.map(item => ({
    deviceId: String(item.deviceCode), channel: 'crack', seq: frame.seq, sampledAt: String(item.time).replace(' ', 'T') + '+08:00',
    payload: { crackWidth: Number(item.crackWidth) },
  })))
  expect(frames[0].map(item => item.payload.crackWidth)).toEqual(points.map(point => point.initCrackMm))
  await ingest(client, 'PROD-BRIDGE-CRACK', templateFor('CRACK-MM', 'crackWidth', 'mm'), bindings, frames)
}

async function buildingStream(client: APIRequestContext, buildings: Building[]) {
  const rows: Model<'ObjectRow'>[] = buildings.map((building, index) => ({
    rowNo: index + 2, objectId: `METER-${building.buildingId}`, parentId: building.buildingId, kind: 'point',
    name: `${building.name}电表`,
  }))
  const preview = await accepted<Model<'Preview'>>(await client.post('/poc/v1/imports/preview', { data: { rows } }), 200)
  expect(preview.items.map(item => item.rowNo)).toEqual(rows.map(row => row.rowNo))
  for (const item of preview.items) expect(['ready', 'unchanged']).toContain(item.status)
  const committed = await accepted<{ objectIds: string[] }>(await client.post(`/poc/v1/imports/${preview.previewId}/commit`, {
    data: { approvedRows: rows.map(row => row.rowNo) },
    headers: { 'Idempotency-Key': `official-energy-meters-${preview.previewId}` },
  }), 201)
  expect(committed.objectIds.sort()).toEqual(rows.map(row => row.objectId).sort())
  const bindings = rows.map(row => ({ deviceId: row.parentId, pointId: row.objectId, channel: 'electricity' }))
  const frames = finiteStream('building').map(frame => frame.payload.map(item => ({
    deviceId: String(item.building_id), channel: 'electricity', seq: frame.seq, sampledAt: String(item.sampled_at),
    payload: { realtime_electricity: Number(item.realtime_electricity) },
  })))
  await ingest(client, 'PROD-CAMPUS-ENERGY', templateFor('ENERGY-KWH', 'realtime_electricity', 'kWh'), bindings, frames)
}

async function verifyVehicle(page: Page, fixed: APIRequestContext, fixedUrl: string) {
  const vehicleUrl = requiredEnv('IS3_TEST_VEHICLE_URL')
  const credential = 'IS3_TEST_VEHICLE_FILE'
  const bridge = sampleRequest<Model<'RunRequest'>>('bridge')
  const event: Model<'Event'> = { ...sampleRequest<Model<'Event'>>('createEvent'),
    eventId: bridge.eventId, objectId: 'BRG-01', summary: '桥梁结构监测' }
  const vehiclePage = await page.context().browser()!.newPage()
  let vehicle: APIRequestContext | undefined
  try {
    trialVehicle('vehicle-start')
    await asBrowser(vehiclePage, vehicleUrl, { role: 'operator', project: 'bridge' })
    vehicle = await api(vehicleUrl, credential)
    await ensureEvent(vehicle, event)
    await computeAndCollect(vehicle, bridge, 'RES-B01', 'B01-v1')
    let vehicleData: Buffer | undefined
    expect((await fixed.get('/poc/v1/objects', { timeout: 5000 })).status(), 'Fixed API before the offline interval').toBe(200)
    try {
      fixedEvidence('fixed-api-stop')
      await expect.poll(async () => {
        try {
          const response = await fixed.get('/poc/v1/objects', { timeout: 3000 })
          return [502, 503, 504].includes(response.status())
        } catch { return true }
      }, { timeout: 20_000 }).toBe(true)
      await vehiclePage.goto(new URL('/sites/vehicle-sync?apparatus=2-2', vehicleUrl).href)
      await expect(vehiclePage.getByTestId('site-status')).toContainText('车载端')
      await vehiclePage.getByTestId('p22-local-result').fill('RES-B01')
      await vehiclePage.getByTestId('p22-vehicle-read').click()
      const values = vehiclePage.getByTestId('p22-local-values')
      await expect(values).toContainText('2.00 mm')
      await expect(values).toContainText('3.20 mm')
      const localFile = await vehicle.get('/poc/v1/assets/BRIDGE/versions/1/content')
      expect(localFile.status()).toBe(200)
      vehicleData = await localFile.body()
      const expected = sampleRequest<Model<'Sync'>>('syncSelected').files[0]
      expect(vehicleData.byteLength).toBe(expected.byteSize)
      expect(hash(vehicleData)).toBe(expected.sha256)
    } finally {
      fixedEvidence('fixed-api-start')
      await waitApi(requiredEnv('IS3_E2E_API_URL'))
      await expect.poll(async () => {
        try { return (await fixed.get('/poc/v1/objects', { timeout: 3000 })).ok() } catch { return false }
      }, { timeout: 40_000 }).toBe(true)
    }
    await asBrowser(page, fixedUrl, { role: 'operator', project: 'bridge' })
    await page.goto(new URL('/sites/vehicle-sync', fixedUrl).href)
    await expect(page.getByTestId('site-status')).toContainText('固定端')
    await page.getByTestId('p22-prepare').click()
    await expect(page.getByTestId('p22-package')).toContainText('OFF-01')
    await expect(page.getByTestId('p22-package')).toContainText('BRIDGE v1')
    const declaration = page.waitForResponse(res => res.request().method() === 'POST' && new URL(res.url()).pathname === '/poc/v1/offline/imports')
    await page.getByTestId('p22-declare').click()
    const declared = await declaration
    const before = await accepted<Model<'SyncState'>>(declared, 202)
    expect(before).toEqual({ batchId: 'SYNC-01', state: 'waitingFiles', verifiedFiles: 0, missing: [{ assetId: 'BRIDGE', version: '1' }] })
    const declaredBody = declared.request().postDataJSON() as Model<'Sync'>
    const replayKey = declared.request().headers()['idempotency-key']
    expect(replayKey).toBeTruthy()
    if (!vehicleData) throw new Error('The vehicle did not return its registered BRIDGE result bytes')
    await page.getByTestId('p22-file').setInputFiles({
      name: 'bridge-values.json', mimeType: 'application/json', buffer: vehicleData,
    })
    await expect(page.locator('[data-sha-matches=true]')).toBeVisible()
    const [uploaded] = await Promise.all([
      page.waitForResponse(response => response.request().method() === 'PUT'
        && new URL(response.url()).pathname === '/poc/v1/offline/imports/SYNC-01/files/BRIDGE/versions/1'),
      page.getByTestId('p22-upload').click(),
    ])
    expect(await accepted<Model<'SyncState'>>(uploaded, 200))
      .toEqual({ batchId: 'SYNC-01', state: 'accepted', verifiedFiles: 1, missing: [] })
    await expect(page.getByTestId('p22-batch')).toHaveAttribute('data-state', 'accepted')
    await page.getByTestId('p22-status').click()
    await expect(page.getByTestId('p22-batch')).toHaveAttribute('data-state', 'accepted')
    const after = await accepted<Model<'SyncState'>>(await fixed.get('/poc/v1/offline/imports/SYNC-01'), 200)
    expect(after).toEqual({ batchId: 'SYNC-01', state: 'accepted', verifiedFiles: 1, missing: [] })
    const repeated = await accepted<Model<'SyncState'>>(await fixed.post('/poc/v1/offline/imports', {
      data: declaredBody, headers: { 'Idempotency-Key': replayKey },
    }), 202)
    expect(repeated).toEqual(before)
    const changed = structuredClone(declaredBody)
    changed.files[0].sha256 = 'f'.repeat(64)
    const conflict = await accepted<Model<'Error'>>(await fixed.post('/poc/v1/offline/imports', {
      data: changed, headers: { 'Idempotency-Key': replayKey },
    }), 409)
    expect(conflict.code).toBe('IDEMPOTENCY_CONFLICT')
    const synchronized = await accepted<Model<'RunState'>>(await fixed.get('/poc/v1/runs/CAR-R-B01'), 200)
    expect(synchronized.resultIds).toContain('CAR-RES-B01')
    const origin = fixedEvidence('bridge-origin')
    expect(origin).toBe('CAR-01')
  } finally {
    try { await vehicle?.dispose(); await vehiclePage.close() } finally { trialVehicle('vehicle-stop') }
  }
}

export function registerBridgeAndEnergyCases() {
  test('Case 1 verifies official bridge inputs, crack observations, FEM, and offline vehicle sync', async ({ page, baseURL }) => {
    test.setTimeout(240_000)
    const fixedUrl = baseURL ?? requiredEnv('IS3_WEB_URL')
    const client = await api(fixedUrl, 'IS3_TEST_BRIDGE_SESSION_FILE')
    await asBrowser(page, fixedUrl, { project: 'bridge' })
    try {
      await page.goto('/projects/list')
      const official = officialManifest().case1_bridge
      const bridge = await officialAsset(client, 'BRIDGE-FBX', BRIDGE_DIR, '桥梁.fbx')
      expect(bridge.subarray(0, FBX_HEADER.length).toString('ascii')).toBe(FBX_HEADER)
      const gauges = await officialAsset(client, 'BRIDGE-CRACK-FBX', BRIDGE_DIR, '裂缝监测点.FBX')
      expect(gauges.subarray(0, FBX_HEADER.length).toString('ascii')).toBe(FBX_HEADER)
      const points = await workbook(page, await officialAsset(client, 'BRIDGE-CRACK-XLSX', BRIDGE_DIR, '裂缝监测点数据表.xlsx'))
      expect(points.headers.map(row => row.rowNo)).toEqual([1, 2, 3, 4, 5])
      expect(points.headers.map(row => row.label)).toEqual(['属性编码', '属性名', '属性类型', '属性单位', '属性样例数据'])
      expect(points.rows.map(row => [row.rowNo, row.values.monCode, row.values.deviceCode])).toEqual(
        official.points.map((point, index) => [index + 6, point.monCode, point.deviceCode]),
      )
      await bridgeStream(client, official.points)
      await page.goto('/iot/signal-lab')
      await page.getByTestId('p10-to').fill('2026-11-16T08:00:00+08:00')
      await page.getByTestId('p10-refresh').click()
      for (const point of official.points) {
        const card = page.getByTestId(`p10-point-${point.monCode}`)
        await expect(card).toContainText(`${point.initCrackMm.toFixed(2)} mm`)
        await expect(card).toHaveAttribute('data-alarm', String(point.expectedAlarm === 'High'))
        await expect(page.getByTestId(`p10-${point.monCode}-08:00`)).toHaveAttribute('data-state', 'observed')
      }
      await page.getByTestId('p10-to').fill('2026-11-16T08:15:00+08:00')
      await page.getByTestId('p10-refresh').click()
      await expect(page.getByTestId('p10-chart').locator('canvas')).toBeVisible({ timeout: 20_000 })
      await expect(page.getByRole('img', { name: '去均值后的频谱' }).locator('canvas')).toBeVisible()
      await expect(page.getByTestId('p10-point-C04')).toHaveAttribute('data-alarm', 'false')
      const crackEvent: Model<'Event'> = { ...sampleRequest<Model<'Event'>>('createEvent'),
        eventId: 'E-CRACK-01', objectId: 'BRG-01', summary: '桥梁裂缝模拟' }
      await ensureEvent(client, crackEvent)
      await computeAndCollect(client, {
        runId: 'R-CRACK-01', eventId: crackEvent.eventId, serviceId: 'ALGO-BRIDGE-CRACK', serviceVersion: 'mock.1',
        objectId: 'BRG-01', scenarioStart: '2026-11-16T08:00:00+08:00', snapshotId: 'SNAP-CRACK-01', inputs: [],
      }, 'RES-CRACK-01', 'CRACK-01-v1')
      await page.goto('/scenes/cockpit')
      await page.getByTestId('p17-load-results').click()
      const viewport = page.locator('[data-testid="p17-fbx"][data-asset="BRIDGE-CRACK-FBX"][data-base-asset="BRIDGE-FBX"]')
      await expect(viewport).toHaveAttribute('data-state', 'ready', { timeout: 45_000 })
      await expect(viewport.locator('canvas')).toBeVisible()
      const structural = sampleRequest<Model<'RunRequest'>>('bridge')
      const structuralEvent: Model<'Event'> = { ...crackEvent, eventId: structural.eventId, summary: '桥梁结构监测' }
      await ensureEvent(client, structuralEvent)
      await computeAndCollect(client, structural, 'RES-B01', 'B01-fixed-v1')
      await computeAndCollect(client, { ...structural, runId: 'R-B02', snapshotId: 'SNAP-B2',
        parentRunId: structural.runId, relation: 'recompute' }, 'RES-B02', 'B02-fixed-v1')
      const replay = async (id: string) => accepted<operations['replayRun']['responses'][200]['content']['application/json']>(await client.get(`/poc/v1/runs/${id}/replay`), 200)
      expect((await replay('R-B01')).manifestIds).toEqual(['RES-B01'])
      expect((await replay('R-B02')).manifestIds).toEqual(['RES-B02'])
      await page.goto('/tasks/fem-compare')
      await page.getByTestId('fem-sample').click()
      await expect(page.getByTestId('fem-displacement')).toContainText('2.00 mm', { timeout: 45_000 })
      await expect(page.getByTestId('fem-displacement')).toContainText('3.20 mm')
      await expect(page.getByTestId('fem-displacement')).toContainText('0.0020 m')
      await expect(page.getByTestId('fem-displacement')).toContainText('0.0032 m')
      await verifyVehicle(page, client, fixedUrl)
    } finally { await client.dispose() }
  })

  test('Case 2 verifies official energy workbooks, intake, computed intensity and source-model colors', async ({ page, baseURL }) => {
    test.setTimeout(150_000)
    const fixedUrl = baseURL ?? requiredEnv('IS3_WEB_URL')
    const client = await api(fixedUrl, 'IS3_TEST_ENERGY_SESSION_FILE')
    await asBrowser(page, fixedUrl, { project: 'energy' })
    try {
      await page.goto('/projects/list')
      const official = officialManifest().case2_building_energy
      const [latitude, longitude] = official.spatialReference.replace('ENU:', '').split(',')
      await expect(page.getByTestId('p01-origin')).toContainText(`${Number(longitude).toFixed(4)}° E · ${Number(latitude).toFixed(4)}° N`)
      const fbx = await officialAsset(client, 'BUILDINGS-FBX', BUILDING_DIR, '四平路建筑.FBX')
      expect(fbx.subarray(0, FBX_HEADER.length).toString('ascii')).toBe(FBX_HEADER)
      const master = await workbook(page, await officialAsset(client, 'BUILDINGS-XLSX', BUILDING_DIR, '建筑数据.xlsx'))
      const annual = await workbook(page, await officialAsset(client, 'BUILDINGS-ANNUAL-XLSX', BUILDING_DIR, '建筑年度电量数据.xlsx'))
      for (const sheet of [master, annual]) {
        expect(sheet.headers.map(row => row.rowNo)).toEqual([1, 2, 3, 4, 5])
        expect(sheet.rows[0].rowNo).toBe(6)
      }
      expect(master.rows.map(row => row.values.building_id)).toEqual(official.buildings2023Check.map(building => building.buildingId))
      for (const building of official.buildings2023Check) {
        const row = master.rows.find(record => record.values.building_id === building.buildingId)
        expect(row?.values.building_name).toBe(building.name)
        const metered = annual.rows.filter(record => record.values.building_id === building.buildingId)
        expect(metered.map(record => record.values.year).sort()).toEqual(['2021', '2022', '2023'])
        const area = Number(row?.values.building_area)
        const energy = Number(metered.find(record => record.values.year === '2023')?.values.year_electricity)
        expect(area).toBe(building.areaM2)
        expect(energy).toBe(building.elec2023Kwh)
        expect(energy / area).toBeCloseTo(building.intensity, 1)
      }
      await buildingStream(client, official.buildings2023Check)
      const event: Model<'Event'> = { ...sampleRequest<Model<'Event'>>('createEvent'),
        eventId: 'E-ENERGY-01', objectId: 'AREA-SPL', summary: '四平路建筑能耗模拟' }
      await ensureEvent(client, event)
      await computeAndCollect(client, {
        runId: 'R-ENERGY-01', eventId: event.eventId, serviceId: 'ALGO-BLDG-ENERGY', serviceVersion: 'mock.1',
        objectId: 'AREA-SPL', scenarioStart: '2026-11-16T08:00:00+08:00', snapshotId: 'SNAP-ENERGY-01', inputs: [],
      }, 'RES-ENERGY-01', 'ENERGY-01-v1')
      await page.goto('/tasks/edge-monitor')
      await page.getByTestId('edge-load').click()
      const profile = (fixtureSetup(projectIds.energy) as ProjectSetup).profile
      const metric = profile.resultBindings?.find(binding => binding.resultId === 'RES-ENERGY-01') ?? profile.resultBinding
      expect(metric).toMatchObject({ resultId: 'RES-ENERGY-01', decimals: expect.any(Number) })
      const intensities = official.buildings2023Check.map(building => building.intensity)
      const format = (intensity: number) => `${intensity.toFixed(metric?.decimals)} kWh/m2`
      await expect(page.getByTestId('edge-indicators')).toContainText(format(Math.max(...intensities)))
      const samples = page.getByTestId('edge-readings')
      for (const building of official.buildings2023Check) {
        const reading = samples.locator('.suite-tag').filter({ hasText: `${building.buildingId} ·` })
        await expect(reading).toContainText(format(building.intensity))
      }
      await expect(samples).not.toContainText('08:30')
      await page.goto('/scenes/cockpit')
      await page.getByTestId('p17-load-results').click()
      const model = page.getByTestId('p17-fbx').filter({ has: page.locator('canvas') })
      await expect(model).toHaveAttribute('data-asset', 'BUILDINGS-FBX', { timeout: 30_000 })
      await expect(model).toHaveAttribute('data-state', 'ready')
      for (const building of official.buildings2023Check) {
        const button = page.getByTestId(`p17-building-${building.buildingId}`)
        await expect(button).toHaveAttribute('data-rgb', building.expectedColor)
        await button.click()
        await expect(page.getByTestId('p17-details')).toContainText(building.buildingId)
        await expect(page.getByTestId('p17-details')).toContainText(building.intensity.toFixed(1))
        await expect(model).toHaveAttribute('data-selected', building.buildingId)
      }
    } finally { await client.dispose() }
  })
}
