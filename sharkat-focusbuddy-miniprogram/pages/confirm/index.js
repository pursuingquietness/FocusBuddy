const { backendOrigin } = require('../../config')
const validScene = /^[A-Za-z0-9_-]{32}$/

function post(action, data) {
  return new Promise((resolve, reject) => {
    wx.request({
      url: backendOrigin + '/api/focusbuddy/auth/wechat/' + action,
      method: 'POST',
      header: { 'content-type': 'application/json' },
      timeout: 9000,
      data,
      success(response) {
        if (response.statusCode >= 200 && response.statusCode < 300) resolve(response.data)
        else if (response.statusCode === 409) reject('请求已处理或过期，请查看网页状态，必要时重新扫码。')
        else if (response.statusCode === 429) reject('操作过于频繁，请稍后重试。')
        else reject('无法验证请求，请稍后重试。')
      },
      fail() { reject('网络连接失败，请稍后重试。') }
    })
  })
}

function freshCode() {
  return new Promise((resolve, reject) => {
    wx.login({
      success(result) {
        if (result.code) resolve(result.code)
        else reject('无法获取微信登录凭证，请重试。')
      },
      fail() { reject('微信验证失败，请重试。') }
    })
  })
}

Page({
  data: { canStart: false, busy: false, status: '', purpose: '', confirmationCode: '', expiresAt: '' },
  onLoad(options) {
    this.scene = options.scene
    this.proof = null
    if (!validScene.test(this.scene || '')) {
      this.setData({ status: '请从 FocusBuddy 网页发起请求，再用微信扫描小程序码。' })
    } else if (!/^https:\/\/(?:[a-z0-9][a-z0-9-]*\.)+[a-z][a-z0-9-]+$/i.test(backendOrigin)) {
      this.setData({ status: '服务地址尚未配置。' })
    } else {
      this.setData({ canStart: true, status: '验证后可查看网页请求。FocusBuddy 使用微信身份标识识别你的账户。' })
    }
  },
  async inspect() {
    if (this.data.busy || !this.data.canStart) return
    this.setData({ busy: true })
    try {
      const code = await freshCode()
      const request = await post('scan', { scene: this.scene, code })
      this.proof = request.proof
      this.setData({
        canStart: false,
        purpose: request.purpose === 'BIND' ? '为当前 FocusBuddy 账户绑定微信' : '注册或登录 FocusBuddy 网页',
        actionLabel: request.purpose === 'BIND' ? '确认绑定' : '确认登录',
        confirmationCode: request.confirmationCode,
        expiresAt: new Date(request.expiresAt).toLocaleTimeString(),
        status: '请核对网页上的校验码。仅确认你本人在可信设备上发起的请求。'
      })
    } catch (failure) {
      this.setData({ status: typeof failure === 'string' ? failure : '无法读取请求，请重新扫码。' })
    } finally {
      this.setData({ busy: false })
    }
  },
  async decide(event) {
    if (this.data.busy || !this.proof) return
    const approve = event.currentTarget.dataset.approve === 'yes'
    this.setData({ busy: true })
    try {
      await post('decision', { scene: this.scene, proof: this.proof, approve })
      this.proof = null
      this.setData({
        confirmationCode: '',
        status: approve ? '已确认。请返回原网页查看结果。' : '已取消本次请求。'
      })
    } catch (failure) {
      this.setData({ status: typeof failure === 'string' ? failure : '无法提交，请查看网页状态。' })
    } finally {
      this.setData({ busy: false })
    }
  }
})
