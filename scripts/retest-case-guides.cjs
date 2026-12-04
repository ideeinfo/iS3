const { chromium, expect } = require('../services/is3-web/node_modules/@playwright/test')
const { readFileSync, writeFileSync, mkdirSync } = require('node:fs')
const { createHash } = require('node:crypto')
const { execFileSync } = require('node:child_process')
const { join } = require('node:path')
const origin = process.env.IS3_GUIDE_WEB || 'http://127.0.0.1:28380'
const out = process.env.IS3_GUIDE_REPORT
if (!out) throw Error('通过 IS3_GUIDE_REPORT 指定证据输出目录')
const bundleDir = process.env.IS3_GUIDE_PACKS || join(out, 'downloads')
const registrationOnly = process.argv.includes('--registration-only')
const password = process.env.IS3_AUTH_SEED_PASSWORD
if (!password) throw Error('通过环境变量提供本机沙箱登录口令')
const prefix = process.env.IS3_GUIDE_PREFIX || 'REBUILD-' + Date.now().toString(36).slice(-6).toUpperCase()
const opts = (key, ...rest) => execFileSync('unzip', ['-p', join(bundleDir, 'is3-' + key + '-configuration.zip'), ...rest], { maxBuffer: 128 * 1024 * 1024 })
const asset = (assets, path) => execFileSync('unzip', ['-p', assets, path], { maxBuffer: 64 * 1024 * 1024 })

async function downloadBundle(browser, key) {
  mkdirSync(bundleDir, { recursive: true })
  const page = await browser.newPage({ acceptDownloads: true })
  try {
    await page.goto(origin + '/help/index.html')
    const link = page.locator('#download-' + key + ' a[download]')
    const status = page.locator('#download-' + key + ' [data-download-status]')
    await link.click()
    await expect(status).toHaveText('请先登录工作台，再返回本页下载。')
    const projectId = await link.getAttribute('data-project')
    const login = await page.request.post(origin + '/poc/v1/auth/login', {
      headers: { Origin: origin },
      data: { mode: 'password', username: 'admin', password, role: 'integrator', projectId },
    })
    expect(login.status()).toBe(200)
    const [download] = await Promise.all([page.waitForEvent('download', { timeout: 90000 }), link.click()])
    const filename = join(bundleDir, 'is3-' + key + '-configuration.zip')
    await download.saveAs(filename)
    const bytes = readFileSync(filename)
    expect(createHash('sha256').update(bytes).digest('hex')).toBe(await link.getAttribute('data-sha256'))
    await expect(status).toHaveText('资料包已校验，浏览器开始下载。')
  } finally { await page.close() }
}

async function testCase(browser, key) {
  const id = prefix + '-' + key.toUpperCase()
  const folder = join(out, key)
  mkdirSync(folder, { recursive: true })
  const project = JSON.parse(opts(key, '01-project.json'))
  const filenames = execFileSync('unzip', ['-Z1', join(bundleDir, 'is3-' + key + '-configuration.zip')], {encoding:'utf8'}).trim().split(/\r?\n/)
  const templates = filenames.filter(name => /^06[a-z]?-template.*\.json$/.test(name)).map(name => JSON.parse(opts(key, name)))
  const products = filenames.filter(name => /^06[a-z]?-product.*\.json$/.test(name)).map(name => {
    const product = JSON.parse(opts(key, name))
    const rule = templates.find(item => item.templateId === product.templateRef.templateId && item.version === product.templateRef.version)
    if (!rule) throw Error('Template absent from example data package')
    return { ...product, template: rule }
  })
  const product = products[0]
  const packageFile = join(folder, '02-assets.zip')
  writeFileSync(packageFile, opts(key, '02-assets.zip'))
  const setup = JSON.parse(asset(packageFile, 'project-setup.json'))
  const sourceInventory = JSON.parse(opts(key, '08-source-inventory.json')).sources
  const csv = opts(key, '05-registry.csv').toString().replaceAll('AREA-NEW-PROJECT', 'AREA-' + id)
  const dicts = filenames.filter(name => /^0[34][a-z]?-dictionary.*\.json$/.test(name))
  const productFor = row => {
    const channel = setup.iot.channels?.find(item => item.channel === row.channel)
    return channel ? products.find(item => item.productId === channel.productId && item.version === channel.productVersion) : product
  }
  const c = await browser.newContext({ viewport: { width: 1512, height: 982 }, locale: 'zh-CN', acceptDownloads: true })
  const page = await c.newPage()
  page.setDefaultTimeout(12000)
  const errors = []
  page.on('pageerror', e => errors.push(e.message))
  let step = '登录'
  page.on('response', async r => {
    const path = new URL(r.url()).pathname
    if (!path.startsWith('/poc/v1/') || r.status() < 400 || ['GET','HEAD'].includes(r.request().method())) return
    const body = await r.json().catch(() => ({}))
    console.log(key, step, r.status(), path, body.code ?? '', body.message ?? '')
  })
  const tid = id => page.getByTestId(id)
  const input = id => tid(id).and(page.locator('input')).or(tid(id).locator('input'))
  const fill = (id, value) => input(id).fill(String(value))
  const button = label => page.getByRole('button', { name: label, exact: true })
  const capture = name => page.screenshot({ path: join(folder, name + '.png'), animations: 'disabled' })
  const goto = path => page.goto(origin + path)
  const option = async (control, name) => {
    await control.click()
    await page.getByRole('option', { name, exact: typeof name === 'string' }).last().click()
  }
  const watched = (path, meth, action, status) => {
    const response = page.waitForResponse(r => new URL(r.url()).pathname.includes(path) && r.request().method() === meth)
    return Promise.all([response, action()]).then(async ([r]) => {
      if (status != null && r.status() !== status) {
        const err = await r.json().catch(() => ({}))
        throw Error(meth + ' ' + path + ' 返回 ' + r.status() + ' · ' + (err.code ?? '') + ' ' + (err.message ?? ''))
      }
      return r
    })
  }
  const role = async next => {
    const active = tid('active-role')
    if (await active.getAttribute('data-role') === next) return
    const choice = tid(`workspace-role-${next}`)
    if (!(await choice.isVisible())) {
      const group = {integrator:'project',data:'project',iot:'iot',adapter:'iot',research:'operations',
        duty:'operations',field:'operations',worker:'operations',viewer:'read',authorizer:'approval'}[next]
      await page.locator('#is3-role-group-' + group).click()
    }
    await choice.click()
    await expect(active).toHaveAttribute('data-role', next)
  }
  const ok = (stage) => console.log(key, id, stage)
  try {
    await goto('/login')
    await fill('login-username', 'admin')
    await fill('login-password', password)
    await tid('login-submit').click()
    await expect(page).not.toHaveURL(/\/login/)
    step = '01 新建项目'
    await goto('/projects/list')
    await tid('p01-create-project').click()
    for (const [name, value] of [['id',id],['name',project.name + '配置样本'],['name-en',project.nameEn],
      ['lon',project.originLon],['lat',project.originLat],['crs',project.localCrs],['datum',project.verticalDatum]]) {
      await fill('p01-new-' + name, value)
    }
    await tid('p01-new-case').fill(process.env.IS3_GUIDE_BUSINESS_TAG || key)
    if (project.cellSizeM) await page.getByPlaceholder('5.0').fill(String(project.cellSizeM))
    await watched('/poc/v1/projects', 'POST', () => tid('p01-new-submit').click(), 201)
    await expect(tid('p01-created-alert')).toBeVisible()
    await capture('01-created')
    await tid('p01-switch-created').click()
    await expect(tid('p01-current-project')).toContainText(id)
    const blank = await (await page.request.get(origin + '/poc/v1/objects')).json()
    expect(blank.map(item => item.objectId)).toEqual(['AREA-' + id])
    ok(step)

    step = '02 登记资料'
    await goto('/data/explorer')
    await tid('p06-bundle-open').click()
    await expect(tid('p06-bundle-file')).toBeEnabled()
    await tid('p06-bundle-file').setInputFiles(packageFile)
    await expect(tid('p06-bundle-list')).toContainText('PROJECT-SETUP', { timeout: 75000 })
    await tid('p06-bundle-submit').click()
    await expect(tid('p06-bundle-done')).toHaveText('资料已暂存', { timeout: 75000 })
    await expect(tid('p06-bundle-list').getByText('待登记', { exact: true })).toHaveCount(0)
    await expect(tid('p06-bundle-publish')).toBeDisabled()
    const head = await page.request.get(origin + '/poc/v1/project-setup')
    expect(head.status()).toBe(200)
    expect((await head.json()).currentVersion ?? null).toBeNull()
    await capture('02-staged')
    await tid('p06-bundle-preview').click()
    await expect(tid('p06-bundle-diff')).toBeVisible({ timeout: 75000 })
    await expect(tid('p06-bundle-publish')).toBeEnabled()
    await capture('02-preflight')
    await tid('p06-bundle-publish').click()
    await expect(tid('p06-bundle-done')).toHaveText('配置已生效', { timeout: 75000 })
    await expect(tid('p06-bundle-list').getByRole('row').filter({ hasText: 'PROJECT-SETUP' })).toContainText('已生效')
    await capture('03-active')
    const published = await page.request.get(origin + '/poc/v1/project-setup')
    expect(published.status()).toBe(200)
    const revision = (await published.json()).currentVersion
    expect(revision).toBe('1')
    await tid('p06-bundle-panel').getByRole('button', { name: '关闭', exact: true }).click()
    for (const source of sourceInventory) {
      const read = await page.request.get(origin + '/poc/v1/assets/' + source.assetId + '/versions/1/content', { timeout: 75000 })
      expect(read.status()).toBe(200)
      const bytes = await read.body()
      expect(bytes.length).toBe(source.byteSize)
      expect(createHash('sha256').update(bytes).digest('hex')).toBe(source.sha256)
      await read.dispose()
    }
    ok(step)

    if (registrationOnly) {
      expect(errors).toEqual([])
      return { key, status: 'passed', id, revision, verifiedSources: sourceInventory.length }
    }
    step = '03 发布字典'
    await role('data')
    await goto('/data/dictionaries')
    for (const filename of dicts) {
      await tid('p04-import-json').click()
      await page.locator('input[type=file][accept*=".json"]').setInputFiles({ name: filename, mimeType: 'application/json', buffer: opts(key, filename) })
      await tid('p04-check').click()
      await watched('/poc/v1/dictionaries', 'POST', () => tid('p04-publish').click(), 201)
      await expect(tid('p04-state')).toContainText('已发布')
      await capture(filename.includes('telemetry') ? '05-telemetry-dictionary' : '04-main-dictionary')
      await page.keyboard.press('Escape')
    }
    ok(step)

    step = '04 导入台账'
    await goto('/data/registry')
    await tid('registry-open-import').click()
    await tid('registry-file').setInputFiles({ name: 'registry.csv', mimeType: 'text/csv', buffer: Buffer.from(csv) })
    await watched('/poc/v1/imports/preview', 'POST', () => tid('registry-preview').click(), 200)
    await expect(tid('registry-approve-all')).toBeVisible()
    await tid('registry-approve-all').click()
    await capture('06-registry-preview')
    const commit = await watched('/commit', 'POST', () => tid('registry-commit').click(), 201)
    const imported = await commit.json()
    expect(imported.objectIds).toHaveLength(csv.trim().split(/\r?\n/).length - 1)
    await page.keyboard.press('Escape')
    await expect(tid('registry-catalog-table')).toContainText(setup.runs[0].body.objectId)
    await capture('07-registry-stored')
    if (setup.registry?.importSample) {
      await tid('registry-open-import').click()
      await tid('registry-load-sample').click()
      await expect(tid('registry-import-dialog')).toContainText(setup.registry.importSample.assetId)
      await watched('/poc/v1/imports/preview', 'POST', () => tid('registry-preview').click(), 200)
      await page.getByRole('button', { name: '关闭导入窗口' }).click()
      await capture('07a-registry-sample')
    }
    if (setup.objectDatasets?.length) {
      const spec = setup.objectDatasets[0]
      const manifest = JSON.parse(asset(packageFile,'assets.json')).assets
      const file = manifest.find(row=>row.assetId === spec.asset.assetId && row.version === spec.asset.version)
      const loaded = JSON.parse(asset(packageFile,file.path))
      const rows = spec.rowsField ? loaded[spec.rowsField] : loaded
      const object = rows[0][spec.objectField]
      const rowCount = rows.filter(row=>row[spec.objectField] === object).length
      await role('viewer')
      await goto('/data/explorer')
      await tid('p06-objects').click()
      await tid('p06-object-'+object).click()
      await expect(tid('p06-dataset-table').locator('tbody tr')).toHaveCount(rowCount)
      await capture('07b-linked-dataset')
    }
    ok(step)

    step = '05 发布模型'
    await role('data')
    await goto('/space/models')
    await expect(tid('p02-viewport')).toHaveAttribute('data-state','ready',{timeout:25000})
    await page.getByLabel('模型编号', { exact: true }).fill(setup.twin.model)
    await watched('/poc/v1/models/jobs', 'POST', () => tid('p02-submit').click(), 202)
    await expect(tid('p02-state')).toHaveAttribute('data-state','published')
    await capture('08-model-published')
    const raw = sourceInventory.find(source => source.bundlePath.toLowerCase().endsWith('.fbx'))
    if (raw) {
      const rawJob = 'FBX-' + key.toUpperCase()
      await tid('p02-source').click()
      await page.getByRole('option', { name: raw.assetId, exact: true }).click()
      await tid('p02-source-format').click()
      await page.getByRole('option', { name: 'FBX', exact: true }).click()
      await page.getByLabel('作业编号', {exact:true}).fill(rawJob)
      await page.getByLabel('模型编号', {exact:true}).fill(raw.assetId + '-GLB')
      await watched('/poc/v1/models/jobs', 'POST', () => tid('p02-submit').click(), 202)
      await expect(tid('p02-job-directory')).toContainText('ufbx-', {timeout:150000})
      const jobs = await (await page.request.get(origin + '/poc/v1/models/jobs')).json()
      const job = jobs.find(job => job.jobId === rawJob)
      expect(job.state).toBe('published')
      expect(job.sourceSha256).toBe(raw.sha256)
      const uri = origin + '/poc/v1/assets/' + job.outputAsset.assetId + '/versions/' + job.outputAsset.version + '/content'
      const output = await page.request.get(uri)
      expect(output.status()).toBe(200)
      const glb = await output.body()
      expect(glb.toString('ascii',0,4)).toBe('glTF')
      expect(createHash('sha256').update(glb).digest('hex')).toBe(job.outputSha256)
      const gltf = JSON.parse(glb.toString('utf8',20,20+glb.readUInt32LE(12)).trim())
      const triangles = gltf.meshes.reduce((sum,mesh) => sum + mesh.primitives.reduce((n,p) => n + gltf.accessors[p.indices].count / 3,0),0)
      if (key === 'bridge') { expect(gltf.meshes).toHaveLength(501); expect(triangles).toBe(1133367) }
      await output.dispose()
      await tid('p02-show-output').click()
      await expect(tid('p02-viewport')).toHaveAttribute('data-state','ready',{timeout:90000})
      await expect(tid('p02-bytes')).toContainText(job.outputAsset.assetId)
      await expect(tid('p02-state')).toHaveAttribute('data-state','published')
      await capture('08-converted-model')
      writeFileSync(join(out,key,'model-conversion.json'),JSON.stringify({
        project:id,source:job.sourceAsset,sourceSha256:raw.sha256,output:job.outputAsset,sha256:job.outputSha256,
        bytes:glb.length,meshes:gltf.meshes.length,triangles,converter:job.converter},null,2))
    }
    if (key === 'bridge') {
      await tid('p02-composite-tab').click()
      await expect(tid('p02-composite-viewport')).toHaveAttribute('data-state','ready',{timeout:75000})
      await expect(tid('p02-composite-viewport')).toHaveAttribute('data-gis-basemap','ready',{timeout:75000})
      const modelBytes = sourceInventory.filter(source => source.bundlePath.endsWith('.fbx'))
        .reduce((size, source) => size + source.byteSize, 0)
      await expect(tid('p02-bytes')).toHaveText(modelBytes + ' B · ' + setup.profile.modelLayers
        .map(layer => layer.assetId + ' v' + layer.version).join(' + '))
      await capture('08-model-source')
    }
    if (setup.profile.registration.checkPoints?.length) {
      const check = setup.profile.registration.checkPoints[0]
      await tid('p02-compare').click()
      const residual = Math.hypot(...check.after.map((value,index) => value-check.target[index]))
      await expect(tid('p02-residual')).toHaveText(residual.toFixed(4)+' m')
      await capture('08a-registration-check')
    }
    ok(step)

    step = '06 登记设备产品'
    await role('iot')
    await goto('/iot/products')
    await tid('p07-template-tab').click()
    for (const rule of templates) {
      await tid('p07-new-template').click()
      for (const [name,value] of [['id',rule.templateId],['version',rule.version],['field',rule.field],['source',rule.sourceUnit],
        ['target',rule.targetUnit],['factor',rule.factor],['offset',rule.offset]]) await fill('p07-template-' + name, String(value))
      await watched('/poc/v1/iot/templates','POST',()=>tid('p07-template-submit').click(),201)
      await expect(tid('p07-template-catalog')).toContainText(rule.templateId)
    }
    await page.getByRole('button',{name:'物联产品',exact:true}).click()
    for (const product of products) {
      await tid('p07-new-product').click()
      for (const [id, value] of [['id',product.productId],['ver',product.version],['name',product.name],
        ['dict',product.dictionaryCode],['topic',product.topic]]) await fill('p07-prod-' + id, value)
      await option(tid('p07-prod-template'), product.template.templateId + ' · v' + product.template.version)
      await watched('/poc/v1/iot/products','POST',()=>tid('p07-prod-submit').click(),201)
      await expect(tid('p07-catalog')).toContainText(product.productId)
      await capture('09-product')
    }
    ok(step)

    step = '07 试采和激活'
    await goto('/iot/onboarding')
    await tid('p08-open-sandbox').click()
    const sample = page.getByTestId('p08-sandbox-dialog')
    const uploadTelemetry = async (pointId, row, prepare) => {
      const product=productFor(row)
      const filename = row.deviceId + '.ndjson'
      const source = opts(key, 'telemetry/' + filename)
      const frames = source.toString().trim().split(/\r?\n/).map(line=>JSON.parse(line))
      await sample.locator('input[type=file]').setInputFiles({ name:filename, mimeType:'application/x-ndjson',
        buffer:source })
      await expect(input('p08-gen-device')).toHaveValue(row.deviceId)
      await expect(input('p08-gen-channel')).toHaveValue(frames[0].channel)
      if (!prepare) return frames.length
      await option(tid('p08-gen-point'),new RegExp('^' + pointId + ' · '))
      await option(tid('p08-gen-product'),product.name + ' · ' + product.productId + ' v' + product.version)
      await expect(tid('p08-inherited-template')).toContainText(product.template.templateId)
      return frames.length
    }
    for (const [index, [point, row]] of Object.entries(setup.iot.points).entries()) {
      await uploadTelemetry(point, row, true)
      const preview = await watched('/poc/v1/iot/previews','POST',()=>tid('p08-gen-preview').click(),200)
      const values = await preview.json()
      expect(Number(values.samples[0].value)).toBeCloseTo(row.raw * productFor(row).template.factor + (productFor(row).template.offset ?? 0), 8)
      if (index === 0) await capture('10-telemetry-preview')
      await watched('/poc/v1/iot/bindings','POST',()=>tid('p08-gen-activate').click(),201)
      if (index === 0) await capture('11-telemetry-bindings')
    }
    await page.keyboard.press('Escape')
    ok(step)

    step = '08 上报报文'
    await role('adapter')
    await tid('p08-open-sandbox').click()
    for (const [index, [point, row]] of Object.entries(setup.iot.points).entries()) {
      const count = await uploadTelemetry(point,row,false)
      const ingest = await watched('/poc/v1/observations','POST',()=>tid('p08-gen-ingest').click(),null)
      if (![200,201,202].includes(ingest.status())) throw Error('上报失败 ' + ingest.status())
      await expect(tid('p08-import-receipt')).toHaveCount(count)
      if (index === 0) await capture('12-telemetry-ingested')
    }
    await page.keyboard.press('Escape')
    ok(step)

    step = '08a 回读时序'
    await role('viewer')
    await goto('/iot/signal-lab')
    if (setup.iot.signal) {
      const selector = page.getByTestId('p10-point-picker')
      if (setup.iot.signal.mode !== 'all') {
        await expect(selector).toBeVisible()
        await option(selector, new RegExp('^' + Object.keys(setup.iot.points)[0] + ' · '))
      }
      await fill('p10-from',setup.iot.signal.from)
      await fill('p10-to',setup.iot.signal.to)
    }
    await watched('/poc/v1/observations','GET',()=>tid('p10-refresh').click(),200)
    await expect(tid('p10-chart')).toBeVisible({ timeout: 15000 })
    const firstPoint = Object.keys(setup.iot.points)[0]
    await expect(tid('p10-values')).toContainText(firstPoint)
    await expect(tid('p10-values').locator('[data-state="observed"]').first()).toBeVisible()
    await capture('12-signal-readback')
    ok(step)

    step = '09 关联测点构件'
    await role('iot')
    await goto('/iot/twin-unify')
    const pairs = Object.entries(setup.iot.points).filter(([index, row], position, list) =>
      list.findIndex(([, other]) => other.componentId === row.componentId) === position)
    for (const [index, [point, row]] of pairs.entries()) {
      await tid('p09-point').getByTestId('point-row-' + point).click()
      await expect(tid('p09-component')).toHaveText(row.componentId)
      await watched('/poc/v1/iot/previews','POST',()=>tid('p09-preview').click(),200)
      await expect(tid('p09-value')).toContainText((row.raw * productFor(row).template.factor).toFixed(3))
      if (setup.schemaVersion >= 2 && row.anchor && !row.anchor.placement) {
        await expect(tid('p09-submit')).toBeDisabled()
        await expect(tid('p09-placement-required')).toBeVisible()
        await tid('p09-mode').getByText('GIS 地图', {exact:true}).click()
        const map = tid('p17-geographic-view')
        await expect(map).toHaveAttribute('data-state','ready')
        await tid('p09-place').click()
        const box = await tid('p17-ortho-viewport').locator('svg').boundingBox()
        if (!box) throw Error('无法读取可用于布点的正射地图')
        await page.mouse.click(box.x + box.width * .525, box.y + box.height * .522)
        await expect(tid('p09-submit')).toBeEnabled()
      }
      await watched('/iot/twin-bindings:unify','POST',()=>tid('p09-submit').click(),200)
      await expect(tid('p09-result')).toContainText('关联已生效')
      if (index === 0) await capture('13-consolidated-binding')
    }
    ok(step)

    step = '10 发布孪生组'
    await role('data')
    await goto('/space/twins')
    await tid('p03-open-create').click()
    await expect(input('p03-group')).toHaveValue(setup.twin.group)
    await watched('/poc/v1/twins/groups','POST',()=>tid('p03-create').click(),201)
    await expect(tid('p03-instances')).toBeVisible()
    await capture('14-twin-instances')
    ok(step)

    step = '11 接收成果'
    await role('research')
    await goto('/tasks/runs')
    for (const plan of setup.runs) {
      await tid('runs-tree').getByText(plan.body.runId, {exact:true}).click()
      await watched('/poc/v1/runs','POST',()=>tid('runs-start-water').click(),202)
      await expect(tid('runs-compute-state')).toHaveAttribute('data-state','succeeded')
      await watched('/collect','POST',()=>tid('runs-collect').click(),200)
      await expect(tid('runs-manifest')).toContainText(plan.result)
      await capture('15-results-' + plan.body.runId.toLowerCase())
    }
    ok(step)

    if (key === 'bridge') {
      step = '11a 节点位移与派生复演'
      await goto('/tasks/fem-compare')
      await tid('fem-sample').click()
      await expect(tid('fem-displacement')).toContainText('2.00 mm')
      await expect(tid('fem-displacement')).toContainText('3.20 mm')
      await tid('fem-recompute').click()
      await expect(tid('fem-derived')).toContainText('1.80 mm')
      await expect(tid('fem-derived')).toContainText('2.80 mm')
      await expect(tid('fem-snapshot')).toContainText('2.00 mm / 3.20 mm')
      await capture('15-bridge-node-compare')
      ok(step)
    }

    step = '12 场景装配'
    if (key === 'water') await role('data')
    await goto('/scenes/studio')
    if (key === 'water') {
      await expect(tid('p16-save')).toBeEnabled({timeout:25000})
      await expect(tid('p16-publish')).toBeDisabled()
      await watched('/versions','POST',()=>tid('p16-save').click(),201)
      await expect(tid('p16-frame-0815')).toContainText('0.140 m',{timeout:25000})
      await expect(tid('p16-frame-0830')).toContainText('0.310 m')
      await tid('p16-check-probes').click()
      const probeRows = page.locator('.p16-probe-value')
      await expect(probeRows).toHaveCount(6, { timeout: 25000 })
      for (const [index, [cell, reading]] of [
        ['284, 381', '0.310 m'], ['284, 380', '0.313 m'], ['284, 381', '0.310 m'],
        ['283, 381', '0.312 m'], ['1, 1', 'NoData'], ['284, 1', '0.000 m'],
      ].entries()) {
        await expect(probeRows.nth(index)).toContainText(cell)
        await expect(probeRows.nth(index)).toContainText(reading)
      }
      await probeRows.last().scrollIntoViewIfNeeded()
      await capture('16-grid-probes')
      await button('08:30').click()
      await fill('p16-override-depth', '0.300')
      await watched('/display-checks','POST',()=>tid('p16-verify').click(),200)
      await expect(tid('p16-publish-state')).toContainText('不一致')
      await expect(tid('p16-publish')).toBeDisabled()
      await capture('16-display-mismatch')
      await fill('p16-override-depth', '')
      await watched('/display-checks','POST',()=>tid('p16-verify').click(),200)
      await expect(tid('p16-publish')).toBeEnabled()
      await capture('16-scene-verification')
      await watched('/publish','POST',()=>tid('p16-publish').click(),200)
      await expect(tid('p16-publish-state')).toContainText('场景已发布')
      await capture('17-scene-published')
    } else {
      await expect(tid('p16-composite-studio')).toBeVisible()
      await expect(tid('p16-viewport')).toHaveAttribute('data-state', 'ready', { timeout: 75000 })
      await expect(tid('p16-viewport')).toHaveAttribute('data-gis-basemap', 'ready', { timeout: 75000 })
      await expect(tid('p16-viewport').locator('canvas').first()).toBeVisible()
      await capture('16-scene-composite')
    }
    ok(step)

    step = '13 驾驶舱'
    await goto('/scenes/cockpit')
    if (key === 'water') {
      await expect(tid('p17-water-viewport')).toHaveAttribute('data-state','ready',{timeout:30000})
      await expect(tid('p17-water-viewport')).toHaveAttribute('data-geography','ready',{timeout:30000})
      await expect(tid('p17-water-viewport')).toHaveAttribute('data-buildings','715')
      await expect(tid('p17-simulated')).toContainText('0.310 m')
      await capture('18-cockpit-baseline')
      await tid('p17-play-toggle').click()
      await expect(tid('p17-replay')).toHaveAttribute('data-frame','09:00',{timeout:25000})
      await expect(tid('p17-simulated')).toContainText('0.650 m')
      await capture('19-cockpit-playback')
      await button('地球全景').click()
      await expect(tid('p17-water-viewport')).toHaveAttribute('data-flight','earth')
      await expect(tid('p17-water-viewport')).toHaveAttribute('data-perspective','earth')
      await expect(tid('p17-water-viewport')).not.toHaveAttribute('data-flight','earth', { timeout: 15000 })
      await capture('19-earth-overview')
      if (setup.profile.surveyedFacility) {
        await button(setup.profile.surveyedFacility.buttonZh).click()
        await expect(tid('p17-water-viewport')).toHaveAttribute('data-facility-state','ready',{timeout:30000})
        await expect(tid('p17-water-viewport')).toContainText(setup.profile.surveyedFacility.nameZh)
        await expect(tid('p17-entrance')).toBeHidden()
        const micro = tid('p17-facility-replay')
        await expect(micro.getByRole('button')).toHaveCount(10)
        await expect(micro).toHaveAttribute('data-frame','08:15')
        await expect(tid('p17-facility-volume')).toHaveText('0.00 m³')
        await capture('20-ns23')
        await tid('p17-play-toggle').click()
        await expect(micro).toHaveAttribute('data-frame','08:50',{timeout:26000})
        await tid('p17-play-toggle').click()
        await micro.getByRole('button',{name:'08:50'}).click()
        await expect(tid('p17-water-viewport')).toHaveAttribute('data-wet-zones','3')
        await expect(tid('p17-facility-depths').locator('[data-zone="NW"]')).toHaveText('0.376 m')
        await expect(tid('p17-facility-volume')).toHaveText('31.79 m³')
        await capture('20-ns23-peak')
        await tid('p17-play-toggle').click()
        await expect(micro).toHaveAttribute('data-frame','09:00',{timeout:10000})
        await expect(tid('p17-facility-volume')).toHaveText('19.65 m³')
        await expect(tid('p17-play-toggle')).toHaveText('播放设施模拟')
        await capture('20-ns23-recession')
      }
      await button('回到沙田').click()
      await expect(tid('p17-water-viewport')).toHaveAttribute('data-flight','local')
      await expect(tid('p17-water-viewport')).toHaveAttribute('data-perspective','local')
      await expect(tid('p17-water-viewport')).not.toHaveAttribute('data-flight','local', { timeout: 15000 })
      await expect(tid('p17-replay')).toHaveAttribute('data-frame','09:00')
    } else {
      await expect(tid('p17-fbx')).toHaveAttribute('data-state','ready',{timeout:75000})
      await expect(tid('p17-fbx')).toHaveAttribute('data-gis-basemap','ready',{timeout:75000})
      if (setup.profile.resultBindings?.length) {
        const expected = JSON.parse(opts(key, '07-checks.json'))
        const timeline = tid('p17-metric-replay')
        for (const [index, binding] of setup.profile.resultBindings.entries()) {
          const record = Object.values(expected).find(r => r.resultId === binding.resultId)
          if (index) await option(tid('p17-metric-select'), new RegExp(binding.metricLabelZh))
          const object = binding.objects.find(item => item.id === record.objectId)
          await tid('p17-point-list').getByTestId((object?.testIdPrefix || 'point-row-') + record.objectId).click()
          for (const [i,time] of record.times.entries()) {
            await timeline.getByRole('button',{name:new RegExp(time.slice(11,16))}).click()
            await expect(tid('p17-details')).toContainText(record.values[i].toFixed(binding.decimals)+' '+record.unit)
          }
          await tid('p17-metric-play').click()
          await expect(timeline.locator('output')).toContainText(record.values.at(-1)+' '+record.unit,{timeout:10000})
          await expect(tid('p17-metric-play')).toHaveText('播放')
          await capture('18-cockpit-' + record.objectId.toLowerCase())
        }
      } else {
        const values = key === 'bridge' ? ['0.14','0.05','0.08','0.11'] : ['80.0','92.0','110.0','93.0']
        for (const [i, obj] of setup.profile.resultBinding.objects.entries()) {
          const testId = obj.testIdPrefix ? obj.testIdPrefix + obj.id : 'point-row-' + obj.id
          await tid('p17-point-list').getByTestId(testId).click()
          await expect(tid('p17-details')).toContainText(values[i])
          if (i === 0 || i === 2) await capture('18-cockpit-' + obj.id.toLowerCase())
        }
      }
    }
    if (key !== 'water') await tid('p17-layer-panel').click()
    const provenance = tid('layer-provenance')
    await provenance.locator('summary').click()
    await expect(provenance).toContainText(setup.profile.modelLayers[0].assetId)
    const readout = provenance.locator('.source-readout')
    await expect(readout).toBeVisible()
    const firstSource = readout.locator('dt').first()
    await firstSource.scrollIntoViewIfNeeded()
    await expect.poll(() => firstSource.evaluate(label => {
      const box = label.getBoundingClientRect()
      return label.contains(document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2))
    })).toBe(true)
    await capture('22-layer-provenance')
    await provenance.locator('summary').click()
    await tid('p17-ortho-mode').click()
    await expect(tid('p17-geographic-view')).toHaveAttribute('data-state','ready',{timeout:25000})
    await expect(tid('p17-geographic-view')).toHaveAttribute('data-project', id)
    await expect(tid('p17-ortho-viewport').locator('image')).toHaveAttribute('href', /^blob:/)
    await capture('20-orthophoto')
    await tid('p17-terrain-mode').click()
    await expect(tid('p17-geographic-view')).toHaveAttribute('data-state','ready',{timeout:25000})
    await expect(tid('p17-geographic-view')).toHaveAttribute('data-project', id)
    await expect(tid('p17-geographic-terrain')).toHaveAttribute('data-state','ready',{timeout:25000})
    await expect(tid('p17-terrain-canvas')).toBeVisible()
    await capture('21-terrain')
    if (setup.workflows?.offline) {
      step = '离线清单与多文件回传'
      await role('field')
      await goto('/sites/vehicle-sync')
      await watched('/offline/packages', 'POST', () => tid('p22-prepare').click(), 201)
      await watched('/offline/imports', 'POST', () => tid('p22-declare').click(), 202)
      const transfer = setup.workflows.offline.transfer
      for (let file = 0; file < transfer.files.length; file++) {
        await tid('p22-use-sample').click()
        await expect(page.locator('[data-sha-matches="true"]')).toBeVisible()
        await watched('/offline/imports/', 'PUT', () => tid('p22-upload').click(), 200)
      }
      await expect(tid('p22-batch')).toHaveAttribute('data-state','accepted')
      await input('p22-local-result').fill(transfer.resultManifest.resultId)
      await tid('p22-vehicle-read').click()
      await expect(tid('p22-local-values').locator('tbody tr')).toHaveCount(transfer.resultManifest.files.length)
      if (key === 'pump') await expect(tid('p22-local-values')).toContainText('1.08 m')
      await capture('23-offline-transfer')
    }
    if (setup.workflows?.blueprint) {
      step = '本工程蓝图与依赖预检'
      await role('data')
      await goto('/agent/studio')
      await expect(tid('p23-blueprint')).toHaveValue(new RegExp(setup.workflows.blueprint.blueprintId))
      const response = await watched('/blueprints/dry-run','POST',() => tid('p23-preview').click(),200)
      const result = await response.json()
      if (result.state !== 'dryRunPassed') throw Error('蓝图预检阻断 ' + JSON.stringify(result.pendingConfirmations))
      await capture('24-blueprint-graph')
    }
    step = '应急研判、预案匹配、独立授权与回执'
    const duty = await require('./retest-duty-workflow.cjs').verifyDutyWorkflow(page, origin, id, setup, folder)
    expect(errors).toEqual([])
    ok('完成全部基座回测')
    return { key, status: 'passed', id, duty }
  } catch (e) {
    await capture('blocked').catch(()=>{})
    const main = await page.locator('main').innerText().catch(()=> '')
    console.error(key, step, e.message, main.slice(0,2100))
    return { key, status: 'failed', step, id, error: e.message }
  } finally { await c.close() }
}
;(async () => {
  const browser = await chromium.launch({ args: ['--enable-unsafe-swiftshader', '--use-angle=swiftshader'] })
  const result = []
  try {
    const cases = process.argv.slice(2).filter(arg => arg !== '--registration-only')
    for (const key of cases.length ? cases : ['water','bridge','energy']) {
      if (!process.env.IS3_GUIDE_PACKS) await downloadBundle(browser, key)
      result.push(await testCase(browser,key))
    }
  } finally { await browser.close() }
  writeFileSync(join(out,registrationOnly ? 'registration-results.json' : 'results.json'), JSON.stringify(result,null,2))
  process.exitCode = result.some(item=>item.status !== 'passed') ? 1 : 0
})().catch(e=>{console.error(e.message);process.exitCode=1})

