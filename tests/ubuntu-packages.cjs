const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { _electron } = require(process.env.MOMO_PLAYWRIGHT)
const { version } = require('../package.json')

async function smoke(executable) {
  const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'momo-ubuntu-package-'))
  const instance = await _electron.launch({
    executablePath: path.resolve(executable),
    args: [],
    env: { ...process.env, XDG_CONFIG_HOME: profile },
  })
  try {
    const page = await instance.firstWindow()
    await page.waitForSelector('body[data-mode=pet]')
    const state = await page.evaluate(() => window.momo.getState())
    assert.equal(state.update.version, version)
    assert.notEqual(state.update.status, 'unavailable')
    await page.locator('#mascot').click()
    await page.waitForSelector('body[data-mode=note] .ProseMirror[contenteditable=true]')
    console.log('Opened packaged editor on Ubuntu 22.04:', executable, version)
  } finally {
    await instance.close()
  }
}

async function main() {
  for (const executable of process.argv.slice(2)) await smoke(executable)
}
main().catch(error => { console.error(error); process.exitCode = 1 })
