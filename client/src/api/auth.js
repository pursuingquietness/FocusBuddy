import { transport } from './focusbuddy.js'

const base = '/focusbuddy/auth'
export const authApi = {
  register: body => transport.post(base + '/register', body),
  login: body => transport.post(base + '/login', body),
  logout: () => transport.post(base + '/logout'),
  changePassword: body => transport.put(base + '/password', body),
  addPassword: body => transport.post(base + '/password', body),
  createWeChat: async body => (await transport.post(base + '/wechat/' + (body ? 'bindings' : 'tickets'),
    body, { timeout: 15000 })).data,
  weChatStatus: async (scene, signal) => (await transport.get(ticketPath(scene), { signal, timeout: 5000 })).data,
  consumeWeChat: async (scene, signal) => (await transport.post(ticketPath(scene) + '/consume', undefined, { signal })).data,
  cancelWeChat: scene => transport.delete(ticketPath(scene))
}

function ticketPath(scene) {
  return base + '/wechat/tickets/' + encodeURIComponent(scene)
}

export function authMessage(error) {
  const status = error.response?.status
  if (status === 429) return '操作过于频繁，请稍后重试。'
  if (status === 503 || !status) return error.response?.data?.detail || '暂时无法连接账户服务，请稍后重试。'
  if (status === 401) return error.response?.data?.detail || '登录已失效，请重新登录。'
  if (status === 403) return error.response?.data?.detail || '无法验证本次请求，请重试。'
  return error.response?.data?.detail || '操作未完成，请重试。'
}
