import { fixtureSetup, setupStateFixture, setupPath } from './official-runtime'
import { expect, test } from '@playwright/test'
import { buildRegistryXlsxBytes } from '../src/utils/dataTemplates'

test.describe('V1.0.6 全平台新建入口、标准数据模板、admin 顶部切岗与去硬编码回归', () => {
  test('admin 全流程：新建自定义项目、P05 顶部切岗与 5 行表头 XLSX 回读、P06 上传资产、桥梁项目 P07/P08/P15 去硬编码新建及 P21 双岗隔离', async ({ page }) => {
    let currentRole = 'project_admin'
    let currentProjectId = 'PRJ-SHATIN'
    const projects: Array<Record<string, unknown>> = [
      {
        projectId: 'PRJ-SHATIN', name: '香港沙田防洪示范项目', nameEn: 'Sha Tin', caseId: 'water',
        spatial: { originLon: 114.1917, originLat: 22.3819, localCrs: 'SHATIN-ENU', verticalDatum: 'DEMO-Z', cellSizeM: 5, defaultView: {} },
      },
      {
        projectId: 'PRJ-BRIDGE', name: '城市桥梁结构健康监测项目', nameEn: 'Urban Bridge', caseId: 'bridge',
        spatial: { originLon: 121.5, originLat: 31.28, localCrs: 'BRIDGE-ENU', verticalDatum: 'LOCAL-Z', cellSizeM: null, defaultView: {} },
      },
    ]
    const assets: Array<Record<string, unknown>> = []
    const products: Array<Record<string, unknown>> = []
    const templates: Array<Record<string, unknown>> = []
    const plans: Array<Record<string, unknown>> = []

    const adminSession = () => ({
      accountId: 'POC-INTEGRATOR',
      username: 'wd.zhang@tongji.edu.cn',
      displayName: '张卫东',
      orgUnit: '系统集成组',
      role: currentRole,
      allowedRoles: ['project_admin', 'iot_engineer', 'operator', 'viewer'],
      projectId: currentProjectId,
      projectIds: projects.map(p => String(p.projectId)),
      siteMode: 'fixed',
    })

    await page.route('**/{api,poc}/v1/**', async route => {
      const req = route.request()
      const url = new URL(req.url())
      const path = url.pathname
    if (path === '/poc/v1/project-setup') return route.fulfill({ json: setupStateFixture(currentProjectId) })
    if (setupPath.test(path)) {
      const setup = fixtureSetup(currentProjectId)
      return route.fulfill(setup ? { json: setup } : { status: 404, json: { code: 'NOT_FOUND' } })
    }
      const method = req.method()

      if (path.endsWith('/auth/me')) return route.fulfill({ json: adminSession() })
      if (path.endsWith('/auth/login') && method === 'POST') {
        const body = req.postDataJSON() as { role?: string; projectId?: string }
        if (body.role) currentRole = body.role
        if (body.projectId) currentProjectId = body.projectId
        return route.fulfill({ json: adminSession() })
      }
      if (path.endsWith('/projects') && method === 'GET') {
        return route.fulfill({ json: { items: projects } })
      }
      if (path.endsWith('/projects') && method === 'POST') {
        const body = req.postDataJSON() as Record<string, unknown>
        const created = {
          projectId: body.projectId,
          name: body.name,
          nameEn: body.nameEn,
          caseId: body.caseId,
          spatial: {
            originLon: body.originLon,
            originLat: body.originLat,
            localCrs: body.localCrs,
            verticalDatum: body.verticalDatum,
            cellSizeM: body.cellSizeM ?? null,
            defaultView: body.defaultView ?? {},
          },
        }
        projects.push(created)
        return route.fulfill({ status: 201, json: created })
      }
      if (path.endsWith('/objects')) {
        return route.fulfill({
          json: [
            { objectId: `AREA-${currentProjectId}`, parentId: null, kind: 'area', name: '工程总区' },
            { objectId: 'PT-01', parentId: `AREA-${currentProjectId}`, kind: 'point', name: '监测点-01' },
          ],
        })
      }
      if (path.endsWith('/open/assets')) {
        return route.fulfill({ json: assets })
      }
      if (path.includes('/assets/') && path.includes('/versions/') && method === 'PUT') {
        const match = /\/assets\/([^/]+)\/versions\/([^/]+)$/.exec(path)
        const meta = {
          assetId: decodeURIComponent(match?.[1] ?? 'GIS-SCENE'),
          version: decodeURIComponent(match?.[2] ?? '1'),
          byteSize: (req.postDataBuffer()?.byteLength ?? 42),
          sha256: 'a'.repeat(64),
          mediaType: url.searchParams.get('mediaType') ?? 'application/json',
        }
        assets.push(meta)
        return route.fulfill({ status: 201, json: meta })
      }
      if (path.endsWith('/iot/twin-bindings')) {
        return route.fulfill({ json: { products, bindings: [] } })
      }
      if (path.endsWith('/iot/tasks') && method === 'GET') {
        return route.fulfill({ json: [] })
      }
      if (path.endsWith('/iot/templates')) {
        if (method === 'GET') return route.fulfill({ json: templates })
        const rule = req.postDataJSON()
        templates.push(rule)
        return route.fulfill({ status: 201, json: rule })
      }
      if (path.endsWith('/iot/products') && method === 'POST') {
        const body = req.postDataJSON()
        expect(body.template).toBeUndefined()
        expect(body.templateRef).toEqual({ templateId: 'BRIDGE-CRACK-MM', version: '1' })
        const rule = templates.find(item => item.templateId === body.templateRef.templateId && item.version === body.templateRef.version)
        const created = {
          productId: body.productId,
          version: body.version,
          dictionaryCode: body.dictionaryCode,
          template: rule,
        }
        products.push(created)
        return route.fulfill({ status: 201, json: created })
      }
      if (path.endsWith('/services')) {
        return route.fulfill({ json: [{ serviceId: 'STRUCT-DEMO', serviceVersion: 'demo.1', mode: 'fixture', kind: 'structure', requiredAssets: [], available: true }] })
      }
      if (path.endsWith('/plans') && method === 'GET') {
        return route.fulfill({ json: plans })
      }
      if (path.endsWith('/plans') && method === 'POST') {
        const body = req.postDataJSON() as Record<string, unknown>
        plans.push(body)
        return route.fulfill({ status: 201, json: body })
      }
      if (path.endsWith('/plans/search') && method === 'POST') {
        return route.fulfill({
          json: {
            status: 'matched',
            items: plans.map(p => ({
              planId: p.planId, version: p.version, clause: p.clause, source: p.source, validUntil: p.validUntil, condition: p.condition,
            })),
          },
        })
      }
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'stub' } })
    })

    // 0. 首次打开默认采用浅色主题（未预置 localStorage）
    await page.goto('/projects/list')
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'light')

    // 1. P01: 新建通用自定义项目
    await page.getByTestId('p01-create-project').click()
    await page.getByTestId('p01-new-id').fill('PRJ-TUNNEL-01')
    await page.getByTestId('p01-new-name').fill('城市综合管廊示范工程')
    await page.getByTestId('p01-new-lon').fill('113.14')
    await page.getByTestId('p01-new-lat').fill('23.21')
    await expect(page.getByTestId('p01-new-case')).toHaveValue('')
    await page.getByTestId('p01-new-case').fill('   ')
    await page.getByTestId('p01-new-submit').click()
    await expect(page.getByText('请输入业务标签', { exact: true })).toBeVisible()
    expect(projects.some(project => project.projectId === 'PRJ-TUNNEL-01')).toBe(false)
    await page.getByTestId('p01-new-case').fill('管廊监测')
    await expect(page.getByTestId('p01-new-crs')).toHaveValue('')
    await expect(page.getByTestId('p01-new-datum')).toHaveValue('')
    await page.getByTestId('p01-new-submit').click()
    await expect(page.getByText('请输入高程基准', { exact: true })).toBeVisible()
    await page.getByTestId('p01-new-crs').fill('TUNNEL-LOCAL')
    await page.getByTestId('p01-new-datum').fill('TUNNEL-Z')
    await page.getByTestId('p01-new-submit').click()
    await expect(page.getByTestId('p01-created-alert')).toBeVisible()
    expect(projects.find(project => project.projectId === 'PRJ-TUNNEL-01')?.caseId).toBe('管廊监测')

    // 2. P05: 从只读切回工程与数据管理，再验证批量导入。
    await page.goto('/data/registry')
    await expect(page.getByTestId('registry-catalog-table')).toContainText('PT-01')
    await page.getByTestId('workspace-role-viewer').click()
    await expect(page.getByTestId('role-action-guard')).toBeVisible()
    await page.getByTestId('workspace-role-project_admin').click()
    await expect(page.getByTestId('role-action-guard')).toHaveCount(0)
    await page.getByTestId('registry-open-import').click()
    await expect(page.getByTestId('template-bar-registry')).toBeVisible()
    await page.getByTestId('tpl-spec-btn').click()
    await expect(page.getByText('基础台账导入规范')).toBeVisible()
    await page.getByRole('button', { name: '知道了' }).click()
    const xlsxBytes = buildRegistryXlsxBytes({ projectId: 'PRJ-SHATIN', rootParentId: 'AREA-PRJ-SHATIN' })
    await page.getByTestId('registry-file').setInputFiles({
      name: 'is3-registry-template.xlsx',
      mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
      buffer: Buffer.from(xlsxBytes),
    })
    await expect(page.getByTestId('registry-import-dialog').getByText('FAC-NEW-01')).toBeVisible()
    await expect(page.getByTestId('registry-import-dialog').getByText('PT-NEW-01')).toBeVisible()
    await page.getByRole('button', { name: '关闭导入窗口' }).click()

    // 2b. P04 与 P03：均以管理主表为主界面，新建/导入通过弹窗触发
    await page.goto('/data/dictionaries')
    await expect(page.getByTestId('p04-catalog')).toBeVisible()
    await expect(page.getByTestId('p04-new')).toBeEnabled()
    await expect(page.getByTestId('p04-import-json')).toBeEnabled()

    await page.goto('/space/twins')
    await expect(page.getByTestId('p03-open-create')).toBeEnabled()

    // 3. P06: 上传并登记受控文件资产（模板条已收拢进上传抽屉）
    await page.goto('/data/explorer')
    await page.getByTestId('p06-upload-open').click()
    await expect(page.getByTestId('template-bar-asset')).toBeVisible()
    await expect(page.getByTestId('p06-upload-id')).toHaveValue('')
    await expect(page.getByTestId('p06-upload-version')).toHaveValue('')
    await page.getByTestId('p06-upload-id').fill('GIS-SCENE')
    await page.getByTestId('p06-upload-version').fill('1')
    await page.getByTestId('p06-upload-file').setInputFiles({
      name: 'scene.json',
      mimeType: 'application/json',
      buffer: Buffer.from(JSON.stringify({ schemaVersion: '1', originLon: 121.5, originLat: 31.28 })),
    })
    await page.getByTestId('p06-upload-submit').click()
    await expect(page.getByTestId('p06-upload-success')).toBeVisible()

    // 4. 切换至桥梁项目，验证 P07/P08/P15 管理列表为主 + 弹窗导入/新建
    currentProjectId = 'PRJ-BRIDGE'
    await page.goto('/iot/products?catalog=gateway')
    await expect(page.getByTestId('role-action-guard')).toBeVisible()
    await page.getByTestId('workspace-role-iot_engineer').click()
    await expect(page.getByTestId('role-action-guard')).toHaveCount(0)
    await page.getByTestId('p07-template-tab').click()
    await page.getByTestId('p07-new-template').click()
    await page.getByTestId('p07-template-id').fill('BRIDGE-CRACK-MM')
    await page.getByTestId('p07-template-field').fill('raw_crack')
    await page.getByTestId('p07-template-source').fill('mm')
    await page.getByTestId('p07-template-target').fill('mm')
    await page.getByTestId('p07-template-submit').click()
    await expect(page.getByTestId('p07-template-catalog')).toContainText('BRIDGE-CRACK-MM')
    await page.getByTestId('p07-gateway-tab').click()
    await page.getByTestId('p07-register-gateway').click()
    await page.getByTestId('p07-prod-id').fill('PROD-BRG-CRACK')
    await page.getByTestId('p07-prod-ver').fill('2')
    await page.getByTestId('p07-prod-name').fill('桥梁裂缝计')
    await page.getByTestId('p07-prod-dict').fill('mon_bridge_test')
    await page.getByTestId('p07-prod-topic').fill('bridge/test')
    await page.getByTestId('p07-prod-template').getByRole('combobox').click()
    await page.getByRole('option', { name: 'BRIDGE-CRACK-MM · v1', exact: true }).click()
    await page.getByTestId('p07-prod-submit').click()
    await expect(page.getByTestId('p07-product')).toContainText('PROD-BRG-CRACK · v2')

    // P08 主界面展示已激活绑定管理表，点击「+ 新增试采与报文导入」弹出模板与导入弹窗
    await page.goto('/iot/onboarding')
    await expect(page.getByTestId('p08-bindings-table')).toBeVisible()
    await page.getByTestId('p08-open-sandbox').click()
    await expect(page.getByTestId('p08-import-frames')).toBeVisible()
    await expect(page.getByTestId('template-bar-telemetry')).toBeVisible()
    await page.getByRole('button', { name: '关闭', exact: true }).click()

    // P15 在桥梁项目下支持批量导入弹窗与新建预案抽屉
    await page.goto('/knowledge/graph')
    await expect(page.getByTestId('workspace-role-operator')).toBeVisible()
    await page.getByTestId('workspace-role-operator').click()
    await page.getByTestId('p15-import').click()
    await expect(page.getByTestId('template-bar-plan')).toBeVisible()
    await page.getByRole('button', { name: '取消' }).click()
    await page.getByTestId('p15-new-plan').click()
    await page.getByTestId('p15-form-id').fill('PLAN-BRG-01')
    await page.getByTestId('p15-form-hazard').fill('桥梁位移')
    await page.getByTestId('p15-form-clause').fill('桥梁位移告警复核')
    await page.getByTestId('p15-form-condition').fill('位移超过工程阈值')
    await page.getByTestId('p15-form-source').fill('桥梁巡检流程')
    await page.getByTestId('p15-form-body').fill('核对位移传感器测量值并登记巡检结果。')
    await page.getByTestId('p15-form-until').fill('2028-06-01T10:00:00+08:00')
    await page.getByTestId('p15-form-submit').click()
    await expect(page.getByTestId('p15-plan-table')).toContainText('PLAN-BRG-01')

    // P12 具备通用「+ 新建推演任务」抽屉
    await page.goto('/tasks/runs')
    await expect(page.getByTestId('p12-new-run')).toBeVisible()

    // P21 独立审批由获授权的账号从工作台进入
    currentProjectId = 'PRJ-SHATIN'
    await page.goto('/duty/issuance')
    await expect(page.getByTestId('role-action-guard')).toBeVisible()
    await expect(page.getByTestId('role-action-guard').getByRole('button')).toHaveCount(0)
    await expect(page.getByTestId('workspace-role-authorizer')).toHaveCount(0)
    await expect(page.getByTestId('role-action-guard')).toContainText('草拟与批准由不同账号完成')

    // 5. 全局 Cesium 视口左下角 Logo 隐藏核验（全局 CSS 规则）
    const cesiumHidden = await page.evaluate(() => {
      const probe = document.createElement('div')
      probe.className = 'cesium-widget-credits'
      document.body.appendChild(probe)
      const display = getComputedStyle(probe).display
      probe.remove()
      return display
    })
    expect(cesiumHidden).toBe('none')
  })
})
