import { existsSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'

const root = fileURLToPath(new URL('../', import.meta.url))
const app = resolve(root, 'services/is3-web')
const requireFromApp = createRequire(resolve(app, 'package.json'))
const ts = requireFromApp('typescript')
const spec = JSON.parse(readFileSync(resolve(root, 'ui-routes-spec.json'), 'utf8'))
const routes = readFileSync(resolve(app, 'src/router/routes.ts'), 'utf8')
const all = process.argv.includes('--all')
const required = new Set(all ? spec.pages.map(item => item.pageId) : spec.firstVerticalSlice.pages)

for (const { pageId, routePath, componentFile } of spec.pages) {
  const stem = componentFile.replace(/^src\/views\//, '').replace(/\.vue$/, '')
  const declared = routes.split('\n').find(line => line.includes(`['${pageId}'`))
  if (!declared?.includes(`'${routePath}', '${stem}'`)) throw new Error(`Route ${pageId} differs from ui-routes-spec.json`)
  if (required.has(pageId) && !existsSync(resolve(app, componentFile))) throw new Error(`Missing component for ${pageId}`)
}

const auth = spec.authRoute
if (!auth?.public || !existsSync(resolve(app, auth.componentFile))
    || !routes.split('\n').some(line => line.includes(`path: '${auth.routePath}'`) && line.includes('public: true'))) {
  throw new Error('公开登录路由未按规格注册')
}
const designRoutes = new Map(spec.magicPathDesignBaseline.map(item => [item.pageId, item]))
for (const item of [{ ...auth, pageId: 'AUTH' }, { pageId: 'HOME', routePath: '/' }, ...spec.pages]) {
  if (designRoutes.get(item.pageId)?.routePath !== item.routePath) {
    throw new Error(`路由 ${item.routePath} 缺少 MagicPath 定稿映射`)
  }
}
if (designRoutes.size !== spec.pages.length + 3 || !designRoutes.get('SPEC')?.revisionId) {
  throw new Error('设计系统与页面定稿未覆盖全部业务页面和公共设计')
}

function readKeys(file) {
  const src = ts.createSourceFile(file, readFileSync(resolve(app, file), 'utf8'), ts.ScriptTarget.Latest, true)
  for (const statement of src.statements) {
    if (!ts.isVariableStatement(statement)) continue
    const init = statement.declarationList.declarations[0].initializer
    if (init && ts.isObjectLiteralExpression(init)) return init.properties.map(item => item.name.getText(src)).sort()
  }
  throw new Error(`No locale table in ${file}`)
}

const zh = readKeys('src/locales/zh-CN.ts')
const en = readKeys('src/locales/en-US.ts')
if (JSON.stringify(zh) !== JSON.stringify(en)) throw new Error('Shared locale keys differ')
console.log(`${spec.pages.length} route declarations, ${required.size} required page components, ${zh.length} shared keys in both locales`)
