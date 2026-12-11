import { PlatformError } from './platformClient'

type Translate = (zh: string, en: string) => string

const messages: Record<string, [string, string]> = {
  FORBIDDEN_SCOPE: ['当前岗位或工程范围没有这项权限。', 'Your current role or project scope does not permit this action.'],
  SOD_VIOLATION: ['业务运行员与独立签发人不能由同一账号兼任。', 'Operator and authorizer cannot be assigned to the same account.'],
  CYCLE_DETECTED: ['上级节点不能是自身或自己的下属节点。', 'A parent cannot be the item itself or one of its descendants.'],
  ORG_NOT_EMPTY: ['该组织仍有下属组织或成员。', 'The organization still has subunits or members.'],
  ORG_CONFLICT: ['同级组织名称或组织代码已存在。', 'The organization name or code already exists.'],
  PROTECTED_PROJECT: ['官方示范工程已锁定，不能归档。', 'The protected official project cannot be archived.'],
  PARENT_ARCHIVED: ['请先恢复上级对象。', 'Restore the parent object first.'],
  LAST_PLATFORM_ADMIN: ['系统必须保留至少一名启用的平台管理员。', 'Keep at least one active platform administrator.'],
  SELF_DISABLE: ['不能停用当前登录账号。', 'You cannot disable the account you are signed in with.'],
  USERNAME_CONFLICT: ['该登录名已存在。', 'This username is already in use.'],
  INVALID_CURRENT_PASSWORD: ['当前密码错误。', 'The current password is incorrect.'],
  INVALID_PASSWORD: ['密码至少 8 个字符，须包含字母和数字。', 'Use at least 8 characters with letters and digits.'],
  FOLDER_EXISTS: ['此目录已存在。', 'This folder already exists.'],
  FOLDER_NOT_FOUND: ['目标目录不存在。', 'The destination folder does not exist.'],
  ASSET_DELETED: ['请先从回收站恢复该版本。', 'Restore this version from the recycle bin first.'],
  REFERENCED_OBJECT: ['对象仍被引用，无法停用。', 'This object is still referenced and cannot be deactivated.'],
  ASSET_IN_USE: ['文件仍被引用，无法移入回收站。', 'This file is still referenced and cannot be recycled.'],
  OIDC_DISCOVERY_FAILED: ['无法读取有效的 OIDC Discovery，请检查 Issuer 地址。', 'OIDC discovery failed. Verify the issuer URL.'],
}

export function r1Error(error: unknown, t: Translate) {
  if (error instanceof PlatformError) {
    const localized = messages[error.code]
    return localized ? t(...localized) : t(error.message, error.code + (error.fields.length ? ' · ' + error.fields.join(', ') : ''))
  }
  return t('操作未完成，请重试。', 'The operation could not be completed. Retry to continue.')
}

export interface ResourceReference {
  type: string
  id: string
  label: string
}

export function resourceReferences(error: unknown): ResourceReference[] {
  if (!(error instanceof PlatformError) || error.status !== 409 || !error.details || typeof error.details !== 'object') return []
  const value = (error.details as { references?: unknown }).references
  return Array.isArray(value) ? value.filter((row): row is ResourceReference =>
    row && typeof row === 'object' && ['type', 'id', 'label'].every(field => typeof row[field] === 'string')) : []
}
