import { expect, test } from '@playwright/test'
import { fixtureSession, fixtureSetup, setupPath } from './official-runtime'

test('配置文件须显式填写业务标签与设施锚点，修正后才可预检', async ({ page }) => {
  await fixtureSession(page, ['project_admin'], 'fixed', 'water')
  await page.route('**/{api,poc}/v1/open/assets', route => route.fulfill({ json: [] }))
  await page.route('**/{api,poc}/v1/project-setup/preview', route => route.fulfill({ json: { valid: true, issues: [], capabilities: ['scene'] } }))
  await page.goto('/projects/list')
  const editor = page.getByTestId('p01-setup')
  await editor.getByRole('button', { name: '查看配置' }).click()
  await page.getByTestId('setup-version').fill('candidate')
  const upload = (doc: unknown) => editor.locator('input[type=file]').setInputFiles({
    name: 'setup.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify(doc)),
  })
  const valid = fixtureSetup('PRJ-SHATIN')
  for (const schemaVersion of [1, 2]) {
    const flat = { ...valid, schemaVersion, profile: { ...valid.profile, surveyedFacility: {
      ...valid.profile.surveyedFacility, anchor: undefined, longitude: 7, latitude: 46, heightHKPD: 310,
    } } }
    await upload(flat)
    await expect(editor.getByRole('alert')).toContainText('profile.surveyedFacility.anchor')
    await expect(page.getByTestId('setup-preview')).toBeDisabled()
  }
  await upload({ ...valid, profile: { ...valid.profile, caseId: '　' } })
  await expect(editor.getByRole('alert')).toContainText('profile.caseId')
  await upload(valid)
  await page.getByTestId('setup-preview').click()
  await expect(page.getByTestId('setup-publish')).toBeEnabled()
  await upload({ ...valid, profile: { ...valid.profile, surveyedFacility: null } })
  await expect(editor.getByRole('alert')).toContainText('profile.surveyedFacility.anchor')
  await expect(page.getByTestId('setup-publish')).toBeDisabled()
})

test('桥梁工程读取已发布修订，缺失和损坏配置不会回落到示范算例', async ({ page }) => {
  const snapshotRequests: string[] = []
  page.on('request', request => {
    if (new URL(request.url()).pathname.startsWith('/poc/v1/assets/PROJECT-SETUP/')) snapshotRequests.push(request.url())
  })
  await fixtureSession(page, ['project_admin'], 'fixed', 'bridge')
  const setup = fixtureSetup('PRJ-BRIDGE')
  const replacement = {
    ...setup.runs[0],
    body: { ...setup.runs[0].body, runId: 'CONFIG-FILE-ONLY' },
  }
  let response: 'ok' | 'missing' | 'invalid' = 'ok'
  await page.route(setupPath, route => {
    if (response === 'missing') return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } })
    return route.fulfill({ json: response === 'ok' ? { ...setup, runs: [replacement] } : { schemaVersion: 5 } })
  })
  await page.route('**/{api,poc}/v1/runs{,?*}', route => route.fulfill({ json: { items: [], nextCursor: null } }))
  await page.goto('/tasks/runs')
  await expect(page.getByTestId('runs-tree')).toContainText('CONFIG-FILE-ONLY')
  await expect(page.getByTestId('runs-tree')).not.toContainText('R-B01')
  for (const failure of ['missing', 'invalid'] as const) {
    response = failure
    await page.reload()
    await expect(page.getByTestId('runs-empty')).toBeVisible()
    await expect(page.getByTestId('runs-tree')).toHaveCount(0)
  }
  expect(snapshotRequests).toEqual([])
})

test('空白工程支持非案例坐标范围、跨会话服务端草稿、预检差异、发布与切回', async ({ page }) => {
  await fixtureSession(page, ['project_admin'], 'fixed', 'water')
  let activeProjectId = 'PRJ-NANJING-01'
  let currentVersion: string | undefined
  let generation = 0
  const publishedDocs = new Map<string, Record<string, unknown>>()
  const history: Array<{ version: string; sha256: string; author: string; publishedAt: string }> = []
  let savedDraft: {
    baseGeneration: number
    revisionVersion: string
    configuration: Record<string, unknown>
    updatedBy: string
    updatedAt: string
  } | null = null

  await page.route('**/{api,poc}/v1/projects', route => route.fulfill({
    json: {
      items: [{
        projectId: activeProjectId,
        name: '南京河西滨江管廊示范工程',
        nameEn: 'Nanjing Hexi Utility Corridor',
        caseId: 'utility-corridor',
        spatial: { originLon: 118.7265, originLat: 32.0085, localCrs: 'ENU-NANJING-01', verticalDatum: 'EGM2008', cellSizeM: null, defaultView: {} },
      }],
    },
  }))
  await page.route('**/{api,poc}/v1/auth/me', route => route.fulfill({
    json: {
      accountId: 'POC-INTEGRATOR',
      username: 'wd.zhang@tongji.edu.cn',
      displayName: '张卫东',
      orgUnit: '系统集成组',
      role: 'project_admin',
      allowedRoles: ['project_admin', 'viewer'],
      projectId: activeProjectId,
      projectIds: [activeProjectId],
      siteMode: 'fixed',
    },
  }))
  await page.route('**/{api,poc}/v1/objects', route => route.fulfill({
    json: [{ objectId: `AREA-${activeProjectId}`, parentId: null, kind: 'area', name: '南京河西总区' }],
  }))
  await page.route('**/{api,poc}/v1/open/assets', route => route.fulfill({ json: [] }))
  await page.route('**/{api,poc}/v1/project-setup', route => route.fulfill({
    json: {
      generation,
      currentVersion,
      canReadDocument: true,
      capabilities: currentVersion ? ['scene'] : [],
      history,
    },
  }))
  await page.route(setupPath, route => {
    const doc = currentVersion ? publishedDocs.get(currentVersion) : undefined
    return route.fulfill(doc ? { json: doc } : { status: 404, json: { code: 'NOT_FOUND' } })
  })
  await page.route('**/{api,poc}/v1/project-setup/draft', async route => {
    const method = route.request().method()
    if (method === 'GET') {
      return route.fulfill({
        json: savedDraft
          ? { hasDraft: true, currentGeneration: generation, stale: savedDraft.baseGeneration !== generation, ...savedDraft }
          : { hasDraft: false, currentGeneration: generation, stale: false },
      })
    }
    if (method === 'PUT') {
      const body = route.request().postDataJSON() as { baseGeneration: number; revisionVersion?: string; configuration: Record<string, unknown> }
      savedDraft = {
        baseGeneration: body.baseGeneration,
        revisionVersion: body.revisionVersion ?? '',
        configuration: body.configuration,
        updatedBy: 'wd.zhang@tongji.edu.cn',
        updatedAt: '2026-12-10T05:00:00Z',
      }
      return route.fulfill({
        json: { hasDraft: true, currentGeneration: generation, stale: savedDraft.baseGeneration !== generation, ...savedDraft },
      })
    }
    savedDraft = null
    return route.fulfill({ json: { hasDraft: false, currentGeneration: generation, stale: false } })
  })
  await page.route('**/{api,poc}/v1/project-setup/preview', route => {
    const body = route.request().postDataJSON() as { version: string; configuration?: Record<string, unknown> }
    return route.fulfill({
      json: {
        valid: true,
        issues: [],
        changes: [
          { group: 'layers', id: 'scene/studioMode', action: currentVersion ? 'changed' : 'added' },
          { group: 'layers', id: 'GIS/extent', action: currentVersion ? 'changed' : 'added' },
        ],
      },
    })
  })
  await page.route('**/{api,poc}/v1/project-setup/publications', route => {
    const body = route.request().postDataJSON() as { version: string; configuration?: Record<string, unknown> }
    if (body.configuration) publishedDocs.set(body.version, body.configuration)
    currentVersion = body.version
    generation += 1
    if (!history.some(item => item.version === body.version)) {
      history.unshift({ version: body.version, sha256: 'a'.repeat(64), author: 'wd.zhang@tongji.edu.cn', publishedAt: '2026-12-10T05:05:00Z' })
    }
    savedDraft = null
    return route.fulfill({
      json: { generation, currentVersion, canReadDocument: true, capabilities: ['scene'], history },
    })
  })

  await page.goto('/projects/list')
  await expect(page.getByTestId('p01-root-area')).toContainText('AREA-PRJ-NANJING-01')
  await expect(page.getByTestId('setup-checklist')).toContainText('AREA-PRJ-NANJING-01')

  await page.getByTestId('setup-toggle').click()
  await page.getByTestId('setup-version').fill('spatial.1')
  await page.getByTestId('setup-extent-radius').fill('1500')
  await expect(page.getByTestId('setup-extent-area')).toContainText('km²')
  await page.getByTestId('setup-save-draft').click()
  await expect(page.getByTestId('setup-draft-badge')).toContainText('服务端草稿已保存')

  // 刷新后应自动恢复草稿与 1500m 半径
  await page.reload()
  await expect(page.getByTestId('setup-draft-badge')).toBeVisible()
  await page.getByTestId('setup-toggle').click()
  await expect(page.getByTestId('setup-version')).toHaveValue('spatial.1')
  await expect(page.getByTestId('setup-extent-radius')).toHaveValue('1500')

  // 预检并核对差异表，随后发布 spatial.1
  await page.getByTestId('setup-preview').click()
  await expect(page.getByTestId('setup-diff-table')).toContainText('GIS/extent')
  await page.getByTestId('setup-publish').click()
  await expect(page.getByTestId('setup-active-version')).toContainText('spatial.1')

  // 修改半径再发布 spatial.2，然后对 spatial.1 预检差异并确认切回
  await page.getByTestId('setup-version').fill('spatial.2')
  await page.getByTestId('setup-extent-radius').fill('2000')
  await page.getByTestId('setup-preview').click()
  await page.getByTestId('setup-publish').click()
  await expect(page.getByTestId('setup-active-version')).toContainText('spatial.2')

  await page.getByTestId('setup-preview-rollback-spatial.1').click()
  await expect(page.getByTestId('setup-rollback-preview')).toContainText('spatial.1')
  await page.getByTestId('setup-confirm-rollback').click()
  await expect(page.getByTestId('setup-active-version')).toContainText('spatial.1')
})
