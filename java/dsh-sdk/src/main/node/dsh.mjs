#!/usr/bin/env node
// Upstream TypeScript invokes dshBin via Node. Python executes dsh_bin directly.
import { spawn } from 'node:child_process'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const jar = process.env.DSH_JAVA_JAR ||
  fileURLToPath(new URL('../../../../dsh-cli/target/dsh-java.jar', import.meta.url))
const args = process.argv.slice(2)
if (args.length !== 2 || args[0] !== '--profile' || !['sdk', 'sdk-minimal'].includes(args[1])) {
  throw new Error('Expected --profile sdk or --profile sdk-minimal without patches')
}
if (process.env.DSH_JAVA_DEMO === '1') args.push('--demo')
if (process.env.DSH_JAVA_PERMISSION_MODE) {
  if (!['read-only', 'workspace-write'].includes(process.env.DSH_JAVA_PERMISSION_MODE)) {
    throw new Error('Expected read-only or workspace-write for DSH_JAVA_PERMISSION_MODE')
  }
  args.push('--permission-mode', process.env.DSH_JAVA_PERMISSION_MODE)
}
if (!process.env.DSH_JAVA_HOME && process.env.DSH_HOME) {
  args.push('--home', join(process.env.DSH_HOME, 'java'))
}
const child = spawn('java', ['-jar', jar, ...args], { stdio: 'inherit' })
for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => child.kill(signal))
}
child.on('error', error => {
  console.error('Cannot launch Java SDK runtime:', error.message)
  process.exitCode = 1
})
child.on('exit', code => { process.exitCode = code ?? 1 })
