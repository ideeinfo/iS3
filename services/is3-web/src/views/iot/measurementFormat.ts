// Keep the configured display precision as a minimum while preserving meaningful smaller values.
export function measurementText(value: number | null | undefined, decimals: number) {
  if (value == null || !Number.isFinite(value)) return '—'
  const text = String(value)
  if (text.includes('e')) return text
  const fraction = text.split('.')[1]?.length ?? 0
  return fraction < decimals ? value.toFixed(Math.min(decimals, 20)) : text
}
