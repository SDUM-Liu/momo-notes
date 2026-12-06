export function wireNotificationMirror(api, showSync) {
  const mirror = api.notificationMirror
  if (!mirror) return
  const el = id => document.getElementById('mirror-' + id)
  const panel = document.getElementById('notification-mirror')
  panel.hidden = false
  let timer, reading = false, fingerprint = '', qrCode = ''
  let state, submitting = false, revision = 0
  const validCode = /^momonotify1\.[0-9a-f]{64}\.[0-9a-f]{64}\.[A-Za-z0-9_-]{110,140}$/

  function status() {
    const code = el('input').value.trim()
    let text
    if (state?.role) text = state.status || '正在连接通知服务'
    else if (submitting) text = '正在提交通知配对请求…'
    else if (!code) text = '等待通知配对码'
    else if (!validCode.test(code)) text = '配对码不完整，请扫描接收手机在「手机通知互联」生成的二维码。'
    else if (state && !state.alerts) text = '已识别通知配对码，请先允许桃桃显示通知。'
    else if (state && !state.access) text = '已识别通知配对码，请开启发送端通知使用权。'
    else if (state && !state.apps && !state.defaultAll) text = '已识别通知配对码，请至少选择一个要共享的应用。'
    else text = '已识别通知配对码，点「共享所选应用的新通知」发起配对。'
    const proof = fingerprint || state?.fingerprint
    el('status').textContent = proof ? text + ' · 校验码 ' + proof : text
  }
  el('input').oninput = () => { el('error').textContent = ''; status() }

  function scanned(value) {
    const code = value.trim()
    if (!validCode.test(code)) throw new Error('请扫描接收手机在「手机通知互联」生成的通知配对码。')
    showSync()
    panel.open = true
    el('input').value = code
    el('error').textContent = ''
    status()
  }

  function clearInvite() {
    qrCode = ''; el('code').value = ''; el('qr').removeAttribute('src'); el('invite').hidden = true
  }

  async function refresh(force = false) {
    if ((!force && reading) || !panel.open || !panel.getClientRects().length || document.hidden) return
    const current = ++revision
    reading = true
    try {
      const s = await mirror.state()
      if (current !== revision) return
      state = s
      if (s.role) el('input').value = ''
      fingerprint = s.pending || ''
      status()
      el('radio').hidden = !s.role || !s.bluetoothSupported
      el('radio-hint').textContent = s.role === 'receive'
        ? '先在系统蓝牙设置中配对两台手机，再允许桃桃访问附近设备。发送手机靠近后会优先通过蓝牙连接。'
        : '在系统蓝牙设置中配对两台手机，然后选择接收手机。蓝牙断开后会自动切换到互联网。'
      el('radio-setup').hidden = s.role === 'receive' && s.bluetoothAllowed
      el('radio-setup').textContent = s.role === 'receive' ? '允许蓝牙连接' : s.bluetoothSelected ? '更换接收手机的蓝牙设备' : '选择接收手机的蓝牙设备'
      el('alerts').hidden = s.alerts
      el('background').hidden = s.backgroundAllowed !== false
      el('source').hidden = s.role === 'receive'
      el('access').hidden = s.access
      el('apps').textContent = s.defaultAll ? '选择共享应用（默认全选）' : '选择共享应用（已选 ' + s.apps + '）'
      el('setup').hidden = Boolean(s.role)
      el('scan').hidden = !api.liveScan
      el('resume').hidden = !s.role || s.running
      el('stop').hidden = !s.role
      el('approve').hidden = !fingerprint
      if (s.code && qrCode !== s.code) {
        const qr = await import('qrcode')
        const png = await (qr.default ?? qr).toDataURL(s.code, { width: 384, margin: 4 })
        if (!panel.open || current !== revision) return
        qrCode = s.code; el('qr').src = png; el('code').value = s.code; el('invite').hidden = false
      } else if (!s.code) clearInvite()
    } catch (e) { if (current === revision) el('error').textContent = e.message }
    finally { if (current === revision) reading = false }
  }

  function action(id, fn) {
    el(id).onclick = async () => {
      el(id).disabled = true; el('error').textContent = ''
      try { await fn(); await refresh(true) }
      catch (e) { el('error').textContent = e.message }
      finally { el(id).disabled = false }
    }
  }
  panel.ontoggle = () => {
    clearInterval(timer)
    if (panel.open) { void refresh(); timer = setInterval(refresh,2000) }
    else clearInvite()
  }
  action('alerts', () => mirror.enableAlerts())
  action('background', () => mirror.allowBackground())
  action('radio-settings', () => mirror.bluetoothSettings())
  action('radio-setup', () => mirror.setupBluetooth())
  action('access', () => mirror.openAccess())
  action('apps', () => mirror.chooseApps())
  action('scan', async () => {
    try {
      const code = await api.scanSyncCode('扫描接收手机的通知配对码')
      if (code) scanned(code)
    } catch (error) {
      if (error?.code !== 'OS-PLUG-BARC-0006') throw error
    }
  })
  action('receive', () => mirror.start({ role: 'receive' }))
  action('send', async () => {
    const code = el('input').value.trim()
    if (!validCode.test(code)) throw new Error('请先扫描或粘贴接收手机的通知配对码。')
    submitting = true
    status()
    try { await mirror.start({ role: 'send', code }) }
    finally { submitting = false; status() }
  })
  action('resume', () => mirror.start({ role: 'resume' }))
  action('approve', () => mirror.approve({ fingerprint }))
  action('stop', () => mirror.stop())
  return scanned
}

