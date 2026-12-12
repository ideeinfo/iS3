import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import type { Component } from 'vue'
import WorkbenchHome from '../layout/WorkbenchHome.vue'
import { useAuthStore } from '../stores/auth'

export const domains = [
  { id: 'project', zh: '时空基座', en: 'Spatiotemporal Base', navZh: '时空基座', navEn: 'Spatiotemporal' },
  { id: 'data', zh: '数据基座', en: 'Data Base', navZh: '数据基座', navEn: 'Data Base' },
  { id: 'iot', zh: '物联基座', en: 'IoT Base', navZh: '物联基座', navEn: 'IoT Base' },
  { id: 'analysis', zh: '分析基座', en: 'Analysis Base', navZh: '分析基座', navEn: 'Analysis Base' },
  { id: 'scene', zh: '数字孪生', en: 'Digital Twin', navZh: '数字孪生', navEn: 'Digital Twin' },
  { id: 'duty', zh: '应急协同', en: 'Emergency Response', navZh: '应急协同', navEn: 'Emergency' },
  { id: 'ops', zh: '系统管理', en: 'System Management', navZh: '系统管理', navEn: 'System' },
] as const

export const catalog = [
  // 1. 时空基座
  ['P01', 'project', '/projects/list', 'projects/ProjectListAndSpatialView', '项目管理与空间基准', 'Project Management & Spatial Base', '项目管理', 'Projects'],
  ['P02', 'project', '/space/models', 'space/ModelPipelineAndRegistrationView', '底图与三维模型管理', 'Basemaps & 3D Models', '底图与模型', 'Basemaps & Models'],
  // 2. 数据基座
  ['P04', 'data', '/data/dictionaries', 'data/MetaDictionaryStudioView', '项目数据字典', 'Project Data Dictionaries', '项目数据字典', 'Data Dictionaries'],
  ['P05', 'data', '/data/registry', 'data/RegistryImportWorkbenchView', '工程对象台账管理', 'Engineering Object Registry', '工程对象', 'Engineering Objects'],
  ['P06', 'data', '/data/explorer', 'data/DatasetMasterDetailExplorerView', '文件与数据管理', 'Files & Data Management', '文件与数据管理', 'Files & Data'],
  // 3. 物联基座（按产品→设备→测点绑定→物联任务→数据查看单向流程排列）
  ['P07', 'iot', '/iot/products', 'iot/IotProductAndCppGatewayView', '物联产品与边缘网关', 'IoT Products & Gateways', '物联产品', 'IoT Products'],
  ['P25', 'iot', '/iot/channels', 'iot/DeviceChannelDirectoryView', '设备管理与采集通道', 'Devices & Channels', '设备管理', 'Device Management'],
  ['P09', 'iot', '/iot/twin-unify', 'iot/TwinIotUnifiedStudioView', '测点绑定与空间布点', 'Point Binding & Placement', '测点绑定', 'Point Binding'],
  ['P08', 'iot', '/iot/onboarding', 'iot/TelemetrySandboxAndTemplateView', '物联任务与设备试采', 'IoT Tasks & Trial Sampling', '物联任务', 'IoT Tasks'],
  ['P10', 'iot', '/iot/signal-lab', 'iot/RealtimeSignalAndSpectrumLabView', '物联数据查看与频谱诊断', 'IoT Data Explorer & Signals', '数据查看', 'Data Explorer'],
  // 4. 分析基座
  ['P11', 'analysis', '/tasks/algorithms', 'tasks/AlgorithmRegistryAndAdapterView', '分析服务目录与契约', 'Analysis Services & Contracts', '分析服务', 'Analysis Services'],
  ['P12', 'analysis', '/tasks/runs', 'tasks/SimulationRunOrchestratorView', '分析任务编排与成果', 'Analysis Tasks & Results', '分析任务', 'Analysis Tasks'],
  ['P13', 'analysis', '/tasks/fem-compare', 'tasks/BridgeFemAndRecomputeCompareView', '桥梁位移有限元复算', 'Bridge Displacement Analysis', '桥梁位移分析', 'Bridge Displacement'],
  ['P15', 'analysis', '/knowledge/graph', 'knowledge/DisasterKnowledgeGraphAndPlansView', '防灾知识库与预案规则', 'Disaster Knowledge Base', '防灾知识库', 'Knowledge Base'],
  ['P14', 'analysis', '/tasks/edge-monitor', 'tasks/EdgeBoardComputeMonitorView', '边缘算力板卡监控', 'Compute & Edge Monitor', '算力监控', 'Compute Monitor'],
  // 5. 数字孪生（P03 孪生体配置纳入数字孪生首位）
  ['P03', 'scene', '/space/twins', 'space/TwinAssemblerAndCatalogView', '孪生体配置与服务目录', 'Twin Configuration & Catalog', '孪生体配置', 'Twin Configuration'],
  ['P16', 'scene', '/scenes/studio', 'scenes/SceneStudioAndVerifyGateView', '场景视图配置与核值发布', 'Scene Views & Verification', '场景视图配置', 'Scene Views'],
  ['P17', 'scene', '/scenes/cockpit', 'scenes/MultiHazardTwinCockpitView', '综合态势驾驶舱', 'Situation Cockpit', '综合态势', 'Situation Overview'],
  ['P18', 'scene', '/scenes/quad-sync', 'scenes/Quad4kSyncWallView', '多屏同步联动矩阵', 'Synchronized Views', '多屏联动', 'Linked Views'],
  // 6. 应急协同
  ['P19', 'duty', '/duty/triage', 'duty/RegionalWarningAndFacilityTriageView', '区域风险研判与设施筛查', 'Risk Triage & Screening', '风险研判', 'Risk Triage'],
  ['P20', 'duty', '/duty/plans', 'duty/CandidatePlanAndEvacuationView', '响应预案比选与疏散路径', 'Plans & Evacuation', '预案与疏散', 'Plans & Evacuation'],
  ['P21', 'duty', '/duty/issuance', 'duty/DualAuthIssuanceAndReceiptView', '双岗预警签发与终端回执', 'Issuance & Receipts', '预警签发', 'Issuance'],
  ['P22', 'duty', '/sites/vehicle-sync', 'sites/VehicleOfflineAndSyncCenterView', '车载离线同步与增量选传', 'Vehicle Offline & Sync', '车载同步', 'Vehicle Sync'],
  // 7. 系统管理
  ['P28', 'ops', '/settings/users-and-access', 'ops/UsersAndAccessControlView', '用户与访问控制', 'Users & Access Control', '用户与权限', 'Users & Access'],
  ['P26', 'ops', '/settings/data-sources', 'ops/ExternalDataSourcesView', '外部数据源配置', 'External Data Sources', '外部数据源', 'Data Sources'],
  ['P27', 'ops', '/settings/ai-models', 'ops/AiModelProvidersView', 'AI 模型配置', 'AI Model Providers', 'AI 模型配置', 'AI Models'],
  ['P23', 'ops', '/agent/studio', 'agent/AgentMcpSessionAndBlueprintView', '智能体蓝图编排与变更预览', 'Agent & Blueprint Preview', '智能体蓝图', 'Agent Blueprints'],
  ['P24', 'ops', '/ops/audit-and-shells', 'ops/ApparatusShellsAndSystemAuditView', '审计与运行诊断', 'Audit & Diagnostics', '审计与诊断', 'Audit & Diagnostics'],
] as const

const views: Partial<Record<string, () => Promise<{ default: Component }>>> = import.meta.glob<{ default: Component }>('../views/**/*.vue')
export const routes = catalog.map(([id, domain, path, file, zh, en, navZh, navEn]) => ({
  id, domain, path, zh, en, navZh, navEn, requiresIotDirectory: id === 'P25', requiresAccessAdmin: id === 'P28', component: views[`../views/${file}.vue`],
}))

const spatialRoutes = new Set(['P02', 'P09', 'P16', 'P17', 'P18', 'P19', 'P20'])

const registered: RouteRecordRaw[] = routes.flatMap(item => {
  const load = item.component
  return load ? [{ path: item.path, name: item.id, component: () => load().then(view => view.default),
    meta: { domain: item.domain, spatial: spatialRoutes.has(item.id), requiresAccessAdmin: item.requiresAccessAdmin } }] : []
})

export const router = createRouter({ history: createWebHistory(), routes: [
  { path: '/login', name: 'login', component: () => import('../views/auth/LoginView.vue'), meta: { public: true } },
  { path: '/', name: 'workspace-home', component: WorkbenchHome, meta: { domain: 'project' } },
  ...registered, { path: '/:pathMatch(.*)*', redirect: '/' },
] })

export function authenticatedRedirect(value: unknown) {
  if (typeof value !== 'string' || !value.startsWith('/') || value.startsWith('//') || value.includes('\\')) return '/'
  const target = router.resolve(value)
  return target.meta.public ? '/' : target.fullPath
}

router.beforeEach(async target => {
  const auth = useAuthStore()
  // 只并行加载目标页的静态模块。工程数据仍由通过鉴权后挂载的组件读取。
  const scene = target.name === 'P17' || target.name === 'P18'
    ? routes.find(route => route.id === target.name)?.component?.().catch(() => undefined) : undefined
  try { await auth.restore() }
  catch { /* 登录页显示认证服务连接错误。 */ }
  if (!target.meta.public && !auth.session) return { name: 'login', query: { redirect: target.fullPath } }
  if (target.meta.requiresAccessAdmin && auth.session && !auth.session.isPlatformAdmin && auth.session.role !== 'project_admin') {
    return { name: 'P01' }
  }
  if (target.meta.public && auth.session) return authenticatedRedirect(target.query.redirect)
  await scene
})
