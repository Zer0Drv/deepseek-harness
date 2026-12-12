// Real ACP client, local Messages stream. No provider credentials or network service needed.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, readFile, rm } from 'node:fs/promises'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Readable, Writable } from 'node:stream'
import { fileURLToPath, pathToFileURL } from 'node:url'

const { client, methods, ndJsonStream } = await import(pathToFileURL(process.argv[2]).href)
const jar = fileURLToPath(new URL('../../../../dsh-cli/target/dsh-java.jar', import.meta.url))
const root = await mkdtemp(join(tmpdir(), 'dsh-acp-permissions-'))
const calls = []
const permissions = []
const mock = createServer(async (req, res) => {
  let text = ''
  req.setEncoding('utf8')
  for await (const part of req) text += part
  calls.push(JSON.parse(text))
  const n = calls.length
  const block = n % 2
    ? { type: 'tool_use', id: 'c' + n, name: 'write', input: { file_path: 'file' + n, content: 'approved' } }
    : { type: 'text', text: 'ok' }
  const stream = [
    { type: 'message_start', message: { usage: {} } },
    { type: 'content_block_start', index: 0, content_block: block },
    { type: 'content_block_stop', index: 0 },
    { type: 'message_delta', delta: { stop_reason: n % 2 ? 'tool_use' : 'end_turn' } },
    { type: 'message_stop' },
  ]
  res.writeHead(200, { 'Content-Type': 'text/event-stream' })
  res.end(stream.map(frame => 'data: ' + JSON.stringify(frame) + '\n\n').join(''))
})
mock.listen(0, '127.0.0.1')
await once(mock, 'listening')
const child = spawn('java', ['-jar', jar, 'acp', '--permission-mode', 'workspace-write',
  '--home', join(root, 'home')], {
  cwd: root,
  env: { ...process.env, DSH_PROVIDER: 'deepseek', DEEPSEEK_API_KEY: '',
    DEEPSEEK_BASE_URL: 'http://127.0.0.1:' + mock.address().port },
  stdio: ['pipe', 'pipe', 'inherit'],
})
const exited = once(child, 'exit')
const timer = setTimeout(() => child.kill('SIGTERM'), 25000)
try {
  const connection = client({ name: 'dsh-java-approval-test' })
    .onNotification(methods.client.session.update, () => {})
    .onRequest(methods.client.session.requestPermission, ({ params }) => {
      permissions.push(params)
      return { outcome: { outcome: 'selected', optionId: permissions.length === 1 ? 'allow-once' : 'reject-once' } }
    })
    .connect(ndJsonStream(Writable.toWeb(child.stdin), Readable.toWeb(child.stdout)))
  const agent = connection.agent
  await agent.request(methods.agent.initialize, { protocolVersion: 1, clientCapabilities: {} })
  const session = methods.agent.session
  const { sessionId } = await agent.request(session.new, { cwd: root, mcpServers: [] })
  await agent.request(session.setConfigOption, { sessionId, configId: 'reasoning_effort', value: 'low' })
  for (const text of ['write first', 'write second']) {
    const done = await agent.request(session.prompt, { sessionId, prompt: [{ type: 'text', text }] })
    assert.equal(done.stopReason, 'end_turn')
  }
  assert.equal(calls.length, 4)
  assert.equal(calls[0].output_config.effort, 'low')
  assert.deepEqual(permissions.map(p => p.toolCall.toolCallId), ['c1', 'c3'])
  assert.equal(await readFile(join(root, 'file1'), 'utf8'), 'approved')
  await assert.rejects(readFile(join(root, 'file3')), { code: 'ENOENT' })
  await agent.request(session.close, { sessionId })
  console.log('ACP SDK configuration, single grant and denied second write passed')
} finally {
  child.stdin.end()
  const [code] = await exited
  clearTimeout(timer)
  mock.close()
  await rm(root, { recursive: true, force: true })
  assert.equal(code, 0)
}
