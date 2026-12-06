// Run only against the disposable emulator set up by notification-mirror.yml.
const assert = require('node:assert/strict')
const { spawn, execFileSync } = require('node:child_process')
const { once } = require('node:events')
const { setTimeout: delay } = require('node:timers/promises')
const { resolve, join } = require('node:path')
const tcp = require('node:net')
const WS = require('../relay/node_modules/ws')
const sender = 'io.github.sdumliu.momonotes'
const receiver = sender + '.mirrorpeer'
const sample = sender + '.test'
const adb = (...args) => execFileSync('adb',args,{ encoding:'utf8', timeout:30000 }).trim()
const shell = (...args) => adb('shell',...args)
const launch = name => shell('am','start','-W','-n',name + '/' + sender + '.MainActivity')
async function until(fn, message, ms = 35000) {
  const end = Date.now() + ms
  let error
  while (Date.now() < end) {
    try { const result = await fn(); if (result) return result } catch (e) { error = e }
    await delay(450)
  }
  throw new Error(message + (error ? ' (' + error.message + ')' : ''))
}
async function page(pkg) {
  launch(pkg)
  const pid = shell('pidof','-s',pkg)
  const port = adb('forward','tcp:0','localabstract:webview_devtools_remote_' + pid)
  const target = await until(async () => (await (await fetch('http://127.0.0.1:' + port + '/json/list')).json())
    .find(t => t.url.startsWith('https://localhost') || t.url.startsWith('http://localhost')), 'No app WebView: ' + pkg)
  const ws = new WS(target.webSocketDebuggerUrl)
  await once(ws,'open')
  let serial = 0
  async function evaluate(expression) {
    const id = ++serial
    const reply = new Promise((ok,fail) => {
      const timer = setTimeout(() => { ws.off('message',read); fail(new Error('WebView timed out')) },7000)
      function read(raw) {
        const msg = JSON.parse(raw)
        if (msg.id !== id) return
        clearTimeout(timer); ws.off('message',read)
        if (msg.error || msg.result?.exceptionDetails) fail(new Error('WebView evaluation failed'))
        else ok(msg.result.result.value)
      }
      ws.on('message',read)
    })
    ws.send(JSON.stringify({id,method:'Runtime.evaluate',params:{expression,returnByValue:true,awaitPromise:true}}))
    return reply
  }
  const click = id => evaluate('document.getElementById(' + JSON.stringify(id) + ').click()')
  const value = id => evaluate('document.getElementById(' + JSON.stringify(id) + ').value')
  const status = () => evaluate('document.getElementById("mirror-status").textContent')
  await until(() => evaluate('document.body.dataset.mode === "note" && document.getElementById("note-date").textContent && !document.getElementById("notification-mirror").hidden'),'Note editor or notification UI unavailable')
  async function openSettings() {
    if (await evaluate('document.getElementById("sync-view").hidden')) {
      if (await evaluate('document.getElementById("settings-view").hidden')) await click('settings')
      await click('settings-sync')
    }
    await evaluate('document.getElementById("notification-mirror").open = true')
    await until(status,'Notification settings did not load')
  }
  await openSettings()
  return { evaluate, click, value, status, openSettings, close: () => ws.close() }
}
async function dialogTap(label) {
  await until(() => {
    const xml = shell('uiautomator','dump','/sdcard/momo-test-dialog.xml')
    if (!xml.includes('dumped')) return false
    const tag = (shell('cat','/sdcard/momo-test-dialog.xml').match(/<node [^>]+>/g) || [])
      .find(node => node.includes('text="' + label + '"'))
    const bounds = tag?.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/)
    if (!bounds) return false
    const [,x,y,r,b] = bounds.map(Number)
    shell('input','tap',String(Math.floor((x+r)/2)),String(Math.floor((y+b)/2)))
    return true
  },'Missing native app picker entry: ' + label)
}
function post(text, local = false) {
  shell('am','broadcast','--receiver-foreground','--include-stopped-packages','-n',"'" + sample+'/'+sender+".MirrorSampleActivity$Poster'",'--es','sample',text,'--ez','local',String(local))
}
function received() {
  const ids = shell('cmd','notification','list').split(/\r?\n/).filter(k => k.includes('|' + receiver + '|') && k.includes('|momo-mirror|'))
  return ids.map(id=>shell('cmd','notification','get', "'" + id + "'")).join('\n')
}
function senderIndicator() {
  const id = shell('cmd','notification','list').split(/\r?\n/).find(k => k.includes('|' + sender + '|941|'))
  return id ? shell('cmd','notification','get',"'" + id + "'") : ''
}
async function relay() {
  const proc = spawn(process.execPath,[resolve('relay/server.mjs')],{env:{...process.env,PORT:'18877'}})
  await once(proc.stdout,'data'); return proc
}

async function radioBridge(port) {
  const clients = new Set()
  const bridge = tcp.createServer(socket => {
    const peer = tcp.connect(port,'127.0.0.1')
    clients.add(socket)
    socket.on('close',() => { clients.delete(socket); peer.destroy() })
    peer.on('close',() => socket.destroy())
    socket.on('error',() => peer.destroy())
    peer.on('error',() => socket.destroy())
    socket.pipe(peer).pipe(socket)
  })
  bridge.listen(18880,'127.0.0.1')
  await once(bridge,'listening')
  return async () => {
    const done = once(bridge,'close')
    bridge.close()
    for (const socket of clients) socket.destroy()
    await done
  }
}

async function main() {
  let net = await relay(), a, b, stopRadio
  try {
    for (const name of ['sender','receiver','source']) adb('install','-t','-g',join(process.env.RUNNER_TEMP,name+'.apk'))
    adb('reverse','tcp:18877','tcp:18877')
    shell('cmd','notification','allow_listener',sender+'/'+sender+'.MirrorListener')
    b = await page(receiver)
    await b.click('mirror-receive')
    const code = await until(() => b.value('mirror-code'),'No receiving QR')
    a = await page(sender)
    // Exercise the camera result handler with the receiver's real invitation.
    // The emulator has no physical QR target. Only the camera return is substituted.
    await a.evaluate(`(() => {
      const cap = window.Capacitor, native = cap.nativePromise;
      cap.nativePromise = function(plugin, method, options) {
        if (plugin === 'CapacitorBarcodeScanner' && method === 'scanBarcode') {
          cap.nativePromise = native;
          return Promise.resolve({ScanResult:${JSON.stringify(code)}});
        }
        return native.apply(this,arguments);
      };
    })()`)
    await a.click('mirror-scan')
    await until(async () => (await a.value('mirror-input')) === code, 'Camera result did not reach notification pairing')
    await until(() => a.evaluate('document.getElementById("mirror-apps").textContent.includes("默认全选")'), 'Default notification selection was not shown')
    await a.click('mirror-send')
    const proof = await until(async () => (await a.status()).match(/[0-9A-F]{8}/)?.[0],'Missing sender verification')
    post('beforeapproval')
    assert.equal(received(),'')
    launch(receiver); await b.openSettings()
    await until(async () => (await b.status()).includes(proof),'Verification numbers do not match')
    await b.click('mirror-approve')
    await until(async () => (await b.status()).includes('正在接收'),'Peer was not approved')
    shell('input','keyevent','KEYCODE_HOME')
    post('backgrounddelivery')
    await until(() => received().includes('backgrounddelivery'),'Missing notification while both apps backgrounded')
    const radioPort = Number(adb('forward','tcp:0','tcp:18882'))
    adb('reverse','tcp:18880','tcp:18880')
    stopRadio = await radioBridge(radioPort)
    await until(() => /蓝牙直连.*正在共享/.test(senderIndicator()),'Internet did not upgrade to the authenticated radio stream',65000)
    const relayDown = once(net,'exit'); net.kill(); await relayDown
    post('radioonly')
    await until(() => received().includes('radioonly'),'Notification required internet while using the local stream')
    net = await relay()
    await stopRadio(); stopRadio = null
    await until(() => /互联网.*正在共享/.test(senderIndicator()),'Radio loss did not fall back to Internet',65000)
    post('backoninternet')
    await until(() => received().includes('backoninternet'),'No notification after radio loss')
    console.log('PASS Internet to authenticated local stream, relay-free delivery, automatic Internet fallback')
    post('localonly',true); await delay(1500)
    assert(!received().includes('localonly'))
    for (const pkg of [sender,receiver,sample]) shell('dumpsys','deviceidle','whitelist','+'+pkg)
    shell('dumpsys','battery','unplug')
    shell('input','keyevent','KEYCODE_SLEEP')
    try {
      shell('dumpsys','deviceidle','force-idle')
      assert.equal(shell('cmd','deviceidle','get','deep'),'IDLE')
      post('asleep')
      await until(() => received().includes('asleep'),'No delivery during screen-off Doze')
      const exited = once(net,'exit'); net.kill(); await exited
      await until(() => /中断|重试/.test(senderIndicator()),'Sender did not detect the lost relay')
      post('duringoutage')
      await until(() => {
        const id = shell('cmd','notification','list').split(/\r?\n/).find(k=>k.includes('|'+sample+'|'))
        return id && shell('cmd','notification','get',"'"+id+"'").includes('duringoutage')
      },'Source app did not publish the notification while idle')
      net = await relay()
      await until(() => received().includes('duringoutage'),'Missed queued notification after background reconnect',60000)
      assert.match(shell('dumpsys','power'),/mWakefulness=(Asleep|Dozing)/)
    } finally {
      shell('dumpsys','deviceidle','unforce')
      shell('dumpsys','battery','reset')
      shell('input','keyevent','KEYCODE_WAKEUP')
      shell('wm','dismiss-keyguard')
      for (const pkg of [sender,receiver,sample]) shell('dumpsys','deviceidle','whitelist','-'+pkg)
    }
    launch(sender); await a.openSettings()
    await a.click('mirror-apps')
    await dialogTap('A Momo QA'); await dialogTap('保存')
    post('deselected'); await delay(1500)
    assert(!received().includes('deselected'), 'Deselected app continued to share notifications')
    launch(receiver); await b.openSettings(); await b.click('mirror-stop')
    await until(() => !received(),'Unpair left a mirrored alert')
    post('afterunlink'); await delay(1500); assert.equal(received(),'')
    console.log('PASS paired isolated Android installs, local approval, real background notification, local-only filter, reconnect and revoke')
  } catch (error) {
    for (const [role,ui] of [['sender',a],['receiver',b]]) {
      if (ui) console.error(role, await ui.status().catch(() => ''), await ui.evaluate('document.getElementById("mirror-error").textContent').catch(() => ''),
        await ui.evaluate('window.Capacitor.Plugins.MomoMirror.state().then(({access,alerts,apps,role,running,status}) => ({access,alerts,apps,role,running,status,visible:!document.hidden,sync:!document.getElementById("sync-view").hidden}))').catch(() => ''))
    }
    console.error(shell('logcat','-b','crash','-d').slice(-4000))
    console.error(shell('logcat','-d','-s','MomoMirror:D').slice(-4000))
    throw error
  } finally { await stopRadio?.(); a?.close(); b?.close(); net.kill() }
}
main().catch(e => { console.error(e); process.exitCode=1 })

