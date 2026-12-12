'use strict';

const $ = selector => document.querySelector(selector);
const feed = $('#conversation');
const scrollbox = $('#scroll');
const promptBox = $('#prompt');
const query = $('#query');
const stopButton = $('#cancel');
let current = null;
let sessions = [];
let archived = [];
let showArchived = false;
let selectedModel;
let opened = false;
let busy = false;
let connected = false;

function el(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function notice(message = '') {
  $('#notice').textContent = message;
  $('#notice').hidden = !message;
}

async function request(route, data) {
  const response = await fetch('/api/' + route, data === undefined ? {} : {
    method: 'POST', body: JSON.stringify(data), headers: { 'Content-Type': 'application/json' }
  });
  if (!response.ok) {
    const body = await response.json();
    throw new Error(body.error || '请求失败，请重试。');
  }
  return response;
}

function setBusy(value) {
  busy = value;
  $('#new').disabled = value;
  $('#archive').disabled = value;
  $('#archived').disabled = value;
  $('#model').disabled = value;
  $('#sessions').inert = value;
  $('#send').hidden = !stopButton.hidden;
  $('#send').disabled = value || !connected || !promptBox.value.trim();
}

function renderSessions() {
  $('#archive').hidden = !current;
  $('#list-title').textContent = showArchived ? '已归档' : '最近对话';
  $('#archived').textContent = showArchived ? '最近对话' : '已归档';
  $('#archived').setAttribute('aria-pressed', String(showArchived));
  $('#sessions').replaceChildren();
  const filter = query.value.trim().toLowerCase();
  for (const session of showArchived ? archived : sessions) {
    const title = session.title === session.id ? '新对话' : session.title;
    if (!title.toLowerCase().includes(filter)) continue;
    const date = new Date(session.updatedAt);
    const stamp = date.toDateString() === new Date().toDateString()
      ? date.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
      : (date.getMonth() + 1) + '/' + date.getDate();
    const link = el('button');
    link.title = title;
    link.setAttribute('aria-current', String(session.id === current));
    link.append(el('span', title), showArchived ? el('small', '恢复', 'restore') : el('small', stamp));
    link.onclick = () => showArchived ? changeArchive(session.id, false) : openSession(session.id, title);
    $('#sessions').append(link);
  }
  if (!$('#sessions').childElementCount) {
    const empty = showArchived ? '没有已归档的对话。' : '发送消息后，对话将显示在这里。';
    $('#sessions').append(el('p', filter ? '没有匹配的对话' : empty));
  }
}

async function changeArchive(id, archive) {
  if (busy) return;
  setBusy(true);
  notice();
  try {
    await request(archive ? 'archive' : 'restore', { id });
    if (archive && current === id) {
      current = null;
      sessionStorage.removeItem('session');
      $('#title').textContent = '新对话';
      $('#welcome').hidden = false;
      feed.replaceChildren();
    }
    showArchived = false;
    query.value = '';
    await refresh();
  } catch (error) {
    notice(error.message);
  } finally {
    setBusy(false);
  }
}

async function refresh() {
  try {
    const data = await (await request('sessions')).json();
    sessions = data.sessions;
    archived = await (await request('archived')).json();
    $('#directory').title = data.cwd;
    $('#directory').textContent = data.cwd.split(/[/\\]/).filter(Boolean).pop() || data.cwd;
    $('#status').textContent = '本地已连接';
    $('#status').className = 'ready';
    $('#mode').textContent = data.demo ? '离线演示' : data.model;
    $('#mode').hidden = !data.demo && data.models.length > 1;
    $('#model').hidden = !$('#mode').hidden;
    if (!$('#model').hidden) {
      $('#model').replaceChildren(...data.models.map(model => new Option(model, model)));
      if (!data.models.includes(selectedModel)) selectedModel = data.model;
      $('#model').value = selectedModel;
    }
    if (data.demo) {
      $('#intro').textContent = '当前为离线演示。发送 /list 可查看工作区，其余消息将原样返回。';
      const demo = [
        ['列出文件', '读取工作区根目录', '/list'],
        ['预览代码', '试试代码块效果', 'Java 示例\n```java\nSystem.out.println("你好，DSH");\n```'],
        ['测试对话', '保存并继续聊天', '你好，DSH！这是一条离线演示消息。']
      ];
      document.querySelectorAll('[data-prompt]').forEach((starter, index) => {
        const [name, description, prompt] = demo[index];
        starter.querySelector('b').textContent = name;
        starter.querySelector('small').textContent = description;
        starter.dataset.prompt = prompt;
      });
    }
    connected = true;
    renderSessions();
    if (!opened) {
      opened = true;
      const previous = sessions.find(item => item.id === sessionStorage.getItem('session'));
      if (previous) await openSession(previous.id, previous.title);
    }
  } catch (error) {
    connected = false;
    $('#status').className = '';
    $('#status').textContent = '连接中断';
    notice(error.message + ' 请刷新页面或重新打开启动地址。');
  } finally {
    setBusy(busy);
  }
}

// No HTML from a model, file or session is inserted into the document.
function formatText(node, text) {
  const lines = text.split('\n');
  let pre;
  for (const line of lines) {
    if (line.startsWith('~~~') || line.startsWith('```')) {
      if (pre) pre = null;
      else {
        pre = el('pre');
        node.append(pre);
      }
    } else if (pre) {
      pre.append(line + '\n');
    } else {
      const heading = line.match(/^(#{1,3}) (.+)$/);
      if (heading) {
        node.append(el('h' + (heading[1].length + 1), heading[2]));
        continue;
      }
      for (const part of line.split(/(`[^`]+`|\*\*[^*]+\*\*)/g)) {
        if (part.startsWith('`') && part.endsWith('`') && part.length > 2) {
          node.append(el('code', part.slice(1, -1)));
        } else if (part.startsWith('**') && part.endsWith('**') && part.length > 4) {
          node.append(el('strong', part.slice(2, -2)));
        } else if (part) node.append(part);
      }
      node.append('\n');
    }
  }
}

function assistant() {
  const article = el('article', undefined, 'assistant');
  const body = el('div', undefined, 'message');
  article.append(body);
  feed.append(article);
  const buffer = document.createTextNode('');
  body.append(buffer);
  return {
    write: delta => buffer.appendData(delta),
    finish() {
      const text = buffer.data;
      body.replaceChildren();
      formatText(body, text);
      const copy = el('button', '复制回复', 'quiet');
      copy.onclick = async () => {
        try {
          await navigator.clipboard.writeText(text);
          copy.textContent = '已复制';
        } catch {
          copy.textContent = '请手动复制';
        }
        setTimeout(() => { copy.textContent = '复制回复'; }, 1500);
      };
      article.append(copy);
    }
  };
}

function tool(name, value, result) {
  const details = el('details');
  details.append(el('summary', (result ? '工具结果' : '调用工具') + ' · ' + name),
    el('pre', typeof value === 'string' ? value : JSON.stringify(value, null, 2)));
  feed.append(details);
}

function renderHistory(messages) {
  const names = new Map();
  for (const { role, content } of messages) {
    const blocks = typeof content === 'string' ? [{ type: 'text', text: content }] : content;
    for (const block of blocks) {
      if (block.type === 'text' && role === 'user') feed.append(el('article', block.text, 'user'));
      if (block.type === 'text' && role === 'assistant') {
        const reply = assistant();
        reply.write(block.text);
        reply.finish();
      }
      if (block.type === 'tool_use') {
        names.set(block.id, block.name);
        tool(block.name, block.input, false);
      }
      if (block.type === 'tool_result') {
        tool(names.get(block.tool_use_id) || block.tool_use_id, block.content, true);
      }
    }
  }
}

async function openSession(id = null, title = '新对话') {
  if (busy) return;
  setBusy(true);
  notice();
  collapseMobile();
  try {
    const history = id ? await (await request('history', { id })).json() : [];
    current = id;
    if (id) sessionStorage.setItem('session', id);
    else sessionStorage.removeItem('session');
    showArchived = false;
    $('#title').textContent = title;
    $('#welcome').hidden = history.length > 0;
    feed.replaceChildren();
    renderHistory(history);
    renderSessions();
    scrollbox.scrollTop = scrollbox.scrollHeight;
    promptBox.value = '';
    promptBox.focus();
    resize();
  } catch (error) {
    notice(error.message);
  } finally {
    setBusy(false);
  }
}

async function* events(response) {
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  let pending = '';
  try {
    while (true) {
      const chunk = await reader.read();
      if (chunk.done) break;
      const lines = (pending + chunk.value).split('\n');
      pending = lines.pop();
      for (const line of lines) if (line.trim()) yield JSON.parse(line);
    }
    if (pending.trim()) yield JSON.parse(pending);
  } finally {
    await reader.cancel();
  }
}

async function generate(id, prompt) {
  const progress = el('p', '正在思考…', 'progress');
  progress.setAttribute('role', 'status');
  feed.append(progress);
  scrollbox.scrollTop = scrollbox.scrollHeight;
  let reply;
  let complete = false;
  try {
    const response = await request('prompt', { id, prompt, model: selectedModel });
    stopButton.hidden = false;
    stopButton.disabled = false;
    setBusy(true);
    for await (const event of events(response)) {
      const follow = scrollbox.scrollHeight - scrollbox.scrollTop - scrollbox.clientHeight < 100;
      if (event.type === 'status' && event.phase === 'step_start') {
        progress.textContent = '正在思考…';
        feed.append(progress);
      } else if (event.type === 'text' || event.type === 'tool_call') progress.remove();
      if (event.type === 'text') {
        reply ??= assistant();
        reply.write(event.text);
      } else if (event.type === 'tool_call' || event.type === 'tool_result') {
        reply?.finish();
        reply = null;
        tool(event.name, event.input ?? event.output, event.type === 'tool_result');
        progress.textContent = event.type === 'tool_call' ? '正在执行工具…' : '正在处理结果…';
        feed.append(progress);
      } else if (event.type === 'done') {
        if (!reply && event.text) {
          reply = assistant();
          reply.write(event.text);
        }
        complete = true;
      } else if (event.type === 'cancelled') {
        notice('生成已停止。当前未完成的回复不会写入历史。');
        complete = true;
      } else if (event.type === 'error') {
        throw new Error(event.message || '生成失败，请重试。');
      }
      if (follow) scrollbox.scrollTop = scrollbox.scrollHeight;
    }
    if (!complete) throw new Error('连接中断，请重新打开会话查看已保存的消息。');
  } finally {
    progress.remove();
    reply?.finish();
    stopButton.hidden = true;
  }
}

$('#composer').onsubmit = async event => {
  event.preventDefault();
  const prompt = promptBox.value.trim();
  if (!connected || busy || !prompt) return;
  setBusy(true);
  notice();
  try {
    if (!current) current = (await (await request('create', {})).json()).id;
    showArchived = false;
    sessionStorage.setItem('session', current);
    if (!feed.childElementCount) $('#title').textContent = prompt.slice(0, 64);
    $('#welcome').hidden = true;
    feed.append(el('article', prompt, 'user'));
    promptBox.value = '';
    resize();
    await generate(current, prompt);
  } catch (error) {
    notice(error.message);
    if (!promptBox.value) promptBox.value = prompt;
    resize();
  } finally {
    await refresh();
    setBusy(false);
  }
};

stopButton.onclick = async () => {
  if (stopButton.disabled) return;
  stopButton.disabled = true;
  try {
    await request('cancel', { id: current });
  } catch (error) {
    notice(error.message);
    stopButton.disabled = false;
  }
};

function resize() {
  promptBox.rows = 1;
  const lineHeight = parseFloat(getComputedStyle(promptBox).lineHeight);
  promptBox.rows = Math.min(10, Math.round(promptBox.scrollHeight / lineHeight));
  setBusy(busy);
}

function expand() {
  document.body.classList.remove('collapsed');
  if (matchMedia('(max-width: 820px)').matches) document.body.classList.add('drawer');
}
function collapseMobile() {
  document.body.classList.remove('drawer');
}
$('#collapse').onclick = () => {
  if (!matchMedia('(max-width: 820px)').matches) document.body.classList.add('collapsed');
  collapseMobile();
};
$('.shade').onclick = collapseMobile;
$('#expand').onclick = expand;
$('#new').onclick = () => openSession();
$('#archive').onclick = () => changeArchive(current, true);
$('#archived').onclick = () => {
  showArchived = !showArchived;
  query.value = '';
  renderSessions();
};
$('#model').onchange = event => { selectedModel = event.target.value; };
query.oninput = renderSessions;
promptBox.oninput = resize;
promptBox.onkeydown = event => {
  if (event.key === 'Enter' && !event.isComposing && !event.shiftKey) {
    event.preventDefault();
    $('#composer').requestSubmit();
  }
};
for (const starter of document.querySelectorAll('[data-prompt]')) {
  starter.onclick = () => {
    promptBox.value = starter.dataset.prompt;
    resize();
    promptBox.focus();
  };
}
document.onkeydown = event => {
  if (event.key === 'Escape') {
    if (document.body.classList.contains('drawer')) collapseMobile();
    else if (!stopButton.hidden) stopButton.click();
  }
  if (event.ctrlKey || event.metaKey) {
    if (event.key.toLowerCase() === 'k') {
      event.preventDefault();
      expand();
      query.focus();
    } else if (event.shiftKey && event.key.toLowerCase() === 'o') {
      event.preventDefault();
      openSession();
    }
  }
};
if (!navigator.platform.includes('Mac')) {
  for (const key of document.querySelectorAll('kbd')) key.textContent = key.textContent.replace('⌘', 'Ctrl');
}
refresh();
