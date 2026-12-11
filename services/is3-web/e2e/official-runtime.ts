import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import { expect, request, type APIRequestContext, type APIResponse, type BrowserContext, type Page } from '@playwright/test'
import type { components } from '../src/generated/platform.openapi'
import { zhCN } from '../src/locales/zh-CN'
import { enUS } from '../src/locales/en-US'

export type Model<Name extends keyof components['schemas']> = components['schemas'][Name]
export const scenarioClock = '2026-11-16T08:36:00+08:00'
export const projectIds = { water: 'PRJ-SHATIN', bridge: 'PRJ-BRIDGE', energy: 'PRJ-SIPING' } as const
export function pointPageFixture(objects: { objectId:string; kind:string; name:string; parentId?:string|null }[]) {
  const names=new Map(objects.map(o=>[o.objectId,o.name]))
  const items=objects.filter(o=>['point','monitor_point'].includes(o.kind)).map(o=>({
    objectId:o.objectId,name:o.name,parentId:o.parentId ?? undefined,parentName:names.get(o.parentId ?? ''),
    category:names.get(o.parentId ?? '') ?? '未分类',
  }))
  return {items,total:items.length,categories:[...new Set(items.map(o=>o.category))]}
}
export type ProjectCase = keyof typeof projectIds
export type Role = Model<'AuthSession'>['role']
type Site = Model<'AuthSession'>['siteMode']
type Locale = 'zh-CN' | 'en-US'
type Theme = 'dark' | 'light'

export const accounts: Record<Role, string> = {
  project_admin: 'wd.zhang@tongji.edu.cn',
  iot_engineer: 'qian.iot@is3.test',
  operator: 'chen.duty@is3.test',
  authorizer: 'wang.authorizer@is3.test',
  viewer: 'lu.viewer@is3.test',
}

const projectFixtures = [
  ['water', '香港沙田防洪示范项目', 'Hong Kong Sha Tin Flood Protection Demonstration', 114.1917, 22.3819, 5],
  ['bridge', '城市桥梁结构健康监测项目', 'Urban Bridge Structural Health Monitoring', 121.5, 31.28, null],
  ['energy', '同济四平路校区建筑能耗项目', 'Tongji Siping Campus Building Energy', 121.4956, 31.2854, null],
] as const
export const projects: Model<'ProjectSummary'>[] = projectFixtures.map(([caseId, name, nameEn, originLon, originLat, cellSizeM]) => ({
  projectId: projectIds[caseId], caseId, name, nameEn,
  spatial: { originLon, originLat, localCrs: 'ENU', verticalDatum: 'local', cellSizeM, defaultView: {} },
}))

interface BrowserSessionOptions {
  role?: Role
  account?: Role
  username?: string
  password?: string
  project?: ProjectCase
  projectId?: string
  clock?: string | null
  theme?: Theme
  locale?: Locale
}

export function requiredEnv(name: string): string {
  const value = process.env[name]
  if (!value) throw new Error(`Missing acceptance setting: ${name}`)
  return value
}

function session(name: string) {
  return readFileSync(requiredEnv(name), 'utf8').trim()
}

export function api(origin: string, credentialVariable = 'IS3_TEST_SESSION_FILE') {
  return request.newContext({
    baseURL: origin,
    maxRedirects: 0,
    extraHTTPHeaders: { Authorization: `Bearer ${session(credentialVariable)}`, 'X-Demo-Clock': scenarioClock },
  })
}

export async function asBrowser(page: Page, entryUrl: string, options: BrowserSessionOptions = {}) {
  const { role = 'project_admin', account = role, project = 'water' } = options
  const formal = !options.project && !options.username && account === 'project_admin'
    ? process.env.IS3_E2E_ADMIN_USERNAME : undefined
  const username = formal ?? options.username ?? accounts[account]
  const password = options.password ?? requiredEnv(formal ? 'IS3_E2E_ADMIN_PASSWORD' : 'IS3_AUTH_SEED_PASSWORD')
  const projectId = options.projectId ?? (formal ? process.env.IS3_E2E_ADMIN_PROJECT : projectIds[project])
  const origin = new URL(entryUrl).origin
  const session = await accepted<Model<'AuthSession'>>(await page.request.post(
    `${origin}${formal || options.password ? '/api/v1' : '/poc/v1'}/auth/login`, {
    data: { mode: 'password', username, password, projectId, role },
  }), 200)
  if (formal) expect(session.isPlatformAdmin).toBe(true)
  else expect(session.username === username).toBe(true)
  expect(session).toMatchObject({ role, ...(projectId ? { projectId } : {}) })
  await setPreferences(page, options, origin)
  return session
}

async function setPreferences(page: Page | BrowserContext, options: BrowserSessionOptions, origin?: string) {
  await page.addInitScript(({ origin, clock, locale, theme }) => {
    if (window.top !== window || (origin && location.origin !== origin)) return
    if (clock !== null && !sessionStorage.getItem('is3.demo-clock')) sessionStorage.setItem('is3.demo-clock', clock)
    if (!localStorage.getItem('is3.locale')) localStorage.setItem('is3.locale', locale)
    if (!localStorage.getItem('is3.theme')) localStorage.setItem('is3.theme', theme)
  }, { origin, clock: options.clock === undefined ? scenarioClock : options.clock,
    locale: options.locale ?? 'zh-CN', theme: options.theme ?? 'light' })
}

export const setupPath = /\/(?:api|poc)\/v1\/project-setup\/revisions\/[^/]+$/
function activeFixture(projectId: string) {
  const catalog = JSON.parse(readFileSync(new URL('../../../samples/project-assets.json', import.meta.url), 'utf8'))
  const sample = catalog[projectId]
  const upgrades = sample?.setupUpgrades ?? (sample?.setupUpgrade ? [sample.setupUpgrade] : [])
  const version = upgrades.at(-1)?.to ?? '1'
  const asset = sample?.scopedAssets.find((item: { assetId: string; version: string }) => item.assetId === 'PROJECT-SETUP' && item.version === version)
  return { asset, generation: asset ? upgrades.length + 1 : 0 }
}

export function fixtureSetup(projectId: string) {
  const { asset } = activeFixture(projectId)
  return asset && JSON.parse(readFileSync(new URL('../../../samples/files/' + asset.file, import.meta.url), 'utf8'))
}

export function setupStateFixture(projectId: string) {
  const setup = fixtureSetup(projectId)
  const { asset, generation } = activeFixture(projectId)
  return { generation, currentVersion: asset?.version, canReadDocument: true,
    capabilities: setup ? ['scene', ...(setup.runs?.length ? ['analysis'] : []), ...['iot','flood','comparison','twin'].filter(key => setup[key]), ...['offline','blueprint','duty'].filter(key => setup.workflows?.[key])] : [],
    registryTemplates: setup?.registry?.templateId ? [{ templateId: setup.registry.templateId, version: '1' }] : [],
    dutyWorkflow: setup?.workflows?.duty, history: [] }
}

export function isAccountRoute(path: string) {
  path = path.replace(/^\/api\/v1(?=\/)/, '/poc/v1')
  return setupPath.test(path) || path === '/poc/v1/project-setup' || path === '/poc/v1/projects' || path.startsWith('/poc/v1/auth/')
}

export async function fixtureSession(page: Page | BrowserContext, roles: string[], siteMode: Site = 'fixed', project: ProjectCase = 'water',
  clock: string | null = '2026-11-16T08:35:00+08:00') {
  const allowedRoles = roles.filter((role): role is Role => Object.hasOwn(accounts, role))
  const role = allowedRoles[0] ?? 'viewer'
  const session: Model<'AuthSession'> = { accountId: 'UI-CONTRACT', username: accounts[role], displayName: '联调用户',
    orgUnit: '验收测试组', role, allowedRoles, projectId: projectIds[project], projectIds: Object.values(projectIds), siteMode,
    telemetryReplayAvailable: role === 'iot_engineer' }
  await setPreferences(page, { clock })
  await page.route('**/{api,poc}/v1/project-setup', route => route.fulfill({ json: setupStateFixture(session.projectId) }))
  await page.route(setupPath, route => {
    const profile = fixtureSetup(session.projectId)
    return profile ? route.fulfill({ json: profile }) : route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } })
  })
  await page.route('**/{api,poc}/v1/auth/me', route => route.fulfill({ json: session }))
  await page.route('**/{api,poc}/v1/projects', route => route.fulfill({ json: { items: projects } }))
  await page.route('**/{api,poc}/v1/auth/login', async route => {
    const change = route.request().postDataJSON() as Partial<Model<'AuthLoginRequest'>>
    if (change.projectId) session.projectId = change.projectId
    if (change.role) {
      session.role = change.role
      session.telemetryReplayAvailable = change.role === 'iot_engineer'
    }
    await route.fulfill({ json: session })
  })
  return session
}

export async function openAvatar(page: Page) {
  const preferences = page.getByTestId('theme-options')
  if (!await preferences.isVisible()) await page.getByTestId('user-menu').click()
  await expect(preferences).toBeVisible()
}

async function closeAvatar(page: Page) {
  await page.getByTestId('site-status').click()
  await expect(page.getByTestId('theme-options')).toBeHidden()
}

export async function setTheme(page: Page, theme: Theme) {
  await openAvatar(page)
  const copy = await page.locator('html').getAttribute('lang') === 'en-US' ? enUS : zhCN
  await page.getByTestId('theme-options').getByText(copy[theme], { exact: true }).click()
  await expect(page.locator('html')).toHaveAttribute('data-theme', theme)
  await closeAvatar(page)
}

export async function setLocale(page: Page, locale: Locale) {
  await openAvatar(page)
  await page.getByTestId('language-options').getByText(locale === 'zh-CN' ? '简体中文' : 'English', { exact: true }).click()
  await expect(page.locator('html')).toHaveAttribute('lang', locale)
  await closeAvatar(page)
}

export async function switchBrowserRole(page: Page, role: Role) {
  const current = page.getByTestId('active-role')
  await expect(current).toBeVisible()
  if (await current.getAttribute('data-role') === role) return
  const option = page.getByTestId(`workspace-role-${role}`)
  await expect(option).toBeEnabled()
  const [changed] = await Promise.all([
    page.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/auth/login'),
    option.click(),
  ])
  expect(await accepted<Model<'AuthSession'>>(changed, 200)).toMatchObject({ role })
  await expect(current).toHaveAttribute('data-role', role)
}

export async function switchBrowserProject(page: Page, target: ProjectCase) {
  const project = projects.find(item => item.caseId === target)!
  const selector = page.getByTestId('current-project')
  const name = await page.locator('html').getAttribute('lang') === 'en-US' ? project.nameEn : project.name
  const combobox = selector.getByRole('combobox')
  await expect(combobox).toBeEnabled()
  if (await combobox.getAttribute('aria-expanded') !== 'true') await combobox.press('ArrowDown')
  const option = page.getByRole('option', { name, exact: true })
  await expect(option).toBeVisible()
  const [changed] = await Promise.all([
    page.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/auth/login'),
    option.click(),
  ])
  expect(await accepted<Model<'AuthSession'>>(changed, 200)).toMatchObject({ projectId: project.projectId })
  await expect(selector).toContainText(name)
}

export async function switchCockpitView(page: Page, view: 'model' | 'ortho' | 'terrain', clockPaused = false) {
  await page.getByTestId('p17-view-menu').click()
  if (clockPaused) await page.clock.runFor(200)
  await page.getByTestId('p17-' + view + '-mode').click()
}

export async function accepted<T>(response: APIResponse, status: number): Promise<T> {
  let reason = ''
  if (response.status() !== status) {
    try { reason = (await response.json() as Partial<Model<'Error'>>).code ?? '' } catch { /* status is sufficient */ }
  }
  expect(response.status(), `${new URL(response.url()).pathname} ${reason}`).toBe(status)
  return response.json() as Promise<T>
}

export function sampleRequest<T = Record<string, unknown>>(name: string): T {
  return JSON.parse(readFileSync(new URL(`../../../samples/requests/${name}.json`, import.meta.url), 'utf8')) as T
}

export async function ensureEvent(client: APIRequestContext, event: Model<'Event'>) {
  await accepted<Model<'Event'>>(await client.post('/poc/v1/events', {
    data: event, headers: { 'Idempotency-Key': `${event.eventId}-v1` },
  }), 201)
}

export async function computeAndCollect(client: APIRequestContext, body: Model<'RunRequest'>, resultId: string, key = `${body.runId}-v1`) {
  await accepted<Model<'RunState'>>(await client.post('/poc/v1/runs', {
    data: body, headers: { 'Idempotency-Key': key },
  }), 202)
  await expect.poll(async () => {
    const state = await accepted<Model<'RunState'>>(await client.get(`/poc/v1/runs/${body.runId}`), 200)
    return state.compute
  }, { timeout: 45_000 }).toBe('succeeded')
  const collected = await accepted<Model<'RunState'>>(await client.post(`/poc/v1/runs/${body.runId}/collect`, {
    data: { resultId }, headers: { 'Idempotency-Key': `collect-${key}` },
  }), 200)
  expect(collected.ingest).toBe('ready')
  expect(collected.resultIds).toContain(resultId)
  return collected
}

export function fixedCompose(args: string[]) {
  if (process.env.IS3_E2E_TRIAL_DRIVER) throw new Error('Use a named trial operation for Step 13A')
  return execFileSync('docker', [
    'compose', '-p', requiredEnv('IS3_E2E_FIXED_PROJECT'),
    '-f', requiredEnv('IS3_E2E_COMPOSE_BASE'), '-f', requiredEnv('IS3_E2E_COMPOSE_OVERRIDE'), ...args,
  ], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], timeout: 90_000 }).trim()
}

const fixedEvidenceOperations = {
  'fixed-api-stop': ['stop', 'is3-base-api'],
  'fixed-api-start': ['start', 'is3-base-api'],
  'bridge-origin': ['exec', '-T', 'stub-data-pg', 'psql', '-U', 'is3', '-d', 'is3_poc', '-Atc',
    "SELECT origin_node FROM business_run WHERE project_id = 'PRJ-BRIDGE' AND run_id = 'CAR-R-B01' AND sync_batch_id = 'SYNC-01'"],
  'scene-state': ['exec', '-T', 'stub-data-pg', 'psql', '-U', 'is3', '-d', 'is3_poc', '-XqAt', '-c',
    "SELECT state FROM config_version WHERE project_id='PRJ-SHATIN' AND config_id='SC-W' AND version='1' AND kind='scene'"],
  'publication-receipts': ['exec', '-T', 'stub-data-pg', 'psql', '-U', 'is3', '-d', 'is3_poc', '-XqAt', '-c',
    "SELECT receipt_id || ':' || stage || ':' || coalesce(evidence_id, '') FROM terminal_receipt WHERE publication_id='PUB-01' AND receipt_id IN ('ACK-01','ACK-02') ORDER BY receipt_id"],
}

export function fixedEvidence(operation: keyof typeof fixedEvidenceOperations) {
  const driver = process.env.IS3_E2E_TRIAL_DRIVER
  if (!driver) return fixedCompose(fixedEvidenceOperations[operation])
  return execFileSync(driver, [operation], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], timeout: 90_000 }).trim()
}

export function trialVehicle(operation: 'vehicle-start' | 'vehicle-stop') {
  if (!process.env.IS3_E2E_TRIAL_DRIVER) return
  execFileSync(requiredEnv('IS3_E2E_VEHICLE_DRIVER'), [operation], {
    stdio: ['ignore', 'pipe', 'pipe'], timeout: 150_000,
  })
}

export async function waitApi(url: string) {
  await expect.poll(async () => {
    try { return (await fetch(`${url}/actuator/health`, { redirect: 'error', signal: AbortSignal.timeout(3000) })).ok } catch { return false }
  }, { timeout: 90_000, intervals: [500, 1000, 2000] }).toBe(true)
}

export function modelGlb() {
  const points = [0, 0, 0, 10, 0, 0, 0, 10, 0, 0, 0, 10]
  const indices = [0, 2, 1, 0, 1, 3, 0, 3, 2, 1, 2, 3]
  const binary = Buffer.alloc(72)
  points.forEach((value, index) => binary.writeFloatLE(value, index * 4))
  indices.forEach((value, index) => binary.writeUInt16LE(value, 48 + index * 2))
  const document = Buffer.from(JSON.stringify({
    asset: { version: '2.0' }, scene: 0, scenes: [{ nodes: [0] }], nodes: [{ mesh: 0 }],
    meshes: [{ primitives: [{ attributes: { POSITION: 0 }, indices: 1 }] }],
    buffers: [{ byteLength: binary.length }],
    bufferViews: [{ buffer: 0, byteOffset: 0, byteLength: 48, target: 34962 },
      { buffer: 0, byteOffset: 48, byteLength: 24, target: 34963 }],
    accessors: [{ bufferView: 0, componentType: 5126, count: 4, type: 'VEC3', min: [0, 0, 0], max: [10, 10, 10] },
      { bufferView: 1, componentType: 5123, count: 12, type: 'SCALAR' }],
  }))
  const json = Buffer.alloc(Math.ceil(document.length / 4) * 4, 0x20)
  document.copy(json)
  const header = Buffer.alloc(20)
  header.write('glTF')
  header.writeUInt32LE(2, 4)
  header.writeUInt32LE(header.length + json.length + 8 + binary.length, 8)
  header.writeUInt32LE(json.length, 12)
  header.write('JSON', 16)
  const binHeader = Buffer.alloc(8)
  binHeader.writeUInt32LE(binary.length, 0)
  binHeader.writeUInt32LE(0x004e4942, 4)
  return Buffer.concat([header, json, binHeader, binary])
}
