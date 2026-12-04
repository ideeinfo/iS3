import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, test } from '@playwright/test'
import { detectModelFormat, evaluateColorRules, parseFbxGlobalSettings } from '../src/views/scenes/modelNormalization'
import { fixtureSession, fixtureSetup, isAccountRoute, switchBrowserProject } from './official-runtime'

const sampleRoot = resolve(process.cwd(), '../../samples/files')
const officialRoot = resolve(process.cwd(), '../../../同济两新项目/深化设计/测试数据集-三大验证案例')
const displayGltf = readFileSync(resolve(sampleRoot, 'display.gltf'))
const bridgeFbxPath = resolve(officialRoot, '01_桥梁监测官方案例/桥梁.fbx')
const crackFbxPath = resolve(officialRoot, '01_桥梁监测官方案例/裂缝监测点.FBX')
const buildingsFbxPath = resolve(officialRoot, '02_建筑能耗官方案例/四平路建筑.FBX')

test('通用模型归一化器自动识别 glTF/FBX 并解析标准 GlobalSettings 坐标系与单位', () => {
  expect(detectModelFormat(displayGltf.buffer.slice(displayGltf.byteOffset, displayGltf.byteOffset + displayGltf.byteLength))).toBe('gltf')

  const bridgeBuf = readFileSync(bridgeFbxPath)
  const bridgeSettings = parseFbxGlobalSettings(bridgeBuf.buffer.slice(bridgeBuf.byteOffset, bridgeBuf.byteOffset + bridgeBuf.byteLength))
  expect(bridgeSettings.upAxis).toBe(2)
  expect(bridgeSettings.unitScaleFactor).toBeCloseTo(30.48, 2)

  const crackBuf = readFileSync(crackFbxPath)
  const crackSettings = parseFbxGlobalSettings(crackBuf.buffer.slice(crackBuf.byteOffset, crackBuf.byteOffset + crackBuf.byteLength))
  expect(crackSettings.upAxis).toBe(1)
  expect(crackSettings.unitScaleFactor).toBeCloseTo(100, 2)

  const campusBuf = readFileSync(buildingsFbxPath)
  const campusSettings = parseFbxGlobalSettings(campusBuf.buffer.slice(campusBuf.byteOffset, campusBuf.byteOffset + campusBuf.byteLength))
  expect(campusSettings.upAxis).toBe(2)
  expect(campusSettings.unitScaleFactor).toBeCloseTo(100, 2)

  const energyProfile = fixtureSetup('PRJ-SIPING').profile
  expect(evaluateColorRules(80, energyProfile.colorRules)?.color).toBe('rgb(0,255,0)')
  expect(evaluateColorRules(92, energyProfile.colorRules)?.color).toBe('rgb(0,0,255)')
  expect(evaluateColorRules(110, energyProfile.colorRules)?.color).toBe('rgb(255,0,0)')

  const bridgeProfile = fixtureSetup('PRJ-BRIDGE').profile
  expect(evaluateColorRules(0.14, bridgeProfile.colorRules)?.color).toBe('#D93026')
  expect(evaluateColorRules(0.06, bridgeProfile.colorRules)?.color).toBe('#1E8E3E')
})

test('P02 沙田与桥梁模型光照正常非纯黑、P16 通用多图层装配非空、HOME 桥梁/四平路快览内容完整', async ({ page }) => {
  test.setTimeout(90_000)
  await fixtureSession(page, ['viewer', 'data', 'visual', 'integrator'])
  const bridgeBytes = readFileSync(bridgeFbxPath)
  const crackBytes = readFileSync(crackFbxPath)
  const buildingsBytes = readFileSync(buildingsFbxPath)
  const w15Asc = readFileSync(resolve(sampleRoot, 'depth-0815.asc'))
  const w30Asc = readFileSync(resolve(sampleRoot, 'depth-0830.asc'))
  const terrainJson = readFileSync(resolve(sampleRoot, 'terrain.json'))
  const bridgeSpatial = resolve(sampleRoot, 'case-spatial/bridge')
  const energySpatial = resolve(sampleRoot, 'case-spatial/siping')

  await page.route('**/poc/v1/**', route => {
    const url = new URL(route.request().url())
    if (isAccountRoute(url.pathname)) return route.fallback()
    const ctx = route.request().headers()['x-is3-session-context'] ?? ''
    const project = ctx.includes('PRJ-SIPING') ? 'PRJ-SIPING' : ctx.includes('PRJ-BRIDGE') ? 'PRJ-BRIDGE' : 'PRJ-SHATIN'
    if (url.pathname.endsWith('/projects')) {
      return route.fulfill({
        status: 200,
        json: [
          { projectId: 'PRJ-SHATIN', name: '香港沙田 · 地下进水', spatial: { originLon: 114.1917, originLat: 22.3819, localCrs: 'DEMO-ENU', verticalDatum: 'DEMO-Z', cellSizeM: 5 } },
          { projectId: 'PRJ-BRIDGE', name: '桥梁监测', spatial: { originLon: 121.50, originLat: 31.28, localCrs: 'LOCAL-ENU', verticalDatum: 'EGM2008' } },
          { projectId: 'PRJ-SIPING', name: '四平路 · 建筑能耗', spatial: { originLon: 121.49563, originLat: 31.285377, localCrs: 'LOCAL-ENU', verticalDatum: 'EGM2008' } },
        ],
      })
    }
    if (url.pathname.endsWith('/models/jobs') || url.pathname.endsWith('/scenes'))
      return route.fulfill({ json: [] })
    if (url.pathname.endsWith('/results')) {
      const id = project === 'PRJ-BRIDGE' ? 'RES-CRACK-01' : project === 'PRJ-SIPING' ? 'RES-ENERGY-01' : undefined
      return route.fulfill({json: id && url.searchParams.get('resultId') === id ? [{resultId:id}] : []})
    }
    if (url.pathname.endsWith('/objects')) {
      if (project === 'PRJ-BRIDGE') {
        return route.fulfill({ status: 200, json: [
          { objectId: 'BRG-01', parentId: null, kind: 'facility', name: '示范监测桥梁' },
          { objectId: 'C01', parentId: 'BRG-01', kind: 'point', name: '裂缝测点 1' },
          { objectId: 'C02', parentId: 'BRG-01', kind: 'point', name: '裂缝测点 2' },
          { objectId: 'C03', parentId: 'BRG-01', kind: 'point', name: '裂缝测点 3' },
          { objectId: 'C04', parentId: 'BRG-01', kind: 'point', name: '裂缝测点 4' },
        ] })
      }
      if (project === 'PRJ-SIPING') {
        return route.fulfill({ status: 200, json: [
          { objectId: 'SPL_088', parentId: null, kind: 'facility', name: '衷和楼' },
          { objectId: 'SPL_092', parentId: null, kind: 'facility', name: '北楼' },
          { objectId: 'SPL_093', parentId: null, kind: 'facility', name: '图书馆' },
          { objectId: 'SPL_094', parentId: null, kind: 'facility', name: '南楼' },
        ] })
      }
      return route.fulfill({ status: 200, json: [{ objectId: 'ENT-01', parentId: null, kind: 'entrance', name: '北入口-01' }] })
    }
    if (url.pathname.endsWith('/DISPLAY/versions/1/content')) {
      return route.fulfill({ status: 200, contentType: 'model/gltf+json', body: displayGltf })
    }
    if (url.pathname.endsWith('/W15/versions/1/content')) {
      return route.fulfill({ status: 200, contentType: 'text/plain', body: w15Asc })
    }
    if (url.pathname.endsWith('/W30/versions/1/content')) {
      return route.fulfill({ status: 200, contentType: 'text/plain', body: w30Asc })
    }
    if (url.pathname.endsWith('/TERRAIN/versions/1/content')) {
      return route.fulfill({ status: 200, contentType: 'application/json', body: terrainJson })
    }
    if (url.pathname.endsWith('/GIS-SCENE/versions/1/content')) {
      const dir = project === 'PRJ-SIPING' ? energySpatial : bridgeSpatial
      return route.fulfill({ status: 200, contentType: 'application/json', body: readFileSync(resolve(dir, 'scene.json')) })
    }
    if (url.pathname.endsWith('/GIS-MAP/versions/1/content')) {
      const dir = project === 'PRJ-SIPING' ? energySpatial : bridgeSpatial
      return route.fulfill({ status: 200, contentType: 'image/webp', body: readFileSync(resolve(dir, 'orthophoto.webp')) })
    }
    if (url.pathname.endsWith('/BRIDGE/versions/1/content')) {
      return route.fulfill({ status: 200, json: { frames: [['2026-11-16T08:15:00+08:00', 0.002], ['2026-11-16T08:30:00+08:00', 0.0032]] } })
    }
    if (url.pathname.endsWith('/BRIDGE-FBX/versions/1/content')) {
      return route.fulfill({ status: 200, contentType: 'application/octet-stream', body: bridgeBytes })
    }
    if (url.pathname.endsWith('/BRIDGE-CRACK-FBX/versions/1/content')) {
      return route.fulfill({ status: 200, contentType: 'application/octet-stream', body: crackBytes })
    }
    if (url.pathname.endsWith('/BUILDINGS-FBX/versions/1/content')) {
      return route.fulfill({ status: 200, contentType: 'application/octet-stream', body: buildingsBytes })
    }
    if (url.pathname.endsWith('/results/RES-CRACK-01/manifest')) {
      return route.fulfill({
        status: 200,
        json: { resultId: 'RES-CRACK-01', gridVersion: 'G-B1', modelVersion: 'CRACK-v1', verticalDatum: 'EGM2008', files: [{ simulationTime: '2026-11-16T08:00:00+08:00' }] },
      })
    }
    if (url.pathname.endsWith('/results/RES-CRACK-01/values')) {
      const id = url.searchParams.get('objectId') ?? 'C01'
      const vals: Record<string, number> = { C01: 0.14, C02: 0.06, C03: 0.08, C04: 0.12 }
      return route.fulfill({ status: 200, json: { objectId: id, displayValue: vals[id] ?? 0.06, displayUnit: 'mm', quality: 'good' } })
    }
    if (url.pathname.endsWith('/results/RES-ENERGY-01/manifest')) {
      return route.fulfill({
        status: 200,
        json: { resultId: 'RES-ENERGY-01', gridVersion: 'G-E1', modelVersion: 'ENERGY-v1', verticalDatum: 'EGM2008', files: [{ simulationTime: '2026-11-16T08:00:00+08:00' }] },
      })
    }
    if (url.pathname.endsWith('/results/RES-ENERGY-01/values')) {
      const id = url.searchParams.get('objectId') ?? 'SPL_088'
      const vals: Record<string, number> = { SPL_088: 80, SPL_092: 92, SPL_093: 110, SPL_094: 93 }
      return route.fulfill({ status: 200, json: { objectId: id, displayValue: vals[id] ?? 80, displayUnit: 'kWh/m²', quality: 'good' } })
    }
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: url.pathname } })
  })

  // 1. P02 沙田与桥梁 glTF 非纯黑渲染校验（检查 Canvas 中心区域存在高亮受光像素）
  await page.goto('/space/models')
  await expect(page.getByTestId('p02-viewport')).toHaveAttribute('data-state', 'ready')
  const sampleBrightModelPixels = async () => page.locator('[data-testid="p02-viewport"] canvas').evaluate(canvas => {
    const gl = (canvas as HTMLCanvasElement).getContext('webgl2') || (canvas as HTMLCanvasElement).getContext('webgl')
    if (!gl) return { litPixels: 0, maxLuma: 0 }
    const w = canvas.width
    const h = canvas.height
    const data = new Uint8Array(w * h * 4)
    gl.readPixels(0, 0, w, h, gl.RGBA, gl.UNSIGNED_BYTE, data)
    // 取背景角点颜色用于区分模型像素与背景像素
    const bgR = data[0], bgG = data[1], bgB = data[2]
    let litPixels = 0
    let maxLuma = 0
    for (let i = 0; i < data.length; i += 16) {
      const r = data[i], g = data[i + 1], b = data[i + 2]
      const diff = Math.abs(r - bgR) + Math.abs(g - bgG) + Math.abs(b - bgB)
      if (diff > 25) {
        const luma = 0.299 * r + 0.587 * g + 0.114 * b
        if (luma > 55) litPixels++
        if (luma > maxLuma) maxLuma = luma
      }
    }
    return { litPixels, maxLuma }
  })
  const shatinLighting = await sampleBrightModelPixels()
  expect(shatinLighting.litPixels).toBeGreaterThan(20)
  expect(shatinLighting.maxLuma).toBeGreaterThan(90)

  await switchBrowserProject(page, 'bridge')
  await expect(page.getByTestId('p02-viewport')).toHaveAttribute('data-state', 'ready')
  const bridgeLighting = await sampleBrightModelPixels()
  expect(bridgeLighting.litPixels).toBeGreaterThan(20)
  expect(bridgeLighting.maxLuma).toBeGreaterThan(90)
  await expect(page.getByTestId('p02-composite-tab')).toBeVisible()

  // 2. P16 桥梁与四平路场景装配非空（合模视图 + 通用三维 GIS 底图 + 图层树 + 核值表）
  await page.goto('/scenes/studio')
  await expect(page.getByTestId('p16-composite-studio')).toBeVisible()
  await expect(page.getByTestId('p16-viewport')).toHaveAttribute('data-asset', 'BRIDGE-CRACK-FBX')
  await expect(page.getByTestId('p16-viewport')).toHaveAttribute('data-base-asset', 'BRIDGE-FBX')
  await expect(page.getByTestId('p16-viewport')).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  await expect(page.getByTestId('p16-viewport')).toHaveAttribute('data-gis-basemap', 'ready')
  await expect(page.getByTestId('p16-result-table')).toContainText('0.14 mm')
  await page.getByTestId('p16-layer-gis').click()
  await expect(page.getByTestId('fbx-gis-attribution')).toHaveCount(0)
  await page.getByTestId('p16-layer-gis').click()
  await expect(page.getByTestId('fbx-gis-attribution')).toBeVisible()
  await page.getByTestId('p16-layer-bridge-reference').click()
  await page.getByTestId('p16-layer-bridge-reference').click()

  await switchBrowserProject(page, 'energy')
  await expect(page.getByTestId('p16-composite-studio')).toBeVisible()
  await expect(page.getByTestId('p16-viewport')).toHaveAttribute('data-asset', 'BUILDINGS-FBX')
  await expect(page.getByTestId('p16-viewport')).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  await expect(page.getByTestId('p16-viewport')).toHaveAttribute('data-gis-basemap', 'ready')
  await expect(page.getByTestId('p16-result-table')).toContainText('110.0 kWh/m²')

  // 2.5 P17 驾驶舱三维模式通用 GIS 底图校验（四平路 + 桥梁）
  await page.goto('/scenes/cockpit')
  await expect(page.getByTestId('p17-fbx')).toHaveAttribute('data-asset', 'BUILDINGS-FBX')
  await expect(page.getByTestId('p17-fbx')).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  await expect(page.getByTestId('p17-fbx')).toHaveAttribute('data-gis-basemap', 'ready')
  await page.getByTestId('p17-layer-panel').click()
  await expect(page.getByTestId('p17-gis-basemap')).toBeVisible()
  await page.getByTestId('p17-gis-basemap').click()
  await expect(page.getByTestId('fbx-gis-attribution')).toHaveCount(0)
  await page.getByTestId('p17-gis-basemap').click()
  await expect(page.getByTestId('fbx-gis-attribution')).toBeVisible()

  await switchBrowserProject(page, 'bridge')
  await expect(page.getByTestId('p17-fbx')).toHaveAttribute('data-asset', 'BRIDGE-CRACK-FBX')
  await expect(page.getByTestId('p17-fbx')).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  await expect(page.getByTestId('p17-fbx')).toHaveAttribute('data-gis-basemap', 'ready')

  // 3. HOME 方案 B：默认轻量可缩放 + 业务语义摘要 + 沙田 8 时次 + 一键原地切换同源三维交互（含 GIS 底图）+ 快览配置
  await switchBrowserProject(page, 'energy')
  await page.goto('/')
  const sipingPreview = page.getByTestId('home-spatial-preview')
  await expect(sipingPreview).toHaveAttribute('data-mode', 'gis-metrics')
  await expect(sipingPreview.locator('image')).toHaveAttribute('href', /^blob:/)
  await expect(page.getByTestId('home-situation-summary')).toContainText('110.0 kWh/m²')
  await expect(sipingPreview).toContainText('110.0 kWh/m²')
  await expect(page.locator('.home-statistics')).toContainText('110.0 kWh/m²')
  // 轻量交互缩放校验
  await page.getByTestId('preview-zoom-in').click()
  await expect(page.getByTestId('home-interactive-canvas')).toHaveAttribute('data-scale', '1.25')
  // 快览配置弹层：关闭正射底图立即生效，再恢复
  await page.getByTestId('home-preview-config').click()
  await expect(page.getByTestId('home-preview-config-panel')).toBeVisible()
  await page.getByTestId('home-pref-ortho').click()
  await expect(sipingPreview.locator('image')).toHaveCount(0)
  await page.getByTestId('home-pref-ortho').click()
  await expect(sipingPreview.locator('image')).toHaveCount(1)
  // 一键原地开启三维交互（四平路 BUILDINGS-FBX + 三维 GIS 底图）
  await page.getByTestId('home-toggle-3d').click()
  await expect(page.getByTestId('home-3d-viewport')).toHaveAttribute('data-asset', 'BUILDINGS-FBX')
  await expect(page.getByTestId('home-3d-viewport')).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  await expect(page.getByTestId('home-3d-viewport')).toHaveAttribute('data-gis-basemap', 'ready')
  await page.getByTestId('home-toggle-3d').click()

  // 桥梁首页默认轻量 + 一键原地切换合模三维（含三维 GIS 底图）
  await switchBrowserProject(page, 'bridge')
  const bridgePreview = page.getByTestId('home-spatial-preview')
  await expect(bridgePreview).toHaveAttribute('data-mode', 'gis-metrics')
  await expect(bridgePreview.locator('image')).toHaveAttribute('href', /^blob:/)
  await expect(page.getByTestId('home-situation-summary')).toContainText('3.20 mm')
  await expect(bridgePreview).toContainText('0.14 mm')
  await page.getByTestId('home-toggle-3d').click()
  await expect(page.getByTestId('home-3d-viewport')).toHaveAttribute('data-asset', 'BRIDGE-CRACK-FBX')
  await expect(page.getByTestId('home-3d-viewport')).toHaveAttribute('data-base-asset', 'BRIDGE-FBX')
  await expect(page.getByTestId('home-3d-viewport')).toHaveAttribute('data-state', 'ready', { timeout: 30_000 })
  await expect(page.getByTestId('home-3d-viewport')).toHaveAttribute('data-gis-basemap', 'ready')

  // 沙田首页默认轻量模式支持完整 8 个时次（08:15–09:00）与鼠标缩放
  await switchBrowserProject(page, 'water')
  const waterPreview = page.getByTestId('home-spatial-preview')
  await expect(waterPreview).toHaveAttribute('data-mode', 'raster-grid')
  const replayBar = page.getByTestId('home-replay-bar')
  await expect(replayBar).toContainText('08:15')
  await expect(replayBar).toContainText('09:00')
  await replayBar.getByRole('button', { name: '09:00', exact: true }).click()
  await expect(page.getByTestId('home-situation-summary')).toContainText('0.650 m')
  await page.getByTestId('preview-zoom-in').click()
  await expect(page.getByTestId('home-interactive-canvas')).toHaveAttribute('data-scale', '1.25')
})
