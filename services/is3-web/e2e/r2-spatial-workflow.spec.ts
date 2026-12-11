import { randomUUID } from 'node:crypto'
import { expect, test, type Page } from '@playwright/test'
import { asBrowser } from './official-runtime'

function input(page: Page, testId: string) {
  return page.locator(`input[data-testid="${testId}"], [data-testid="${testId}"] input`)
}

function modelGlb() {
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

test('R2 空白工程上传 GLB 后通过界面配准、发布并在驾驶舱加载场景', async ({ page, baseURL }) => {
  test.setTimeout(135_000)
  const tag = randomUUID().slice(0, 8).toUpperCase()
  const projectId = 'PRJ-R2-MAP-' + tag
  const filename = 'building-' + tag + '.glb'
  const sceneId = 'SC-R2-' + tag
  let created = false
  await asBrowser(page, baseURL!)
  try {
    await page.goto('/projects/list')
    await page.getByTestId('p01-create-project').click()
    await input(page, 'p01-new-id').fill(projectId)
    await input(page, 'p01-new-name').fill('R2 场景验收 ' + tag)
    await input(page, 'p01-new-case').fill('材料场地')
    await input(page, 'p01-new-lon').fill('121.5')
    await input(page, 'p01-new-lat').fill('31.2')
    await input(page, 'p01-new-crs').fill('ENU')
    await input(page, 'p01-new-datum').fill('WGS84')
    await page.getByTestId('p01-new-submit').click()
    await expect(page.getByTestId('p01-created-alert')).toBeVisible()
    created = true
    await page.getByTestId('p01-switch-created').click()
    await expect.poll(async () => (await (await page.request.get('/poc/v1/auth/me')).json()).projectId).toBe(projectId)

    await page.goto('/space/models')
    await page.getByTestId('p02-spatial-upload-open').click()
    await page.getByTestId('p06-upload-file').setInputFiles({ name: filename, mimeType: 'model/gltf-binary', buffer: modelGlb() })
    await page.getByTestId('p06-upload-submit').click()
    await expect(page.getByTestId('p06-upload-success')).toBeVisible()
    const files = await (await page.request.get('/poc/v1/open/assets')).json()
    const model = files.find((file: { fileName: string }) => file.fileName === filename)
    expect(model).toBeTruthy()
    await page.goto('/space/models')
    await page.getByTestId('p02-spatial-registration-open').click()
    const dialog = page.getByTestId('p02-spatial-registration')
    await expect(dialog.getByTestId('spatial-layer-viewport')).toHaveAttribute('data-loaded-layers', '1', { timeout: 30_000 })
    const heading = input(page, 'p02-registration-headingDeg')
    await heading.fill('22')
    await heading.press('Tab')
    await page.getByTestId('p02-registration-save').click()
    await expect(page.getByTestId('p02-registration-revision')).toContainText('1')
    const pose = await page.request.get('/poc/v1/assets/' + model.assetId + '/versions/' + model.version + '/spatial-registration')
    expect(pose.status()).toBe(200)
    const persisted = await pose.json()
    expect(persisted.anchor.headingDeg).toBe(22)
    expect(persisted.matrix).toHaveLength(16)

    await page.goto('/scenes/studio')
    const studio = page.getByTestId('p16-spatial-studio')
    await expect(studio).toBeVisible()
    await studio.getByTestId('p16-spatial-asset-select').click()
    await page.getByRole('option').filter({ hasText: filename }).click()
    await studio.getByTestId('p16-spatial-add-layer').click()
    await expect(studio.getByTestId('spatial-layer-viewport')).toHaveAttribute('data-loaded-layers', '1', { timeout: 30_000 })
    await input(page, 'p16-spatial-scene-id').fill(sceneId)
    await studio.getByTestId('p16-spatial-save-draft').click()
    await studio.getByTestId('p16-spatial-publish').click()
    await expect(studio.getByTestId('p16-spatial-status')).toContainText('已发布')
    const setup = await (await page.request.get('/poc/v1/project-setup')).json()
    expect(setup.generation).toBe(0)
    const scene = await (await page.request.get('/poc/v1/scenes/' + sceneId + '/versions/1')).json()
    expect(scene.spatialLayers[0].anchor.headingDeg).toBe(22)
    expect(scene.spatialLayers[0].asset.assetId).toBe(model.assetId)

    await page.goto('/scenes/cockpit')
    const cockpit = page.getByTestId('p17-spatial-cockpit')
    await expect(cockpit.getByTestId('p17-spatial-scene-tag')).toContainText(sceneId)
    await expect(cockpit.getByTestId('spatial-layer-viewport')).toHaveAttribute('data-loaded-layers', '1', { timeout: 30_000 })
  } finally {
    if (created) expect((await page.request.post('/poc/v1/projects/' + projectId + '/archive', { timeout: 7_000 })).status()).toBe(200)
  }
})
