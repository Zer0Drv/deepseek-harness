/**
 * Cordis provider for the Java-owned turn runner. Only the local host sees the API cookie.
 * Node serves its original UI, while tool execution and model history stay in Java.
 */
import { createHash } from 'node:crypto'
import { once } from 'node:events'
import { realpath } from 'node:fs/promises'
import { createInterface } from 'node:readline'
import { LlmAdapter, attributionHeaders, resolveRetryPolicy } from '@deepseek-ai/dsh-llm'

export const name = 'java-web-agent'
export const inject = ['llm', 'sessions', 'workingDirectory', 'workspaceRegistry', 'appExit']

const provider = 'java-agent'
const defaultModel = 'java-default'

/** Read a single launch record before advertising the model. EOF terminates the owned host. */
async function connect(ctx) {
  const channel = createInterface({ input: process.stdin, crlfDelay: Infinity })
  const onClose = () => ctx.appExit(0)
  channel.on('close', onClose)
  ctx.effect(() => () => {
    channel.off('close', onClose)
    channel.close()
  })
  const [line] = await once(channel, 'line', { signal: AbortSignal.timeout(15_000) })
  let record
  try {
    record = JSON.parse(line)
  } catch (error) {
    // JSON parse errors can quote the untrusted record, including the cookie.
    throw new Error('Invalid Java Web handshake')
  }
  const { port, cookie, cwd, demo, model, models } = record
  if (!Number.isInteger(port) || port < 1 || port > 65535 ||
      typeof cookie !== 'string' || !new RegExp('^dsh_java_' + port + '=[0-9a-f]{64}$').test(cookie) ||
      cwd !== await realpath(process.cwd()) || typeof demo !== 'boolean' ||
      !Array.isArray(models) || !models.every(item => typeof item === 'string') ||
      typeof model !== 'string') throw new Error('Invalid Java Web configuration')
  const headers = { ...attributionHeaders(), cookie, 'content-type': 'application/json' }
  const post = async (action, data, signal) => {
    const response = await fetch('http://127.0.0.1:' + port + '/api/' + action, {
      method: 'POST', headers, body: JSON.stringify(data), redirect: 'error', signal,
    })
    if (!response.ok) {
      await response.body?.cancel()
      throw new Error('Java Web rejected ' + action + ' (HTTP ' + response.status + ')')
    }
    return response
  }
  return { cwd, demo, model, models, post }
}

/** Forward only new user text. Java loads prior messages and its own instructions from its own store. */
function conversation(messages) {
  const prior = []
  const input = []
  for (const message of messages) {
    if (message.role === 'assistant' && input.length) prior.push(input.splice(0).join('\n'))
    if (message.role !== 'user' || message.source?.kind !== 'user') continue
    for (const block of message.content) {
      if (block.type !== 'text') throw new Error('The Java UI bridge accepts text prompts only.')
      input.push(block.text)
    }
  }
  if (!input.length) throw new Error('A new text prompt is required.')
  return { prior, prompt: input.join('\n') }
}

/** Render tool activity as inert fenced text, never as an upstream tool invocation. */
function toolText(event) {
  const call = event.type === 'tool_call'
  const title = call ? 'Java tool' : event.error ? 'Java tool error' : 'Java tool result'
  const body = call ? JSON.stringify(event.input, null, 2) : event.output
  const preview = body.length > 2048 ? body.slice(0, 2048) + '\n…' : body
  const fence = '\x60\x60\x60'
  const tool = event.name.replace(/[^A-Za-z0-9_-]/g, '_')
  return '\n\n**' + title + ' · ' + tool + '**\n\n' + fence + 'text\n' +
    preview.replaceAll('\x60', '\\u0060') + '\n' + fence + '\n\n'
}

/** Keep partial UTF-8 and JSON records until a newline arrives. */
async function* readEvents(body) {
  let pending = ''
  for await (const part of body.pipeThrough(new TextDecoderStream())) {
    const lines = (pending + part).split('\n')
    pending = lines.pop()
    for (const line of lines) if (line) yield JSON.parse(line)
  }
  if (pending) throw new Error('Incomplete Java event at end of stream')
}

/** Text adapter for the original Host's agent loop. A failed turn cannot be retried automatically. */
export class JavaAdapter extends LlmAdapter {
  #api
  #ctx

  constructor(ctx, api) {
    super()
    this.#ctx = ctx
    this.#api = api
  }

  providerInfo() {
    return { id: provider, name: 'DSH Java' }
  }

  providerRetryPolicy() {
    return resolveRetryPolicy({ mode: 'normal', maxRetries: 0 }, name)
  }

  async listModels() {
    const { demo, model, models } = this.#api
    const primary = { provider, id: defaultModel, name: demo ? 'Java · Demo' : 'Java · ' + model }
    if (demo) return [primary]
    return [primary, ...models.filter(item => item !== model).map(id => ({ provider, id, name: 'Java · ' + id }))]
  }

  async resolveModel(_, model) {
    const entry = (await this.listModels()).find(item => item.id === model)
    if (!entry) throw new Error('Select a model advertised by the Java Web provider.')
    return entry
  }

  async * stream({ messages, model, sessionId, purpose, signal }) {
    if (purpose || !sessionId) throw new Error('Java Web supports interactive conversation turns only.')
    signal?.throwIfAborted()
    const session = this.#ctx.sessions.get(sessionId)
    if (!session || await realpath(this.#ctx.workingDirectory.get(session)) !== this.#api.cwd) {
      throw new Error('Select the workspace specified by --cwd when starting Java Web.')
    }
    const { prompt, prior } = conversation(messages)
    const id = 'react-' + createHash('sha256').update(JSON.stringify([this.#api.cwd, sessionId])).digest('hex')
    const post = this.#api.post
    const attach = await post('attach', { id }, signal)
    if ((await attach.json()).id !== id) throw new Error('Could not attach the Java session.')
    // Reject stale edits, forks and ambiguous retries before starting another model request.
    const history = await (await post('history', { id }, signal)).json()
    const prompts = history
      .filter(message => message.role === 'user' && message.content[0]?.type === 'text')
      .map(message => message.content[0].text)
    if (prior.length !== prompts.length || prior.some((item, i) => item !== prompts[i])) {
      throw new Error('The Java conversation has diverged. Start a new session to avoid repeating a turn.')
    }
    const request = { id, prompt, ...(model === defaultModel ? {} : { model }) }
    const response = await post('prompt', request, signal)
    let text = ''
    let answerStarted = false
    let finished = false
    try {
      for await (const event of readEvents(response.body)) {
        signal?.throwIfAborted()
        switch (event.type) {
          case 'tool_call':
          case 'tool_result':
          case 'text':
          case 'done': {
            if (event.type === 'done') finished = true
            const tool = event.type === 'tool_call' || event.type === 'tool_result'
            const delta = tool ? toolText(event) : finished && answerStarted ? '' : event.text
            answerStarted = !tool
            if (!delta) break
            if (!text) yield { type: 'block-start', index: 0, blockType: 'text' }
            text += delta
            yield { type: 'text-delta', index: 0, text: delta }
            break
          }
          case 'cancelled':
          case 'error':
            finished = true
            throw new Error(event.message || 'Java Web stopped generation.')
          default:
            // Internal Java status events do not add model content.
            break
        }
      }
      signal?.throwIfAborted()
      if (!finished || !text) throw new Error('Java Web closed before completing the turn.')
      yield { type: 'block-end', index: 0, block: { type: 'text', text } }
      yield { type: 'finish', reason: { kind: 'stop' } }
    } finally {
      if (!finished) {
        const response = await post('cancel', { id }, AbortSignal.timeout(3000))
        await response.body.cancel()
      }
    }
  }
}

/**
 * Register the launch workspace before the first browser baseline.
 * @param {import('@deepseek-ai/cordis').Context} ctx - Web profile context.
 */
export async function apply(ctx) {
  const api = await connect(ctx)
  await ctx.workspaceRegistry.create(api.cwd)
  ctx.llm.registerAdapter([provider], new JavaAdapter(ctx, api))
}
