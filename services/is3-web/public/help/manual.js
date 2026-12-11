'use strict'

function openLinkedExample() {
  const example = document.getElementById(location.hash.slice(1))
  if (example instanceof HTMLDetailsElement && example.classList.contains('dag-example')) {
    example.open = true
  }
}
openLinkedExample()
window.addEventListener('hashchange', openLinkedExample)

function updateOperationNavigation() {
  const navigation = document.querySelector('.operation-toc')
  if (!navigation) return
  const hash = location.hash || '#matrix'
  const target = document.getElementById(hash.slice(1))
  if (target?.classList.contains('operation-bookmark')) {
    target.closest('section')?.scrollIntoView({ behavior: 'instant' })
  }
  const group = target?.closest('.operation-group')?.id
  for (const link of navigation.querySelectorAll('a')) {
    if (link.hash === hash) link.setAttribute('aria-current', 'location')
    else link.removeAttribute('aria-current')
  }
  for (const details of navigation.querySelectorAll('details')) {
    if (details.dataset.operationGroup === group) details.open = true
  }
}
updateOperationNavigation()
window.addEventListener('load', updateOperationNavigation, { once: true })
window.addEventListener('hashchange', updateOperationNavigation)

const mode = document.querySelector('[data-help-theme]')
if (mode) {
  const apply = theme => {
    document.documentElement.dataset.helpTheme = theme
    mode.textContent = theme === 'dark' ? '浅色' : '深色'
    mode.setAttribute('aria-label', theme === 'dark' ? '切换为浅色主题' : '切换为深色主题')
  }
  let theme = 'light'
  try { if (localStorage.getItem('is3.help.theme') === 'dark') theme = 'dark' } catch {}
  apply(theme)
  mode.addEventListener('click', () => {
    theme = theme === 'dark' ? 'light' : 'dark'
    apply(theme)
    try { localStorage.setItem('is3.help.theme', theme) } catch {}
  })
}

for (const link of document.querySelectorAll('[data-download-asset]')) {
  if (location.protocol === 'file:') continue
  link.addEventListener('click', async event => {
    event.preventDefault()
    if (link.getAttribute('aria-busy') === 'true') return
    const status = link.parentElement.querySelector('[data-download-status]')
    link.setAttribute('aria-busy', 'true')
    status.textContent = '正在准备下载…'
    try {
      const session = await fetch('/api/v1/auth/me', { cache: 'no-store', credentials: 'same-origin' })
      if (session.status === 401) {
        status.textContent = '请先登录工作台，再返回本页下载。'
        return
      }
      if (!session.ok) throw new Error('无法读取会话')
      const { accountId, projectId, role } = await session.json()
      if (projectId !== link.dataset.project) {
        status.textContent = '请在工作台切换到此案例的示范项目，再重试。'
        return
      }
      const asset = encodeURIComponent(link.dataset.downloadAsset)
      const version = encodeURIComponent(link.dataset.downloadVersion)
      const file = await fetch(`/api/v1/assets/${asset}/versions/${version}/content`, {
        cache: 'no-store',
        credentials: 'same-origin',
        headers: { 'X-IS3-Session-Context': [accountId, projectId, role].join(':') },
      })
      if (file.status === 401) {
        status.textContent = '请先登录工作台，再返回本页下载。'
        return
      }
      if (file.status === 409) {
        status.textContent = '工作台会话已切换，请核对当前项目后重试。'
        return
      }
      if (!file.ok) throw new Error('无法读取资料包')
      const bytes = await file.arrayBuffer()
      const hash = await crypto.subtle.digest('SHA-256', bytes)
      const calculated = Array.from(new Uint8Array(hash), byte => byte.toString(16).padStart(2, '0')).join('')
      if (calculated !== link.dataset.sha256 || bytes.byteLength !== Number(link.dataset.bytes)) {
        throw new Error('资料包校验失败')
      }
      const url = URL.createObjectURL(new Blob([bytes], {type: 'application/zip'}))
      const save = document.createElement('a')
      save.href = url
      save.download = link.download
      document.body.append(save)
      save.click()
      save.remove()
      setTimeout(() => URL.revokeObjectURL(url), 1000)
      status.textContent = '资料包已校验，浏览器开始下载。'
    } catch {
      status.textContent = '无法读取资料包，请稍后重试。'
    } finally {
      link.removeAttribute('aria-busy')
    }
  })
}

document.querySelectorAll('.copy').forEach(button => {
  button.addEventListener('click', async () => {
    const code = button.parentElement.querySelector('code')
    try {
      await navigator.clipboard.writeText(code.textContent)
      button.textContent = '已复制'
    } catch {
      const range = document.createRange()
      range.selectNodeContents(code)
      const selection = window.getSelection()
      selection.removeAllRanges()
      selection.addRange(range)
      button.textContent = '请按复制键'
    }
    setTimeout(() => { button.textContent = '复制' }, 2200)
  })
})
