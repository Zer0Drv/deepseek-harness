import { app, BrowserWindow, dialog, Menu, session } from 'electron';
import { startHost } from './host.mjs';

let host;
let window;
let closing = false;

function finish(message) {
  if (closing) return;
  closing = true;
  if (message) dialog.showErrorBox('DSH Java', message);
  Promise.resolve(host?.stop()).finally(() => app.exit(message ? 1 : 0));
}

app.on('before-quit', event => {
  event.preventDefault();
  finish();
});
app.on('window-all-closed', () => finish());
process.on('SIGINT', () => finish());
process.on('SIGTERM', () => finish());

async function openWindow({ origin, cookie }) {
  const partition = session.fromPartition('dsh-java', { cache: false });
  await partition.setProxy({ mode: 'direct' });
  if (closing) return;
  partition.setPermissionRequestHandler((_contents, _permission, callback) => callback(false));
  partition.setPermissionCheckHandler(() => false);
  partition.on('will-download', event => event.preventDefault());

  // Use a private in-memory session and never install the credential in Chromium's cookie jar.
  partition.webRequest.onBeforeSendHeaders((details, respond) => {
    if (new URL(details.url).origin !== origin) {
      respond({ cancel: true });
      return;
    }
    details.requestHeaders.Cookie = cookie;
    respond({ requestHeaders: details.requestHeaders });
  });

  window = new BrowserWindow({
    title: 'DSH Java',
    width: 1200,
    height: 810,
    minWidth: 420,
    minHeight: 480,
    show: false,
    backgroundColor: '#ffffff',
    webPreferences: {
      session: partition,
      sandbox: true,
      contextIsolation: true,
      nodeIntegration: false,
      devTools: false
    }
  });
  window.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
  window.webContents.on('will-navigate', event => event.preventDefault());
  window.webContents.on('will-redirect', event => event.preventDefault());
  window.webContents.on('render-process-gone', () => finish('界面进程已停止，请重新启动应用。'));
  window.once('ready-to-show', () => {
    if (!closing) window.show();
  });
  await window.loadURL(origin + '/');
}

async function main() {
  await app.whenReady();
  if (closing) return;
  Menu.setApplicationMenu(Menu.buildFromTemplate([
    ...(process.platform === 'darwin' ? [{ role: 'appMenu' }] : []),
    { label: '文件', submenu: [{ role: 'quit', label: '退出 DSH Java' }] },
    { label: '编辑', submenu: [
      { role: 'undo', label: '撤销' }, { role: 'redo', label: '重做' },
      { type: 'separator' },
      { role: 'cut', label: '剪切' }, { role: 'copy', label: '复制' },
      { role: 'paste', label: '粘贴' }, { role: 'selectAll', label: '全选' }
    ] },
    { label: '视图', submenu: [
      { role: 'resetZoom', label: '实际大小' }, { role: 'zoomIn', label: '放大' },
      { role: 'zoomOut', label: '缩小' }, { role: 'togglefullscreen', label: '切换全屏' }
    ] }
  ]));
  try {
    host = startHost(process.argv.slice(2));
  } catch {
    finish('请先构建 Java JAR 并检查启动参数，详见 docs/desktop.md。');
    return;
  }
  delete process.env.DEEPSEEK_API_KEY;
  delete process.env.OPENAI_API_KEY;
  const connection = await host.ready;
  if (closing) return;
  host.closed.then(() => finish('本地 Java 服务已退出，请重新启动应用。'));
  await openWindow(connection);
}

main().catch(() => finish('启动失败。请检查 Java 21、工作区和模型配置。离线模式请使用 --demo。'));
