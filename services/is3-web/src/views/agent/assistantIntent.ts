export type Focus = 'chat' | 'observations' | 'knowledge' | 'blueprint'

export function asksAboutScenes(text: string) {
  return /场景|图层|\b(?:scenes?|layers?)\b/i.test(text)
}

// 仅将明确的起草请求、基于场景的配置核对清单转为蓝图。询问用法或明确只读时保留对话。
export function inferFocus(text: string): Focus {
  const prompt = text.trim()
  if (/不(?:用|必|要|需|想|再)?(?:帮我|为我|要)?\s*(?:生成|创建|起草|做|出|蓝图)|只(?:想|需|要)?(?:查|问|看|了解)|仅(?:查|看|问)|如何|怎么|为什么|什么是|能否|是否|[吗呢][？?。]?$|\b(?:how|why|what is|do not|don't|without|only|no blueprint)\b/i.test(prompt)) return 'chat'
  if (/(?:生成|创建|起草|编制|制作|拟定|新建|做一份)[^。！？\n]{0,24}(?:蓝图|场景配置方案)|\b(?:draft|create|generate|prepare)\b.{0,48}\b(?:blueprint|scene configuration)\b/i.test(prompt)) return 'blueprint'
  const checklist = /(?:已发布|已上线)的?场景|\bpublished scenes?\b/i.test(prompt)
    && /核对|检查|清单|\b(?:check|verify|review|checklist)\b/i.test(prompt)
    && /对象|\bobjects?\b/i.test(prompt) && /图层|\blayers?\b/i.test(prompt) && /数据|\bdata\b/i.test(prompt)
  return checklist ? 'blueprint' : 'chat'
}
