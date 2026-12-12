/** Local contract checks for forwarding one conversation turn without duplicating its context. */
import { strict as assert } from 'node:assert'
import test from 'node:test'
import { JavaAdapter } from './provider.mjs'
import { realpath } from 'node:fs/promises'

const user = text => ({ role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text }] })

test('the bridge refuses a changed prompt or a stale retry before running the Agent', async () => {
  const cwd = await realpath(process.cwd())
  const posted = []
  const context = { sessions: { get: id => ({ id }) }, workingDirectory: { get: () => cwd } }
  const adapter = new JavaAdapter(context, {
    cwd,
    async post(action, payload) {
      if (action === 'attach') return Response.json({ id: payload.id })
      if (action === 'history') return Response.json([user('first')])
      if (action === 'prompt') {
        posted.push(payload)
        return new Response('{"type":"text","text":"OK"}\n{"type":"done","text":"OK"}\n')
      }
      throw new Error('Unexpected action ' + action)
    },
  })
  const run = (sessionId, messages) => Array.fromAsync(adapter.stream({ sessionId, messages, model: 'java-default' }))
  const reply = { role: 'assistant', content: [{ type: 'text', text: 'answer' }] }
  await assert.rejects(run('a', [user('first')]), /diverged/)
  await assert.rejects(run('a', [user('edited'), reply, user('second')]), /diverged/)
  assert.equal(posted.length, 0)
  const messages = [user('first'), reply, user('second')]
  const chunks = await run('a', messages)
  await run('b', messages)
  assert.equal(chunks.find(chunk => chunk.type === 'block-end').block.text, 'OK')
  assert.equal(posted[0].prompt, 'second')
  assert.notEqual(posted[0].id, posted[1].id)
})
