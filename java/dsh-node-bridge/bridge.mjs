#!/usr/bin/env node
// Load only explicitly trusted, already-built Cordis modules. No package installation.
import { Console } from 'node:console'
import { glob, readFile } from 'node:fs/promises'
import { dirname, isAbsolute, join } from 'node:path'
import { createInterface } from 'node:readline'
import { pathToFileURL } from 'node:url'

const version = '2025-11-25'
const send = frame => process.stdout.write(JSON.stringify({ jsonrpc: '2.0', ...frame }) + '\n')
// Keep ordinary plugin logging separate from the JSON-RPC transport.
globalThis.console = new Console(process.stderr)

// Resolve named rows from the selected checkout only, never from the caller's working directory.
async function workspaceModules(upstream, names) {
  const paths = new Map()
  if (!names.size) return paths
  for await (const file of glob('packages/*/*/package.json', { cwd: upstream })) {
    const manifest = JSON.parse(await readFile(join(upstream, file), 'utf8'))
    if (!names.has(manifest.name)) continue
    if (paths.has(manifest.name)) throw new Error('Duplicate workspace package: ' + manifest.name)
    paths.set(manifest.name, join(upstream, dirname(file), 'lib', 'index.js'))
  }
  return paths
}

async function load(source) {
  const { upstream, plugins } = JSON.parse(source)
  if (!isAbsolute(upstream) || !Array.isArray(plugins) || !plugins.length) {
    throw new Error('Specify an absolute upstream checkout and a non-empty plugins array')
  }
  const rows = plugins.filter(row => {
    if (Object.hasOwn(row, 'disabled') && typeof row.disabled !== 'boolean') {
      throw new Error('Expected a boolean disabled flag')
    }
    return !row.disabled
  })
  const paths = await workspaceModules(upstream, new Set(rows.map(row => row.name).filter(Boolean)))
  const host = component => import(pathToFileURL(join(upstream, component, 'lib', 'index.js')).href)
  const { Context } = await host('vendor/cordis')
  const ctx = new Context()
  try {
    const loaded = []
    for (const component of ['system-prompt', 'tools', 'tool-executor-native']) {
      const mod = await host('packages/core/' + component)
      loaded.push(ctx.plugin(mod.default ?? mod))
    }
    for (const { name, module, config } of rows) {
      if (Boolean(module) === Boolean(name)) throw new Error('Specify exactly one module path or package name')
      const path = module ?? paths.get(name)
      if (!path || !isAbsolute(path)) throw new Error('Missing upstream package or absolute plugin path')
      const mod = await import(pathToFileURL(path).href)
      loaded.push(ctx.plugin(mod.default ?? mod, config))
    }
    // A missing injection can leave a plugin pending without throwing.
    for (const fiber of loaded) await fiber.await()
    if (loaded.some(fiber => fiber.state !== ctx.fiber.state)) {
      throw new Error('A Cordis plugin has unresolved service dependencies')
    }
    const { validateJsonSchemaValue } = await host('packages/core/tools')
    return { ctx, validateJsonSchemaValue, source }
  } catch (error) {
    await ctx.fiber.dispose()
    throw error
  }
}

async function invoke({ ctx, validateJsonSchemaValue }, id, params, signal) {
  const tool = typeof params?.name === 'string' && ctx.tools.executable(params.name)
  if (!tool) throw new Error('Unknown or unavailable Cordis tool')
  const violations = validateJsonSchemaValue(tool.parameters, params.arguments ?? {}, 'arguments')
  if (violations.length) return { isError: true, content: [{ type: 'text', text: violations.join(', ') }] }
  const batch = await ctx.tools.execute({
    calls: [{
      type: 'tool-call', id: 'mcp-' + id, name: params.name,
      arguments: JSON.stringify(params.arguments ?? {}),
    }],
    signal,
  })
  const result = batch.results[0].result
  const content = result.content.map(block => block.type === 'text'
    ? { type: 'text', text: block.text }
    : { type: 'text', text: '[Unsupported Cordis block: ' + block.type + ']' })
  return { isError: result.isError, content }
}

async function serve(runtime, configPath, watchConfig) {
  let state = 'new'
  const pending = new Map()
  const lines = createInterface({ input: process.stdin, crlfDelay: Infinity })
  const stop = () => lines.close()
  process.once('SIGTERM', stop)
  process.once('SIGINT', stop)
  try {
    for await (const line of lines) {
      let request
      try {
        request = JSON.parse(line)
      } catch {
        send({ id: null, error: { code: -32700, message: 'Parse error' } })
        continue
      }
      if (!request || request.jsonrpc !== '2.0' || typeof request.method !== 'string') {
        send({ id: null, error: { code: -32600, message: 'Invalid request' } })
        continue
      }
      const { id, method, params } = request
      const reject = (code, message) => send({ id, error: { code, message } })
      // Keep a generation alive for a whole batch. Re-read at idle dispatch boundaries.
      if (watchConfig && state === 'ready' && id !== undefined && pending.size === 0
          && (method === 'tools/list' || method === 'tools/call')) {
        try {
          const source = await readFile(configPath, 'utf8')
          if (source !== runtime.source) {
            const previous = runtime
            runtime = await load(source)
            await previous.ctx.fiber.dispose()
          }
        } catch {
          reject(-32603, 'Check trusted Cordis configuration before retrying')
          continue
        }
      }
      if (id === undefined) {
        if (method === 'notifications/initialized' && state === 'negotiated') state = 'ready'
        if (method === 'notifications/cancelled') pending.get(params?.requestId)?.controller.abort()
      } else if (pending.has(id)) {
        reject(-32600, 'Duplicate request ID')
      } else if (method === 'initialize' && state === 'new') {
        state = 'negotiated'
        send({ id, result: {
          protocolVersion: version, capabilities: { tools: {} },
          serverInfo: { name: 'dsh-cordis-bridge', version: '0.2.0-SNAPSHOT' },
        } })
      } else if (method === 'ping') {
        send({ id, result: {} })
      } else if (state !== 'ready') {
        reject(-32600, 'Complete initialization first')
      } else if (method === 'tools/list') {
        const { ctx } = runtime
        const tools = ctx.tools.schemas().filter(({ name }) => ctx.tools.executable(name))
          .map(({ name, description, parameters }) => ({ name, description, inputSchema: parameters }))
        send({ id, result: { tools } })
      } else if (method === 'tools/call') {
        const controller = new AbortController()
        const done = invoke(runtime, id, params, controller.signal)
          .then(result => send({ id, result }), error => reject(-32603, error.message))
          .finally(() => pending.delete(id))
        pending.set(id, { controller, done })
      } else {
        reject(-32601, 'Method not found')
      }
    }
  } finally {
    const calls = [...pending.values()]
    for (const call of calls) call.controller.abort()
    await Promise.allSettled(calls.map(call => call.done))
    await runtime.ctx.fiber.dispose()
  }
}

const [flag, configPath, option, ...extra] = process.argv.slice(2)
if (flag !== '--trust' || !configPath || !isAbsolute(configPath)
    || (option !== undefined && option !== '--watch-config') || extra.length) {
  console.error('Usage: node bridge.mjs --trust /absolute/path/to/bridge-config.json [--watch-config]')
  process.exitCode = 2
} else {
  try {
    await serve(await load(await readFile(configPath, 'utf8')), configPath, option === '--watch-config')
  } catch (error) {
    console.error('Cordis bridge failed:', error.message)
    process.exitCode = 1
  }
}
