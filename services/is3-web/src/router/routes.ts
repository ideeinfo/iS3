import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import type { Component } from 'vue'
import WorkbenchHome from '../layout/WorkbenchHome.vue'
import { useAuthStore } from '../stores/auth'

export const domains = [
  { id: 'project', zh: '项目与空间底座', en: 'Projects & Spatial Reference', navZh: '项目空间', navEn: 'Projects & Space' },
  { id: 'data', zh: '数据管理基座', en: 'Data Management', navZh: '数据管理', navEn: 'Data' },
  { id: 'iot', zh: '物联感知基座', en: 'IoT & Sensing', navZh: '物联接入', navEn: 'IoT' },
  { id: 'analysis', zh: '仿真分析与知识', en: 'Simulation & Knowledge', navZh: '分析与知识', navEn: 'Analysis & Knowledge' },
  { id: 'scene', zh: '时空孪生视景', en: 'Spatial Twin Scenes', navZh: '孪生场景', navEn: 'Twin Views' },
  { id: 'duty', zh: '应急研判与协同', en: 'Emergency Response', navZh: '应急协同', navEn: 'Emergency' },
  { id: 'ops', zh: '智能体与系统管理', en: 'Agent & System Management', navZh: '系统管理', navEn: 'System' },
] as const

export const catalog = [
  ['P01', 'project', '/projects/list', 'projects/ProjectListAndSpatialView', '项目与坐标基准', 'Projects & Coordinates', '坐标基准', 'Coordinates'],
  ['P02', 'project', '/space/models', 'space/ModelPipelineAndRegistrationView', '三维模型与配准', 'Models & Registration', '模型配准', 'Model Registration'],
  ['P03', 'project', '/space/twins', 'space/TwinAssemblerAndCatalogView', '数字孪生体组装', 'Twin Assembly', '孪生组装', 'Twin Assembly'],
  ['P04', 'data', '/data/dictionaries', 'data/MetaDictionaryStudioView', '元数据字典管理', 'Metadata Dictionaries', '元数据字典', 'Metadata'],
  ['P05', 'data', '/data/registry', 'data/RegistryImportWorkbenchView', '工程对象台账管理', 'Engineering Object Registry', '工程台账', 'Object Registry'],
  ['P06', 'data', '/data/explorer', 'data/DatasetMasterDetailExplorerView', '工程数据与资产浏览', 'Data & Assets', '数据与资产', 'Data & Assets'],
  ['P07', 'iot', '/iot/products', 'iot/IotProductAndCppGatewayView', '物联产品与边缘网关', 'Products & Gateways', '产品与网关', 'Products & Gateways'],
  ['P25', 'iot', '/iot/channels', 'iot/DeviceChannelDirectoryView', '设备与通道', 'Devices and Channels', '设备与通道', 'Devices and Channels'],
  ['P08', 'iot', '/iot/onboarding', 'iot/TelemetrySandboxAndTemplateView', '设备试采与换算标定', 'Device Sampling & Templates', '设备试采', 'Device Sampling'],
  ['P09', 'iot', '/iot/twin-unify', 'iot/TwinIotUnifiedStudioView', '测点与构件一体化绑定', 'Devices & Scene Binding', '测点绑定', 'Device Binding'],
  ['P10', 'iot', '/iot/signal-lab', 'iot/RealtimeSignalAndSpectrumLabView', '时序监测与频谱诊断', 'Time Series & Signals', '时序与频谱', 'Signals & Spectrum'],
  ['P11', 'analysis', '/tasks/algorithms', 'tasks/AlgorithmRegistryAndAdapterView', '算法服务目录与契约', 'Algorithms & Services', '算法目录', 'Algorithm Catalog'],
  ['P12', 'analysis', '/tasks/runs', 'tasks/SimulationRunOrchestratorView', '推演任务编排与成果', 'Runs & Results', '任务与成果', 'Runs & Results'],
  ['P13', 'analysis', '/tasks/fem-compare', 'tasks/BridgeFemAndRecomputeCompareView', '结构有限元位移与复算', 'Bridge Displacement', '桥梁位移', 'Bridge Displacement'],
  ['P14', 'analysis', '/tasks/edge-monitor', 'tasks/EdgeBoardComputeMonitorView', '高性能算力板卡监控', 'Boards & Edge Status', '算力监控', 'Compute Monitor'],
  ['P15', 'analysis', '/knowledge/graph', 'knowledge/DisasterKnowledgeGraphAndPlansView', '防灾知识图谱与预案库', 'Graph & Plans', '知识图谱', 'Knowledge Graph'],
  ['P16', 'scene', '/scenes/studio', 'scenes/SceneStudioAndVerifyGateView', '三维场景装配与同源核值', 'Scene Studio & Verification', '场景装配', 'Scene Studio'],
  ['P17', 'scene', '/scenes/cockpit', 'scenes/MultiHazardTwinCockpitView', '综合态势驾驶舱', 'Situation Cockpit', '综合态势', 'Situation Overview'],
  ['P18', 'scene', '/scenes/quad-sync', 'scenes/Quad4kSyncWallView', '四屏同步联动矩阵', 'Synchronized Views', '多屏联动', 'Linked Views'],
  ['P19', 'duty', '/duty/triage', 'duty/RegionalWarningAndFacilityTriageView', '区域灾害筛查与设施研判', 'Screening & Triage', '区域研判', 'Risk Triage'],
  ['P20', 'duty', '/duty/plans', 'duty/CandidatePlanAndEvacuationView', '响应预案比选与疏散路径', 'Plans & Evacuation', '预案与疏散', 'Plans & Evacuation'],
  ['P21', 'duty', '/duty/issuance', 'duty/DualAuthIssuanceAndReceiptView', '双岗预警签发与终端回执', 'Issuance & Receipts', '预警签发', 'Issuance'],
  ['P22', 'duty', '/sites/vehicle-sync', 'sites/VehicleOfflineAndSyncCenterView', '车载离线包与增量选传', 'Vehicle Offline & Sync', '车载同步', 'Vehicle Sync'],
  ['P23', 'ops', '/agent/studio', 'agent/AgentMcpSessionAndBlueprintView', '智能体蓝图编排与变更预览', 'Agent & Blueprint Preview', '智能体蓝图', 'Agent Blueprints'],
  ['P24', 'ops', '/ops/audit-and-shells', 'ops/ApparatusShellsAndSystemAuditView', '系统诊断与五大装置视图', 'Apparatus & Diagnostics', '系统诊断', 'Diagnostics'],
] as const

const views: Partial<Record<string, () => Promise<{ default: Component }>>> = import.meta.glob<{ default: Component }>('../views/**/*.vue')
export const routes = catalog.map(([id, domain, path, file, zh, en, navZh, navEn]) => ({
  id, domain, path, zh, en, navZh, navEn, requiresIotDirectory: id === 'P25', component: views[`../views/${file}.vue`],
}))

const spatialRoutes = new Set(['P02', 'P09', 'P16', 'P17', 'P18', 'P19', 'P20'])

const registered: RouteRecordRaw[] = routes.flatMap(item => {
  const load = item.component
  return load ? [{ path: item.path, name: item.id, component: () => load().then(view => view.default),
    meta: { domain: item.domain, spatial: spatialRoutes.has(item.id) } }] : []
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
  try { await auth.restore() }
  catch { /* 登录页显示认证服务连接错误。 */ }
  if (!target.meta.public && !auth.session) return { name: 'login', query: { redirect: target.fullPath } }
  if (target.meta.public && auth.session) return authenticatedRedirect(target.query.redirect)
})
