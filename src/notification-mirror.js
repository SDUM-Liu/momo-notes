export function wireNotificationMirror(api) {
  const mirror = api.notificationMirror
  if (!mirror) return
  const el = id => document.getElementById('mirror-' + id)
  const panel = document.getElementById('notification-mirror')
  panel.hidden = false
  let timer, reading = false, fingerprint = '', qrCode = ''

  function clearInvite() {
    qrCode = ''; el('code').value = ''; el('qr').removeAttribute('src'); el('invite').hidden = true
  }

  async function refresh() {
    if (reading || !panel.open || !panel.getClientRects().length || document.hidden) return
    reading = true
    try {
      const s = await mirror.state()
      fingerprint = s.pending || ''
      el('status').textContent = [s.status || '尚未配对', fingerprint || s.fingerprint ? '校验码 ' + (fingerprint || s.fingerprint) : ''].filter(Boolean).join(' · ')
      el('alerts').hidden = s.alerts
      el('source').hidden = s.role === 'receive'
      el('access').hidden = s.access
      el('apps').textContent = '选择共享应用（已选 ' + s.apps + '）'
      el('setup').hidden = Boolean(s.role)
      el('scan').hidden = !api.liveScan
      el('resume').hidden = !s.role || s.running
      el('stop').hidden = !s.role
      el('approve').hidden = !fingerprint
      if (s.code && qrCode !== s.code) {
        const qr = await import('qrcode')
        const png = await (qr.default ?? qr).toDataURL(s.code, { width: 384, margin: 4 })
        if (!panel.open) return
        qrCode = s.code; el('qr').src = png; el('code').value = s.code; el('invite').hidden = false
      } else if (!s.code) clearInvite()
    } catch (e) { el('error').textContent = e.message }
    finally { reading = false }
  }

  function action(id, fn) {
    el(id).onclick = async () => {
      el(id).disabled = true; el('error').textContent = ''
      try { await fn(); await refresh() }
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
  action('access', () => mirror.openAccess())
  action('apps', () => mirror.chooseApps())
  action('scan', async () => { const code = await api.scanSyncCode('扫描接收手机的通知配对码'); if (code) el('input').value = code })
  action('receive', () => mirror.start({ role: 'receive' }))
  action('send', async () => { await mirror.start({ role: 'send', code: el('input').value.trim() }); el('input').value = '' })
  action('resume', () => mirror.start({ role: 'resume' }))
  action('approve', () => mirror.approve({ fingerprint }))
  action('stop', () => mirror.stop())
}

