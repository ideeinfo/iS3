import type { FileMeta } from '../views/projects/projectCatalog'

/**
 * 将文件名或标题清洗为规范的 ASCII 逻辑编号。
 * 若输入不含 ASCII 字母数字（例如纯中文名），自动回退为 PREFIX-YYYYMMDD-XXXX。
 */
export function generateSemanticId(prefix: string, hint?: string, maxLen = 32): string {
  const cleanPrefix = prefix.toUpperCase().replace(/[^A-Z0-9_-]/g, '').slice(0, 12) || 'ITEM'
  const stem = (hint ?? '')
    .replace(/\.[^.]+$/, '')
    .toUpperCase()
    .replace(/[^A-Z0-9_-]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .replace(/-{2,}/g, '-')

  if (stem.length >= 2) {
    if (stem.startsWith(`${cleanPrefix}-`) || stem === cleanPrefix) {
      return stem.slice(0, maxLen)
    }
    return `${cleanPrefix}-${stem}`.slice(0, maxLen).replace(/-+$/, '')
  }

  const now = new Date()
  const ymd = `${now.getFullYear()}${String(now.getMonth() + 1).padStart(2, '0')}${String(now.getDate()).padStart(2, '0')}`
  const rand = Math.random().toString(36).slice(2, 6).toUpperCase()
  return `${cleanPrefix}-${ymd}-${rand}`.slice(0, maxLen)
}

/**
 * 为已上传文件名生成简洁资产逻辑编号（不强行加前缀，若为纯中文则用 FILE-YYYYMMDD-XXXX）。
 */
export function generateAssetIdFromFileName(fileName: string, fallbackPrefix = 'FILE'): string {
  const stem = fileName
    .replace(/\.[^.]+$/, '')
    .toUpperCase()
    .replace(/[^A-Z0-9_-]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .replace(/-{2,}/g, '-')
    .slice(0, 32)
  if (stem.length >= 2) return stem
  return generateSemanticId(fallbackPrefix)
}

/**
 * 从已有版本字符串列表中计算下一个递增整数版本号（如 '1' -> '2'）。
 */
export function nextNumericVersion(existingVersions: Iterable<string | number | null | undefined>): string {
  let maxVer = 0
  for (const raw of existingVersions) {
    if (raw == null) continue
    const match = String(raw).trim().match(/^(?:v|V)?(\d+)$/)
    if (match) {
      const n = Number.parseInt(match[1], 10)
      if (Number.isFinite(n) && n > maxVer) maxVer = n
    }
  }
  return String(maxVer + 1)
}

/**
 * 根据当前工程已有文件清单，自动为指定 assetId 计算下一个版本号。
 */
export function nextAssetVersion(
  existingFiles: Array<Pick<FileMeta, 'assetId' | 'version'>>,
  assetId: string,
): string {
  const target = String(assetId).trim().toUpperCase()
  if (!target) return '1'
  const versions = existingFiles
    .filter(f => String(f.assetId).trim().toUpperCase() === target)
    .map(f => f.version)
  return nextNumericVersion(versions)
}

/**
 * 生成短随机业务流水编号（用于任务/事件/预案/运行等默认自动编号）。
 */
export function generateShortRunId(prefix: string): string {
  const cleanPrefix = prefix.toUpperCase().replace(/[^A-Z0-9_-]/g, '') || 'ID'
  const now = new Date()
  const stamp = `${String(now.getMonth() + 1).padStart(2, '0')}${String(now.getDate()).padStart(2, '0')}${String(now.getHours()).padStart(2, '0')}${String(now.getMinutes()).padStart(2, '0')}`
  const suffix = Math.random().toString(36).slice(2, 6).toUpperCase()
  return `${cleanPrefix}-${stamp}-${suffix}`
}
