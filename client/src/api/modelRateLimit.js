const messages = {
  GLOBAL_RATE_LIMITED: 'AI 请求较多，请稍后再试，也可以先手动操作。',
  GLOBAL_LIMITER_UNAVAILABLE: 'AI 暂时无法受理请求，请稍后再试。',
  GLOBAL_PERMIT_EXPIRED: '这次 AI 请求未能及时发出，可以重新发起。'
}

export const modelRateLimitMessage = code => Object.hasOwn(messages, code) ? messages[code] : undefined
