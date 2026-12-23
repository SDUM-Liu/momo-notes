const assert = require('node:assert/strict')
const fs = require('node:fs')
const net = require('node:net')
const os = require('node:os')
const path = require('node:path')
const { spawn } = require('node:child_process')
const { _electron } = require(process.env.MOMO_PLAYWRIGHT || 'playwright')
const { openStore, localDay } = require('../desktop/data.cjs')
const { checkDisplay } = require('../desktop/display-check.cjs')
const { randomBytes } = require('node:crypto')
const { parsePairing, seal, unseal } = require('../shared/sync.mjs')

const root = path.resolve(__dirname, '..')
const day = localDay()
const historyDay = '2025-02-01'
const custom = { id: 'cat-' + 'd'.repeat(32), name: '测试分类' }
const doc = text => ({ type: 'doc', content: [{ type: 'paragraph', content: [{ type: 'text', text }] }] })
const localText = 'Local follower notes are kept separately'
const hostText = 'First note from the main computer'
const followerText = 'Edited on the paired computer'
const refreshedText = 'Updated note from the main computer'
const hostLabel = '主机已在线，可以扫码配对。'

async function freePort() {
  const listener = net.createServer()
  await new Promise(resolve => listener.listen(0, '127.0.0.1', resolve))
  const { port } = listener.address()
  await new Promise(resolve => listener.close(resolve))
  return port
}

async function launch(profile) {
  const app = await _electron.launch({
    executablePath: require('electron'), args: [root],
    env: { ...process.env, MOMO_DATA_DIR: profile },
  })
  try {
    const page = await app.firstWindow()
    await page.waitForSelector('body[data-mode=pet]')
    await page.locator('#mascot').click()
    await page.waitForSelector('body[data-mode=note]')
    return { app, page }
  } catch (error) {
    await app.close()
    throw error
  }
}

async function openSync(page) {
  await page.locator('#settings').click()
  await page.locator('#settings-sync').click()
}

async function waitText(page, selector, text) {
  await page.waitForFunction(({ selector, text }) => document.querySelector(selector).textContent.includes(text),
    { selector, text })
}

function savedText(page) {
  return page.evaluate(async date => (await window.momo.openNote(date)).doc.content[0].content[0].text, day)
}

function waitSaved(page, text) {
  return page.waitForFunction(async ({ day, text }) =>
    (await window.momo.openNote(day)).doc.content[0].content[0].text === text, { day, text })
}

async function checkIme(page, code) {
  const { key } = parsePairing(code)
  async function exchange(op, token, payload = []) {
    const id = randomBytes(12).toString('hex')
    const wire = seal(key, 'request', { id, time: Date.now(), op, payload, token })
    const reply = await page.evaluate(message => window.momo.syncExchange(message), wire)
    const result = unseal(key, 'reply/' + id, reply)
    assert.equal(result.ok, true, result.error)
    return result.value
  }
  await page.locator('#sync-back').click()
  await page.locator('#settings-view .back').click()
  const cdp = await page.context().newCDPSession(page)
  const editor = page.locator('.tiptap')
  const saved = () => savedText(page)
  const compose = text => cdp.send('Input.imeSetComposition', { text, selectionStart: text.length, selectionEnd: text.length })
  await editor.focus()
  await page.keyboard.press('Control+End')
  await page.keyboard.press('ArrowLeft')
  let inserted = ''
  const expected = () => hostText.slice(0, -1) + inserted + hostText.slice(-1)
  // Exercise both orders with a real sync lease and Chromium's IME, without refocusing.
  for (const [pinyin, character, finishFirst] of [['tao', '桃', true], ['zi', '子', false]]) {
    await compose(pinyin)
    await waitText(page, '.tiptap', pinyin)
    const { token } = await exchange('begin')
    assert.equal(await saved(), expected(), 'preedit must not reach synchronized storage')
    assert.ok(await editor.evaluate(el => el.isContentEditable && el === document.activeElement))
    if (finishFirst) await exchange('finish', token)
    await cdp.send('Input.insertText', { text: character })
    if (!finishFirst) {
      await page.waitForSelector('#note-locked')
      assert.equal(await saved(), expected())
      await exchange('finish', token)
    }
    inserted += character
    await waitSaved(page, expected())
    await waitText(page, '#status', '已保存')
    assert.equal(await saved(), expected())
    assert.equal(await editor.textContent(), expected())
    assert.ok(await editor.evaluate(el => el === document.activeElement))
  }
  await page.keyboard.type('!')
  inserted += '!'
  await waitText(page, '#status', '已保存')
  assert.equal(await saved(), expected())
  // Cancelling preedit should accept the remote revision without creating a conflict.
  await compose('quxiao')
  const remote = expected() + ' remote'
  const { token, revisions } = await exchange('begin')
  await exchange('put', token, { key: day, doc: doc(remote), base: revisions[day] })
  await exchange('finish', token)
  assert.ok((await editor.textContent()).includes('quxiao'))
  await compose('')
  await waitText(page, '.tiptap', remote)
  assert.equal(await saved(), remote)
  // A real conflicting edit must keep both the local commit and the remote document.
  await page.keyboard.press('Control+End')
  await compose('gao')
  const next = await exchange('begin')
  await exchange('put', next.token, { key: day, doc: doc(hostText), base: next.revisions[day] })
  await cdp.send('Input.insertText', { text: '稿' })
  await page.waitForSelector('#note-locked')
  await exchange('finish', next.token)
  await waitText(page, '#status', '主机已有更新')
  assert.equal(await saved(), hostText)
  assert.equal(await editor.textContent(), remote + '稿')
  await page.locator('#reload-shared-note').click()
  await waitText(page, '.tiptap', hostText)
  assert.ok((await page.locator('#saved-editor-draft').inputValue()).includes(remote + '稿'))
  await cdp.detach()
  await openSync(page)
  console.log('PASS IME composition, caret, cancellation and conflicting remote edits during sync')
}

async function main() {
  const mainProfile = fs.mkdtempSync(path.join(os.tmpdir(), 'momo-sync-main-'))
  const followerProfile = fs.mkdtempSync(path.join(os.tmpdir(), 'momo-sync-follower-'))
  const mainStore = openStore(mainProfile)
  mainStore.saveNote(day, doc(hostText))
  mainStore.addCategory(custom)
  mainStore.saveNote(historyDay, doc('Earlier content in a shared category'), custom.id)
  openStore(followerProfile).saveNote(day, doc(localText))
  const port = await freePort()
  const relay = spawn(process.execPath, [path.join(root, 'relay/server.mjs')], {
    env: { ...process.env, PORT: String(port) },
  })
  let host, client
  try {
    await new Promise((resolve, reject) => {
      relay.stdout.once('data', resolve)
      relay.once('error', reject)
      relay.once('exit', () => reject(new Error('Relay did not start')))
    })
    host = await launch(mainProfile)
    await openSync(host.page)
    await host.page.locator('#sync-relay-settings summary').click()
    await host.page.locator('#sync-relay').fill('http://127.0.0.1:' + port)
    await host.page.locator('#sync-fallback').fill('')
    await host.page.locator('#sync-enable').click()
    await waitText(host.page, '#sync-status', hostLabel)
    await host.page.waitForFunction(() => document.getElementById('sync-code').value.startsWith('momo2:'))
    const code = await host.page.locator('#sync-code').inputValue()
    await checkIme(host.page, code)
    client = await launch(followerProfile)
    await openSync(client.page)
    await client.page.locator('#sync-role-follower').click()
    await client.page.locator('#sync-pair-code').fill(code)
    await client.page.locator('#sync-test').click()
    await waitText(client.page, '#sync-test-status', '配对码可用')
    await client.page.locator('#sync-pair').click()
    await waitText(client.page, '#sync-status', '从设备 · 可编辑')
    await client.page.locator('#sync-back').click()
    await client.page.locator('#settings-view .back').click()
    await waitText(client.page, '.tiptap', hostText)
    await waitText(client.page, '#categories', custom.name)
    assert.equal(await client.page.evaluate(async ({ date, id }) => {
      const page = await window.momo.openNote(date, id)
      return page.doc.content[0].content[0].text
    }, { date: historyDay, id: custom.id }), 'Earlier content in a shared category')
    const editor = client.page.locator('.tiptap[contenteditable="true"]')
    await editor.fill(followerText)
    await waitText(client.page, '#status', '已保存')
    const cdp = await client.page.context().newCDPSession(client.page)
    await client.page.keyboard.press('Control+End')
    await cdp.send('Input.imeSetComposition', { text: 'xie', selectionStart: 3, selectionEnd: 3 })
    await waitText(client.page, '.tiptap', 'xie')
    assert.equal(await savedText(host.page), followerText)
    await cdp.send('Input.insertText', { text: '写' })
    await waitSaved(host.page, followerText + '写')
    await cdp.detach()
    await waitText(client.page, '#status', '已保存')
    await client.page.locator('#new-category').click()
    await client.page.locator('#category-name').fill('从设备分类')
    await client.page.locator('#category-form button[type=submit], #category-form button:not([type])').first().click()
    await waitText(client.page, '#categories', '从设备分类')
    await waitText(host.page, '#categories', '从设备分类')
    await client.page.getByRole('tab', { name: '待办', exact: true }).click()
    await waitText(client.page, '.tiptap', followerText)
    assert.match(await client.page.evaluate(async () => {
      try { await window.momo.enableSync(true) } catch (error) { return error.message }
    }), /请先取消从设备配对/)
    // While this editor has focus, the background refresh defers fetching newer content.
    await editor.focus()
    await host.page.evaluate(({ day, doc }) => window.momo.saveNote(day, doc), { day, doc: doc(refreshedText) })
    await editor.fill('Conflicting local draft')
    await waitText(client.page, '#status', '主机已有更新')
    assert.match(JSON.stringify(await host.page.evaluate(day => window.momo.openNote(day), day)), new RegExp(refreshedText))
    await client.page.locator('#reload-shared-note').click()
    await waitText(client.page, '.tiptap', refreshedText)
    assert.match(await client.page.locator('#saved-editor-draft').inputValue(), /Conflicting local draft/)
    await openSync(client.page)
    await client.page.locator('#sync-now').click()
    await waitText(client.page, '.tiptap', refreshedText)
    await host.page.locator('#sync-enable').click()
    await client.app.close()
    client = await launch(followerProfile)
    await waitText(client.page, '.tiptap', refreshedText)
    assert.equal(await client.page.locator('.tiptap').getAttribute('contenteditable'), 'false')
    await openSync(client.page)
    await client.page.locator('#sync-unpair').click()
    await client.page.locator('#sync-back').click()
    await client.page.locator('#settings-view .back').click()
    await waitText(client.page, '.tiptap', localText)
    assert.equal(await client.page.locator('.tiptap').getAttribute('contenteditable'), 'true')
    await openSync(client.page)
    await client.page.locator('#sync-relay-settings summary').click()
    await client.page.locator('#sync-relay').fill('http://127.0.0.1:' + port)
    await client.page.locator('#sync-fallback').fill('')
    await client.page.locator('#sync-enable').click()
    await waitText(client.page, '#sync-status', hostLabel)
    assert.match(await checkDisplay(), /电脑检查时间/)
    console.log('PASS desktop follower writes notes and categories to the primary, refreshes, and restores its local notes on unpair')
  } finally {
    if (client) await client.app.close().catch(() => {})
    if (host) await host.app.close().catch(() => {})
    relay.kill()
  }
}

main().catch(error => { console.error(error); process.exitCode = 1 })
