const diagnostics = '/ops/audit-and-shells'

const profiles = {
  '2-1': { zh: '城市防灾减灾知识采集与分发装置', en: 'Urban Disaster Knowledge Collection & Distribution',
    paths: ['/iot/onboarding', '/iot/signal-lab', '/duty/issuance', diagnostics] },
  '2-2': { zh: '移动式城市多灾害智算与推演引擎装置', en: 'Mobile Multi-hazard Compute & Simulation',
    paths: ['/sites/vehicle-sync', '/space/models', '/tasks/runs', '/scenes/cockpit', diagnostics] },
  '2-4': { zh: '城市灾害多维度数字-物理综合采集与建模模块', en: 'Multi-dimensional Physical Data & Modelling',
    paths: ['/data/registry', '/space/models', '/scenes/studio', '/tasks/fem-compare', diagnostics] },
  '2-5': { zh: '城市灾害多物理场高性能仿真分析板卡', en: 'High-performance Multi-physics Simulation Board',
    paths: ['/tasks/algorithms', '/tasks/runs', '/tasks/edge-monitor', '/tasks/fem-compare', diagnostics] },
  '2-6': { zh: '城市灾害推演预测预警采集与分析装置', en: 'Urban Hazard Forecast & Warning Analysis',
    paths: ['/duty/triage', '/duty/plans', '/duty/issuance', diagnostics] },
}

export function resolveApparatus(value: unknown) {
  if (typeof value !== 'string' || !Object.hasOwn(profiles, value)) return undefined
  return { id: value, ...profiles[value as keyof typeof profiles] }
}
