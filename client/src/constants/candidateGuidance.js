const digits = '零一二三四五六七八九'
const units = { 十: 10, 百: 100, 千: 1000 }
const durations = /(?<![\d.\-])(\d+|[零〇一二两三四五六七八九十百千]+|半)\s*(分钟|小时)/gu

function minutesOf([, raw, unit]) {
  if (raw === '半') return unit === '小时' ? 30 : null
  let value = 0
  let part = ''
  for (const c of raw.replaceAll('两', '二').replaceAll('〇', '零')) {
    if (units[c]) {
      value += Number(part || 1) * units[c]
      part = ''
    } else part += digits.includes(c) ? digits.indexOf(c) : c
  }
  const minutes = (value + Number(part)) * (unit === '小时' ? 60 : 1)
  return Number.isSafeInteger(minutes) && minutes > 0 ? minutes : null
}

export function extractUserTimeLimitMinutes(text) {
  const prompt = String(text ?? '').trim()
  for (const match of prompt.matchAll(durations)) {
    const before = prompt.slice(0, match.index).trimEnd()
    const after = prompt.slice(match.index + match[0].length).trimStart()
    if (/(?:总共|一共|合计|总时长|总时间|只有|只剩下?|仅有|最多|不超过|限时|控制在|限制在|只用|只能用|可用时间)(?:为|是|有|用)?\s*[:：]?$/.test(before)
        || /^(?:以?内|之内)/.test(after) || (!before && /^[。！!，,]?$/.test(after))) {
      const minutes = minutesOf(match)
      if (minutes != null) return minutes
    }
  }
  return null
}

export function parseStepMinutes(stepText) {
  let sum = 0
  for (const match of String(stepText ?? '').matchAll(durations)) sum += minutesOf(match) ?? 0
  return sum || null
}

export function analyzeCandidateTime(candidate, { userPrompt = '', suggestedTimeboxSeconds = null } = {}) {
  const firstMinutes = Number.isFinite(suggestedTimeboxSeconds) ? Math.ceil(suggestedTimeboxSeconds / 60) : null
  const limitMinutes = extractUserTimeLimitMinutes(userPrompt)
  const steps = Array.isArray(candidate?.steps) ? candidate.steps : []
  const sum = steps.reduce((total, step) => total + (parseStepMinutes(step) ?? 0), 0)
  let conflictWarning = null
  if (limitMinutes != null && (firstMinutes > limitMinutes || sum > limitMinutes)) {
    conflictWarning = '你限制了总时长 ' + limitMinutes + ' 分钟，步骤用时或首次建议可能超出，请核对后再保存。'
  } else if (limitMinutes != null && firstMinutes != null) {
    conflictWarning = '当前仅估算了第一步时长，保存前请核对全部步骤是否不超过 ' + limitMinutes + ' 分钟。'
  }
  return { firstMinutes, limitMinutes, hasStructuredTotal: false, totalLabel: null, conflictWarning }
}
