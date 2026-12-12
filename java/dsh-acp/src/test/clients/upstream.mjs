// Run against @agentclientprotocol/sdk 1.4.0 from the upstream workspace.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Readable, Writable } from 'node:stream'
import { fileURLToPath, pathToFileURL } from 'node:url'

const { client, methods, ndJsonStream } = await import(pathToFileURL(process.argv[2]).href)
const jar = fileURLToPath(new URL('../../../../dsh-cli/target/dsh-java.jar', import.meta.url))
const root = await mkdtemp(join(tmpdir(), 'dsh-acp-test-'))
const child = spawn('java', ['-jar', jar, 'acp', '--demo', '--home', join(root, 'home')], {
  cwd: root,
  stdio: ['pipe', 'pipe', 'inherit'],
})
const exited = once(child, 'exit')
const timer = setTimeout(() => child.kill('SIGTERM'), 25000)
try {
  const updates = []
  const connection = client({ name: 'dsh-java-acp-test' })
    .onNotification(methods.client.session.update, ({ params }) => {
      updates.push(params.update)
    })
    .connect(ndJsonStream(Writable.toWeb(child.stdin), Readable.toWeb(child.stdout)))
  const agent = connection.agent
  const init = await agent.request(methods.agent.initialize, { protocolVersion: 1, clientCapabilities: {} })
  assert.equal(init.protocolVersion, 1)
  assert.ok(init.agentCapabilities.sessionCapabilities.resume)
  const session = methods.agent.session
  const { sessionId } = await agent.request(session.new, { cwd: root, mcpServers: [] })
  const prompt = text => agent.request(session.prompt, { sessionId, prompt: [{ type: 'text', text }] })
  assert.equal((await prompt('/list')).stopReason, 'end_turn')
  assert.deepEqual(updates.map(u => u.sessionUpdate), ['tool_call', 'tool_call_update', 'agent_message_chunk'])
  assert.equal(updates[0].toolCallId, updates[1].toolCallId)
  assert.equal(updates[1].status, 'completed')
  await agent.request(session.close, { sessionId })
  assert.equal((await agent.request(session.list, { cwd: root })).sessions[0].sessionId, sessionId)
  await agent.request(session.resume, { cwd: root, mcpServers: [], sessionId })
  assert.equal((await prompt('你好')).stopReason, 'end_turn')
  assert.equal(updates.at(-1).content.text, '[Demo] 你好')
  await agent.request(session.close, { sessionId })
  console.log('ACP SDK prompt, tools, close, list and resume passed')
} finally {
  child.stdin.end()
  const [code] = await exited
  clearTimeout(timer)
  await rm(root, { recursive: true, force: true })
  assert.equal(code, 0)
}
