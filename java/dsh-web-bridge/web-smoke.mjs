/** Keyless browser smoke for the packaged Java launcher and repository-built Web profile. */
import { strict as assert } from 'node:assert'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, mkdir, rm } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { fileURLToPath } from 'node:url'
import test from 'node:test'

const root = fileURLToPath(new URL('../../', import.meta.url))
const { chromium } = createRequire(join(root, 'apps/web/package.json'))('playwright')

/** Launch both browser profiles against isolated workspaces, with no model credentials. */
async function launch(t, original) {
  const dir = await mkdtemp(join(tmpdir(), 'java-web-test-'))
  const cwd = join(dir, 'workspace')
  await mkdir(cwd)
  const host = spawn('java', [
    '-jar', join(root, 'java/dsh-cli/target/dsh-java.jar'), 'web',
    ...original ? ['--ui', 'original', '--browse-picker'] : ['--ui', 'compact'],
    '--home', join(dir, 'home'), '--cwd', cwd, '--port', '0', '--demo',
    '--no-open', '--shutdown-on-stdin-close',
  ], { cwd: root, stdio: ['pipe', 'pipe', 'inherit'] })
  const closed = once(host, 'close')
  let browser
  t.after(async () => {
    await browser?.close()
    host.stdin.end()
    const kill = setTimeout(() => host.kill(), 8000)
    try {
      const [code] = await closed
      assert.equal(code, 0, 'the host should exit cleanly')
    } finally {
      clearTimeout(kill)
      await rm(dir, { recursive: true, force: true })
    }
  })
  const lines = createInterface({ input: host.stdout, crlfDelay: Infinity })
  const ready = Promise.withResolvers()
  lines.on('line', line => {
    const url = line.match(/http:\/\/127\.0\.0\.1:\d+\/\?token=[\w-]+/)
    if (url) ready.resolve(url[0])
  })
  lines.once('close', () => ready.reject(new Error('Original Web host exited before readiness')))
  const deadline = setTimeout(() => ready.reject(new Error('Timed out waiting for Java Web')), 60_000)
  const url = await ready.promise.finally(() => clearTimeout(deadline))
  browser = await chromium.launch({ executablePath: process.env.CHROMIUM_EXECUTABLE })
  const page = await browser.newPage({ locale: 'en-US', viewport: { width: 1500, height: 900 } })
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  await page.goto(url)
  return { page, errors }
}

test('the original composer submits to Java and restores the same reply once after reload', { timeout: 120_000 }, async t => {
  const { page, errors } = await launch(t, true)
  await page.waitForSelector('[class*="frame"]')
  await page.getByRole('button', { name: 'Continue', exact: true }).click()
  await page.getByText('Preview Notice', { exact: true }).waitFor({ state: 'hidden' })
  await page.addLocatorHandler(page.getByRole('button', { name: 'Configure later', exact: true }),
    async button => button.click())
  const input = page.locator('[data-composer-input][contenteditable=true]').first()
  await input.fill('Java Web smoke')
  await input.press('Enter')
  const reply = page.getByText('[Demo] Java Web smoke', { exact: true })
  await reply.waitFor()
  await page.reload()
  await reply.waitFor()
  assert.equal(await reply.count(), 1)
  assert.equal(await page.locator('[data-chat-flow-kind="user"]').count(), 1)
  await input.fill('继续对话')
  await input.press('Enter')
  await page.getByText('[Demo] 继续对话', { exact: true }).waitFor()
  assert.equal(await page.locator('[data-chat-flow-kind="user"]').count(), 2)
  await input.fill('/list')
  await input.press('Enter')
  await page.getByText('Java tool · list', { exact: true }).waitFor({ timeout: 10_000 })
  await page.getByText('Java tool result · list', { exact: true }).waitFor({ timeout: 10_000 })
  assert.deepEqual(errors, [])
})

test('compact Web resumes a tool turn after a reload, pages events and restores an archive', { timeout: 90_000 }, async t => {
  const { page, errors } = await launch(t, false)
  await page.locator('#status.ready').waitFor()
  await page.locator('[data-prompt]').first().click()
  await page.locator('#send').click()
  await page.locator('article.assistant button').waitFor()
  await page.locator('#archive:enabled').waitFor()
  await page.reload()
  await page.locator('article.assistant button').waitFor()
  assert.equal(await page.locator('details').count(), 2)
  const [cursor, second] = await page.evaluate(async () => {
    async function events(after) {
      const response = await fetch('/api/events', {
        method: 'POST', headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ id: sessionStorage.getItem('session'), after, limit: 2 }),
      })
      return response.json()
    }
    const first = await events(-1)
    return [first.next, (await events(first.next)).events[0].seq]
  })
  assert.equal(second, cursor + 1)
  await page.locator('#archive').click()
  await page.locator('#archived').click()
  await page.locator('#sessions .restore').click()
  await page.locator('#sessions button').click()
  await page.locator('article.assistant button').waitFor()
  assert.equal(await page.locator('details').count(), 2)
  assert.deepEqual(errors, [])
})
