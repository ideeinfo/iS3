import { expect, test } from '@playwright/test'
import { fixtureSession, fixtureSetup, projectIds } from './official-runtime'

test('第 4.5 节设施分区对象闭环：P05 台账范围 → P09 绑定与设施模型继承 → P16 映射发布', async ({ page }) => {
  await fixtureSession(page, ['project_admin', 'iot_engineer', 'viewer'], 'fixed', 'water')
  const setup = fixtureSetup(projectIds.water)
  const facility = setup.profile.surveyedFacility!
  const replay = {
    schemaVersion: 1,
    kind: 'scenario-simulation',
    unit: 'm',
    coordinateSystem: 'facility-local-ENU',
    verticalDatum: facility.anchor.verticalDatum,
    referenceHeightM: facility.anchor.heightM,
    objectId: facility.id,
    modelRef: facility.model,
    zones: [
      { id: 'NW', zh: '西北段', en: 'Northwest', areaM2: 70.712, ring: [[-15.9, 10.7], [-2.9, 6.4], [-6.6, 2.2]] },
      { id: 'MID', zh: '中段', en: 'Middle', areaM2: 72.024, ring: [[-6.6, 2.2], [-2.9, 6.4], [6.4, -2.0], [2.6, -6.3]] },
      { id: 'SE', zh: '东南段', en: 'Southeast', areaM2: 72.837, ring: [[15.9, -10.5], [11.9, -14.8], [2.6, -6.3]] },
    ],
    frames: [
      {
        time: '2026-11-16T08:45:00+08:00',
        inflowM3: 32,
        drainedM3: 1.75,
        zones: [
          { zoneId: 'NW', depthM: 0.3456, volumeM3: 16.9327, wetAreaM2: 70.7, wetRing: [[-15.9, 10.7], [-2.9, 6.4], [-6.6, 2.2]] },
          { zoneId: 'MID', depthM: 0.1915, volumeM3: 6.4141, wetAreaM2: 72.0, wetRing: [[-6.6, 2.2], [-2.9, 6.4], [6.4, -2.0], [2.6, -6.3]] },
          { zoneId: 'SE', depthM: 0.2014, volumeM3: 6.9014, wetAreaM2: 72.8, wetRing: [[15.9, -10.5], [11.9, -14.8], [2.6, -6.3]] },
        ],
      },
    ],
  }

  const objects: Array<{ objectId: string; parentId: string | null; kind: string; name: string }> = [
    { objectId: 'AREA-01', parentId: null, kind: 'area', name: '片区-01' },
    { objectId: facility.id, parentId: 'AREA-01', kind: 'facility', name: '大涌桥路行人隧道' },
    { objectId: 'NS23-ZONE-NW', parentId: facility.id, kind: 'zone', name: 'NS23 西北段分区' },
    { objectId: 'NS23-ZONE-MID', parentId: facility.id, kind: 'zone', name: 'NS23 中段分区' },
    { objectId: 'NS23-ZONE-SE', parentId: facility.id, kind: 'zone', name: 'NS23 东南段分区' },
    { objectId: 'PT-NS23-SIM-NW', parentId: 'NS23-ZONE-NW', kind: 'point', name: 'NS23 西北段模拟水深' },
  ]
  const zoneProfiles = [
    {
      objectId: 'NS23-ZONE-NW', name: 'NS23 西北段分区', parentId: facility.id, facilityId: facility.id,
      facilityName: '大涌桥路行人隧道', crs: 'facility-local-ENU', verticalDatum: 'HKPD',
      boundarySource: 'simulation', sourceAsset: facility.replay, sourceFeatureId: 'NW', areaM2: 70.712,
      geometry: { type: 'Polygon', ring: replay.zones[0].ring }, revision: 1,
    },
    {
      objectId: 'NS23-ZONE-MID', name: 'NS23 中段分区', parentId: facility.id, facilityId: facility.id,
      facilityName: '大涌桥路行人隧道', crs: 'facility-local-ENU', verticalDatum: 'HKPD',
      boundarySource: 'simulation', sourceAsset: facility.replay, sourceFeatureId: 'MID', areaM2: 72.024,
      geometry: { type: 'Polygon', ring: replay.zones[1].ring }, revision: 1,
    },
    {
      objectId: 'NS23-ZONE-SE', name: 'NS23 东南段分区', parentId: facility.id, facilityId: facility.id,
      facilityName: '大涌桥路行人隧道', crs: 'facility-local-ENU', verticalDatum: 'HKPD',
      boundarySource: 'simulation', sourceAsset: facility.replay, sourceFeatureId: 'SE', areaM2: 72.837,
      geometry: { type: 'Polygon', ring: replay.zones[2].ring }, revision: 1,
    },
  ]

  let savedProfilePut: Record<string, unknown> | undefined
  let mappingRev = 0
  let mappingEntries = [
    { sourceZoneId: 'NW', zoneObjectId: 'NS23-ZONE-NW' },
    { sourceZoneId: 'MID', zoneObjectId: 'NS23-ZONE-MID' },
    { sourceZoneId: 'SE', zoneObjectId: 'NS23-ZONE-SE' },
  ]

  await page.route('**/{api,poc}/v1/**', async route => {
    const req = route.request()
    const url = new URL(req.url())
    const path = url.pathname.replace('/poc/v1', '')
    if (path === '/objects') return route.fulfill({ json: objects })
    if (path === '/objects/zones') return route.fulfill({ json: zoneProfiles })
    if (path.startsWith('/objects/zones/') && req.method() === 'PUT') {
      savedProfilePut = req.postDataJSON()
      const id = path.split('/').pop()!
      const existing = zoneProfiles.find(z => z.objectId === id) ?? zoneProfiles[0]
      return route.fulfill({ json: { ...existing, revision: existing.revision + 1 } })
    }
    if (path === '/imports/preview') {
      return route.fulfill({ json: { previewId: 'IMP-ZONE-1', items: [{ rowNo: 2, status: 'ready' }] } })
    }
    if (path.startsWith('/imports/') && path.endsWith('/commit')) {
      return route.fulfill({ status: 201, json: { batchId: 'REG-ZONE-1', objectIds: ['NS23-ZONE-NW'] } })
    }
    if (path === `/assets/${facility.replay!.assetId}/versions/${facility.replay!.version}/content`) {
      return route.fulfill({ json: replay })
    }
    if (path === '/iot/facility-zone-bindings') {
      return route.fulfill({
        json: {
          facilityId: facility.id,
          model: facility.model,
          source: facility.replay,
          revision: 1,
          canWrite: true,
          choices: [{ channelId: 'f67110c5-a491-4201-bc37-2e7ca3df9e75', pointId: 'PT-NS23-SIM-NW', deviceId: 'NS23-SIM-01', wireChannel: 'NW', parentObjectId: 'NS23-ZONE-NW' }],
          links: [{
            zoneId: 'NW',
            zoneObjectId: 'NS23-ZONE-NW',
            zoneName: 'NS23 西北段分区',
            boundarySource: 'simulation',
            channel: { channelId: 'f67110c5-a491-4201-bc37-2e7ca3df9e75', pointId: 'PT-NS23-SIM-NW', deviceId: 'NS23-SIM-01', wireChannel: 'NW', parentObjectId: 'NS23-ZONE-NW' },
          }],
        },
      })
    }
    if (path === '/measurement-points') {
      return route.fulfill({
        json: {
          total: 1,
          categories: ['模拟水深'],
          items: [{
            objectId: 'PT-NS23-SIM-NW', name: 'NS23 西北段模拟水深', category: '模拟水深',
            parentId: 'NS23-ZONE-NW', parentName: 'NS23 西北段分区',
            facilityId: facility.id, facilityName: '大涌桥路行人隧道', channel: 'NW',
          }],
        },
      })
    }
    if (path === '/iot/twin-workspace') {
      return route.fulfill({ json: { products: [], bindings: [], channelBindings: [], pointLocations: [] } })
    }
    if (path === '/scenes/facility-zone-mappings') {
      if (req.method() === 'PUT') {
        const body = req.postDataJSON()
        mappingRev = body.expectedRevision + 1
        mappingEntries = body.mappings
      }
      return route.fulfill({
        json: {
          facilityId: facility.id,
          model: facility.model,
          source: facility.replay,
          sourceKind: 'scenario-simulation',
          unit: 'm',
          revision: mappingRev,
          canPublish: true,
          migrationBasis: 'NS23 首次设施分区对象统一映射',
          availableZones: zoneProfiles,
          mappings: replay.zones.map(z => {
            const m = mappingEntries.find(e => e.sourceZoneId === z.id)
            const p = zoneProfiles.find(item => item.objectId === m?.zoneObjectId)
            return {
              sourceZoneId: z.id, sourceNameZh: z.zh, sourceNameEn: z.en,
              zoneObjectId: m?.zoneObjectId, zoneName: p?.name, boundarySource: p?.boundarySource,
              pointId: `PT-NS23-SIM-${z.id}`, deviceId: 'NS23-SIM-01', wireChannel: z.id,
            }
          }),
        },
      })
    }
    if (path === '/runs') return route.fulfill({ json: { items: [], nextCursor: null } })
    if (path === '/scenes') return route.fulfill({ json: [] })
    return route.fallback()
  })

  // 1. P05 查看与编辑设施分区空间范围
  await page.goto('/data/registry')
  await expect(page.getByTestId('registry-catalog-table')).toContainText('NS23-ZONE-NW')
  await expect(page.getByTestId('registry-catalog-table')).toContainText('模拟划分')
  await page.getByTestId('registry-catalog-edit-NS23-ZONE-NW').click()
  await expect(page.getByTestId('registry-zone-boundary-source')).toBeVisible()
  await page.getByTestId('registry-zone-import-replay').click()
  await page.getByTestId('registry-direct-save').click()
  await expect.poll(() => savedProfilePut?.boundarySource).toBe('simulation')

  // 2. P09 设施分区显示台账分区对象编号，且测点布点沿父子关系继承设施模型
  await page.goto('/iot/twin-unify')
  await expect(page.getByTestId('p09-facility-bindings')).toContainText('NS23-ZONE-NW')
  await expect(page.getByTestId('p09-facility-bindings')).toContainText('沿父子关系继承')
  await expect(page.getByTestId('p09-facility-bindings')).toContainText('0.346 m')

  // 3. P16 展开并发布设施分区成果映射修订
  await page.goto('/scenes/studio')
  await page.getByTestId('p16-facility-zone-mapping-toggle').click()
  await expect(page.getByTestId('p16-zone-map-select-NW')).toHaveValue('NS23-ZONE-NW')
  await page.getByTestId('p16-zone-map-publish').click()
  await expect(page.getByTestId('p16-zone-map-saved')).toContainText('修订 1')
})
