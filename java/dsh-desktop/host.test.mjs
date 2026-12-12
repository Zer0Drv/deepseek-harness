import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import test from 'node:test';
import { javaArgs, parseLaunch, startHost } from './host.mjs';

test('only the exact loopback launch format is accepted', () => {
  const token = 'a'.repeat(64);
  const valid = 'http://127.0.0.1:3456/?token=' + token;
  assert.deepEqual(parseLaunch(valid), { port: 3456, path: '/?token=' + token });
  for (const line of [
    valid.replace('127.0.0.1', 'localhost'),
    valid.replace('127.0.0.1', 'remote.example'),
    valid.replace('3456', '0'),
    valid.replace('3456', '65536'),
    valid.replace('http:', 'https:'),
    valid.slice(0, -1), valid + '&redirect=/other'
  ]) assert.throws(() => parseLaunch(line), /启动地址无效/);
});

test('the desktop wrapper owns the server port and lifecycle', () => {
  const args = javaArgs(['--demo', '--cwd', 'my project', '--max-steps', '8'], '/base');
  assert.deepEqual(args.slice(2), ['web', '--port', '0', '--no-open', '--shutdown-on-stdin-close',
    '--cwd', resolve('/base', 'my project'), '--demo', '--max-steps=8']);
  assert.deepEqual(javaArgs(['--provider', 'openai', '--model', 'local-test']).slice(-2),
    ['--provider=openai', '--model=local-test']);
  assert.throws(() => javaArgs(['--port', '8080']));
  assert.throws(() => javaArgs(['--permission-mode', 'workspace-write']));
});

test('real JAR serves the desktop UI, resumes a demo turn and exits on stdin EOF', { timeout: 40_000 }, async t => {
  const home = await mkdtemp(join(tmpdir(), 'dsh desktop '));
  const host = startHost(['--home', home, '--demo', '--cwd', home]);
  t.after(async () => {
    await host.stop();
    await rm(home, { recursive: true, force: true });
  });
  const { origin, cookie } = await host.ready;
  assert.match(origin, /^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/);
  assert.equal((await fetch(origin)).status, 401);
  const headers = { Cookie: cookie, 'Content-Type': 'application/json' };
  const index = await fetch(origin, { headers });
  assert.equal(index.status, 200);
  assert.match(await index.text(), /\/chat\.js/);
  async function post(route, body) {
    const result = await fetch(origin + '/api/' + route, { method: 'POST', headers, body: JSON.stringify(body) });
    assert.ok(result.ok);
    return result;
  }
  const { id } = await (await post('create', {})).json();
  const body = await (await post('prompt', { id, prompt: '测试' })).text();
  const done = body.trim().split('\n').filter(Boolean).map(JSON.parse).at(-1);
  assert.equal(done.type, 'done');
  assert.equal(done.text, '[Demo] 测试');
  const history = await (await post('history', { id })).json();
  assert.equal(history.at(-1).content[0].text, done.text);
  assert.deepEqual(await host.stop(), { code: 0, signal: null });
  assert.equal((await host.closed).code, 0);
});
