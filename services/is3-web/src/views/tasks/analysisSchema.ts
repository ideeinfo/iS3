export type AnalysisField = {
  type: 'object' | 'array' | 'string' | 'integer' | 'number' | 'boolean'
  title?: string
  titleEn?: string
  description?: string
  default?: unknown
  enum?: Array<string | boolean | number>
  properties?: Record<string, AnalysisField>
  required?: string[]
  items?: AnalysisField
  minimum?: number
  maximum?: number
  maxItems?: number
  maxLength?: number
}

export function schemaDefault(field: AnalysisField): unknown {
  if (field.default !== undefined) return JSON.parse(JSON.stringify(field.default)) as unknown
  if (field.type === 'object') {
    return Object.fromEntries(Object.entries(field.properties ?? {})
      .map(([key, item]) => [key, schemaDefault(item)])
      .filter(([, value]) => value !== undefined))
  }
  return undefined
}

export function recordValue(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown> : {}
}
