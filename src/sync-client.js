import { parsePairing, seal, unseal, wireLimit, transferId, noteBatchSize, notesRevision } from '../shared/sync.mjs'
import { pairedTcpProbe } from '../shared/tcp-probe.mjs'

export function mobileSync({ exchange, loadCode, saveCode, records, categories, setCategories, accept, activate, keepDraft, change,
  readOnly = false, follower = readOnly, reconcile = () => {}, editing = () => false }) {
  let pair, running, probing, switching, verified = false, peerLocked = true, last = '', error = ''
  let via, tcpProbe, syncedRevision
  let transferring = false
  let deferred = false
  const state = () => ({ role: follower ? 'follower' : 'mobile', enabled: Boolean(pair), sshHintScope: pair?.room, via, last, error,
    ...(follower && { syncing: Boolean(running || switching || (pair && !verified && !error)) }),
    locked: readOnly || !pair || !verified || Boolean(transferring || switching || peerLocked) })
  async function request(connection, op, payload, token, delivery) {
    const bytes = crypto.getRandomValues(new Uint8Array(12))
    const id = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('')
    const message = seal(connection.key, 'request', { id, time: Date.now(), op, payload, token, deliveryEpoch: delivery?.epoch })
    if (message.length > wireLimit) throw new Error('便签超出单页同步上限')
    let reply
    const options = delivery && { forceRelay: true, deadline: delivery.deadline, fresh: delivery.fresh }
    try { reply = await exchange(connection, message, options) }
    catch (error) {
      if (!delivery?.retry || pair !== connection || switching) throw error
      // Reuse the authenticated request ID. The host returns the original result even if its reply was lost.
      reply = await exchange(connection, message, { ...options, fresh: true })
    }
    let response
    try { response = unseal(connection.key, 'reply/' + id, reply.message) } catch {
      throw new Error('主机回复验证失败，请用主机重新生成的配对码重试')
    }
    if (connection === pair) via = reply.via
    if (!response.ok) throw Object.assign(new Error(response.error), { code: response.code })
    return op === 'test' ? reply.via : response.value
  }

  async function submitAI(op, payload) {
    const connection = pair
    if (!connection || switching) throw new Error('请先配对并连接主设备')
    if ((op === 'ask' || op === 'codex/notes') && Object.values(records).some(record => record.dirty)) await run()
    // A small read-only handshake tests the current relay before committing a new message.
    const handshake = fresh => request(connection, 'state', { aiDelivery: true }, undefined, { deadline: 8000, fresh })
    let state
    try { state = await handshake(false) }
    catch (error) {
      if (error.code || connection !== pair || switching) throw error
      state = await handshake(true)
    }
    if (connection !== pair || switching) throw new Error('主设备已切换，请重新发送')
    const epoch = state?.deliveryEpoch
    return request(connection, op, payload, undefined, { epoch, retry: Boolean(epoch) })
  }

  function identity(connection) {
    try {
      const key = 'momo-device/' + connection.room
      let id = localStorage.getItem(key)
      if (!id) { id = crypto.randomUUID(); localStorage.setItem(key, id) }
      const platform = ['Android','iPhone','iPad','Windows','Mac','Linux'].find(name => navigator.userAgent.includes(name)) || '设备'
      const proofName = 'momo-ssh-hint/' + connection.room + '/' + id
      let sshProof = localStorage.getItem(proofName)
      if (!sshProof) {
        sshProof = transferId() + transferId()
        localStorage.setItem(proofName, sshProof)
      }
      return { id, platform, sshProof }
    } catch { return undefined }
  }
  const index = connection => request(connection, 'index', identity(connection))

  async function probe() {
    const connection = pair
    if (!connection || running) return
    if (probing) return probing
    probing = (async () => {
      let recover = false
      try {
        const result = await request(connection, 'state', { ...identity(connection), watchNotes: true })
        if (connection !== pair || running) return
        peerLocked = result.locked
        recover = !peerLocked && (!verified || (!editing() && result.revision && result.revision !== syncedRevision))
      } catch (failure) {
        if (connection !== pair || running) return
        peerLocked = true
        verified = false
        error = failure.message
      } finally {
        probing = null
        change(state())
      }
      if (recover) void run(verified).catch(() => {})
    })()
    return probing
  }

  async function run(background = false) {
    if (!pair) return state()
    if (running) {
      await running
      if (deferred && (!background || !editing())) return run(background)
      return state()
    }
    if (switching) return state()
    const connection = pair
    deferred = false
    running = (async () => {
      let token
      try {
        const snapshot = await index(connection)
        peerLocked = snapshot.locked
        if (peerLocked) { verified = false; return }
        const known = new Set(snapshot.categories.map(item => item.id))
        const extra = readOnly ? [] : categories().filter(item => !known.has(item.id))
        const dirty = !readOnly && Object.values(records).some(record => record.dirty)
        const outdated = Object.entries(snapshot.revisions).some(([key, rev]) => records[key]?.rev !== rev)
        if (!extra.length && !dirty && !outdated) {
          await setCategories(snapshot.categories)
          if (follower) await reconcile(snapshot.revisions)
          syncedRevision = notesRevision(snapshot.categories, snapshot.revisions)
          verified = true
          last = new Date().toISOString()
          error = ''
          return
        }
        if (background && verified && editing()) { deferred = true; return }
        transferring = true
        change(state())
        const response = await request(connection, 'begin', extra)
        token = response.token
        await setCategories(response.categories)
        for (const [key, record] of Object.entries(records)) {
          if (readOnly || !record.dirty) continue
          try {
            const updated = await request(connection, 'put', { key, doc: record.doc, base: record.rev }, token)
            await accept(key, record, updated, true)
          } catch (failure) {
            if (failure.code !== 'NOTE_STALE') throw failure
            await keepDraft(key, record.doc)
            const updated = await request(connection, 'get', key, token)
            await accept(key, record, updated, false)
          }
        }
        const remote = readOnly ? response.revisions : await request(connection, 'materialize', undefined, token)
        // Pull recent pages first so today's view refreshes quickly.
        const missing = Object.keys(remote).filter(key => !records[key]?.dirty && records[key]?.rev !== remote[key])
          .sort((a, b) => b.slice(-10).localeCompare(a.slice(-10)))
        for (let offset = 0; offset < missing.length;) {
          const keys = missing.slice(offset, offset + (response.noteBatches ? noteBatchSize : 1))
          const previous = keys.map(key => records[key])
          const pages = response.noteBatches
            ? await request(connection, 'get-pages', keys, token)
            : [await request(connection, 'get', keys[0], token)]
          if (!Array.isArray(pages) || !pages.length || pages.length > keys.length) throw new Error('主机返回的便签批次无效')
          for (const [i, page] of pages.entries()) {
            const key = keys[i]
            if (page?.key !== key) throw new Error('主机返回的便签批次无效')
            const updated = page.separate ? await request(connection, 'get', key, token) : page
            if (updated.doc) await accept(key, previous[i], updated, false)
          }
          offset += pages.length
        }
        await request(connection, 'finish', undefined, token)
        token = undefined
        if (follower) await reconcile(remote)
        syncedRevision = notesRevision(response.categories, remote)
        verified = true
        last = new Date().toISOString()
        error = ''
      } catch (failure) {
        verified = false
        peerLocked = true
        error = failure.message
        throw failure
      } finally {
        if (token) await request(connection, 'finish', undefined, token).catch(() => {})
        transferring = false
        running = null
        change(state())
      }
    })()
    change(state())
    await running
    return state()
  }

  return {
    state,
    run,
    probe,
    disconnected(connection) {
      if (!pair || pair.key !== connection.key || pair.room !== connection.room ||
          pair.relay !== connection.relay || pair.fallback !== connection.fallback || pair.backupRoom !== connection.backupRoom) return
      tcpProbe?.abort('unavailable')
      peerLocked = true
      verified = false
      error = '主机连接中断，等待重新同步'
      change(state())
    },
    sshRoutes(scope) {
      if (switching || !pair || scope !== pair.room) throw new Error('请先配对并连接主设备')
      return [pair.relay, pair.fallback].filter(Boolean)
    },
    async sshOffer(scope, grant, room) {
      if (switching || !pair || scope !== pair.room) throw new Error('请在当前配对的从设备操作')
      const connection = pair, device = identity(connection)
      if (!device) throw new Error('当前设备身份不可用')
      try {
        await request(connection, grant ? 'ssh-offer/set' : 'ssh-offer/end', { device, grant, room })
        if (connection !== pair || switching) throw new Error('配对已变更，请重新允许连接')
      } catch (error) {
        if (/未知的同步请求|同步锁已失效/.test(error.message)) throw new Error('请先将主设备更新到支持异地 SSH 的版本')
        throw error
      }
    },
    async sshHint(scope, value) {
      const connection = pair
      if (!connection || switching || scope !== connection.room) throw new Error('请打开当前已配对主设备的共享设置')
      const device = identity(connection)
      if (!device) throw new Error('当前设备的本地存储不可用')
      try {
        const hint = await request(connection, value === undefined ? 'ssh-hint/get' : 'ssh-hint/set', { device, hint: value })
        if (pair !== connection || switching) throw new Error('主设备已切换，请重新打开共享设置')
        return hint
      } catch (error) {
        if (error.message === '未知的同步请求' || error.code === 'SYNC_BUSY' && error.message.includes('同步锁已失效')) {
          throw new Error('请将主设备更新到支持 SSH 地址共享的版本')
        }
        throw error
      }
    },
    async remoteBook(op, payload = {}) {
      const connection = pair
      if (!connection || switching) throw new Error('请先配对并连接保存私密便签的电脑')
      const device = identity(connection)
      if (!device) throw new Error('无法验证本设备，请先完成一次同步')
      try {
        if (op === 'begin') await request(connection, 'state', device)
        if (connection !== pair || switching) throw new Error('配对已变更，请重新打开')
        const result = await request(connection, 'private-book/' + op, { ...payload, device })
        if (connection !== pair || switching) throw new Error('配对已变更，请重新打开')
        return result
      } catch (error) {
        if (/未知的同步请求|同步锁已失效/.test(error.message)) throw new Error('请更新主设备上的桃桃后重试')
        throw error
      }
    },
    async test(code) {
      const connection = String(code ?? '').trim() ? parsePairing(code) : pair
      if (!connection) throw new Error('请先输入主机配对码')
      return request(connection, 'test')
    },
    async testTcpProbe(local, code, transport) {
      const connection = pair
      if (!connection || switching) return { status: 'unpaired' }
      if (String(code ?? '').trim()) {
        let target
        try { target = parsePairing(code) } catch { return { status: 'unpaired' } }
        if (target.key !== connection.key || target.room !== connection.room || target.relay !== connection.relay) return { status: 'unpaired' }
      }
      if (tcpProbe) return { status: 'busy' }
      const device = identity(connection)
      if (!device) return { status: 'unavailable' }
      const current = new AbortController()
      tcpProbe = current
      try {
        return await pairedTcpProbe(local, (op, data) => request(connection, op, data), device, current.signal, transport)
      } finally {
        tcpProbe = undefined
      }
    },
    async edit(payload) {
      if (state().locked) throw new Error('正在同步，完成后可编辑便签')
      try {
        return await request(pair, 'edit', payload)
      } catch (failure) {
        if (failure.code === 'NOTE_STALE') await keepDraft(payload.key, payload.doc)
        else await probe()
        throw failure
      }
    },
    async addCategory(item) {
      if (state().locked) throw new Error('正在同步，完成后可新建分类')
      return request(pair, 'category', item)
    },
    async init() {
      const code = await loadCode()
      if (code) {
        try { pair = parsePairing(code) } catch (failure) { error = failure.message }
      }
      await activate(pair, code)
    },
    async pairWith(code) {
      const next = parsePairing(code)
      if (switching) throw new Error('正在切换设备，请稍候')
      tcpProbe?.abort()
      switching = true
      change(state())
      try {
        if (running) await running.catch(() => {})
        await index(next)
        await saveCode(String(code).trim())
        await activate(next)
        pair = next
        via = undefined
        verified = false
        peerLocked = true
        last = ''
        error = ''
      } finally { switching = false; change(state()) }
      return run()
    },
    async unpair() {
      if (switching) throw new Error('正在切换设备，请稍候')
      tcpProbe?.abort()
      switching = true
      change(state())
      try {
        if (running) await running.catch(() => {})
        await saveCode('')
        pair = undefined
        verified = false
        via = undefined
        peerLocked = true
        last = error = ''
        await activate(undefined)
      } finally { switching = false; change(state()) }
      return state()
    },
    async ask(payload) {
      if (!pair) throw new Error('请先配对主机')
      return submitAI('ask', payload)
    },
    async codex(op, payload) {
      if (!pair) throw new Error('请先在「设备同步」配对主机')
      if (['send', 'notes', 'steer'].includes(op)) return submitAI('codex/' + op, payload)
      return request(pair, 'codex/' + op, payload)
    },
    async update(op, payload) {
      if (!pair || switching) throw new Error('请连接已配对的主设备后重试')
      const connection = pair
      try {
        const value = await request(connection, 'update/' + op, payload)
        if (pair !== connection || switching) throw new Error('主设备已切换，请重新检查更新')
        return value
      } catch (error) {
        if (error.message.includes('未知的同步请求')) throw new Error('请先更新主设备的桃桃便签')
        throw error
      }
    },
  }
}
