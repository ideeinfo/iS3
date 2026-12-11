import type { components } from '../../generated/platform.openapi'

export type AccessUser = components['schemas']['R1AccessUser']
export type AccessMember = components['schemas']['ProjectMember']
export type AccessOrganization = components['schemas']['R1Organization']

export const humanRoles = ['project_admin', 'iot_engineer', 'operator', 'authorizer', 'viewer'] as const
const names: Record<string, [string, string]> = {
  project_admin: ['工程管理员', 'Project administrator'],
  iot_engineer: ['物联工程师', 'IoT engineer'],
  operator: ['业务运行员', 'Operator'],
  authorizer: ['独立签发人', 'Authorizer'],
  viewer: ['查看者', 'Viewer'],
  worker: ['任务调度服务', 'Worker'],
  adapter: ['设备接入服务', 'Adapter'],
  config_assistant: ['配置助手', 'Configuration assistant'],
  iot_ingest_bot: ['物联接入机器人', 'IoT ingest bot'],
  ai_assistant: ['智能体服务', 'AI assistant'],
}

export function roleName(role: string, t: (zh: string, en: string) => string) {
  return names[role] ? t(...names[role]) : role
}

export function conflictsWith(role: string, selected: string[]) {
  return role === 'operator' && selected.includes('authorizer') || role === 'authorizer' && selected.includes('operator')
}
