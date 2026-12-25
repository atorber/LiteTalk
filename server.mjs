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

const ASSET_MAP = {
  '/assets/ic_launcher.png': 'android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png',
  '/assets/ic_launcher_round.png': 'android/app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png',
  '/assets/ios_icon.png': 'ios/App/Assets.xcassets/AppIcon.appiconset/AppIcon.png',
};

const SCREEN_SOURCES = {
  launcher: {
    title: '桌面启动图标与清单配置',
    subtitle: 'Android 8+ 自适应矢量图标、Android 13+ 单色主题图标与全套 mipmap 像素图标',
    files: [
      'android/app/src/main/AndroidManifest.xml',
      'android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml',
      'android/app/src/main/res/drawable/ic_launcher_background.xml',
      'android/app/src/main/res/drawable/ic_launcher_foreground.xml',
      'android/app/src/main/res/drawable/ic_launcher_monochrome.xml',
    ],
  },
  messages: {
    title: '消息会话列表',
    subtitle: '置顶排序、分类筛选、未读数、群 @ 提醒、草稿同步与本地消息通知',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/notifications/NotificationCenter.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/notifications/LiteTalkSyncService.kt',
    ],
  },
  chat: {
    title: '聊天对话与富媒体输入',
    subtitle: 'Markdown/LaTeX 渲染、引用回复、图片/原图/视频/文件/16kHz 语音发送、表情库与翻译',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/chat/MessageContent.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/chat/RichMessagePanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatComposerTray.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/chat/MediaUploadController.kt',
    ],
  },
  call: {
    title: '1:1 语音与视频通话',
    subtitle: '全双工原生音频/视频端口、扬声器/静音/镜头切换与 Android 画中画（PiP）',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/call/CallScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/call/CallController.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/call/CallAudioEngine.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/call/CallVideoEngine.kt',
      'android/app/src/main/cpp/call_bridge.c',
    ],
  },
  contacts: {
    title: '通讯录、好友与群管理',
    subtitle: '搜人加好友、新的朋友验证、备注标签权限、拉黑删除、建群与群公告管理',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactsScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactsWritePanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/contacts/GroupManagementPanels.kt',
    ],
  },
  discover: {
    title: '发现、朋友圈与小程序',
    subtitle: '朋友圈发布/点赞/评论/互动通知、小程序 WebView 运行时与 A8Key 站内浏览器',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/discover/DiscoverEcosystemScreens.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsWritePanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/miniprogram/MiniProgramScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/webview/WeChatWebViewer.kt',
    ],
  },
  piliplus: {
    title: 'PiliPlus 轻娱乐',
    subtitle: '内置推荐视频流、动态、搜索与一键分享至 LiteTalk 会话',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/piliplus/PiliPlusTabScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/piliplus/PiliPlusApi.kt',
    ],
  },
  favorites: {
    title: '云收藏与结构化云笔记',
    subtitle: '多类型筛选、链接收藏、云笔记块级编辑与批量标签写入',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoritesScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudNoteEditorScreen.kt',
    ],
  },
  me: {
    title: '我、支付服务与安全设置',
    subtitle: 'Keystore AES-GCM 密钥保险库、支付红包转账、端到端私密聊天与外观字号设置',
    files: [
      'android/app/src/main/java/dev/agentwechat/litetalk/settings/SettingsScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountConnectionPanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/payment/PaymentPanels.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/privatechat/PrivateChatScreen.kt',
      'android/app/src/main/java/dev/agentwechat/litetalk/security/AndroidKeystoreVault.kt',
    ],
  },
};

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

function getAndroidOverview() {
  const screens = {};
  for (const [key, spec] of Object.entries(SCREEN_SOURCES)) {
    screens[key] = {
      ...spec,
      files: spec.files.map((f) => {
        const resolved = resolveSafePath(f);
        let exists = false;
        let lines = 0;
        if (resolved && fs.existsSync(resolved.abs)) {
          exists = true;
          lines = fs.readFileSync(resolved.abs, 'utf8').split('\n').length;
        }
        return { path: f, exists, lines };
      }),
    };
  }
  return {
    stats: {
      kotlinMain: countFiles(path.join(ROOT, 'android/app/src/main/java'), '.kt'),
      nativeC: countFiles(path.join(ROOT, 'android/app/src/main/cpp'), '.c'),
      xmlRes: countFiles(path.join(ROOT, 'android/app/src/main/res'), '.xml'),
      mipmapPng: countFiles(path.join(ROOT, 'android/app/src/main/res'), '.png'),
      tests: countFiles(path.join(ROOT, 'android/app/src/androidTest'), '.kt'),
    },
    screens,
  };
}

const HTML_PAGE = `<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>LiteTalk Android · 交互式客户端预览</title>
  <link rel="icon" type="image/png" href="/assets/ic_launcher_round.png" />
  <link rel="preconnect" href="https://fonts.googleapis.com" />
  <link rel="preconnect" href="https://fonts.gstatic.com" crossorigin />
  <link href="https://fonts.googleapis.com/css2?family=JetBrains+Mono:wght@400;500&family=Noto+Sans+SC:wght@400;500;600;700&family=Plus+Jakarta+Sans:wght@500;600;700&display=swap" rel="stylesheet" />
  <style>
    :root {
      --page-bg: #f4f6f5;
      --surface: #ffffff;
      --surface-subtle: #eef2f0;
      --ink: #111917;
      --ink-secondary: #52615c;
      --ink-muted: #768580;
      --hairline: rgba(17, 25, 23, 0.09);
      --brand: #17745f;
      --brand-hover: #125d4c;
      --brand-ink: #ffffff;
      --code-bg: #101715;
      --code-ink: #dce8e4;

      /* Android PyTheme Light tokens (PyTheme.kt) */
      --py-accent: #17745f;
      --py-on-accent: #ffffff;
      --py-canvas: #f5f8f7;
      --py-grouped: #f2f4f3;
      --py-card: #ffffff;
      --py-incoming: #ffffff;
      --py-outgoing: #d9efe7;
      --py-on-incoming: #111816;
      --py-on-outgoing: #0c261f;
      --py-text: #111816;
      --py-text2: #62706b;
      --py-text3: #8c9a95;
      --py-sep: rgba(17, 24, 22, 0.08);
      --py-unread: #d93829;
      --py-nav-bg: rgba(255, 255, 255, 0.94);
    }

    html.dark {
      --page-bg: #0c1110;
      --surface: #141c1a;
      --surface-subtle: #1b2623;
      --ink: #edf4f1;
      --ink-secondary: #9fb2ac;
      --ink-muted: #758a84;
      --hairline: rgba(237, 244, 241, 0.1);
      --brand: #79cfb6;
      --brand-hover: #8edbc4;
      --brand-ink: #0a1f19;
      --code-bg: #0a0f0e;
      --code-ink: #d5e6e0;

      /* Android PyTheme Dark tokens (PyTheme.kt) */
      --py-accent: #79cfb6;
      --py-on-accent: #0b1a16;
      --py-canvas: #101816;
      --py-grouped: #0b100e;
      --py-card: #18211f;
      --py-incoming: #26332f;
      --py-outgoing: #173f33;
      --py-on-incoming: #f0f6f4;
      --py-on-outgoing: #eaf8f3;
      --py-text: #f0f6f4;
      --py-text2: #98a9a3;
      --py-text3: #6c7d77;
      --py-sep: rgba(240, 246, 244, 0.1);
      --py-unread: #ef5347;
      --py-nav-bg: rgba(20, 28, 26, 0.94);
    }

    * { box-sizing: border-box; }
    body {
      margin: 0;
      min-height: 100vh;
      background: var(--page-bg);
      color: var(--ink);
      font-family: "Plus Jakarta Sans", "Noto Sans SC", -apple-system, BlinkMacSystemFont, sans-serif;
      -webkit-font-smoothing: antialiased;
      line-height: 1.5;
    }

    /* 3-zone Top Bar Contract */
    .topbar {
      position: sticky;
      top: 0;
      z-index: 30;
      background: var(--surface);
      border-bottom: 1px solid var(--hairline);
    }
    .topbar-inner {
      max-width: 1380px;
      margin: 0 auto;
      padding: 0 24px;
      height: 60px;
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 32px;
    }
    .brand {
      font-size: 17px;
      font-weight: 700;
      letter-spacing: -0.02em;
      color: var(--ink);
      text-decoration: none;
      white-space: nowrap;
      flex-shrink: 0;
    }
    .topnav {
      display: flex;
      align-items: center;
      gap: 24px;
    }
    .topnav button {
      background: none;
      border: none;
      padding: 6px 0;
      font: inherit;
      font-size: 14px;
      font-weight: 500;
      color: var(--ink-secondary);
      cursor: pointer;
      white-space: nowrap;
      flex-shrink: 0;
      border-bottom: 2px solid transparent;
      transition: color 150ms ease, border-color 150ms ease;
    }
    .topnav button:hover,
    .topnav button.active {
      color: var(--ink);
      border-bottom-color: var(--brand);
    }
    .primary-cta {
      border: none;
      background: var(--brand);
      color: var(--brand-ink);
      font: inherit;
      font-size: 13px;
      font-weight: 600;
      padding: 8px 16px;
      border-radius: 10px;
      cursor: pointer;
      white-space: nowrap;
      flex-shrink: 0;
      transition: background 150ms ease, transform 120ms ease;
    }
    .primary-cta:hover { background: var(--brand-hover); }
    .primary-cta:active { transform: scale(0.98); }

    /* Main Desktop Studio Layout */
    .studio {
      max-width: 1380px;
      margin: 0 auto;
      padding: 24px;
      display: grid;
      grid-template-columns: 416px minmax(0, 1fr);
      gap: 28px;
      align-items: start;
    }
    @media (max-width: 1024px) {
      .studio {
        grid-template-columns: 1fr;
        justify-items: center;
        padding: 16px;
      }
      .topnav { display: none; }
    }

    /* Android Device Stage */
    .device-column {
      width: 100%;
      max-width: 416px;
      position: sticky;
      top: 84px;
    }
    @media (max-width: 1024px) {
      .device-column { position: static; }
    }

    .android-frame {
      background: #141918;
      border-radius: 44px;
      padding: 12px;
      box-shadow: 0 24px 60px rgba(8, 22, 18, 0.22), 0 2px 10px rgba(0, 0, 0, 0.14);
      border: 1px solid rgba(255, 255, 255, 0.12);
    }
    .android-screen {
      position: relative;
      height: 776px;
      max-height: calc(100vh - 130px);
      min-height: 620px;
      border-radius: 34px;
      overflow: hidden;
      background: var(--py-grouped);
      color: var(--py-text);
      display: flex;
      flex-direction: column;
      font-size: var(--app-font-size, 14px);
    }

    /* Android Status Bar */
    .status-bar {
      height: 34px;
      padding: 0 22px;
      display: flex;
      align-items: center;
      justify-content: space-between;
      font-size: 12px;
      font-weight: 600;
      font-variant-numeric: tabular-nums;
      background: transparent;
      flex-shrink: 0;
      position: relative;
      z-index: 6;
    }
    .status-bar.on-wallpaper { color: #f5fbf8; }
    .camera-punch {
      width: 12px;
      height: 12px;
      border-radius: 50%;
      background: #090c0b;
      position: absolute;
      left: 50%;
      top: 11px;
      transform: translateX(-50%);
    }
    .status-icons {
      display: flex;
      align-items: center;
      gap: 6px;
    }

    /* Android Viewport Body */
    .phone-body {
      flex: 1;
      min-height: 0;
      display: flex;
      flex-direction: column;
      position: relative;
      overflow: hidden;
    }

    /* Android Home Screen (Launcher Icon Showcase) */
    .launcher-wallpaper {
      flex: 1;
      background: radial-gradient(circle at 24% 18%, #1f5c4d 0%, #0d2b26 48%, #071314 100%);
      color: #f3faf7;
      padding: 28px 24px 20px;
      display: flex;
      flex-direction: column;
      justify-content: space-between;
    }
    .launcher-clock {
      padding-top: 18px;
    }
    .launcher-time {
      font-size: 54px;
      font-weight: 600;
      letter-spacing: -0.04em;
      line-height: 1;
      font-variant-numeric: tabular-nums;
    }
    .launcher-date {
      margin-top: 8px;
      font-size: 14px;
      color: rgba(243, 250, 247, 0.78);
    }
    .launcher-grid {
      display: grid;
      grid-template-columns: repeat(4, 1fr);
      gap: 18px 12px;
      margin-top: auto;
      padding-bottom: 18px;
    }
    .app-shortcut {
      background: none;
      border: none;
      color: #f3faf7;
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 7px;
      cursor: pointer;
      padding: 4px;
      border-radius: 14px;
      transition: transform 140ms ease, background 140ms ease;
    }
    .app-shortcut:hover { background: rgba(255, 255, 255, 0.08); }
    .app-shortcut:active { transform: scale(0.94); }
    .app-shortcut img {
      width: 58px;
      height: 58px;
      display: block;
      filter: drop-shadow(0 6px 14px rgba(0, 0, 0, 0.35));
    }
    .app-shortcut .tile-placeholder {
      width: 58px;
      height: 58px;
      border-radius: 16px;
      display: flex;
      align-items: center;
      justify-content: center;
      font-size: 20px;
      font-weight: 600;
      background: rgba(255, 255, 255, 0.13);
      color: rgba(243, 250, 247, 0.9);
    }
    .app-shortcut span {
      font-size: 11px;
      font-weight: 500;
      white-space: nowrap;
      text-shadow: 0 1px 3px rgba(0, 0, 0, 0.45);
    }
    .launcher-hint {
      text-align: center;
      font-size: 12px;
      color: rgba(243, 250, 247, 0.72);
      padding: 8px 12px;
      background: rgba(0, 0, 0, 0.22);
      border-radius: 12px;
    }

    /* App Header inside Android Screen */
    .app-header {
      padding: 10px 16px 8px;
      background: var(--py-grouped);
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      flex-shrink: 0;
    }
    .app-header.inline {
      background: var(--py-card);
      border-bottom: 1px solid var(--py-sep);
      padding: 8px 12px;
      height: 50px;
    }
    .large-title {
      margin: 0;
      font-size: 26px;
      font-weight: 700;
      letter-spacing: -0.02em;
      color: var(--py-text);
    }
    .inline-title {
      font-size: 16px;
      font-weight: 600;
      color: var(--py-text);
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }
    .icon-btn {
      width: 36px;
      height: 36px;
      border: none;
      border-radius: 10px;
      background: transparent;
      color: var(--py-accent);
      display: inline-flex;
      align-items: center;
      justify-content: center;
      cursor: pointer;
      flex-shrink: 0;
      transition: background 140ms ease;
    }
    .icon-btn:hover { background: var(--py-sep); }

    /* Scrollable App Content */
    .app-scroll {
      flex: 1;
      overflow-y: auto;
      padding: 0 14px 16px;
      scrollbar-width: thin;
    }
    .app-scroll.chat-canvas {
      background: var(--py-canvas);
      padding: 12px 12px 14px;
    }

    /* Search & Filter Controls */
    .search-box {
      width: 100%;
      border: none;
      outline: none;
      background: var(--py-card);
      color: var(--py-text);
      border-radius: 12px;
      padding: 9px 12px;
      font: inherit;
      font-size: 13px;
      margin-bottom: 10px;
      border: 1px solid var(--py-sep);
    }
    .seg-bar {
      display: flex;
      gap: 6px;
      margin-bottom: 12px;
      overflow-x: auto;
      padding-bottom: 2px;
    }
    .seg-btn {
      border: 1px solid var(--py-sep);
      background: var(--py-card);
      color: var(--py-text2);
      border-radius: 9px;
      padding: 6px 11px;
      font: inherit;
      font-size: 12px;
      font-weight: 500;
      cursor: pointer;
      white-space: nowrap;
      flex-shrink: 0;
      transition: background 140ms ease, color 140ms ease, border-color 140ms ease;
    }
    .seg-btn.active {
      background: var(--py-accent);
      color: var(--py-on-accent);
      border-color: var(--py-accent);
    }

    /* Grouped Card (PyGroupedCard) */
    .py-card {
      background: var(--py-card);
      border-radius: 15px;
      overflow: hidden;
      border: 1px solid var(--py-sep);
      margin-bottom: 12px;
    }
    .py-row {
      width: 100%;
      border: none;
      background: transparent;
      color: inherit;
      font: inherit;
      text-align: left;
      padding: 11px 14px;
      display: flex;
      align-items: center;
      gap: 12px;
      cursor: pointer;
      transition: background 120ms ease;
      border-bottom: 1px solid var(--py-sep);
    }
    .py-row:last-child { border-bottom: none; }
    .py-row:hover { background: var(--py-sep); }
    .py-row.selected { background: rgba(23, 116, 95, 0.12); }

    .avatar {
      width: 44px;
      height: 44px;
      border-radius: 13px;
      flex-shrink: 0;
      display: flex;
      align-items: center;
      justify-content: center;
      font-weight: 700;
      font-size: 15px;
      color: #ffffff;
      position: relative;
    }
    .unread-count {
      position: absolute;
      top: -5px;
      right: -5px;
      min-width: 18px;
      height: 18px;
      padding: 0 5px;
      border-radius: 999px;
      background: var(--py-unread);
      color: #ffffff;
      font-size: 10px;
      font-weight: 700;
      display: flex;
      align-items: center;
      justify-content: center;
      font-variant-numeric: tabular-nums;
    }
    .row-main {
      flex: 1;
      min-width: 0;
    }
    .row-top {
      display: flex;
      align-items: baseline;
      justify-content: space-between;
      gap: 8px;
    }
    .row-title {
      font-size: 15px;
      font-weight: 600;
      color: var(--py-text);
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }
    .row-time {
      font-size: 11px;
      color: var(--py-text3);
      flex-shrink: 0;
      font-variant-numeric: tabular-nums;
    }
    .row-sub {
      margin-top: 2px;
      font-size: 13px;
      color: var(--py-text2);
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }
    .mention-text { color: var(--py-unread); font-weight: 600; margin-right: 4px; }

    /* Chat Bubbles */
    .chat-day {
      text-align: center;
      font-size: 11px;
      color: var(--py-text3);
      margin: 6px 0 12px;
    }
    .msg-row {
      display: flex;
      flex-direction: column;
      margin-bottom: 10px;
      align-items: flex-start;
    }
    .msg-row.out { align-items: flex-end; }
    .bubble {
      max-width: 84%;
      padding: 9px 13px;
      border-radius: 17px;
      background: var(--py-incoming);
      color: var(--py-on-incoming);
      border: 1px solid var(--py-sep);
      font-size: 14px;
      line-height: 1.48;
      word-break: break-word;
    }
    .msg-row.out .bubble {
      background: var(--py-outgoing);
      color: var(--py-on-outgoing);
      border-top-right-radius: 5px;
    }
    .msg-row.in .bubble {
      border-top-left-radius: 5px;
    }
    .bubble code {
      font-family: "JetBrains Mono", monospace;
      font-size: 12px;
      background: rgba(17, 25, 23, 0.08);
      padding: 1px 5px;
      border-radius: 4px;
    }
    .bubble .latex {
      font-family: Georgia, serif;
      font-style: italic;
      color: var(--py-accent);
      font-weight: 600;
    }
    .quote-strip {
      font-size: 12px;
      color: var(--py-text2);
      background: var(--py-sep);
      padding: 5px 8px;
      border-radius: 7px;
      margin-bottom: 6px;
    }
    .voice-bar {
      display: flex;
      align-items: center;
      gap: 8px;
      min-width: 118px;
      font-weight: 600;
      font-variant-numeric: tabular-nums;
    }
    .msg-meta {
      font-size: 10px;
      color: var(--py-text3);
      margin-top: 3px;
      padding: 0 4px;
      font-variant-numeric: tabular-nums;
    }

    /* Chat Composer */
    .composer-wrap {
      background: var(--py-card);
      border-top: 1px solid var(--py-sep);
      padding: 8px 10px;
      flex-shrink: 0;
    }
    .composer-row {
      display: flex;
      align-items: center;
      gap: 6px;
    }
    .composer-input {
      flex: 1;
      border: 1px solid var(--py-sep);
      background: var(--py-grouped);
      color: var(--py-text);
      border-radius: 18px;
      padding: 8px 12px;
      font: inherit;
      font-size: 13px;
      outline: none;
    }
    .send-btn {
      border: none;
      background: var(--py-accent);
      color: var(--py-on-accent);
      border-radius: 16px;
      padding: 8px 13px;
      font: inherit;
      font-size: 12px;
      font-weight: 600;
      cursor: pointer;
      white-space: nowrap;
    }
    .tray-grid {
      margin-top: 10px;
      padding-top: 10px;
      border-top: 1px solid var(--py-sep);
      display: grid;
      grid-template-columns: repeat(4, 1fr);
      gap: 8px;
    }
    .tray-item {
      border: 1px solid var(--py-sep);
      background: var(--py-grouped);
      color: var(--py-text);
      border-radius: 12px;
      padding: 10px 4px;
      font: inherit;
      font-size: 11px;
      font-weight: 500;
      cursor: pointer;
      text-align: center;
    }
    .tray-item:hover { border-color: var(--py-accent); color: var(--py-accent); }

    /* Call Overlay */
    .call-overlay {
      position: absolute;
      inset: 0;
      z-index: 20;
      background: linear-gradient(160deg, #0d2c25 0%, #081816 60%, #050d0c 100%);
      color: #f3faf7;
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: space-between;
      padding: 58px 24px 36px;
    }
    .call-controls {
      display: grid;
      grid-template-columns: repeat(3, 1fr);
      gap: 16px;
      width: 100%;
      max-width: 280px;
    }
    .call-btn {
      border: none;
      border-radius: 18px;
      padding: 14px 8px;
      background: rgba(255, 255, 255, 0.14);
      color: #ffffff;
      font: inherit;
      font-size: 12px;
      font-weight: 500;
      cursor: pointer;
    }
    .call-btn.active { background: #79cfb6; color: #091d17; }
    .call-btn.hangup { background: #dc2626; color: #ffffff; grid-column: span 3; padding: 13px; font-weight: 600; }

    /* Bottom NavigationBar (5 tabs matching WorkspaceShell.kt) */
    .bottom-nav {
      height: 60px;
      background: var(--py-nav-bg);
      border-top: 1px solid var(--py-sep);
      display: grid;
      grid-template-columns: repeat(5, 1fr);
      flex-shrink: 0;
    }
    .nav-tab {
      border: none;
      background: transparent;
      color: var(--py-text2);
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      gap: 3px;
      font: inherit;
      font-size: 10px;
      font-weight: 500;
      cursor: pointer;
      position: relative;
      padding: 4px 2px;
    }
    .nav-tab.active {
      color: var(--py-accent);
      font-weight: 700;
    }
    .gesture-bar {
      height: 16px;
      background: var(--py-nav-bg);
      display: flex;
      align-items: center;
      justify-content: center;
      flex-shrink: 0;
    }
    .gesture-bar.dark-bg { background: #071314; }
    .gesture-pill {
      width: 112px;
      height: 4px;
      border-radius: 999px;
      background: var(--py-text3);
      opacity: 0.45;
    }

    /* Right Companion Panel */
    .companion {
      display: flex;
      flex-direction: column;
      gap: 20px;
      min-width: 0;
    }
    .panel {
      background: var(--surface);
      border: 1px solid var(--hairline);
      border-radius: 16px;
      padding: 20px 22px;
    }
    .panel-head {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 16px;
      flex-wrap: wrap;
      margin-bottom: 14px;
    }
    .panel-title {
      margin: 0;
      font-size: 20px;
      font-weight: 700;
      letter-spacing: -0.02em;
      text-wrap: balance;
    }
    .panel-sub {
      margin: 4px 0 0;
      font-size: 13px;
      color: var(--ink-secondary);
    }
    .meta-line {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
      font-size: 13px;
      color: var(--ink-secondary);
      font-variant-numeric: tabular-nums;
      margin-top: 12px;
      padding-top: 12px;
      border-top: 1px solid var(--hairline);
    }
    .meta-sep { color: var(--ink-muted); }

    .screen-switcher {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
    }
    .jump-btn {
      border: 1px solid var(--hairline);
      background: var(--surface-subtle);
      color: var(--ink-secondary);
      border-radius: 10px;
      padding: 7px 13px;
      font: inherit;
      font-size: 13px;
      font-weight: 500;
      cursor: pointer;
      white-space: nowrap;
      transition: background 140ms ease, color 140ms ease, border-color 140ms ease;
    }
    .jump-btn:hover { color: var(--ink); border-color: var(--brand); }
    .jump-btn.active {
      background: var(--brand);
      color: var(--brand-ink);
      border-color: var(--brand);
    }

    /* Icon Showcase Strip */
    .icon-showcase {
      display: grid;
      grid-template-columns: repeat(3, minmax(0, 1fr));
      gap: 14px;
    }
    @media (max-width: 640px) {
      .icon-showcase { grid-template-columns: 1fr; }
    }
    .icon-card {
      background: var(--surface-subtle);
      border-radius: 14px;
      padding: 16px;
      display: flex;
      align-items: center;
      gap: 14px;
    }
    .icon-card img {
      width: 56px;
      height: 56px;
      flex-shrink: 0;
    }
    .icon-card-title { font-size: 14px; font-weight: 600; }
    .icon-card-sub { font-size: 12px; color: var(--ink-secondary); margin-top: 2px; }

    /* Source File Tabs + Code Viewer */
    .file-tabs {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
      margin-bottom: 12px;
    }
    .file-tab {
      border: 1px solid var(--hairline);
      background: var(--surface-subtle);
      color: var(--ink-secondary);
      border-radius: 8px;
      padding: 6px 10px;
      font-family: "JetBrains Mono", monospace;
      font-size: 12px;
      cursor: pointer;
      white-space: nowrap;
    }
    .file-tab.active {
      background: var(--brand);
      color: var(--brand-ink);
      border-color: var(--brand);
    }
    .code-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      margin-bottom: 8px;
      font-family: "JetBrains Mono", monospace;
      font-size: 12px;
      color: var(--ink-secondary);
    }
    pre.code-view {
      margin: 0;
      padding: 16px;
      border-radius: 12px;
      background: var(--code-bg);
      color: var(--code-ink);
      font-family: "JetBrains Mono", monospace;
      font-size: 12px;
      line-height: 1.55;
      overflow: auto;
      max-height: 440px;
      white-space: pre;
    }

    /* Moments & PiliPlus cards inside Android */
    .moment-card {
      background: var(--py-card);
      border: 1px solid var(--py-sep);
      border-radius: 15px;
      padding: 13px 14px;
      margin-bottom: 10px;
    }
    .moment-actions {
      display: flex;
      gap: 16px;
      margin-top: 10px;
      padding-top: 8px;
      border-top: 1px solid var(--py-sep);
    }
    .text-action {
      border: none;
      background: none;
      color: var(--py-accent);
      font: inherit;
      font-size: 12px;
      font-weight: 600;
      cursor: pointer;
      padding: 2px 0;
    }
    .video-thumb {
      height: 108px;
      border-radius: 11px;
      background: linear-gradient(135deg, #164f41, #0c2220);
      color: #f3faf7;
      padding: 12px;
      display: flex;
      flex-direction: column;
      justify-content: space-between;
      margin-bottom: 8px;
    }
    .toast-bar {
      position: absolute;
      left: 16px;
      right: 16px;
      bottom: 86px;
      z-index: 25;
      background: rgba(15, 25, 22, 0.92);
      color: #f2faf7;
      padding: 10px 14px;
      border-radius: 12px;
      font-size: 12px;
      text-align: center;
      pointer-events: none;
      opacity: 0;
      transform: translateY(6px);
      transition: opacity 180ms ease, transform 180ms ease;
    }
    .toast-bar.show {
      opacity: 1;
      transform: translateY(0);
    }
  </style>
</head>
<body>
  <header class="topbar">
    <div class="topbar-inner">
      <a class="brand" href="#top">LiteTalk Android</a>
      <nav class="topnav" aria-label="主导航">
        <button id="navInteractive" class="active" type="button">交互预览</button>
        <button id="navIcons" type="button">图标资源</button>
        <button id="navParity" type="button">对齐清单</button>
        <button id="navSource" type="button">源码浏览</button>
      </nav>
      <button id="themeToggle" class="primary-cta" type="button">切换深色模式</button>
    </div>
  </header>

  <main class="studio" id="top">
    <!-- Left Column: Interactive Android Client Preview -->
    <section class="device-column" aria-label="安卓端实时交互预览">
      <div class="android-frame">
        <div class="android-screen" id="androidScreen">
          <div class="status-bar" id="statusBar">
            <span>09:41</span>
            <div class="camera-punch" aria-hidden="true"></div>
            <div class="status-icons">
              <span>5G</span>
              <span>96%</span>
            </div>
          </div>
          <div class="phone-body" id="phoneBody"></div>
          <div class="toast-bar" id="phoneToast" role="status" aria-live="polite"></div>
          <div class="gesture-bar" id="gestureBar"><div class="gesture-pill"></div></div>
        </div>
      </div>
    </section>

    <!-- Right Column: Android Screen Controller, Icon Preview & Synced Kotlin/C Source Viewer -->
    <section class="companion">
      <div class="panel">
        <div class="panel-head">
          <div>
            <h1 class="panel-title" id="screenTitle">LiteTalk 安卓端交互预览</h1>
            <p class="panel-sub" id="screenSubtitle">基于真实 PyTheme 视觉令牌与五栏架构构建，可直接点击左侧手机界面体验各模块并联动查看对应 Kotlin / C11 源码。</p>
          </div>
        </div>
        <div class="screen-switcher" id="screenSwitcher"></div>
        <div class="meta-line" id="androidStats">正在统计 Android 工程文件…</div>
      </div>

      <div class="panel" id="iconsPanel">
        <div class="panel-head">
          <div>
            <h2 class="panel-title">安卓端应用图标（已同步 iOS 品牌视觉）</h2>
            <p class="panel-sub">直接读取仓库内真实生成的 mipmap-xxxhdpi 图标与 Android 8+ 自适应矢量资源</p>
          </div>
          <button class="jump-btn" id="btnShowLauncher" type="button">在手机桌面预览</button>
        </div>
        <div class="icon-showcase">
          <div class="icon-card">
            <img src="/assets/ic_launcher.png" alt="Android 方形圆角启动图标" referrerpolicy="no-referrer" />
            <div>
              <div class="icon-card-title">ic_launcher.png</div>
              <div class="icon-card-sub">圆角方形 · mdpi–xxxhdpi</div>
            </div>
          </div>
          <div class="icon-card">
            <img src="/assets/ic_launcher_round.png" alt="Android 圆形启动图标" referrerpolicy="no-referrer" />
            <div>
              <div class="icon-card-title">ic_launcher_round.png</div>
              <div class="icon-card-sub">圆形适配 · Android 8+</div>
            </div>
          </div>
          <div class="icon-card">
            <img src="/assets/ios_icon.png" alt="iOS 原始基准图标" referrerpolicy="no-referrer" style="border-radius: 13px;" />
            <div>
              <div class="icon-card-title">iOS AppIcon 基准</div>
              <div class="icon-card-sub">同源矢量几何 · 1024px</div>
            </div>
          </div>
        </div>
      </div>

      <div class="panel" id="sourcePanel">
        <div class="panel-head">
          <div>
            <h2 class="panel-title">对应 Android 源码与清单</h2>
            <p class="panel-sub">随左侧安卓界面切换自动定位对应 Kotlin / C11 / XML 文件</p>
          </div>
          <button class="jump-btn" id="btnOpenParityDoc" type="button">查看 PARITY.md</button>
        </div>
        <div class="file-tabs" id="fileTabs"></div>
        <div class="code-header">
          <span id="codePath">android/app/src/main/AndroidManifest.xml</span>
          <span id="codeMeta"></span>
        </div>
        <pre class="code-view" id="codeView">正在加载源码…</pre>
      </div>
    </section>
  </main>

  <script>
    const state = {
      dark: false,
      fontScale: 1,
      screen: 'messages', // launcher | messages | chat | call | contacts | discover | piliplus | favorites | me
      activeThreadId: 'alice',
      msgFilter: 'all',
      msgQuery: '',
      composerText: '',
      trayOpen: false,
      callState: null,
      favBatchMode: false,
      favSelected: new Set(),
      likedPosts: new Set(['m1']),
      overview: null,
      activeFile: null,
    };

    const THREADS = [
      {
        id: 'alice',
        title: '林知夏',
        category: 'direct',
        avatarBg: '#17745f',
        initials: '夏',
        time: '09:38',
        unread: 2,
        pinned: true,
        muted: false,
        mention: false,
        messages: [
          { out: false, time: '09:34', text: '新版安卓包我刚装好了，桌面 **LiteTalk** 绿色气泡图标非常清晰！' },
          { out: true, time: '09:36', quote: '新版安卓包我刚装好了，桌面 LiteTalk 绿色气泡图标非常清晰！', text: '太好了！我还把聊天 Markdown、公式 $E = mc^2$ 和代码块 \`./gradlew assembleDebug\` 都接进了气泡渲染。' },
          { out: false, time: '09:38', voice: '12"', text: '语音消息 12"' },
        ],
      },
      {
        id: 'devgroup',
        title: 'LiteTalk 客户端对齐群',
        category: 'group',
        avatarBg: '#2563eb',
        initials: '群',
        time: '09:15',
        unread: 5,
        pinned: true,
        muted: false,
        mention: true,
        messages: [
          { out: false, time: '09:10', text: '@你 安卓端第 1–5 批和去重清理全部合完了，可以验证通知保活和云收藏批量标签。' },
          { out: true, time: '09:15', text: '收到，桌面图标和自适应矢量图也已经按 iOS 版几何同步补齐。' },
        ],
      },
      {
        id: 'sec',
        title: '私密会话 · 陈默',
        category: 'direct',
        avatarBg: '#7c3aed',
        initials: '默',
        time: '昨天',
        unread: 0,
        pinned: false,
        muted: false,
        mention: false,
        messages: [
          { out: false, time: '昨天 21:04', text: '已启用 P-256 HPKE 端到端加密，本机密钥由 Android Keystore AES-GCM 封装。' },
        ],
      },
      {
        id: 'official',
        title: 'Rust 协议桥周报',
        category: 'official',
        avatarBg: '#0f766e',
        initials: '公',
        time: '周二',
        unread: 0,
        pinned: false,
        muted: true,
        mention: false,
        messages: [
          { out: false, time: '周二 18:00', text: '本周新增：统一 MediaNative.Transfer 槽位管理，移除重复的传输句柄 JNI 导出。' },
        ],
      },
    ];

    const MOMENTS = [
      { id: 'm1', author: '林知夏', avatarBg: '#17745f', time: '12 分钟前', body: 'Android 端终于用上和 iOS 一致的深绿渐变 LiteTalk Logo 了，圆角和 Material You 单色主题都适配到位。', likes: 8, comments: ['陈默：圆角抗锯齿很干净'] },
      { id: 'm2', author: '陈默', avatarBg: '#475569', time: '2 小时前', body: '刚测完 1:1 语音/视频通话和画中画切后台，音频引擎切换扬声器和静音响应很快。', likes: 5, comments: [] },
    ];

    const FAVORITES = [
      { id: 101, title: 'Android 端发布核对清单', kind: '云笔记', date: '今天', tags: ['开发', '发布'] },
      { id: 102, title: 'LiteTalk 直连路由与 Keystore 说明', kind: '网页链接', date: '昨天', tags: ['安全'] },
      { id: 103, title: 'Markdown 与 LaTeX 语法示例', kind: '文字', date: '周一', tags: ['聊天'] },
    ];

    const PILI_VIDEOS = [
      { title: 'Jetpack Compose 丝滑列表与状态管理实战', author: '移动工程小站', stats: '12.4万播放 · 18:24' },
      { title: 'Rust + C11 JNI 跨端共享核心最佳实践', author: '系统架构笔记', stats: '8.7万播放 · 24:10' },
      { title: 'Android 自适应图标与 Material You 设计细节', author: '像素实验室', stats: '5.1万播放 · 09:42' },
    ];

    const SCREEN_JUMPERS = [
      ['launcher', '桌面图标'],
      ['messages', '消息'],
      ['chat', '聊天页'],
      ['call', '音视频通话'],
      ['contacts', '通讯录'],
      ['discover', '发现/朋友圈'],
      ['piliplus', 'PiliPlus'],
      ['favorites', '云收藏'],
      ['me', '我与设置'],
    ];

    const phoneBody = document.getElementById('phoneBody');
    const statusBar = document.getElementById('statusBar');
    const gestureBar = document.getElementById('gestureBar');
    const phoneToast = document.getElementById('phoneToast');
    const screenSwitcher = document.getElementById('screenSwitcher');
    const screenTitle = document.getElementById('screenTitle');
    const screenSubtitle = document.getElementById('screenSubtitle');
    const fileTabs = document.getElementById('fileTabs');
    const codePath = document.getElementById('codePath');
    const codeMeta = document.getElementById('codeMeta');
    const codeView = document.getElementById('codeView');
    const themeToggle = document.getElementById('themeToggle');

    let toastTimer = null;
    function showToast(msg) {
      phoneToast.textContent = msg;
      phoneToast.classList.add('show');
      clearTimeout(toastTimer);
      toastTimer = setTimeout(() => phoneToast.classList.remove('show'), 2200);
    }

    function escapeHtml(str) {
      return String(str)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;');
    }

    function renderRichText(text) {
      let html = escapeHtml(text);
      html = html.replace(/\\*\\*([^*]+)\\*\\*/g, '<strong>$1</strong>');
      html = html.replace(/\`([^\`]+)\`/g, '<code>$1</code>');
      html = html.replace(/\\$([^$]+)\\$/g, '<span class="latex">$1</span>');
      return html;
    }

    function navSvg(name) {
      const icons = {
        messages: '<path d="M4 5.5A2.5 2.5 0 0 1 6.5 3h11A2.5 2.5 0 0 1 20 5.5v8A2.5 2.5 0 0 1 17.5 16H10l-4.5 3.5V16H6.5A2.5 2.5 0 0 1 4 13.5v-8Z" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round"/>',
        contacts: '<circle cx="9.5" cy="8.5" r="3" fill="none" stroke="currentColor" stroke-width="1.8"/><path d="M4 18.5c.6-3 2.8-4.5 5.5-4.5s4.9 1.5 5.5 4.5M16 11a2.5 2.5 0 1 0 0-5M17.5 14.5c1.6.4 2.7 1.6 3 3.5" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"/>',
        discover: '<circle cx="12" cy="12" r="8.5" fill="none" stroke="currentColor" stroke-width="1.8"/><path d="m14.8 9.2-1.8 5.2-5.2 1.8 1.8-5.2 5.2-1.8Z" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round"/>',
        piliplus: '<rect x="3.5" y="5.5" width="17" height="13" rx="3" fill="none" stroke="currentColor" stroke-width="1.8"/><path d="m10 9.5 5 2.5-5 2.5v-5Z" fill="currentColor"/>',
        me: '<circle cx="12" cy="8.5" r="3.5" fill="none" stroke="currentColor" stroke-width="1.8"/><path d="M5 19c1.2-3.3 3.8-5 7-5s5.8 1.7 7 5" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"/>',
      };
      return '<svg width="20" height="20" viewBox="0 0 24 24" aria-hidden="true">' + (icons[name] || '') + '</svg>';
    }

    function renderBottomNav(activeTab) {
      const unreadTotal = THREADS.filter((t) => !t.muted).reduce((sum, t) => sum + t.unread, 0);
      const tabs = [
        ['messages', '消息'],
        ['contacts', '通讯录'],
        ['discover', '发现'],
        ['piliplus', 'PiliPlus'],
        ['me', '我'],
      ];
      return '<nav class="bottom-nav" aria-label="安卓底部五栏">' + tabs.map(([key, label]) => {
        const badge = key === 'messages' && unreadTotal > 0
          ? '<span style="position:absolute;top:4px;right:calc(50% - 18px);background:var(--py-unread);color:#fff;border-radius:999px;font-size:9px;font-weight:700;padding:0 4px;line-height:14px;">' + unreadTotal + '</span>'
          : '';
        return '<button type="button" class="nav-tab ' + (activeTab === key ? 'active' : '') + '" data-tab="' + key + '">' +
          navSvg(key) + '<span>' + label + '</span>' + badge + '</button>';
      }).join('') + '</nav>';
    }

    function renderLauncherScreen() {
      return '<div class="launcher-wallpaper">' +
        '<div class="launcher-clock"><div class="launcher-time">09:41</div><div class="launcher-date">星期日 · 12月21日</div></div>' +
        '<div>' +
          '<div class="launcher-grid">' +
            '<button type="button" class="app-shortcut" id="launchLiteTalkSquare">' +
              '<img src="/assets/ic_launcher.png" alt="LiteTalk 方形圆角图标" referrerpolicy="no-referrer" />' +
              '<span>LiteTalk</span>' +
            '</button>' +
            '<button type="button" class="app-shortcut" id="launchLiteTalkRound">' +
              '<img src="/assets/ic_launcher_round.png" alt="LiteTalk 圆形图标" referrerpolicy="no-referrer" />' +
              '<span>圆形适配</span>' +
            '</button>' +
            '<button type="button" class="app-shortcut" data-jump="favorites">' +
              '<div class="tile-placeholder">藏</div>' +
              '<span>云收藏</span>' +
            '</button>' +
            '<button type="button" class="app-shortcut" data-jump="me">' +
              '<div class="tile-placeholder">设</div>' +
              '<span>设置</span>' +
            '</button>' +
          '</div>' +
          '<div class="launcher-hint">点击桌面 LiteTalk 图标进入安卓客户端</div>' +
        '</div>' +
      '</div>';
    }

    function renderMessagesScreen() {
      const q = state.msgQuery.trim().toLowerCase();
      const filtered = THREADS.filter((t) => {
        if (state.msgFilter !== 'all' && t.category !== state.msgFilter) return false;
        if (!q) return true;
        const last = t.messages[t.messages.length - 1]?.text || '';
        return t.title.toLowerCase().includes(q) || last.toLowerCase().includes(q);
      });

      const filters = [
        ['all', '全部'],
        ['direct', '单聊'],
        ['group', '群聊'],
        ['official', '公众号'],
      ];

      return '<div class="app-header">' +
          '<h2 class="large-title">消息</h2>' +
          '<div style="display:flex;gap:4px;">' +
            '<button type="button" class="icon-btn" id="btnHomeIcon" title="返回桌面查看图标" aria-label="返回桌面查看图标">' +
              '<svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="4" y="4" width="7" height="7" rx="1.5"/><rect x="13" y="4" width="7" height="7" rx="1.5"/><rect x="4" y="13" width="7" height="7" rx="1.5"/><rect x="13" y="13" width="7" height="7" rx="1.5"/></svg>' +
            '</button>' +
            '<button type="button" class="icon-btn" id="btnMarkAllRead" title="全部标为已读" aria-label="全部标为已读">' +
              '<svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="m4 12 4 4L20 5M9 12l4 4L22 7"/></svg>' +
            '</button>' +
          '</div>' +
        '</div>' +
        '<div class="app-scroll">' +
          '<input class="search-box" id="msgSearchInput" type="search" placeholder="搜索会话或消息内容" value="' + escapeHtml(state.msgQuery) + '" />' +
          '<div class="seg-bar">' + filters.map(([k, l]) =>
            '<button type="button" class="seg-btn ' + (state.msgFilter === k ? 'active' : '') + '" data-msg-filter="' + k + '">' + l + '</button>'
          ).join('') + '</div>' +
          '<div class="py-card">' + filtered.map((t) => {
            const last = t.messages[t.messages.length - 1];
            const preview = (t.mention && t.unread > 0 ? '<span class="mention-text">[有人@我]</span>' : '') + escapeHtml(last?.text || '');
            return '<button type="button" class="py-row" data-open-thread="' + t.id + '">' +
              '<div class="avatar" style="background:' + t.avatarBg + ';">' + t.initials +
                (t.unread > 0 ? '<span class="unread-count">' + t.unread + '</span>' : '') +
              '</div>' +
              '<div class="row-main">' +
                '<div class="row-top"><span class="row-title">' + escapeHtml(t.title) + (t.pinned ? ' · 置顶' : '') + '</span><span class="row-time">' + t.time + '</span></div>' +
                '<div class="row-sub">' + preview + '</div>' +
              '</div>' +
            '</button>';
          }).join('') + '</div>' +
        '</div>' +
        renderBottomNav('messages');
    }

    function renderChatScreen() {
      const thread = THREADS.find((t) => t.id === state.activeThreadId) || THREADS[0];
      const msgHtml = thread.messages.map((m) => {
        const quote = m.quote ? '<div class="quote-strip">引用：' + escapeHtml(m.quote) + '</div>' : '';
        const body = m.voice
          ? '<div class="voice-bar"><span>▶</span><span>语音 ' + escapeHtml(m.voice) + '</span></div>'
          : renderRichText(m.text);
        return '<div class="msg-row ' + (m.out ? 'out' : 'in') + '">' +
          '<div class="bubble">' + quote + body + '</div>' +
          '<div class="msg-meta">' + m.time + (m.out ? ' · 已送达' : '') + '</div>' +
        '</div>';
      }).join('');

      const trayHtml = state.trayOpen ? (
        '<div class="tray-grid">' +
          '<button type="button" class="tray-item" data-tray="image">相册 / 原图</button>' +
          '<button type="button" class="tray-item" data-tray="voice">语音 16kHz</button>' +
          '<button type="button" class="tray-item" data-tray="call-audio">语音通话</button>' +
          '<button type="button" class="tray-item" data-tray="call-video">视频通话</button>' +
          '<button type="button" class="tray-item" data-tray="file">大文件 FD</button>' +
          '<button type="button" class="tray-item" data-tray="pay">红包 / 转账</button>' +
          '<button type="button" class="tray-item" data-tray="private">端到端私密</button>' +
          '<button type="button" class="tray-item" data-tray="translate">翻译 / 转文字</button>' +
        '</div>'
      ) : '';

      return '<div class="app-header inline">' +
          '<button type="button" class="icon-btn" id="btnChatBack" aria-label="返回消息列表">‹</button>' +
          '<div class="inline-title" style="flex:1;">' + escapeHtml(thread.title) + '</div>' +
          '<button type="button" class="icon-btn" id="btnStartCall" title="发起语音通话" aria-label="发起语音通话">☎</button>' +
        '</div>' +
        '<div class="app-scroll chat-canvas" id="chatScroll">' +
          '<div class="chat-day">今天 09:34</div>' +
          msgHtml +
        '</div>' +
        '<div class="composer-wrap">' +
          '<div class="composer-row">' +
            '<button type="button" class="icon-btn" id="btnToggleTray" aria-label="展开富媒体工具">+</button>' +
            '<input class="composer-input" id="chatInput" type="text" placeholder="输入消息（支持 **加粗** / \`代码\` / $公式$）" value="' + escapeHtml(state.composerText) + '" />' +
            '<button type="button" class="send-btn" id="btnSendMsg">发送</button>' +
          '</div>' +
          trayHtml +
        '</div>';
    }

    function renderCallOverlay() {
      const c = state.callState;
      if (!c) return '';
      return '<div class="call-overlay">' +
        '<div style="text-align:center;">' +
          '<div class="avatar" style="width:82px;height:82px;border-radius:24px;margin:0 auto 16px;font-size:28px;background:#17745f;">' + escapeHtml(c.initials) + '</div>' +
          '<div style="font-size:22px;font-weight:700;">' + escapeHtml(c.peerName) + '</div>' +
          '<div style="margin-top:6px;font-size:13px;color:rgba(243,250,247,0.75);">' + (c.video ? '1:1 视频通话 · 画中画就绪' : '1:1 语音通话 · 全双工音频端口') + ' · 00:18</div>' +
        '</div>' +
        '<div class="call-controls">' +
          '<button type="button" class="call-btn ' + (c.muted ? 'active' : '') + '" data-call-act="mute">' + (c.muted ? '已静音' : '静音') + '</button>' +
          '<button type="button" class="call-btn ' + (c.speaker ? 'active' : '') + '" data-call-act="speaker">' + (c.speaker ? '扬声器开' : '扬声器') + '</button>' +
          '<button type="button" class="call-btn ' + (c.camera ? 'active' : '') + '" data-call-act="camera">' + (c.camera ? '镜头已开' : '摄像头') + '</button>' +
          '<button type="button" class="call-btn hangup" data-call-act="hangup">挂断通话</button>' +
        '</div>' +
      '</div>';
    }

    function renderContactsScreen() {
      return '<div class="app-header">' +
          '<h2 class="large-title">通讯录</h2>' +
          '<button type="button" class="icon-btn" id="btnAddFriend" aria-label="添加好友">+</button>' +
        '</div>' +
        '<div class="app-scroll">' +
          '<div class="py-card">' +
            '<button type="button" class="py-row" data-toast="新的朋友：1 条待验证申请"><div class="avatar" style="background:#d97706;">新</div><div class="row-main"><div class="row-title">新的朋友</div><div class="row-sub">支持搜索添加与好友验证处理</div></div></button>' +
            '<button type="button" class="py-row" data-open-thread="devgroup"><div class="avatar" style="background:#2563eb;">群</div><div class="row-main"><div class="row-title">群聊与群管理</div><div class="row-sub">建群、改群名、群公告与成员管理</div></div></button>' +
            '<button type="button" class="py-row" data-open-thread="official"><div class="avatar" style="background:#0f766e;">公</div><div class="row-main"><div class="row-title">公众号与服务号</div><div class="row-sub">A8Key 鉴权网页站内阅读</div></div></button>' +
          '</div>' +
          '<div class="py-card">' +
            THREADS.filter((t) => t.category === 'direct').map((t) =>
              '<button type="button" class="py-row" data-open-thread="' + t.id + '">' +
                '<div class="avatar" style="background:' + t.avatarBg + ';">' + t.initials + '</div>' +
                '<div class="row-main"><div class="row-title">' + escapeHtml(t.title) + '</div><div class="row-sub">点击发起聊天、语音/视频通话或私密会话</div></div>' +
              '</button>'
            ).join('') +
          '</div>' +
        '</div>' +
        renderBottomNav('contacts');
    }

    function renderDiscoverScreen() {
      return '<div class="app-header">' +
          '<h2 class="large-title">发现</h2>' +
          '<button type="button" class="icon-btn" id="btnPublishMoment" title="发布朋友圈" aria-label="发布朋友圈">+</button>' +
        '</div>' +
        '<div class="app-scroll">' +
          '<div class="py-card">' +
            '<button type="button" class="py-row" data-jump="favorites"><div class="avatar" style="background:#0f766e;">藏</div><div class="row-main"><div class="row-title">云收藏与云笔记</div><div class="row-sub">结构化云笔记、网页收藏与批量标签</div></div></button>' +
            '<button type="button" class="py-row" data-toast="小程序宿主：WebView 运行时与 JSAPI 桥就绪"><div class="avatar" style="background:#4f46e5;">程</div><div class="row-main"><div class="row-title">小程序中心</div><div class="row-sub">包加载与安全转发调用</div></div></button>' +
            '<button type="button" class="py-row" data-toast="局域网聊天迁移：扫码导入与进度追踪"><div class="avatar" style="background:#0284c7;">迁</div><div class="row-main"><div class="row-title">聊天记录迁移</div><div class="row-sub">同局域网安全加密迁移</div></div></button>' +
          '</div>' +
          MOMENTS.map((m) => {
            const liked = state.likedPosts.has(m.id);
            const count = m.likes + (liked ? 1 : 0);
            return '<div class="moment-card">' +
              '<div style="display:flex;align-items:center;gap:10px;margin-bottom:8px;">' +
                '<div class="avatar" style="width:36px;height:36px;border-radius:10px;background:' + m.avatarBg + ';font-size:13px;">' + m.author[0] + '</div>' +
                '<div><div style="font-size:14px;font-weight:600;">' + escapeHtml(m.author) + '</div><div style="font-size:11px;color:var(--py-text3);">' + m.time + '</div></div>' +
              '</div>' +
              '<div style="font-size:13px;line-height:1.5;">' + escapeHtml(m.body) + '</div>' +
              (m.comments.length ? '<div style="margin-top:8px;padding:7px 9px;border-radius:9px;background:var(--py-grouped);font-size:12px;color:var(--py-text2);">' + m.comments.map(escapeHtml).join('<br/>') + '</div>' : '') +
              '<div class="moment-actions">' +
                '<button type="button" class="text-action" data-like-moment="' + m.id + '">' + (liked ? '已赞 · ' : '点赞 · ') + count + '</button>' +
                '<button type="button" class="text-action" data-comment-moment="' + m.id + '">评论</button>' +
              '</div>' +
            '</div>';
          }).join('') +
        '</div>' +
        renderBottomNav('discover');
    }

    function renderPiliPlusScreen() {
      return '<div class="app-header"><h2 class="large-title">PiliPlus</h2></div>' +
        '<div class="app-scroll">' +
          PILI_VIDEOS.map((v, idx) =>
            '<div class="moment-card">' +
              '<div class="video-thumb">' +
                '<span style="font-size:11px;opacity:0.8;">推荐视频 · #' + (idx + 1) + '</span>' +
                '<strong style="font-size:15px;line-height:1.35;">' + escapeHtml(v.title) + '</strong>' +
              '</div>' +
              '<div style="display:flex;justify-content:space-between;align-items:center;gap:8px;font-size:12px;color:var(--py-text2);">' +
                '<span>' + escapeHtml(v.author) + ' · ' + escapeHtml(v.stats) + '</span>' +
                '<button type="button" class="text-action" data-share-video="' + escapeHtml(v.title) + '">分享到会话</button>' +
              '</div>' +
            '</div>'
          ).join('') +
        '</div>' +
        renderBottomNav('piliplus');
    }

    function renderFavoritesScreen() {
      const batchBar = state.favBatchMode
        ? '<div class="py-card" style="padding:10px 12px;display:flex;align-items:center;justify-content:space-between;gap:8px;">' +
            '<span style="font-size:12px;font-weight:600;">已选 ' + state.favSelected.size + ' 条</span>' +
            '<div style="display:flex;gap:10px;">' +
              '<button type="button" class="text-action" id="btnApplyBatchTag">应用批量标签</button>' +
              '<button type="button" class="text-action" id="btnCancelBatch">取消</button>' +
            '</div>' +
          '</div>'
        : '';

      return '<div class="app-header inline">' +
          '<button type="button" class="icon-btn" data-jump="me" aria-label="返回">‹</button>' +
          '<div class="inline-title" style="flex:1;">云收藏</div>' +
          '<button type="button" class="text-action" id="btnToggleFavBatch">' + (state.favBatchMode ? '完成' : '批量标签') + '</button>' +
        '</div>' +
        '<div class="app-scroll" style="padding-top:10px;">' +
          batchBar +
          '<div class="py-card">' +
            FAVORITES.map((f) => {
              const sel = state.favBatchMode && state.favSelected.has(f.id);
              return '<button type="button" class="py-row ' + (sel ? 'selected' : '') + '" data-fav-id="' + f.id + '">' +
                '<div class="avatar" style="width:38px;height:38px;border-radius:10px;background:' + (sel ? 'var(--py-accent)' : 'rgba(23,116,95,0.14)') + ';color:' + (sel ? 'var(--py-on-accent)' : 'var(--py-accent)') + ';font-size:13px;">' + (sel ? '✓' : f.kind[0]) + '</div>' +
                '<div class="row-main">' +
                  '<div class="row-top"><span class="row-title">' + escapeHtml(f.title) + '</span><span class="row-time">' + f.date + '</span></div>' +
                  '<div class="row-sub">' + f.kind + ' · ' + f.tags.map((t) => '#' + t).join(' ') + '</div>' +
                '</div>' +
              '</button>';
            }).join('') +
          '</div>' +
        '</div>' +
        renderBottomNav('me');
    }

    function renderMeScreen() {
      return '<div class="app-header"><h2 class="large-title">我</h2></div>' +
        '<div class="app-scroll">' +
          '<div class="py-card">' +
            '<div class="py-row" style="cursor:default;">' +
              '<img src="/assets/ic_launcher.png" alt="LiteTalk 图标" referrerpolicy="no-referrer" style="width:52px;height:52px;border-radius:14px;" />' +
              '<div class="row-main"><div class="row-title">LiteTalk Android</div><div class="row-sub">账号 wxid_litetalk · 直连通道正常</div></div>' +
            '</div>' +
          '</div>' +
          '<div class="py-card">' +
            '<button type="button" class="py-row" data-jump="favorites"><div class="row-main"><div class="row-title">云收藏与云笔记</div><div class="row-sub">支持批量标签、网页收藏与云笔记编辑</div></div><span class="row-time">›</span></button>' +
            '<button type="button" class="py-row" data-toast="支付服务：WCPaySign 已由 KeystoreAesGcmBox 加密封装"><div class="row-main"><div class="row-title">支付与钱包服务</div><div class="row-sub">红包、转账、群 AA 与密钥保险库</div></div><span class="row-time">›</span></button>' +
            '<button type="button" class="py-row" id="btnToggleThemeInside"><div class="row-main"><div class="row-title">外观模式</div><div class="row-sub">当前：' + (state.dark ? '深色模式（PyColorsDark）' : '浅色模式（PyColorsLight）') + '</div></div><span class="row-time">切换</span></button>' +
            '<button type="button" class="py-row" id="btnToggleFont"><div class="row-main"><div class="row-title">字体大小</div><div class="row-sub">当前倍率：' + (state.fontScale === 1 ? '标准 1.0x' : '大字 1.12x') + '</div></div><span class="row-time">调整</span></button>' +
            '<button type="button" class="py-row" data-jump="launcher"><div class="row-main"><div class="row-title">查看桌面应用图标</div><div class="row-sub">Adaptive Icon · 圆角方形与圆形适配</div></div><span class="row-time">›</span></button>' +
          '</div>' +
        '</div>' +
        renderBottomNav('me');
    }

    function renderPhone() {
      const isLauncher = state.screen === 'launcher';
      statusBar.classList.toggle('on-wallpaper', isLauncher);
      gestureBar.classList.toggle('dark-bg', isLauncher);
      document.getElementById('androidScreen').style.setProperty('--app-font-size', (14 * state.fontScale) + 'px');

      let html = '';
      if (state.screen === 'launcher') html = renderLauncherScreen();
      else if (state.screen === 'messages') html = renderMessagesScreen();
      else if (state.screen === 'chat' || state.screen === 'call') html = renderChatScreen() + renderCallOverlay();
      else if (state.screen === 'contacts') html = renderContactsScreen();
      else if (state.screen === 'discover') html = renderDiscoverScreen();
      else if (state.screen === 'piliplus') html = renderPiliPlusScreen();
      else if (state.screen === 'favorites') html = renderFavoritesScreen();
      else html = renderMeScreen();

      phoneBody.innerHTML = html;
      bindPhoneEvents();
    }

    function setScreen(nextScreen) {
      state.screen = nextScreen;
      if (nextScreen === 'call' && !state.callState) {
        state.callState = { peerName: '林知夏', initials: '夏', video: true, muted: false, speaker: true, camera: true };
      } else if (nextScreen !== 'call') {
        state.callState = null;
      }
      renderPhone();
      renderCompanionForScreen(nextScreen);
    }

    function bindPhoneEvents() {
      phoneBody.querySelectorAll('[data-tab]').forEach((btn) => {
        btn.addEventListener('click', () => setScreen(btn.dataset.tab));
      });
      phoneBody.querySelectorAll('[data-jump]').forEach((btn) => {
        btn.addEventListener('click', () => setScreen(btn.dataset.jump));
      });
      phoneBody.querySelectorAll('[data-toast]').forEach((btn) => {
        btn.addEventListener('click', () => showToast(btn.dataset.toast));
      });
      phoneBody.querySelectorAll('[data-open-thread]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const t = THREADS.find((x) => x.id === btn.dataset.openThread);
          if (t) {
            state.activeThreadId = t.id;
            t.unread = 0;
            state.trayOpen = false;
            setScreen('chat');
          }
        });
      });

      const launchSq = document.getElementById('launchLiteTalkSquare');
      const launchRd = document.getElementById('launchLiteTalkRound');
      if (launchSq) launchSq.addEventListener('click', () => { showToast('启动 LiteTalk Android'); setScreen('messages'); });
      if (launchRd) launchRd.addEventListener('click', () => { showToast('启动 LiteTalk Android（圆形图标）'); setScreen('messages'); });

      const btnHomeIcon = document.getElementById('btnHomeIcon');
      if (btnHomeIcon) btnHomeIcon.addEventListener('click', () => setScreen('launcher'));

      const btnMarkAllRead = document.getElementById('btnMarkAllRead');
      if (btnMarkAllRead) btnMarkAllRead.addEventListener('click', () => {
        THREADS.forEach((t) => { t.unread = 0; });
        renderPhone();
        showToast('已清零当前可见会话未读数');
      });

      const msgSearch = document.getElementById('msgSearchInput');
      if (msgSearch) msgSearch.addEventListener('input', (e) => {
        state.msgQuery = e.target.value;
        renderPhone();
        const el = document.getElementById('msgSearchInput');
        if (el) { el.focus(); el.setSelectionRange(el.value.length, el.value.length); }
      });

      phoneBody.querySelectorAll('[data-msg-filter]').forEach((btn) => {
        btn.addEventListener('click', () => {
          state.msgFilter = btn.dataset.msgFilter;
          renderPhone();
        });
      });

      const btnChatBack = document.getElementById('btnChatBack');
      if (btnChatBack) btnChatBack.addEventListener('click', () => setScreen('messages'));

      const btnStartCall = document.getElementById('btnStartCall');
      if (btnStartCall) btnStartCall.addEventListener('click', () => {
        const t = THREADS.find((x) => x.id === state.activeThreadId) || THREADS[0];
        state.callState = { peerName: t.title, initials: t.initials, video: false, muted: false, speaker: false, camera: false };
        setScreen('call');
      });

      const btnToggleTray = document.getElementById('btnToggleTray');
      if (btnToggleTray) btnToggleTray.addEventListener('click', () => {
        state.trayOpen = !state.trayOpen;
        renderPhone();
      });

      const chatInput = document.getElementById('chatInput');
      const btnSendMsg = document.getElementById('btnSendMsg');
      function sendNow() {
        const val = (chatInput ? chatInput.value : state.composerText).trim();
        if (!val) return;
        const t = THREADS.find((x) => x.id === state.activeThreadId) || THREADS[0];
        t.messages.push({ out: true, time: '刚刚', text: val });
        t.time = '刚刚';
        state.composerText = '';
        state.trayOpen = false;
        renderPhone();
        const sc = document.getElementById('chatScroll');
        if (sc) sc.scrollTop = sc.scrollHeight;
      }
      if (chatInput) {
        chatInput.addEventListener('input', (e) => { state.composerText = e.target.value; });
        chatInput.addEventListener('keydown', (e) => { if (e.key === 'Enter') sendNow(); });
      }
      if (btnSendMsg) btnSendMsg.addEventListener('click', sendNow);

      phoneBody.querySelectorAll('[data-tray]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const kind = btn.dataset.tray;
          const t = THREADS.find((x) => x.id === state.activeThreadId) || THREADS[0];
          if (kind === 'call-audio' || kind === 'call-video') {
            state.callState = { peerName: t.title, initials: t.initials, video: kind === 'call-video', muted: false, speaker: kind === 'call-video', camera: kind === 'call-video' };
            state.trayOpen = false;
            setScreen('call');
          } else {
            showToast('已触发安卓模块：' + btn.textContent);
            state.trayOpen = false;
            renderPhone();
          }
        });
      });

      phoneBody.querySelectorAll('[data-call-act]').forEach((btn) => {
        btn.addEventListener('click', () => {
          if (!state.callState) return;
          const act = btn.dataset.callAct;
          if (act === 'mute') state.callState.muted = !state.callState.muted;
          else if (act === 'speaker') state.callState.speaker = !state.callState.speaker;
          else if (act === 'camera') { state.callState.camera = !state.callState.camera; state.callState.video = true; }
          else if (act === 'hangup') {
            showToast('通话已结束');
            setScreen('chat');
            return;
          }
          renderPhone();
        });
      });

      phoneBody.querySelectorAll('[data-like-moment]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const id = btn.dataset.likeMoment;
          if (state.likedPosts.has(id)) state.likedPosts.delete(id);
          else state.likedPosts.add(id);
          renderPhone();
        });
      });

      phoneBody.querySelectorAll('[data-comment-moment]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const m = MOMENTS.find((x) => x.id === btn.dataset.commentMoment);
          if (m) {
            m.comments.push('我：安卓端同步展示非常流畅');
            renderPhone();
            showToast('已提交朋友圈评论');
          }
        });
      });

      const btnPublishMoment = document.getElementById('btnPublishMoment');
      if (btnPublishMoment) btnPublishMoment.addEventListener('click', () => {
        MOMENTS.unshift({ id: 'm' + Date.now(), author: '我', avatarBg: '#17745f', time: '刚刚', body: '刚体验了 LiteTalk Android 本地交互预览！', likes: 1, comments: [] });
        renderPhone();
        showToast('已发布新动态');
      });

      phoneBody.querySelectorAll('[data-share-video]').forEach((btn) => {
        btn.addEventListener('click', () => {
          THREADS[0].messages.push({ out: true, time: '刚刚', text: '分享视频：' + btn.dataset.shareVideo });
          showToast('已分享至「林知夏」会话');
        });
      });

      const btnToggleFavBatch = document.getElementById('btnToggleFavBatch');
      if (btnToggleFavBatch) btnToggleFavBatch.addEventListener('click', () => {
        state.favBatchMode = !state.favBatchMode;
        if (!state.favBatchMode) state.favSelected.clear();
        renderPhone();
      });
      const btnCancelBatch = document.getElementById('btnCancelBatch');
      if (btnCancelBatch) btnCancelBatch.addEventListener('click', () => {
        state.favBatchMode = false;
        state.favSelected.clear();
        renderPhone();
      });
      const btnApplyBatchTag = document.getElementById('btnApplyBatchTag');
      if (btnApplyBatchTag) btnApplyBatchTag.addEventListener('click', () => {
        if (state.favSelected.size === 0) { showToast('请先选择至少一条收藏'); return; }
        FAVORITES.forEach((f) => {
          if (state.favSelected.has(f.id) && !f.tags.includes('已归档')) f.tags.push('已归档');
        });
        state.favBatchMode = false;
        state.favSelected.clear();
        renderPhone();
        showToast('已批量添加标签 #已归档');
      });
      phoneBody.querySelectorAll('[data-fav-id]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const id = Number(btn.dataset.favId);
          if (state.favBatchMode) {
            if (state.favSelected.has(id)) state.favSelected.delete(id);
            else state.favSelected.add(id);
            renderPhone();
          } else {
            showToast('已打开云收藏详情 #' + id);
          }
        });
      });

      const btnToggleThemeInside = document.getElementById('btnToggleThemeInside');
      if (btnToggleThemeInside) btnToggleThemeInside.addEventListener('click', toggleTheme);

      const btnToggleFont = document.getElementById('btnToggleFont');
      if (btnToggleFont) btnToggleFont.addEventListener('click', () => {
        state.fontScale = state.fontScale === 1 ? 1.12 : 1;
        renderPhone();
      });
    }

    async function loadSourceFile(filePath, tabEl) {
      state.activeFile = filePath;
      fileTabs.querySelectorAll('.file-tab').forEach((b) => b.classList.toggle('active', b === tabEl));
      codePath.textContent = filePath;
      codeMeta.textContent = '读取中…';
      codeView.textContent = '正在加载 ' + filePath + '…';
      try {
        const res = await fetch('/api/file?path=' + encodeURIComponent(filePath));
        if (!res.ok) throw new Error('HTTP ' + res.status);
        const text = await res.text();
        codeMeta.textContent = text.split('\\n').length + ' 行';
        codeView.textContent = text;
      } catch (err) {
        codeMeta.textContent = '读取失败';
        codeView.textContent = '读取失败：' + err.message;
      }
    }

    function renderCompanionForScreen(key) {
      screenSwitcher.querySelectorAll('.jump-btn').forEach((btn) => {
        btn.classList.toggle('active', btn.dataset.screen === key);
      });
      if (!state.overview) return;
      const spec = state.overview.screens[key] || state.overview.screens.messages;
      screenTitle.textContent = spec.title;
      screenSubtitle.textContent = spec.subtitle;
      fileTabs.innerHTML = '';
      spec.files.forEach((f, idx) => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'file-tab' + (idx === 0 ? ' active' : '');
        btn.textContent = f.path.split('/').pop() + (f.exists ? ' (' + f.lines + ')' : '');
        btn.title = f.path;
        btn.addEventListener('click', () => loadSourceFile(f.path, btn));
        fileTabs.append(btn);
        if (idx === 0) loadSourceFile(f.path, btn);
      });
    }

    function toggleTheme() {
      state.dark = !state.dark;
      document.documentElement.classList.toggle('dark', state.dark);
      themeToggle.textContent = state.dark ? '切换浅色模式' : '切换深色模式';
      renderPhone();
    }

    themeToggle.addEventListener('click', toggleTheme);
    document.getElementById('btnShowLauncher').addEventListener('click', () => setScreen('launcher'));
    document.getElementById('btnOpenParityDoc').addEventListener('click', () => loadSourceFile('docs/android/PARITY.md', null));

    document.getElementById('navInteractive').addEventListener('click', () => {
      document.querySelectorAll('.topnav button').forEach((b) => b.classList.remove('active'));
      document.getElementById('navInteractive').classList.add('active');
      window.scrollTo({ top: 0, behavior: 'smooth' });
    });
    document.getElementById('navIcons').addEventListener('click', () => {
      document.querySelectorAll('.topnav button').forEach((b) => b.classList.remove('active'));
      document.getElementById('navIcons').classList.add('active');
      setScreen('launcher');
      document.getElementById('iconsPanel').scrollIntoView({ behavior: 'smooth', block: 'start' });
    });
    document.getElementById('navParity').addEventListener('click', () => {
      document.querySelectorAll('.topnav button').forEach((b) => b.classList.remove('active'));
      document.getElementById('navParity').classList.add('active');
      loadSourceFile('docs/android/PARITY.md', null);
      document.getElementById('sourcePanel').scrollIntoView({ behavior: 'smooth', block: 'start' });
    });
    document.getElementById('navSource').addEventListener('click', () => {
      document.querySelectorAll('.topnav button').forEach((b) => b.classList.remove('active'));
      document.getElementById('navSource').classList.add('active');
      document.getElementById('sourcePanel').scrollIntoView({ behavior: 'smooth', block: 'start' });
    });

    function buildScreenSwitcher() {
      screenSwitcher.innerHTML = '';
      for (const [key, label] of SCREEN_JUMPERS) {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'jump-btn' + (key === state.screen ? ' active' : '');
        btn.dataset.screen = key;
        btn.textContent = label;
        btn.addEventListener('click', () => setScreen(key));
        screenSwitcher.append(btn);
      }
    }

    async function init() {
      buildScreenSwitcher();
      renderPhone();
      const res = await fetch('/api/overview');
      state.overview = await res.json();
      const s = state.overview.stats;
      document.getElementById('androidStats').innerHTML =
        '<span>Kotlin 主源码 ' + s.kotlinMain + ' 个</span><span class="meta-sep">·</span>' +
        '<span>C11 JNI 桥接 ' + s.nativeC + ' 个</span><span class="meta-sep">·</span>' +
        '<span>图标与资源 ' + (s.xmlRes + s.mipmapPng) + ' 个</span><span class="meta-sep">·</span>' +
        '<span>仪器测试 ' + s.tests + ' 个</span><span class="meta-sep">·</span>' +
        '<span>APK 构建：cd android &amp;&amp; ./gradlew assembleDebug</span>';
      renderCompanionForScreen(state.screen);
    }

    init().catch((err) => {
      codeView.textContent = '初始化失败：' + err.message;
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
    res.end(JSON.stringify(getAndroidOverview()));
    return;
  }

  if (ASSET_MAP[url.pathname]) {
    const abs = path.resolve(ROOT, ASSET_MAP[url.pathname]);
    if (fs.existsSync(abs) && fs.statSync(abs).isFile()) {
      res.writeHead(200, {
        'Content-Type': 'image/png',
        'Cache-Control': 'public, max-age=300',
      });
      res.end(fs.readFileSync(abs));
      return;
    }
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
  console.log(`LiteTalk Android preview server listening on http://${HOST}:${PORT}`);
});
