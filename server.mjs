import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname);
const PORT = Number(process.env.DEFAULT_APP_PORT || 3000);
const HOST = '0.0.0.0';

const ALLOWED_ROOTS = ['android', 'ios', 'rust', 'docs'];
const ALLOWED_TOP_FILES = new Set(['README.md', 'README.zh-CN.md']);

const ALIGNMENT_BATCHES = [
  {
    id: 'batch-1',
    title: '第 1 批：聊天富媒体、语音、表情、卡片与翻译',
    summary: '图片/原图/视频/原视频/文件上传（含 FD 流式大文件）、16kHz 语音录制、表情库、富卡片、群 @ 提醒、合并转发逐条阅读、翻译与 OCR。',
    files: [
      'android/app/src/main/cpp/upload_push_bridge.c',
      'android/app/src/main/java/dev/agentwechat/litetalk/native/UploadPushNative.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/chat/MediaUploadController.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatComposerTray.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/chat/RichMessagePanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt',
    ],
  },
  {
    id: 'batch-2',
    title: '第 2 批：好友、通讯录写、群管理与朋友圈互动',
    summary: '搜人加好友、新的朋友处理、备注/标签/权限/拉黑/删除、建群与群管理、朋友圈发布/点赞/评论/互动通知收件箱。',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactsWritePanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/contacts/GroupManagementPanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactsScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsWritePanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsModel.kt',
    ],
  },
  {
    id: 'batch-3',
    title: '第 3 批：云笔记、通知保活、账号安全与防窥',
    summary: '云笔记结构化编辑、收藏链接与标签批量管理、Android O+ 通知渠道、dataSync 前台保活、直连路由探测、防窥（FLAG_SECURE）与语言偏好。',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudNoteEditorScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoritesScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/notifications/NotificationCenter.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/notifications/LiteTalkSyncService.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountConnectionPanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/settings/AppPreferences.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/settings/SettingsScreen.kt',
    ],
  },
  {
    id: 'batch-4',
    title: '第 4 批：鉴权网页、支付、私密聊天与聊天迁移',
    summary: 'A8Key 站内浏览器与公众号中心、红包/转账/群 AA 与 Keystore 签名密钥、P-256 HPKE 端到端私密聊天、局域网聊天记录导入。',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/webview/WeChatWebViewer.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/webview/OfficialAccountsScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/payment/PaymentStore.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/payment/PaymentPanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/privatechat/PrivateMessageCodec.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/privatechat/PrivateMessageVault.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/privatechat/PrivateChatScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/migration/ChatMigrationScreen.kt',
    ],
  },
  {
    id: 'batch-5',
    title: '第 5 批：1:1 音视频通话、发现/我生态、小程序与 PiliPlus',
    summary: '全双工通话引擎与画中画、发现/我生态中心、小程序 WebView 运行时与 JSAPI 桥、PiliPlus B 站客户端及五栏导航壳。',
    files: [
      'android/app/src/main/cpp/call_bridge.c',
      'android/app/src/main/java/dev/agentwechat/litetalk/native/CallNative.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/call/CallAudioEngine.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/call/CallVideoEngine.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/call/CallController.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/call/CallScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/discover/DiscoverEcosystemScreens.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/miniprogram/MiniProgramRuntime.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/miniprogram/MiniProgramScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/piliplus/PiliPlusApi.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/piliplus/PiliPlusTabScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt',
    ],
  },
];

function countFiles(dir, ext) {
  let total = 0;
  if (!fs.existsSync(dir)) return 0;
  const stack = [dir];
  while (stack.length > 0) {
    const current = stack.pop();
    for (const entry of fs.readdirSync(current, { withFileTypes: true })) {
      const full = path.join(current, entry.name);
      if (entry.isDirectory()) {
        if (entry.name !== 'build' && entry.name !== 'target' && entry.name !== '.git') {
          stack.push(full);
        }
      } else if (!ext || entry.name.endsWith(ext)) {
        total += 1;
      }
    }
  }
  return total;
}

function resolveSafePath(relPath) {
  if (typeof relPath !== 'string' || !relPath || relPath.includes('\0')) return null;
  const normalized = path.posix.normalize(relPath.replace(/\\/g, '/')).replace(/^\/+/, '');
  if (normalized.startsWith('..') || path.isAbsolute(normalized)) return null;
  const top = normalized.split('/')[0];
  if (!ALLOWED_ROOTS.includes(top) && !ALLOWED_TOP_FILES.has(normalized)) return null;
  const abs = path.resolve(ROOT, normalized);
  if (!abs.startsWith(ROOT + path.sep)) return null;
  return { abs, normalized };
}

function getOverview() {
  return {
    stats: {
      androidKotlinMain: countFiles(path.join(ROOT, 'android/app/src/main/java'), '.kt'),
      androidKotlinTest: countFiles(path.join(ROOT, 'android/app/src/androidTest'), '.kt'),
      androidNativeC: countFiles(path.join(ROOT, 'android/app/src/main/cpp'), '.c'),
      iosSwift: countFiles(path.join(ROOT, 'ios'), '.swift'),
      rustSources: countFiles(path.join(ROOT, 'rust'), '.rs'),
    },
    batches: ALIGNMENT_BATCHES.map((b) => ({
      ...b,
      files: b.files.map((f) => {
        const resolved = resolveSafePath(f);
        let lines = 0;
        let exists = false;
        if (resolved && fs.existsSync(resolved.abs)) {
          exists = true;
          lines = fs.readFileSync(resolved.abs, 'utf8').split('\n').length;
        }
        return { path: f, exists, lines };
      }),
    })),
  };
}

const HTML_PAGE = `<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>LiteTalk · Android / iOS / Rust 工作区预览</title>
  <style>
    :root {
      --bg: #f5f6f8;
      --card: #ffffff;
      --text: #111827;
      --muted: #6b7280;
      --border: #e5e7eb;
      --accent: #07c160;
      --accent-soft: rgba(7, 193, 96, 0.12);
      --code-bg: #0f172a;
      --code-text: #e2e8f0;
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Hiragino Sans GB", sans-serif;
      background: var(--bg);
      color: var(--text);
      line-height: 1.5;
    }
    header {
      background: var(--card);
      border-bottom: 1px solid var(--border);
      padding: 20px 24px;
      position: sticky;
      top: 0;
      z-index: 10;
    }
    .header-inner {
      max-width: 1200px;
      margin: 0 auto;
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
    }
    h1 { margin: 0; font-size: 20px; font-weight: 700; }
    .sub { margin: 4px 0 0; font-size: 13px; color: var(--muted); }
    .badge {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 5px 10px;
      border-radius: 999px;
      background: var(--accent-soft);
      color: #057a3d;
      font-size: 12px;
      font-weight: 600;
    }
    main {
      max-width: 1200px;
      margin: 20px auto 40px;
      padding: 0 24px;
      display: grid;
      grid-template-columns: 1fr;
      gap: 20px;
    }
    .notice {
      background: #fffbeb;
      border: 1px solid #fde68a;
      color: #92400e;
      border-radius: 12px;
      padding: 14px 16px;
      font-size: 13px;
    }
    .stats {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
      gap: 12px;
    }
    .stat-card {
      background: var(--card);
      border: 1px solid var(--border);
      border-radius: 12px;
      padding: 14px 16px;
    }
    .stat-value { font-size: 24px; font-weight: 700; }
    .stat-label { font-size: 12px; color: var(--muted); margin-top: 2px; }
    .workspace {
      display: grid;
      grid-template-columns: minmax(320px, 430px) 1fr;
      gap: 16px;
      align-items: start;
    }
    @media (max-width: 900px) {
      .workspace { grid-template-columns: 1fr; }
    }
    .card {
      background: var(--card);
      border: 1px solid var(--border);
      border-radius: 14px;
      overflow: hidden;
    }
    .batch {
      padding: 14px 16px;
      border-bottom: 1px solid var(--border);
    }
    .batch:last-child { border-bottom: none; }
    .batch-title { font-size: 14px; font-weight: 600; margin: 0 0 4px; }
    .batch-summary { font-size: 12px; color: var(--muted); margin: 0 0 10px; }
    .file-list { display: flex; flex-direction: column; gap: 4px; }
    .file-btn {
      width: 100%;
      text-align: left;
      background: transparent;
      border: 1px solid transparent;
      border-radius: 8px;
      padding: 6px 8px;
      font-size: 12px;
      cursor: pointer;
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 8px;
      color: var(--text);
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    }
    .file-btn:hover { background: #f3f4f6; }
    .file-btn.active {
      background: var(--accent-soft);
      border-color: rgba(7, 193, 96, 0.35);
      color: #065f30;
      font-weight: 600;
    }
    .file-lines { color: var(--muted); font-size: 11px; flex-shrink: 0; }
    .viewer-head {
      padding: 12px 16px;
      border-bottom: 1px solid var(--border);
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
    }
    .viewer-path {
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
      font-size: 12px;
      font-weight: 600;
      word-break: break-all;
    }
    .viewer-actions { display: flex; gap: 8px; }
    .btn {
      border: 1px solid var(--border);
      background: var(--card);
      color: var(--text);
      padding: 5px 10px;
      border-radius: 8px;
      font-size: 12px;
      cursor: pointer;
    }
    .btn:hover { background: #f3f4f6; }
    pre {
      margin: 0;
      padding: 16px;
      background: var(--code-bg);
      color: var(--code-text);
      font-size: 12px;
      line-height: 1.55;
      overflow: auto;
      max-height: 70vh;
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
      white-space: pre;
    }
    .cmds {
      background: var(--card);
      border: 1px solid var(--border);
      border-radius: 12px;
      padding: 14px 16px;
      font-size: 13px;
    }
    .cmds code {
      background: #f3f4f6;
      padding: 2px 6px;
      border-radius: 6px;
      font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
      font-size: 12px;
    }
  </style>
</head>
<body>
  <header>
    <div class="header-inner">
      <div>
        <h1>LiteTalk · 小而美（Android / iOS / Rust）</h1>
        <p class="sub">原生移动端仓库工作区预览 · Android 第 1–5 批对齐源码浏览器</p>
      </div>
      <span class="badge">Preview Server Running · :3000</span>
    </div>
  </header>
  <main>
    <div class="notice">
      <strong>环境说明：</strong>本仓库是原生 <strong>Android (Kotlin/Compose + C11 JNI)</strong>、<strong>iOS (SwiftUI)</strong> 与 <strong>Rust (protocol-bridge)</strong> 工程，不包含前端 Web 应用。此预览服务用于让 AI Studio 预览面板正常启动，并提供仓库统计、对齐文档与源码查阅；Android APK 与 Rust 静态库请在安装 JDK / Android SDK / NDK / Cargo 的本机环境编译。
    </div>
    <section class="stats" id="stats"></section>
    <section class="cmds">
      <strong>本地编译与验收命令：</strong>
      <code>cd android &amp;&amp; ./gradlew assembleDebug</code> ·
      <code>cd android &amp;&amp; ./gradlew assembleDebugAndroidTest</code> ·
      <code>cargo test --workspace</code>
    </section>
    <section class="workspace">
      <div class="card" id="batches"></div>
      <div class="card">
        <div class="viewer-head">
          <span class="viewer-path" id="viewerPath">docs/android/PARITY.md</span>
          <div class="viewer-actions">
            <button class="btn" id="btnParity">查看 PARITY.md</button>
            <button class="btn" id="btnReadme">查看 README.md</button>
          </div>
        </div>
        <pre id="viewerCode">正在加载文件…</pre>
      </div>
    </section>
  </main>
  <script>
    const statsEl = document.getElementById('stats');
    const batchesEl = document.getElementById('batches');
    const viewerPathEl = document.getElementById('viewerPath');
    const viewerCodeEl = document.getElementById('viewerCode');
    let activeBtn = null;

    async function loadFile(filePath, btn) {
      if (activeBtn) activeBtn.classList.remove('active');
      if (btn) { btn.classList.add('active'); activeBtn = btn; }
      viewerPathEl.textContent = filePath;
      viewerCodeEl.textContent = '正在加载 ' + filePath + '…';
      try {
        const res = await fetch('/api/file?path=' + encodeURIComponent(filePath));
        if (!res.ok) throw new Error('HTTP ' + res.status);
        const text = await res.text();
        viewerCodeEl.textContent = text;
      } catch (err) {
        viewerCodeEl.textContent = '读取失败：' + err.message;
      }
    }

    document.getElementById('btnParity').addEventListener('click', () => loadFile('docs/android/PARITY.md'));
    document.getElementById('btnReadme').addEventListener('click', () => loadFile('README.md'));

    async function init() {
      const res = await fetch('/api/overview');
      const data = await res.json();
      const cards = [
        [data.stats.androidKotlinMain, 'Android Kotlin 主源码'],
        [data.stats.androidNativeC, 'Android C11 JNI 桥接'],
        [data.stats.androidKotlinTest, 'Android 仪器测试'],
        [data.stats.iosSwift, 'iOS Swift 源码'],
        [data.stats.rustSources, 'Rust 协议桥源码'],
      ];
      statsEl.innerHTML = '';
      for (const [val, label] of cards) {
        const div = document.createElement('div');
        div.className = 'stat-card';
        const v = document.createElement('div');
        v.className = 'stat-value';
        v.textContent = String(val);
        const l = document.createElement('div');
        l.className = 'stat-label';
        l.textContent = label;
        div.append(v, l);
        statsEl.append(div);
      }

      batchesEl.innerHTML = '';
      for (const batch of data.batches) {
        const sec = document.createElement('div');
        sec.className = 'batch';
        const h = document.createElement('h2');
        h.className = 'batch-title';
        h.textContent = batch.title;
        const p = document.createElement('p');
        p.className = 'batch-summary';
        p.textContent = batch.summary;
        const list = document.createElement('div');
        list.className = 'file-list';
        for (const f of batch.files) {
          const btn = document.createElement('button');
          btn.className = 'file-btn';
          const nameSpan = document.createElement('span');
          nameSpan.textContent = f.path.split('/').slice(-2).join('/');
          nameSpan.title = f.path;
          const lineSpan = document.createElement('span');
          lineSpan.className = 'file-lines';
          lineSpan.textContent = f.exists ? f.lines + ' 行' : '缺失';
          btn.append(nameSpan, lineSpan);
          btn.addEventListener('click', () => loadFile(f.path, btn));
          list.append(btn);
        }
        sec.append(h, p, list);
        batchesEl.append(sec);
      }

      loadFile('docs/android/PARITY.md');
    }

    init().catch((err) => {
      viewerCodeEl.textContent = '初始化失败：' + err.message;
    });
  </script>
</body>
</html>`;

const server = http.createServer((req, res) => {
  const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);

  if (url.pathname === '/api/health') {
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify({ ok: true }));
    return;
  }

  if (url.pathname === '/api/overview') {
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify(getOverview()));
    return;
  }

  if (url.pathname === '/api/file') {
    const requested = url.searchParams.get('path') || '';
    const resolved = resolveSafePath(requested);
    if (!resolved || !fs.existsSync(resolved.abs) || !fs.statSync(resolved.abs).isFile()) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('File not found');
      return;
    }
    const content = fs.readFileSync(resolved.abs, 'utf8');
    res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end(content);
    return;
  }

  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
  res.end(HTML_PAGE);
});

server.listen(PORT, HOST, () => {
  console.log(`LiteTalk workspace preview server listening on http://${HOST}:${PORT}`);
});
