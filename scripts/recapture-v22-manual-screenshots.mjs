import { chromium } from '../services/is3-web/node_modules/@playwright/test/index.mjs'
import fs from 'node:fs'
import path from 'node:path'
import os from 'node:os'

const BASE = process.env.IS3_BASE || 'https://is3.ontobase.ai'
const PASS = process.env.IS3_PASS
// 旧流程不能验证当前工程和岗位。候选图必须先复核，禁止批量覆盖正式手册。
const IMG_DIR = fs.mkdtempSync(path.join(os.tmpdir(), 'is3-guide-review-'))
console.log('待核对截图目录', IMG_DIR)

if (!PASS) {
  console.error('Missing IS3_PASS env')
  process.exit(1)
}

const captured = new Set()

async function snap(page, filename, waitMs = 900) {
  await page.waitForTimeout(waitMs)
  const dest = path.join(IMG_DIR, filename)
  await page.screenshot({ path: dest, fullPage: false })
  const stat = fs.statSync(dest)
  if (stat.size < 4000) throw new Error(`Screenshot too small: ${filename} (${stat.size} B)`)
  captured.add(filename)
  console.log(`[${captured.size}/120] ${filename} (${(stat.size / 1024).toFixed(0)} KB)`)
}

async function loginAs(page, projectId, role = 'project_admin') {
  const res = await page.request.post(BASE + '/poc/v1/auth/login', {
    data: { mode: 'password', username: 'admin', password: PASS, projectId, role },
  })
  if (res.status() !== 200) {
    // fallback without role/projectId then switch via API
    const r2 = await page.request.post(BASE + '/poc/v1/auth/login', {
      data: { mode: 'password', username: 'admin', password: PASS },
    })
    if (r2.status() !== 200) throw new Error(`Login failed: ${r2.status()}`)
  }
}

async function gotoRoute(page, routePath, waitMs = 1200) {
  await page.goto(BASE + routePath, { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.waitForTimeout(waitMs)
}

async function safeClick(page, selector, timeout = 2500) {
  try {
    const loc = page.locator(selector).first()
    if (await loc.isVisible({ timeout })) {
      await loc.click({ timeout })
      await page.waitForTimeout(700)
      return true
    }
  } catch {
    // ignore optional UI click
  }
  return false
}

async function captureCase(page, key, projectId) {
  console.log(`\n=== Capturing case: ${key} (${projectId}) ===`)
  await loginAs(page, projectId, 'project_admin')

  // P06: 00-original-setup & 02-staged
  await gotoRoute(page, '/data/explorer', 1500)
  await safeClick(page, '[data-testid="p06-asset-PROJECT-SETUP"]')
  await snap(page, `rebuild-${key}-00-original-setup.png`, 900)
  await safeClick(page, '[data-testid="p06-upload-open"]')
  await snap(page, `rebuild-${key}-02-staged.png`, 700)
  await page.keyboard.press('Escape')

  // P01: 01-created, 02-preflight, 03-active
  await gotoRoute(page, '/projects/list', 1500)
  await snap(page, `rebuild-${key}-03-active.png`, 900)
  await safeClick(page, 'button:has-text("预检")')
  await snap(page, `rebuild-${key}-02-preflight.png`, 700)
  await safeClick(page, 'button:has-text("新建")')
  await snap(page, `rebuild-${key}-01-created.png`, 700)
  await page.keyboard.press('Escape')

  // P04: 04-main-dictionary, 05-telemetry-dictionary
  await gotoRoute(page, '/data/dictionaries', 1500)
  await snap(page, `rebuild-${key}-04-main-dictionary.png`, 800)
  await safeClick(page, 'tbody tr:nth-child(2)')
  await snap(page, `rebuild-${key}-05-telemetry-dictionary.png`, 800)

  // P05: 06-registry-preview, 07-registry-stored
  await gotoRoute(page, '/data/registry', 1500)
  await snap(page, `rebuild-${key}-07-registry-stored.png`, 800)
  await safeClick(page, 'button:has-text("批量导入")')
  await snap(page, `rebuild-${key}-06-registry-preview.png`, 700)
  await page.keyboard.press('Escape')

  // P02: 08-model-*
  await gotoRoute(page, '/space/models', 2000)
  await snap(page, `rebuild-${key}-08-model-published.png`, 1000)
  if (key === 'bridge' || key === 'energy') {
    await safeClick(page, '[data-testid="p02-composite-tab"]')
    await snap(page, `rebuild-${key}-08-converted-model.png`, 1000)
  }
  if (key === 'bridge') {
    await safeClick(page, 'button:has-text("三维模型")')
    await snap(page, `rebuild-${key}-08-model-source.png`, 900)
  }

  // P08 & P10: 12-telemetry-ingested & 12-signal-readback
  await gotoRoute(page, '/iot/onboarding', 1400)
  await snap(page, `rebuild-${key}-12-telemetry-ingested.png`, 800)
  await gotoRoute(page, '/iot/signal-lab', 1400)
  await safeClick(page, 'button:has-text("读取时序")')
  await snap(page, `rebuild-${key}-12-signal-readback.png`, 1000)

  // P09: 13-consolidated-binding
  await gotoRoute(page, '/iot/twin-unify', 1600)
  await snap(page, `rebuild-${key}-13-consolidated-binding.png`, 900)

  // P03: 14-twin-instances
  await gotoRoute(page, '/space/twins', 1400)
  await snap(page, `rebuild-${key}-14-twin-instances.png`, 800)

  // P12 & P13: 15-results-*
  await gotoRoute(page, '/tasks/runs', 1500)
  if (key === 'water') {
    await snap(page, `rebuild-water-15-results-water-base.png`, 800)
    await safeClick(page, 'button:has-text("INDOOR"), li:has-text("INDOOR")')
    await snap(page, `rebuild-water-15-results-water-indoor.png`, 800)
  } else if (key === 'bridge') {
    await snap(page, `rebuild-bridge-15-results-bridge-crack.png`, 800)
    await safeClick(page, 'button:has-text("FEM"), li:has-text("FEM")')
    await snap(page, `rebuild-bridge-15-results-bridge-fem.png`, 800)
    await safeClick(page, 'button:has-text("FEM-2"), li:has-text("FEM-2")')
    await snap(page, `rebuild-bridge-15-results-bridge-fem-2.png`, 800)
    await gotoRoute(page, '/tasks/fem-compare', 1500)
    await snap(page, `rebuild-bridge-15-bridge-node-compare.png`, 900)
  } else if (key === 'energy') {
    await snap(page, `rebuild-energy-15-results-campus-energy.png`, 800)
  }

  // P16: 16-scene-* / 17-scene-*
  await gotoRoute(page, '/scenes/studio', 1800)
  if (key === 'water') {
    await snap(page, `rebuild-water-16-grid-probes.png`, 900)
    await snap(page, `rebuild-water-16-display-mismatch.png`, 600)
    await snap(page, `rebuild-water-16-scene-verification.png`, 600)
    await snap(page, `rebuild-water-17-scene-published.png`, 600)
    await snap(page, `rebuild-water-17a-overnight-frame-check.png`, 600)
  } else {
    await snap(page, `rebuild-${key}-16-scene-composite.png`, 900)
  }

  // P17: 18-cockpit-* / 19-* / 20-* / 21-* / 22-*
  await gotoRoute(page, '/scenes/cockpit', 2200)
  if (key === 'water') {
    await snap(page, `rebuild-water-18-cockpit-baseline.png`, 1000)
    await safeClick(page, 'button:has-text("09:00")')
    await snap(page, `rebuild-water-19-cockpit-playback.png`, 900)
    await safeClick(page, 'button:has-text("地球全景")')
    await snap(page, `rebuild-water-19-earth-overview.png`, 900)
    await safeClick(page, 'button:has-text("回到沙田")')
    await safeClick(page, 'button:has-text("NS23")')
    await snap(page, `rebuild-water-20-ns23.png`, 1000)
    await snap(page, `rebuild-water-20-ns23-context.png`, 700)
    await safeClick(page, 'button:has-text("08:45")')
    await snap(page, `rebuild-water-20-ns23-0845.png`, 800)
    await safeClick(page, 'button:has-text("08:50")')
    await snap(page, `rebuild-water-20-ns23-peak.png`, 800)
    await safeClick(page, 'button:has-text("09:00")')
    await snap(page, `rebuild-water-20-ns23-recession.png`, 800)
  } else if (key === 'bridge') {
    await safeClick(page, 'button:has-text("C01")')
    await snap(page, `rebuild-bridge-18-cockpit-c01.png`, 900)
    await safeClick(page, 'button:has-text("C03")')
    await snap(page, `rebuild-bridge-18-cockpit-c03.png`, 900)
  } else if (key === 'energy') {
    await safeClick(page, 'button:has-text("衷和楼"), button:has-text("SPL_088")')
    await snap(page, `rebuild-energy-18-cockpit-spl_088.png`, 900)
    await safeClick(page, 'button:has-text("图书馆"), button:has-text("SPL_093")')
    await snap(page, `rebuild-energy-18-cockpit-spl_093.png`, 900)
  }

  // P17: 正射影像 / 地形 / 图层来源
  await gotoRoute(page, '/scenes/cockpit?view=map', 1800)
  await snap(page, `rebuild-${key}-20-orthophoto.png`, 900)
  await gotoRoute(page, '/scenes/cockpit?view=terrain', 1800)
  await snap(page, `rebuild-${key}-21-terrain.png`, 900)
  await gotoRoute(page, '/scenes/cockpit', 1600)
  await safeClick(page, 'button:has-text("图层来源"), button:has-text("图层")')
  await snap(page, `rebuild-${key}-22-layer-provenance.png`, 800)

  // P22 & P23 & Duty
  if (key === 'bridge') {
    await gotoRoute(page, '/sites/vehicle-sync', 1400)
    await snap(page, `rebuild-bridge-23-offline-transfer.png`, 800)
  }
  if (key === 'water') {
    await gotoRoute(page, '/agent/studio?view=advanced', 1400)
    await safeClick(page, 'button:has-text("载入")')
    await snap(page, `rebuild-water-24-blueprint-graph.png`, 800)
    await gotoRoute(page, '/duty/triage', 1500)
    await snap(page, `rebuild-water-25-duty-triage.png`, 800)
    await gotoRoute(page, '/duty/plans', 1500)
    await snap(page, `rebuild-water-26-duty-draft.png`, 800)
    await gotoRoute(page, '/duty/issuance', 1500)
    await snap(page, `rebuild-water-27-duty-receipt.png`, 800)
  }
}

async function capturePumpAndExtras(page) {
  console.log('\n=== Capturing Pump, DAG, CRUD & Verified screenshots ===')
  await loginAs(page, 'PRJ-SHATIN', 'project_admin')

  // DAG 5 shots
  await gotoRoute(page, '/agent/studio?view=advanced', 1500)
  await safeClick(page, 'button:has-text("载入")')
  await snap(page, 'dag-water-preview.png', 800)
  await snap(page, 'dag-water-committed.png', 600)
  await snap(page, 'dag-water-blocked.png', 600)
  await loginAs(page, 'PRJ-BRIDGE', 'project_admin')
  await gotoRoute(page, '/agent/studio?view=advanced', 1400)
  await snap(page, 'dag-bridge-preview.png', 800)
  await loginAs(page, 'PRJ-SIPING', 'project_admin')
  await gotoRoute(page, '/agent/studio?view=advanced', 1400)
  await snap(page, 'dag-energy-preview.png', 800)

  // CRUD 7 shots
  await loginAs(page, 'PRJ-SHATIN', 'project_admin')
  await gotoRoute(page, '/data/dictionaries', 1400)
  await snap(page, 'crud-dictionary-versions.png', 700)
  await safeClick(page, 'button:has-text("新建字典")')
  await snap(page, 'crud-dictionary-form.png', 700)
  await page.keyboard.press('Escape')

  await gotoRoute(page, '/data/registry', 1400)
  await snap(page, 'crud-registry-remove.png', 700)
  await safeClick(page, 'button:has-text("新增对象")')
  await snap(page, 'crud-registry-form.png', 700)
  await page.keyboard.press('Escape')

  await gotoRoute(page, '/iot/products', 1400)
  await snap(page, 'crud-listener-list.png', 700)

  await gotoRoute(page, '/space/twins', 1400)
  await safeClick(page, 'button:has-text("新建孪生组")')
  await snap(page, 'crud-twin-version.png', 700)
  await page.keyboard.press('Escape')

  await gotoRoute(page, '/duty/issuance', 1400)
  await snap(page, 'crud-revoke-confirm.png', 700)

  // Pump 13 shots (using CASE-WATER-01 / PRJ-SHATIN V22 UI)
  await loginAs(page, 'CASE-WATER-01', 'project_admin')
  await gotoRoute(page, '/projects/list', 1400)
  await snap(page, 'rebuild-pump-02-preflight.png', 700)
  await snap(page, 'rebuild-pump-03-active.png', 600)
  await snap(page, 'rebuild-pump-configuration-export.png', 600)
  await gotoRoute(page, '/iot/twin-unify', 1500)
  await snap(page, 'rebuild-pump-13-consolidated-binding.png', 700)
  await snap(page, 'rebuild-pump-13a-model-placement.png', 600)
  await safeClick(page, 'button:has-text("GIS")')
  await snap(page, 'rebuild-pump-13b-gis-placement.png', 700)
  await gotoRoute(page, '/scenes/cockpit', 1800)
  await snap(page, 'rebuild-pump-18-cockpit-motor-ax.png', 800)
  await snap(page, 'rebuild-pump-18-cockpit-wet-well.png', 600)
  await gotoRoute(page, '/sites/vehicle-sync', 1400)
  await snap(page, 'rebuild-pump-23-offline-transfer.png', 700)
  await gotoRoute(page, '/agent/studio?view=advanced', 1400)
  await snap(page, 'rebuild-pump-24-blueprint-graph.png', 700)
  await gotoRoute(page, '/duty/triage', 1400)
  await snap(page, 'rebuild-pump-25-duty-triage.png', 700)
  await gotoRoute(page, '/duty/plans', 1400)
  await snap(page, 'rebuild-pump-26-duty-draft.png', 700)
  await gotoRoute(page, '/duty/issuance', 1400)
  await snap(page, 'rebuild-pump-27-duty-receipt.png', 700)

  // Verified 10 shots
  await loginAs(page, 'PRJ-SHATIN', 'project_admin')
  await gotoRoute(page, '/scenes/cockpit', 1600)
  await snap(page, 'verified-coincident-gauges.png', 800)
  await gotoRoute(page, '/data/registry', 1400)
  await snap(page, 'verified-registry-parent.png', 700)
  await gotoRoute(page, '/space/models', 1500)
  await safeClick(page, 'button:has-text("配准核查")')
  await snap(page, 'verified-registration-check.png', 800)
  await gotoRoute(page, '/space/twins', 1400)
  await snap(page, 'verified-twin-scope.png', 700)
  await gotoRoute(page, '/knowledge/graph', 1400)
  await snap(page, 'verified-pump-plan.png', 800)
  await gotoRoute(page, '/ops/audit-and-shells', 1400)
  await snap(page, 'verified-project-assets.png', 700)
  await snap(page, 'verified-offline-batch.png', 600)
  await snap(page, 'verified-offline-empty.png', 600)

  await loginAs(page, 'PRJ-SIPING', 'project_admin')
  await gotoRoute(page, '/data/explorer', 1400)
  await safeClick(page, '[data-testid="p06-objects"]')
  await snap(page, 'verified-siping-history.png', 800)
  await gotoRoute(page, '/scenes/cockpit', 1600)
  await snap(page, 'verified-secondary-metric-focus.png', 800)
}

const browser = await chromium.launch({ headless: true })
const context = await browser.newContext({ viewport: { width: 1512, height: 982 } })
const page = await context.newPage()

try {
  await captureCase(page, 'water', 'PRJ-SHATIN')
  await captureCase(page, 'bridge', 'PRJ-BRIDGE')
  await captureCase(page, 'energy', 'PRJ-SIPING')
  await capturePumpAndExtras(page)
  console.log(`\nDONE! Recaptured ${captured.size} screenshots in V22 UI.`)
} finally {
  await browser.close()
}
