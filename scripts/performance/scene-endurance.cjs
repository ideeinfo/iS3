// 由 scene-baseline.cjs --metal 调用。保持原就绪条件和网络限制，单独保存硬件长测。
const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const { performance } = require('node:perf_hooks')

async function gpuProcess(dev) {
  const { processInfo } = await dev.send('SystemInfo.getProcessInfo')
  const gpu = processInfo.find(item => item.type === 'GPU')
  assert.ok(Number.isSafeInteger(gpu?.id) && gpu.id > 0, '未找到本次 Chromium 的 GPU 进程')
  // macOS 的 rss 以 KiB 计。这里仅统计该进程的常驻内存，不等于显存。
  const rssKiB = Number(execFileSync('/bin/ps', ['-p', String(gpu.id), '-o', 'rss='], { encoding: 'utf8' }).trim())
  assert.ok(Number.isFinite(rssKiB) && rssKiB > 0, '无法读取 GPU 进程内存')
  return { id: gpu.id, rssKiB }
}

async function renderer(page) {
  return page.getByTestId('p17-water-viewport').locator('canvas').evaluate(canvas => {
    const context = canvas.getContext('webgl2')
    const ext = context?.getExtension('WEBGL_debug_renderer_info')
    return ext ? context.getParameter(ext.UNMASKED_RENDERER_WEBGL) : ''
  })
}

module.exports = async ({ browser, session, sample, report, save, prepare, pathFor, ready, interact, switchTo, sleep }) => {
  const { c, page, api } = await session(sample, 'viewer')
  const dev = await browser.newBrowserCDPSession()
  try {
    report.renderer = '待核实'
    const setup = await (await api.get('/api/v1/project-setup')).json()
    assert.equal(setup.currentVersion, 'flood.2')
    await page.setViewportSize({ width: 3840, height: 2160 })
    const read = await prepare(c, page)
    page.on('pageerror', error => report.errors.push({ type: error.name }))
    page.on('crash', () => report.errors.push({ type: 'crash' }))
    let mode = 'cockpit'
    const response = await page.goto(pathFor(mode), { waitUntil: 'domcontentloaded', timeout: 90000 })
    assert.ok(response.ok() && response.headers()['cf-ray'])
    const firstMs = Math.round(await ready(page, mode))
    report.renderer = await renderer(page)
    assert.match(report.renderer, /Metal Renderer: Apple /)
    const info = await page.evaluate(() => ({
      viewport: [innerWidth, innerHeight, devicePixelRatio],
      bundle: [...document.scripts].find(s => s.src.includes('/assets/index-'))?.src.split('/').pop(),
    }))
    assert.ok(info.bundle)
    assert.deepEqual(info.viewport, [3840, 2160, 1])
    report.samples.push({ ...info, project: sample, version: setup.currentVersion, firstMs })
    const gpu = await gpuProcess(dev)
    const start = performance.now()
    const elapsed = () => Math.round(performance.now() - start)
    // 每十分钟在驾驶舱回放九分钟，在四屏联动一分钟。使用同一浏览器文档共十二轮。
    for (let k = 0; k <= 720; k++) {
      await sleep(Math.max(0, 10000 * k - elapsed()))
      const next = k % 60 < 54 ? 'cockpit' : 'wall'
      const row = { k, mode: next }
      if (mode !== next) {
        mode = next
        row.switchMs = await switchTo(page, mode)
        if (mode === 'cockpit') assert.equal(await renderer(page), report.renderer)
      }
      row.operationMs = await interact(page, mode)
      if (mode === 'cockpit') {
        row.depth = (await page.getByTestId('p17-simulated').innerText()).trim()
        assert.ok(['0.140 m', '0.310 m'].includes(row.depth))
        const last = report.stability.at(-1)
        if (last?.mode === mode) assert.notEqual(row.depth, last.depth, '切帧后模拟水深未改变')
      }
      if (k % 3 === 0) {
        row.resources = await read()
        const current = await gpuProcess(dev)
        row.gpuRssKiB = current.rssKiB
        row.gpuRestarted = current.id !== gpu.id
      }
      row.elapsedMs = elapsed()
      report.stability.push(row)
      if (k % 3 === 0) {
        save()
        assert.equal(row.gpuRestarted, false, 'GPU 进程重启')
        assert.equal(row.resources.lost, 0, '发生上下文丢失')
        // 允许刚卸载时仍有异步清理，切换后半分钟按基准复查。
        if (k % 6 === 3) assert.equal(row.resources.detachedGl, 0, '脱离画布的上下文未释放')
        assert.equal(report.errors.length, 0)
      }
      if (k % 30 === 0) console.log('持续运行', row.elapsedMs, '毫秒', mode)
    }
    report.finished = new Date().toISOString()
  } catch (error) {
    report.errors.push({ type: error.name, k: report.stability.length })
    throw error
  } finally {
    save()
    await dev.detach()
    await c.close()
  }
}
