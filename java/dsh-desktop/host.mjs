import { spawn } from 'node:child_process';
import { existsSync } from 'node:fs';
import { get } from 'node:http';
import { join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const project = fileURLToPath(new URL('../', import.meta.url));
const jar = join(project, 'dsh-cli', 'target', 'dsh-java.jar');

export function javaArgs(args, cwd = process.env.INIT_CWD || process.cwd()) {
  const { values } = parseArgs({
    args,
    options: {
      demo: { type: 'boolean' },
      cwd: { type: 'string' },
      home: { type: 'string' },
      provider: { type: 'string' },
      model: { type: 'string' },
      effort: { type: 'string' },
      'max-steps': { type: 'string' }
    }
  });
  const result = ['-jar', jar, 'web', '--port', '0', '--no-open', '--shutdown-on-stdin-close',
    '--cwd', resolve(cwd, values.cwd || '.')];
  if (values.demo) result.push('--demo');
  if (values.home) result.push('--home', resolve(cwd, values.home));
  for (const key of ['provider', 'model', 'effort', 'max-steps']) {
    if (values[key] !== undefined) result.push('--' + key + '=' + values[key]);
  }
  return result;
}

// The only acceptable URL is exactly the one produced by WebServer.launchUrl().
export function parseLaunch(line) {
  const parts = /^http:\/\/127\.0\.0\.1:([1-9]\d{0,4})\/\?token=([0-9a-f]{64})$/.exec(line);
  if (!parts || Number(parts[1]) > 65535) throw new Error('Java 服务启动地址无效。');
  return { port: Number(parts[1]), path: '/?token=' + parts[2] };
}

// Use the main process for the token exchange. Neither the URL nor the cookie goes to page code.
function authenticate({ port, path }) {
  return new Promise((resolve, reject) => {
    const fail = () => reject(new Error('无法验证本地 Java 服务。'));
    const request = get({ hostname: '127.0.0.1', port, path, agent: false }, response => {
      response.resume();
      const cookie = response.headers['set-cookie']?.[0]?.split(';')[0];
      if (response.statusCode !== 303 || response.headers.location !== '/' ||
          !new RegExp('^dsh_java_' + port + '=[0-9a-f]{64}$').test(cookie)) {
        fail();
        return;
      }
      resolve({ origin: 'http://127.0.0.1:' + port, cookie });
    });
    request.setTimeout(5000, () => request.destroy(new Error('Timeout')));
    request.on('error', fail);
  });
}

export function startHost(args) {
  if (!existsSync(jar)) throw new Error('请先在项目根目录运行 ./mvnw package。');
  const java = process.env.JAVA_HOME
    ? join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
    : 'java';
  const child = spawn(java, javaArgs(args), { windowsHide: true, stdio: ['pipe', 'pipe', 'ignore'] });
  const closed = new Promise(resolve => child.once('close', (code, signal) => resolve({ code, signal })));
  let stopping;
  function stop() {
    if (!stopping) {
      // EOF lets the Java profile close gracefully on Windows as well as Unix.
      child.stdin.end();
      const terminate = setTimeout(() => child.kill('SIGTERM'), 3000);
      const kill = setTimeout(() => child.kill('SIGKILL'), 6000);
      stopping = closed.finally(() => {
        clearTimeout(terminate);
        clearTimeout(kill);
      });
    }
    return stopping;
  }

  const lines = createInterface({ input: child.stdout, crlfDelay: Infinity });
  const ready = new Promise((resolve, reject) => {
    child.on('error', () => reject(new Error('无法运行 Java，请检查 JDK 21 和 JAVA_HOME。')));
    child.stdin.on('error', () => reject(new Error('Java 进程已关闭输入流。')));
    closed.then(() => reject(new Error('Java 服务未能启动，请检查模型配置、工作区和启动参数。')));
    lines.on('line', line => {
      if (!line.startsWith('http:')) return;
      lines.close();
      try {
        resolve(authenticate(parseLaunch(line)));
      } catch (error) {
        reject(error);
      }
    });
  });
  const deadline = setTimeout(stop, 30_000);
  return {
    ready: ready.finally(() => clearTimeout(deadline)).catch(async error => {
      await stop();
      throw error;
    }),
    stop, closed
  };
}
