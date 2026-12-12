// Evaluated as a module from the upstream checkout by Parity.java.
import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import { isDeepStrictEqual } from 'node:util'
import { zstdDecompressSync } from 'node:zlib'
import { scanLog } from './packages/session/session-persistence-jsonl/src/format.ts'

const dir = process.argv[2]
const files = readdirSync(dir).filter(name => name.endsWith('.jsonl.zstd')).sort()
if (files.length !== 161) throw Error('Expected all 161 main V4 transcripts')

// Match the upstream Messages adapter fallback for rejected calls whose raw JSON isn't an object.
function input(raw) {
  try {
    const data = JSON.parse(raw)
    if (data && typeof data === 'object' && !Array.isArray(data)) return data
  } catch { /* Invalid arguments are still present in tool failure recordings. */ }
  return {}
}

function block(b) {
  switch (b.type) {
    case 'text':
    case 'reasoning':
      return { type: b.type, text: b.text }
    case 'image': {
      const id = b.attachment?.attachmentId
      const suffix = /^sha256:[a-fA-F0-9]{64}$/.test(id) ? ' ' + id : ''
      return { type: 'text', text: '[Image unavailable' + suffix + ']' }
    }
    case 'tool-call':
      return { type: b.type, name: b.name, id: b.id, input: input(b.arguments) }
    default:
      throw Error('Unexpected transcript block ' + b.type)
  }
}

// Compare the conversation in order. Times, stream segmentation and generated message IDs differ.
function project(rows) {
  const result = []
  for (const { type, data } of rows) {
    if (type === 'user/message' && data.source.kind === 'user') {
      result.push({ type, content: data.content.map(block) })
    } else if (type === 'assistant/message') {
      result.push({ type, content: data.message.content.map(block) })
    } else if (type === 'tool/result') {
      const { toolCallId, content, isError } = data.message
      result.push({ type, toolCallId, isError: isError ?? false, content: content.map(block) })
    }
  }
  return result
}

// Call starts can interleave with results. Check their own order and arguments independently.
function calls(rows) {
  return rows.filter(row => row.type === 'tool/call').map(({ data }) =>
    ({ callId: data.callId, name: data.name, input: input(data.arguments) }))
}

const counts = { 'user/message': 0, 'assistant/message': 0, 'tool/call': 0, 'tool/result': 0 }
for (const file of files) {
  const scenario = file.slice(0, -'.jsonl.zstd'.length)
  const source = join('snapshots/session', scenario, 'session.v4.jsonl')
  const lines = readFileSync(source, 'utf8').trim().split('\n').map(line => JSON.parse(line))
  if (lines[0].version !== 4) throw Error(scenario + ' is not V4')
  const raw = zstdDecompressSync(readFileSync(join(dir, file)))
  const { committedBytes, events } = scanLog(raw)
  if (committedBytes !== raw.length || events.length + 1 !== raw.toString().trim().split('\n').length) {
    throw Error(scenario + ' has a partial export')
  }
  const expectedCalls = calls(lines)
  if (!isDeepStrictEqual(expectedCalls, calls(events))) throw Error(scenario + ' changed tool calls')
  counts['tool/call'] += expectedCalls.length
  const expected = project(lines)
  const actual = project(events)
  if (actual.length !== expected.length) throw Error(scenario + ' changed message count')
  expected.forEach((message, i) => {
    if (!isDeepStrictEqual(message, actual[i])) throw Error(scenario + ' changed message ' + i)
    counts[message.type]++
  })
}
const baseline = { 'user/message': 159, 'assistant/message': 483, 'tool/call': 325, 'tool/result': 325 }
if (!isDeepStrictEqual(counts, baseline)) throw Error('The upstream corpus changed. Check the pinned revision.')
console.log('Verified %d V4 exports with upstream scanLog', files.length, counts)
