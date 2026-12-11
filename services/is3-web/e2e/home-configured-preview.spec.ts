import { readFileSync } from 'node:fs'
import { expect, test } from '@playwright/test'
import { fixtureSession, fixtureSetup, isAccountRoute, setLocale, setTheme, setupPath, switchBrowserProject } from './official-runtime'

const asset = { assetId: 'DISPLACEMENT-RENAMED', version: '7' }
const contentPath = '/poc/v1/assets/' + asset.assetId + '/versions/' + asset.version + '/content'
const sampleFile = (name: string) => readFileSync(new URL('../../../samples/files/' + name, import.meta.url))
const frames = [
  ['2026-12-02T00:13:00+08:00', 1.35],
  ['2026-12-01T23:52:00+08:00', 0],
  ['2026-12-01T23:59:00+08:00', 0.95],
]

test('HOME follows configured source assets, timestamps, raster thresholds and legend colors', async ({ page }) => {
  const session = await fixtureSession(page, ['viewer', 'project_admin'], 'fixed', 'bridge')
  const bridge = fixtureSetup('PRJ-BRIDGE')
  const water = fixtureSetup('PRJ-SHATIN')
  await page.route(setupPath, route => {
    if (session.projectId === 'PRJ-BRIDGE') {
      return route.fulfill({ json: {
        ...bridge, schemaVersion: 2, geography: undefined, referencedAssets: [asset],
        profile: { ...bridge.profile, resultBinding: undefined, homePreview: {
          ...bridge.profile.homePreview, timeSeriesAsset: asset, timeSeriesScale: 1,
        } },
      } })
    }
    return route.fulfill({ json: {
      ...water,
      flood: {
        ...water.flood,
        terrain: { assetId: 'TERRAIN', version: '1' },
        sourceFrames: ['W15', 'W30'].map(assetId => ({ assetId, version: '1' })),
        times: ['2026-11-16T08:15:00+08:00', '2026-11-16T08:30:00+08:00'],
        replay: { thresholdM: 0.42, initialIndex: 1, leadMinutes: [], timeZone: 'Asia/Hong_Kong' },
        scene: { ...water.flood.scene, objectId: 'SUMP-A07', breaksM: [0.08, 0.25, 0.42],
          colorRamp: ['#eff5fb', '#83b1e3', '#315aa0', '#22275c'] },
      },
    } })
  })
  const requestedSeries: string[] = []
  let seriesAvailable = true
  const rasterFiles: Record<string, string> = {
    W15: 'depth-0815.asc', W30: 'depth-0830.asc', TERRAIN: 'terrain.json',
  }
  await page.route('**/{api,poc}/v1/**', route => {
    const path = new URL(route.request().url()).pathname
    if (isAccountRoute(path)) return route.fallback()
    if (path.startsWith('/poc/v1/assets/' + asset.assetId + '/')) {
      requestedSeries.push(path)
      if (path === contentPath && seriesAvailable) return route.fulfill({ json: { frames } })
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } })
    }
    const raster = path.match(/\/assets\/([^/]+)\/versions\/1\/content$/)
    if (raster && rasterFiles[raster[1]]) return route.fulfill({ body: sampleFile(rasterFiles[raster[1]]) })
    if (path.endsWith('/objects')) return route.fulfill({ json: [] })
    return route.fulfill({ json: {} })
  })

  await page.goto('/')
  const series = page.getByTestId('home-series-timeline')
  const summary = page.getByTestId('home-situation-summary')
  await expect(series.getByRole('button')).toHaveText(['12-01 23:52', '12-01 23:59', '12-02 00:13'])
  await expect(series.getByRole('button', { name: '12-02 00:13' })).toHaveAttribute('aria-pressed', 'true')
  expect(requestedSeries).toEqual([contentPath])
  await expect(summary).toContainText('1.35 mm')
  await series.getByRole('button', { name: '12-01 23:52' }).click()
  await expect(summary).toContainText('0.00 mm')
  await series.getByRole('button', { name: '12-01 23:59' }).click()
  await expect(summary).toContainText('0.95 mm')

  await setTheme(page, 'dark')
  await setLocale(page, 'en-US')
  await page.setViewportSize({ width: 1024, height: 768 })
  await expect(series.getByRole('group', { name: 'Time series timestamps' })).toBeVisible()
  await switchBrowserProject(page, 'water')
  await expect(series).toHaveCount(0)
  await expect(summary).toContainText('SUMP-A07')
  await expect(summary).toContainText('Deep ≥ 0.42 m')
  await expect(page.getByTestId('home-replay-bar')).toContainText('Deep ≥ 0.42 m')
  await expect(page.locator('.overview-marker')).toContainText('SUMP-A07')
  const legend = page.getByTestId('home-raster-legend')
  await expect(legend.locator('.legend-chip')).toHaveText(['0.08', '0.25', '0.42'])
  await expect(legend.locator('.legend-chip i').last()).toHaveCSS('background-color', 'rgb(34, 39, 92)')
  await expect(summary).not.toContainText('ENT-01')

  seriesAvailable = false
  await switchBrowserProject(page, 'bridge')
  await expect(series.getByRole('status')).toHaveText('Time series unavailable.')
  await expect(series.getByRole('button')).toHaveCount(0)
  await expect(summary).toHaveCount(0)
  expect(requestedSeries).toEqual([contentPath, contentPath])
})

test('HOME does not request configured series for a role without viewer access', async ({ page }) => {
  await fixtureSession(page, ['project_admin'], 'fixed', 'bridge')
  let assetRequests = 0
  await page.route('**/{api,poc}/v1/**', route => {
    const path = new URL(route.request().url()).pathname
    if (isAccountRoute(path)) return route.fallback()
    if (path.startsWith('/poc/v1/assets/')) assetRequests++
    return route.fulfill({ json: {} })
  })
  await page.goto('/')
  await expect(page.getByTestId('home-objects')).toBeVisible()
  await expect(page.getByTestId('home-series-timeline')).toHaveCount(0)
  expect(assetRequests).toBe(0)
})

