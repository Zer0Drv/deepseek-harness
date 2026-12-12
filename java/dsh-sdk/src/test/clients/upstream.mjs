// Pass the built upstream TypeScript SDK entry point as the first argument.
import assert from 'node:assert/strict'
import { mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const { DeepSeekHarness } = await import(pathToFileURL(process.argv[2]).href)
const processCwd = await mkdtemp(join(tmpdir(), 'dsh-java-work-'))
const dshHome = await mkdtemp(join(tmpdir(), 'dsh-java-home-'))
const options = {
  dshBin: fileURLToPath(new URL('../../main/node/dsh.mjs', import.meta.url)),
  env: { ...process.env, DSH_JAVA_DEMO: '1', DSH_JAVA_HOME: '' },
  processCwd, dshHome, requestTimeoutMs: 10000,
}
try {
  const client = new DeepSeekHarness(options)
  let sessionId
  try {
    const result = await client.run('你好')
    assert.equal(result.finalResponse, '[Demo] 你好')
    assert.equal(result.finishReason, 'completed')
    sessionId = result.sessionId
    const tools = await client.run('/list')
    assert.ok(tools.events.some(event => event.type === 'tool/call'))
    assert.ok(tools.events.some(event => event.type === 'tool/result'))
  } finally {
    await client.close()
  }
  const other = new DeepSeekHarness(options)
  try {
    const session = await other.resumeSession(sessionId)
    const resumed = await session.run('continue')
    assert.equal(resumed.finalResponse, '[Demo] continue')
    assert.equal(resumed.sessionId, sessionId)
    assert.equal(resumed.events.at(-1).data.turn, 2)
  } finally {
    await other.close()
  }
  console.log('TypeScript SDK prompt and resume passed')
} finally {
  await rm(processCwd, { recursive: true, force: true })
  await rm(dshHome, { recursive: true, force: true })
}
