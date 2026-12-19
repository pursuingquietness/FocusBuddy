export const AI_TITLE_TARGET_MAX_CHARS = 18
export const AI_TITLE_MAX_CHARS = 24
export const AI_STEP_TARGET_MAX_CHARS = 20
export const AI_STEP_MAX_CHARS = 26
export const MIN_ESTIMATED_MINUTES = 1
export const MAX_ESTIMATED_MINUTES = 720
export const MAX_FOCUS_MINUTES = 120

export function countVisibleChars(value) {
  return [...String(value ?? '').trim()].length
}

export function isValidStepEstimate(value) {
  return Number.isSafeInteger(value) && value >= MIN_ESTIMATED_MINUTES && value <= MAX_ESTIMATED_MINUTES
}

export function summarizeStepEstimates(stepEstimatedMinutes, stepCount = null) {
  const list = Array.isArray(stepEstimatedMinutes) ? stepEstimatedMinutes : []
  const expectedCount = Number.isInteger(stepCount) ? stepCount : list.length
  if (!expectedCount || list.length !== expectedCount) {
    return { allEstimated: false, totalMinutes: null, validCount: 0 }
  }
  let validCount = 0
  let total = 0
  for (const minutes of list) {
    if (isValidStepEstimate(minutes)) {
      validCount++
      total += minutes
    }
  }
  const allEstimated = validCount === expectedCount
  return { allEstimated, totalMinutes: allEstimated ? total : null, validCount }
}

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
  const steps = Array.isArray(candidate?.steps) ? candidate.steps : []
  const estimates = Array.isArray(candidate?.stepEstimatedMinutes) ? candidate.stepEstimatedMinutes : null
  const summary = summarizeStepEstimates(estimates, steps.length)
  const structuredFirst = estimates && isValidStepEstimate(estimates[0]) ? estimates[0] : null
  const firstMinutes = structuredFirst ?? (Number.isFinite(suggestedTimeboxSeconds) ? Math.ceil(suggestedTimeboxSeconds / 60) : null)
  const limitMinutes = extractUserTimeLimitMinutes(userPrompt)
  const textSum = steps.reduce((total, step) => total + (parseStepMinutes(step) ?? 0), 0)
  const totalMinutes = summary.allEstimated ? summary.totalMinutes : null
  let conflictWarning = null
  if (limitMinutes != null) {
    if (summary.allEstimated) {
      if (totalMinutes > limitMinutes || (firstMinutes != null && firstMinutes > limitMinutes)) {
        conflictWarning = '你限制了总时长 ' + limitMinutes + ' 分钟，当前步骤预计合计 ' + totalMinutes + ' 分钟已超出，请调整后再确认。'
      }
    } else if ((firstMinutes != null && firstMinutes > limitMinutes) || textSum > limitMinutes) {
      conflictWarning = '你限制了总时长 ' + limitMinutes + ' 分钟，步骤用时或首次建议可能超出，请核对后再保存。'
    } else if (firstMinutes != null) {
      conflictWarning = '当前仅估算了第一步时长，保存前请核对全部步骤是否不超过 ' + limitMinutes + ' 分钟。'
    }
  }
  return {
    firstMinutes,
    limitMinutes,
    hasStructuredTotal: summary.allEstimated,
    totalMinutes,
    totalLabel: summary.allEstimated ? `预计 ${totalMinutes} 分钟` : null,
    conflictWarning
  }
}
