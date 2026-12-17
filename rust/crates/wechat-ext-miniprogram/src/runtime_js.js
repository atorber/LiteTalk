/* Cross-Platform WeChat Mini Program WebView Runtime Engine */
(function (global) {
  'use strict';

  var cfg = global.__wxConfig || {};
  var appId = cfg.appId || '';
  var launchInfo = cfg.launchInfo || {};
  var accountInfo = cfg.accountInfo || {};

  // Guard WXS prototype helpers (`nv_length`, etc.) against non-configurable redefinition when
  // page-frame / app-wxss and app-service execute in the same WebView JS context.
  var origDefineProperty = Object.defineProperty;
  Object.defineProperty = function (obj, prop, desc) {
    if (typeof prop === 'string' && prop.indexOf('nv_') === 0 && desc && typeof desc === 'object') {
      var safeDesc = Object.assign({}, desc, { configurable: true });
      try {
        return origDefineProperty.call(Object, obj, prop, safeDesc);
      } catch (_) {
        return obj;
      }
    }
    return origDefineProperty.call(Object, obj, prop, desc);
  };

  // Ensure standard Mini Program globals exist before app-wxss.js / app-service.js execute.
  global.global = global;
  global.__wxAppData = global.__wxAppData || {};
  global.__wxAppCode__ = global.__wxAppCode__ || {};
  global.__WXML_GLOBAL__ = global.__WXML_GLOBAL__ || {};
  global.__WXML_GLOBAL__.entrys = global.__WXML_GLOBAL__.entrys || {};
  global.__WXML_GLOBAL__.defines = global.__WXML_GLOBAL__.defines || {};
  global.__WXML_GLOBAL__.modules = global.__WXML_GLOBAL__.modules || {};
  global.__WXML_GLOBAL__.ops = global.__WXML_GLOBAL__.ops || [];
  if (!('wxs_nf_init' in global.__WXML_GLOBAL__)) global.__WXML_GLOBAL__.wxs_nf_init = undefined;
  global.__WXML_GLOBAL__.total_ops = global.__WXML_GLOBAL__.total_ops || 0;
  global.__GWX_GLOBAL__ = global.__GWX_GLOBAL__ || {};
  global.__webview_engine_version__ = 0.02;
  global.__vd_version_info__ = global.__vd_version_info__ || { delayedGwx: false };
  global.__convertRpxToVw__ = true;
  global.__transformRpx__ = function (num) {
    var n = Number(num);
    if (!n || isNaN(n)) return 0;
    return Number((n * 100 / 750).toFixed(6));
  };
  global.__rpxRecalculatingFuncs__ = global.__rpxRecalculatingFuncs__ || [];
  global.__wxRoute = '';
  global.__wxRouteBegin = false;
  global.__wxAppCurrentFile__ = '';
  global.__mainPageFrameReady__ = global.__mainPageFrameReady__ || function () {};
  global.__subPageFrameReady__ = global.__subPageFrameReady__ || function () {};
  global.__subPageFrameEndTime__ = global.__subPageFrameEndTime__ || 0;
  var pluginFactories = {};
  var pluginExports = {};
  var pluginLoading = {};
  var domainComponents = {};
  var currentPluginId = '';
  var pluginAliasMap = {};
  var pluginSubPackageMap = {};
  var failedPluginSubPackages = {};
  function registerPluginAliases(map, subRoot) {
    if (!map || typeof map !== 'object') return;
    Object.keys(map).forEach(function (alias) {
      var entry = map[alias];
      if (entry && entry.provider) {
        pluginAliasMap[String(alias)] = String(entry.provider);
        if (subRoot) {
          pluginSubPackageMap[String(alias)] = subRoot;
          pluginSubPackageMap[String(entry.provider)] = subRoot;
        }
      }
    });
  }
  registerPluginAliases(cfg.plugins, '');
  if (Array.isArray(cfg.subPackages)) {
    cfg.subPackages.forEach(function (sp) {
      if (sp && sp.plugins) registerPluginAliases(sp.plugins, normalizePath(sp.root || ''));
    });
  }
  function pluginIdFromUrl(u) {
    var raw = String(u || '')
      .replace(/^plugin-private:\/\//, '')
      .replace(/^plugin:\/\//, '')
      .replace(/^\/+/, '')
      .split('/')[0]
      .trim();
    return pluginAliasMap[raw] || raw;
  }
  function pluginScopedPath(pid, p) {
    var norm = normalizePath(p);
    if (!pid || norm.indexOf('__plugins__/') === 0) return norm;
    return '__plugins__/' + pid + '/' + norm;
  }
  function ensurePluginLoaded(pid) {
    pid = pluginIdFromUrl(pid);
    if (!pid) return {};
    if (Object.prototype.hasOwnProperty.call(pluginExports, pid)) return pluginExports[pid];
    if (pluginLoading[pid]) return pluginExports[pid] || {};
    var factory = pluginFactories[pid];
    if (typeof factory !== 'function') return {};
    pluginLoading[pid] = true;
    var mod = { exports: {} };
    var prevPid = currentPluginId;
    var prevAppFile = global.__wxAppCurrentFile__;
    currentPluginId = pid;
    var pluginDefine = function (p, fn, meta) {
      global.define(pluginScopedPath(pid, p), fn, meta);
    };
    var pluginRequire = function (reqPath) {
      var fromFile = '__plugins__/' + pid + '/index.js';
      var resolved = resolveModulePath(fromFile, reqPath);
      if (!modules[resolved] && typeof reqPath === 'string' && reqPath.indexOf('./') !== 0 && reqPath.indexOf('../') !== 0) {
        var scoped = pluginScopedPath(pid, reqPath);
        if (modules[scoped] || modules[scoped + '.js']) {
          resolved = modules[scoped] ? scoped : (scoped + '.js');
        }
      }
      var prevRoute = global.__wxRoute;
      global.__wxRoute = resolved.replace(/\.js$/, '');
      try {
        return requireFrom('', resolved);
      } finally {
        global.__wxRoute = prevRoute;
      }
    };
    try {
      factory(
        pluginDefine,
        pluginRequire,
        mod,
        mod.exports,
        global,
        global.wx,
        global.App,
        global.Page,
        global.Component,
        global.Behavior,
        global.getApp,
        global.getCurrentPages,
        global.console,
        global.requireMiniProgram || function () { return {}; }
      );
      var out = mod.exports;
      if (typeof out === 'function') {
        try {
          var evaluated = out();
          if (evaluated !== undefined) out = evaluated;
        } catch (evalErr) {
          console.error('MiniProgram plugin thunk eval error:', pid, evalErr);
        }
      }
      pluginExports[pid] = out;
    } catch (e) {
      console.error('MiniProgram plugin init error:', pid, e);
      pluginExports[pid] = mod.exports || {};
    } finally {
      currentPluginId = prevPid;
      global.__wxAppCurrentFile__ = prevAppFile;
      pluginLoading[pid] = false;
    }
    return pluginExports[pid];
  }
  global.definePlugin = function (pluginUrl, fn) {
    var pid = pluginIdFromUrl(pluginUrl);
    if (pid && typeof fn === 'function') {
      pluginFactories[pid] = fn;
    }
  };
  global.requirePlugin = function (pluginUrl, successCb, failCb) {
    var pid = pluginIdFromUrl(pluginUrl);
    var hasAsyncCb = typeof successCb === 'function' || typeof failCb === 'function';
    if (!hasAsyncCb) {
      return ensurePluginLoaded(pid);
    }
    function isPluginReady(id) {
      return !!(id && (Object.prototype.hasOwnProperty.call(pluginExports, id) || typeof pluginFactories[id] === 'function'));
    }
    function finishAsync() {
      if (isPluginReady(pid)) {
        setTimeout(function () {
          try {
            if (typeof successCb === 'function') successCb(ensurePluginLoaded(pid));
          } catch (e) {
            console.error('requirePlugin successCb error:', e);
          }
        }, 0);
      } else {
        setTimeout(function () {
          try {
            if (typeof failCb === 'function') {
              failCb({
                mod: String(pluginUrl || ''),
                errMsg: 'requirePlugin:fail plugin "' + String(pluginUrl || '') + '" is not loaded'
              });
            }
          } catch (e) {
            console.error('requirePlugin failCb error:', e);
          }
        }, 0);
      }
    }
    if (isPluginReady(pid)) {
      finishAsync();
      return undefined;
    }
    var rawAlias = String(pluginUrl || '')
      .replace(/^plugin-private:\/\//, '')
      .replace(/^plugin:\/\//, '')
      .replace(/^\/+/, '')
      .split('/')[0]
      .trim();
    var subRoot = pluginSubPackageMap[rawAlias] || pluginSubPackageMap[pid] || '';
    if (
      subRoot &&
      !loadedSubPackages[subRoot] &&
      !failedPluginSubPackages[subRoot] &&
      global.wx &&
      typeof global.wx.loadSubPackage === 'function'
    ) {
      global.wx.loadSubPackage({
        root: subRoot,
        success: function () {
          if (!isPluginReady(pid)) failedPluginSubPackages[subRoot] = true;
          finishAsync();
        },
        fail: function () {
          failedPluginSubPackages[subRoot] = true;
          finishAsync();
        }
      });
    } else {
      finishAsync();
    }
    return undefined;
  };
  global.requirePlugin.async = function (pluginUrl) {
    return new Promise(function (resolve, reject) {
      global.requirePlugin(pluginUrl, resolve, reject);
    });
  };
  global.publishDomainComponents = function (map) {
    if (!map || typeof map !== 'object') return;
    Object.keys(map).forEach(function (k) {
      domainComponents[String(k)] = String(map[k]);
    });
  };
  global.Reporter = global.Reporter || {
    errorReport: function () {},
    slowReport: function () {},
    thirdErrorReport: function () {},
    reportKeyValue: function () {},
    reportIDKey: function () {}
  };

  // ---- Host Bridge Transport (WKScriptMessageHandler / HTTP / Custom Hook) ----
  var pendingCallbacks = {};
  var nextCbId = 1;
  var STORAGE_PREFIX = 'wx_mp_storage:' + (accountInfo.accountUsername || 'default') + ':' + appId + ':';

  function hasHostBridge() {
    return !!(
      (global.webkit && global.webkit.messageHandlers && global.webkit.messageHandlers.wxMiniProgram) ||
      typeof global.__wxHostInvoke === 'function'
    );
  }

  function sanitizeBridgeParams(val) {
    if (!val || typeof val !== 'object') return {};
    try {
      var json = JSON.stringify(val);
      return json ? JSON.parse(json) : {};
    } catch (_) {
      var out = {};
      Object.keys(val).forEach(function (k) {
        var v = val[k];
        if (typeof v === 'function' || v === undefined) return;
        try {
          out[k] = JSON.parse(JSON.stringify(v));
        } catch (__) {}
      });
      return out;
    }
  }

  function sendToHost(method, params, cb) {
    var cbId = 'cb_' + (nextCbId++);
    if (typeof cb === 'function') {
      pendingCallbacks[cbId] = cb;
    }
    var cleanParams = sanitizeBridgeParams(params);
    var msg = { callbackId: cbId, method: method, params: cleanParams };
    try {
      if (global.webkit && global.webkit.messageHandlers && global.webkit.messageHandlers.wxMiniProgram) {
        global.webkit.messageHandlers.wxMiniProgram.postMessage(msg);
        return;
      }
      if (typeof global.__wxHostInvoke === 'function') {
        global.__wxHostInvoke(msg);
        return;
      }
      if (typeof fetch === 'function' && global.location && (global.location.protocol === 'http:' || global.location.protocol === 'https:')) {
        fetch('/__wx_bridge__', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(msg)
        }).then(function (r) { return r.json(); }).then(function (res) {
          global.__wxBridgeCallback(cbId, !!res.ok, res.result || res.error || {});
        }).catch(function (err) {
          global.__wxBridgeCallback(cbId, false, { errMsg: String(err) });
        });
        return;
      }
    } catch (e) {
      if (cb) {
        delete pendingCallbacks[cbId];
        cb(false, { errMsg: String(e) });
      }
      return;
    }
    // Headless / fallback resolution
    if (cb) {
      delete pendingCallbacks[cbId];
      cb(false, { errMsg: method + ':fail host bridge unavailable' });
    }
  }

  var diagCount = 0;
  var reportingDiagnostic = false;
  function reportDiagnostic(kind, detail) {
    if (reportingDiagnostic || diagCount >= 60) return;
    reportingDiagnostic = true;
    try {
      var msg = '';
      if (detail && typeof detail === 'object') {
        msg = detail.stack || detail.message || detail.errMsg || String(detail);
      } else {
        msg = String(detail || '');
      }
      msg = msg.replace(/\s+/g, ' ').trim();
      if (msg.length > 400) msg = msg.slice(0, 400) + '...';
      if (!msg) return;
      diagCount++;
      sendToHost('diagnosticLog', { kind: String(kind || 'log'), message: msg });
    } catch (_) {
    } finally {
      reportingDiagnostic = false;
    }
  }

  global.__wxBridgeCallback = function (cbId, ok, data) {
    var cb = pendingCallbacks[cbId];
    if (!cb) return;
    delete pendingCallbacks[cbId];
    var parsed = data;
    if (typeof data === 'string') {
      try { parsed = JSON.parse(data); } catch (_) { parsed = { raw: data }; }
    }
    try { cb(!!ok, parsed || {}); } catch (e) { console.error('Bridge callback error:', e); }
  };

  // ---- WeixinJSBridge ----
  var bridgeListeners = {};
  var bridgeSubscriptions = {};
  global.WeixinJSBridge = {
    invoke: function (name, params, cb) {
      sendToHost(name, params, function (ok, res) {
        if (typeof cb === 'function') {
          var out = Object.assign({}, res);
          if (!out.errMsg) out.errMsg = name + (ok ? ':ok' : ':fail');
          cb(out);
        }
      });
    },
    publish: function (event, data, webviewIds) {
      var list = bridgeSubscriptions[event] || [];
      for (var i = 0; i < list.length; i++) {
        try { list[i](data, webviewIds); } catch (e) { console.error(e); }
      }
    },
    subscribe: function (event, cb) {
      bridgeSubscriptions[event] = bridgeSubscriptions[event] || [];
      if (typeof cb === 'function') bridgeSubscriptions[event].push(cb);
    },
    on: function (event, cb) {
      bridgeListeners[event] = bridgeListeners[event] || [];
      if (typeof cb === 'function') bridgeListeners[event].push(cb);
    },
    _handleMessageFromWeixin: function (event, data) {
      var list = bridgeListeners[event] || [];
      for (var i = 0; i < list.length; i++) {
        try { list[i](data); } catch (e) { console.error(e); }
      }
    }
  };

  // ---- WXSS Compiler (`setCssToHead` & `__styleSheetManager2__`) ----
  var injectedCss = {};
  var managedStyles = {};
  var registeredFontFamilies = {};
  var fontScopeCounter = 1;
  var componentScopeCounter = 1;
  var componentScopeMap = {};
  var registeredPhClasses = { 'input-placeholder': true, 'textarea-placeholder': true };
  var appCssClasses = {};
  var wxClassDecls = {};

  function rewriteCssSelectors(selText, scopeAttr) {
    var parts = String(selText || '').split(',');
    var mpTagRe = /(^|[\s,+~>.#\-_a-zA-Z0-9:])(view|text|image|button|scroll-view|swiper|swiper-item|navigator|icon|progress|checkbox|radio|switch|slider|input|textarea|picker|picker-view|picker-view-column|movable-area|movable-view|cover-view|cover-image|rich-text|video|canvas|label|form)(?![a-zA-Z0-9_-])/g;
    var outParts = [];
    for (var i = 0; i < parts.length; i++) {
      var s = parts[i];
      if (scopeAttr) {
        s = s.replace(/:host\(([^)]+)\)/g, function (_, inner) {
          return inner.split(',').map(function (p) { return scopeAttr + p.trim(); }).join(', ');
        });
        s = s.replace(/:host\b/g, scopeAttr);
      }
      s = s.replace(/(^|[}\s,+~>])body\s*>/g, '$1#__wx_page_root__ > wx-page >');
      s = s.replace(/(^|[}\s,+~>])body(?![a-zA-Z0-9_-])/g, '$1#__wx_page_root__ > wx-page');
      s = s.replace(/(^|[}\s,+~>])page\s*>/g, '$1#__wx_page_root__ > wx-page >');
      s = s.replace(/(^|[}\s,+~>])page(?![a-zA-Z0-9_-])/g, '$1#__wx_page_root__ > wx-page');
      s = s.replace(mpTagRe, function (m, pre, tag) {
        if (pre && /[.#\-_a-zA-Z0-9:]/.test(pre)) return m;
        return pre + 'wx-' + tag;
      });
      outParts.push(s);
    }
    return outParts.join(',');
  }

  function processCssBlock(cssText, ownerRoute, scopePrefix, isAppCss, path, scopedFonts, scopedKeyframes, phRules) {
    var out = String(cssText || '');
    // Rewrite protocol-relative URLs (e.g. //at.alicdn.com/...) to https://
    out = out.replace(/url\(\s*(['"]?)\/\//gi, 'url($1https://');
    // Rewrite local relative or root-relative url(...) assets to resolved virtual/host URLs
    out = out.replace(/url\(\s*(['"]?)([^)'"]+)\1\s*\)/gi, function (full, q, rawUrl) {
      var trimmed = String(rawUrl || '').trim();
      if (!trimmed || /^(https?:|data:|blob:|wxapp:|#|\/\/)/i.test(trimmed)) return full;
      var resolved = resolveAssetUrl(trimmed, ownerRoute);
      return 'url(' + (q || '"') + resolved + (q || '"') + ')';
    });

    // Convert literal rpx units in string segments
    out = out.replace(/(^|[^a-zA-Z0-9_-])(-?\d+(?:\.\d+)?)rpx(?![a-zA-Z0-9_-])/gi, function (_, pre, n) {
      return pre + rpxToCss(Number(n));
    });

    var scopeAttr = scopePrefix ? ('[data-wx-scope="' + scopePrefix.replace(/--$/, '') + '"]') : '';

    out = out.replace(/@font-face\s*\{[^}]*\}/gi, function (block) {
      var fm = block.match(/font-family\s*:\s*(['"]?)([^'";}]+)\1/i);
      if (!fm) return block;
      var fam = fm[2].trim();
      var lower = fam.toLowerCase();
      var srcSig = normalizeFontSrcSig(block);
      var prev = registeredFontFamilies[lower];
      if (prev && prev.srcSig === srcSig) {
        return block;
      }
      if (!isAppCss && prev && prev.path !== path) {
        var scoped = scopedFonts[lower];
        if (!scoped) {
          scoped = fam + '__wx' + (fontScopeCounter++);
          scopedFonts[lower] = scoped;
        }
        return block.replace(/(font-family\s*:\s*)(['"]?)([^'";}]+)\2/i, '$1$2' + scoped + '$2');
      }
      if (!prev) {
        registeredFontFamilies[lower] = { path: path, srcSig: srcSig };
      }
      return block;
    });

    if (scopePrefix) {
      out.replace(/@(?:-webkit-)?keyframes\s+([A-Za-z0-9_-]+)/gi, function (_, kfName) {
        if (kfName.indexOf(scopePrefix) === 0) {
          var origName = kfName.slice(scopePrefix.length);
          if (origName) scopedKeyframes[origName] = kfName;
        }
      });
    }

    // Recursively process nested at-rule blocks (@media, @supports) and rewrite selectors on leaf rules
    var res = '';
    var idx = 0;
    var len = out.length;
    while (idx < len) {
      var openIdx = -1;
      var semiIdx = -1;
      var scan = idx;
      var quote = '';
      var startsWithAt = false;
      var seenNonWs = false;
      while (scan < len) {
        var sc = out.charAt(scan);
        if (quote) {
          if (sc === '\\') { scan += 2; continue; }
          if (sc === quote) quote = '';
          scan++;
          continue;
        }
        if (sc === '/' && out.charAt(scan + 1) === '*') {
          var cEnd = out.indexOf('*/', scan + 2);
          scan = cEnd >= 0 ? cEnd + 2 : len;
          continue;
        }
        if (sc === '"' || sc === '\'') {
          if (!seenNonWs) seenNonWs = true;
          quote = sc;
          scan++;
          continue;
        }
        if (!seenNonWs && !/\s/.test(sc)) {
          seenNonWs = true;
          if (sc === '@') startsWithAt = true;
        }
        if (startsWithAt && sc === ';') {
          semiIdx = scan;
          break;
        }
        if (sc === '{') {
          openIdx = scan;
          break;
        }
        scan++;
      }
      if (semiIdx >= 0) {
        res += out.slice(idx, semiIdx + 1);
        idx = semiIdx + 1;
        continue;
      }
      if (openIdx < 0) {
        res += out.slice(idx);
        break;
      }
      var header = out.slice(idx, openIdx);
      var depth = 1;
      var pos = openIdx + 1;
      var bodyQuote = '';
      while (pos < len && depth > 0) {
        var ch = out.charAt(pos);
        if (bodyQuote) {
          if (ch === '\\') { pos += 2; continue; }
          if (ch === bodyQuote) bodyQuote = '';
          pos++;
          continue;
        }
        if (ch === '/' && out.charAt(pos + 1) === '*') {
          var endC = out.indexOf('*/', pos + 2);
          pos = endC >= 0 ? endC + 2 : len;
          continue;
        }
        if (ch === '"' || ch === '\'') {
          bodyQuote = ch;
          pos++;
          continue;
        }
        if (ch === '{') depth++;
        else if (ch === '}') depth--;
        pos++;
      }
      var body = out.slice(openIdx + 1, depth === 0 ? pos - 1 : pos);
      var trimmedHeader = header.trim();
      if (/^@(?:media|supports|document|layer)\b/i.test(trimmedHeader)) {
        res += header + '{' + processCssBlock(body, ownerRoute, scopePrefix, isAppCss, path, scopedFonts, scopedKeyframes, phRules) + '}';
      } else if (/^@/.test(trimmedHeader)) {
        res += header + '{' + body + '}';
      } else {
        var rewrittenSel = rewriteCssSelectors(header, scopeAttr);
        var rewrittenBody = body;
        if (scopePrefix && Object.keys(scopedKeyframes).length) {
          rewrittenBody = rewrittenBody.replace(/(animation(?:-name)?\s*:\s*)([^;}]+)/gi, function (_, prop, val) {
            var newVal = val.replace(/\b([A-Za-z_-][A-Za-z0-9_-]*)\b/g, function (tok) {
              return scopedKeyframes[tok] || tok;
            });
            return prop + newVal;
          });
        }
        res += rewrittenSel + '{' + rewrittenBody + '}';
        var parts = rewrittenSel.split(',');
        for (var pi = 0; pi < parts.length; pi++) {
          var s = parts[pi].trim();
          var m = s.match(/^\.([A-Za-z0-9_-]+)$/);
          if (m) {
            if (isAppCss) appCssClasses[m[1]] = true;
            wxClassDecls[m[1]] = rewrittenBody;
          }
          var pm = s.indexOf('::placeholder') < 0 ? s.match(/^(.*)\.([A-Za-z0-9_-]+)$/) : null;
          if (pm && (registeredPhClasses[pm[2]] || /placeholder/i.test(pm[2]))) {
            var phPrefix = pm[1];
            var phCls = pm[2];
            if (!phPrefix) {
              phRules.push('[data-wx-ph-cls~="' + phCls + '"]::placeholder{' + rewrittenBody + '}');
            } else if (/[\s>+~]$/.test(phPrefix)) {
              phRules.push(phPrefix + '[data-wx-ph-cls~="' + phCls + '"]::placeholder{' + rewrittenBody + '}');
            } else {
              phRules.push(phPrefix + '[data-wx-ph-cls~="' + phCls + '"]::placeholder,' + phPrefix + ' [data-wx-ph-cls~="' + phCls + '"]::placeholder{' + rewrittenBody + '}');
            }
          }
        }
      }
      idx = pos;
    }
    return res;
  }

  function cssRouteFromPath(path) {
    return normalizeRoute(String(path || '').replace(/\.wxss$/i, ''));
  }

  function isPageStylesheet(route) {
    if (!route || route === 'app') return false;
    var pages = Array.isArray(cfg.pages) ? cfg.pages : [];
    for (var i = 0; i < pages.length; i++) {
      if (normalizeRoute(pages[i]) === route) return true;
    }
    if (cfg.page && (cfg.page[route] || cfg.page[route + '.html'])) return true;
    var subs = cfg.subPackages || cfg.subpackages || [];
    for (var j = 0; j < subs.length; j++) {
      var root = normalizePath((subs[j] && subs[j].root) || '');
      var subPages = (subs[j] && Array.isArray(subs[j].pages)) ? subs[j].pages : [];
      for (var k = 0; k < subPages.length; k++) {
        if (normalizeRoute((root ? root + '/' : '') + subPages[k]) === route) return true;
      }
    }
    return false;
  }

  function normalizeFontSrcSig(block) {
    var m = block.match(/src\s*:([^;}]+)/i);
    if (!m) return '';
    return m[1].replace(/\s+/g, '').slice(0, 180);
  }

  function processCssText(path, cssText, scopePrefix) {
    var ownerRoute = cssRouteFromPath(path);
    var isAppCss = /(?:^|\/)app\.wxss$/i.test(String(path || ''));
    var scopedFonts = {};
    var scopedKeyframes = {};
    var phRules = [];
    var out = processCssBlock(cssText, ownerRoute, scopePrefix, isAppCss, path, scopedFonts, scopedKeyframes, phRules);

    Object.keys(scopedFonts).forEach(function (lower) {
      var scoped = scopedFonts[lower];
      var escaped = lower.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      var declRe = new RegExp('(font-family\\s*:\\s*)([\'"]?)' + escaped + '\\2', 'gi');
      out = out.replace(declRe, '$1$2' + scoped + '$2');
    });

    if (phRules.length) out += '\n' + phRules.join('\n');

    return out;
  }

  function applyManagedStyle(key, path, cssText, scopePrefix) {
    var cleanPath = String(path || key || '');
    var route = cssRouteFromPath(cleanPath);
    var processed = processCssText(cleanPath, cssText, scopePrefix);
    var entry = managedStyles[key];
    if (!entry) {
      if (typeof document === 'undefined' || !document.head) return;
      var style = document.createElement('style');
      style.setAttribute('data-wxss', cleanPath);
      if (route) style.setAttribute('data-wxss-route', route);
      var isPage = isPageStylesheet(route);
      var isApp = route === 'app';
      if (isPage) style.setAttribute('data-wxss-page', 'true');
      if (isApp && document.head.querySelector && document.head.insertBefore) {
        var firstNonApp = document.head.querySelector('style[data-wxss]:not([data-wxss-route="app"])');
        if (firstNonApp) document.head.insertBefore(style, firstNonApp);
        else document.head.appendChild(style);
      } else {
        document.head.appendChild(style);
      }
      entry = { el: style, path: cleanPath, route: route, isPage: isPage, isApp: isApp };
      managedStyles[key] = entry;
    }
    entry.el.textContent = processed;
  }

  function syncActivePageStyles(activeRoute) {
    var norm = normalizeRoute(activeRoute);
    Object.keys(managedStyles).forEach(function (k) {
      var entry = managedStyles[k];
      if (entry && entry.isPage && entry.el) {
        entry.el.disabled = entry.route !== norm;
      }
    });
  }

  global.__styleSheetManager2__ = {
    addItem: function (key, path) {
      var cleanPath = String(path || key || '');
      if (!managedStyles[key] && typeof document !== 'undefined' && document.head) {
        var style = document.createElement('style');
        var route = cssRouteFromPath(cleanPath);
        var isPage = isPageStylesheet(route);
        var isApp = route === 'app';
        style.setAttribute('data-wxss', cleanPath);
        if (route) style.setAttribute('data-wxss-route', route);
        if (isPage) style.setAttribute('data-wxss-page', 'true');
        if (isApp && document.head.querySelector && document.head.insertBefore) {
          var firstNonApp = document.head.querySelector('style[data-wxss]:not([data-wxss-route="app"])');
          if (firstNonApp) document.head.insertBefore(style, firstNonApp);
          else document.head.appendChild(style);
        } else {
          document.head.appendChild(style);
        }
        managedStyles[key] = { el: style, path: cleanPath, route: route, isPage: isPage, isApp: isApp };
      }
    },
    setCss: function (key, css) {
      var entry = managedStyles[key];
      var path = entry ? entry.path : key;
      var colon = String(key).lastIndexOf(':');
      var suffix = colon >= 0 ? String(key).slice(colon + 1) : '';
      applyManagedStyle(key, path, css, suffix);
    }
  };

  function rpxToCss(num) {
    var n = Number(num);
    if (!n || isNaN(n)) return '0px';
    return Number((n * 100 / 750).toFixed(6)) + 'vw';
  }
  function compileCssArray(arr, suffix) {
    if (!Array.isArray(arr)) return String(arr || '');
    var out = '';
    for (var i = 0; i < arr.length; i++) {
      var part = arr[i];
      if (typeof part === 'string') {
        out += part;
      } else if (Array.isArray(part)) {
        var op = part[0];
        if (op === 0) {
          out += rpxToCss(Number(part[1] || 0));
        } else if (op === 1) {
          out += (suffix || '');
        } else if (op === 2 && part[1]) {
          // @import reference
          var rawImp = String(part[1]);
          var imp = normalizeRoute(rawImp);
          var commonMap = global.__COMMON_STYLESHEETS__;
          var commonEntry = commonMap && (commonMap[rawImp] || commonMap['./' + imp] || commonMap[imp]);
          if (Array.isArray(commonEntry)) {
            out += compileCssArray(commonEntry, suffix);
          } else {
            var fn = global.__wxAppCode__[imp + '.wxss'] || global.__wxAppCode__[imp];
            if (typeof fn === 'function') fn(suffix);
          }
        }
      }
    }
    return out;
  }

  global.setCssToHead = function (arr, _unused, info) {
    var path = (info && info.path) ? String(info.path) : ('anon_' + Object.keys(injectedCss).length);
    return function (suffix) {
      var sfx = typeof suffix === 'string' ? suffix : '';
      var cacheKey = path + ':' + sfx;
      if (injectedCss[cacheKey]) return;
      injectedCss[cacheKey] = true;
      var cssText = compileCssArray(arr, sfx);
      applyManagedStyle(cacheKey, path, cssText, sfx);
    };
  };

  global.__insertRootCompCss__ = function (route) {
    var norm = normalizeRoute(route);
    var fn = global.__wxAppCode__[norm + '.wxss'];
    if (typeof fn === 'function') fn();
  };

  // ---- CommonJS Module Loader (`define` / `require`) ----
  var modules = {};
  function normalizePath(p) {
    var parts = String(p || '').split('/');
    var stack = [];
    for (var i = 0; i < parts.length; i++) {
      var seg = parts[i];
      if (!seg || seg === '.') continue;
      if (seg === '..') { if (stack.length) stack.pop(); }
      else stack.push(seg);
    }
    return stack.join('/');
  }
  function normalizeRoute(r) {
    return normalizePath(String(r || '').split('?')[0].replace(/\.html?$/i, ''));
  }
  function resolveModulePath(fromFile, reqPath) {
    var target = String(reqPath || '');
    var candidates = [];
    if (target.startsWith('./') || target.startsWith('../')) {
      var dir = fromFile && fromFile.indexOf('/') >= 0 ? fromFile.slice(0, fromFile.lastIndexOf('/')) : '';
      candidates.push(normalizePath((dir ? dir + '/' : '') + target));
    } else {
      var norm = normalizePath(target);
      var plugPid = '';
      if (fromFile && fromFile.indexOf('__plugins__/') === 0) {
        plugPid = fromFile.split('/')[1] || '';
      } else if (currentPluginId) {
        plugPid = currentPluginId;
      }
      if (plugPid) {
        candidates.push('__plugins__/' + plugPid + '/' + norm);
        if (!norm.startsWith('miniprogram_npm/')) {
          candidates.push('__plugins__/' + plugPid + '/miniprogram_npm/' + norm);
        }
      }
      candidates.push(norm);
      if (!norm.startsWith('miniprogram_npm/')) {
        if (fromFile && fromFile.indexOf('/') >= 0) {
          var searchDir = fromFile.slice(0, fromFile.lastIndexOf('/'));
          while (searchDir) {
            candidates.push(searchDir + '/miniprogram_npm/' + norm);
            var slashPos = searchDir.lastIndexOf('/');
            searchDir = slashPos >= 0 ? searchDir.slice(0, slashPos) : '';
          }
        }
        candidates.push('miniprogram_npm/' + norm);
      }
    }
    for (var i = 0; i < candidates.length; i++) {
      var c = candidates[i];
      if (modules[c]) return c;
      if (modules[c + '.js']) return c + '.js';
      if (modules[c + '/index.js']) return c + '/index.js';
    }
    return candidates[0];
  }

  global.define = function (path, factory, meta) {
    var norm = normalizePath(path);
    modules[norm] = { factory: factory, meta: meta || null, loaded: false, exports: {} };
  };

  function requireFrom(fromFile, reqPath) {
    var resolved = resolveModulePath(fromFile, reqPath);
    var mod = modules[resolved];
    if (!mod) {
      console.warn('MiniProgram module not found:', reqPath, 'from', fromFile);
      return {};
    }
    if (!mod.loaded) {
      mod.loaded = true;
      var localRequire = function (p) { return requireFrom(resolved, p); };
      localRequire.async = function (p) { return global.require.async(p, resolved); };
      var moduleObj = { exports: mod.exports };
      var prevFile = global.__wxAppCurrentFile__;
      var prevRoute = global.__wxRoute;
      global.__wxAppCurrentFile__ = resolved;
      if (mod.meta && (mod.meta.isPage || mod.meta.isComponent)) {
        global.__wxRoute = normalizeRoute(resolved.replace(/\.js$/, ''));
      }
      try {
        mod.factory(
          localRequire, moduleObj, moduleObj.exports,
          undefined, undefined, undefined, undefined, undefined,
          undefined, undefined, undefined, undefined, undefined,
          undefined, undefined, undefined, undefined, undefined,
          global.Reporter, undefined, undefined
        );
      } finally {
        global.__wxAppCurrentFile__ = prevFile;
        global.__wxRoute = prevRoute;
      }
      mod.exports = moduleObj.exports;
    }
    return mod.exports;
  }
  // ---- View-Layer `$gwx` & `__WXML_GLOBAL__` / `__GWX_GLOBAL__` Snapshot Isolation ----
  var viewGwxFns = {};
  var viewWxmlMap = {};
  var resolveWxmlMissCache = {};
  var viewWxmlGlobal = null;
  var serviceWxmlGlobal = null;
  var viewGwxGlobal = null;
  var serviceGwxGlobal = null;
  var viewCtxDepth = 0;
  var savedServiceGwxStack = [];
  var savedPrevWxmlGlobal = null;
  var savedPrevGwxGlobal = null;

  function captureWxmlEntry(targetMap, key, entry) {
    if (typeof entry === 'function') {
      targetMap[key] = entry;
      return;
    }
    if (Array.isArray(entry) && typeof entry[0] === 'function') {
      try {
        var resolved = entry[0](entry[1] || ('./' + key));
        if (typeof resolved === 'function') targetMap[key] = resolved;
      } catch (_) {}
    }
  }

  function enterViewWxmlContext() {
    if (viewCtxDepth === 0) {
      savedPrevWxmlGlobal = global.__WXML_GLOBAL__;
      savedPrevGwxGlobal = global.__GWX_GLOBAL__;
      var savedGwx = {};
      Object.keys(viewGwxFns).forEach(function (k) {
        if (Object.prototype.hasOwnProperty.call(global, k)) savedGwx[k] = global[k];
        global[k] = viewGwxFns[k];
      });
      savedServiceGwxStack.push(savedGwx);
      if (viewWxmlGlobal) global.__WXML_GLOBAL__ = viewWxmlGlobal;
      if (viewGwxGlobal) global.__GWX_GLOBAL__ = viewGwxGlobal;
    }
    viewCtxDepth++;
  }

  function leaveViewWxmlContext() {
    if (viewCtxDepth <= 0) return;
    viewCtxDepth--;
    if (viewCtxDepth === 0) {
      var savedGwx = savedServiceGwxStack.pop() || {};
      Object.keys(savedGwx).forEach(function (k) {
        global[k] = savedGwx[k];
      });
      global.__WXML_GLOBAL__ = savedPrevWxmlGlobal;
      global.__GWX_GLOBAL__ = savedPrevGwxGlobal;
      savedPrevWxmlGlobal = null;
      savedPrevGwxGlobal = null;
    }
  }

  function withViewWxmlContext(fn) {
    if (!viewWxmlGlobal && !viewGwxGlobal) return fn();
    enterViewWxmlContext();
    try {
      return fn();
    } finally {
      leaveViewWxmlContext();
    }
  }

  function captureViewWxmlGlobals() {
    Object.keys(global).forEach(function (k) {
      if (/^\$gwx/.test(k) && typeof global[k] === 'function') {
        viewGwxFns[k] = global[k];
      }
    });
    Object.keys(global.__wxAppCode__ || {}).forEach(function (k) {
      if (/\.wxml$/i.test(k)) {
        captureWxmlEntry(viewWxmlMap, k, global.__wxAppCode__[k]);
      }
    });
  }

  global.__wxSnapshotViewGwx__ = function () {
    captureViewWxmlGlobals();
    resolveWxmlMissCache = {};
    viewWxmlGlobal = global.__WXML_GLOBAL__;
    viewGwxGlobal = global.__GWX_GLOBAL__;
    serviceWxmlGlobal = {
      entrys: {},
      defines: {},
      modules: {},
      ops: [],
      wxs_nf_init: undefined,
      total_ops: 0
    };
    serviceGwxGlobal = {};
    global.__WXML_GLOBAL__ = serviceWxmlGlobal;
    global.__GWX_GLOBAL__ = serviceGwxGlobal;
  };

  function wrapViewWxmlFn(fn) {
    if (typeof fn !== 'function') return fn;
    return function (data, env, dd) {
      return withViewWxmlContext(function () {
        return fn(data, env, dd);
      });
    };
  }

  global.require = function (reqPath) {
    try {
      return requireFrom(global.__wxAppCurrentFile__ || '', reqPath);
    } catch (e) {
      console.error('MiniProgram top-level require error:', reqPath, e);
      reportDiagnostic('require', reqPath + ': ' + (e && (e.stack || e.message) || e));
      return {};
    }
  };
  global.require.async = function (reqPath, fromFile) {
    var base = fromFile || global.__wxAppCurrentFile__ || '';
    var resolved = resolveModulePath(base, reqPath);
    if (modules[resolved]) {
      return Promise.resolve(requireFrom(base, reqPath));
    }
    var subRoot = findUnloadedSubPackageRoot(resolved.replace(/\.js$/, ''));
    if (subRoot && global.wx && typeof global.wx.loadSubPackage === 'function') {
      return global.wx.loadSubPackage({ root: subRoot }).then(function () {
        return requireFrom(base, reqPath);
      });
    }
    return Promise.resolve(requireFrom(base, reqPath));
  };

  // ---- App / Page / Component / Behavior Registry ----
  var appInstance = null;
  var appDef = null;
  var pageDefs = {};
  var componentDefs = {};
  var pageStack = [];
  var tabPageCache = {};
  var currentTheme = (typeof global.__wxSystemTheme === 'string' && global.__wxSystemTheme) || 'light';
  var appListeners = {
    appShow: [],
    appHide: [],
    appRoute: [],
    error: [],
    unhandledRejection: [],
    pageNotFound: [],
    themeChange: [],
    windowResize: [],
    networkStatusChange: [],
    keyboardHeightChange: [],
    memoryWarning: [],
    userCaptureScreen: []
  };
  function addAppListener(key, cb) {
    if (typeof cb === 'function' && appListeners[key] && appListeners[key].indexOf(cb) < 0) {
      appListeners[key].push(cb);
    }
  }
  function removeAppListener(key, cb) {
    var list = appListeners[key];
    if (!list) return;
    if (!cb) { list.length = 0; return; }
    var idx = list.indexOf(cb);
    if (idx >= 0) list.splice(idx, 1);
  }
  function emitAppListeners(key, payload) {
    var list = (appListeners[key] || []).slice();
    for (var i = 0; i < list.length; i++) {
      try { list[i](payload); } catch (e) { console.error('App listener error (' + key + '):', e); }
    }
  }

  global.Behavior = function (def) { return def || {}; };

  global.App = function (def) {
    appDef = def || {};
    appInstance = Object.assign({}, appDef);
    if (typeof appInstance.onLaunch === 'function') {
      try { appInstance.onLaunch(makeLaunchOptions()); } catch (e) { console.error('App.onLaunch error:', e); }
    }
    if (typeof appInstance.onShow === 'function') {
      try { appInstance.onShow(makeLaunchOptions()); } catch (e) { console.error('App.onShow error:', e); }
    }
  };
  global.getApp = function (opts) {
    if (appInstance) return appInstance;
    if (opts && opts.allowDefault) return {};
    return undefined;
  };

  function mergePageDef(rawDef) {
    var def = applyDefinitionFilters(rawDef || {});
    if (!Array.isArray(def.behaviors) || !def.behaviors.length) {
      return def;
    }
    var merged = mergeComponentDef(def);
    var out = Object.assign({}, def);
    var mergedData = Object.assign({}, merged.data || {});
    if (merged.properties) {
      Object.keys(merged.properties).forEach(function (k) {
        var p = merged.properties[k];
        if (p && typeof p === 'object' && 'value' in p && !(k in mergedData)) {
          mergedData[k] = p.value;
        }
      });
    }
    if (def.data && typeof def.data === 'object') {
      Object.assign(mergedData, def.data);
    }
    out.data = mergedData;
    if (merged.methods) {
      Object.keys(merged.methods).forEach(function (m) {
        if (typeof merged.methods[m] === 'function' && typeof out[m] !== 'function') {
          out[m] = merged.methods[m];
        }
      });
    }
    ['onLoad', 'onShow', 'onReady', 'onHide', 'onUnload'].forEach(function (hk) {
      var behFns = [];
      def.behaviors.forEach(function (b) {
        if (b && typeof b === 'object' && typeof b[hk] === 'function') behFns.push(b[hk]);
      });
      if (behFns.length) {
        var ownFn = typeof def[hk] === 'function' ? def[hk] : null;
        out[hk] = function () {
          var args = arguments;
          for (var i = 0; i < behFns.length; i++) behFns[i].apply(this, args);
          if (ownFn) return ownFn.apply(this, args);
        };
      }
    });
    out.__mergedDef = merged;
    out.__lifetimes = merged.__lifetimes;
    return out;
  }

  global.Page = function (def) {
    var route = normalizeRoute(global.__wxRoute || global.__wxAppCurrentFile__ || '');
    if (route) {
      pageDefs[route] = mergePageDef(def || {});
    }
  };

  function applyDefinitionFilters(def) {
    if (!def || typeof def !== 'object' || def.__definitionFiltered) return def;
    def.__definitionFiltered = true;
    var filters = [];
    function collect(node) {
      if (!node || typeof node !== 'object') return;
      if (Array.isArray(node.behaviors)) {
        node.behaviors.forEach(function (b) {
          if (b && typeof b === 'object') collect(b);
        });
      }
      if (typeof node.definitionFilter === 'function') {
        filters.push(node.definitionFilter);
      }
    }
    collect(def);
    for (var i = 0; i < filters.length; i++) {
      try {
        filters[i](def, filters.slice(0, i));
      } catch (e) {
        console.warn('Behavior definitionFilter error:', e);
      }
    }
    return def;
  }

  global.Component = function (def) {
    var route = normalizeRoute(global.__wxRoute || global.__wxAppCurrentFile__ || '');
    if (route) {
      def = applyDefinitionFilters(def || {});
      componentDefs[route] = def;
      // In WeChat, pages can also be defined with `Component({ methods: { onLoad... } })`.
      if (!pageDefs[route]) {
        var mergedComp = mergeComponentDef(def);
        var methods = mergedComp.methods || {};
        var pageCompat = Object.assign({}, mergedComp, methods);
        pageCompat.data = Object.assign({}, mergedComp.data || {});
        if (mergedComp.properties) {
          Object.keys(mergedComp.properties).forEach(function (k) {
            if (!(k in pageCompat.data)) {
              pageCompat.data[k] = defaultPropValue(mergedComp.properties[k]);
            }
          });
        }
        pageCompat.__mergedDef = mergedComp;
        pageDefs[route] = pageCompat;
      }
    }
  };

  global.getCurrentPages = function () {
    return pageStack.slice();
  };

  // ---- Deep Path Setter (`setData`) ----
  function parseDataPath(path) {
    var tokens = [];
    var re = /([^.\[\]]+)|\[(\d+)\]/g;
    var m;
    while ((m = re.exec(path)) !== null) {
      tokens.push(m[1] !== undefined ? m[1] : Number(m[2]));
    }
    return tokens;
  }
  function setByPath(obj, path, val) {
    setByPathAndCheckChanged(obj, path, val);
  }
  function setByPathAndCheckChanged(obj, path, val) {
    var tokens = parseDataPath(path);
    if (!tokens.length) return false;
    var cur = obj;
    var existed = true;
    for (var i = 0; i < tokens.length - 1; i++) {
      var k = tokens[i];
      var next = tokens[i + 1];
      if (cur[k] === undefined || cur[k] === null || typeof cur[k] !== 'object') {
        cur[k] = typeof next === 'number' ? [] : {};
        existed = false;
      }
      cur = cur[k];
    }
    var last = tokens[tokens.length - 1];
    var isPrimitive = (val === null || typeof val !== 'object');
    if (existed && isPrimitive && Object.prototype.hasOwnProperty.call(cur, last)) {
      var prev = cur[last];
      if (prev === val || (typeof prev === 'number' && typeof val === 'number' && isNaN(prev) && isNaN(val))) {
        cur[last] = val;
        return false;
      }
    }
    cur[last] = val;
    return true;
  }
  function getByPath(obj, path) {
    if (!obj || typeof obj !== 'object') return undefined;
    if (path in obj) return obj[path];
    var tokens = parseDataPath(path);
    var cur = obj;
    for (var i = 0; i < tokens.length; i++) {
      if (cur === null || cur === undefined) return undefined;
      cur = cur[tokens[i]];
    }
    return cur;
  }

  // ---- VDOM (`$gwx`) -> Real DOM Renderer ----
  function resolveAssetUrl(src, ownerRoute) {
    if (!src || typeof src !== 'string') return '';
    if (src.startsWith('//')) return 'https:' + src;
    if (/^(https?:|data:|blob:|wxapp:)/i.test(src)) return src;
    var clean;
    if (!src.startsWith('/') && ownerRoute && ownerRoute.indexOf('/') >= 0) {
      var dir = ownerRoute.slice(0, ownerRoute.lastIndexOf('/'));
      clean = normalizePath((dir ? dir + '/' : '') + src);
    } else {
      clean = normalizePath(src);
    }
    if (global.location && global.location.protocol === 'wxapp:') {
      return 'wxapp://' + appId + '/' + clean;
    }
    return '/' + clean;
  }

  function maybeProxyRemoteGifUrl(url) {
    if (!url || typeof url !== 'string') return url;
    if (!global.location || global.location.protocol !== 'wxapp:') return url;
    if (!/^https?:\/\/[^?#]+\.gif(?:[?#].*)?$/i.test(url)) return url;
    return 'wxapp://' + appId + '/__wx_gif_proxy__?url=' + encodeURIComponent(url);
  }

  function formatDatasetKey(attrName) {
    var raw = attrName.slice(5);
    return raw.replace(/-([a-z])/g, function (_, c) { return c.toUpperCase(); });
  }

  function extractDataset(attrs) {
    var ds = {};
    if (!attrs) return ds;
    Object.keys(attrs).forEach(function (k) {
      if (k.toLowerCase().startsWith('data-')) {
        ds[formatDatasetKey(k.toLowerCase())] = attrs[k];
      }
    });
    return ds;
  }

  var EVENT_MAP = {
    tap: 'click',
    longpress: 'contextmenu',
    input: 'input',
    change: 'change',
    confirm: 'keydown',
    focus: 'focus',
    blur: 'blur',
    submit: 'submit',
    scroll: 'scroll',
    load: 'load',
    error: 'error',
    touchstart: 'touchstart',
    touchmove: 'touchmove',
    touchend: 'touchend'
  };

  function resolveWxmlFn(route) {
    var norm = normalizeRoute(route);
    var keys = [norm + '.wxml', './' + norm + '.wxml', '/' + norm + '.wxml'];
    var gwxCandidates = ['./' + norm + '.wxml'];
    if (norm.indexOf('__plugins__/') === 0) {
      var parts = norm.split('/');
      if (parts.length >= 3) {
        var inner = parts.slice(2).join('/');
        keys.push(inner + '.wxml', './' + inner + '.wxml', '/' + inner + '.wxml');
        gwxCandidates.push('./' + inner + '.wxml');
      }
    }
    var gwxPath = gwxCandidates[0];

    // 1. Prefer snapshotted view-layer WXML templates & generators
    for (var vi = 0; vi < keys.length; vi++) {
      if (typeof viewWxmlMap[keys[vi]] === 'function') {
        return wrapViewWxmlFn(viewWxmlMap[keys[vi]]);
      }
    }
    if (resolveWxmlMissCache[norm]) return null;
    var viewKeys = Object.keys(viewGwxFns);
    if (viewKeys.length > 0) {
      var foundViewFn = withViewWxmlContext(function () {
        for (var vj = 0; vj < viewKeys.length; vj++) {
          var vGen = viewGwxFns[viewKeys[vj]];
          if (typeof vGen === 'function') {
            for (var gi = 0; gi < gwxCandidates.length; gi++) {
              try {
                var vFn = vGen(gwxCandidates[gi]);
                if (typeof vFn === 'function') {
                  viewWxmlMap[keys[0]] = vFn;
                  return vFn;
                }
              } catch (_) {}
            }
          }
        }
        return null;
      });
      if (typeof foundViewFn === 'function') return wrapViewWxmlFn(foundViewFn);
    }

    if (viewWxmlGlobal && findUnloadedSubPackageRoot(norm)) {
      resolveWxmlMissCache[norm] = true;
      return null;
    }

    // 2. Fallback to current __wxAppCode__ and global $gwx*
    for (var i = 0; i < keys.length; i++) {
      var entry = global.__wxAppCode__[keys[i]];
      if (typeof entry === 'function') return entry;
      if (Array.isArray(entry) && typeof entry[0] === 'function') {
        var resolved = entry[0](entry[1] || gwxPath);
        if (typeof resolved === 'function') {
          global.__wxAppCode__[keys[0]] = resolved;
          return resolved;
        }
      }
    }
    if (typeof global.$gwx === 'function') {
      var fn = global.$gwx(gwxPath);
      if (typeof fn === 'function') return fn;
    }
    var gKeys = Object.keys(global);
    for (var j = 0; j < gKeys.length; j++) {
      if (/^\$gwx/.test(gKeys[j]) && typeof global[gKeys[j]] === 'function') {
        try {
          var subFn = global[gKeys[j]](gwxPath);
          if (typeof subFn === 'function') {
            global.__wxAppCode__[keys[0]] = subFn;
            return subFn;
          }
        } catch (_) {}
      }
    }
    if (viewWxmlGlobal) resolveWxmlMissCache[norm] = true;
    return null;
  }

  function injectRouteWxss(route, scopePrefix) {
    var norm = normalizeRoute(route);
    var sfx = typeof scopePrefix === 'string' ? scopePrefix : '';
    var candidates = [
      norm + '.wxss',
      './' + norm + '.wxss',
      '/' + norm + '.wxss'
    ];
    if (norm.indexOf('__plugins__/') === 0) {
      var parts = norm.split('/');
      if (parts.length >= 3) {
        var inner = parts.slice(2).join('/');
        candidates.push(inner + '.wxss', './' + inner + '.wxss', '/' + inner + '.wxss');
      }
    }
    for (var i = 0; i < candidates.length; i++) {
      var fn = global.__wxAppCode__[candidates[i]];
      if (typeof fn === 'function') {
        try { fn(sfx); } catch (e) { console.warn('wxss error:', candidates[i], e); }
      }
    }
  }

  function getComponentStyleIsolation(compRoute, def) {
    var opts = (def && def.options) || {};
    var codeJson = global.__wxAppCode__[compRoute + '.json'] || global.__wxAppCode__['./' + compRoute + '.json'];
    if (!codeJson && compRoute && compRoute.indexOf('__plugins__/') === 0) {
      var parts = compRoute.split('/');
      if (parts.length >= 3) {
        var inner = parts.slice(2).join('/');
        codeJson = global.__wxAppCode__[inner + '.json'] || global.__wxAppCode__['./' + inner + '.json'];
      }
    }
    codeJson = codeJson || {};
    var iso = opts.styleIsolation || codeJson.styleIsolation;
    if (iso) return String(iso);
    if (opts.addGlobalClass) return 'apply-shared';
    return 'isolated';
  }

  function getComponentScopePrefix(compRoute, isolation) {
    if (isolation === 'shared' || isolation === 'page-shared') return '';
    if (!componentScopeMap[compRoute]) {
      componentScopeMap[compRoute] = 'wx_c' + (componentScopeCounter++) + '--';
    }
    return componentScopeMap[compRoute];
  }

  function getUsingComponents(route) {
    var norm = normalizeRoute(route);
    var out = {};
    var globalUC = (cfg.global && cfg.global.usingComponents) || {};
    Object.keys(globalUC).forEach(function (k) { out[k] = globalUC[k]; });
    var pageEntry = (cfg.page && (cfg.page[norm + '.html'] || cfg.page[norm])) || {};
    var pageUC = pageEntry.usingComponents || {};
    Object.keys(pageUC).forEach(function (k) { out[k] = pageUC[k]; });
    var codeJson = global.__wxAppCode__[norm + '.json'] || global.__wxAppCode__['./' + norm + '.json'];
    if (codeJson && codeJson.usingComponents) {
      Object.keys(codeJson.usingComponents).forEach(function (k) { out[k] = codeJson.usingComponents[k]; });
    }
    return out;
  }

  function resolveCompRoute(ownerRoute, refPath) {
    var p = String(refPath || '');
    if (p.indexOf('plugin://') === 0 || p.indexOf('plugin-private://') === 0) {
      var scheme = p.indexOf('plugin-private://') === 0 ? 'plugin-private://' : 'plugin://';
      var rest = p.slice(scheme.length);
      var slashIdx = rest.indexOf('/');
      var head = slashIdx >= 0 ? rest.slice(0, slashIdx) : rest;
      var tail = slashIdx >= 0 ? rest.slice(slashIdx) : '';
      if (pluginAliasMap[head]) {
        p = scheme + pluginAliasMap[head] + tail;
      }
    }
    if (domainComponents[p]) p = domainComponents[p];
    if (p.indexOf('plugin://') === 0 || p.indexOf('plugin-private://') === 0) {
      var stripped = p.replace(/^plugin-private:\/\//, '').replace(/^plugin:\/\//, '');
      var pid = stripped.split('/')[0];
      var resolvedPid = pluginIdFromUrl(pid);
      ensurePluginLoaded(resolvedPid);
      var restPath = stripped.split('/').slice(1).join('/');
      return '__plugins__/' + resolvedPid + (restPath ? '/' + normalizeRoute(restPath) : '');
    }
    if (p.startsWith('/')) return normalizeRoute(p);
    var dir = ownerRoute && ownerRoute.indexOf('/') >= 0 ? ownerRoute.slice(0, ownerRoute.lastIndexOf('/')) : '';
    return normalizeRoute((dir ? dir + '/' : '') + p);
  }

  function toCamelCase(name) {
    return String(name || '').replace(/-([a-z])/g, function (_, c) { return c.toUpperCase(); });
  }

  function ensureComponentDef(compRoute) {
    if (!componentDefs[compRoute]) {
      var prevRoute = global.__wxRoute;
      global.__wxRoute = compRoute;
      try {
        if (modules[compRoute + '.js'] || modules[compRoute]) {
          requireFrom('', compRoute + '.js');
        }
      } finally {
        global.__wxRoute = prevRoute;
      }
    }
    return componentDefs[compRoute] || null;
  }

  function mergeComponentDef(def, seen) {
    var out = {
      properties: {},
      data: {},
      methods: {},
      lifetimes: {},
      pageLifetimes: {},
      observers: {},
      relations: {},
      externalClasses: [],
      behaviorNames: [],
      __behaviorRefs: [],
      __lifetimes: { created: [], attached: [], ready: [], moved: [], detached: [], error: [] },
      __pageLifetimes: { show: [], hide: [], resize: [] },
      options: {}
    };
    if (!def || typeof def !== 'object') return out;
    seen = seen || [];
    if (Array.isArray(def.behaviors)) {
      def.behaviors.forEach(function (beh) {
        if (typeof beh === 'string') {
          if (out.behaviorNames.indexOf(beh) < 0) out.behaviorNames.push(beh);
          if (out.__behaviorRefs.indexOf(beh) < 0) out.__behaviorRefs.push(beh);
          return;
        }
        if (!beh || typeof beh !== 'object' || seen.indexOf(beh) >= 0) return;
        seen.push(beh);
        if (out.__behaviorRefs.indexOf(beh) < 0) out.__behaviorRefs.push(beh);
        var flat = mergeComponentDef(beh, seen);
        Object.assign(out.properties, flat.properties);
        Object.assign(out.data, flat.data);
        Object.assign(out.methods, flat.methods);
        Object.assign(out.lifetimes, flat.lifetimes);
        Object.assign(out.pageLifetimes, flat.pageLifetimes);
        Object.assign(out.observers, flat.observers);
        Object.assign(out.relations, flat.relations);
        ['created', 'attached', 'ready', 'moved', 'detached', 'error'].forEach(function (hk) {
          if (flat.__lifetimes && Array.isArray(flat.__lifetimes[hk])) {
            flat.__lifetimes[hk].forEach(function (fn) { out.__lifetimes[hk].push(fn); });
          }
        });
        ['show', 'hide', 'resize'].forEach(function (pk) {
          if (flat.__pageLifetimes && Array.isArray(flat.__pageLifetimes[pk])) {
            flat.__pageLifetimes[pk].forEach(function (fn) { out.__pageLifetimes[pk].push(fn); });
          }
        });
        flat.externalClasses.forEach(function (ec) {
          if (out.externalClasses.indexOf(ec) < 0) out.externalClasses.push(ec);
        });
        flat.behaviorNames.forEach(function (bn) {
          if (out.behaviorNames.indexOf(bn) < 0) out.behaviorNames.push(bn);
        });
        flat.__behaviorRefs.forEach(function (br) {
          if (out.__behaviorRefs.indexOf(br) < 0) out.__behaviorRefs.push(br);
        });
        Object.assign(out.options, flat.options);
        Object.keys(flat).forEach(function (k) {
          if (['properties', 'data', 'methods', 'lifetimes', 'pageLifetimes', 'observers', 'relations', 'externalClasses', 'behaviorNames', '__behaviorRefs', '__lifetimes', '__pageLifetimes', 'options', 'behaviors'].indexOf(k) < 0) {
            out[k] = flat[k];
          }
        });
      });
    }
    Object.keys(def).forEach(function (k) {
      if (k === 'behaviors') return;
      if (k === 'properties' || k === 'data' || k === 'methods' || k === 'lifetimes' || k === 'pageLifetimes' || k === 'observers' || k === 'relations' || k === 'options') {
        Object.assign(out[k], def[k] || {});
      } else if (k === 'externalClasses' && Array.isArray(def.externalClasses)) {
        def.externalClasses.forEach(function (ec) {
          if (out.externalClasses.indexOf(ec) < 0) out.externalClasses.push(ec);
        });
      } else {
        out[k] = def[k];
      }
    });
    ['created', 'attached', 'ready', 'moved', 'detached', 'error'].forEach(function (hk) {
      var fn = (def.lifetimes && typeof def.lifetimes[hk] === 'function')
        ? def.lifetimes[hk]
        : (typeof def[hk] === 'function' ? def[hk] : null);
      if (typeof fn === 'function') out.__lifetimes[hk].push(fn);
    });
    ['show', 'hide', 'resize'].forEach(function (pk) {
      var fn = def.pageLifetimes && def.pageLifetimes[pk];
      if (typeof fn === 'function') out.__pageLifetimes[pk].push(fn);
    });
    return out;
  }

  function runComponentLifecycle(inst, hookName, arg) {
    var hooks = inst && inst.__mergedDef && inst.__mergedDef.__lifetimes && inst.__mergedDef.__lifetimes[hookName];
    if (!Array.isArray(hooks)) return;
    for (var i = 0; i < hooks.length; i++) {
      if (typeof hooks[i] === 'function') {
        try { hooks[i].call(inst, arg); } catch (e) {
          console.error('Component ' + hookName + ' error:', inst.is, e);
          if (hookName !== 'error') runComponentLifecycle(inst, 'error', e);
        }
      }
    }
  }

  function runObservers(inst, def, changedKeys) {
    if (!def || !def.observers || !changedKeys || !changedKeys.length) return;
    Object.keys(def.observers).forEach(function (pattern) {
      var fn = def.observers[pattern];
      if (typeof fn !== 'function') return;
      var fields = pattern.split(',').map(function (s) { return s.trim(); }).filter(Boolean);
      var hit = fields.some(function (f) {
        if (f === '**') return true;
        var baseF = f.replace(/\.\*\*$/, '');
        return changedKeys.some(function (ck) {
          return ck === baseF || ck.indexOf(baseF + '.') === 0 || baseF.indexOf(ck + '.') === 0;
        });
      });
      if (hit) {
        var args = fields.map(function (f) {
          if (f === '**') return inst.data;
          return getByPath(inst.data, f.replace(/\.\*\*$/, ''));
        });
        try { fn.apply(inst, args); } catch (e) { console.error('observer error:', pattern, e); }
      }
    });
  }

  function buildExternalClassMap(def, attrs, parentExtClassMap, parentScopeComponent) {
    var map = {};
    if (!def || !Array.isArray(def.externalClasses) || !attrs) return map;
    def.externalClasses.forEach(function (ec) {
      var val = attrs[ec];
      if (val === undefined) val = attrs[toCamelCase(ec)];
      if (typeof val === 'string' && val.trim()) {
        map[ec] = rewriteClassForScope(val.trim(), parentScopeComponent, parentExtClassMap);
      }
    });
    return map;
  }

  function rewriteClassWithExtMap(clsStr, extClassMap) {
    var raw = String(clsStr || '');
    if (!raw) return raw;
    return raw.split(/\s+/).map(function (tok) {
      if (!tok) return '';
      if (tok.charAt(0) === '^') tok = tok.slice(1);
      return (extClassMap && extClassMap[tok]) ? (tok + ' ' + extClassMap[tok]) : tok;
    }).filter(Boolean).join(' ');
  }

  function rewriteClassForScope(clsStr, scopeComponent, extClassMap) {
    var raw = String(clsStr || '').trim();
    if (!raw) return '';
    var prefix = scopeComponent && scopeComponent.__styleScopePrefix ? scopeComponent.__styleScopePrefix : '';
    var iso = scopeComponent && scopeComponent.__styleIsolation ? scopeComponent.__styleIsolation : 'shared';
    if (!prefix) {
      return rewriteClassWithExtMap(raw, extClassMap);
    }
    var tokens = raw.split(/\s+/);
    var out = [];
    for (var i = 0; i < tokens.length; i++) {
      var tok = tokens[i];
      if (!tok) continue;
      if (tok.charAt(0) === '^') {
        out.push(tok.slice(1));
        continue;
      }
      if (extClassMap && extClassMap[tok]) {
        out.push(extClassMap[tok]);
        if (iso === 'apply-shared' || iso === 'page-apply-shared') {
          out.push(prefix + tok);
        }
      } else if (iso === 'isolated') {
        out.push(prefix + tok);
      } else if (iso === 'page-isolated') {
        if (appCssClasses[tok]) out.push(tok);
        out.push(prefix + tok);
      } else {
        out.push(tok);
        out.push(prefix + tok);
      }
    }
    return out.join(' ');
  }

  var componentBaseProto = {};
  var componentProtos = {};
  function createComponentInstance(ownerInstance, compRoute, attrs, pageInstance, customRender, cacheTarget, cacheKey, parentExtClassMap, parentScopeComponent) {
    var rawDef = ensureComponentDef(compRoute);
    var def = mergeComponentDef(rawDef);
    var compProto = componentProtos[compRoute];
    if (!compProto) {
      compProto = Object.create(componentBaseProto);
      if (def && def.methods) {
        Object.keys(def.methods).forEach(function (m) {
          if (typeof def.methods[m] === 'function') compProto[m] = def.methods[m];
        });
      }
      componentProtos[compRoute] = compProto;
    } else if (def && def.methods) {
      Object.keys(def.methods).forEach(function (m) {
        if (typeof def.methods[m] === 'function' && !(m in compProto)) compProto[m] = def.methods[m];
      });
    }
    var inst = Object.create(compProto);
    if (def) {
      Object.keys(def).forEach(function (k) {
        if (k !== 'methods') inst[k] = def[k];
      });
    }
    inst.is = compRoute;
    inst.__route__ = compRoute;
    inst.route = compRoute;
    inst.__wxWebviewId__ = (pageInstance && pageInstance.__webviewId) || 0;
    inst.__wxExparserNodeId__ = 'comp_' + (createComponentInstance.__nextId = (createComponentInstance.__nextId || 0) + 1);
    inst.__ownerInstance = ownerInstance;
    inst.__cacheKey = cacheKey || '';
    inst.__mergedDef = def;
    inst.__styleIsolation = getComponentStyleIsolation(compRoute, def);
    inst.__styleScopePrefix = getComponentScopePrefix(compRoute, inst.__styleIsolation);
    inst.__mounting = true;
    inst.data = deepCloneData((def && def.data) || {});
    if (def && def.properties) {
      Object.keys(def.properties).forEach(function (k) {
        if (!(k in inst.data)) {
          inst.data[k] = defaultPropValue(def.properties[k]);
        }
      });
    }
    inst.properties = Object.assign({}, inst.data);
    var purePattern = (def && def.options && def.options.pureDataPattern && typeof def.options.pureDataPattern.test === 'function') ? def.options.pureDataPattern : null;
    inst.setData = function (patch, cb) {
      var changedKeys = [];
      var keys = (patch && typeof patch === 'object') ? Object.keys(patch) : [];
      var visualChanged = keys.length === 0;
      if (keys.length) {
        keys.forEach(function (k) {
          var isPure = purePattern && purePattern.test(k.split(/[.[]/)[0]);
          if (setByPathAndCheckChanged(inst.data, k, patch[k]) && !isPure) {
            visualChanged = true;
          }
          changedKeys.push(k);
        });
        Object.assign(inst.properties, inst.data);
      }
      runObservers(inst, def, changedKeys);
      if (visualChanged && !inst.__mounting && !inst.__groupingSetData && !inst.__detached) {
        if (typeof customRender === 'function') {
          customRender(inst);
        } else {
          scheduleRenderPage(pageInstance);
        }
      }
      if (typeof cb === 'function') setTimeout(function () { try { cb.call(inst); } catch (e) { console.error('Component setData callback error:', inst.is, e); } }, 0);
    };
    inst.groupSetData = function (cb) {
      if (typeof cb !== 'function') return;
      inst.__groupingSetData = true;
      try { cb.call(inst); } finally { inst.__groupingSetData = false; }
      if (!inst.__mounting && !inst.__detached) {
        if (typeof customRender === 'function') customRender(inst);
        else scheduleRenderPage(pageInstance);
      }
    };
    inst.triggerEvent = function (evName, detail, option) {
      var evKey = String(evName || '').toLowerCase();
      var opt = (option && typeof option === 'object') ? option : {};
      var bubbles = !!opt.bubbles;
      var composed = !!opt.composed;
      var baseAttrs = inst.__lastAttrs || {};
      var evDetail = detail === undefined ? {} : detail;
      var targetInfo = { id: baseAttrs.id || '', dataset: extractDataset(baseAttrs) };

      function findBinding(attrsObj, captureOnly) {
        if (!attrsObj) return null;
        var direct = captureOnly
          ? [['capture-bind:' + evKey, false], ['capture-catch:' + evKey, true]]
          : [['bind:' + evKey, false], ['bind' + evKey, false], ['catch:' + evKey, true], ['catch' + evKey, true]];
        for (var i = 0; i < direct.length; i++) {
          var h = attrsObj[direct[i][0]];
          if (typeof h === 'string' && h) return { handler: h, isCatch: direct[i][1] };
        }
        var keys = Object.keys(attrsObj);
        for (var j = 0; j < keys.length; j++) {
          var ak = keys[j];
          var hVal = attrsObj[ak];
          if (typeof hVal !== 'string' || !hVal) continue;
          var m = captureOnly
            ? ak.match(/^capture-(bind|catch):?([a-zA-Z0-9_-]+)$/)
            : ak.match(/^(?:mut-)?(bind|catch):?([a-zA-Z0-9_-]+)$/);
          if (m && m[2].toLowerCase() === evKey) {
            return { handler: hVal, isCatch: m[1] === 'catch' };
          }
        }
        return null;
      }

      function invokeHandler(owner, handlerName, currentTargetInfo) {
        var fn = owner && (owner[handlerName] || (owner.methods && owner.methods[handlerName]));
        if (typeof fn === 'function') {
          try {
            fn.call(owner, {
              type: evName,
              timeStamp: Date.now(),
              detail: evDetail,
              target: targetInfo,
              currentTarget: currentTargetInfo
            });
          } catch (e) { console.error('triggerEvent error:', e); }
        }
      }

      if (opt.capturePhase) {
        var chain = [];
        var cWalk = inst;
        while (cWalk && cWalk !== pageInstance) {
          chain.unshift(cWalk);
          cWalk = cWalk.__ownerInstance;
        }
        for (var ci = 0; ci < chain.length; ci++) {
          var cInst = chain[ci];
          var cOwner = cInst.__ownerInstance || ownerInstance;
          var cAttrs = cInst.__lastAttrs || {};
          var cBind = findBinding(cAttrs, true);
          if (cBind) {
            invokeHandler(cOwner, cBind.handler, { id: cAttrs.id || '', dataset: extractDataset(cAttrs) });
            if (cBind.isCatch) return;
          }
        }
      }

      var curInst = inst;
      while (curInst) {
        var curOwner = curInst.__ownerInstance || ownerInstance;
        var curAttrs = curInst.__lastAttrs || {};
        var binding = findBinding(curAttrs, false);
        if (binding) {
          invokeHandler(curOwner, binding.handler, { id: curAttrs.id || '', dataset: extractDataset(curAttrs) });
          if (binding.isCatch) break;
        }
        if (!bubbles) break;
        var stopBubbling = false;
        var domNode = curInst.__el && curInst.__el.parentNode;
        var boundaryEl = curOwner && curOwner.__el;
        while (domNode && domNode !== boundaryEl) {
          var ceMap = domNode.__wxCustomEvents;
          var domBinding = ceMap && ceMap[evKey];
          if (domBinding && domBinding.handler) {
            invokeHandler(domBinding.owner || curOwner, domBinding.handler, {
              id: (domNode.getAttribute && domNode.getAttribute('id')) || domNode.id || '',
              dataset: domBinding.dataset || {}
            });
            if (domBinding.isCatch) {
              stopBubbling = true;
              break;
            }
          }
          domNode = domNode.parentNode;
        }
        if (stopBubbling || !composed || !curOwner || curOwner === pageInstance) break;
        curInst = curOwner;
      }
    };
    inst.__hasComponentExport = !!(def && Array.isArray(def.behaviorNames) && def.behaviorNames.indexOf('wx://component-export') >= 0);
    inst.__exportFn = (def && typeof def.export === 'function') ? def.export : null;
    inst.__relationMap = {};
    inst.__linkedTargets = [];
    inst.__relationLinks = [];
    inst.__observers = [];
    inst.selectComponent = function (sel) { return selectComponentFrom(inst, sel, false, pageInstance); };
    inst.selectAllComponents = function (sel) { return selectComponentFrom(inst, sel, true, pageInstance); };
    inst.selectOwnerComponent = function () { return ownerInstance || null; };
    inst.hasBehavior = function (beh) {
      var refs = (inst.__mergedDef && inst.__mergedDef.__behaviorRefs) || [];
      return refs.indexOf(beh) >= 0;
    };
    inst.getRelationNodes = function (relPath) {
      var list = null;
      if (inst.__relationMap) {
        if (Object.prototype.hasOwnProperty.call(inst.__relationMap, relPath)) {
          list = inst.__relationMap[relPath];
        } else {
          var targetRoute = resolveCompRoute(compRoute, relPath);
          if (Object.prototype.hasOwnProperty.call(inst.__relationMap, targetRoute)) {
            list = inst.__relationMap[targetRoute];
          }
        }
      }
      if (!Array.isArray(list) || !list.length) return [];
      var alive = list.filter(function (x) { return x && !x.__detached; });
      if (alive.length !== list.length) {
        list.length = 0;
        for (var ai = 0; ai < alive.length; ai++) list.push(alive[ai]);
      }
      sortRelationList(list);
      return list.slice();
    };
    inst.createSelectorQuery = function () { return global.wx.createSelectorQuery().in(inst); };
    inst.createIntersectionObserver = function (opts) { return global.wx.createIntersectionObserver(inst, opts); };
    inst.createMediaQueryObserver = function () { return global.wx.createMediaQueryObserver(inst); };
    inst.__pageInstance = pageInstance || null;
    inst.getPageId = function () {
      if (pageInstance && typeof pageInstance.getPageId === 'function') return pageInstance.getPageId();
      return 'page_' + (inst.__wxWebviewId__ || 0);
    };
    inst.pageRouter = {
      navigateTo: function (o) { return global.wx.navigateTo(o); },
      redirectTo: function (o) { return global.wx.redirectTo(o); },
      switchTab: function (o) { return global.wx.switchTab(o); },
      reLaunch: function (o) { return global.wx.reLaunch(o); },
      navigateBack: function (o) { return global.wx.navigateBack(o); }
    };
    inst.router = inst.pageRouter;
    inst.animate = function (selector, keyframes, duration, scrollTimelineOrCb, maybeCb) { return animateElements(inst.__el, selector, keyframes, duration, scrollTimelineOrCb, maybeCb); };
    inst.clearAnimation = function (selector, opts, cb) { return clearAnimateElements(inst.__el, selector, opts, cb); };
    inst.setUpdatePerformanceListener = function () {};
    inst.setInitialRenderingCache = function (dynamicData) {
      setTimeout(function () { saveInitialRenderingCacheSnapshot(inst, dynamicData); }, 0);
    };
    if (cacheTarget && cacheKey) {
      cacheTarget[cacheKey] = inst;
    }
    inst.__lastAttrs = attrs || {};
    inst.__extClassMap = buildExternalClassMap(def, attrs, parentExtClassMap, parentScopeComponent);
    runComponentLifecycle(inst, 'created');
    syncComponentProps(inst, def, attrs, true, parentExtClassMap, parentScopeComponent);
    runComponentLifecycle(inst, 'attached');
    inst.__mounting = false;
    setTimeout(function () {
      if (!inst.__detached) runComponentLifecycle(inst, 'ready');
    }, 0);
    return inst;
  }

  function isDeepEqual(a, b, depth, seenA, seenB) {
    if (a === b) return true;
    if (a === null || b === null || typeof a !== 'object' || typeof b !== 'object') {
      return typeof a === 'number' && typeof b === 'number' && isNaN(a) && isNaN(b);
    }
    if ((depth || 0) >= 6) return false;
    seenA = seenA || [];
    seenB = seenB || [];
    var idxA = seenA.indexOf(a);
    if (idxA >= 0) return seenB[idxA] === b;
    seenA.push(a);
    seenB.push(b);
    var isArrA = Array.isArray(a);
    if (isArrA !== Array.isArray(b)) return false;
    if (isArrA) {
      if (a.length !== b.length) return false;
      if (a.length > 100) {
        return a[0] === b[0] && a[a.length - 1] === b[b.length - 1];
      }
      for (var i = 0; i < a.length; i++) {
        if (!isDeepEqual(a[i], b[i], (depth || 0) + 1, seenA, seenB)) return false;
      }
      return true;
    }
    var keysA = Object.keys(a);
    var keysB = Object.keys(b);
    if (keysA.length !== keysB.length) return false;
    for (var j = 0; j < keysA.length; j++) {
      var k = keysA[j];
      if (!Object.prototype.hasOwnProperty.call(b, k)) return false;
      if (!isDeepEqual(a[k], b[k], (depth || 0) + 1, seenA, seenB)) return false;
    }
    return true;
  }

  function deepCloneData(val, seen) {
    if (val === null || typeof val !== 'object') return val;
    if (val instanceof Date) return new Date(val.getTime());
    if (val instanceof RegExp) return new RegExp(val.source, val.flags);
    seen = seen || [];
    for (var si = 0; si < seen.length; si++) {
      if (seen[si].src === val) return seen[si].dst;
    }
    if (Array.isArray(val)) {
      var arr = [];
      seen.push({ src: val, dst: arr });
      for (var i = 0; i < val.length; i++) {
        arr[i] = deepCloneData(val[i], seen);
      }
      return arr;
    }
    var out = {};
    seen.push({ src: val, dst: out });
    var keys = Object.keys(val);
    for (var ki = 0; ki < keys.length; ki++) {
      var k = keys[ki];
      out[k] = deepCloneData(val[k], seen);
    }
    return out;
  }

  function defaultPropValue(propDef) {
    if (!propDef) return undefined;
    if (typeof propDef === 'object' && 'value' in propDef) {
      return deepCloneData(propDef.value);
    }
    var typ = typeof propDef === 'function' ? propDef : propDef.type;
    var tname = typeof typ === 'function' ? typ.name : '';
    if (typ === String || tname === 'String') return '';
    if (typ === Number || tname === 'Number') return 0;
    if (typ === Boolean || tname === 'Boolean') return false;
    if (typ === Array || tname === 'Array') return [];
    if (typ === Object || tname === 'Object') return null;
    return null;
  }

  function matchesPropType(val, typ) {
    var tname = typeof typ === 'function' ? typ.name : '';
    if (typ === String || tname === 'String') return typeof val === 'string';
    if (typ === Number || tname === 'Number') return typeof val === 'number';
    if (typ === Boolean || tname === 'Boolean') return typeof val === 'boolean';
    if (typ === Array || tname === 'Array') return Array.isArray(val);
    if (typ === Object || tname === 'Object') return val === null || (typeof val === 'object' && !Array.isArray(val));
    return true;
  }

  function coercePropValue(val, propDef) {
    if (!propDef) return val;
    var typ = typeof propDef === 'function' ? propDef : propDef.type;
    var optTypes = typeof propDef === 'object' && Array.isArray(propDef.optionalTypes) ? propDef.optionalTypes : null;
    if (val === undefined) {
      return defaultPropValue(propDef);
    }
    if (typ === null || typ === undefined) return val;
    if (matchesPropType(val, typ)) return val;
    if (optTypes) {
      for (var i = 0; i < optTypes.length; i++) {
        if (matchesPropType(val, optTypes[i])) return val;
      }
    }
    var tname = typeof typ === 'function' ? typ.name : '';
    if (typ === String || tname === 'String') return val === null ? '' : String(val);
    if (typ === Number || tname === 'Number') {
      if (val === null || val === '') return 0;
      var num = Number(val);
      return isNaN(num) ? 0 : num;
    }
    if (typ === Boolean || tname === 'Boolean') {
      if (val === 'false' || val === '0') return false;
      return Boolean(val);
    }
    if (typ === Array || tname === 'Array') return val === null ? [] : [val];
    if (typ === Object || tname === 'Object') return (val === null || (typeof val === 'object' && !Array.isArray(val))) ? val : {};
    return val;
  }

  function syncComponentProps(inst, def, attrs, isInitial, parentExtClassMap, parentScopeComponent) {
    inst.__lastAttrs = attrs || {};
    inst.__extClassMap = buildExternalClassMap(def, attrs, parentExtClassMap, parentScopeComponent);
    if (!attrs) return;
    var changedKeys = [];
    Object.keys(attrs).forEach(function (k) {
      if (/^(?:(?:mut-|capture-)?(?:bind|catch)|class|style|id|hidden|wx:|data-|animation$|mark:)/.test(k)) return;
      var camel = toCamelCase(k);
      var propDef = def && def.properties && def.properties[camel];
      var val = coercePropValue(attrs[k], propDef);
      if (!isDeepEqual(inst.data[camel], val, 0)) {
        var oldVal = inst.data[camel];
        inst.data[camel] = val;
        inst.properties[camel] = val;
        changedKeys.push(camel);
        var obs = propDef && typeof propDef === 'object' ? propDef.observer : null;
        var obsFn = typeof obs === 'string' ? inst[obs] : obs;
        if (typeof obsFn === 'function') {
          try { obsFn.call(inst, val, oldVal, camel); } catch (_) {}
        }
      }
    });
    if (isInitial && def && def.properties) {
      Object.keys(def.properties).forEach(function (k) {
        if (changedKeys.indexOf(k) < 0) changedKeys.push(k);
      });
    }
    if (changedKeys.length) {
      runObservers(inst, def, changedKeys);
    }
  }

  function getOrCreateComponentInstance(ownerInstance, compRoute, slotKey, attrs, pageInstance, parentExtClassMap, parentScopeComponent) {
    ownerInstance.__compCache = ownerInstance.__compCache || {};
    if (ownerInstance.__usedSlotKeys) {
      ownerInstance.__usedSlotKeys[slotKey] = true;
    }
    var inst = ownerInstance.__compCache[slotKey];
    if (!inst) {
      return createComponentInstance(ownerInstance, compRoute, attrs, pageInstance, null, ownerInstance.__compCache, slotKey, parentExtClassMap, parentScopeComponent);
    }
    var prevMounting = inst.__mounting;
    inst.__mounting = true;
    inst.__ownerInstance = ownerInstance;
    syncComponentProps(inst, inst.__mergedDef, attrs, false, parentExtClassMap, parentScopeComponent);
    inst.__mounting = prevMounting;
    return inst;
  }

  function unlinkComponentRelations(compInst) {
    if (!compInst || !Array.isArray(compInst.__relationLinks)) return;
    compInst.__relationLinks.forEach(function (link) {
      if (!link) return;
      var other = link.other;
      var otherKeys = Array.isArray(link.otherKeys) && link.otherKeys.length ? link.otherKeys : [link.selfRoute];
      var selfKeys = Array.isArray(link.selfKeys) && link.selfKeys.length ? link.selfKeys : [link.otherRoute];
      if (other && other.__relationMap) {
        otherKeys.forEach(function (ok) {
          if (other.__relationMap[ok]) {
            other.__relationMap[ok] = other.__relationMap[ok].filter(function (x) { return x !== compInst; });
          }
        });
      }
      if (compInst.__relationMap) {
        selfKeys.forEach(function (sk) {
          if (compInst.__relationMap[sk]) {
            compInst.__relationMap[sk] = compInst.__relationMap[sk].filter(function (x) { return x !== other; });
          }
        });
      }
      if (other && Array.isArray(other.__linkedTargets)) {
        other.__linkedTargets = other.__linkedTargets.filter(function (x) { return x !== compInst; });
      }
      if (link.otherRelCfg && typeof link.otherRelCfg.unlinked === 'function' && other && !other.__detached) {
        try { link.otherRelCfg.unlinked.call(other, compInst); } catch (e) { console.error('relation unlinked error:', e); }
      }
      if (link.selfRelCfg && typeof link.selfRelCfg.unlinked === 'function') {
        try { link.selfRelCfg.unlinked.call(compInst, other); } catch (e) { console.error('relation unlinked error:', e); }
      }
    });
    compInst.__relationLinks = [];
  }

  function detachComponentInstance(compInst) {
    if (!compInst || compInst.__detached) return;
    compInst.__detached = true;
    if (compInst.__compCache) {
      Object.keys(compInst.__compCache).forEach(function (ck) {
        detachComponentInstance(compInst.__compCache[ck]);
      });
      compInst.__compCache = {};
    }
    if (Array.isArray(compInst.__observers)) {
      compInst.__observers.forEach(function (obs) {
        try { if (obs && typeof obs.disconnect === 'function') obs.disconnect(); } catch (_) {}
      });
      compInst.__observers = [];
    }
    unlinkComponentRelations(compInst);
    compInst.__imgEventState = null;
    runComponentLifecycle(compInst, 'detached');
  }

  function sweepUnusedComponents(owner) {
    if (!owner || !owner.__compCache) return;
    var used = owner.__usedSlotKeys || {};
    Object.keys(owner.__compCache).forEach(function (k) {
      var child = owner.__compCache[k];
      if (!used[k]) {
        detachComponentInstance(child);
        delete owner.__compCache[k];
      } else {
        sweepUnusedComponents(child);
      }
    });
    owner.__usedSlotKeys = null;
  }

  function resetUsedSlotKeys(owner) {
    if (!owner || !owner.__compCache) return;
    owner.__usedSlotKeys = {};
    Object.keys(owner.__compCache).forEach(function (k) {
      resetUsedSlotKeys(owner.__compCache[k]);
    });
  }

  function unloadPageInstance(pageInst) {
    if (!pageInst || pageInst.__unloaded) return;
    pageInst.__unloaded = true;
    if (typeof pageInst.onUnload === 'function') {
      try { pageInst.onUnload(); } catch (e) { console.error('Page onUnload error:', pageInst.route, e); }
    }
    if (pageInst.__mergedDef) {
      runComponentLifecycle(pageInst, 'detached');
    }
    if (pageInst.__compCache) {
      Object.keys(pageInst.__compCache).forEach(function (k) {
        detachComponentInstance(pageInst.__compCache[k]);
      });
      pageInst.__compCache = {};
    }
    if (pageInst.__customTabBar) {
      detachComponentInstance(pageInst.__customTabBar);
      pageInst.__customTabBar = null;
    }
    if (Array.isArray(pageInst.__observers)) {
      pageInst.__observers.forEach(function (obs) {
        try { if (obs && typeof obs.disconnect === 'function') obs.disconnect(); } catch (_) {}
      });
      pageInst.__observers = [];
    }
    pageInst.__activeIntersectionObservers = [];
    pageInst.__imgEventState = null;
    pageInst.__scrollAttrState = null;
  }

  function rebindPageIntersectionObservers(pageInst) {
    if (!pageInst || !Array.isArray(pageInst.__activeIntersectionObservers) || !pageInst.__activeIntersectionObservers.length) return;
    if (pageStack.length && pageStack[pageStack.length - 1] !== pageInst) return;
    var list = pageInst.__activeIntersectionObservers.slice();
    for (var i = 0; i < list.length; i++) {
      try {
        if (list[i] && typeof list[i].rebind === 'function') list[i].rebind();
      } catch (_) {}
    }
  }

  function notifyComponentPageLifetimes(owner, hookName, arg) {
    if (!owner || !owner.__compCache) return;
    Object.keys(owner.__compCache).forEach(function (k) {
      var child = owner.__compCache[k];
      if (!child || child.__detached) return;
      var def = child.__mergedDef;
      var list = def && def.__pageLifetimes && def.__pageLifetimes[hookName];
      if (Array.isArray(list)) {
        list.forEach(function (fn) {
          if (typeof fn === 'function') {
            try { fn.call(child, arg); } catch (e) { console.error('pageLifetimes.' + hookName + ' error:', e); }
          }
        });
      }
      notifyComponentPageLifetimes(child, hookName, arg);
    });
  }

  function fmtAnimLen(v) {
    if (typeof v === 'number') return v === 0 ? '0px' : (v + 'px');
    if (typeof v === 'string') {
      return v.replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); });
    }
    return String(v);
  }

  function fmtAnimDeg(v) {
    if (typeof v === 'number') return v + 'deg';
    var s = String(v || 0).trim();
    if (/^-?\d+(?:\.\d+)?$/.test(s)) return s + 'deg';
    return s;
  }

  function normalizeWechatKeyframes(keyframes) {
    if (!Array.isArray(keyframes)) return [];
    var lenProps = {
      width: 1, height: 1, top: 1, right: 1, bottom: 1, left: 1,
      margin: 1, marginTop: 1, marginRight: 1, marginBottom: 1, marginLeft: 1,
      padding: 1, paddingTop: 1, paddingRight: 1, paddingBottom: 1, paddingLeft: 1,
      fontSize: 1, borderRadius: 1, borderWidth: 1
    };
    return keyframes.map(function (kf) {
      if (!kf || typeof kf !== 'object') return kf;
      var out = {};
      var transforms = [];
      Object.keys(kf).forEach(function (k) {
        var v = kf[k];
        if (k === 'ease') { out.easing = String(v); return; }
        if (k === 'offset' || k === 'easing' || k === 'transformOrigin') { out[k] = v; return; }
        if (k === 'translate') {
          var arrT = Array.isArray(v) ? v : [v, 0];
          transforms.push('translate(' + fmtAnimLen(arrT[0] || 0) + ', ' + fmtAnimLen(arrT[1] || 0) + ')');
        } else if (k === 'translate3d') {
          var arrT3 = Array.isArray(v) ? v : [0, 0, 0];
          transforms.push('translate3d(' + fmtAnimLen(arrT3[0] || 0) + ', ' + fmtAnimLen(arrT3[1] || 0) + ', ' + fmtAnimLen(arrT3[2] || 0) + ')');
        } else if (k === 'translateX' || k === 'translateY' || k === 'translateZ') {
          transforms.push(k + '(' + fmtAnimLen(v || 0) + ')');
        } else if (k === 'scale') {
          if (Array.isArray(v)) transforms.push('scale(' + (v[0] !== undefined ? v[0] : 1) + ', ' + (v[1] !== undefined ? v[1] : (v[0] !== undefined ? v[0] : 1)) + ')');
          else transforms.push('scale(' + (v !== undefined ? v : 1) + ')');
        } else if (k === 'scale3d') {
          var arrS3 = Array.isArray(v) ? v : [1, 1, 1];
          transforms.push('scale3d(' + (arrS3[0] !== undefined ? arrS3[0] : 1) + ', ' + (arrS3[1] !== undefined ? arrS3[1] : 1) + ', ' + (arrS3[2] !== undefined ? arrS3[2] : 1) + ')');
        } else if (k === 'scaleX' || k === 'scaleY' || k === 'scaleZ') {
          transforms.push(k + '(' + (v !== undefined ? v : 1) + ')');
        } else if (k === 'rotate' || k === 'rotateX' || k === 'rotateY' || k === 'rotateZ') {
          transforms.push(k + '(' + fmtAnimDeg(v) + ')');
        } else if (k === 'rotate3d') {
          var arrR3 = Array.isArray(v) ? v : [0, 0, 1, 0];
          transforms.push('rotate3d(' + (arrR3[0] || 0) + ', ' + (arrR3[1] || 0) + ', ' + (arrR3[2] || 0) + ', ' + fmtAnimDeg(arrR3[3] || 0) + ')');
        } else if (k === 'skew') {
          var arrSk = Array.isArray(v) ? v : [v || 0, 0];
          transforms.push('skew(' + fmtAnimDeg(arrSk[0] || 0) + ', ' + fmtAnimDeg(arrSk[1] || 0) + ')');
        } else if (k === 'skewX' || k === 'skewY') {
          transforms.push(k + '(' + fmtAnimDeg(v) + ')');
        } else if (k === 'matrix') {
          transforms.push('matrix(' + (Array.isArray(v) ? v.join(', ') : String(v)) + ')');
        } else if (k === 'matrix3d') {
          transforms.push('matrix3d(' + (Array.isArray(v) ? v.join(', ') : String(v)) + ')');
        } else if (typeof v === 'number' && lenProps[k]) {
          out[k] = fmtAnimLen(v);
        } else if (typeof v === 'string') {
          out[k] = v.replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); });
        } else {
          out[k] = v;
        }
      });
      if (transforms.length) {
        out.transform = out.transform ? (transforms.join(' ') + ' ' + out.transform) : transforms.join(' ');
      }
      return out;
    });
  }

  function animateElements(rootEl, selector, keyframes, duration, scrollTimelineOrCb, maybeCb) {
    var cb = null;
    var scrollTimeline = null;
    if (typeof scrollTimelineOrCb === 'function') {
      cb = scrollTimelineOrCb;
    } else if (scrollTimelineOrCb && typeof scrollTimelineOrCb === 'object') {
      scrollTimeline = scrollTimelineOrCb;
      if (typeof maybeCb === 'function') cb = maybeCb;
    }
    var root = rootEl || (typeof document !== 'undefined' ? document.getElementById('__wx_page_root__') : null);
    var dur = typeof duration === 'number' ? duration : 400;
    var normKf = normalizeWechatKeyframes(keyframes);
    if (root && selector && typeof root.querySelectorAll === 'function' && normKf.length) {
      try {
        var nodes = root.querySelectorAll(selector);
        for (var i = 0; i < nodes.length; i++) {
          var node = nodes[i];
          var kfProps = {};
          normKf.forEach(function (k) {
            Object.keys(k || {}).forEach(function (p) {
              if (p !== 'offset' && p !== 'easing') kfProps[p] = true;
            });
          });
          if (scrollTimeline) {
            var timeRange = typeof scrollTimeline.timeRange === 'number' ? scrollTimeline.timeRange : (dur || 1000);
            var startOff = Number(scrollTimeline.startScrollOffset || 0) || 0;
            var endOff = Number(scrollTimeline.endScrollOffset || 100) || 100;
            var isHoriz = scrollTimeline.orientation === 'horizontal';
            var scrollEl = null;
            if (scrollTimeline.scrollSource) {
              scrollEl = (root.querySelector && root.querySelector(scrollTimeline.scrollSource)) ||
                (typeof document !== 'undefined' && document.querySelector ? document.querySelector(scrollTimeline.scrollSource) : null);
            }
            var animObj = null;
            if (typeof node.animate === 'function') {
              animObj = node.animate(normKf, { duration: timeRange, fill: 'both' });
              if (animObj && typeof animObj.pause === 'function') animObj.pause();
            }
            node.__wxKeyframesAnims = node.__wxKeyframesAnims || [];
            node.__wxKeyframesAnims.push({ anim: animObj, props: kfProps });
            var updateScrollAnim = function () {
              var curOff = scrollEl
                ? (isHoriz ? (scrollEl.scrollLeft || 0) : (scrollEl.scrollTop || 0))
                : (typeof window !== 'undefined' ? (isHoriz ? (window.scrollX || 0) : (window.scrollY || 0)) : 0);
              var span = endOff - startOff;
              var progress = span > 0 ? Math.max(0, Math.min(1, (curOff - startOff) / span)) : (curOff >= endOff ? 1 : 0);
              if (animObj) {
                animObj.currentTime = progress * timeRange;
              } else if (node.style && normKf.length) {
                var idx = Math.min(normKf.length - 1, Math.round(progress * (normKf.length - 1)));
                var stepKf = normKf[idx];
                if (stepKf) {
                  Object.keys(stepKf).forEach(function (pk) {
                    if (pk !== 'offset' && pk !== 'easing') node.style[pk] = stepKf[pk];
                  });
                }
              }
            };
            updateScrollAnim();
            var listenTarget = scrollEl || (typeof window !== 'undefined' ? window : null);
            if (listenTarget && typeof listenTarget.addEventListener === 'function') {
              listenTarget.addEventListener('scroll', updateScrollAnim, { passive: true });
              node.__wxScrollAnimListeners = node.__wxScrollAnimListeners || [];
              node.__wxScrollAnimListeners.push({ target: listenTarget, fn: updateScrollAnim });
            }
          } else if (typeof node.animate === 'function') {
            var anim = node.animate(normKf, { duration: dur, fill: 'forwards' });
            node.__wxKeyframesAnims = node.__wxKeyframesAnims || [];
            node.__wxKeyframesAnims.push({ anim: anim, props: kfProps });
          } else if (node.style) {
            var lastKf = normKf[normKf.length - 1];
            if (lastKf && typeof lastKf === 'object') {
              Object.keys(lastKf).forEach(function (k) {
                if (k !== 'offset' && k !== 'easing') node.style[k] = lastKf[k];
              });
            }
            node.__wxKeyframesAnims = node.__wxKeyframesAnims || [];
            node.__wxKeyframesAnims.push({ anim: null, props: kfProps });
          }
        }
      } catch (_) {}
    }
    if (typeof cb === 'function' && !scrollTimeline) setTimeout(cb, dur);
  }

  function clearAnimateElements(rootEl, selector, opts, cb) {
    if (typeof opts === 'function') { cb = opts; opts = {}; }
    var options = (opts && typeof opts === 'object') ? opts : {};
    var optionKeys = Object.keys(options);
    var selective = optionKeys.length > 0;
    var root = rootEl || (typeof document !== 'undefined' ? document.getElementById('__wx_page_root__') : null);
    if (root && selector && typeof root.querySelectorAll === 'function') {
      try {
        var nodes = root.querySelectorAll(selector);
        for (var i = 0; i < nodes.length; i++) {
          var node = nodes[i];
          if (Array.isArray(node.__wxScrollAnimListeners)) {
            node.__wxScrollAnimListeners.forEach(function (entry) {
              if (entry && entry.target && typeof entry.target.removeEventListener === 'function') {
                entry.target.removeEventListener('scroll', entry.fn);
              }
            });
            node.__wxScrollAnimListeners = null;
          }
          if (!selective) {
            if (typeof node.getAnimations === 'function') {
              node.getAnimations().forEach(function (a) { a.cancel(); });
            }
            if (Array.isArray(node.__wxKeyframesAnims)) {
              node.__wxKeyframesAnims.forEach(function (entry) {
                if (entry && entry.anim && typeof entry.anim.cancel === 'function') entry.anim.cancel();
              });
              node.__wxKeyframesAnims = null;
            }
          } else {
            var clearAllStyle = !!options.clearStyle;
            var clearTrans = !!options.clearTransform || !!options.transform;
            if (node.style) {
              if (clearTrans) node.style.transform = '';
              optionKeys.forEach(function (ok) {
                if (ok === 'clearStyle' || ok === 'clearTransform') return;
                if (options[ok]) node.style[ok] = '';
              });
            }
            if (Array.isArray(node.__wxKeyframesAnims)) {
              node.__wxKeyframesAnims = node.__wxKeyframesAnims.filter(function (entry) {
                if (!entry) return false;
                var entryProps = Object.keys(entry.props || {});
                entryProps.forEach(function (ep) {
                  if (ep === 'transform') {
                    if (clearTrans || clearAllStyle) delete entry.props[ep];
                  } else if (clearAllStyle || options[ep]) {
                    if (clearAllStyle && node.style) node.style[ep] = '';
                    delete entry.props[ep];
                  }
                });
                if (Object.keys(entry.props || {}).length === 0) {
                  if (entry.anim && typeof entry.anim.cancel === 'function') entry.anim.cancel();
                  return false;
                }
                return true;
              });
            }
          }
        }
      } catch (_) {}
    }
    if (typeof cb === 'function') setTimeout(cb, 0);
  }

  function renderRichTextNodes(nodes) {
    if (typeof nodes === 'string') {
      var span = document.createElement('div');
      span.innerHTML = nodes;
      return span;
    }
    if (!Array.isArray(nodes)) return document.createTextNode('');
    var frag = document.createDocumentFragment();
    for (var i = 0; i < nodes.length; i++) {
      var n = nodes[i];
      if (!n || n.type === 'text') {
        frag.appendChild(document.createTextNode((n && n.text) || ''));
      } else {
        var el = document.createElement(n.name || 'span');
        if (n.attrs) {
          Object.keys(n.attrs).forEach(function (k) { el.setAttribute(k, String(n.attrs[k])); });
        }
        if (n.children) el.appendChild(renderRichTextNodes(n.children));
        frag.appendChild(el);
      }
    }
    return frag;
  }

  function isTruthyHidden(val) {
    return val !== false && val !== 'false' && val !== 0 && val !== '' && val !== null && val !== undefined;
  }

  function applyHiddenState(el, val) {
    if (!isTruthyHidden(val)) return;
    el.setAttribute('hidden', '');
    if (el.style && typeof el.style.setProperty === 'function') {
      el.style.setProperty('display', 'none', 'important');
    } else if (el.style) {
      el.style.display = 'none';
    }
  }

  function clearAnimationTimers(el) {
    if (el && Array.isArray(el.__wxAnimTimers)) {
      for (var i = 0; i < el.__wxAnimTimers.length; i++) {
        clearTimeout(el.__wxAnimTimers[i]);
      }
      el.__wxAnimTimers = null;
    }
  }

  function camelToKebab(str) {
    return String(str || '').replace(/([A-Z])/g, function (m) { return '-' + m.toLowerCase(); });
  }

  function applyAnimation(elOrRef, animObj) {
    var initTarget = elOrRef && elOrRef.el ? elOrRef.el : elOrRef;
    if (!initTarget || !initTarget.style || !animObj || !Array.isArray(animObj.actions) || !animObj.actions.length) return;
    clearAnimationTimers(initTarget);
    var applyStep = function (step) {
      var target = elOrRef && elOrRef.el ? elOrRef.el : elOrRef;
      if (!step || !target || !target.style) return;
      var opt = step.option || {};
      var dur = typeof opt.duration === 'number' ? opt.duration : 400;
      var tf = opt.timingFunction || 'linear';
      var delay = typeof opt.delay === 'number' ? opt.delay : 0;
      if (opt.transformOrigin) target.style.transformOrigin = String(opt.transformOrigin);
      var styles = step.styles || {};
      var hasTransforms = Array.isArray(step.transforms) && step.transforms.length > 0;
      var tProps = [];
      if (hasTransforms || target.__wxHadAnimTransform) tProps.push('transform');
      Object.keys(styles).forEach(function (prop) {
        var kProp = camelToKebab(prop);
        if (tProps.indexOf(kProp) < 0) tProps.push(kProp);
      });
      target.style.transitionProperty = tProps.length ? tProps.join(', ') : 'none';
      target.style.transitionDuration = dur + 'ms';
      target.style.transitionTimingFunction = tf;
      target.style.transitionDelay = delay + 'ms';
      if (hasTransforms) {
        target.style.transform = step.transforms.join(' ');
        target.__wxHadAnimTransform = true;
      } else if (target.__wxHadAnimTransform) {
        target.style.transform = 'none';
        target.__wxHadAnimTransform = false;
      }
      Object.keys(styles).forEach(function (prop) {
        target.style[prop] = styles[prop];
      });
    };
    applyStep(animObj.actions[0]);
    if (animObj.actions.length > 1) {
      var timers = [];
      initTarget.__wxAnimTimers = timers;
      var offset = 0;
      for (var i = 0; i < animObj.actions.length - 1; i++) {
        var curOpt = animObj.actions[i].option || {};
        offset += (typeof curOpt.duration === 'number' ? curOpt.duration : 400) + (typeof curOpt.delay === 'number' ? curOpt.delay : 0);
        (function (nextStep, waitMs) {
          timers.push(setTimeout(function () { applyStep(nextStep); }, waitMs));
        })(animObj.actions[i + 1], offset);
      }
    }
  }

  function rewriteSelectorForScope(selector, scopePrefix) {
    if (!scopePrefix || !selector) return selector;
    return String(selector).replace(/\.([a-zA-Z_-][a-zA-Z0-9_-]*)/g, function (m, cls) {
      if (cls.indexOf(scopePrefix) === 0) return m;
      return '.' + scopePrefix + cls;
    });
  }

  function queryScopedOne(root, selector, scopeInst) {
    if (!root || !selector) return null;
    var prefix = scopeInst && scopeInst.__styleScopePrefix;
    if (prefix) {
      var scopedSel = rewriteSelectorForScope(selector, prefix);
      if (scopedSel !== selector) {
        try {
          var elScoped = root.querySelector ? root.querySelector(scopedSel) : null;
          if (!elScoped && root !== document && root.matches && root.matches(scopedSel)) elScoped = root;
          if (elScoped) return elScoped;
        } catch (_) {}
      }
    }
    try {
      var el = root.querySelector ? root.querySelector(selector) : null;
      if (!el && root !== document && root.matches && root.matches(selector)) el = root;
      return el;
    } catch (_) {
      return null;
    }
  }

  function queryScopedAll(root, selector, scopeInst) {
    if (!root || !selector || !root.querySelectorAll) return [];
    var prefix = scopeInst && scopeInst.__styleScopePrefix;
    if (prefix) {
      var scopedSel = rewriteSelectorForScope(selector, prefix);
      if (scopedSel !== selector) {
        try {
          var scopedList = Array.prototype.slice.call(root.querySelectorAll(scopedSel));
          if (scopedList.length) return scopedList;
        } catch (_) {}
      }
    }
    try {
      return Array.prototype.slice.call(root.querySelectorAll(selector));
    } catch (_) {
      return [];
    }
  }

  function isDomDescendant(ancestor, node) {
    if (!ancestor || !node) return false;
    if (typeof ancestor.contains === 'function') return ancestor.contains(node);
    var cur = node;
    while (cur) {
      if (cur === ancestor) return true;
      cur = cur.parentNode;
    }
    return false;
  }

  function selectComponentFrom(scopeOwner, selector, all, fallbackPage) {
    var pageRef = fallbackPage || scopeOwner;
    var list = (pageRef && pageRef.__mountedComps) || [];
    var s = String(selector || '').trim();
    if (!s) return all ? [] : null;
    var scopePrefix = (scopeOwner && scopeOwner.__styleScopePrefix) || '';
    var isCompOwner = !!(scopeOwner && scopeOwner.__el && scopeOwner !== pageRef);
    var ordered = list;
    if (isCompOwner) {
      var owned = list.filter(function (entry) {
        return entry.inst && (entry.inst.selectOwnerComponent && entry.inst.selectOwnerComponent() === scopeOwner) || isDomDescendant(scopeOwner.__el, entry.inst && entry.inst.__el);
      });
      if (owned.length) ordered = owned;
    }
    var matches = [];
    for (var i = 0; i < ordered.length; i++) {
      var entry = ordered[i];
      var hit = false;
      if (s.charAt(0) === '#') {
        hit = entry.id === s.slice(1);
      } else if (s.charAt(0) === '.') {
        var cls = s.slice(1);
        var tokens = entry.className.split(/\s+/);
        hit = tokens.indexOf(cls) >= 0 || (scopePrefix && tokens.indexOf(scopePrefix + cls) >= 0);
      } else {
        hit = entry.route === s || entry.tag === s;
      }
      if (hit) {
        var exported = (entry.inst && entry.inst.__hasComponentExport && typeof entry.inst.__exportFn === 'function')
          ? entry.inst.__exportFn.call(entry.inst)
          : entry.inst;
        if (!all) return exported;
        matches.push(exported);
      }
    }
    return all ? matches : null;
  }

  var currentRenderPassId = 0;
  var currentRenderPassSeq = 0;
  var currentRenderRelationAncestors = null;

  function sortRelationList(list) {
    if (!Array.isArray(list) || list.length < 2) return list;
    list.sort(function (a, b) {
      var aCurr = (a && a.__renderPassId === currentRenderPassId) ? 0 : 1;
      var bCurr = (b && b.__renderPassId === currentRenderPassId) ? 0 : 1;
      if (aCurr !== bCurr) return aCurr - bCurr;
      var aOrd = (a && typeof a.__renderPassOrder === 'number') ? a.__renderPassOrder : 0;
      var bOrd = (b && typeof b.__renderPassOrder === 'number') ? b.__renderPassOrder : 0;
      return aOrd - bOrd;
    });
    return list;
  }

  function matchRelationEntry(ownerRoute, rels, targetInst, targetRoute) {
    if (!rels || typeof rels !== 'object') return null;
    var keys = Object.keys(rels);
    for (var i = 0; i < keys.length; i++) {
      var k = keys[i];
      var cfg = rels[k];
      if (!cfg || typeof cfg !== 'object') continue;
      if (cfg.target) {
        if (targetInst && typeof targetInst.hasBehavior === 'function' && targetInst.hasBehavior(cfg.target)) {
          return { key: k, cfg: cfg };
        }
      } else if (resolveCompRoute(ownerRoute, k) === targetRoute) {
        return { key: k, cfg: cfg };
      }
    }
    return null;
  }

  function relationTypeMatches(cfg, expectedDirect, expectedAny, isDirect) {
    if (!cfg || !cfg.type) return true;
    if (cfg.type === expectedAny) return true;
    if (cfg.type === expectedDirect) return isDirect;
    return false;
  }

  function snapshotRelationMapForPass(ancInst) {
    if (!currentRenderRelationAncestors || !ancInst) return;
    if (ancInst.__relPassSnapshotId === currentRenderPassId) return;
    var snap = {};
    if (ancInst.__relationMap) {
      Object.keys(ancInst.__relationMap).forEach(function (k) {
        var arr = ancInst.__relationMap[k];
        if (Array.isArray(arr) && arr.length) snap[k] = arr.slice();
      });
    }
    ancInst.__relPassSnapshot = snap;
    ancInst.__relPassSnapshotId = currentRenderPassId;
    currentRenderRelationAncestors.push(ancInst);
  }

  function finalizeRenderRelationChanges(ancestors) {
    if (!Array.isArray(ancestors) || !ancestors.length) return;
    for (var ai = 0; ai < ancestors.length; ai++) {
      var ancInst = ancestors[ai];
      if (!ancInst || ancInst.__detached) continue;
      var snap = ancInst.__relPassSnapshot || {};
      ancInst.__relPassSnapshot = null;
      var relMap = ancInst.__relationMap || {};
      var notified = [];
      Object.keys(relMap).forEach(function (k) {
        var curList = relMap[k];
        if (!Array.isArray(curList) || !curList.length) return;
        var aliveCur = curList.filter(function (x) { return x && !x.__detached; });
        if (aliveCur.length !== curList.length) {
          curList.length = 0;
          for (var ci = 0; ci < aliveCur.length; ci++) curList.push(aliveCur[ci]);
        }
        sortRelationList(curList);
        var prevList = snap[k];
        if (!Array.isArray(prevList) || prevList.length < 2) return;
        var survivingPrev = prevList.filter(function (x) { return x && !x.__detached && curList.indexOf(x) >= 0; });
        if (survivingPrev.length < 2) return;
        var survivingCur = curList.filter(function (x) { return survivingPrev.indexOf(x) >= 0; });
        for (var si = 0; si < survivingCur.length; si++) {
          var childInst = survivingCur[si];
          if (survivingPrev[si] !== childInst && notified.indexOf(childInst) < 0) {
            notified.push(childInst);
            var links = Array.isArray(childInst.__relationLinks) ? childInst.__relationLinks : [];
            for (var li = 0; li < links.length; li++) {
              var link = links[li];
              if (!link || link.other !== ancInst) continue;
              if (link.otherRelCfg && typeof link.otherRelCfg.linkChanged === 'function') {
                try { link.otherRelCfg.linkChanged.call(ancInst, childInst); } catch (e) { console.error('relation linkChanged error:', e); }
              }
              if (link.selfRelCfg && typeof link.selfRelCfg.linkChanged === 'function') {
                try { link.selfRelCfg.linkChanged.call(childInst, ancInst); } catch (e) { console.error('relation linkChanged error:', e); }
              }
            }
          }
        }
      });
    }
  }

  function pushUniqueKey(arr, key) {
    if (key && arr.indexOf(key) < 0) arr.push(key);
  }

  function linkComponentRelations(compInst, compRoute, compAncestors) {
    if (!compInst || !compAncestors || !compAncestors.length) return;
    var childRels = (compInst.__mergedDef && compInst.__mergedDef.relations) || {};
    for (var i = compAncestors.length - 1; i >= 0; i--) {
      var anc = compAncestors[i];
      if (!anc || !anc.inst) continue;
      var ancInst = anc.inst;
      var ancRoute = anc.route;
      var isDirect = (i === compAncestors.length - 1);
      var ancRels = (ancInst.__mergedDef && ancInst.__mergedDef.relations) || {};
      var ancMatch = matchRelationEntry(ancRoute, ancRels, compInst, compRoute);
      var childMatch = matchRelationEntry(compRoute, childRels, ancInst, ancRoute);
      if (!ancMatch && !childMatch) continue;
      var ancTypeOk = ancMatch ? relationTypeMatches(ancMatch.cfg, 'child', 'descendant', isDirect) : false;
      var childTypeOk = childMatch ? relationTypeMatches(childMatch.cfg, 'parent', 'ancestor', isDirect) : false;
      if (ancMatch && childMatch) {
        if (!ancTypeOk || !childTypeOk) continue;
      } else if (!ancTypeOk && !childTypeOk) {
        continue;
      }
      var ancRelCfg = ancMatch ? ancMatch.cfg : null;
      var childRelCfg = childMatch ? childMatch.cfg : null;
      var ancKeys = [];
      pushUniqueKey(ancKeys, compRoute);
      if (ancMatch && ancMatch.cfg && ancMatch.cfg.target) {
        pushUniqueKey(ancKeys, ancMatch.key);
        pushUniqueKey(ancKeys, resolveCompRoute(ancRoute, ancMatch.key));
      }
      var childKeys = [];
      pushUniqueKey(childKeys, ancRoute);
      if (childMatch && childMatch.cfg && childMatch.cfg.target) {
        pushUniqueKey(childKeys, childMatch.key);
        pushUniqueKey(childKeys, resolveCompRoute(compRoute, childMatch.key));
      }
      snapshotRelationMapForPass(ancInst);
      ancInst.__relationMap = ancInst.__relationMap || {};
      ancKeys.forEach(function (ak) {
        ancInst.__relationMap[ak] = ancInst.__relationMap[ak] || [];
        if (ancInst.__relationMap[ak].indexOf(compInst) < 0) {
          ancInst.__relationMap[ak].push(compInst);
        }
        sortRelationList(ancInst.__relationMap[ak]);
      });
      compInst.__relationMap = compInst.__relationMap || {};
      childKeys.forEach(function (ck) {
        compInst.__relationMap[ck] = compInst.__relationMap[ck] || [];
        if (compInst.__relationMap[ck].indexOf(ancInst) < 0) {
          compInst.__relationMap[ck].push(ancInst);
        }
      });
      if (ancInst.__linkedTargets.indexOf(compInst) < 0) {
        ancInst.__linkedTargets.push(compInst);
        compInst.__relationLinks = compInst.__relationLinks || [];
        compInst.__relationLinks.push({
          other: ancInst,
          otherRoute: ancRoute,
          selfRoute: compRoute,
          otherKeys: ancKeys,
          selfKeys: childKeys,
          otherRelCfg: ancRelCfg,
          selfRelCfg: childRelCfg
        });
        if (ancRelCfg && typeof ancRelCfg.linked === 'function') {
          try { ancRelCfg.linked.call(ancInst, compInst); } catch (e) { console.error('relation linked error:', e); }
        }
        if (childRelCfg && typeof childRelCfg.linked === 'function') {
          try { childRelCfg.linked.call(compInst, ancInst); } catch (e) { console.error('relation linked error:', e); }
        }
      }
    }
  }

  function collectFormValues(formEl) {
    var values = {};
    if (!formEl) return values;
    function walk(node) {
      if (!node || !node.children) return;
      for (var i = 0; i < node.children.length; i++) {
        var ch = node.children[i];
        var name = ch.getAttribute ? ch.getAttribute('name') : null;
        if (name) {
          if (ch.__wxFormFieldInst) {
            var ff = ch.__wxFormFieldInst;
            values[name] = (ff.data && 'value' in ff.data) ? ff.data.value : '';
          } else if (
            ch.tagName === 'WX-INPUT' || ch.tagName === 'WX-TEXTAREA' ||
            ch.tagName === 'WX-CHECKBOX-GROUP' || ch.tagName === 'WX-RADIO-GROUP' ||
            ch.tagName === 'WX-SWITCH' || ch.tagName === 'WX-SLIDER' ||
            ch.tagName === 'WX-PICKER'
          ) {
            values[name] = ch.__wxValue !== undefined ? ch.__wxValue : '';
          }
        }
        walk(ch);
      }
    }
    walk(formEl);
    return values;
  }

  function resetFormValues(formEl) {
    if (!formEl) return;
    function walk(node) {
      if (!node || !node.children) return;
      for (var i = 0; i < node.children.length; i++) {
        var ch = node.children[i];
        if (ch.tagName === 'WX-INPUT' || ch.tagName === 'WX-TEXTAREA') {
          ch.__wxValue = '';
          if (ch.__innerControl) ch.__innerControl.value = '';
        } else if (ch.tagName === 'WX-SWITCH' || ch.tagName === 'WX-CHECKBOX' || ch.tagName === 'WX-RADIO') {
          ch.__wxChecked = false;
          ch.__wxValue = ch.tagName === 'WX-SWITCH' ? false : ch.__wxValue;
          if (ch.__innerControl) ch.__innerControl.checked = false;
        } else if (ch.tagName === 'WX-SLIDER') {
          var minVal = Number(ch.getAttribute && ch.getAttribute('min')) || 0;
          ch.__wxValue = minVal;
          if (ch.__innerControl) ch.__innerControl.value = String(minVal);
        } else if (ch.tagName === 'WX-CHECKBOX-GROUP') {
          ch.__wxValue = [];
        } else if (ch.tagName === 'WX-RADIO-GROUP') {
          ch.__wxValue = '';
        }
        walk(ch);
      }
    }
    walk(formEl);
  }

  function decodeTextEntities(str, decode, space) {
    var out = String(str);
    if (decode) {
      out = out
        .replace(/&nbsp;/g, '\u00a0')
        .replace(/&ensp;/g, '\u2002')
        .replace(/&emsp;/g, '\u2003')
        .replace(/&lt;/g, '<')
        .replace(/&gt;/g, '>')
        .replace(/&amp;/g, '&')
        .replace(/&apos;/g, "'");
    }
    if (space === 'nbsp') out = out.replace(/ /g, '\u00a0');
    else if (space === 'ensp') out = out.replace(/ /g, '\u2002');
    else if (space === 'emsp') out = out.replace(/ /g, '\u2003');
    return out;
  }

  function collectElementMarks(el) {
    var mark = {};
    var chain = [];
    var cur = el;
    while (cur && cur.nodeType === 1) {
      if (cur.__wxMarks) chain.push(cur.__wxMarks);
      cur = cur.parentNode;
    }
    for (var i = chain.length - 1; i >= 0; i--) {
      Object.assign(mark, chain[i]);
    }
    return mark;
  }

  function unwrapWxsValue(val) {
    if (val === null || val === undefined || typeof val !== 'object') return val;
    if (Array.isArray(val)) return val.map(unwrapWxsValue);
    var out = {};
    Object.keys(val).forEach(function (k) {
      var cleanKey = k.indexOf('nv_') === 0 ? k.slice(3) : k;
      out[cleanKey] = unwrapWxsValue(val[k]);
    });
    return out;
  }

  function wrapWxsDataset(ds) {
    var out = {};
    if (ds && typeof ds === 'object') {
      Object.keys(ds).forEach(function (k) {
        out[k] = ds[k];
        if (k.indexOf('nv_') !== 0) out['nv_' + k] = ds[k];
      });
    }
    return out;
  }

  function createWxsComponentDescriptor(el, ownerInst) {
    var targetEl = el || (ownerInst && ownerInst.__el) || null;
    function getClsList() {
      return targetEl && targetEl.classList ? targetEl.classList : null;
    }
    var desc = {
      selectComponent: function (sel) {
        var found = queryScopedOne(targetEl || (ownerInst && ownerInst.__el), sel, ownerInst);
        return found ? createWxsComponentDescriptor(found, ownerInst) : null;
      },
      selectAllComponents: function (sel) {
        var list = queryScopedAll(targetEl || (ownerInst && ownerInst.__el), sel, ownerInst);
        var wrapped = list.map(function (node) { return createWxsComponentDescriptor(node, ownerInst); });
        wrapped.nv_length = wrapped.length;
        return wrapped;
      },
      addClass: function (cls) {
        var cl = getClsList();
        if (cl && cls) String(cls).split(/\s+/).forEach(function (c) { if (c) cl.add(c); });
        return desc;
      },
      removeClass: function (cls) {
        var cl = getClsList();
        if (cl && cls) String(cls).split(/\s+/).forEach(function (c) { if (c) cl.remove(c); });
        return desc;
      },
      hasClass: function (cls) {
        var cl = getClsList();
        return !!(cl && cls && cl.contains(cls));
      },
      setStyle: function (style) {
        if (!targetEl || !targetEl.style) return desc;
        var convRpx = function (v) {
          return typeof v === 'string'
            ? v.replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); })
            : v;
        };
        if (typeof style === 'string') {
          targetEl.style.cssText += ';' + convRpx(style);
        } else if (style && typeof style === 'object') {
          Object.keys(style).forEach(function (k) {
            var ck = k.indexOf('nv_') === 0 ? k.slice(3) : k;
            var val = convRpx(style[k]);
            targetEl.style[ck] = val;
            if (ck.indexOf('-') >= 0 && typeof targetEl.style.setProperty === 'function') {
              targetEl.style.setProperty(ck, String(val));
            }
          });
        }
        return desc;
      },
      getState: function () {
        if (!targetEl) return {};
        if (!targetEl.__wxsState) targetEl.__wxsState = {};
        return targetEl.__wxsState;
      },
      requestAnimationFrame: function (cb) {
        if (typeof cb !== 'function') return 0;
        if (typeof global.requestAnimationFrame === 'function') return global.requestAnimationFrame(cb);
        return setTimeout(function () { cb(Date.now()); }, 16);
      },
      getComputedStyle: function (props) {
        var out = {};
        if (!targetEl || !Array.isArray(props)) return out;
        var cs = typeof global.getComputedStyle === 'function' ? global.getComputedStyle(targetEl) : null;
        props.forEach(function (p) {
          var key = String(p || '');
          var camel = toCamelCase(key);
          var val = cs ? (cs[camel] || cs[key] || (typeof cs.getPropertyValue === 'function' ? cs.getPropertyValue(key) : '')) : '';
          if (!val && targetEl.style) val = targetEl.style[camel] || targetEl.style[key] || '';
          out[key] = val || '';
        });
        return out;
      },
      triggerEvent: function (evName, detail, opt) {
        if (ownerInst && typeof ownerInst.triggerEvent === 'function') {
          ownerInst.triggerEvent(evName, unwrapWxsValue(detail), unwrapWxsValue(opt));
        }
        return desc;
      },
      getDataset: function () {
        var ds = (targetEl && targetEl.dataset) ? Object.assign({}, targetEl.dataset) : {};
        return wrapWxsDataset(ds);
      },
      callMethod: function (funcName, args) {
        if (!ownerInst || !funcName) return undefined;
        var name = String(funcName);
        var fn = ownerInst[name] || (ownerInst.methods && ownerInst.methods[name]);
        if (typeof fn === 'function') {
          return fn.call(ownerInst, unwrapWxsValue(args));
        }
        return undefined;
      }
    };
    desc.nv_selectComponent = desc.selectComponent;
    desc.nv_selectAllComponents = desc.selectAllComponents;
    desc.nv_addClass = desc.addClass;
    desc.nv_removeClass = desc.removeClass;
    desc.nv_hasClass = desc.hasClass;
    desc.nv_setStyle = desc.setStyle;
    desc.nv_getState = desc.getState;
    desc.nv_requestAnimationFrame = desc.requestAnimationFrame;
    desc.nv_getComputedStyle = desc.getComputedStyle;
    desc.nv_triggerEvent = desc.triggerEvent;
    desc.nv_getDataset = desc.getDataset;
    desc.nv_callMethod = desc.callMethod;
    return desc;
  }

  function invokeWxsEventHandler(fn, owner, wxEv, el, dataset, detail) {
    if (typeof fn !== 'function' || !owner) return;
    var wrappedDs = wrapWxsDataset(dataset);
    var targetInfo = { id: el.id || '', nv_id: el.id || '', dataset: wrappedDs, nv_dataset: wrappedDs };
    var instDesc = createWxsComponentDescriptor(el, owner);
    var ownerDesc = createWxsComponentDescriptor(owner.__el || el, owner);
    var evObj = {
      type: wxEv,
      nv_type: wxEv,
      timeStamp: Date.now(),
      nv_timeStamp: Date.now(),
      target: targetInfo,
      nv_target: targetInfo,
      currentTarget: targetInfo,
      nv_currentTarget: targetInfo,
      detail: detail || {},
      nv_detail: detail || {},
      instance: instDesc,
      nv_instance: instDesc
    };
    try {
      fn.call(owner, evObj, ownerDesc);
    } catch (err) {
      console.error('WXS event handler error (' + wxEv + '):', err);
      reportDiagnostic('wxsEvent', wxEv + ': ' + (err && (err.stack || err.message) || err));
    }
  }

  function fireSyntheticEvent(owner, handlerName, wxEv, el, dataset, detail) {
    if (!handlerName || !owner) return;
    var fn = owner[handlerName] || (owner.methods && owner.methods[handlerName]);
    if (typeof fn !== 'function') return;
    try {
      fn.call(owner, {
        type: wxEv,
        timeStamp: Date.now(),
        target: { id: el.id || '', dataset: dataset },
        currentTarget: { id: el.id || '', dataset: dataset },
        detail: detail || {},
        mark: collectElementMarks(el)
      });
    } catch (err) {
      console.error('Event handler error (' + wxEv + '):', err);
      reportDiagnostic('event:' + handlerName, err && (err.stack || err.message) || err);
    }
  }

  function openWxPickerOverlay(attrs, el, onConfirm, onCancel, onColumnChange) {
    if (typeof document === 'undefined' || !document.body) return;
    var existing = document.getElementById('__wx_picker_overlay__');
    if (existing && existing.parentNode) existing.parentNode.removeChild(existing);

    var mode = attrs.mode || 'selector';
    var rangeKey = attrs.rangeKey || attrs['range-key'] || '';
    var overlay = document.createElement('div');
    overlay.id = '__wx_picker_overlay__';
    overlay.setAttribute('data-wx-theme', currentTheme);

    var sheet = document.createElement('div');
    sheet.className = 'wx-picker-sheet';
    var header = document.createElement('div');
    header.className = 'wx-picker-header';
    var cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.className = 'wx-picker-btn wx-picker-cancel';
    cancelBtn.textContent = '取消';
    var confirmBtn = document.createElement('button');
    confirmBtn.type = 'button';
    confirmBtn.className = 'wx-picker-btn wx-picker-confirm';
    confirmBtn.textContent = '确定';
    header.appendChild(cancelBtn);
    header.appendChild(confirmBtn);
    sheet.appendChild(header);

    var body = document.createElement('div');
    body.className = 'wx-picker-body';
    sheet.appendChild(body);
    overlay.appendChild(sheet);

    function close() {
      if (overlay.parentNode) overlay.parentNode.removeChild(overlay);
    }
    overlay.addEventListener('click', function (ev) {
      if (ev.target === overlay) { close(); if (onCancel) onCancel(); }
    });
    cancelBtn.addEventListener('click', function () {
      close();
      if (onCancel) onCancel();
    });

    function labelOf(item) {
      if (item && typeof item === 'object') {
        return rangeKey && item[rangeKey] !== undefined ? String(item[rangeKey]) : JSON.stringify(item);
      }
      return String(item === undefined || item === null ? '' : item);
    }

    if (mode === 'date' || mode === 'time') {
      var input = document.createElement('input');
      input.type = mode;
      input.className = 'wx-picker-native-input';
      if (el.__wxValue !== undefined && el.__wxValue !== '') input.value = String(el.__wxValue);
      else if (attrs.value) input.value = String(attrs.value);
      if (attrs.start) input.min = String(attrs.start);
      if (attrs.end) input.max = String(attrs.end);
      body.appendChild(input);
      confirmBtn.addEventListener('click', function () {
        var v = input.value || String(attrs.value || '');
        close();
        onConfirm(v);
      });
    } else if (mode === 'region') {
      var regionMap = {
        '北京市': { '北京市': ['东城区', '西城区', '朝阳区', '丰台区', '石景山区', '海淀区', '通州区', '顺义区', '昌平区', '大兴区'] },
        '上海市': { '上海市': ['黄浦区', '徐汇区', '长宁区', '静安区', '普陀区', '虹口区', '杨浦区', '浦东新区', '闵行区', '宝山区'] },
        '广东省': { '广州市': ['荔湾区', '越秀区', '海珠区', '天河区', '白云区', '黄埔区', '番禺区', '花都区'], '深圳市': ['罗湖区', '福田区', '南山区', '宝安区', '龙岗区', '盐田区', '龙华区', '坪山区'], '东莞市': ['莞城街道', '南城街道', '东城街道', '松山湖'], '佛山市': ['禅城区', '南海区', '顺德区'] },
        '浙江省': { '杭州市': ['上城区', '拱墅区', '西湖区', '滨江区', '萧山区', '余杭区'], '宁波市': ['海曙区', '江北区', '鄞州区'], '温州市': ['鹿城区', '龙湾区', '瓯海区'] },
        '江苏省': { '南京市': ['玄武区', '秦淮区', '建邺区', '鼓楼区', '栖霞区', '江宁区'], '苏州市': ['姑苏区', '吴中区', '相城区', '工业园区', '昆山市'], '无锡市': ['梁溪区', '滨湖区', '新吴区'] },
        '四川省': { '成都市': ['锦江区', '青羊区', '金牛区', '武侯区', '成华区', '高新区', '天府新区'], '绵阳市': ['涪城区', '游仙区'] },
        '湖北省': { '武汉市': ['江岸区', '江汉区', '硚口区', '汉阳区', '武昌区', '洪山区', '东湖高新区'] },
        '湖南省': { '长沙市': ['芙蓉区', '天心区', '岳麓区', '开福区', '雨花区'] },
        '福建省': { '福州市': ['鼓楼区', '台江区', '仓山区', '晋安区'], '厦门市': ['思明区', '湖里区', '集美区', '海沧区'] },
        '山东省': { '济南市': ['历下区', '市中区', '槐荫区', '历城区'], '青岛市': ['市南区', '市北区', '黄岛区', '崂山区'] },
        '陕西省': { '西安市': ['新城区', '碑林区', '莲湖区', '雁塔区', '未央区', '长安区'] },
        '重庆市': { '重庆市': ['渝中区', '江北区', '南岸区', '九龙坡区', '沙坪坝区', '渝北区'] },
        '天津市': { '天津市': ['和平区', '河东区', '河西区', '南开区', '滨海新区'] }
      };
      var customItem = attrs.customItem || attrs['custom-item'] || '';
      var provs = Object.keys(regionMap);
      if (customItem) provs.unshift(customItem);
      var initRegion = Array.isArray(el.__wxValue) ? el.__wxValue.slice() : (Array.isArray(attrs.value) ? attrs.value.slice() : ['广东省', '深圳市', '南山区']);
      var row = document.createElement('div');
      row.className = 'wx-picker-cols';
      var selP = document.createElement('select'); selP.className = 'wx-picker-select';
      var selC = document.createElement('select'); selC.className = 'wx-picker-select';
      var selD = document.createElement('select'); selD.className = 'wx-picker-select';
      function fillSelect(sel, list, target) {
        sel.innerHTML = '';
        var idx = 0;
        list.forEach(function (name, i) {
          var o = document.createElement('option');
          o.value = name; o.textContent = name;
          if (name === target) idx = i;
          sel.appendChild(o);
        });
        sel.selectedIndex = idx;
      }
      function syncCities() {
        var p = selP.value;
        var cities = (regionMap[p] && Object.keys(regionMap[p])) || [p];
        if (customItem && cities[0] !== customItem) cities = [customItem].concat(cities);
        fillSelect(selC, cities, initRegion[1]);
        syncDistricts();
      }
      function syncDistricts() {
        var p = selP.value;
        var c = selC.value;
        var dists = (regionMap[p] && regionMap[p][c]) || [c];
        if (customItem && dists[0] !== customItem) dists = [customItem].concat(dists);
        fillSelect(selD, dists, initRegion[2]);
      }
      fillSelect(selP, provs, initRegion[0]);
      syncCities();
      selP.addEventListener('change', syncCities);
      selC.addEventListener('change', syncDistricts);
      row.appendChild(selP); row.appendChild(selC); row.appendChild(selD);
      body.appendChild(row);
      confirmBtn.addEventListener('click', function () {
        close();
        onConfirm([selP.value || '', selC.value || '', selD.value || '']);
      });
    } else if (mode === 'multiSelector') {
      var cols = Array.isArray(attrs.range) ? attrs.range : [];
      var curArr = Array.isArray(el.__wxValue) ? el.__wxValue.slice() : (Array.isArray(attrs.value) ? attrs.value.slice() : []);
      var row = document.createElement('div');
      row.className = 'wx-picker-cols';
      cols.forEach(function (colItems, colIdx) {
        var list = Array.isArray(colItems) ? colItems : [];
        var sel = document.createElement('select');
        sel.className = 'wx-picker-select';
        list.forEach(function (it, idx) {
          var opt = document.createElement('option');
          opt.value = String(idx);
          opt.textContent = labelOf(it);
          sel.appendChild(opt);
        });
        var initIdx = Number(curArr[colIdx] || 0);
        if (!isNaN(initIdx) && initIdx >= 0 && initIdx < list.length) sel.selectedIndex = initIdx;
        curArr[colIdx] = sel.selectedIndex >= 0 ? sel.selectedIndex : 0;
        sel.addEventListener('change', function () {
          curArr[colIdx] = sel.selectedIndex;
          if (onColumnChange) onColumnChange(colIdx, sel.selectedIndex);
        });
        row.appendChild(sel);
      });
      body.appendChild(row);
      confirmBtn.addEventListener('click', function () {
        close();
        onConfirm(curArr.slice());
      });
    } else {
      var items = Array.isArray(attrs.range) ? attrs.range : [];
      var curIdx = Number(el.__wxValue !== undefined ? el.__wxValue : (attrs.value || 0));
      if (isNaN(curIdx) || curIdx < 0) curIdx = 0;
      var listEl = document.createElement('div');
      listEl.className = 'wx-picker-list';
      items.forEach(function (it, idx) {
        var rowEl = document.createElement('div');
        rowEl.className = 'wx-picker-item' + (idx === curIdx ? ' selected' : '');
        rowEl.textContent = labelOf(it);
        rowEl.addEventListener('click', function () {
          curIdx = idx;
          var kids = listEl.children;
          for (var i = 0; i < kids.length; i++) {
            kids[i].className = 'wx-picker-item' + (i === curIdx ? ' selected' : '');
          }
        });
        listEl.appendChild(rowEl);
      });
      body.appendChild(listEl);
      confirmBtn.addEventListener('click', function () {
        close();
        onConfirm(curIdx);
      });
    }

    document.body.appendChild(overlay);
  }

  function normalizeListenerOpts(opts) {
    var capture = false;
    var passive = undefined;
    if (opts && typeof opts === 'object') {
      capture = !!opts.capture;
      if (opts.passive !== undefined) passive = !!opts.passive;
    } else if (typeof opts === 'boolean') {
      capture = opts;
    }
    var slotKey = (capture ? '1' : '0') + '|' + (passive === true ? 'p' : (passive === false ? 'np' : 'd'));
    var addOpts = passive !== undefined ? { capture: capture, passive: passive } : capture;
    return { slotKey: slotKey, addOpts: addOpts };
  }

  function bindManagedListener(targetEl, type, fn, opts) {
    if (!targetEl || typeof targetEl.addEventListener !== 'function' || typeof fn !== 'function') return;
    var norm = normalizeListenerOpts(opts);
    var fullKey = type + '|' + norm.slotKey;
    targetEl.__wxManagedEvents = targetEl.__wxManagedEvents || {};
    var slot = targetEl.__wxManagedEvents[fullKey];
    if (!slot) {
      slot = {
        type: type,
        opts: norm.addOpts,
        fns: [],
        dispatcher: function (ev) {
          var list = slot.fns.slice();
          for (var i = 0; i < list.length; i++) {
            list[i].call(targetEl, ev);
          }
        }
      };
      targetEl.__wxManagedEvents[fullKey] = slot;
      targetEl.addEventListener(type, slot.dispatcher, norm.addOpts);
    }
    slot.fns.push(fn);
  }

  function syncManagedListeners(oldEl, newEl) {
    if (!oldEl || !newEl) return;
    var oldMap = oldEl.__wxManagedEvents || {};
    var newMap = newEl.__wxManagedEvents || {};
    var oldKeys = Object.keys(oldMap);
    for (var i = 0; i < oldKeys.length; i++) {
      var k = oldKeys[i];
      if (!Object.prototype.hasOwnProperty.call(newMap, k)) {
        var oldSlot = oldMap[k];
        if (oldSlot) {
          oldSlot.fns = [];
          if (typeof oldEl.removeEventListener === 'function') {
            try { oldEl.removeEventListener(oldSlot.type, oldSlot.dispatcher, oldSlot.opts); } catch (_) {}
          }
        }
        delete oldMap[k];
      }
    }
    var newKeys = Object.keys(newMap);
    if (newKeys.length) oldEl.__wxManagedEvents = oldEl.__wxManagedEvents || oldMap;
    for (var j = 0; j < newKeys.length; j++) {
      var nk = newKeys[j];
      var srcSlot = newMap[nk];
      var dstSlot = oldEl.__wxManagedEvents && oldEl.__wxManagedEvents[nk];
      if (dstSlot) {
        dstSlot.fns = srcSlot.fns.slice();
      } else if (typeof oldEl.addEventListener === 'function') {
        (function (slotData) {
          var copied = {
            type: slotData.type,
            opts: slotData.opts,
            fns: slotData.fns.slice(),
            dispatcher: function (ev) {
              var list = copied.fns.slice();
              for (var li = 0; li < list.length; li++) {
                list[li].call(oldEl, ev);
              }
            }
          };
          oldEl.__wxManagedEvents[nk] = copied;
          oldEl.addEventListener(copied.type, copied.dispatcher, copied.opts);
        })(srcSlot);
      }
    }
  }

  function renderVNode(vnode, pageInstance, scopeComponent, slotChildren, slotOwner, pathKey, extClassMap, compAncestors, slotAncestors) {
    if (vnode === null || vnode === undefined || typeof vnode === 'boolean') {
      return document.createTextNode('');
    }
    if (typeof vnode === 'string' || typeof vnode === 'number') {
      return document.createTextNode(String(vnode));
    }
    if (Array.isArray(vnode)) {
      var frag = document.createDocumentFragment();
      for (var i = 0; i < vnode.length; i++) {
        frag.appendChild(renderVNode(vnode[i], pageInstance, scopeComponent, slotChildren, slotOwner, (pathKey || '0') + '.' + i, extClassMap, compAncestors, slotAncestors));
      }
      return frag;
    }

    var tag = vnode.tag || 'wx-view';
    if (tag === 'virtual' || tag === 'wx-block' || tag === 'block' || (tag === 'wx-page' && scopeComponent)) {
      var vfrag = document.createDocumentFragment();
      var ch = vnode.children || [];
      var wk = (vnode.wxKey !== undefined && vnode.wxKey !== null && vnode.wxKey !== '') ? String(vnode.wxKey) : '';
      var wkElems = wk ? [] : null;
      var seenChildWk = {};
      for (var j = 0; j < ch.length; j++) {
        var cNode = ch[j];
        var cWk = (cNode && typeof cNode === 'object' && cNode.wxKey !== undefined && cNode.wxKey !== null && cNode.wxKey !== '') ? String(cNode.wxKey) : '';
        var cSeg = String(j);
        if (cWk) {
          var dupCnt = seenChildWk[cWk] || 0;
          seenChildWk[cWk] = dupCnt + 1;
          cSeg = dupCnt === 0 ? ('k:' + cWk) : ('k:' + cWk + '#' + dupCnt);
        }
        var renderedChild = renderVNode(cNode, pageInstance, scopeComponent, slotChildren, slotOwner, (pathKey || '0') + '.' + cSeg, extClassMap, compAncestors, slotAncestors);
        if (wkElems && renderedChild) {
          if (renderedChild.nodeType === 11 && renderedChild.childNodes) {
            for (var fci = 0; fci < renderedChild.childNodes.length; fci++) {
              if (renderedChild.childNodes[fci] && renderedChild.childNodes[fci].nodeType === 1) {
                wkElems.push(renderedChild.childNodes[fci]);
              }
            }
          } else if (renderedChild.nodeType === 1) {
            wkElems.push(renderedChild);
          }
        }
        vfrag.appendChild(renderedChild);
      }
      if (wkElems && wkElems.length) {
        for (var wki = 0; wki < wkElems.length; wki++) {
          if (!wkElems[wki].__wxReconcileKey) {
            wkElems[wki].__wxReconcileKey = (wkElems.length === 1 ? ('wk:' + wk) : ('wk:' + wk + ':' + wki));
          }
        }
      }
      return vfrag;
    }

    if (tag === 'slot' || tag === 'wx-slot') {
      var slotAttrs = vnode.attr || {};
      var slotEvKeys = Object.keys(slotAttrs).filter(function (sk) {
        return /^(mut-|capture-)?(bind|catch):?([a-zA-Z0-9_-]+)$/.test(sk) && ((typeof slotAttrs[sk] === 'string' && slotAttrs[sk]) || typeof slotAttrs[sk] === 'function');
      });
      var sCtx = (scopeComponent && scopeComponent.__slotCtx) ? scopeComponent.__slotCtx : null;
      var projected = sCtx ? sCtx.children : (slotChildren || []);
      var effOwner = sCtx ? sCtx.owner : slotOwner;
      var slotName = slotAttrs.name ? String(slotAttrs.name) : '';
      var ownerExtMap = effOwner && effOwner.__extClassMap ? effOwner.__extClassMap : null;
      var effAncestors = (sCtx && sCtx.ancestors) || slotAncestors || compAncestors || [];
      var nextSlotCtx = (effOwner && effOwner.__slotCtx) ? effOwner.__slotCtx : null;
      var sfrag = slotEvKeys.length ? document.createElement('wx-slot') : document.createDocumentFragment();
      if (slotEvKeys.length) {
        sfrag.style.display = 'contents';
        var sref = { el: sfrag };
        sfrag.__wxRef = sref;
        var slotDataset = extractDataset(slotAttrs);
        var slotHandlerOwner = scopeComponent || pageInstance;
        slotEvKeys.forEach(function (sk) {
          var sm = sk.match(/^(mut-|capture-)?(bind|catch):?([a-zA-Z0-9_-]+)$/);
          var sMod = sm[1] || '';
          var sIsCatch = sm[2] === 'catch';
          var sIsCapture = sMod === 'capture-';
          var sIsMut = sMod === 'mut-';
          var sWxEv = sm[3].toLowerCase();
          var sDomEv = EVENT_MAP[sWxEv] || sWxEv;
          if (sWxEv === 'tap') sfrag.setAttribute('data-wx-tap', 'true');
          var sOpts = (sWxEv === 'touchmove' || sWxEv === 'touchstart')
            ? { capture: sIsCapture, passive: !sIsCatch }
            : sIsCapture;
          bindManagedListener(sfrag, sDomEv, function (domEvent) {
            if (sIsMut) {
              if (domEvent.__wxMutHandled) return;
              domEvent.__wxMutHandled = true;
            }
            if (sIsCatch) {
              domEvent.stopPropagation();
              if (sWxEv === 'touchmove' && domEvent.cancelable && typeof domEvent.preventDefault === 'function') {
                domEvent.preventDefault();
              }
            }
            if (typeof slotAttrs[sk] === 'function') {
              invokeWxsEventHandler(slotAttrs[sk], slotHandlerOwner, sWxEv, sref.el, slotDataset, {});
            } else {
              fireSyntheticEvent(slotHandlerOwner, slotAttrs[sk], sWxEv, sref.el, slotDataset, {});
            }
          }, sOpts);
        });
      }
      function flattenSlotChildren(nodes, keyPrefix, inheritedWk, out) {
        if (!Array.isArray(nodes)) return;
        var seenWk = {};
        for (var fi = 0; fi < nodes.length; fi++) {
          var cn = nodes[fi];
          if (!cn) continue;
          if (Array.isArray(cn)) {
            flattenSlotChildren(cn, keyPrefix + '.' + fi, inheritedWk, out);
            continue;
          }
          var cnWk = (typeof cn === 'object' && cn.wxKey !== undefined && cn.wxKey !== null && cn.wxKey !== '') ? String(cn.wxKey) : '';
          var seg = String(fi);
          if (cnWk) {
            var dup = seenWk[cnWk] || 0;
            seenWk[cnWk] = dup + 1;
            seg = dup === 0 ? ('k:' + cnWk) : ('k:' + cnWk + '#' + dup);
          }
          var nextKey = keyPrefix + '.' + seg;
          var effWk = cnWk || inheritedWk;
          var cnTag = typeof cn === 'object' ? (cn.tag || '') : '';
          var hasSlotAttr = !!(cn && cn.attr && cn.attr.slot);
          if ((cnTag === 'virtual' || cnTag === 'wx-block' || cnTag === 'block') && !hasSlotAttr) {
            flattenSlotChildren(cn.children || [], nextKey, effWk, out);
          } else {
            out.push({ node: cn, key: nextKey, wk: effWk });
          }
        }
      }
      var flatProjected = [];
      flattenSlotChildren(projected, (pathKey || '0') + '.s', '', flatProjected);
      for (var s = 0; s < flatProjected.length; s++) {
        var slotItem = flatProjected[s];
        var childNode = slotItem.node;
        var childSlot = (childNode && childNode.attr && childNode.attr.slot) ? String(childNode.attr.slot) : '';
        if (slotName) {
          if (childSlot !== slotName) continue;
        } else if (childSlot) {
          continue;
        }
        var renderedSlotChild = renderVNode(
          childNode,
          pageInstance,
          effOwner,
          nextSlotCtx ? nextSlotCtx.children : null,
          nextSlotCtx ? nextSlotCtx.owner : null,
          slotItem.key,
          ownerExtMap,
          effAncestors,
          nextSlotCtx ? nextSlotCtx.ancestors : null
        );
        if (slotItem.wk && renderedSlotChild) {
          if (renderedSlotChild.nodeType === 1) {
            if (!renderedSlotChild.__wxReconcileKey) renderedSlotChild.__wxReconcileKey = 'wk:' + slotItem.wk;
          } else if (renderedSlotChild.nodeType === 11 && renderedSlotChild.childNodes) {
            var rElems = [];
            for (var rci = 0; rci < renderedSlotChild.childNodes.length; rci++) {
              if (renderedSlotChild.childNodes[rci] && renderedSlotChild.childNodes[rci].nodeType === 1) {
                rElems.push(renderedSlotChild.childNodes[rci]);
              }
            }
            for (var rei = 0; rei < rElems.length; rei++) {
              if (!rElems[rei].__wxReconcileKey) {
                rElems[rei].__wxReconcileKey = rElems.length === 1 ? ('wk:' + slotItem.wk) : ('wk:' + slotItem.wk + ':' + rei);
              }
            }
          }
        }
        sfrag.appendChild(renderedSlotChild);
      }
      return sfrag;
    }

    var attrs = vnode.attr || {};
    var handlerOwner = scopeComponent || pageInstance;
    var ownerRoute = (handlerOwner && (handlerOwner.is || handlerOwner.route)) || '';
    var usingComps = getUsingComponents(ownerRoute);
    var bareTag = tag.replace(/^wx-/, '');
    var compRef = usingComps[tag] || usingComps[bareTag];
    if (compRef) {
      var compRoute = resolveCompRoute(ownerRoute, compRef);
      var compWxml = resolveWxmlFn(compRoute);
      if (typeof compWxml === 'function') {
        var nodeId = attrs.id || (pathKey || '0');
        var slotKey = compRoute + '#' + nodeId;
        var compInst = getOrCreateComponentInstance(handlerOwner, compRoute, slotKey, attrs, pageInstance, extClassMap, scopeComponent);
        injectRouteWxss(compRoute, compInst.__styleScopePrefix);
        var compEl = document.createElement(tag.includes('-') ? tag : 'wx-' + tag);
        var cref = { el: compEl };
        compEl.__wxRef = cref;
        compEl.__wxCompInst = compInst;
        compEl.__wxCompSlotKey = slotKey;
        compEl.__wxReconcileKey = 'comp:' + slotKey;
        compInst.__el = compEl;
        compEl.setAttribute('is', compRoute);
        if (compInst.__styleScopePrefix) {
          compEl.setAttribute('data-wx-scope', compInst.__styleScopePrefix.replace(/--$/, ''));
        }
        if (compInst.__mergedDef && compInst.__mergedDef.behaviorNames && compInst.__mergedDef.behaviorNames.indexOf('wx://form-field') >= 0) {
          compEl.__wxFormFieldInst = compInst;
        }
        if (attrs.id) compEl.setAttribute('id', String(attrs.id));
        if (attrs.name) compEl.setAttribute('name', String(attrs.name));
        if (attrs.class) compEl.className = rewriteClassForScope(attrs.class, scopeComponent, extClassMap);
        if (attrs.style) {
          compEl.setAttribute('style', String(attrs.style).replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) {
            return rpxToCss(Number(n));
          }));
        }
        if (compInst.__mergedDef && compInst.__mergedDef.options && compInst.__mergedDef.options.virtualHost) {
          compEl.style.display = 'contents';
        }
        compEl.__wxBaseClass = compEl.getAttribute ? (compEl.getAttribute('class') || '') : (compEl.className || '');
        compEl.__wxBaseStyle = compEl.getAttribute ? (compEl.getAttribute('style') || '') : '';
        if (attrs.animation && typeof attrs.animation === 'object') {
          compEl.__wxAnimObj = attrs.animation;
          applyAnimation(cref, attrs.animation);
        }
        applyHiddenState(compEl, attrs.hidden);
        var compDataset = extractDataset(attrs);
        var compMarks = {};
        Object.keys(attrs).forEach(function (mk) {
          if (mk.indexOf('mark:') === 0) compMarks[mk.slice(5)] = attrs[mk];
        });
        if (Object.keys(compMarks).length) compEl.__wxMarks = compMarks;
        Object.keys(attrs).forEach(function (ck) {
          var cval = attrs[ck];
          if (!((typeof cval === 'string' && cval) || typeof cval === 'function')) return;
          var cm = ck.match(/^(mut-|capture-)?(bind|catch):?([a-zA-Z0-9_-]+)$/);
          if (!cm) return;
          var cWxEv = cm[3].toLowerCase();
          if (cWxEv !== 'tap' && cWxEv !== 'longpress' && cWxEv !== 'touchstart' && cWxEv !== 'touchmove' && cWxEv !== 'touchend' && cWxEv !== 'touchcancel') return;
          var cMod = cm[1] || '';
          var cIsCatch = cm[2] === 'catch';
          var cIsCapture = cMod === 'capture-';
          var cIsMut = cMod === 'mut-';
          var cDomEv = EVENT_MAP[cWxEv] || cWxEv;
          if (cWxEv === 'tap') compEl.setAttribute('data-wx-tap', 'true');
          var cOpts = (cWxEv === 'touchmove' || cWxEv === 'touchstart')
            ? { capture: cIsCapture, passive: !cIsCatch }
            : cIsCapture;
          bindManagedListener(compEl, cDomEv, function (domEvent) {
            if (cIsMut) {
              if (domEvent.__wxMutHandled) return;
              domEvent.__wxMutHandled = true;
            }
            if (cIsCatch) {
              domEvent.stopPropagation();
              if (cWxEv === 'touchmove' && domEvent.cancelable && typeof domEvent.preventDefault === 'function') {
                domEvent.preventDefault();
              }
            }
            if (typeof cval === 'function') {
              invokeWxsEventHandler(cval, handlerOwner, cWxEv, cref.el, compDataset, {});
            } else {
              fireSyntheticEvent(handlerOwner, cval, cWxEv, cref.el, compDataset, {});
            }
          }, cOpts);
        });
        compEl.__wxCompRoot = true;
        if (pageInstance && pageInstance.__mountedComps) {
          pageInstance.__mountedComps.push({
            inst: compInst,
            id: attrs.id ? String(attrs.id) : '',
            className: compEl.className || '',
            route: compRoute,
            tag: bareTag
          });
        }
        compInst.__renderPassId = currentRenderPassId;
        compInst.__renderPassOrder = ++currentRenderPassSeq;
        linkComponentRelations(compInst, compRoute, compAncestors || []);
        var nextAncestors = (compAncestors || []).concat([{ inst: compInst, route: compRoute }]);
        var prevSlotCtx = compInst.__slotCtx;
        compInst.__slotCtx = {
          children: vnode.children || [],
          owner: scopeComponent,
          ancestors: nextAncestors
        };
        try {
          var viewData = compInst.data || {};
          var compPurePat = compInst.__mergedDef && compInst.__mergedDef.options && compInst.__mergedDef.options.pureDataPattern;
          if (compPurePat && typeof compPurePat.test === 'function') {
            var filtered = {};
            Object.keys(viewData).forEach(function (dk) {
              if (!compPurePat.test(dk)) filtered[dk] = viewData[dk];
            });
            viewData = filtered;
          }
          var compVdom = compWxml(viewData, {}, {});
          compEl.appendChild(renderVNode(compVdom, pageInstance, compInst, vnode.children || [], scopeComponent, (pathKey || '0') + '>c', compInst.__extClassMap, nextAncestors, nextAncestors));
        } catch (ce) {
          console.error('Component render error:', compRoute, ce);
          reportDiagnostic('compRender', compRoute + ': ' + (ce && (ce.stack || ce.message) || ce));
        } finally {
          compInst.__slotCtx = prevSlotCtx;
        }
        return compEl;
      } else {
        var missingCompRoot = findUnloadedSubPackageRoot(compRoute);
        if (missingCompRoot && !attemptedSubPackages[missingCompRoot] && global.wx && typeof global.wx.loadSubPackage === 'function') {
          attemptedSubPackages[missingCompRoot] = true;
          global.wx.loadSubPackage({
            root: missingCompRoot,
            success: function () { renderPage(pageInstance); },
            fail: function () { delete attemptedSubPackages[missingCompRoot]; }
          });
        }
        var pageWin = (cfg.page && (cfg.page[pageInstance.route + '.html'] || cfg.page[pageInstance.route]) && (cfg.page[pageInstance.route + '.html'] || cfg.page[pageInstance.route]).window) || {};
        var phMap = pageWin.componentPlaceholder || {};
        var phTag = phMap[tag] || phMap[bareTag] || 'view';
        var phEl = document.createElement(phTag.indexOf('-') >= 0 ? phTag : 'wx-' + phTag);
        if (attrs.class) phEl.className = rewriteClassForScope(attrs.class, scopeComponent, extClassMap);
        return phEl;
      }
    }

    // Real custom elements for built-in WeChat WXML tags
    var elTag = tag;
    var isWebViewTag = (tag === 'wx-web-view' || tag === 'web-view');
    if (isWebViewTag) elTag = 'iframe';
    else if (!tag.includes('-')) elTag = 'wx-' + tag;

    var el = document.createElement(elTag);
    if (isWebViewTag) {
      el.setAttribute('data-wx-web-view', 'true');
      el.className = 'wx-web-view';
    }
    var innerImg = null;
    var innerCtrl = null;
    var innerCanvas = null;
    var innerVideo = null;
    var ref = {
      el: el,
      innerImg: null,
      innerCtrl: null,
      innerVideo: null,
      innerCanvas: null,
      refBar: null,
      sliderValueLabel: null
    };
    el.__wxRef = ref;
    if (attrs['data-sid'] !== undefined && attrs['data-sid'] !== null && attrs['data-sid'] !== '') {
      el.__wxReconcileKey = 'sid:' + String(attrs['data-sid']);
    } else if (attrs.id !== undefined && attrs.id !== null && attrs.id !== '') {
      el.__wxReconcileKey = 'id:' + String(attrs.id);
    } else if (vnode && vnode.key !== undefined && vnode.key !== null) {
      el.__wxReconcileKey = 'vk:' + String(vnode.key);
    }
    if (tag === 'wx-image' || tag === 'wx-cover-image') {
      innerImg = document.createElement('img');
      el.__wxInnerImg = innerImg;
      ref.innerImg = innerImg;
      el.appendChild(innerImg);
    } else if (tag === 'wx-video') {
      innerVideo = document.createElement('video');
      innerVideo.playsInline = true;
      innerVideo.setAttribute('playsinline', '');
      innerVideo.setAttribute('webkit-playsinline', '');
      innerVideo.controls = attrs.controls !== false && attrs.controls !== 'false';
      if (attrs.autoplay === true || attrs.autoplay === 'true') innerVideo.autoplay = true;
      if (attrs.loop === true || attrs.loop === 'true') innerVideo.loop = true;
      if (attrs.muted === true || attrs.muted === 'true') innerVideo.muted = true;
      if (attrs.poster) innerVideo.poster = resolveAssetUrl(String(attrs.poster), ownerRoute);
      if (attrs.src) innerVideo.__wxDeferredSrc = resolveAssetUrl(String(attrs.src), ownerRoute);
      if (attrs.objectFit || attrs['object-fit']) innerVideo.style.objectFit = String(attrs.objectFit || attrs['object-fit']);
      el.__wxVideoEl = innerVideo;
      ref.innerVideo = innerVideo;
      el.appendChild(innerVideo);
    } else if (tag === 'wx-open-data') {
      var odType = attrs.type || '';
      if (odType === 'userNickName') {
        el.textContent = accountInfo.nickname || accountInfo.nickName || '微信用户';
      } else if (odType === 'userAvatarUrl') {
        var avImg = document.createElement('img');
        avImg.style.width = '100%'; avImg.style.height = '100%'; avImg.style.objectFit = 'cover'; avImg.style.borderRadius = 'inherit';
        if (accountInfo.avatarUrl) avImg.src = accountInfo.avatarUrl;
        el.appendChild(avImg);
      } else if (odType === 'userCountry') el.textContent = 'China';
      else if (odType === 'userLanguage') el.textContent = 'zh_CN';
    } else if (tag === 'wx-canvas') {
      innerCanvas = document.createElement('canvas');
      innerCanvas.style.width = '100%';
      innerCanvas.style.height = '100%';
      innerCanvas.style.display = 'block';
      var syncCanvasBacking = function () {
        var dpr = (typeof window !== 'undefined' && window.devicePixelRatio) ? window.devicePixelRatio : 1;
        var rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
        var w = (rect && rect.width) || el.clientWidth || 300;
        var h = (rect && rect.height) || el.clientHeight || 150;
        if (w > 0 && h > 0) {
          innerCanvas.width = Math.round(w * dpr);
          innerCanvas.height = Math.round(h * dpr);
        }
      };
      setTimeout(syncCanvasBacking, 0);
      if (!innerCanvas.createImage) {
        innerCanvas.createImage = function () { return typeof Image === 'function' ? new Image() : {}; };
      }
      if (!innerCanvas.createPath2D) {
        innerCanvas.createPath2D = function (d) {
          if (typeof global.Path2D === 'function') return d !== undefined ? new global.Path2D(d) : new global.Path2D();
          return { addPath: function () {}, moveTo: function () {}, lineTo: function () {}, arc: function () {}, rect: function () {}, closePath: function () {} };
        };
      }
      if (!innerCanvas.requestAnimationFrame) {
        innerCanvas.requestAnimationFrame = typeof global.requestAnimationFrame === 'function'
          ? global.requestAnimationFrame.bind(global)
          : function (cb) { return setTimeout(function () { cb(Date.now()); }, 16); };
      }
      if (!innerCanvas.cancelAnimationFrame) {
        innerCanvas.cancelAnimationFrame = typeof global.cancelAnimationFrame === 'function'
          ? global.cancelAnimationFrame.bind(global)
          : function (id) { clearTimeout(id); };
      }
      if (!innerCanvas.toDataURL) {
        innerCanvas.toDataURL = function () { return 'data:image/png;base64,'; };
      }
      el.__wxCanvasEl = innerCanvas;
      ref.innerCanvas = innerCanvas;
      el.appendChild(innerCanvas);
    } else if (tag === 'wx-input' || tag === 'wx-textarea') {
      el.setAttribute('data-wx-node-key', String(pathKey || '0'));
      innerCtrl = document.createElement(tag === 'wx-input' ? 'input' : 'textarea');
      el.__innerControl = innerCtrl;
      ref.innerCtrl = innerCtrl;
      el.__wxHasValueAttr = (attrs.value !== undefined && attrs.value !== null && attrs.value !== false);
      el.__wxPropValue = el.__wxHasValueAttr ? String(attrs.value) : '';
      el.__wxValue = el.__wxPropValue;
      el.__wxFocusProp = (attrs.focus === true || attrs.focus === 'true');
      var isAutoHeight = tag === 'wx-textarea' && (attrs.autoHeight === true || attrs['auto-height'] === true || attrs['auto-height'] === 'true');
      if (isAutoHeight) el.setAttribute('data-auto-height', 'true');
      bindManagedListener(innerCtrl, 'input', function () {
        var liveEl = ref.el;
        var liveCtrl = ref.innerCtrl;
        liveEl.__wxValue = liveCtrl.value;
        var liveAuto = liveEl.getAttribute && liveEl.getAttribute('data-auto-height') === 'true';
        if (liveAuto && liveCtrl.style) {
          liveCtrl.style.height = 'auto';
          if (liveCtrl.scrollHeight) liveCtrl.style.height = liveCtrl.scrollHeight + 'px';
        }
      });
      if (isAutoHeight) {
        setTimeout(function () {
          var liveCtrl = ref.innerCtrl;
          if (liveCtrl && liveCtrl.scrollHeight && liveCtrl.style) liveCtrl.style.height = liveCtrl.scrollHeight + 'px';
        }, 0);
      }
      var phClsRaw = attrs.placeholderClass || attrs['placeholder-class'] || (tag === 'wx-input' ? 'input-placeholder' : 'textarea-placeholder');
      var phClsScoped = rewriteClassForScope(phClsRaw, scopeComponent, extClassMap);
      if (phClsScoped) {
        phClsScoped.split(/\s+/).forEach(function (c) {
          if (!c) return;
          if (!registeredPhClasses[c]) {
            registeredPhClasses[c] = true;
            if (wxClassDecls[c] && typeof document !== 'undefined' && document.head) {
              var phClsStyleEl = document.getElementById('__wx_ph_styles__');
              if (!phClsStyleEl) {
                phClsStyleEl = document.createElement('style');
                phClsStyleEl.id = '__wx_ph_styles__';
                document.head.appendChild(phClsStyleEl);
              }
              phClsStyleEl.textContent += '[data-wx-ph-cls~="' + c + '"]::placeholder{' + wxClassDecls[c] + '}\n';
            }
          }
        });
        innerCtrl.setAttribute('data-wx-ph-cls', phClsScoped);
      }
      var phStyleRaw = attrs.placeholderStyle || attrs['placeholder-style'] || '';
      if (phStyleRaw && typeof document !== 'undefined' && document.head) {
        var phCss = String(phStyleRaw).replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); });
        global.__wxPhStyleMap = global.__wxPhStyleMap || {};
        var phId = global.__wxPhStyleMap[phCss];
        if (!phId) {
          phId = 'ph_' + (Object.keys(global.__wxPhStyleMap).length + 1);
          global.__wxPhStyleMap[phCss] = phId;
          var phStyleEl = document.getElementById('__wx_ph_styles__');
          if (!phStyleEl) {
            phStyleEl = document.createElement('style');
            phStyleEl.id = '__wx_ph_styles__';
            document.head.appendChild(phStyleEl);
          }
          phStyleEl.textContent += '[data-wx-ph="' + phId + '"]::placeholder{' + phCss + '}\n';
        }
        innerCtrl.setAttribute('data-wx-ph', phId);
      }
      el.appendChild(innerCtrl);
    }
    var dataset = extractDataset(attrs);

    if (tag === 'wx-rich-text' && attrs.nodes) {
      el.__wxRichTextSig = typeof attrs.nodes === 'string' ? attrs.nodes : JSON.stringify(attrs.nodes);
      el.appendChild(renderRichTextNodes(attrs.nodes));
    } else if (tag === 'wx-rich-text') {
      el.__wxRichTextSig = '';
    } else if (tag === 'wx-icon') {
      var iconMap = {
        success: '✓',
        success_no_circle: '✓',
        info: 'ℹ',
        warn: '⚠',
        waiting: '⏱',
        cancel: '✕',
        download: '⬇',
        search: '🔍',
        clear: '✕'
      };
      if (attrs.type && iconMap[attrs.type]) {
        el.textContent = iconMap[attrs.type];
        if (el.classList) el.classList.add('wx-icon-' + attrs.type);
      } else if (attrs.type && el.classList) {
        el.classList.add('wx-icon-' + attrs.type);
      }
      if (attrs.size) el.style.fontSize = String(attrs.size).replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); }) + (/^\d+(?:\.\d+)?$/.test(String(attrs.size)) ? 'px' : '');
      if (attrs.color) el.style.color = attrs.color;
    } else if (tag === 'wx-checkbox' || tag === 'wx-radio' || tag === 'wx-switch') {
      var ctrl = document.createElement('input');
      ctrl.type = (tag === 'wx-radio') ? 'radio' : 'checkbox';
      var isChecked = !!(attrs.checked && attrs.checked !== 'false');
      ctrl.checked = isChecked;
      var swType = (tag === 'wx-switch') ? String(attrs.type || 'switch') : '';
      if (tag === 'wx-switch' && swType === 'checkbox') {
        el.setAttribute('data-type', 'checkbox');
      }
      var baseInnerCls = (tag === 'wx-checkbox') ? 'wx-checkbox-input' : (tag === 'wx-radio' ? 'wx-radio-input' : (swType === 'checkbox' ? 'wx-checkbox-input' : 'wx-switch-input'));
      var checkedInnerCls = baseInnerCls + '-checked';
      ctrl.className = isChecked ? (baseInnerCls + ' ' + checkedInnerCls) : baseInnerCls;
      if (attrs.disabled && attrs.disabled !== 'false') ctrl.disabled = true;
      el.__innerControl = ctrl;
      ref.innerCtrl = ctrl;
      el.__wxChecked = isChecked;
      el.__wxChangeMeta = {
        color: attrs.color || '',
        dataset: dataset,
        handlerOwner: handlerOwner,
        swHandler: attrs.bindchange || attrs['bind:change'] || attrs.catchchange || attrs['catch:change'] || null
      };
      el.setAttribute('data-wx-tap', 'true');
      bindManagedListener(el, 'click', function (ev) {
        var liveCtrl = ref.innerCtrl;
        if (!liveCtrl || (ev && ev.target === liveCtrl)) return;
        if (liveCtrl.disabled) return;
        if (typeof liveCtrl.click === 'function') liveCtrl.click();
      });
      el.__wxValue = (tag === 'wx-switch') ? isChecked : (attrs.value !== undefined ? String(attrs.value) : '');
      if (attrs.color && isChecked) el.style.setProperty(tag === 'wx-switch' ? '--wx-switch-color' : '--wx-check-color', String(attrs.color));
      if (tag === 'wx-switch') {
        el.setAttribute('data-checked', isChecked ? 'true' : 'false');
      }
      bindManagedListener(ctrl, 'change', function () {
        var liveEl = ref.el;
        var liveCtrl = ref.innerCtrl;
        var meta = liveEl.__wxChangeMeta || {};
        liveEl.__wxChecked = liveCtrl.checked;
        liveCtrl.className = liveCtrl.checked ? (baseInnerCls + ' ' + checkedInnerCls) : baseInnerCls;
        if (meta.color) {
          if (liveCtrl.checked) liveEl.style.setProperty(tag === 'wx-switch' ? '--wx-switch-color' : '--wx-check-color', String(meta.color));
          else liveEl.style.removeProperty(tag === 'wx-switch' ? '--wx-switch-color' : '--wx-check-color');
        }
        if (tag === 'wx-switch') {
          liveEl.__wxValue = liveCtrl.checked;
          liveEl.setAttribute('data-checked', liveCtrl.checked ? 'true' : 'false');
          if (meta.swHandler) {
            fireSyntheticEvent(meta.handlerOwner, meta.swHandler, 'change', liveEl, meta.dataset, { value: liveCtrl.checked });
          }
        } else if (tag === 'wx-checkbox') {
          var grp = liveEl.parentNode;
          while (grp && grp.tagName !== 'WX-CHECKBOX-GROUP') grp = grp.parentNode;
          if (grp && typeof grp.__wxUpdateGroup === 'function') grp.__wxUpdateGroup();
        } else if (tag === 'wx-radio') {
          var rgrp = liveEl.parentNode;
          while (rgrp && rgrp.tagName !== 'WX-RADIO-GROUP') rgrp = rgrp.parentNode;
          if (rgrp && typeof rgrp.__wxUpdateGroup === 'function') rgrp.__wxUpdateGroup(liveEl);
        }
      });
      el.appendChild(ctrl);
    } else if (tag === 'wx-slider') {
      var rng = document.createElement('input');
      rng.type = 'range';
      rng.min = attrs.min !== undefined ? String(attrs.min) : '0';
      rng.max = attrs.max !== undefined ? String(attrs.max) : '100';
      rng.step = attrs.step !== undefined ? String(attrs.step) : '1';
      rng.value = attrs.value !== undefined ? String(attrs.value) : rng.min;
      if (attrs.disabled && attrs.disabled !== 'false') rng.disabled = true;
      if (attrs.activeColor || attrs['active-color']) rng.style.accentColor = String(attrs.activeColor || attrs['active-color']);
      el.__innerControl = rng;
      ref.innerCtrl = rng;
      el.__wxValue = Number(rng.value);
      el.__wxSliderMeta = {
        dataset: dataset,
        handlerOwner: handlerOwner,
        changingH: attrs.bindchanging || attrs['bind:changing'] || attrs.catchchanging || null,
        changeH: attrs.bindchange || attrs['bind:change'] || attrs.catchchange || null
      };
      bindManagedListener(rng, 'input', function () {
        var liveEl = ref.el;
        var liveRng = ref.innerCtrl;
        var meta = liveEl.__wxSliderMeta || {};
        liveEl.__wxValue = Number(liveRng.value);
        if (ref.sliderValueLabel) ref.sliderValueLabel.textContent = String(liveEl.__wxValue);
        if (meta.changingH) fireSyntheticEvent(meta.handlerOwner, meta.changingH, 'changing', liveEl, meta.dataset, { value: liveEl.__wxValue });
      });
      bindManagedListener(rng, 'change', function () {
        var liveEl = ref.el;
        var liveRng = ref.innerCtrl;
        var meta = liveEl.__wxSliderMeta || {};
        liveEl.__wxValue = Number(liveRng.value);
        if (ref.sliderValueLabel) ref.sliderValueLabel.textContent = String(liveEl.__wxValue);
        if (meta.changeH) fireSyntheticEvent(meta.handlerOwner, meta.changeH, 'change', liveEl, meta.dataset, { value: liveEl.__wxValue });
      });
      el.appendChild(rng);
      if (attrs.showValue || attrs['show-value']) {
        var valSpan = document.createElement('span');
        valSpan.className = 'wx-slider-value';
        valSpan.textContent = String(el.__wxValue);
        el.__sliderValueLabel = valSpan;
        ref.sliderValueLabel = valSpan;
        el.appendChild(valSpan);
      }
    } else if (tag === 'wx-progress') {
      var pct = Math.max(0, Math.min(100, Number(attrs.percent || 0) || 0));
      var convProgLen = function (v, defVal) {
        if (v === undefined || v === null || v === '') return defVal + 'px';
        var s = String(v);
        if (/rpx/i.test(s)) return s.replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); });
        return (/^-?\d+(?:\.\d+)?$/.test(s) ? (s + 'px') : s);
      };
      var track = document.createElement('div');
      track.className = 'wx-progress-track';
      if (attrs.backgroundColor || attrs['background-color']) track.style.backgroundColor = String(attrs.backgroundColor || attrs['background-color']);
      if (attrs.strokeWidth || attrs['stroke-width']) track.style.height = convProgLen(attrs.strokeWidth || attrs['stroke-width'], 6);
      if (attrs.borderRadius || attrs['border-radius']) track.style.borderRadius = convProgLen(attrs.borderRadius || attrs['border-radius'], 0);
      var fill = document.createElement('div');
      fill.className = 'wx-progress-fill';
      if (attrs.activeColor || attrs['active-color'] || attrs.color) fill.style.backgroundColor = String(attrs.activeColor || attrs['active-color'] || attrs.color);
      var isProgActive = attrs.active === true || attrs.active === 'true';
      var activeMode = String(attrs.activeMode || attrs['active-mode'] || 'backwards');
      var durPerPct = Number(attrs.duration !== undefined ? attrs.duration : 30);
      if (isNaN(durPerPct) || durPerPct < 0) durPerPct = 30;
      var activeEndH = attrs.bindactiveend || attrs['bind:activeend'] || null;
      var progKey = (attrs.id ? ('id:' + attrs.id) : ('path:' + (pathKey || '0')));
      var progOwner = handlerOwner || pageInstance;
      progOwner.__wxProgressPrev = progOwner.__wxProgressPrev || {};
      var startPct = (isProgActive && activeMode === 'forwards' && progOwner.__wxProgressPrev[progKey] !== undefined)
        ? progOwner.__wxProgressPrev[progKey]
        : 0;
      progOwner.__wxProgressPrev[progKey] = pct;
      if (isProgActive) {
        var totalDur = Math.round(Math.abs(pct - startPct) * durPerPct);
        fill.style.width = startPct + '%';
        fill.style.transition = 'width ' + totalDur + 'ms linear';
        setTimeout(function () {
          fill.style.width = pct + '%';
        }, 0);
        if (activeEndH) {
          setTimeout(function () {
            if (ref.el && ref.el.isConnected !== false) {
              fireSyntheticEvent(handlerOwner, activeEndH, 'activeend', ref.el, dataset, { curPercent: pct });
            }
          }, totalDur);
        }
      } else {
        fill.style.width = pct + '%';
      }
      track.appendChild(fill);
      el.appendChild(track);
      if (attrs.showInfo || attrs['show-info']) {
        var pInfo = document.createElement('span');
        pInfo.className = 'wx-progress-info';
        if (attrs.fontSize || attrs['font-size']) pInfo.style.fontSize = convProgLen(attrs.fontSize || attrs['font-size'], 16);
        pInfo.textContent = Math.round(pct) + '%';
        el.appendChild(pInfo);
      }
    }

    var formSubmitHandler = null;
    var phoneNumberHandler = null;
    var realtimePhoneHandler = null;
    var swiperChangeHandler = null;
    var pickerChangeHandler = null;
    var pickerCancelHandler = null;
    var pickerColumnChangeHandler = null;
    var groupChangeHandler = null;
    var scrollHandler = null;
    var scrollUpperHandler = null;
    var scrollLowerHandler = null;
    var refresherPullingHandler = null;
    var refresherRefreshHandler = null;
    var refresherRestoreHandler = null;
    var refresherAbortHandler = null;
    var userInfoHandler = null;
    var agreePrivacyHandler = null;
    var agreePrivacyIsCatch = false;
    var marksObj = {};
    Object.keys(attrs).forEach(function (mk) {
      if (mk.indexOf('mark:') === 0) {
        marksObj[mk.slice(5)] = attrs[mk];
      }
    });
    if (Object.keys(marksObj).length) el.__wxMarks = marksObj;

    var deferredImgSrc = null;
    var imgEventState = null;
    if (innerImg) {
      var imgOwner = handlerOwner;
      var imgSlotKey = (vnode && vnode.key !== undefined && vnode.key !== null ? ('k:' + String(vnode.key) + '|') : '') + String(pathKey || '0');
      var imgSrcVal = (attrs.src !== undefined && attrs.src !== null && attrs.src !== false) ? resolveAssetUrl(String(attrs.src), ownerRoute) : null;
      if (imgOwner && imgSrcVal) {
        imgOwner.__imgEventState = imgOwner.__imgEventState || {};
        imgEventState = imgOwner.__imgEventState[imgSlotKey];
        if (!imgEventState || imgEventState.src !== imgSrcVal) {
          imgEventState = { src: imgSrcVal, loaded: false, errored: false };
          imgOwner.__imgEventState[imgSlotKey] = imgEventState;
        }
      }
    }
    function canFireImgEvent(evType) {
      if ((pageInstance && pageInstance.__unloaded) || (scopeComponent && scopeComponent.__detached)) return false;
      if (!imgEventState) return true;
      if (evType === 'load') {
        if (imgEventState.loaded) return false;
        imgEventState.loaded = true;
        return true;
      }
      if (evType === 'error') {
        if (imgEventState.errored) return false;
        imgEventState.errored = true;
        return true;
      }
      return true;
    }
    Object.keys(attrs).forEach(function (k) {
      var val = attrs[k];
      if (val === undefined || val === null || val === false) return;
      if (k.indexOf('mark:') === 0) return;

      // Event bindings: bindtap, bind:tap, catchtap, catch:tap, mut-bind:..., capture-bind:..., capture-catch:...
      var evMatch = k.match(/^(mut-|capture-)?(bind|catch):?([a-zA-Z0-9_-]+)$/);
      if (evMatch && ((typeof val === 'string' && val) || typeof val === 'function')) {
        var modPrefix = evMatch[1] || '';
        var isCatch = evMatch[2] === 'catch';
        var isCapture = modPrefix === 'capture-';
        var isMut = modPrefix === 'mut-';
        var wxEv = evMatch[3].toLowerCase();
        var domEv = EVENT_MAP[wxEv] || wxEv;
        el.__wxCustomEvents = el.__wxCustomEvents || {};
        el.__wxCustomEvents[wxEv] = { handler: val, isCatch: isCatch, owner: handlerOwner, dataset: dataset };
        if (wxEv === 'tap') el.setAttribute('data-wx-tap', 'true');
        if (tag === 'wx-form' && wxEv === 'submit') { formSubmitHandler = val; return; }
        if (tag === 'wx-button' && wxEv === 'getphonenumber') { phoneNumberHandler = val; return; }
        if (tag === 'wx-button' && wxEv === 'getrealtimephonenumber') { realtimePhoneHandler = val; return; }
        if (tag === 'wx-button' && wxEv === 'getuserinfo') { userInfoHandler = val; return; }
        if (tag === 'wx-button' && wxEv === 'agreeprivacyauthorization') { agreePrivacyHandler = val; agreePrivacyIsCatch = isCatch; return; }
        if (tag === 'wx-swiper' && wxEv === 'change') { swiperChangeHandler = val; return; }
        if (tag === 'wx-swiper' && wxEv === 'animationfinish') { el.__wxSwiperAnimFinish = val; return; }
        if (tag === 'wx-swiper' && wxEv === 'transition') { el.__wxSwiperTransition = val; return; }
        if (tag === 'wx-picker' && wxEv === 'change') { pickerChangeHandler = val; return; }
        if (tag === 'wx-picker' && wxEv === 'cancel') { pickerCancelHandler = val; return; }
        if (tag === 'wx-picker' && wxEv === 'columnchange') { pickerColumnChangeHandler = val; return; }
        if (tag === 'wx-picker-view' && (wxEv === 'change' || wxEv === 'pickstart' || wxEv === 'pickend')) { return; }
        if ((tag === 'wx-checkbox-group' || tag === 'wx-radio-group') && wxEv === 'change') { groupChangeHandler = val; return; }
        if (tag === 'wx-switch' && wxEv === 'change') { return; }
        if (tag === 'wx-slider' && (wxEv === 'change' || wxEv === 'changing')) { return; }
        if (tag === 'wx-scroll-view' && wxEv === 'scroll') { scrollHandler = val; return; }
        if (tag === 'wx-scroll-view' && wxEv === 'scrolltoupper') { scrollUpperHandler = val; return; }
        if (tag === 'wx-scroll-view' && wxEv === 'scrolltolower') { scrollLowerHandler = val; return; }
        if (tag === 'wx-scroll-view' && wxEv === 'refresherpulling') { refresherPullingHandler = val; return; }
        if (tag === 'wx-scroll-view' && wxEv === 'refresherrefresh') { refresherRefreshHandler = val; return; }
        if (tag === 'wx-scroll-view' && wxEv === 'refresherrestore') { refresherRestoreHandler = val; return; }
        if (tag === 'wx-scroll-view' && wxEv === 'refresherabort') { refresherAbortHandler = val; return; }
        if (isWebViewTag && (wxEv === 'load' || wxEv === 'error' || wxEv === 'message')) {
          el.__wxWebViewHandlers = el.__wxWebViewHandlers || { owner: handlerOwner, dataset: dataset };
          el.__wxWebViewHandlers[wxEv] = val;
          if (hasHostBridge()) return;
        }
        var targetEl = (innerImg && (wxEv === 'load' || wxEv === 'error'))
          ? innerImg
          : (innerVideo && (wxEv === 'play' || wxEv === 'pause' || wxEv === 'ended' || wxEv === 'timeupdate' || wxEv === 'error'))
            ? innerVideo
          : (innerCtrl && (wxEv === 'input' || wxEv === 'change' || wxEv === 'focus' || wxEv === 'blur' || wxEv === 'confirm'))
            ? innerCtrl
            : el;
        var listenerOpts = (wxEv === 'touchmove' || wxEv === 'touchstart')
          ? { capture: isCapture, passive: !isCatch }
          : isCapture;
        bindManagedListener(targetEl, domEv, function (domEvent) {
          var liveEl = ref.el;
          var liveCtrl = ref.innerCtrl;
          var liveImg = ref.innerImg;
          var liveVideo = ref.innerVideo;
          if (wxEv === 'confirm' && domEvent.key !== 'Enter') return;
          if (tag === 'wx-button' && liveEl.__wxDisabled) return;
          if (isMut) {
            if (domEvent.__wxMutHandled) return;
            domEvent.__wxMutHandled = true;
          }
          if (isCatch) {
            domEvent.stopPropagation();
            if (wxEv === 'touchmove' && domEvent.cancelable && typeof domEvent.preventDefault === 'function') {
              domEvent.preventDefault();
            }
          }
          var detail = {};
          if (liveCtrl) detail.value = liveCtrl.value;
          if (liveImg && wxEv === 'load') {
            detail.width = liveImg.naturalWidth || 0;
            detail.height = liveImg.naturalHeight || 0;
          }
          if (liveVideo && wxEv === 'timeupdate') {
            detail.currentTime = liveVideo.currentTime || 0;
            detail.duration = liveVideo.duration || 0;
          }
          if (isWebViewTag && (wxEv === 'load' || wxEv === 'error')) {
            detail.src = liveEl.__wxWebViewSrc || liveEl.getAttribute('src') || '';
          }
          if (wxEv === 'animationstart' || wxEv === 'animationiteration' || wxEv === 'animationend') {
            detail.animationName = domEvent.animationName || '';
            detail.elapsedTime = domEvent.elapsedTime || 0;
          }
          if (wxEv === 'transitionend') {
            detail.animationName = domEvent.propertyName || '';
            detail.propertyName = domEvent.propertyName || '';
            detail.elapsedTime = domEvent.elapsedTime || 0;
          }
          if (liveImg && (wxEv === 'load' || wxEv === 'error')) {
            if (wxEv === 'error' && liveImg.__wxGifFallbackUrl && liveImg.getAttribute && liveImg.getAttribute('src') !== liveImg.__wxGifFallbackUrl) {
              return;
            }
            if (!canFireImgEvent(wxEv)) return;
          }
          if (typeof val === 'function') {
            invokeWxsEventHandler(val, handlerOwner, wxEv, liveEl, dataset, detail);
          } else {
            fireSyntheticEvent(handlerOwner, val, wxEv, liveEl, dataset, detail);
          }
        }, listenerOpts);
        return;
      }

      if (k === 'class') {
        var scopedCls = rewriteClassForScope(val, scopeComponent, extClassMap);
        el.className = isWebViewTag ? ('wx-web-view' + (scopedCls ? ' ' + scopedCls : '')) : scopedCls;
      } else if (k === 'style') {
        el.setAttribute('style', String(val).replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) {
          return rpxToCss(Number(n));
        }));
      } else if (k === 'animation') {
        // Applied after style below via applyAnimation.
      } else if (k === 'hidden') {
        // Applied after style below so display:none !important always wins.
      } else if (k === 'src' && innerImg) {
        var resolvedImgSrc = resolveAssetUrl(String(val), ownerRoute);
        var proxiedImgSrc = maybeProxyRemoteGifUrl(resolvedImgSrc);
        deferredImgSrc = proxiedImgSrc;
        if (proxiedImgSrc !== resolvedImgSrc) {
          innerImg.__wxGifFallbackUrl = resolvedImgSrc;
        } else {
          delete innerImg.__wxGifFallbackUrl;
        }
      } else if (k === 'mode' && innerImg) {
        var mStr = String(val);
        el.setAttribute('data-mode', mStr);
        innerImg.style.width = '';
        innerImg.style.height = '';
        innerImg.style.objectFit = '';
        innerImg.style.objectPosition = '';
        if (mStr === 'aspectFill') innerImg.style.objectFit = 'cover';
        else if (mStr === 'aspectFit') innerImg.style.objectFit = 'contain';
        else if (mStr === 'scaleToFill') innerImg.style.objectFit = 'fill';
        else if (mStr === 'widthFix') { innerImg.style.width = '100%'; innerImg.style.height = 'auto'; }
        else if (mStr === 'heightFix') { innerImg.style.width = 'auto'; innerImg.style.height = '100%'; }
        else if (/^(top|bottom|center|left|right|top left|top right|bottom left|bottom right)$/.test(mStr)) {
          innerImg.style.objectFit = 'none';
          innerImg.style.objectPosition = mStr;
        }
      } else if (k === 'src' && elTag === 'iframe') {
        var trimmedWvSrc = String(val || '').trim();
        if (!trimmedWvSrc) {
          el.__wxWebViewSrc = '';
          el.removeAttribute('src');
        } else {
          var resolvedWvSrc = resolveAssetUrl(trimmedWvSrc, ownerRoute);
          el.__wxWebViewSrc = resolvedWvSrc;
          if (!hasHostBridge()) {
            el.setAttribute('src', resolvedWvSrc);
          }
        }
      } else if (k === 'value' && innerCtrl) {
        innerCtrl.value = String(val);
        el.__wxValue = String(val);
      } else if (k === 'placeholder' && innerCtrl) {
        innerCtrl.placeholder = String(val);
      } else if (k === 'maxlength' && innerCtrl) {
        var maxl = Number(val);
        if (maxl > 0) innerCtrl.maxLength = maxl;
      } else if (k === 'password' && innerCtrl && tag === 'wx-input') {
        innerCtrl.type = 'password';
      } else if (k === 'type' && innerCtrl && tag === 'wx-input') {
        innerCtrl.type = (val === 'digit' || val === 'number') ? 'number' : String(val);
      } else if (k === 'disabled' && innerCtrl && (val === true || val === 'true')) {
        innerCtrl.disabled = true;
      } else if (k === 'focus' && innerCtrl && (val === true || val === 'true')) {
        el.__wxPendingFocus = true;
      } else if (k === 'url' && tag === 'wx-navigator') {
        el.setAttribute('data-wx-tap', 'true');
        el.__wxNavMeta = {
          navType: attrs.openType || attrs['open-type'] || 'navigate',
          targetUrl: String(val),
          delta: Number(attrs.delta || 1) || 1
        };
        bindManagedListener(el, 'click', function () {
          var m = ref.el.__wxNavMeta;
          if (!m) return;
          if (m.navType === 'redirect') global.wx.redirectTo({ url: m.targetUrl });
          else if (m.navType === 'switchTab') global.wx.switchTab({ url: m.targetUrl });
          else if (m.navType === 'reLaunch') global.wx.reLaunch({ url: m.targetUrl });
          else if (m.navType === 'navigateBack') global.wx.navigateBack({ delta: m.delta });
          else if (m.navType === 'exit') global.wx.exitMiniProgram({});
          else global.wx.navigateTo({ url: m.targetUrl });
        });
      } else {
        el.setAttribute(k, val === true ? '' : String(val));
      }
    });

    if (innerImg && deferredImgSrc !== null) {
      innerImg.__wxDeferredSrc = deferredImgSrc;
      if (innerImg.__wxGifFallbackUrl) {
        bindManagedListener(innerImg, 'error', function () {
          var liveImg = ref.innerImg;
          if (!liveImg || !liveImg.__wxGifFallbackUrl) return;
          var fb = liveImg.__wxGifFallbackUrl;
          delete liveImg.__wxGifFallbackUrl;
          if (liveImg.getAttribute && liveImg.getAttribute('src') !== fb) {
            liveImg.setAttribute('src', fb);
          }
        });
      }
      var imgFadeIn = attrs.fadeIn === true || attrs['fade-in'] === true || attrs['fade-in'] === 'true';
      if (imgFadeIn) {
        innerImg.style.opacity = '0';
        innerImg.style.transition = 'opacity 0.3s ease';
        bindManagedListener(innerImg, 'load', function () {
          if (ref.innerImg && ref.innerImg.style) ref.innerImg.style.opacity = '1';
        });
      }
      var imgBindLoad = attrs.bindload || attrs['bind:load'] || attrs.catchload || attrs['catch:load'];
      if (imgBindLoad) {
        innerImg.__wxBindLoadMeta = {
          handler: imgBindLoad,
          canFireImgEvent: canFireImgEvent,
          handlerOwner: handlerOwner,
          dataset: dataset,
          ref: ref
        };
      }
    }

    if (tag === 'wx-navigator' && !attrs.url) {
      var navOpenTypeNoUrl = attrs.openType || attrs['open-type'] || '';
      if (navOpenTypeNoUrl === 'navigateBack' || navOpenTypeNoUrl === 'exit') {
        el.setAttribute('data-wx-tap', 'true');
        el.__wxNavMeta = {
          navType: navOpenTypeNoUrl,
          targetUrl: '',
          delta: Number(attrs.delta || 1) || 1
        };
        bindManagedListener(el, 'click', function () {
          var m = ref.el.__wxNavMeta;
          if (!m) return;
          if (m.navType === 'exit') global.wx.exitMiniProgram({});
          else global.wx.navigateBack({ delta: m.delta });
        });
      }
    }

    if (tag === 'wx-scroll-view') {
      var svNodeKey = (scopeComponent ? (scopeComponent.is + ':' + (scopeComponent.__cacheKey || '') + ':') : 'page:') + String(pathKey || '0');
      el.setAttribute('data-wx-scroll-key', svNodeKey);
      if (attrs.showScrollbar === false || attrs['show-scrollbar'] === false || attrs['show-scrollbar'] === 'false') {
        el.setAttribute('data-hide-scrollbar', 'true');
      }
      var svEnhanced = attrs.enhanced === true || attrs.enhanced === 'true';
      var svPaging = attrs.pagingEnabled === true || attrs['paging-enabled'] === true || attrs['paging-enabled'] === 'true';
      var svAnimScroll = attrs.scrollWithAnimation === true || attrs['scroll-with-animation'] === true || attrs['scroll-with-animation'] === 'true';
      var svEnableFlex = attrs.enableFlex === true || attrs['enable-flex'] === true || attrs['enable-flex'] === 'true';
      if (svEnhanced) el.setAttribute('data-enhanced', 'true');
      if (svEnableFlex) el.setAttribute('data-enable-flex', 'true');
      if (svAnimScroll) el.style.scrollBehavior = 'smooth';
      var sx = attrs.scrollX === true || attrs['scroll-x'] === true || attrs.scrollX === 'true' || attrs['scroll-x'] === 'true';
      var sy = attrs.scrollY === true || attrs['scroll-y'] === true || attrs.scrollY === 'true' || attrs['scroll-y'] === 'true';
      if (sx && !sy) { el.style.overflowX = 'auto'; el.style.overflowY = 'hidden'; }
      else if (sy && !sx) { el.style.overflowY = 'auto'; el.style.overflowX = 'hidden'; }
      else if (sx && sy) { el.style.overflow = 'auto'; }
      if (svPaging) {
        el.style.scrollSnapType = (sx && !sy) ? 'x mandatory' : 'y mandatory';
      }
      var dragStartH = attrs.binddragstart || attrs['bind:dragstart'] || null;
      var draggingH = attrs.binddragging || attrs['bind:dragging'] || null;
      var dragEndH = attrs.binddragend || attrs['bind:dragend'] || null;
      if (dragStartH || draggingH || dragEndH) {
        bindManagedListener(el, 'touchstart', function () {
          if (dragStartH) fireSyntheticEvent(handlerOwner, dragStartH, 'dragstart', ref.el, dataset, { scrollLeft: ref.el.scrollLeft || 0, scrollTop: ref.el.scrollTop || 0 });
        }, { passive: true });
        bindManagedListener(el, 'touchmove', function () {
          if (draggingH) fireSyntheticEvent(handlerOwner, draggingH, 'dragging', ref.el, dataset, { scrollLeft: ref.el.scrollLeft || 0, scrollTop: ref.el.scrollTop || 0 });
        }, { passive: true });
        bindManagedListener(el, 'touchend', function () {
          if (dragEndH) fireSyntheticEvent(handlerOwner, dragEndH, 'dragend', ref.el, dataset, { scrollLeft: ref.el.scrollLeft || 0, scrollTop: ref.el.scrollTop || 0 });
        }, { passive: true });
      }
      var initTop = Number(attrs.scrollTop !== undefined ? attrs.scrollTop : attrs['scroll-top']);
      var initLeft = Number(attrs.scrollLeft !== undefined ? attrs.scrollLeft : attrs['scroll-left']);
      var intoViewId = attrs.scrollIntoView || attrs['scroll-into-view'];
      var normTop = isNaN(initTop) ? null : initTop;
      var normLeft = isNaN(initLeft) ? null : initLeft;
      var normIntoView = intoViewId ? String(intoViewId) : '';
      var prevSvAttr = (pageInstance && pageInstance.__scrollAttrState) ? pageInstance.__scrollAttrState[svNodeKey] : null;
      var topChanged = normTop !== null && (!prevSvAttr || prevSvAttr.top !== normTop);
      var leftChanged = normLeft !== null && (!prevSvAttr || prevSvAttr.left !== normLeft);
      var intoViewChanged = !!normIntoView && (!prevSvAttr || prevSvAttr.intoView !== normIntoView);
      if (pageInstance) {
        pageInstance.__scrollAttrState = pageInstance.__scrollAttrState || {};
        pageInstance.__scrollAttrState[svNodeKey] = { top: normTop, left: normLeft, intoView: normIntoView };
      }
      if (topChanged || leftChanged || intoViewChanged) {
        el.__wxProgrammaticScroll = true;
        setTimeout(function () {
          var liveEl = ref.el;
          if (!liveEl || liveEl.isConnected === false) return;
          if (topChanged) liveEl.scrollTop = normTop;
          if (leftChanged) liveEl.scrollLeft = normLeft;
          if (intoViewChanged && liveEl.querySelector) {
            try {
              var targetNode = liveEl.querySelector('#' + normIntoView.replace(/"/g, '\\"'));
              if (targetNode && typeof targetNode.scrollIntoView === 'function') {
                targetNode.scrollIntoView({ behavior: svAnimScroll ? 'smooth' : 'auto', block: 'nearest', inline: 'nearest' });
              }
            } catch (_) {}
          }
        }, 0);
      }
      var lastScrollTop = 0;
      var lastScrollLeft = 0;
      var restoreSuppress = null;
      el.__wxRestoreScroll = function (top, left) {
        var liveEl = ref.el;
        var t = Number(top) || 0;
        var l = Number(left) || 0;
        restoreSuppress = { top: t, left: l, until: Date.now() + 300 };
        liveEl.scrollTop = t;
        liveEl.scrollLeft = l;
        var actualTop = liveEl.scrollTop || 0;
        var actualLeft = liveEl.scrollLeft || 0;
        lastScrollTop = actualTop;
        lastScrollLeft = actualLeft;
        restoreSuppress = { top: actualTop, left: actualLeft, until: Date.now() + 300 };
      };
      el.__wxScrollMeta = {
        sx: sx,
        sy: sy,
        dataset: dataset,
        handlerOwner: handlerOwner,
        scrollHandler: scrollHandler,
        scrollUpperHandler: scrollUpperHandler,
        scrollLowerHandler: scrollLowerHandler,
        upperThresh: Number(attrs.upperThreshold !== undefined ? attrs.upperThreshold : (attrs['upper-threshold'] || 50)) || 50,
        lowerThresh: Number(attrs.lowerThreshold !== undefined ? attrs.lowerThreshold : (attrs['lower-threshold'] || 50)) || 50,
        refThresh: Number(attrs.refresherThreshold || attrs['refresher-threshold'] || 45) || 45,
        refresherPullingHandler: refresherPullingHandler,
        refresherRefreshHandler: refresherRefreshHandler,
        refresherRestoreHandler: refresherRestoreHandler,
        refresherAbortHandler: refresherAbortHandler
      };
      if (scrollHandler || scrollUpperHandler || scrollLowerHandler) {
        var svCooldown = false;
        bindManagedListener(el, 'scroll', function () {
          var liveEl = ref.el;
          var m = liveEl.__wxScrollMeta || {};
          var st = liveEl.scrollTop || 0;
          var sl = liveEl.scrollLeft || 0;
          if (restoreSuppress) {
            if (Date.now() <= restoreSuppress.until && Math.abs(st - restoreSuppress.top) <= 1 && Math.abs(sl - restoreSuppress.left) <= 1) {
              lastScrollTop = st;
              lastScrollLeft = sl;
              return;
            }
            restoreSuppress = null;
          }
          var dx = sl - lastScrollLeft;
          var dy = st - lastScrollTop;
          lastScrollTop = st;
          lastScrollLeft = sl;
          if (m.scrollHandler) {
            fireSyntheticEvent(m.handlerOwner, m.scrollHandler, 'scroll', liveEl, m.dataset, {
              scrollLeft: sl, scrollTop: st, scrollHeight: liveEl.scrollHeight || 0, scrollWidth: liveEl.scrollWidth || 0, deltaX: dx, deltaY: dy
            });
          }
          if (!svCooldown) {
            if (m.scrollUpperHandler && ((m.sy && st <= m.upperThresh && dy <= 0) || (m.sx && sl <= m.upperThresh && dx <= 0))) {
              svCooldown = true;
              fireSyntheticEvent(m.handlerOwner, m.scrollUpperHandler, 'scrolltoupper', liveEl, m.dataset, { direction: m.sy ? 'top' : 'left' });
              setTimeout(function () { svCooldown = false; }, 250);
            } else if (m.scrollLowerHandler && ((m.sy && liveEl.scrollHeight > liveEl.clientHeight && st + liveEl.clientHeight >= liveEl.scrollHeight - m.lowerThresh && dy >= 0) || (m.sx && liveEl.scrollWidth > liveEl.clientWidth && sl + liveEl.clientWidth >= liveEl.scrollWidth - m.lowerThresh && dx >= 0))) {
              svCooldown = true;
              fireSyntheticEvent(m.handlerOwner, m.scrollLowerHandler, 'scrolltolower', liveEl, m.dataset, { direction: m.sy ? 'bottom' : 'right' });
              setTimeout(function () { svCooldown = false; }, 250);
            }
          }
        }, { passive: true });
      }
      var refresherEnabled = attrs.refresherEnabled === true || attrs['refresher-enabled'] === true || attrs['refresher-enabled'] === 'true';
      if (refresherEnabled) {
        var refTriggered = attrs.refresherTriggered === true || attrs['refresher-triggered'] === true || attrs['refresher-triggered'] === 'true';
        var refBar = document.createElement('div');
        refBar.className = refTriggered ? 'wx-refresher active' : 'wx-refresher';
        refBar.textContent = refTriggered ? '正在刷新...' : '下拉刷新';
        if (attrs.refresherBackground || attrs['refresher-background']) {
          refBar.style.background = String(attrs.refresherBackground || attrs['refresher-background']);
        }
        el.__wxRefBar = refBar;
        ref.refBar = refBar;
        el.insertBefore(refBar, el.firstChild);
        var pullStartY = 0;
        var pulling = false;
        var lastDy = 0;
        bindManagedListener(el, 'touchstart', function (e) {
          var liveEl = ref.el;
          if ((liveEl.scrollTop || 0) <= 0 && e.touches && e.touches[0]) {
            pullStartY = e.touches[0].clientY;
            pulling = true;
            lastDy = 0;
          }
        }, { passive: true });
        bindManagedListener(el, 'touchmove', function (e) {
          var liveEl = ref.el;
          var liveBar = ref.refBar;
          var m = liveEl.__wxScrollMeta || {};
          if (!pulling || !e.touches || !e.touches[0]) return;
          var dy = e.touches[0].clientY - pullStartY;
          if (dy > 0 && (liveEl.scrollTop || 0) <= 0) {
            lastDy = dy;
            var shown = Math.min(dy * 0.5, 64);
            if (liveBar) {
              liveBar.style.height = shown + 'px';
              liveBar.textContent = dy >= m.refThresh ? '释放立即刷新' : '下拉刷新';
            }
            if (m.refresherPullingHandler) {
              fireSyntheticEvent(m.handlerOwner, m.refresherPullingHandler, 'refresherpulling', liveEl, m.dataset, { dy: dy });
            }
          }
        }, { passive: true });
        bindManagedListener(el, 'touchend', function () {
          var liveEl = ref.el;
          var liveBar = ref.refBar;
          var m = liveEl.__wxScrollMeta || {};
          if (!pulling) return;
          pulling = false;
          if (lastDy >= m.refThresh) {
            if (liveBar) {
              liveBar.className = 'wx-refresher active';
              liveBar.style.height = '';
              liveBar.textContent = '正在刷新...';
            }
            if (m.refresherRefreshHandler) {
              fireSyntheticEvent(m.handlerOwner, m.refresherRefreshHandler, 'refresherrefresh', liveEl, m.dataset, {});
            }
          } else {
            if (liveBar) {
              liveBar.className = 'wx-refresher';
              liveBar.style.height = '';
            }
            if (lastDy > 0 && m.refresherAbortHandler) {
              fireSyntheticEvent(m.handlerOwner, m.refresherAbortHandler, 'refresherabort', liveEl, m.dataset, {});
            } else if (m.refresherRestoreHandler) {
              fireSyntheticEvent(m.handlerOwner, m.refresherRestoreHandler, 'refresherrestore', liveEl, m.dataset, {});
            }
          }
          lastDy = 0;
        }, { passive: true });
      }
    }

    if (tag === 'wx-picker') {
      el.__wxValue = attrs.value;
      el.__wxPickerMeta = {
        attrs: attrs,
        handlerOwner: handlerOwner,
        pickerChangeHandler: pickerChangeHandler,
        pickerCancelHandler: pickerCancelHandler,
        pickerColumnChangeHandler: pickerColumnChangeHandler,
        dataset: dataset
      };
      el.setAttribute('data-wx-tap', 'true');
      bindManagedListener(el, 'click', function () {
        var liveEl = ref.el;
        var m = liveEl.__wxPickerMeta || {};
        var pAttrs = m.attrs || attrs;
        if (pAttrs.disabled === true || pAttrs.disabled === 'true') return;
        openWxPickerOverlay(
          pAttrs,
          liveEl,
          function (newVal) {
            liveEl.__wxValue = newVal;
            fireSyntheticEvent(m.handlerOwner, m.pickerChangeHandler, 'change', liveEl, m.dataset, { value: newVal });
          },
          function () {
            fireSyntheticEvent(m.handlerOwner, m.pickerCancelHandler, 'cancel', liveEl, m.dataset, {});
          },
          function (col, valIdx) {
            fireSyntheticEvent(m.handlerOwner, m.pickerColumnChangeHandler, 'columnchange', liveEl, m.dataset, { column: col, value: valIdx });
          }
        );
      });
    }

    if (tag === 'wx-page-container') {
      // Initialized after children are appended below.
    }

    if (tag === 'wx-movable-view') {
      var mx = Number(attrs.x || 0) || 0;
      var my = Number(attrs.y || 0) || 0;
      var mScaleEnabled = attrs.scale === true || attrs.scale === 'true';
      var mScaleMin = Number(attrs.scaleMin !== undefined ? attrs.scaleMin : (attrs['scale-min'] !== undefined ? attrs['scale-min'] : 0.5)) || 0.5;
      var mScaleMax = Number(attrs.scaleMax !== undefined ? attrs.scaleMax : (attrs['scale-max'] !== undefined ? attrs['scale-max'] : 10)) || 10;
      var mScale = Number(attrs.scaleValue !== undefined ? attrs.scaleValue : (attrs['scale-value'] !== undefined ? attrs['scale-value'] : 1)) || 1;
      mScale = Math.max(mScaleMin, Math.min(mScaleMax, mScale));
      var mDir = String(attrs.direction || 'none');
      var mOutOfBounds = attrs.outOfBounds === true || attrs['out-of-bounds'] === true || attrs['out-of-bounds'] === 'true';
      var mInertia = attrs.inertia === true || attrs.inertia === 'true';
      var mDamping = Number(attrs.damping !== undefined ? attrs.damping : 20);
      if (isNaN(mDamping) || mDamping <= 0) mDamping = 20;
      var mFriction = Number(attrs.friction !== undefined ? attrs.friction : 2);
      if (isNaN(mFriction) || mFriction <= 0) mFriction = 2;
      var mAnim = attrs.animation !== false && attrs.animation !== 'false';
      var mDisabled = attrs.disabled === true || attrs.disabled === 'true';
      var mChangeH = attrs.bindchange || attrs['bind:change'] || null;
      var mScaleH = attrs.bindscale || attrs['bind:scale'] || null;
      var mHTouchH = attrs.bindhtouchmove || attrs['bind:htouchmove'] || attrs.catchhtouchmove || attrs['catch:htouchmove'] || null;
      var mVTouchH = attrs.bindvtouchmove || attrs['bind:vtouchmove'] || attrs.catchvtouchmove || attrs['catch:vtouchmove'] || null;
      el.__wxMovableState = { x: mx, y: my, scale: mScale, rafId: null };
      var getMovableBounds = function (targetEl) {
        if (targetEl && targetEl.parentNode && targetEl.parentNode.getBoundingClientRect && targetEl.getBoundingClientRect) {
          var pRect = targetEl.parentNode.getBoundingClientRect();
          var cRect = targetEl.getBoundingClientRect();
          return {
            minX: 0,
            minY: 0,
            maxX: Math.max(0, (pRect.width || 0) - (cRect.width || 0)),
            maxY: Math.max(0, (pRect.height || 0) - (cRect.height || 0))
          };
        }
        return null;
      };
      var applyMovableTransform = function (nx, ny, sc) {
        var liveEl = ref.el || el;
        liveEl.__wxMovableState.x = nx;
        liveEl.__wxMovableState.y = ny;
        liveEl.__wxMovableState.scale = sc;
        liveEl.style.transform = 'translate3d(' + nx + 'px, ' + ny + 'px, 0)' + (sc && sc !== 1 ? (' scale(' + sc + ')') : '');
      };
      if (mx || my || mScale !== 1) applyMovableTransform(mx, my, mScale);
      if (!mDisabled && (mDir !== 'none' || mScaleEnabled)) {
        var mvStartX = 0, mvStartY = 0, mvBaseX = mx, mvBaseY = my, mvLastX = mx, mvLastY = my;
        var mvVelX = 0, mvVelY = 0, mvLastT = 0, mvActive = false;
        var mvPinching = false, mvPinchStartDist = 0, mvBaseScale = mScale;
        var stopMovableRaf = function () {
          var st = ref.el && ref.el.__wxMovableState;
          if (st && st.rafId && typeof cancelAnimationFrame === 'function') {
            cancelAnimationFrame(st.rafId);
            st.rafId = null;
          }
        };
        bindManagedListener(el, 'touchstart', function (te) {
          stopMovableRaf();
          if (mScaleEnabled && te && te.touches && te.touches.length >= 2) {
            var t0 = te.touches[0], t1 = te.touches[1];
            mvPinching = true;
            mvActive = false;
            mvPinchStartDist = Math.hypot(t1.clientX - t0.clientX, t1.clientY - t0.clientY) || 1;
            mvBaseScale = ref.el.__wxMovableState.scale || 1;
            return;
          }
          var t = te && te.touches && te.touches[0];
          if (!t || mDir === 'none') return;
          mvActive = true;
          mvPinching = false;
          mvStartX = t.clientX;
          mvStartY = t.clientY;
          mvBaseX = ref.el.__wxMovableState.x;
          mvBaseY = ref.el.__wxMovableState.y;
          mvLastX = mvBaseX;
          mvLastY = mvBaseY;
          mvVelX = 0;
          mvVelY = 0;
          mvLastT = Date.now();
        }, { passive: true });
        bindManagedListener(el, 'touchmove', function (te) {
          if (mvPinching && mScaleEnabled && te && te.touches && te.touches.length >= 2) {
            var p0 = te.touches[0], p1 = te.touches[1];
            var dist = Math.hypot(p1.clientX - p0.clientX, p1.clientY - p0.clientY) || 1;
            var nextScale = Math.max(mScaleMin, Math.min(mScaleMax, Number((mvBaseScale * (dist / mvPinchStartDist)).toFixed(3))));
            var st = ref.el.__wxMovableState;
            applyMovableTransform(st.x, st.y, nextScale);
            if (mScaleH) fireSyntheticEvent(handlerOwner, mScaleH, 'scale', ref.el, dataset, { x: st.x, y: st.y, scale: nextScale });
            return;
          }
          if (!mvActive) return;
          var t = te && te.touches && te.touches[0];
          if (!t) return;
          var dx = (mDir === 'vertical') ? 0 : (t.clientX - mvStartX);
          var dy = (mDir === 'horizontal') ? 0 : (t.clientY - mvStartY);
          var nx = mvBaseX + dx;
          var ny = mvBaseY + dy;
          var bounds = getMovableBounds(ref.el);
          var outOfBoundsNow = false;
          if (bounds) {
            if (!mOutOfBounds) {
              nx = Math.max(bounds.minX, Math.min(bounds.maxX, nx));
              ny = Math.max(bounds.minY, Math.min(bounds.maxY, ny));
            } else if (nx < bounds.minX || nx > bounds.maxX || ny < bounds.minY || ny > bounds.maxY) {
              outOfBoundsNow = true;
              if (nx < bounds.minX) nx = bounds.minX + (nx - bounds.minX) * 0.4;
              else if (nx > bounds.maxX) nx = bounds.maxX + (nx - bounds.maxX) * 0.4;
              if (ny < bounds.minY) ny = bounds.minY + (ny - bounds.minY) * 0.4;
              else if (ny > bounds.maxY) ny = bounds.maxY + (ny - bounds.maxY) * 0.4;
            }
          }
          var now = Date.now();
          var dt = Math.max(8, now - mvLastT);
          mvVelX = (nx - mvLastX) / dt * 16;
          mvVelY = (ny - mvLastY) / dt * 16;
          mvLastX = nx;
          mvLastY = ny;
          mvLastT = now;
          applyMovableTransform(nx, ny, ref.el.__wxMovableState.scale);
          if (mHTouchH && Math.abs(dx) > 0) fireSyntheticEvent(handlerOwner, mHTouchH, 'htouchmove', ref.el, dataset, { x: nx, y: ny });
          if (mVTouchH && Math.abs(dy) > 0) fireSyntheticEvent(handlerOwner, mVTouchH, 'vtouchmove', ref.el, dataset, { x: nx, y: ny });
          if (mChangeH) fireSyntheticEvent(handlerOwner, mChangeH, 'change', ref.el, dataset, { x: Math.round(nx), y: Math.round(ny), source: outOfBoundsNow ? 'touch-out-of-bounds' : 'touch' });
        }, { passive: true });
        bindManagedListener(el, 'touchend', function () {
          if (mvPinching) { mvPinching = false; return; }
          if (!mvActive) return;
          mvActive = false;
          var bounds = getMovableBounds(ref.el);
          var nx = ref.el.__wxMovableState.x;
          var ny = ref.el.__wxMovableState.y;
          var isOob = bounds && (nx < bounds.minX || nx > bounds.maxX || ny < bounds.minY || ny > bounds.maxY);
          var hasInertia = mInertia && (Math.abs(mvVelX) > 0.5 || Math.abs(mvVelY) > 0.5);
          if (!isOob && !hasInertia) return;
          var rafFn = typeof requestAnimationFrame === 'function' ? requestAnimationFrame : function (fn) { return setTimeout(fn, 16); };
          var frictionDecay = Math.max(0.75, Math.min(0.96, 1 - mFriction * 0.04));
          var springK = Math.min(0.45, Math.max(0.08, mDamping * 0.01));
          var steps = 0;
          var tick = function () {
            if (!ref.el || ref.el.isConnected === false || steps++ > 120) return;
            var curX = ref.el.__wxMovableState.x;
            var curY = ref.el.__wxMovableState.y;
            var src = 'friction';
            if (hasInertia && !isOob) {
              curX += mvVelX;
              curY += mvVelY;
              mvVelX *= frictionDecay;
              mvVelY *= frictionDecay;
              if (bounds) {
                curX = Math.max(bounds.minX, Math.min(bounds.maxX, curX));
                curY = Math.max(bounds.minY, Math.min(bounds.maxY, curY));
              }
            }
            if (bounds && mOutOfBounds) {
              var tx = Math.max(bounds.minX, Math.min(bounds.maxX, curX));
              var ty = Math.max(bounds.minY, Math.min(bounds.maxY, curY));
              if (Math.abs(tx - curX) > 0.5 || Math.abs(ty - curY) > 0.5) {
                src = 'out-of-bounds';
                curX += (tx - curX) * springK;
                curY += (ty - curY) * springK;
              } else {
                curX = tx;
                curY = ty;
                isOob = false;
              }
            }
            applyMovableTransform(curX, curY, ref.el.__wxMovableState.scale);
            if (mChangeH) fireSyntheticEvent(handlerOwner, mChangeH, 'change', ref.el, dataset, { x: Math.round(curX), y: Math.round(curY), source: src });
            var stillMoving = (Math.abs(mvVelX) > 0.3 || Math.abs(mvVelY) > 0.3 || isOob);
            if (stillMoving && mAnim) {
              ref.el.__wxMovableState.rafId = rafFn(tick);
            } else if (bounds) {
              var fx = Math.max(bounds.minX, Math.min(bounds.maxX, curX));
              var fy = Math.max(bounds.minY, Math.min(bounds.maxY, curY));
              if (fx !== curX || fy !== curY) {
                applyMovableTransform(fx, fy, ref.el.__wxMovableState.scale);
                if (mChangeH) fireSyntheticEvent(handlerOwner, mChangeH, 'change', ref.el, dataset, { x: Math.round(fx), y: Math.round(fy), source: 'out-of-bounds' });
              }
            }
          };
          if (!mAnim && bounds) {
            var cx = Math.max(bounds.minX, Math.min(bounds.maxX, nx));
            var cy = Math.max(bounds.minY, Math.min(bounds.maxY, ny));
            applyMovableTransform(cx, cy, ref.el.__wxMovableState.scale);
            if (mChangeH) fireSyntheticEvent(handlerOwner, mChangeH, 'change', ref.el, dataset, { x: Math.round(cx), y: Math.round(cy), source: isOob ? 'out-of-bounds' : 'friction' });
          } else {
            ref.el.__wxMovableState.rafId = rafFn(tick);
          }
        }, { passive: true });
      }
    }

    if (tag === 'wx-root-portal') {
      var rpEnabled = attrs.enable !== false && attrs.enable !== 'false';
      if (rpEnabled) {
        el.setAttribute('data-wx-portal', 'true');
      }
    }

    if (tag === 'wx-page-meta') {
      var rawPageStyle = attrs.pageStyle || attrs['page-style'] || '';
      if (rawPageStyle && typeof document !== 'undefined' && document.body && (!pageInstance || pageInstance.__lastPageStyle !== rawPageStyle)) {
        if (pageInstance) pageInstance.__lastPageStyle = rawPageStyle;
        document.body.style.cssText += ';' + String(rawPageStyle);
      }
      var rawRootFont = attrs.rootFontSize || attrs['root-font-size'] || '';
      if (rawRootFont && typeof document !== 'undefined' && document.documentElement) {
        document.documentElement.style.fontSize = String(rawRootFont);
      }
    }

    if (tag === 'wx-navigation-bar') {
      var nbTitle = attrs.title ? String(attrs.title) : '';
      var nbFront = String(attrs.frontColor || attrs['front-color'] || '#000000');
      var nbBg = String(attrs.backgroundColor || attrs['background-color'] || '#ffffff');
      var nbHasColor = !!(attrs.frontColor || attrs['front-color'] || attrs.backgroundColor || attrs['background-color']);
      var nbLoading = attrs.loading !== undefined ? (attrs.loading === true || attrs.loading === 'true') : null;
      var nbSig = nbTitle + '|' + (nbHasColor ? (nbFront + '|' + nbBg) : '') + '|' + String(nbLoading);
      if (!pageInstance || pageInstance.__lastNavBarSig !== nbSig) {
        if (pageInstance) pageInstance.__lastNavBarSig = nbSig;
        if (nbTitle) sendToHost('setNavigationBarTitle', { title: nbTitle });
        if (nbHasColor) sendToHost('setNavigationBarColor', { frontColor: nbFront, backgroundColor: nbBg });
        if (nbLoading !== null) sendToHost(nbLoading ? 'showNavigationBarLoading' : 'hideNavigationBarLoading', {});
      }
    }

    el.__wxBaseClass = el.getAttribute ? (el.getAttribute('class') || '') : (el.className || '');
    el.__wxBaseStyle = el.getAttribute ? (el.getAttribute('style') || '') : '';
    if (attrs.animation && typeof attrs.animation === 'object') {
      el.__wxAnimObj = attrs.animation;
      applyAnimation(ref, attrs.animation);
    }
    applyHiddenState(el, attrs.hidden);

    if (tag === 'wx-form' && formSubmitHandler) {
      el.__wxFormMeta = {
        handlerOwner: handlerOwner,
        formSubmitHandler: formSubmitHandler,
        dataset: dataset
      };
      el.__wxOnFormSubmit = function (buttonEl) {
        var liveEl = ref.el;
        var m = liveEl.__wxFormMeta || {};
        var fn = m.handlerOwner && (m.handlerOwner[m.formSubmitHandler] || (m.handlerOwner.methods && m.handlerOwner.methods[m.formSubmitHandler]));
        if (typeof fn === 'function') {
          var formValues = collectFormValues(liveEl);
          try {
            fn.call(m.handlerOwner, {
              type: 'submit',
              timeStamp: Date.now(),
              target: { id: liveEl.id || '', dataset: m.dataset },
              currentTarget: { id: liveEl.id || '', dataset: m.dataset },
              detail: { value: formValues, target: buttonEl || liveEl }
            });
          } catch (err) { console.error('Form submit error:', err); }
        }
      };
    }

    if (tag === 'wx-label') {
      var labelFor = attrs['for'] || attrs.for || '';
      bindManagedListener(el, 'click', function (domEvent) {
        var liveEl = ref.el;
        if (domEvent && domEvent.__wxLabelForwarded) return;
        var liveFor = (liveEl.getAttribute && liveEl.getAttribute('for')) || labelFor || '';
        var target = null;
        var scopeRoot = liveEl.parentNode;
        while (scopeRoot && !scopeRoot.__wxCompRoot && scopeRoot.tagName !== 'WX-PAGE') {
          scopeRoot = scopeRoot.parentNode;
        }
        if (liveFor) {
          var forStr = String(liveFor);
          if (scopeRoot && typeof scopeRoot.querySelector === 'function') {
            try { target = scopeRoot.querySelector('[id="' + forStr.replace(/"/g, '\\"') + '"]'); } catch (_) {}
          }
          if (!target && (!scopeRoot || !scopeRoot.__wxCompRoot) && typeof document.getElementById === 'function') {
            target = document.getElementById(forStr);
          }
        } else if (typeof liveEl.querySelector === 'function') {
          target = liveEl.querySelector('wx-button, wx-checkbox, wx-radio, wx-switch');
        }
        if (target && target !== liveEl && (!target.contains || !target.contains(domEvent.target))) {
          var clickTarget = target.__innerControl || target;
          if (typeof clickTarget.click === 'function') {
            clickTarget.click();
          } else if (typeof clickTarget.dispatchEvent === 'function' && typeof Event === 'function') {
            var ev = new Event('click', { bubbles: true, cancelable: true });
            ev.__wxLabelForwarded = true;
            clickTarget.dispatchEvent(ev);
          }
        }
      });
    }

    var hoverClsRaw = attrs.hoverClass || attrs['hover-class'];
    var hoverStopProp = attrs.hoverStopPropagation === true || attrs['hover-stop-propagation'] === true || attrs['hover-stop-propagation'] === 'true';
    if ((tag === 'wx-view' || tag === 'wx-navigator' || tag === 'wx-button' || tag === 'wx-cover-view') && ((hoverClsRaw && hoverClsRaw !== 'none') || hoverStopProp)) {
      var scopedHoverCls = (hoverClsRaw && hoverClsRaw !== 'none') ? rewriteClassForScope(hoverClsRaw, scopeComponent, extClassMap) : '';
      var hoverTokens = scopedHoverCls ? scopedHoverCls.split(/\s+/).filter(Boolean) : [];
      var hasStartAttr = attrs.hoverStartTime !== undefined || attrs['hover-start-time'] !== undefined;
      var hasStayAttr = attrs.hoverStayTime !== undefined || attrs['hover-stay-time'] !== undefined;
      var hStartMs = hasStartAttr ? Number(attrs.hoverStartTime !== undefined ? attrs.hoverStartTime : attrs['hover-start-time']) : 0;
      var hStayMs = hasStayAttr ? Number(attrs.hoverStayTime !== undefined ? attrs.hoverStayTime : attrs['hover-stay-time']) : 0;
      if (isNaN(hStartMs) || hStartMs < 0) hStartMs = 50;
      if (isNaN(hStayMs) || hStayMs < 0) hStayMs = 400;
      el.__wxHoverMeta = {
        tokens: hoverTokens,
        stopProp: hoverStopProp,
        startMs: hStartMs,
        stayMs: hStayMs,
        startTimer: null,
        stayTimer: null
      };
      var applyHoverTokens = function (liveEl, hm) {
        if (liveEl.classList && hm.tokens && hm.tokens.length) {
          hm.tokens.forEach(function (c) { liveEl.classList.add(c); });
        }
      };
      var removeHoverTokens = function (liveEl, hm) {
        if (liveEl.classList && hm.tokens && hm.tokens.length) {
          hm.tokens.forEach(function (c) { liveEl.classList.remove(c); });
        }
      };
      var addHover = function (ev) {
        var liveEl = ref.el;
        var hm = liveEl.__wxHoverMeta || {};
        if (hm.stopProp && ev && ev.stopPropagation) ev.stopPropagation();
        if (!hm.tokens || !hm.tokens.length) return;
        if (hm.stayTimer) { clearTimeout(hm.stayTimer); hm.stayTimer = null; }
        if (hm.startTimer) { clearTimeout(hm.startTimer); hm.startTimer = null; }
        if (hm.startMs <= 0) {
          applyHoverTokens(liveEl, hm);
        } else {
          hm.startTimer = setTimeout(function () {
            hm.startTimer = null;
            applyHoverTokens(liveEl, hm);
          }, hm.startMs);
        }
      };
      var cancelHoverMove = function () {
        var liveEl = ref.el;
        var hm = liveEl.__wxHoverMeta || {};
        if (hm.startTimer) { clearTimeout(hm.startTimer); hm.startTimer = null; }
        if (hm.stayTimer) { clearTimeout(hm.stayTimer); hm.stayTimer = null; }
        removeHoverTokens(liveEl, hm);
      };
      var remHover = function () {
        var liveEl = ref.el;
        var hm = liveEl.__wxHoverMeta || {};
        if (!hm.tokens || !hm.tokens.length) return;
        if (hm.startTimer) { clearTimeout(hm.startTimer); hm.startTimer = null; }
        if (hm.stayTimer) { clearTimeout(hm.stayTimer); hm.stayTimer = null; }
        if (hm.stayMs <= 0) {
          removeHoverTokens(liveEl, hm);
        } else {
          hm.stayTimer = setTimeout(function () {
            hm.stayTimer = null;
            removeHoverTokens(liveEl, hm);
          }, hm.stayMs);
        }
      };
      bindManagedListener(el, 'touchstart', addHover, { passive: true });
      bindManagedListener(el, 'touchmove', cancelHoverMove, { passive: true });
      bindManagedListener(el, 'touchend', remHover, { passive: true });
      bindManagedListener(el, 'touchcancel', cancelHoverMove, { passive: true });
      bindManagedListener(el, 'mousedown', addHover);
      bindManagedListener(el, 'mouseup', remHover);
    }

    if (tag === 'wx-button') {
      el.__wxDisabled = (attrs.disabled === true || attrs.disabled === 'true');
      if (!el.__wxDisabled) {
        el.setAttribute('data-wx-tap', 'true');
      }
      if (attrs.loading === true || attrs.loading === 'true') {
        var spin = document.createElement('span');
        spin.className = 'wx-button-loading';
        el.appendChild(spin);
      }
      var openType = attrs.openType || attrs['open-type'] || '';
      el.__wxButtonMeta = {
        handlerOwner: handlerOwner,
        dataset: dataset,
        phoneNumberHandler: phoneNumberHandler,
        realtimePhoneHandler: realtimePhoneHandler,
        userInfoHandler: userInfoHandler,
        agreePrivacyHandler: agreePrivacyHandler,
        agreePrivacyIsCatch: agreePrivacyIsCatch
      };
      if (openType === 'getPhoneNumber' || openType === 'getRealtimePhoneNumber') {
        bindManagedListener(el, 'click', function () {
          var liveEl = ref.el;
          var bm = liveEl.__wxButtonMeta || {};
          if (liveEl.__wxDisabled || liveEl.__wxPhonePending) return;
          liveEl.__wxPhonePending = true;
          if (liveEl.__wxPhonePendingTimer) clearTimeout(liveEl.__wxPhonePendingTimer);
          liveEl.__wxPhonePendingTimer = setTimeout(function () {
            liveEl.__wxPhonePending = false;
            liveEl.__wxPhonePendingTimer = null;
          }, 30000);
          reportDiagnostic('getPhoneNumber', 'tap:' + openType);
          sendToHost('getPhoneNumber', { openType: openType }, function (ok, res) {
            liveEl.__wxPhonePending = false;
            if (liveEl.__wxPhonePendingTimer) {
              clearTimeout(liveEl.__wxPhonePendingTimer);
              liveEl.__wxPhonePendingTimer = null;
            }
            reportDiagnostic('getPhoneNumber:res', (ok ? 'ok:' : 'fail:') + ((res && res.errMsg) || ''));
            var handlerName = (openType === 'getRealtimePhoneNumber')
              ? (bm.realtimePhoneHandler || bm.phoneNumberHandler)
              : bm.phoneNumberHandler;
            var fn = handlerName && bm.handlerOwner && (bm.handlerOwner[handlerName] || (bm.handlerOwner.methods && bm.handlerOwner.methods[handlerName]));
            if (typeof fn === 'function') {
              var evType = (openType === 'getRealtimePhoneNumber') ? 'getrealtimephonenumber' : 'getphonenumber';
              var detail = Object.assign(
                { errMsg: ok ? (openType + ':ok') : (openType + ':fail user deny') },
                (res && typeof res === 'object') ? res : {}
              );
              try {
                fn.call(bm.handlerOwner, {
                  type: evType,
                  timeStamp: Date.now(),
                  target: { id: liveEl.id || '', dataset: bm.dataset },
                  currentTarget: { id: liveEl.id || '', dataset: bm.dataset },
                  detail: detail
                });
              } catch (err) {
                console.error('getPhoneNumber handler error:', err);
              }
            }
          });
        });
      }
      if (openType === 'share') {
        bindManagedListener(el, 'click', function () {
          var liveEl = ref.el;
          var bm = liveEl.__wxButtonMeta || {};
          if (liveEl.__wxDisabled) return;
          if (typeof global.__wxNativeShareAppMessage === 'function') {
            global.__wxNativeShareAppMessage({ from: 'button', target: { id: liveEl.id || '', dataset: bm.dataset } });
          }
        });
      } else if (openType === 'openSetting') {
        bindManagedListener(el, 'click', function () {
          var liveEl = ref.el;
          if (liveEl.__wxDisabled) return;
          global.wx.openSetting({});
        });
      } else if (openType === 'getUserInfo') {
        bindManagedListener(el, 'click', function () {
          var liveEl = ref.el;
          var bm = liveEl.__wxButtonMeta || {};
          if (liveEl.__wxDisabled) return;
          global.wx.getUserInfo({
            success: function (res) {
              if (bm.userInfoHandler) fireSyntheticEvent(bm.handlerOwner, bm.userInfoHandler, 'getuserinfo', liveEl, bm.dataset, res);
            }
          });
        });
      } else if (openType === 'agreePrivacyAuthorization') {
        bindManagedListener(el, 'click', function (domEvent) {
          var liveEl = ref.el;
          var bm = liveEl.__wxButtonMeta || {};
          if (liveEl.__wxDisabled) return;
          if (bm.agreePrivacyIsCatch && domEvent && domEvent.stopPropagation) domEvent.stopPropagation();
          privacySettingState.needAuthorization = false;
          resolvePendingPrivacyAuthorizations('agree', liveEl.id || '');
          if (bm.agreePrivacyHandler) {
            fireSyntheticEvent(bm.handlerOwner, bm.agreePrivacyHandler, 'agreeprivacyauthorization', liveEl, bm.dataset, { errMsg: 'agreePrivacyAuthorization:ok' });
          }
        });
      }
      var formType = attrs.formType || attrs['form-type'];
      if (formType === 'submit' || formType === 'reset') {
        bindManagedListener(el, 'click', function () {
          var liveEl = ref.el;
          var cur = liveEl.parentNode;
          while (cur && cur.tagName !== 'WX-FORM') cur = cur.parentNode;
          if (!cur) return;
          if (formType === 'submit' && typeof cur.__wxOnFormSubmit === 'function') {
            cur.__wxOnFormSubmit(liveEl);
          } else if (formType === 'reset') {
            resetFormValues(cur);
          }
        });
      }
    }

    var children = vnode.children || [];
    for (var c = 0; c < children.length; c++) {
      var childEl = renderVNode(children[c], pageInstance, scopeComponent, slotChildren, slotOwner, (pathKey || '0') + '.' + c, extClassMap, compAncestors, slotAncestors);
      if (tag === 'wx-text' && childEl && childEl.nodeType === 3) {
        var needDecode = attrs.decode === true || attrs.decode === 'true';
        var spaceMode = attrs.space || '';
        if (needDecode || spaceMode) {
          childEl.textContent = decodeTextEntities(childEl.textContent, needDecode, spaceMode);
        }
      }
      el.appendChild(childEl);
    }

    if (tag === 'wx-checkbox-group') {
      el.__wxGroupMeta = { handlerOwner: handlerOwner, groupChangeHandler: groupChangeHandler, dataset: dataset };
      var collectChecked = function () {
        var liveEl = ref.el;
        var vals = [];
        if (liveEl.querySelectorAll) {
          var boxes = liveEl.querySelectorAll('wx-checkbox');
          for (var bi = 0; bi < boxes.length; bi++) {
            if (boxes[bi].__wxChecked) vals.push(boxes[bi].__wxValue !== undefined ? boxes[bi].__wxValue : '');
          }
        }
        return vals;
      };
      el.__wxValue = collectChecked();
      el.__wxUpdateGroup = function () {
        var liveEl = ref.el;
        var gm = liveEl.__wxGroupMeta || {};
        var vals = collectChecked();
        liveEl.__wxValue = vals;
        if (gm.groupChangeHandler) fireSyntheticEvent(gm.handlerOwner, gm.groupChangeHandler, 'change', liveEl, gm.dataset, { value: vals });
      };
    } else if (tag === 'wx-radio-group') {
      el.__wxGroupMeta = { handlerOwner: handlerOwner, groupChangeHandler: groupChangeHandler, dataset: dataset };
      var initRadioVal = '';
      if (el.querySelectorAll) {
        var rds = el.querySelectorAll('wx-radio');
        for (var ri = 0; ri < rds.length; ri++) {
          if (rds[ri].__wxChecked) initRadioVal = rds[ri].__wxValue !== undefined ? rds[ri].__wxValue : '';
        }
      }
      el.__wxValue = initRadioVal;
      el.__wxUpdateGroup = function (changedRadio) {
        var liveEl = ref.el;
        var gm = liveEl.__wxGroupMeta || {};
        if (liveEl.querySelectorAll && changedRadio && changedRadio.__wxChecked) {
          var rds2 = liveEl.querySelectorAll('wx-radio');
          for (var ri2 = 0; ri2 < rds2.length; ri2++) {
            if (rds2[ri2] !== changedRadio) {
              rds2[ri2].__wxChecked = false;
              if (rds2[ri2].__innerControl) rds2[ri2].__innerControl.checked = false;
            }
          }
          liveEl.__wxValue = changedRadio.__wxValue !== undefined ? changedRadio.__wxValue : '';
        } else {
          liveEl.__wxValue = '';
        }
        if (gm.groupChangeHandler) fireSyntheticEvent(gm.handlerOwner, gm.groupChangeHandler, 'change', liveEl, gm.dataset, { value: liveEl.__wxValue });
      };
    }

    if (tag === 'wx-swiper') {
      var getLiveSwiperItems = function () {
        var liveEl = ref.el;
        var items = [];
        var container = (liveEl && liveEl.__wxSwiperFrame) ? liveEl.__wxSwiperFrame : liveEl;
        if (container && container.children) {
          for (var i = 0; i < container.children.length; i++) {
            if (container.children[i] && container.children[i].tagName === 'WX-SWIPER-ITEM') {
              items.push(container.children[i]);
            }
          }
        }
        return items;
      };
      var swiperItems = getLiveSwiperItems();
      var slidesWrap = document.createElement('div');
      slidesWrap.className = 'wx-swiper-slides';
      var slideFrame = document.createElement('div');
      slideFrame.className = 'wx-swiper-slide-frame';
      swiperItems.forEach(function (it) { slideFrame.appendChild(it); });
      slidesWrap.appendChild(slideFrame);
      el.appendChild(slidesWrap);
      el.__wxSwiperSlides = slidesWrap;
      el.__wxSwiperFrame = slideFrame;
      ref.swiperSlides = slidesWrap;
      ref.swiperFrame = slideFrame;

      if (swiperItems.length > 0) {
        var activeIdx = 0;
        var targetItemId = attrs.currentItemId !== undefined ? attrs.currentItemId : attrs['current-item-id'];
        if (targetItemId !== undefined && targetItemId !== null && String(targetItemId) !== '') {
          for (var ti = 0; ti < swiperItems.length; ti++) {
            var itemIdAttr = swiperItems[ti].getAttribute('itemId') || swiperItems[ti].getAttribute('item-id') || '';
            if (itemIdAttr === String(targetItemId)) {
              activeIdx = ti;
              break;
            }
          }
        } else if (attrs.current !== undefined && attrs.current !== null && attrs.current !== '') {
          var parsedIdx = Number(attrs.current);
          if (!isNaN(parsedIdx)) {
            activeIdx = Math.max(0, Math.min(swiperItems.length - 1, Math.floor(parsedIdx)));
          }
        }
        var showDots = attrs.indicatorDots === true || attrs['indicator-dots'] === true || attrs['indicator-dots'] === 'true';
        var dotColor = attrs.indicatorColor || attrs['indicator-color'] || 'rgba(0,0,0,.3)';
        var dotActiveColor = attrs.indicatorActiveColor || attrs['indicator-active-color'] || '#000000';
        var isCircular = attrs.circular === true || attrs.circular === 'true';
        var isVertical = attrs.vertical === true || attrs.vertical === 'true';
        if (isVertical) el.setAttribute('data-vertical', 'true');
        var swDuration = Number(attrs.duration !== undefined ? attrs.duration : 500);
        if (isNaN(swDuration) || swDuration < 0) swDuration = 500;
        var swEasingRaw = String(attrs.easingFunction || attrs['easing-function'] || 'default');
        var swEasingMap = {
          'default': 'cubic-bezier(0.25, 0.1, 0.25, 1)',
          'linear': 'linear',
          'easeInCubic': 'cubic-bezier(0.55, 0.055, 0.675, 0.19)',
          'easeOutCubic': 'cubic-bezier(0.215, 0.61, 0.355, 1)',
          'easeInOutCubic': 'cubic-bezier(0.645, 0.045, 0.355, 1)'
        };
        var swEasing = swEasingMap[swEasingRaw] || swEasingMap['default'];
        var dispMulti = Math.max(1, Number(attrs.displayMultipleItems !== undefined ? attrs.displayMultipleItems : (attrs['display-multiple-items'] || 1)) || 1);
        var prevMargin = attrs.previousMargin || attrs['previous-margin'] || '';
        var nextMargin = attrs.nextMargin || attrs['next-margin'] || '';
        var convMargin = function (m) {
          return m ? String(m).replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); }) : '';
        };
        if (prevMargin || nextMargin) {
          if (isVertical) {
            if (prevMargin) slidesWrap.style.paddingTop = convMargin(prevMargin);
            if (nextMargin) slidesWrap.style.paddingBottom = convMargin(nextMargin);
          } else {
            if (prevMargin) slidesWrap.style.paddingLeft = convMargin(prevMargin);
            if (nextMargin) slidesWrap.style.paddingRight = convMargin(nextMargin);
          }
        }
        el.__wxSwiperMeta = {
          swiperChangeHandler: swiperChangeHandler,
          swiperAnimFinishHandler: el.__wxSwiperAnimFinish || null,
          swiperTransitionHandler: el.__wxSwiperTransition || null,
          handlerOwner: handlerOwner,
          dataset: dataset,
          isCircular: isCircular,
          isVertical: isVertical,
          duration: swDuration,
          easing: swEasing,
          displayMultipleItems: dispMulti,
          dotColor: dotColor,
          dotActiveColor: dotActiveColor
        };
        if (showDots && swiperItems.length > 1) {
          var dotsWrap = document.createElement('div');
          dotsWrap.className = 'wx-swiper-dots ' + (isVertical ? 'wx-swiper-dots-vertical' : 'wx-swiper-dots-horizontal');
          for (var di = 0; di < swiperItems.length; di++) {
            var dot = document.createElement('span');
            dot.className = 'wx-swiper-dot' + (di === activeIdx ? ' wx-swiper-dot-active' : '');
            dot.style.backgroundColor = di === activeIdx ? dotActiveColor : dotColor;
            dotsWrap.appendChild(dot);
          }
          el.appendChild(dotsWrap);
        }
        var applySwiperSlides = function (idx, animate) {
          var liveEl = ref.el;
          var sm = liveEl.__wxSwiperMeta || {};
          var frame = liveEl.__wxSwiperFrame || ref.swiperFrame;
          var items = getLiveSwiperItems();
          var multi = sm.displayMultipleItems || 1;
          for (var k = 0; k < items.length; k++) {
            var itemEl = items[k];
            itemEl.style.display = 'block';
            itemEl.style.flexShrink = '0';
            itemEl.style.width = (!sm.isVertical && multi > 1) ? (100 / multi + '%') : '100%';
            itemEl.style.height = (sm.isVertical && multi > 1) ? (100 / multi + '%') : '100%';
          }
          if (frame && frame.style) {
            var durMs = animate === false ? 0 : (typeof sm.duration === 'number' ? sm.duration : 500);
            frame.style.transition = durMs > 0 ? ('transform ' + durMs + 'ms ' + (sm.easing || 'cubic-bezier(0.25, 0.1, 0.25, 1)')) : 'none';
            var pct = -(idx * (100 / multi));
            frame.style.transform = sm.isVertical ? ('translate3d(0, ' + pct + '%, 0)') : ('translate3d(' + pct + '%, 0, 0)');
          }
          if (liveEl && liveEl.querySelectorAll) {
            var dots = liveEl.querySelectorAll('.wx-swiper-dot');
            for (var dk = 0; dk < dots.length; dk++) {
              dots[dk].className = 'wx-swiper-dot' + (dk === idx ? ' wx-swiper-dot-active' : '');
              dots[dk].style.backgroundColor = dk === idx ? (sm.dotActiveColor || dotActiveColor) : (sm.dotColor || dotColor);
            }
          }
        };
        el.__wxApplySwiperSlides = applySwiperSlides;
        applySwiperSlides(activeIdx, false);

        var swiperKey = (attrs.id ? ('id:' + attrs.id) : ('path:' + (pathKey || '0')));
        var stateOwner = handlerOwner || pageInstance;
        stateOwner.__swiperState = stateOwner.__swiperState || {};
        stateOwner.__swiperTimers = stateOwner.__swiperTimers || {};
        if (stateOwner.__swiperTimers[swiperKey]) {
          clearInterval(stateOwner.__swiperTimers[swiperKey]);
          delete stateOwner.__swiperTimers[swiperKey];
        }
        var prevIdx = stateOwner.__swiperState[swiperKey];
        stateOwner.__swiperState[swiperKey] = activeIdx;
        el.__wxSwiperActiveIdx = activeIdx;

        var fireSwiperChange = function (idx, source) {
          var liveEl = ref.el;
          var sm = liveEl.__wxSwiperMeta || {};
          if (!sm.swiperChangeHandler) return;
          var fn = sm.handlerOwner && (sm.handlerOwner[sm.swiperChangeHandler] || (sm.handlerOwner.methods && sm.handlerOwner.methods[sm.swiperChangeHandler]));
          if (typeof fn !== 'function') return;
          var items = getLiveSwiperItems();
          var slideEl = items[idx];
          var slideItemId = (slideEl && (slideEl.getAttribute('itemId') || slideEl.getAttribute('item-id'))) || '';
          try {
            fn.call(sm.handlerOwner, {
              type: 'change',
              timeStamp: Date.now(),
              target: { id: liveEl.id || '', dataset: sm.dataset },
              currentTarget: { id: liveEl.id || '', dataset: sm.dataset },
              detail: { current: idx, currentItemId: slideItemId, source: source }
            });
          } catch (err) { console.error('Swiper change handler error:', err); }
        };

        var scheduleSwiperAnimFinish = function (idx, source) {
          var liveEl = ref.el;
          var sm = liveEl.__wxSwiperMeta || {};
          if (!sm.swiperAnimFinishHandler) return;
          var durMs = typeof sm.duration === 'number' ? sm.duration : 500;
          var items = getLiveSwiperItems();
          var slideEl = items[idx];
          var sid = (slideEl && (slideEl.getAttribute('itemId') || slideEl.getAttribute('item-id'))) || '';
          if (liveEl.__wxSwiperFinishTimer) clearTimeout(liveEl.__wxSwiperFinishTimer);
          liveEl.__wxSwiperFinishTimer = setTimeout(function () {
            liveEl.__wxSwiperFinishTimer = null;
            fireSyntheticEvent(sm.handlerOwner, sm.swiperAnimFinishHandler, 'animationfinish', liveEl, sm.dataset, { current: idx, currentItemId: sid, source: source });
          }, durMs);
        };

        if (prevIdx !== undefined && prevIdx !== activeIdx) {
          setTimeout(function () {
            if (swiperChangeHandler) fireSwiperChange(activeIdx, '');
            scheduleSwiperAnimFinish(activeIdx, '');
          }, 0);
        }

        if ((attrs.autoplay === true || attrs.autoplay === 'true') && swiperItems.length > 1) {
          var intervalMs = Math.max(500, Number(attrs.interval || 5000) || 5000);
          var timerId = setInterval(function () {
            var liveEl = ref.el;
            if (!liveEl || !liveEl.parentNode) { clearInterval(timerId); return; }
            var items = getLiveSwiperItems();
            if (!items.length) return;
            var cur = stateOwner.__swiperState[swiperKey] || 0;
            var next = (cur + 1) % items.length;
            stateOwner.__swiperState[swiperKey] = next;
            applySwiperSlides(next, true);
            fireSwiperChange(next, 'autoplay');
            scheduleSwiperAnimFinish(next, 'autoplay');
          }, intervalMs);
          stateOwner.__swiperTimers[swiperKey] = timerId;
        }

        var touchStartX = 0, touchStartY = 0, swDragging = false;
        bindManagedListener(el, 'touchstart', function (te) {
          var t = te && te.touches && te.touches[0];
          if (!t) return;
          touchStartX = t.clientX;
          touchStartY = t.clientY;
          swDragging = true;
        }, { passive: true });
        bindManagedListener(el, 'touchmove', function (te) {
          if (!swDragging) return;
          var liveEl = ref.el;
          var sm = liveEl.__wxSwiperMeta || {};
          var frame = liveEl.__wxSwiperFrame || ref.swiperFrame;
          var t = te && te.touches && te.touches[0];
          if (!t) return;
          var dx = t.clientX - touchStartX;
          var dy = t.clientY - touchStartY;
          var cur = stateOwner.__swiperState[swiperKey] || 0;
          var multi = sm.displayMultipleItems || 1;
          var basePct = -(cur * (100 / multi));
          if (frame && frame.style) {
            frame.style.transition = 'none';
            frame.style.transform = sm.isVertical
              ? ('translate3d(0, calc(' + basePct + '% + ' + dy + 'px), 0)')
              : ('translate3d(calc(' + basePct + '% + ' + dx + 'px), 0, 0)');
          }
          if (sm.swiperTransitionHandler) {
            fireSyntheticEvent(sm.handlerOwner, sm.swiperTransitionHandler, 'transition', liveEl, sm.dataset, { dx: dx, dy: dy });
          }
        }, { passive: true });
        bindManagedListener(el, 'touchend', function (te) {
          if (!swDragging) return;
          swDragging = false;
          var liveEl = ref.el;
          var sm = liveEl.__wxSwiperMeta || {};
          var items = getLiveSwiperItems();
          if (!items.length) return;
          var t = te && te.changedTouches && te.changedTouches[0];
          if (!t) return;
          var dx = t.clientX - touchStartX;
          var dy = t.clientY - touchStartY;
          var delta = sm.isVertical ? dy : dx;
          var cross = sm.isVertical ? dx : dy;
          var cur = stateOwner.__swiperState[swiperKey] || 0;
          if (Math.abs(delta) > 40 && Math.abs(delta) > Math.abs(cross)) {
            var next = delta < 0
              ? (sm.isCircular ? (cur + 1) % items.length : Math.min(items.length - 1, cur + 1))
              : (sm.isCircular ? (cur - 1 + items.length) % items.length : Math.max(0, cur - 1));
            if (next !== cur) {
              stateOwner.__swiperState[swiperKey] = next;
              applySwiperSlides(next, true);
              fireSwiperChange(next, 'touch');
              scheduleSwiperAnimFinish(next, 'touch');
              return;
            }
          }
          applySwiperSlides(cur, true);
        }, { passive: true });
      }
    }

    if (tag === 'wx-page-container') {
      var pcShow = attrs.show === true || attrs.show === 'true';
      var pcPos = String(attrs.position || 'bottom');
      var pcDur = Number(attrs.duration !== undefined ? attrs.duration : 300);
      if (isNaN(pcDur) || pcDur < 0) pcDur = 300;
      var pcOverlay = attrs.overlay !== false && attrs.overlay !== 'false';
      var pcRound = attrs.round === true || attrs.round === 'true';
      var pcCloseSlide = attrs.closeOnSlideDown === true || attrs['close-on-slide-down'] === true || attrs['close-on-slide-down'] === 'true';
      var pcOvStyle = attrs.overlayStyle || attrs['overlay-style'] || '';
      var pcCustomStyle = attrs.customStyle || attrs['custom-style'] || '';
      el.setAttribute('data-position', pcPos);
      if (pcRound) el.setAttribute('data-round', 'true');
      if (attrs.zIndex || attrs['z-index']) el.style.zIndex = String(attrs.zIndex || attrs['z-index']);

      var existingChildren = el.childNodes ? Array.prototype.slice.call(el.childNodes) : [];
      var ovEl = null;
      if (pcOverlay) {
        ovEl = document.createElement('div');
        ovEl.className = 'wx-page-container-overlay';
        if (pcOvStyle) ovEl.setAttribute('style', String(pcOvStyle));
        ovEl.style.transitionDuration = pcDur + 'ms';
        el.appendChild(ovEl);
      }
      var contentEl = document.createElement('div');
      contentEl.className = 'wx-page-container-content';
      if (pcCustomStyle) {
        contentEl.setAttribute('style', String(pcCustomStyle).replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); }));
      }
      contentEl.style.transitionDuration = pcDur + 'ms';
      existingChildren.forEach(function (ch) { contentEl.appendChild(ch); });
      el.appendChild(contentEl);
      el.__wxPageContainerOverlay = ovEl;
      el.__wxPageContainerContent = contentEl;
      el.__wxPageContainerMeta = {
        show: pcShow,
        duration: pcDur,
        handlerOwner: handlerOwner,
        dataset: dataset,
        clickOvH: attrs.bindclickoverlay || attrs['bind:clickoverlay'] || null,
        beforeEnterH: attrs.bindbeforeenter || attrs['bind:beforeenter'] || null,
        enterH: attrs.bindenter || attrs['bind:enter'] || null,
        afterEnterH: attrs.bindafterenter || attrs['bind:afterenter'] || null,
        beforeLeaveH: attrs.bindbeforeleave || attrs['bind:beforeleave'] || null,
        leaveH: attrs.bindleave || attrs['bind:leave'] || null,
        afterLeaveH: attrs.bindafterleave || attrs['bind:afterleave'] || null
      };
      el.__wxSetPageContainerShow = function (nextShow) {
        var liveEl = ref.el;
        var m = liveEl.__wxPageContainerMeta || {};
        var durMs = typeof m.duration === 'number' ? m.duration : 300;
        if (liveEl.__wxPcTimer) { clearTimeout(liveEl.__wxPcTimer); liveEl.__wxPcTimer = null; }
        if (nextShow) {
          m.show = true;
          liveEl.style.display = '';
          if (m.beforeEnterH) fireSyntheticEvent(m.handlerOwner, m.beforeEnterH, 'beforeenter', liveEl, m.dataset, {});
          var openFn = function () {
            if (liveEl.classList) liveEl.classList.add('wx-pc-open');
            if (m.enterH) fireSyntheticEvent(m.handlerOwner, m.enterH, 'enter', liveEl, m.dataset, {});
            if (m.afterEnterH) {
              liveEl.__wxPcTimer = setTimeout(function () {
                liveEl.__wxPcTimer = null;
                fireSyntheticEvent(m.handlerOwner, m.afterEnterH, 'afterenter', liveEl, m.dataset, {});
              }, durMs);
            }
          };
          if (typeof requestAnimationFrame === 'function') requestAnimationFrame(openFn);
          else setTimeout(openFn, 0);
        } else {
          m.show = false;
          if (m.beforeLeaveH) fireSyntheticEvent(m.handlerOwner, m.beforeLeaveH, 'beforeleave', liveEl, m.dataset, {});
          if (liveEl.classList) liveEl.classList.remove('wx-pc-open');
          if (m.leaveH) fireSyntheticEvent(m.handlerOwner, m.leaveH, 'leave', liveEl, m.dataset, {});
          liveEl.__wxPcTimer = setTimeout(function () {
            liveEl.__wxPcTimer = null;
            if (!m.show) liveEl.style.display = 'none';
            if (m.afterLeaveH) fireSyntheticEvent(m.handlerOwner, m.afterLeaveH, 'afterleave', liveEl, m.dataset, {});
          }, durMs);
        }
      };
      if (ovEl) {
        bindManagedListener(ovEl, 'click', function () {
          var liveEl = ref.el;
          var m = liveEl.__wxPageContainerMeta || {};
          if (m.clickOvH) fireSyntheticEvent(m.handlerOwner, m.clickOvH, 'clickoverlay', liveEl, m.dataset, {});
          liveEl.__wxSetPageContainerShow(false);
        });
      }
      if (pcCloseSlide) {
        var pcSlideY = 0;
        bindManagedListener(contentEl, 'touchstart', function (te) {
          var t = te && te.touches && te.touches[0];
          if (t) pcSlideY = t.clientY;
        }, { passive: true });
        bindManagedListener(contentEl, 'touchend', function (te) {
          var t = te && te.changedTouches && te.changedTouches[0];
          if (t && (t.clientY - pcSlideY) > 50) {
            ref.el.__wxSetPageContainerShow(false);
          }
        }, { passive: true });
      }
      if (!pcShow) {
        el.style.display = 'none';
      } else {
        el.__wxSetPageContainerShow(true);
      }
    }

    if (tag === 'wx-picker-view') {
      var pvVals = Array.isArray(attrs.value) ? attrs.value.map(function (n) { return Math.max(0, Number(n) || 0); }) : [];
      var pvIndStyle = attrs.indicatorStyle || attrs['indicator-style'] || '';
      var pvMaskStyle = attrs.maskStyle || attrs['mask-style'] || '';
      if (pvIndStyle) el.setAttribute('data-indicator-style', String(pvIndStyle));
      if (pvMaskStyle) el.setAttribute('data-mask-style', String(pvMaskStyle));
      var pvChangeH = attrs.bindchange || attrs['bind:change'] || null;
      var pvPickStartH = attrs.bindpickstart || attrs['bind:pickstart'] || null;
      var pvPickEndH = attrs.bindpickend || attrs['bind:pickend'] || null;
      var pvCols = [];
      if (el.children) {
        for (var pci = 0; pci < el.children.length; pci++) {
          if (el.children[pci] && el.children[pci].tagName === 'WX-PICKER-VIEW-COLUMN') pvCols.push(el.children[pci]);
        }
      }
      var pvSelected = pvCols.map(function (_, idx) { return pvVals[idx] || 0; });
      el.__wxPickerViewValues = pvSelected;
      var pvItemH = 34;
      pvCols.forEach(function (colEl, colIdx) {
        var rawItems = colEl.children ? Array.prototype.slice.call(colEl.children) : [];
        var scroller = document.createElement('div');
        scroller.className = 'wx-picker-col-scroller';
        rawItems.forEach(function (it) { scroller.appendChild(it); });
        colEl.appendChild(scroller);
        colEl.__wxPickerScroller = scroller;
        var items = scroller.children || [];
        var curSel = Math.max(0, Math.min(Math.max(0, items.length - 1), pvSelected[colIdx] || 0));
        pvSelected[colIdx] = curSel;
        var markActive = function (selIdx) {
          for (var ii = 0; ii < items.length; ii++) {
            if (items[ii] && items[ii].classList) {
              if (ii === selIdx) items[ii].classList.add('wx-picker-view-item-active');
              else items[ii].classList.remove('wx-picker-view-item-active');
            }
          }
        };
        markActive(curSel);
        scroller.scrollTop = curSel * pvItemH;
        var picking = false;
        var scrollSnapTimer = null;
        bindManagedListener(scroller, 'touchstart', function () {
          if (!picking) {
            picking = true;
            if (pvPickStartH) fireSyntheticEvent(handlerOwner, pvPickStartH, 'pickstart', ref.el, dataset, {});
          }
        }, { passive: true });
        bindManagedListener(scroller, 'scroll', function () {
          var nextIdx = Math.max(0, Math.min(Math.max(0, items.length - 1), Math.round((scroller.scrollTop || 0) / pvItemH)));
          if (nextIdx !== pvSelected[colIdx]) {
            pvSelected[colIdx] = nextIdx;
            markActive(nextIdx);
            if (pvChangeH) fireSyntheticEvent(handlerOwner, pvChangeH, 'change', ref.el, dataset, { value: pvSelected.slice() });
          }
          if (scrollSnapTimer) clearTimeout(scrollSnapTimer);
          scrollSnapTimer = setTimeout(function () {
            scrollSnapTimer = null;
            if (picking) {
              picking = false;
              if (pvPickEndH) fireSyntheticEvent(handlerOwner, pvPickEndH, 'pickend', ref.el, dataset, {});
            }
          }, 120);
        }, { passive: true });
        bindManagedListener(scroller, 'touchend', function () {
          if (picking) {
            setTimeout(function () {
              if (picking && !scrollSnapTimer) {
                picking = false;
                if (pvPickEndH) fireSyntheticEvent(handlerOwner, pvPickEndH, 'pickend', ref.el, dataset, {});
              }
            }, 60);
          }
        }, { passive: true });
        Array.prototype.forEach.call(items, function (itemEl, itemIdx) {
          bindManagedListener(itemEl, 'click', function () {
            if (pvPickStartH) fireSyntheticEvent(handlerOwner, pvPickStartH, 'pickstart', ref.el, dataset, {});
            pvSelected[colIdx] = itemIdx;
            markActive(itemIdx);
            if (typeof scroller.scrollTo === 'function') {
              scroller.scrollTo({ top: itemIdx * pvItemH, behavior: 'smooth' });
            } else {
              scroller.scrollTop = itemIdx * pvItemH;
            }
            if (pvChangeH) fireSyntheticEvent(handlerOwner, pvChangeH, 'change', ref.el, dataset, { value: pvSelected.slice() });
            if (pvPickEndH) fireSyntheticEvent(handlerOwner, pvPickEndH, 'pickend', ref.el, dataset, {});
          });
        });
      });
      var pvMask = document.createElement('div');
      pvMask.className = 'wx-picker__mask';
      if (pvMaskStyle) pvMask.setAttribute('style', String(pvMaskStyle).replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); }));
      var pvInd = document.createElement('div');
      pvInd.className = 'wx-picker__indicator';
      if (pvIndStyle) pvInd.setAttribute('style', String(pvIndStyle).replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); }));
      el.appendChild(pvMask);
      el.appendChild(pvInd);
      el.__wxPickerMask = pvMask;
      el.__wxPickerInd = pvInd;
    }

    return el;
  }

  // ---- Page Lifecycle & Navigation ----
  function safeDecodeURIComponent(s) {
    try { return decodeURIComponent(s); } catch (_) { return String(s || ''); }
  }

  function splitUrlAndQuery(rawUrl, baseRoute) {
    var parts = String(rawUrl || '').split('?');
    var rawPath = parts[0] || '';
    var route;
    if (baseRoute && rawPath && !rawPath.startsWith('/') && (rawPath.startsWith('./') || rawPath.startsWith('../'))) {
      var dir = baseRoute.indexOf('/') >= 0 ? baseRoute.slice(0, baseRoute.lastIndexOf('/')) : '';
      route = normalizeRoute((dir ? dir + '/' : '') + rawPath);
    } else {
      route = normalizeRoute(rawPath);
    }
    var query = {};
    if (parts[1]) {
      parts[1].split('&').forEach(function (pair) {
        if (!pair) return;
        var eq = pair.indexOf('=');
        if (eq >= 0) {
          query[safeDecodeURIComponent(pair.slice(0, eq))] = safeDecodeURIComponent(pair.slice(eq + 1));
        } else {
          query[safeDecodeURIComponent(pair)] = '';
        }
      });
    }
    return { route: route, query: query };
  }

  function mergeNonNull(target) {
    for (var i = 1; i < arguments.length; i++) {
      var src = arguments[i];
      if (!src || typeof src !== 'object') continue;
      Object.keys(src).forEach(function (k) {
        if (src[k] !== null && src[k] !== undefined) {
          target[k] = src[k];
        }
      });
    }
    return target;
  }

  function resolveThemeValue(val) {
    if (typeof val !== 'string' || val.charAt(0) !== '@') return val;
    var themeMap = cfg.themeConfig && (cfg.themeConfig[currentTheme] || cfg.themeConfig.light);
    if (!themeMap || typeof themeMap !== 'object') return val;
    var key = val.slice(1);
    return themeMap[key] !== undefined ? themeMap[key] : val;
  }

  function applyPageWindowConfig(route) {
    var norm = normalizeRoute(route);
    var globalWin = (cfg.global && cfg.global.window) || {};
    var pageEntry = (cfg.page && (cfg.page[norm + '.html'] || cfg.page[norm])) || {};
    var codeJson = global.__wxAppCode__[norm + '.json'] || global.__wxAppCode__['./' + norm + '.json'] || {};
    var merged = mergeNonNull({}, globalWin, pageEntry.window, codeJson);
    if (merged.navigationBarTitleText) {
      sendToHost('setNavigationBarTitle', { title: merged.navigationBarTitleText });
    }
    var navBg = resolveThemeValue(merged.navigationBarBackgroundColor || '#ffffff');
    var navText = resolveThemeValue(merged.navigationBarTextStyle || 'black');
    if (merged.navigationBarBackgroundColor || merged.navigationBarTextStyle) {
      sendToHost('setNavigationBarColor', {
        backgroundColor: navBg || '#ffffff',
        frontColor: navText === 'white' ? '#ffffff' : '#000000'
      });
    }
    if (typeof document !== 'undefined' && document.body && merged.backgroundColor) {
      var pageBg = resolveThemeValue(merged.backgroundColor);
      if (pageBg && pageBg.charAt(0) !== '@') document.body.style.backgroundColor = pageBg;
    }
    sendToHost('pageRouteChanged', {
      route: norm,
      depth: pageStack.length,
      title: merged.navigationBarTitleText || launchInfo.title || '',
      navigationStyle: merged.navigationStyle || 'default',
      isTabBarPage: isTabBarPage(norm),
      enablePullDownRefresh: !!merged.enablePullDownRefresh,
      backgroundTextStyle: merged.backgroundTextStyle || 'dark',
      disableSwipeBack: !!merged.disableSwipeBack,
      homeButton: merged.homeButton !== false && !isTabBarPage(norm) && pageStack.length === 1
    });
  }

  function isTabBarPage(route) {
    var norm = normalizeRoute(route);
    var list = (cfg.tabBar && Array.isArray(cfg.tabBar.list)) ? cfg.tabBar.list : [];
    for (var i = 0; i < list.length; i++) {
      if (normalizeRoute(list[i] && list[i].pagePath) === norm) return true;
    }
    return false;
  }

  function canReconcileDom(node) {
    return !!(
      node &&
      typeof node.insertBefore === 'function' &&
      typeof node.removeChild === 'function' &&
      typeof node.removeAttribute === 'function' &&
      typeof node.hasAttribute === 'function' &&
      node.childNodes && typeof node.childNodes.length === 'number' &&
      node.attributes && typeof node.attributes.length === 'number'
    );
  }

  function flattenNodes(list) {
    var out = [];
    if (!list) return out;
    for (var i = 0; i < list.length; i++) {
      var n = list[i];
      if (!n) continue;
      if (n.nodeType === 11) {
        var sub = flattenNodes(n.childNodes);
        for (var j = 0; j < sub.length; j++) out.push(sub[j]);
      } else {
        out.push(n);
      }
    }
    return out;
  }

  function flushDeferredMedia(node) {
    if (!node) return;
    if (node.nodeType === 11 && node.childNodes) {
      for (var fi = 0; fi < node.childNodes.length; fi++) {
        flushDeferredMedia(node.childNodes[fi]);
      }
      return;
    }
    if (node.nodeType !== 1) return;
    if (node.__wxDeferredSrc !== undefined) {
      var srcVal = node.__wxDeferredSrc;
      delete node.__wxDeferredSrc;
      if (srcVal !== null && srcVal !== undefined) {
        node.setAttribute('src', srcVal);
        if (node.__wxBindLoadMeta) {
          var meta = node.__wxBindLoadMeta;
          if (node.complete && node.naturalWidth > 0) {
            setTimeout(function () {
              if (!meta.canFireImgEvent('load')) return;
              fireSyntheticEvent(meta.handlerOwner, meta.handler, 'load', meta.ref.el, meta.dataset, {
                width: node.naturalWidth || 0,
                height: node.naturalHeight || 0
              });
            }, 0);
          }
        }
      }
    }
    if (node.__wxPendingFocus) {
      delete node.__wxPendingFocus;
      var ctrl = node.__innerControl;
      if (ctrl && typeof ctrl.focus === 'function') {
        setTimeout(function () { try { ctrl.focus(); } catch (_) {} }, 0);
      }
    }
    if (node.childNodes && node.childNodes.length) {
      for (var ci = 0; ci < node.childNodes.length; ci++) {
        flushDeferredMedia(node.childNodes[ci]);
      }
    }
  }

  function isCompatibleNode(oldNode, newNode) {
    if (!oldNode || !newNode) return false;
    if (oldNode.nodeType === 3 && newNode.nodeType === 3) return true;
    if (oldNode.nodeType === 1 && newNode.nodeType === 1 && oldNode.tagName === newNode.tagName) {
      if (oldNode.__wxCompSlotKey || newNode.__wxCompSlotKey) {
        return oldNode.__wxCompSlotKey === newNode.__wxCompSlotKey && oldNode.__wxCompInst === newNode.__wxCompInst;
      }
      return true;
    }
    return false;
  }

  function syncAttributes(oldEl, newEl, skipStyle, skipAttrs) {
    var skipClass = (oldEl.__wxBaseClass !== undefined && oldEl.__wxBaseClass === newEl.__wxBaseClass);
    var oldAttrs = [];
    if (oldEl.attributes) {
      for (var i = 0; i < oldEl.attributes.length; i++) {
        var a = oldEl.attributes[i];
        if (a && a.name) oldAttrs.push(a.name);
      }
    }
    for (var j = 0; j < oldAttrs.length; j++) {
      var name = oldAttrs[j];
      if (skipAttrs && skipAttrs[name]) continue;
      if (name === 'style' && skipStyle) continue;
      if (name === 'class' && skipClass) continue;
      if (!newEl.hasAttribute(name)) {
        oldEl.removeAttribute(name);
      }
    }
    if (newEl.attributes) {
      for (var k = 0; k < newEl.attributes.length; k++) {
        var na = newEl.attributes[k];
        if (!na || !na.name) continue;
        if (skipAttrs && skipAttrs[na.name]) continue;
        if (na.name === 'style' && skipStyle) continue;
        if (na.name === 'class' && skipClass) continue;
        if (oldEl.getAttribute(na.name) !== na.value) {
          oldEl.setAttribute(na.name, na.value);
        }
      }
    }
    oldEl.__wxBaseClass = newEl.__wxBaseClass;
    oldEl.__wxBaseStyle = newEl.__wxBaseStyle;
  }

  var EXPANDO_META_KEYS = [
    '__wxCustomEvents', '__wxMarks', '__wxCompRoot', '__wxOnFormSubmit',
    '__wxUpdateGroup', '__wxRestoreScroll', '__wxProgrammaticScroll',
    '__wxFormFieldInst', '__wxReconcileKey', '__wxCompSlotKey',
    '__wxNavMeta', '__wxChangeMeta', '__wxSliderMeta', '__wxScrollMeta',
    '__wxPickerMeta', '__wxPageContainerMeta', '__wxFormMeta',
    '__wxHoverMeta', '__wxButtonMeta', '__wxGroupMeta', '__wxSwiperMeta',
    '__wxDisabled', '__wxWebViewSrc', '__wxWebViewHandlers'
  ];

  function reconcileElement(oldEl, newEl) {
    if (newEl.__wxRef) {
      newEl.__wxRef.el = oldEl;
      if (oldEl.__wxInnerImg) newEl.__wxRef.innerImg = oldEl.__wxInnerImg;
      if (oldEl.__innerControl) newEl.__wxRef.innerCtrl = oldEl.__innerControl;
      if (oldEl.__wxVideoEl) newEl.__wxRef.innerVideo = oldEl.__wxVideoEl;
      if (oldEl.__wxCanvasEl) newEl.__wxRef.innerCanvas = oldEl.__wxCanvasEl;
      if (oldEl.__wxRefBar) newEl.__wxRef.refBar = oldEl.__wxRefBar;
      if (oldEl.__sliderValueLabel) newEl.__wxRef.sliderValueLabel = oldEl.__sliderValueLabel;
      oldEl.__wxRef = newEl.__wxRef;
    }

    for (var mi = 0; mi < EXPANDO_META_KEYS.length; mi++) {
      var mk = EXPANDO_META_KEYS[mi];
      if (newEl[mk] !== undefined) oldEl[mk] = newEl[mk];
      else delete oldEl[mk];
    }
    if (newEl.__wxCompInst) {
      oldEl.__wxCompInst = newEl.__wxCompInst;
      newEl.__wxCompInst.__el = oldEl;
    }

    var skipStyle = false;
    var shouldApplyAnimOnOld = false;
    var animSig = function (ao) {
      if (!ao || !Array.isArray(ao.actions)) return '';
      try { return JSON.stringify(ao.actions); } catch (_) { return ''; }
    };
    if (newEl.__wxAnimObj && (oldEl.__wxAnimObj === newEl.__wxAnimObj || animSig(oldEl.__wxAnimObj) === animSig(newEl.__wxAnimObj)) && oldEl.__wxBaseStyle === newEl.__wxBaseStyle) {
      clearAnimationTimers(newEl);
      skipStyle = true;
    } else if (Array.isArray(oldEl.__wxKeyframesAnims) && oldEl.__wxKeyframesAnims.length && oldEl.__wxBaseStyle === newEl.__wxBaseStyle) {
      skipStyle = true;
    } else if (oldEl.tagName === 'WX-MOVABLE-VIEW' && oldEl.__wxMovableState && oldEl.__wxBaseStyle === newEl.__wxBaseStyle) {
      skipStyle = true;
    } else {
      clearAnimationTimers(oldEl);
      clearAnimationTimers(newEl);
      oldEl.__wxAnimObj = newEl.__wxAnimObj || null;
      if (newEl.__wxAnimObj) shouldApplyAnimOnOld = true;
    }

    var prevOpenType = oldEl.tagName === 'WX-BUTTON'
      ? (oldEl.getAttribute('openType') || oldEl.getAttribute('open-type') || '')
      : '';
    var nextOpenType = newEl.tagName === 'WX-BUTTON'
      ? (newEl.getAttribute('openType') || newEl.getAttribute('open-type') || '')
      : '';
    if (oldEl.tagName === 'WX-BUTTON' && prevOpenType !== nextOpenType) {
      oldEl.__wxPhonePending = false;
      if (oldEl.__wxPhonePendingTimer) {
        clearTimeout(oldEl.__wxPhonePendingTimer);
        oldEl.__wxPhonePendingTimer = null;
      }
    }

    syncAttributes(oldEl, newEl, skipStyle);
    syncManagedListeners(oldEl, newEl);
    if (shouldApplyAnimOnOld && newEl.__wxAnimObj) {
      applyAnimation(oldEl.__wxRef || oldEl, newEl.__wxAnimObj);
    }

    var tag = oldEl.tagName;
    if (tag === 'WX-IMAGE' || tag === 'WX-COVER-IMAGE') {
      var oldImg = oldEl.__wxInnerImg;
      var newImg = newEl.__wxInnerImg;
      if (oldImg && newImg) {
        syncAttributes(oldImg, newImg, false, { src: true });
        if (oldImg.style && newImg.style) {
          oldImg.style.width = newImg.style.width || '';
          oldImg.style.height = newImg.style.height || '';
          oldImg.style.objectFit = newImg.style.objectFit || '';
          oldImg.style.objectPosition = newImg.style.objectPosition || '';
        }
        syncManagedListeners(oldImg, newImg);
        var nextSrc = newImg.__wxDeferredSrc !== undefined ? newImg.__wxDeferredSrc : newImg.getAttribute('src');
        var curSrc = oldImg.getAttribute('src');
        var alreadyAtFallback = !!(newImg.__wxGifFallbackUrl && curSrc === newImg.__wxGifFallbackUrl && !oldImg.__wxGifFallbackUrl);
        if (alreadyAtFallback) {
          delete oldImg.__wxGifFallbackUrl;
        } else if (newImg.__wxGifFallbackUrl) {
          oldImg.__wxGifFallbackUrl = newImg.__wxGifFallbackUrl;
        } else {
          delete oldImg.__wxGifFallbackUrl;
        }
        if (nextSrc !== null && nextSrc !== undefined) {
          if (curSrc !== nextSrc && !alreadyAtFallback) {
            oldImg.setAttribute('src', nextSrc);
            if (newImg.__wxBindLoadMeta && oldImg.complete && oldImg.naturalWidth > 0) {
              var bmeta = newImg.__wxBindLoadMeta;
              setTimeout(function () {
                if (!bmeta.canFireImgEvent('load')) return;
                fireSyntheticEvent(bmeta.handlerOwner, bmeta.handler, 'load', bmeta.ref.el, bmeta.dataset, {
                  width: oldImg.naturalWidth || 0,
                  height: oldImg.naturalHeight || 0
                });
              }, 0);
            }
          }
        } else if (curSrc !== null) {
          oldImg.removeAttribute('src');
        }
      }
      return oldEl;
    }

    if (tag === 'WX-VIDEO') {
      var oldVid = oldEl.__wxVideoEl;
      var newVid = newEl.__wxVideoEl;
      if (oldVid && newVid) {
        oldVid.controls = newVid.controls;
        oldVid.autoplay = newVid.autoplay;
        oldVid.loop = newVid.loop;
        oldVid.muted = newVid.muted;
        if (oldVid.poster !== newVid.poster) oldVid.poster = newVid.poster || '';
        if (newVid.style && oldVid.style) oldVid.style.objectFit = newVid.style.objectFit || '';
        syncManagedListeners(oldVid, newVid);
        var nextVidSrc = newVid.__wxDeferredSrc !== undefined ? newVid.__wxDeferredSrc : newVid.getAttribute('src');
        var curVidSrc = oldVid.getAttribute('src');
        if (nextVidSrc !== null && nextVidSrc !== undefined) {
          if (curVidSrc !== nextVidSrc) oldVid.setAttribute('src', nextVidSrc);
        } else if (curVidSrc !== null) {
          oldVid.removeAttribute('src');
        }
      }
      return oldEl;
    }

    if (tag === 'WX-CANVAS') {
      return oldEl;
    }

    if (tag === 'WX-INPUT' || tag === 'WX-TEXTAREA') {
      var oldCtrl = oldEl.__innerControl;
      var newCtrl = newEl.__innerControl;
      if (oldCtrl && newCtrl) {
        syncAttributes(oldCtrl, newCtrl, false);
        oldCtrl.placeholder = newCtrl.placeholder || '';
        if (oldCtrl.type !== newCtrl.type && newCtrl.type) oldCtrl.type = newCtrl.type;
        oldCtrl.disabled = !!newCtrl.disabled;
        if (newCtrl.maxLength > 0) oldCtrl.maxLength = newCtrl.maxLength;
        syncManagedListeners(oldCtrl, newCtrl);
        var isFocused = (typeof document !== 'undefined' && document.activeElement === oldCtrl);
        if (newEl.__wxHasValueAttr && (!isFocused || newEl.__wxPropValue !== oldEl.__wxPropValue) && oldCtrl.value !== newEl.__wxPropValue) {
          oldCtrl.value = newEl.__wxPropValue;
        }
        oldEl.__wxHasValueAttr = newEl.__wxHasValueAttr;
        oldEl.__wxPropValue = newEl.__wxPropValue;
        oldEl.__wxValue = oldCtrl.value;
        if (newEl.__wxFocusProp && !oldEl.__wxFocusProp && typeof oldCtrl.focus === 'function') {
          setTimeout(function () { try { oldCtrl.focus(); } catch (_) {} }, 0);
        }
        oldEl.__wxFocusProp = !!newEl.__wxFocusProp;
      }
      return oldEl;
    }

    if (tag === 'WX-CHECKBOX' || tag === 'WX-RADIO' || tag === 'WX-SWITCH') {
      var oldChk = oldEl.__innerControl;
      var newChk = newEl.__innerControl;
      if (oldChk && newChk) {
        oldChk.checked = !!newChk.checked;
        oldChk.disabled = !!newChk.disabled;
        oldChk.className = newChk.className;
        syncManagedListeners(oldChk, newChk);
        oldEl.__wxChecked = newEl.__wxChecked;
        oldEl.__wxValue = newEl.__wxValue;
      }
      reconcileChildrenWithOffset(oldEl, newEl, 1);
      return oldEl;
    }

    if (tag === 'WX-SLIDER') {
      var oldRng = oldEl.__innerControl;
      var newRng = newEl.__innerControl;
      if (oldRng && newRng) {
        oldRng.min = newRng.min;
        oldRng.max = newRng.max;
        oldRng.step = newRng.step;
        if (oldRng.value !== newRng.value) oldRng.value = newRng.value;
        oldRng.disabled = !!newRng.disabled;
        if (oldRng.style && newRng.style) oldRng.style.accentColor = newRng.style.accentColor || '';
        syncManagedListeners(oldRng, newRng);
        oldEl.__wxValue = newEl.__wxValue;
      }
      reconcileChildrenWithOffset(oldEl, newEl, 1);
      oldEl.__sliderValueLabel = (oldEl.childNodes && oldEl.childNodes[1]) || null;
      if (oldEl.__wxRef) oldEl.__wxRef.sliderValueLabel = oldEl.__sliderValueLabel;
      return oldEl;
    }

    if (tag === 'WX-RICH-TEXT') {
      if (oldEl.__wxRichTextSig !== newEl.__wxRichTextSig) {
        oldEl.__wxRichTextSig = newEl.__wxRichTextSig;
        oldEl.innerHTML = '';
        var rChildren = flattenNodes(newEl.childNodes);
        for (var ri = 0; ri < rChildren.length; ri++) {
          oldEl.appendChild(rChildren[ri]);
        }
      }
      return oldEl;
    }

    if (tag === 'WX-SWIPER' && oldEl.__wxSwiperFrame && newEl.__wxSwiperFrame) {
      reconcileChildren(oldEl.__wxSwiperFrame, flattenNodes(newEl.__wxSwiperFrame.childNodes));
      if (typeof oldEl.__wxApplySwiperSlides === 'function') {
        var swIdx = (newEl.__wxSwiperActiveIdx !== undefined) ? newEl.__wxSwiperActiveIdx : 0;
        oldEl.__wxApplySwiperSlides(swIdx, true);
      }
      return oldEl;
    }

    if (tag === 'WX-PAGE-CONTAINER' && oldEl.__wxPageContainerContent && newEl.__wxPageContainerContent) {
      reconcileChildren(oldEl.__wxPageContainerContent, flattenNodes(newEl.__wxPageContainerContent.childNodes));
      var nextPcShow = !!(newEl.__wxPageContainerMeta && newEl.__wxPageContainerMeta.show);
      var wasPcShow = oldEl.style.display !== 'none';
      if (typeof oldEl.__wxSetPageContainerShow === 'function' && nextPcShow !== wasPcShow) {
        oldEl.__wxSetPageContainerShow(nextPcShow);
      }
      return oldEl;
    }

    if (tag === 'WX-MOVABLE-VIEW') {
      reconcileChildren(oldEl, flattenNodes(newEl.childNodes));
      return oldEl;
    }

    reconcileChildren(oldEl, flattenNodes(newEl.childNodes));
    return oldEl;
  }

  function reconcileNode(oldNode, newNode) {
    if (oldNode.nodeType === 3 && newNode.nodeType === 3) {
      if (oldNode.nodeValue !== newNode.nodeValue) {
        oldNode.nodeValue = newNode.nodeValue;
      }
      return oldNode;
    }
    return reconcileElement(oldNode, newNode);
  }

  function reconcileChildrenWithOffset(parent, newParent, offset) {
    var oldSlice = parent.childNodes ? Array.prototype.slice.call(parent.childNodes, offset) : [];
    var newSlice = newParent.childNodes ? flattenNodes(Array.prototype.slice.call(newParent.childNodes, offset)) : [];
    var matchedOld = new Array(newSlice.length);
    var usedOld = {};
    for (var i = 0; i < newSlice.length; i++) {
      if (i < oldSlice.length && !usedOld[i] && isCompatibleNode(oldSlice[i], newSlice[i])) {
        matchedOld[i] = oldSlice[i];
        usedOld[i] = true;
      }
    }
    for (var u = 0; u < oldSlice.length; u++) {
      if (!usedOld[u]) parent.removeChild(oldSlice[u]);
    }
    for (var j = 0; j < newSlice.length; j++) {
      var cur = parent.childNodes[offset + j] || null;
      if (matchedOld[j]) {
        reconcileNode(matchedOld[j], newSlice[j]);
        if (matchedOld[j] !== cur) parent.insertBefore(matchedOld[j], cur);
      } else {
        parent.insertBefore(newSlice[j], cur);
        flushDeferredMedia(newSlice[j]);
      }
    }
  }

  function reconcileChildren(parent, newNodes) {
    var oldNodes = parent.childNodes ? Array.prototype.slice.call(parent.childNodes) : [];
    var oldKeyMap = {};
    for (var i = 0; i < oldNodes.length; i++) {
      var rk = oldNodes[i].__wxReconcileKey;
      if (rk) {
        if (!oldKeyMap[rk]) oldKeyMap[rk] = [];
        oldKeyMap[rk].push(i);
      }
    }
    var used = {};
    var matched = new Array(newNodes.length);
    for (var ni = 0; ni < newNodes.length; ni++) {
      var nn = newNodes[ni];
      var nrk = nn.__wxReconcileKey;
      if (nrk && oldKeyMap[nrk]) {
        var q = oldKeyMap[nrk];
        for (var qi = 0; qi < q.length; qi++) {
          var candIdx = q[qi];
          if (!used[candIdx] && isCompatibleNode(oldNodes[candIdx], nn)) {
            used[candIdx] = true;
            matched[ni] = oldNodes[candIdx];
            break;
          }
        }
      } else if (!nrk) {
        if (ni < oldNodes.length && !used[ni] && !oldNodes[ni].__wxReconcileKey && isCompatibleNode(oldNodes[ni], nn)) {
          used[ni] = true;
          matched[ni] = oldNodes[ni];
        } else if (
          ni + 1 < oldNodes.length &&
          !used[ni + 1] &&
          !oldNodes[ni + 1].__wxReconcileKey &&
          nn.nodeType === 1 &&
          oldNodes[ni + 1].nodeType === 1 &&
          oldNodes[ni + 1].tagName === nn.tagName &&
          oldNodes[ni + 1].__wxBaseClass === nn.__wxBaseClass
        ) {
          used[ni + 1] = true;
          matched[ni] = oldNodes[ni + 1];
        }
      }
    }
    for (var oi = 0; oi < oldNodes.length; oi++) {
      if (!used[oi]) {
        parent.removeChild(oldNodes[oi]);
      }
    }
    for (var mi = 0; mi < newNodes.length; mi++) {
      var curAtPos = parent.childNodes[mi] || null;
      if (matched[mi]) {
        reconcileNode(matched[mi], newNodes[mi]);
        if (matched[mi] !== curAtPos) {
          parent.insertBefore(matched[mi], curAtPos);
        }
      } else {
        parent.insertBefore(newNodes[mi], curAtPos);
        flushDeferredMedia(newNodes[mi]);
      }
    }
  }

  function restoreRootPortals() {
    if (typeof document === 'undefined' || !document.getElementById) return;
    var portalRoot = document.getElementById('__wx_portal_root__');
    if (!portalRoot || !portalRoot.childNodes) return;
    var nodes = Array.prototype.slice.call(portalRoot.childNodes);
    for (var i = 0; i < nodes.length; i++) {
      var n = nodes[i];
      var origin = n.__wxPortalOrigin;
      if (origin && origin.appendChild) {
        origin.appendChild(n);
      } else if (portalRoot.removeChild) {
        portalRoot.removeChild(n);
      }
    }
  }

  function collectEnabledPortals(node, out) {
    if (!node || node.nodeType !== 1) return;
    if (node.tagName === 'WX-ROOT-PORTAL' && node.getAttribute && node.getAttribute('data-wx-portal') === 'true') {
      out.push(node);
    }
    var kids = node.children || node.childNodes || [];
    for (var i = 0; i < kids.length; i++) collectEnabledPortals(kids[i], out);
  }

  function flushRootPortals(container) {
    if (!container || typeof document === 'undefined' || !document.createElement || !document.body) return;
    var portals = [];
    collectEnabledPortals(container, portals);
    if (!portals.length) return;
    var portalRoot = document.getElementById ? document.getElementById('__wx_portal_root__') : null;
    if (!portalRoot) {
      portalRoot = document.createElement('div');
      portalRoot.id = '__wx_portal_root__';
      document.body.appendChild(portalRoot);
    }
    for (var i = 0; i < portals.length; i++) {
      var p = portals[i];
      if (!p || !p.childNodes) continue;
      var kids = Array.prototype.slice.call(p.childNodes);
      for (var j = 0; j < kids.length; j++) {
        kids[j].__wxPortalOrigin = p;
        portalRoot.appendChild(kids[j]);
      }
    }
  }

  function reconcileRoot(container, rendered, owner) {
    restoreRootPortals();
    if (container.__wxRenderedOwner === owner && canReconcileDom(container)) {
      reconcileChildren(container, flattenNodes([rendered]));
    } else {
      container.innerHTML = '';
      container.appendChild(rendered);
      flushDeferredMedia(rendered);
      container.__wxRenderedOwner = owner;
    }
    flushRootPortals(container);
  }

  function renderCustomTabBar(pageInstance) {
    if (typeof document === 'undefined' || !pageInstance) return;
    if (pageStack.length && pageStack[pageStack.length - 1] !== pageInstance) return;
    var container = document.getElementById('__wx_custom_tabbar__');
    if (!container) return;
    if (!cfg.tabBar || !cfg.tabBar.custom || !isTabBarPage(pageInstance.route)) {
      container.__wxRenderedOwner = null;
      container.innerHTML = '';
      return;
    }
    var tb = pageInstance.getTabBar();
    var tbWxml = resolveWxmlFn('custom-tab-bar/index');
    if (!tb || typeof tbWxml !== 'function') {
      container.__wxRenderedOwner = null;
      container.innerHTML = '';
      return;
    }
    injectRouteWxss('custom-tab-bar/index', tb.__styleScopePrefix);
    try {
      tb.__el = container;
      var tbVdom = tbWxml(tb.data || {}, {}, {});
      var tbRendered = renderVNode(tbVdom, pageInstance, tb, null, null, 'tabbar', tb.__extClassMap, [], null);
      reconcileRoot(container, tbRendered, tb);
    } catch (e) {
      container.__wxRenderedOwner = null;
      container.innerHTML = '';
      console.error('Custom tabBar render error:', e);
    }
  }

  function scheduleRenderPage(pageInstance) {
    if (!pageInstance || pageInstance.__renderScheduled) return;
    if (pageStack.length && pageStack[pageStack.length - 1] !== pageInstance) return;
    pageInstance.__renderScheduled = true;
    var flush = function () {
      pageInstance.__renderScheduled = false;
      renderPage(pageInstance);
    };
    if (typeof Promise === 'function') {
      Promise.resolve().then(flush);
    } else {
      setTimeout(flush, 0);
    }
  }

  var firstPaintSent = false;
  var firstPaintFallbackTimer = null;
  function notifyFirstPaint(route) {
    if (firstPaintFallbackTimer) {
      clearTimeout(firstPaintFallbackTimer);
      firstPaintFallbackTimer = null;
    }
    if (firstPaintSent) return;
    firstPaintSent = true;
    sendToHost('firstPaint', { route: route || '' });
  }

  function getInitialRenderingCacheMode(route) {
    var norm = normalizeRoute(route);
    var pEntry = (cfg.page && (cfg.page[norm + '.html'] || cfg.page[norm])) || {};
    var pWin = pEntry.window || pEntry || {};
    var codeJson = global.__wxAppCode__[norm + '.json'] || global.__wxAppCode__['./' + norm + '.json'] || {};
    var mode = pWin.initialRenderingCache || codeJson.initialRenderingCache || (cfg.global && cfg.global.window && cfg.global.window.initialRenderingCache) || cfg.initialRenderingCache || '';
    return (mode === 'static' || mode === 'dynamic') ? mode : '';
  }

  function isMeaningfulRenderedTree(node) {
    if (!node) return false;
    var text = String(node.textContent || '').replace(/\s+/g, '');
    if (text.length > 0) return true;
    if (node.querySelectorAll) {
      var imgs = node.querySelectorAll('img, wx-image');
      for (var i = 0; i < imgs.length; i++) {
        var im = imgs[i];
        var s = (im.getAttribute && im.getAttribute('src')) || im.__wxDeferredSrc || im.src || '';
        if (s) return true;
      }
      var mediaOrControls = node.querySelectorAll('canvas, video, svg, input, textarea, wx-button, iframe');
      if (mediaOrControls && mediaOrControls.length > 0) return true;
    }
    return false;
  }

  function stripIrcSnapshotStyle() {
    if (typeof document === 'undefined' || !document.getElementById) return;
    var st = document.getElementById('__wx_irc_style__');
    if (st && st.parentNode) st.parentNode.removeChild(st);
  }

  function saveInitialRenderingCacheSnapshot(pageInstance, customData) {
    if (!pageInstance || !global.localStorage || typeof document === 'undefined') return;
    if (pageInstance.options && Object.keys(pageInstance.options).length > 0) return;
    var mode = getInitialRenderingCacheMode(pageInstance.route);
    if (!mode) return;
    try {
      var html = '';
      if (customData && typeof customData === 'object') {
        var wxmlFn = resolveWxmlFn(pageInstance.route);
        if (typeof wxmlFn !== 'function') return;
        var mergedData = Object.assign({}, pageInstance.data || {}, customData);
        var vdom = wxmlFn(mergedData, {}, {});
        var tmpEl = renderVNode(vdom, pageInstance, null, null, null, '0', null, [], null);
        if (!isMeaningfulRenderedTree(tmpEl)) return;
        flushDeferredMedia(tmpEl);
        var wrap = document.createElement('div');
        wrap.appendChild(tmpEl);
        html = wrap.innerHTML || '';
      } else {
        var root = document.getElementById && document.getElementById('__wx_page_root__');
        if (!root || root.__wxRenderedOwner !== pageInstance || !isMeaningfulRenderedTree(root)) return;
        html = root.innerHTML || '';
      }
      if (!html) return;
      html = html.replace(/<script\b[\s\S]*?<\/script>/gi, '');
      var cssParts = [];
      Object.keys(managedStyles).forEach(function (k) {
        var entry = managedStyles[k];
        if (entry && entry.el && !entry.el.disabled && entry.el.textContent) {
          cssParts.push(entry.el.textContent);
        }
      });
      var tbHtml = '';
      var tbEl = document.getElementById && document.getElementById('__wx_custom_tabbar__');
      if (tbEl && cfg.tabBar && cfg.tabBar.custom && isTabBarPage(pageInstance.route)) {
        tbHtml = String(tbEl.innerHTML || '').replace(/<script\b[\s\S]*?<\/script>/gi, '');
      }
      var ver = (launchInfo && launchInfo.version) || 0;
      var ircPrefix = 'wx_irc:' + appId + ':';
      var ircSuffix = ':' + pageInstance.route;
      var ircKey = ircPrefix + ver + ircSuffix;
      var payload = JSON.stringify({ css: cssParts.join('\n'), html: html, tabbarHtml: tbHtml });
      if (payload.length <= 600000) {
        try {
          var staleKeys = [];
          for (var si = 0; si < (global.localStorage.length || 0); si++) {
            var existingKey = global.localStorage.key(si);
            if (existingKey && existingKey !== ircKey && existingKey.indexOf(ircPrefix) === 0 && existingKey.slice(-ircSuffix.length) === ircSuffix) {
              staleKeys.push(existingKey);
            }
          }
          staleKeys.forEach(function (sk) { global.localStorage.removeItem(sk); });
        } catch (_) {}
        global.localStorage.setItem(ircKey, payload);
      }
    } catch (_) {}
  }

  var activeNativeWebView = { active: false, src: '', route: '', el: null };

  function syncNativeWebViewOverlay(pageInstance, root) {
    if (!hasHostBridge() || !pageInstance || !root || typeof root.querySelectorAll !== 'function') return;
    var iframes = root.querySelectorAll('iframe[data-wx-web-view="true"]');
    var foundEl = null;
    var foundSrc = '';
    for (var i = 0; i < iframes.length; i++) {
      var cand = iframes[i];
      if (!cand || cand.hidden || (cand.hasAttribute && cand.hasAttribute('hidden'))) continue;
      var src = String(cand.__wxWebViewSrc || '').trim();
      if (/^https?:\/\//i.test(src)) {
        foundEl = cand;
        foundSrc = src;
        break;
      }
    }
    var route = pageInstance.route || '';
    if (foundEl && foundSrc) {
      var changed = !activeNativeWebView.active || activeNativeWebView.src !== foundSrc || activeNativeWebView.route !== route;
      activeNativeWebView = { active: true, src: foundSrc, route: route, el: foundEl };
      if (changed) {
        sendToHost('webViewSync', { active: true, src: foundSrc, route: route });
      }
    } else if (activeNativeWebView.active) {
      activeNativeWebView = { active: false, src: '', route: '', el: null };
      sendToHost('webViewSync', { active: false, route: route });
    }
  }

  global.__wxNativeWebViewEvent = function (evType, detail) {
    var payload = (detail && typeof detail === 'object') ? detail : {};
    if (evType === 'miniProgramAction') {
      var act = payload.action;
      var params = (payload.params && typeof payload.params === 'object') ? payload.params : {};
      if (global.wx && typeof global.wx[act] === 'function') {
        global.wx[act](params);
      }
      return;
    }
    var el = activeNativeWebView && activeNativeWebView.el;
    var handlers = el && el.__wxWebViewHandlers;
    if (!handlers) return;
    var fnOrName = handlers[evType];
    if (!fnOrName) return;
    if (typeof fnOrName === 'function') {
      invokeWxsEventHandler(fnOrName, handlers.owner, evType, el, handlers.dataset || {}, payload);
    } else {
      fireSyntheticEvent(handlers.owner, fnOrName, evType, el, handlers.dataset || {}, payload);
    }
  };

  function renderPage(pageInstance) {
    if (typeof document === 'undefined' || !pageInstance) return;
    if (pageStack.length && pageStack[pageStack.length - 1] !== pageInstance) return;
    var root = document.getElementById('__wx_page_root__');
    if (!root) return;
    pageInstance.__el = root;

    var focusState = null;
    try {
      var active = document.activeElement;
      if (active && (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA') && active.parentNode && active.parentNode.getAttribute) {
        var nKey = active.parentNode.getAttribute('data-wx-node-key');
        if (nKey) {
          focusState = {
            key: nKey,
            start: typeof active.selectionStart === 'number' ? active.selectionStart : null,
            end: typeof active.selectionEnd === 'number' ? active.selectionEnd : null
          };
        }
      }
    } catch (_) {}

    var savedWinScrollX = (typeof global.scrollX === 'number' ? global.scrollX : ((document.documentElement && document.documentElement.scrollLeft) || 0)) || 0;
    var savedWinScrollY = (typeof global.scrollY === 'number' ? global.scrollY : ((document.documentElement && document.documentElement.scrollTop) || 0)) || 0;
    var savedScrolls = {};
    if (root.querySelectorAll) {
      try {
        var oldScrollViews = root.querySelectorAll('wx-scroll-view[data-wx-scroll-key]');
        for (var si = 0; si < oldScrollViews.length; si++) {
          var sv = oldScrollViews[si];
          var sk = sv.getAttribute && sv.getAttribute('data-wx-scroll-key');
          if (sk && ((sv.scrollTop || 0) > 0 || (sv.scrollLeft || 0) > 0)) {
            savedScrolls[sk] = { top: sv.scrollTop || 0, left: sv.scrollLeft || 0 };
          }
        }
      } catch (_) {}
    }

    pageInstance.__mountedComps = [];
    resetUsedSlotKeys(pageInstance);
    currentRenderPassId += 1;
    currentRenderPassSeq = 0;
    currentRenderRelationAncestors = [];
    injectRouteWxss('app');
    injectRouteWxss(pageInstance.route);
    syncActivePageStyles(pageInstance.route);
    var wxmlFn = resolveWxmlFn(pageInstance.route);
    var ownerSwitched = root.__wxRenderedOwner !== pageInstance;

    if (typeof wxmlFn === 'function') {
      try {
        var vdom = wxmlFn(pageInstance.data || {}, {}, {});
        var renderedPage = renderVNode(vdom, pageInstance, null, null, null, '0', null, [], null);
        var holdingIrc = root.__wxRenderedOwner === '__wx_irc__'
          && global.__wxIrcHydratedRoute__ === pageInstance.route
          && !isMeaningfulRenderedTree(renderedPage)
          && (Date.now() - (global.__wxIrcHydratedAt__ || 0)) < 2500;
        if (holdingIrc) {
          currentRenderRelationAncestors = null;
          if (!pageInstance.__ircHoldTimer) {
            pageInstance.__ircHoldTimer = setTimeout(function () {
              pageInstance.__ircHoldTimer = null;
              global.__wxIrcHydratedRoute__ = null;
              if (pageStack[pageStack.length - 1] === pageInstance) renderPage(pageInstance);
            }, 2500);
          }
          notifyFirstPaint(pageInstance.route);
          return;
        }
        if (pageInstance.__ircHoldTimer) {
          clearTimeout(pageInstance.__ircHoldTimer);
          pageInstance.__ircHoldTimer = null;
        }
        global.__wxIrcHydratedRoute__ = null;
        stripIrcSnapshotStyle();
        reconcileRoot(root, renderedPage, pageInstance);
      } catch (renderErr) {
        global.__wxIrcHydratedRoute__ = null;
        stripIrcSnapshotStyle();
        console.error('Page render error:', pageInstance.route, renderErr);
        reportDiagnostic('pageRender', pageInstance.route + ': ' + (renderErr && (renderErr.stack || renderErr.message) || renderErr));
        root.__wxRenderedOwner = null;
        root.innerHTML = '';
        var errBox = document.createElement('div');
        errBox.className = 'wx-fallback-page';
        errBox.textContent = 'Render Error (' + pageInstance.route + '): ' + String(renderErr);
        root.appendChild(errBox);
      }
    } else {
      root.__wxRenderedOwner = null;
      root.innerHTML = '';
      var fallback = document.createElement('div');
      fallback.className = 'wx-fallback-page';
      fallback.textContent = 'Page: ' + pageInstance.route + '\n' + JSON.stringify(pageInstance.data || {}, null, 2);
      root.appendChild(fallback);
    }
    sweepUnusedComponents(pageInstance);
    finalizeRenderRelationChanges(currentRenderRelationAncestors);
    currentRenderRelationAncestors = null;
    syncNativeWebViewOverlay(pageInstance, root);
    if (root.querySelectorAll && Object.keys(savedScrolls).length) {
      try {
        var newScrollViews = root.querySelectorAll('wx-scroll-view[data-wx-scroll-key]');
        for (var nsi = 0; nsi < newScrollViews.length; nsi++) {
          var nsv = newScrollViews[nsi];
          var nsk = nsv.getAttribute && nsv.getAttribute('data-wx-scroll-key');
          var savedPos = nsk && savedScrolls[nsk];
          if (savedPos && !nsv.__wxProgrammaticScroll && (Math.abs((nsv.scrollTop || 0) - savedPos.top) > 1 || Math.abs((nsv.scrollLeft || 0) - savedPos.left) > 1)) {
            if (typeof nsv.__wxRestoreScroll === 'function') {
              nsv.__wxRestoreScroll(savedPos.top, savedPos.left);
            } else {
              nsv.scrollTop = savedPos.top;
              nsv.scrollLeft = savedPos.left;
            }
          }
        }
      } catch (_) {}
    }
    if (!ownerSwitched && (savedWinScrollY > 0 || savedWinScrollX > 0) && typeof global.scrollTo === 'function') {
      try {
        var curWinX = (typeof global.scrollX === 'number' ? global.scrollX : ((document.documentElement && document.documentElement.scrollLeft) || 0)) || 0;
        var curWinY = (typeof global.scrollY === 'number' ? global.scrollY : ((document.documentElement && document.documentElement.scrollTop) || 0)) || 0;
        if (Math.abs(curWinY - savedWinScrollY) > 1 || Math.abs(curWinX - savedWinScrollX) > 1) {
          winScrollRestoreSuppress = { top: savedWinScrollY, left: savedWinScrollX, until: Date.now() + 300 };
          global.scrollTo(savedWinScrollX, savedWinScrollY);
          var postWinX = (typeof global.scrollX === 'number' ? global.scrollX : ((document.documentElement && document.documentElement.scrollLeft) || 0)) || 0;
          var postWinY = (typeof global.scrollY === 'number' ? global.scrollY : ((document.documentElement && document.documentElement.scrollTop) || 0)) || 0;
          winScrollRestoreSuppress = { top: postWinY, left: postWinX, until: Date.now() + 300 };
        }
      } catch (_) {}
    }
    if (focusState && root.querySelector) {
      try {
        var wrapper = root.querySelector('[data-wx-node-key="' + focusState.key + '"]');
        var ctrl = wrapper && wrapper.querySelector && wrapper.querySelector('input, textarea');
        if (ctrl && document.activeElement !== ctrl) {
          ctrl.focus();
          if (focusState.start !== null && typeof ctrl.setSelectionRange === 'function') {
            ctrl.setSelectionRange(focusState.start, focusState.end);
          }
        }
      } catch (_) {}
    }
    renderCustomTabBar(pageInstance);
    var pageMeaningful = isMeaningfulRenderedTree(root);
    if (pageMeaningful) {
      notifyFirstPaint(pageInstance.route);
    } else if (!firstPaintSent && !firstPaintFallbackTimer) {
      var fallbackRoute = pageInstance.route;
      firstPaintFallbackTimer = setTimeout(function () {
        firstPaintFallbackTimer = null;
        notifyFirstPaint(fallbackRoute);
      }, 1200);
    }
    if (getInitialRenderingCacheMode(pageInstance.route) && (pageInstance.__ircSaveCount || 0) < 3 && pageMeaningful) {
      if (pageInstance.__ircSaveTimer) clearTimeout(pageInstance.__ircSaveTimer);
      var ircDelay = [150, 800, 1500][pageInstance.__ircSaveCount || 0] || 1500;
      pageInstance.__ircSaveTimer = setTimeout(function () {
        pageInstance.__ircSaveTimer = null;
        pageInstance.__ircSaveCount = (pageInstance.__ircSaveCount || 0) + 1;
        saveInitialRenderingCacheSnapshot(pageInstance);
      }, ircDelay);
    }
    if (ownerSwitched) {
      setTimeout(function () { rebindPageIntersectionObservers(pageInstance); }, 0);
    }
  }

  var nextWebViewId = 1;
  function createEventChannel(initialEvents) {
    var listeners = {};
    var buffered = {};
    if (initialEvents && typeof initialEvents === 'object') {
      Object.keys(initialEvents).forEach(function (ev) {
        if (typeof initialEvents[ev] === 'function') {
          listeners[ev] = [initialEvents[ev]];
        }
      });
    }
    return {
      emit: function (ev) {
        var args = Array.prototype.slice.call(arguments, 1);
        var list = listeners[ev];
        if (list && list.length) {
          list.slice().forEach(function (fn) {
            try { fn.apply(null, args); } catch (e) { console.error('EventChannel emit error:', e); }
          });
        } else {
          buffered[ev] = buffered[ev] || [];
          buffered[ev].push(args);
        }
      },
      on: function (ev, fn) {
        if (typeof fn !== 'function') return;
        listeners[ev] = listeners[ev] || [];
        listeners[ev].push(fn);
        if (buffered[ev] && buffered[ev].length) {
          var pending = buffered[ev].splice(0);
          pending.forEach(function (args) {
            try { fn.apply(null, args); } catch (e) { console.error('EventChannel replay error:', e); }
          });
        }
      },
      once: function (ev, fn) {
        if (typeof fn !== 'function') return;
        var self = this;
        var wrapper = function () {
          self.off(ev, wrapper);
          fn.apply(null, arguments);
        };
        this.on(ev, wrapper);
      },
      off: function (ev, fn) {
        if (!listeners[ev]) return;
        if (!fn) { delete listeners[ev]; return; }
        listeners[ev] = listeners[ev].filter(function (f) { return f !== fn; });
      }
    };
  }

  var pageBaseProto = {};
  ['onLoad', 'onShow', 'onReady', 'onHide', 'onUnload', 'onTabItemTap'].forEach(function (hk) {
    Object.defineProperty(pageBaseProto, hk, {
      value: function () {},
      writable: true,
      configurable: true,
      enumerable: false
    });
  });
  function createPageInstance(route, query, openerChannel) {
    if (!pageDefs[route] && (modules[route + '.js'] || modules[route])) {
      var prevRoute = global.__wxRoute;
      global.__wxRoute = route;
      global.__wxRouteBegin = true;
      try {
        requireFrom('', route + '.js');
      } catch (e) {
        console.error('Lazy page require error:', route, e);
        reportDiagnostic('lazyPage', route + ': ' + (e && (e.stack || e.message) || e));
      } finally {
        global.__wxRoute = prevRoute;
      }
    }
    var def = pageDefs[route] || {};
    var pageProto = Object.create(pageBaseProto);
    Object.keys(def).forEach(function (k) {
      if (typeof def[k] === 'function') pageProto[k] = def[k];
    });
    var inst = Object.create(pageProto);
    Object.keys(def).forEach(function (k) {
      if (typeof def[k] !== 'function') inst[k] = def[k];
    });
    if (def.__mergedDef || def.__lifetimes) {
      inst.__mergedDef = def.__mergedDef || { __lifetimes: def.__lifetimes };
    }
    inst.is = route;
    inst.route = route;
    inst.__route__ = route;
    inst.__webviewId = nextWebViewId++;
    inst.__wxWebviewId__ = inst.__webviewId;
    inst.__openerEventChannel = openerChannel || createEventChannel();
    inst.__observers = [];
    inst.__activeIntersectionObservers = [];
    inst.options = query || {};
    inst.data = deepCloneData(def.data || {});
    inst.properties = Object.assign({}, inst.data);
    inst.setData = function (patch, cb) {
      var keys = (patch && typeof patch === 'object') ? Object.keys(patch) : [];
      var visualChanged = keys.length === 0;
      var changedKeys = [];
      if (keys.length) {
        keys.forEach(function (k) {
          if (setByPathAndCheckChanged(inst.data, k, patch[k])) {
            visualChanged = true;
            changedKeys.push(k);
          }
        });
        Object.assign(inst.properties, inst.data);
      }
      if (changedKeys.length && inst.__mergedDef) {
        runObservers(inst, inst.__mergedDef, changedKeys);
      }
      if (visualChanged && !inst.__mounting && !inst.__groupingSetData) {
        scheduleRenderPage(inst);
      }
      if (typeof cb === 'function') {
        setTimeout(function () { try { cb.call(inst); } catch (e) { console.error('Page setData callback error:', inst.route, e); } }, 0);
      }
    };
    inst.groupSetData = function (cb) {
      if (typeof cb !== 'function') return;
      inst.__groupingSetData = true;
      try { cb.call(inst); } finally { inst.__groupingSetData = false; }
      scheduleRenderPage(inst);
    };
    inst.getTabBar = function () {
      if (!inst.__customTabBar) {
        inst.__customTabBar = createComponentInstance(
          inst,
          'custom-tab-bar/index',
          {},
          inst,
          function () { renderCustomTabBar(inst); }
        );
      }
      return inst.__customTabBar;
    };
    inst.getOpenerEventChannel = function () { return inst.__openerEventChannel; };
    inst.selectComponent = function (sel) { return selectComponentFrom(inst, sel, false); };
    inst.selectAllComponents = function (sel) { return selectComponentFrom(inst, sel, true); };
    inst.createSelectorQuery = function () { return global.wx.createSelectorQuery().in(inst); };
    inst.createIntersectionObserver = function (opts) { return global.wx.createIntersectionObserver(inst, opts); };
    inst.createMediaQueryObserver = function () { return global.wx.createMediaQueryObserver(inst); };
    inst.__wxPageId = (createPageInstance.__nextId = (createPageInstance.__nextId || 0) + 1);
    inst.__wxExparserNodeId__ = 'page_' + inst.__wxPageId;
    inst.getPageId = function () { return 'page_' + inst.__wxPageId; };
    inst.selectOwnerComponent = function () { return null; };
    inst.pageRouter = {
      navigateTo: function (o) { return global.wx.navigateTo(o); },
      redirectTo: function (o) { return global.wx.redirectTo(o); },
      switchTab: function (o) { return global.wx.switchTab(o); },
      reLaunch: function (o) { return global.wx.reLaunch(o); },
      navigateBack: function (o) { return global.wx.navigateBack(o); }
    };
    inst.router = inst.pageRouter;
    inst.animate = function (selector, keyframes, duration, scrollTimelineOrCb, maybeCb) { return animateElements(inst.__el, selector, keyframes, duration, scrollTimelineOrCb, maybeCb); };
    inst.clearAnimation = function (selector, opts, cb) { return clearAnimateElements(inst.__el, selector, opts, cb); };
    inst.setUpdatePerformanceListener = function () {};
    inst.setInitialRenderingCache = function (dynamicData) {
      setTimeout(function () { saveInitialRenderingCacheSnapshot(inst, dynamicData); }, 0);
    };
    if (inst.__mergedDef) {
      inst.__mounting = true;
      try {
        runComponentLifecycle(inst, 'created');
        runComponentLifecycle(inst, 'attached');
      } finally {
        inst.__mounting = false;
      }
    }
    return inst;
  }

  var loadedSubPackages = {};
  var attemptedSubPackages = {};
  var inFlightSubPackages = {};
  var pendingSubPackageLoads = {};
  var subPackageEvalChain = Promise.resolve();
  function findUnloadedSubPackageRoot(route) {
    if (pageDefs[route] || componentDefs[route] || modules[route + '.js'] || modules[route]) return null;
    var subs = cfg.subPackages || cfg.subpackages || [];
    var bestRoot = null;
    for (var i = 0; i < subs.length; i++) {
      var sub = subs[i] || {};
      var r = normalizePath(sub.root || '');
      if (!r || loadedSubPackages[r] || attemptedSubPackages[r]) continue;
      var matched = route.indexOf(r + '/') === 0 || route === r;
      if (!matched && Array.isArray(sub.pages)) {
        for (var j = 0; j < sub.pages.length; j++) {
          var full = normalizePath(r + '/' + sub.pages[j]);
          if (full === route) {
            matched = true;
            break;
          }
        }
      }
      if (matched && (!bestRoot || r.length > bestRoot.length)) {
        bestRoot = r;
      }
    }
    return bestRoot;
  }

  function isKnownRoute(route) {
    if (pageDefs[route] || modules[route + '.js'] || modules[route]) return true;
    if (Array.isArray(cfg.pages) && cfg.pages.indexOf(route) >= 0) return true;
    if (cfg.page && (cfg.page[route + '.html'] || cfg.page[route])) return true;
    if (resolveWxmlFn(route)) return true;
    return false;
  }

  function getTabBarItemInfo(route) {
    var norm = normalizeRoute(route);
    var list = (cfg.tabBar && Array.isArray(cfg.tabBar.list)) ? cfg.tabBar.list : [];
    for (var i = 0; i < list.length; i++) {
      var item = list[i];
      if (item && normalizeRoute(item.pagePath) === norm) {
        return { index: i, pagePath: norm, text: item.text || '' };
      }
    }
    return null;
  }

  var navigationEpoch = 0;

  function openPage(mode, url, opts) {
    opts = opts || {};
    var baseRoute = (mode === 'reLaunch' || mode === 'switchTab' || !pageStack.length)
      ? ''
      : (pageStack[pageStack.length - 1].route || '');
    var parsed = splitUrlAndQuery(url, baseRoute);
    var route = parsed.route;

    if (mode === 'navigateTo') {
      if (pageStack.length >= 10) {
        return { ok: false, errMsg: 'navigateTo:fail webview count limit exceed' };
      }
      if (isTabBarPage(route)) {
        return { ok: false, errMsg: 'navigateTo:fail can not navigateTo a tabbar page' };
      }
    }
    if (mode === 'switchTab') {
      parsed.query = {};
    }

    var missingRoot = findUnloadedSubPackageRoot(route);
    if (missingRoot && global.wx && typeof global.wx.loadSubPackage === 'function') {
      attemptedSubPackages[missingRoot] = true;
      global.wx.loadSubPackage({
        root: missingRoot,
        success: function () { openPage(mode, url, opts); },
        fail: function () {
          delete attemptedSubPackages[missingRoot];
          if (pageDefs[route] || resolveWxmlFn(route)) openPage(mode, url, opts);
        }
      });
      return { ok: true, deferred: true };
    }

    if (pageStack.length > 0 && !isKnownRoute(route)) {
      var notFoundInfo = { path: route, query: parsed.query, isEntryPage: pageStack.length === 0 };
      if (appInstance && typeof appInstance.onPageNotFound === 'function') {
        try { appInstance.onPageNotFound(notFoundInfo); } catch (e) { console.error(e); }
      }
      emitAppListeners('pageNotFound', notFoundInfo);
      return { ok: false, errMsg: mode + ':fail page "' + route + '" is not found' };
    }

    navigationEpoch++;
    var myEpoch = navigationEpoch;

    if (mode === 'navigateTo') {
      var top = pageStack[pageStack.length - 1];
      if (top) {
        top.__savedScrollTop = (typeof global.scrollY === 'number' ? global.scrollY : 0);
        if (typeof top.onHide === 'function') { try { top.onHide(); } catch (e) {} }
        notifyComponentPageLifetimes(top, 'hide');
      }
    } else if (mode === 'redirectTo') {
      var prev = pageStack.pop();
      if (prev) unloadPageInstance(prev);
    } else if (mode === 'reLaunch') {
      while (pageStack.length) {
        unloadPageInstance(pageStack.pop());
      }
      Object.keys(tabPageCache).forEach(function (tk) {
        unloadPageInstance(tabPageCache[tk]);
      });
      tabPageCache = {};
    } else if (mode === 'switchTab') {
      var currentTop = pageStack[pageStack.length - 1];
      if (currentTop && currentTop.route === route) {
        var tabInfoSame = getTabBarItemInfo(route);
        if (tabInfoSame && typeof currentTop.onTabItemTap === 'function') {
          try { currentTop.onTabItemTap(tabInfoSame); } catch (e) { console.error(e); }
        }
        emitAppListeners('appRoute', { path: route, query: {}, openType: 'switchTab', webviewId: currentTop.__webviewId });
        return { ok: true };
      }
      while (pageStack.length) {
        var popped = pageStack.pop();
        if (popped && isTabBarPage(popped.route)) {
          popped.__savedScrollTop = (typeof global.scrollY === 'number' ? global.scrollY : 0);
          if (typeof popped.onHide === 'function') { try { popped.onHide(); } catch (e) {} }
          notifyComponentPageLifetimes(popped, 'hide');
          tabPageCache[popped.route] = popped;
        } else if (popped) {
          unloadPageInstance(popped);
        }
      }
      if (tabPageCache[route] && !tabPageCache[route].__unloaded) {
        var cachedTab = tabPageCache[route];
        pageStack.push(cachedTab);
        applyPageWindowConfig(route);
        renderPage(cachedTab);
        if (typeof global.scrollTo === 'function') {
          global.scrollTo(0, cachedTab.__savedScrollTop || 0);
        }
        setTimeout(function () { rebindPageIntersectionObservers(cachedTab); }, 0);
        if (typeof cachedTab.onShow === 'function') { try { cachedTab.onShow(); } catch (e) { console.error(e); } }
        notifyComponentPageLifetimes(cachedTab, 'show');
        var tabInfoCached = getTabBarItemInfo(route);
        if (tabInfoCached && typeof cachedTab.onTabItemTap === 'function') {
          try { cachedTab.onTabItemTap(tabInfoCached); } catch (e) { console.error(e); }
        }
        emitAppListeners('appRoute', { path: route, query: {}, openType: 'switchTab', webviewId: cachedTab.__webviewId });
        return { ok: true };
      }
    }

    var channel = mode === 'navigateTo' ? createEventChannel(opts.events) : null;
    var inst = createPageInstance(route, parsed.query, channel);
    if (isTabBarPage(route)) {
      tabPageCache[route] = inst;
    }
    pageStack.push(inst);
    applyPageWindowConfig(route);
    renderPage(inst);
    if (typeof global.scrollTo === 'function') global.scrollTo(0, 0);
    if (typeof inst.onLoad === 'function') { try { inst.onLoad(parsed.query); } catch (e) { console.error(e); } }
    if (navigationEpoch !== myEpoch || pageStack[pageStack.length - 1] !== inst) {
      return { ok: true, eventChannel: channel };
    }
    renderPage(inst);
    if (typeof inst.onShow === 'function') { try { inst.onShow(); } catch (e) { console.error(e); } }
    notifyComponentPageLifetimes(inst, 'show');
    if (mode === 'switchTab') {
      var tabInfoNew = getTabBarItemInfo(route);
      if (tabInfoNew && typeof inst.onTabItemTap === 'function') {
        try { inst.onTabItemTap(tabInfoNew); } catch (e) { console.error(e); }
      }
    }
    emitAppListeners('appRoute', { path: route, query: parsed.query, openType: mode, webviewId: inst.__webviewId });
    if (typeof inst.onReady === 'function' || inst.__mergedDef || (cfg.preloadRule && (cfg.preloadRule[route] || cfg.preloadRule['/' + route]))) {
      setTimeout(function () {
        if (navigationEpoch === myEpoch && pageStack[pageStack.length - 1] === inst) {
          if (inst.__mergedDef) runComponentLifecycle(inst, 'ready');
          if (typeof inst.onReady === 'function') {
            try { inst.onReady(); } catch (e) {}
          }
          var pRule = cfg.preloadRule && (cfg.preloadRule[route] || cfg.preloadRule['/' + route]);
          if (pRule && Array.isArray(pRule.packages) && pRule.packages.length && global.wx && typeof global.wx.loadSubPackage === 'function') {
            var preloadTargets = pRule.packages.slice();
            setTimeout(function () {
              if (navigationEpoch !== myEpoch) return;
              var subs = cfg.subPackages || cfg.subpackages || [];
              var chain = Promise.resolve();
              preloadTargets.forEach(function (pkgName) {
                var targetRoot = normalizePath(String(pkgName || ''));
                for (var si = 0; si < subs.length; si++) {
                  var sub = subs[si] || {};
                  if (sub.name === pkgName || normalizePath(sub.root || '') === targetRoot) {
                    targetRoot = normalizePath(sub.root || '');
                    break;
                  }
                }
                if (targetRoot && !loadedSubPackages[targetRoot] && !inFlightSubPackages[targetRoot]) {
                  chain = chain.then(function () {
                    return global.wx.loadSubPackage({ root: targetRoot }).catch(function () {});
                  });
                }
              });
            }, 600);
          }
        }
      }, 0);
    }
    return { ok: true, eventChannel: channel };
  }

  function navigateBack(delta) {
    var count = Math.max(1, Number(delta || 1));
    if (pageStack.length <= 1) return false;
    navigationEpoch++;
    while (count > 0 && pageStack.length > 1) {
      var popped = pageStack.pop();
      if (popped) unloadPageInstance(popped);
      count--;
    }
    var top = pageStack[pageStack.length - 1];
    if (top) {
      applyPageWindowConfig(top.route);
      renderPage(top);
      if (typeof global.scrollTo === 'function') {
        global.scrollTo(0, top.__savedScrollTop || 0);
      }
      setTimeout(function () { rebindPageIntersectionObservers(top); }, 0);
      if (typeof top.onShow === 'function') { try { top.onShow(); } catch (e) {} }
      notifyComponentPageLifetimes(top, 'show');
      emitAppListeners('appRoute', { path: top.route, query: top.options || {}, openType: 'navigateBack', webviewId: top.__webviewId });
    }
    return true;
  }

  // ---- Window Resize, Error & UnhandledRejection Listeners ----
  if (typeof global.addEventListener === 'function') {
    var resizeTimer = null;
    global.addEventListener('resize', function () {
      if (resizeTimer) clearTimeout(resizeTimer);
      resizeTimer = setTimeout(function () {
        resizeTimer = null;
        var w = global.innerWidth || 390;
        var h = global.innerHeight || 844;
        var rpxFns = Array.isArray(global.__rpxRecalculatingFuncs__) ? global.__rpxRecalculatingFuncs__ : [];
        for (var ri = 0; ri < rpxFns.length; ri++) {
          if (typeof rpxFns[ri] === 'function') {
            try { rpxFns[ri]({ width: w, height: h }); } catch (_) {}
          }
        }
        var payload = { size: { windowWidth: w, windowHeight: h } };
        var top = pageStack[pageStack.length - 1];
        if (top) {
          if (typeof top.onResize === 'function') { try { top.onResize(payload); } catch (_) {} }
          notifyComponentPageLifetimes(top, 'resize', payload);
        }
        emitAppListeners('windowResize', payload);
      }, 100);
    });
    global.addEventListener('error', function (ev) {
      var msg = (ev && (ev.message || (ev.error && ev.error.stack))) || String(ev || 'Script error');
      reportDiagnostic('error', msg);
      if (appInstance && typeof appInstance.onError === 'function') {
        try { appInstance.onError(msg); } catch (_) {}
      }
      emitAppListeners('error', msg);
    });
    global.addEventListener('unhandledrejection', function (ev) {
      var info = { reason: ev && ev.reason, promise: ev && ev.promise };
      reportDiagnostic('unhandledrejection', ev && ev.reason);
      if (appInstance && typeof appInstance.onUnhandledRejection === 'function') {
        try { appInstance.onUnhandledRejection(info); } catch (_) {}
      }
      emitAppListeners('unhandledRejection', info);
    });
  }

  // ---- Throttled Window Scroll (onPageScroll & onReachBottom) ----
  var winScrollRestoreSuppress = null;
  if (typeof global.addEventListener === 'function' && typeof document !== 'undefined') {
    var scrollTimer = null;
    var reachBottomCooldown = false;
    global.addEventListener('scroll', function () {
      var curTop = global.scrollY || (document.documentElement && document.documentElement.scrollTop) || 0;
      var curLeft = global.scrollX || (document.documentElement && document.documentElement.scrollLeft) || 0;
      if (winScrollRestoreSuppress) {
        if (Date.now() <= winScrollRestoreSuppress.until && Math.abs(curTop - winScrollRestoreSuppress.top) <= 1 && Math.abs(curLeft - winScrollRestoreSuppress.left) <= 1) {
          return;
        }
        winScrollRestoreSuppress = null;
      }
      if (scrollTimer) return;
      scrollTimer = setTimeout(function () {
        scrollTimer = null;
        var top = pageStack[pageStack.length - 1];
        if (!top) return;
        var scrollTop = global.scrollY || (document.documentElement && document.documentElement.scrollTop) || 0;
        if (typeof top.onPageScroll === 'function') {
          try { top.onPageScroll({ scrollTop: scrollTop }); } catch (_) {}
        }
        var docEl = document.documentElement || document.body;
        var scrollHeight = (docEl && docEl.scrollHeight) || 0;
        var winH = global.innerHeight || 844;
        var dist = (cfg.global && cfg.global.window && cfg.global.window.onReachBottomDistance) || 50;
        if (!reachBottomCooldown && scrollHeight > winH && scrollTop + winH >= scrollHeight - dist) {
          reachBottomCooldown = true;
          if (typeof top.onReachBottom === 'function') {
            try { top.onReachBottom(); } catch (_) {}
          }
          setTimeout(function () { reachBottomCooldown = false; }, 500);
        }
      }, 60);
    }, { passive: true });
  }

  function makeLaunchOptions() {
    return {
      path: launchInfo.resolvedRoute || normalizeRoute(cfg.entryPagePath || 'pages/index/index'),
      query: launchInfo.query || {},
      scene: launchInfo.scene || 1001,
      shareTicket: launchInfo.shareTicket || '',
      referrerInfo: launchInfo.referrerInfo || {}
    };
  }

  // ---- Helper for standard wx.* async callback pattern (success/fail/complete + Promise) ----
  function wrapAsync(opts, executor) {
    opts = opts || {};
    var p = new Promise(function (resolve, reject) {
      executor(
        function (res) {
          if (typeof opts.success === 'function') opts.success(res);
          if (typeof opts.complete === 'function') opts.complete(res);
          resolve(res);
        },
        function (err) {
          if (typeof opts.fail === 'function') opts.fail(err);
          if (typeof opts.complete === 'function') opts.complete(err);
          reject(err);
        }
      );
    });
    if (typeof opts.fail === 'function' || typeof opts.complete === 'function') {
      p.catch(function () {});
    }
    return p;
  }

  // ---- Resilient Storage (memory + optional localStorage) ----
  var memoryStorage = {};
  function storageSetItem(k, v) {
    var str = String(v);
    memoryStorage[k] = str;
    try {
      if (global.localStorage) global.localStorage.setItem(k, str);
    } catch (_) {}
  }
  function storageGetItem(k) {
    try {
      if (global.localStorage) {
        var raw = global.localStorage.getItem(k);
        if (raw !== null && raw !== undefined) {
          memoryStorage[k] = raw;
          return raw;
        }
      }
    } catch (_) {}
    return Object.prototype.hasOwnProperty.call(memoryStorage, k) ? memoryStorage[k] : null;
  }
  function storageRemoveItem(k) {
    delete memoryStorage[k];
    try {
      if (global.localStorage) global.localStorage.removeItem(k);
    } catch (_) {}
  }
  function storageAllKeys() {
    var set = {};
    Object.keys(memoryStorage).forEach(function (k) { set[k] = true; });
    try {
      if (global.localStorage) {
        Object.keys(global.localStorage).forEach(function (k) { set[k] = true; });
      }
    } catch (_) {}
    return Object.keys(set);
  }

  function loadScriptTag(src) {
    return new Promise(function (resolve) {
      if (typeof document === 'undefined' || !document.body) { resolve(false); return; }
      var el = document.createElement('script');
      el.src = src;
      el.onload = function () { resolve(true); };
      el.onerror = function () { resolve(false); };
      document.body.appendChild(el);
    });
  }

  // ---- Binary Helpers & Virtual FileSystem (`wxfile://`) ----
  var B64_CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  function bytesToBase64(bytes) {
    var out = '';
    for (var i = 0; i < bytes.length; i += 3) {
      var b0 = bytes[i];
      var b1 = i + 1 < bytes.length ? bytes[i + 1] : 0;
      var b2 = i + 2 < bytes.length ? bytes[i + 2] : 0;
      var n = (b0 << 16) | (b1 << 8) | b2;
      out += B64_CHARS[(n >> 18) & 63] + B64_CHARS[(n >> 12) & 63] +
             (i + 1 < bytes.length ? B64_CHARS[(n >> 6) & 63] : '=') +
             (i + 2 < bytes.length ? B64_CHARS[n & 63] : '=');
    }
    return out;
  }
  function base64ToBytes(b64) {
    var clean = String(b64 || '').replace(/[^A-Za-z0-9+/=]/g, '');
    var len = clean.length;
    var pad = clean.endsWith('==') ? 2 : (clean.endsWith('=') ? 1 : 0);
    var out = new Uint8Array(Math.max(0, (len * 3 / 4) - pad));
    var p = 0;
    for (var i = 0; i < len; i += 4) {
      var c0 = B64_CHARS.indexOf(clean[i]);
      var c1 = B64_CHARS.indexOf(clean[i + 1]);
      var c2 = B64_CHARS.indexOf(clean[i + 2]);
      var c3 = B64_CHARS.indexOf(clean[i + 3]);
      var n = (c0 << 18) | (c1 << 12) | ((c2 >= 0 ? c2 : 0) << 6) | (c3 >= 0 ? c3 : 0);
      if (p < out.length) out[p++] = (n >> 16) & 255;
      if (c2 >= 0 && p < out.length) out[p++] = (n >> 8) & 255;
      if (c3 >= 0 && p < out.length) out[p++] = n & 255;
    }
    return out;
  }
  function utf8ToBytes(str) {
    if (typeof TextEncoder !== 'undefined') return new TextEncoder().encode(String(str));
    var s = unescape(encodeURIComponent(String(str)));
    var out = new Uint8Array(s.length);
    for (var i = 0; i < s.length; i++) out[i] = s.charCodeAt(i);
    return out;
  }
  function bytesToUtf8(bytes) {
    if (typeof TextDecoder !== 'undefined') return new TextDecoder('utf-8').decode(bytes);
    var s = '';
    for (var i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
    try { return decodeURIComponent(escape(s)); } catch (_) { return s; }
  }

  function decodeBytesWithEncoding(bytes, encoding) {
    var enc = String(encoding || 'utf8').toLowerCase();
    if (enc === 'utf8' || enc === 'utf-8') return bytesToUtf8(bytes);
    if (enc === 'base64') return bytesToBase64(bytes);
    if (enc === 'hex') {
      var hex = '';
      for (var i = 0; i < bytes.length; i++) {
        hex += (bytes[i] < 16 ? '0' : '') + bytes[i].toString(16);
      }
      return hex;
    }
    if (enc === 'ascii' || enc === 'latin1' || enc === 'binary') {
      var out = '';
      for (var j = 0; j < bytes.length; j++) {
        out += String.fromCharCode(enc === 'ascii' ? (bytes[j] & 0x7f) : bytes[j]);
      }
      return out;
    }
    if (enc === 'ucs2' || enc === 'ucs-2' || enc === 'utf16le' || enc === 'utf-16le') {
      var ucs = '';
      for (var k = 0; k + 1 < bytes.length; k += 2) {
        ucs += String.fromCharCode(bytes[k] | (bytes[k + 1] << 8));
      }
      return ucs;
    }
    return bytesToUtf8(bytes);
  }
  function encodeStringWithEncoding(str, encoding) {
    var s = String(str || '');
    var enc = String(encoding || 'utf8').toLowerCase();
    if (enc === 'base64') return base64ToBytes(s);
    if (enc === 'hex') {
      var clean = s.replace(/[^0-9a-fA-F]/g, '');
      var out = new Uint8Array(Math.floor(clean.length / 2));
      for (var i = 0; i < out.length; i++) out[i] = parseInt(clean.slice(i * 2, i * 2 + 2), 16) || 0;
      return out;
    }
    if (enc === 'ascii' || enc === 'latin1' || enc === 'binary') {
      var bytes = new Uint8Array(s.length);
      for (var j = 0; j < s.length; j++) bytes[j] = s.charCodeAt(j) & (enc === 'ascii' ? 0x7f : 0xff);
      return bytes;
    }
    if (enc === 'ucs2' || enc === 'ucs-2' || enc === 'utf16le' || enc === 'utf-16le') {
      var uBytes = new Uint8Array(s.length * 2);
      for (var k = 0; k < s.length; k++) {
        var code = s.charCodeAt(k);
        uBytes[k * 2] = code & 0xff;
        uBytes[k * 2 + 1] = (code >> 8) & 0xff;
      }
      return uBytes;
    }
    return utf8ToBytes(s);
  }
  function md5Hex(bytes) {
    var data = bytes instanceof Uint8Array ? bytes : utf8ToBytes(bytes);
    var n = data.length;
    var wordCount = (((n + 8) >>> 6) + 1) * 16;
    var words = new Uint32Array(wordCount);
    for (var i = 0; i < n; i++) words[i >> 2] |= data[i] << ((i % 4) * 8);
    words[n >> 2] |= 0x80 << ((n % 4) * 8);
    words[wordCount - 2] = (n * 8) >>> 0;
    words[wordCount - 1] = Math.floor((n * 8) / 4294967296);
    var a0 = 0x67452301, b0 = 0xefcdab89, c0 = 0x98badcfe, d0 = 0x10325476;
    var S = [7,12,17,22,7,12,17,22,7,12,17,22,7,12,17,22,5,9,14,20,5,9,14,20,5,9,14,20,5,9,14,20,4,11,16,23,4,11,16,23,4,11,16,23,4,11,16,23,6,10,15,21,6,10,15,21,6,10,15,21,6,10,15,21];
    var K = [
      0xd76aa478,0xe8c7b756,0x242070db,0xc1bdceee,0xf57c0faf,0x4787c62a,0xa8304613,0xfd469501,
      0x698098d8,0x8b44f7af,0xffff5bb1,0x895cd7be,0x6b901122,0xfd987193,0xa679438e,0x49b40821,
      0xf61e2562,0xc040b340,0x265e5a51,0xe9b6c7aa,0xd62f105d,0x02441453,0xd8a1e681,0xe7d3fbc8,
      0x21e1cde6,0xc33707d6,0xf4d50d87,0x455a14ed,0xa9e3e905,0xfcefa3f8,0x676f02d9,0x8d2a4c8a,
      0xfffa3942,0x8771f681,0x6d9d6122,0xfde5380c,0xa4beea44,0x4bdecfa9,0xf6bb4b60,0xbebfbc70,
      0x289b7ec6,0xeaa127fa,0xd4ef3085,0x04881d05,0xd9d4d039,0xe6db99e5,0x1fa27cf8,0xc4ac5665,
      0xf4292244,0x432aff97,0xab9423a7,0xfc93a039,0x655b59c3,0x8f0ccc92,0xffeff47d,0x85845dd1,
      0x6fa87e4f,0xfe2ce6e0,0xa3014314,0x4e0811a1,0xf7537e82,0xbd3af235,0x2ad7d2bb,0xeb86d391
    ];
    for (var j = 0; j < wordCount; j += 16) {
      var A = a0, B = b0, C = c0, D = d0;
      for (var k = 0; k < 64; k++) {
        var F, g;
        if (k < 16) { F = (B & C) | ((~B) & D); g = k; }
        else if (k < 32) { F = (D & B) | ((~D) & C); g = (5 * k + 1) % 16; }
        else if (k < 48) { F = B ^ C ^ D; g = (3 * k + 5) % 16; }
        else { F = C ^ (B | (~D)); g = (7 * k) % 16; }
        F = (F + A + K[k] + words[j + g]) >>> 0;
        A = D; D = C; C = B;
        B = (B + ((F << S[k]) | (F >>> (32 - S[k])))) >>> 0;
      }
      a0 = (a0 + A) >>> 0; b0 = (b0 + B) >>> 0; c0 = (c0 + C) >>> 0; d0 = (d0 + D) >>> 0;
    }
    var out = '';
    [a0, b0, c0, d0].forEach(function (w) {
      for (var b = 0; b < 4; b++) {
        var v = (w >>> (b * 8)) & 0xff;
        out += (v < 16 ? '0' : '') + v.toString(16);
      }
    });
    return out;
  }
  function sha1Hex(bytes) {
    var data = bytes instanceof Uint8Array ? bytes : utf8ToBytes(bytes);
    var n = data.length;
    var wordCount = (((n + 8) >>> 6) + 1) * 16;
    var words = new Uint32Array(wordCount);
    for (var i = 0; i < n; i++) words[i >> 2] |= data[i] << ((3 - (i % 4)) * 8);
    words[n >> 2] |= 0x80 << ((3 - (n % 4)) * 8);
    words[wordCount - 2] = Math.floor((n * 8) / 4294967296);
    words[wordCount - 1] = (n * 8) >>> 0;
    var h0 = 0x67452301, h1 = 0xefcdab89, h2 = 0x98badcfe, h3 = 0x10325476, h4 = 0xc3d2e1f0;
    var w = new Uint32Array(80);
    for (var j = 0; j < wordCount; j += 16) {
      for (var t = 0; t < 16; t++) w[t] = words[j + t];
      for (var t2 = 16; t2 < 80; t2++) {
        var x = w[t2 - 3] ^ w[t2 - 8] ^ w[t2 - 14] ^ w[t2 - 16];
        w[t2] = ((x << 1) | (x >>> 31)) >>> 0;
      }
      var a = h0, b = h1, c = h2, d = h3, e = h4;
      for (var k = 0; k < 80; k++) {
        var f, kk;
        if (k < 20) { f = (b & c) | ((~b) & d); kk = 0x5a827999; }
        else if (k < 40) { f = b ^ c ^ d; kk = 0x6ed9eba1; }
        else if (k < 60) { f = (b & c) | (b & d) | (c & d); kk = 0x8f1bbcdc; }
        else { f = b ^ c ^ d; kk = 0xca62c1d6; }
        var temp = ((((a << 5) | (a >>> 27)) >>> 0) + f + e + kk + w[k]) >>> 0;
        e = d; d = c; c = ((b << 30) | (b >>> 2)) >>> 0; b = a; a = temp;
      }
      h0 = (h0 + a) >>> 0; h1 = (h1 + b) >>> 0; h2 = (h2 + c) >>> 0; h3 = (h3 + d) >>> 0; h4 = (h4 + e) >>> 0;
    }
    var out = '';
    [h0, h1, h2, h3, h4].forEach(function (v) {
      for (var b = 3; b >= 0; b--) {
        var ch = (v >>> (b * 8)) & 0xff;
        out += (ch < 16 ? '0' : '') + ch.toString(16);
      }
    });
    return out;
  }

  var wxFsFiles = {};
  var wxFsDirs = { 'wxfile://usr': true, 'wxfile://tmp': true };
  var nextTmpFileId = 1;
  var nextFdId = 10;
  var wxOpenFds = {};
  var WX_FS_LS_PREFIX = '__wx_fs__:' + appId + ':';
  try {
    if (typeof global.localStorage !== 'undefined' && global.localStorage) {
      for (var lsi = 0; lsi < global.localStorage.length; lsi++) {
        var lk = global.localStorage.key(lsi);
        if (lk && lk.indexOf(WX_FS_LS_PREFIX) === 0) {
          var fp = lk.slice(WX_FS_LS_PREFIX.length);
          var rawB64 = global.localStorage.getItem(lk);
          if (typeof rawB64 === 'string') {
            wxFsFiles[fp] = base64ToBytes(rawB64);
            var parts = fp.split('/');
            var acc = 'wxfile://usr';
            for (var pi = 3; pi < parts.length - 1; pi++) {
              acc += '/' + parts[pi];
              wxFsDirs[acc] = true;
            }
          }
        }
      }
    }
  } catch (_) {}
  function persistFsPath(np, bytesOrNull) {
    if (!np || np.indexOf('wxfile://usr/') !== 0) return;
    try {
      if (typeof global.localStorage === 'undefined' || !global.localStorage) return;
      if (bytesOrNull) {
        global.localStorage.setItem(WX_FS_LS_PREFIX + np, bytesToBase64(bytesOrNull));
      } else {
        global.localStorage.removeItem(WX_FS_LS_PREFIX + np);
      }
    } catch (_) {}
  }
  function normWxFilePath(p) {
    var s = String(p || '').trim();
    if (!s) return '';
    if (s.indexOf('wxfile://') !== 0) {
      s = 'wxfile://usr/' + s.replace(/^\/+/, '');
    }
    return s.replace(/\/+/g, '/').replace('wxfile:/', 'wxfile://').replace(/\/$/, '') || 'wxfile://usr';
  }
  function fsReadBytes(path) {
    var np = normWxFilePath(path);
    if (!Object.prototype.hasOwnProperty.call(wxFsFiles, np)) return null;
    return wxFsFiles[np];
  }
  function fsEnsureParentDirs(np) {
    var parts = np.split('/');
    if (parts.length <= 3) return;
    var cur = parts[0] + '//' + parts[2];
    wxFsDirs[cur] = true;
    for (var i = 3; i < parts.length - 1; i++) {
      cur += '/' + parts[i];
      wxFsDirs[cur] = true;
    }
  }
  function fsWriteBytes(path, bytes) {
    var np = normWxFilePath(path);
    fsEnsureParentDirs(np);
    var u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
    wxFsFiles[np] = u8;
    persistFsPath(np, u8);
    return np;
  }

  function applyThemeToDom(theme) {
    currentTheme = theme === 'dark' ? 'dark' : 'light';
    if (typeof document !== 'undefined' && document.documentElement) {
      document.documentElement.setAttribute('data-wx-theme', currentTheme);
      document.documentElement.setAttribute('data-wx-darkmode', cfg.darkmode ? 'true' : 'false');
      document.documentElement.setAttribute('data-wx-style', cfg.style || 'default');
    }
  }
  applyThemeToDom(currentTheme);

  // ---- `wx.*` Public API Surface ----
  var privacyAuthListeners = [];
  var pendingPrivacyResolvers = [];
  var privacySettingState = { needAuthorization: false, privacyContractName: '微信小程序隐私保护指引' };
  function resolvePendingPrivacyAuthorizations(evName, buttonId) {
    var pending = pendingPrivacyResolvers.splice(0);
    pending.forEach(function (fn) {
      try { fn({ event: evName || 'agree', buttonId: buttonId || '' }); } catch (_) {}
    });
  }
  var subscriptionItemSettings = {};
  var updateManagerState = {
    checkCbs: [],
    readyCbs: [],
    failedCbs: [],
    lastCheck: null,
    lastReady: false,
    lastFailed: false
  };
  var globalSocketListeners = { open: [], message: [], close: [], error: [] };
  var globalSocketTask = null;
  var activeSockets = {};
  var nextSocketId = 1;
  var activeRequests = {};
  var nextRequestId = 1;
  var wxBase = {
    getLaunchOptionsSync: makeLaunchOptions,
    getEnterOptionsSync: makeLaunchOptions,
    env: { USER_DATA_PATH: 'wxfile://usr' },
    cloud: {
      init: function () {},
      callFunction: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'cloud.callFunction:fail not supported' }); }); },
      database: function () { return {}; }
    },
    arrayBufferToBase64: function (buf) {
      if (!buf) return '';
      var bytes = buf instanceof ArrayBuffer ? new Uint8Array(buf) : (ArrayBuffer.isView(buf) ? new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength) : new Uint8Array(0));
      return bytesToBase64(bytes);
    },
    base64ToArrayBuffer: function (b64) {
      return base64ToBytes(b64).buffer;
    },
    getAccountInfoSync: function () {
      return {
        miniProgram: {
          appId: appId,
          envVersion: launchInfo.versionType === 1 ? 'develop' : (launchInfo.versionType === 2 ? 'trial' : 'release'),
          version: String(launchInfo.version || '')
        }
      };
    },
    getSystemInfoSync: function () {
      var w = (typeof window !== 'undefined' && window.innerWidth) ? window.innerWidth : 390;
      var h = (typeof window !== 'undefined' && window.innerHeight) ? window.innerHeight : 844;
      var dpr = (typeof window !== 'undefined' && window.devicePixelRatio) ? window.devicePixelRatio : 3;
      var insets = global.__wxSafeAreaInsets || {};
      var topInset = (typeof insets.top === 'number' && insets.top >= 0) ? Math.round(insets.top) : 44;
      var bottomInset = (typeof insets.bottom === 'number' && insets.bottom >= 0) ? Math.round(insets.bottom) : 34;
      return {
        brand: 'Apple',
        model: 'iPhone',
        pixelRatio: dpr,
        screenWidth: w,
        screenHeight: h,
        windowWidth: w,
        windowHeight: h,
        statusBarHeight: topInset,
        language: 'zh_CN',
        version: '8.0.81',
        system: 'iOS 18.0',
        platform: 'ios',
        SDKVersion: '3.17.5',
        theme: currentTheme,
        host: { env: 'WeChat', appId: '' },
        safeArea: { top: topInset, left: 0, right: w, bottom: Math.max(0, h - bottomInset), width: w, height: Math.max(0, h - topInset - bottomInset) }
      };
    },
    getSystemInfo: function (opts) {
      return wrapAsync(opts, function (ok) { ok(global.wx.getSystemInfoSync()); });
    },
    getWindowInfo: function () {
      var w = (typeof window !== 'undefined' && window.innerWidth) ? window.innerWidth : 390;
      var h = (typeof window !== 'undefined' && window.innerHeight) ? window.innerHeight : 844;
      var dpr = (typeof window !== 'undefined' && window.devicePixelRatio) ? window.devicePixelRatio : 3;
      var insets = global.__wxSafeAreaInsets || {};
      var topInset = (typeof insets.top === 'number' && insets.top >= 0) ? Math.round(insets.top) : 44;
      var bottomInset = (typeof insets.bottom === 'number' && insets.bottom >= 0) ? Math.round(insets.bottom) : 34;
      return {
        pixelRatio: dpr,
        screenWidth: w,
        screenHeight: h,
        windowWidth: w,
        windowHeight: h,
        statusBarHeight: topInset,
        screenTop: 0,
        safeArea: { top: topInset, left: 0, right: w, bottom: Math.max(0, h - bottomInset), width: w, height: Math.max(0, h - topInset - bottomInset) }
      };
    },
    getDeviceInfo: function () {
      return {
        abi: 'arm64-v8a',
        benchmarkLevel: 50,
        brand: 'Apple',
        cpuType: 'Apple A17 Pro',
        model: 'iPhone',
        platform: 'ios',
        system: 'iOS 18.0',
        memorySize: 6144
      };
    },
    getAppBaseInfo: function () {
      return {
        SDKVersion: '3.17.5',
        enableDebug: false,
        host: { env: 'WeChat', appId: '' },
        language: 'zh_CN',
        theme: currentTheme,
        version: '8.0.81'
      };
    },
    getSystemSetting: function () { return { bluetoothEnabled: true, locationEnabled: true, wifiEnabled: true, deviceOrientation: 'portrait' }; },
    getAppAuthorizeSetting: function () { return { albumAuthorized: 'authorized', cameraAuthorized: 'authorized', locationAuthorized: 'authorized', microphoneAuthorized: 'authorized', notificationAuthorized: 'authorized' }; },
    getDeviceBenchmarkInfo: function (opts) { return wrapAsync(opts, function (ok) { ok({ benchmarkLevel: 50, modelLevel: 50, errMsg: 'getDeviceBenchmarkInfo:ok' }); }); },
    getRendererUserAgent: function () {
      return Promise.resolve((typeof navigator !== 'undefined' && navigator.userAgent) || 'MicroMessenger/8.0.81');
    },
    loadFontFace: function (opts) {
      opts = opts || {};
      return wrapAsync(opts, function (ok, fail) {
        var fam = String(opts.family || '').trim();
        var topPageRoute = (pageStack && pageStack.length && pageStack[pageStack.length - 1]) ? pageStack[pageStack.length - 1].route : '';
        var src = String(opts.source || '').trim().replace(/url\(\s*(['"]?)\/\//gi, 'url($1https://').replace(/url\(\s*(['"]?)([^)'"]+)\1\s*\)/gi, function (full, q, rawUrl) {
          var trimmed = String(rawUrl || '').trim();
          if (!trimmed || /^(https?:|data:|blob:|wxapp:|#|\/\/)/i.test(trimmed)) return full;
          return 'url(' + (q || '"') + resolveAssetUrl(trimmed, topPageRoute) + (q || '"') + ')';
        });
        if (!fam || !src) {
          fail({ status: 'error', errMsg: 'loadFontFace:fail invalid family or source' });
          return;
        }
        if (typeof global.FontFace === 'function' && typeof document !== 'undefined' && document.fonts) {
          try {
            var ff = new global.FontFace(fam, src, opts.desc || {});
            ff.load().then(function (loaded) {
              document.fonts.add(loaded);
              ok({ status: 'loaded', errMsg: 'loadFontFace:ok' });
            }).catch(function (err) {
              fail({ status: 'error', errMsg: 'loadFontFace:fail ' + err });
            });
            return;
          } catch (_) {}
        }
        if (typeof document !== 'undefined' && document.head) {
          var st = document.createElement('style');
          st.setAttribute('data-wx-font', fam);
          st.textContent = '@font-face{font-family:"' + fam.replace(/"/g, '') + '";src:' + src + ';}';
          document.head.appendChild(st);
        }
        ok({ status: 'loaded', errMsg: 'loadFontFace:ok' });
      });
    },
    getMenuButtonBoundingClientRect: function () {
      var w = (typeof window !== 'undefined' && window.innerWidth) ? window.innerWidth : 390;
      var insets = global.__wxSafeAreaInsets || {};
      var topInset = (typeof insets.top === 'number' && insets.top >= 0) ? Math.round(insets.top) : 44;
      var capTop = topInset + 6;
      return { width: 87, height: 32, top: capTop, right: w - 10, bottom: capTop + 32, left: w - 97 };
    },
    canIUse: function (schema) {
      var s = String(schema || '').trim();
      if (!s) return false;
      var parts = s.split('.');
      var head = parts[0];
      var compAttrs = {
        'view': ['hover-class', 'hover-stop-propagation', 'hover-start-time', 'hover-stay-time'],
        'scroll-view': ['scroll-x', 'scroll-y', 'upper-threshold', 'lower-threshold', 'scroll-top', 'scroll-left', 'scroll-into-view', 'scroll-with-animation', 'enable-back-to-top', 'refresher-enabled', 'refresher-threshold', 'refresher-triggered', 'enhanced', 'paging-enabled', 'show-scrollbar'],
        'swiper': ['indicator-dots', 'indicator-color', 'indicator-active-color', 'autoplay', 'current', 'current-item-id', 'interval', 'duration', 'circular', 'vertical', 'previous-margin', 'next-margin', 'display-multiple-items'],
        'swiper-item': ['item-id'],
        'movable-area': ['scale-area'],
        'movable-view': ['direction', 'inertia', 'out-of-bounds', 'x', 'y', 'damping', 'friction', 'disabled', 'scale', 'scale-min', 'scale-max', 'scale-value'],
        'cover-view': ['scroll-top'],
        'cover-image': ['src'],
        'root-portal': ['enable'],
        'icon': ['type', 'size', 'color'],
        'text': ['selectable', 'user-select', 'space', 'decode'],
        'rich-text': ['nodes', 'space'],
        'progress': ['percent', 'show-info', 'border-radius', 'font-size', 'stroke-width', 'color', 'activeColor', 'backgroundColor', 'active'],
        'button': ['size', 'type', 'plain', 'disabled', 'loading', 'form-type', 'open-type', 'hover-class', 'app-parameter'],
        'checkbox': ['value', 'disabled', 'checked', 'color'],
        'checkbox-group': [],
        'radio': ['value', 'disabled', 'checked', 'color'],
        'radio-group': [],
        'form': ['report-submit'],
        'input': ['value', 'type', 'password', 'placeholder', 'placeholder-style', 'placeholder-class', 'disabled', 'maxlength', 'focus', 'confirm-type', 'confirm-hold', 'cursor', 'selection-start', 'selection-end'],
        'textarea': ['value', 'placeholder', 'placeholder-style', 'placeholder-class', 'disabled', 'maxlength', 'auto-height', 'focus', 'confirm-type'],
        'label': ['for'],
        'picker': ['mode', 'range', 'range-key', 'value', 'disabled', 'start', 'end', 'fields'],
        'picker-view': ['value', 'indicator-style', 'indicator-class', 'mask-style', 'mask-class'],
        'picker-view-column': [],
        'slider': ['min', 'max', 'step', 'disabled', 'value', 'color', 'selected-color', 'activeColor', 'backgroundColor', 'block-size', 'block-color', 'show-value'],
        'switch': ['checked', 'disabled', 'type', 'color'],
        'navigator': ['target', 'url', 'open-type', 'delta', 'app-id', 'path', 'extra-data'],
        'image': ['src', 'mode', 'lazy-load', 'show-menu-by-longpress'],
        'video': ['src', 'duration', 'controls', 'autoplay', 'loop', 'muted', 'initial-time', 'poster', 'show-play-btn', 'show-center-play-btn', 'enable-progress-gesture'],
        'canvas': ['type', 'canvas-id', 'disable-scroll'],
        'open-data': ['type', 'open-gid'],
        'web-view': ['src'],
        'page-container': ['show', 'duration', 'z-index', 'overlay', 'position', 'round', 'close-on-slide-down'],
        'page-meta': ['background-text-style', 'background-color', 'root-font-size', 'page-style'],
        'navigation-bar': ['title', 'loading', 'front-color', 'background-color'],
        'map': ['longitude', 'latitude', 'scale', 'markers', 'polyline', 'show-location'],
        'slot': ['name']
      };
      if (Object.prototype.hasOwnProperty.call(compAttrs, head)) {
        if (parts.length === 1) return true;
        var attr = parts[1];
        if (head === 'button' && attr === 'open-type' && parts[2]) {
          return ['contact', 'share', 'getPhoneNumber', 'getRealtimePhoneNumber', 'getUserInfo', 'launchApp', 'openSetting', 'feedback', 'chooseAvatar', 'agreePrivacyAuthorization'].indexOf(parts[2]) >= 0;
        }
        if (head === 'canvas' && attr === 'type' && parts[2]) {
          return parts[2] === '2d' || parts[2] === 'webgl';
        }
        return compAttrs[head].indexOf(attr) >= 0;
      }
      if (head === 'SelectorQuery') {
        if (parts.length === 1) return true;
        return ['in', 'select', 'selectAll', 'selectViewport', 'boundingClientRect', 'scrollOffset', 'fields', 'context', 'node', 'exec'].indexOf(parts[1]) >= 0;
      }
      if (head === 'FileSystemManager') {
        if (parts.length === 1) return true;
        return typeof wxBase.getFileSystemManager()[parts[1]] === 'function';
      }
      if (Object.prototype.hasOwnProperty.call(wxBase, head)) {
        return true;
      }
      return false;
    },
    getUpdateManager: function () {
      return {
        onCheckForUpdate: function (cb) {
          if (typeof cb !== 'function') return;
          updateManagerState.checkCbs.push(cb);
          if (updateManagerState.lastCheck) {
            setTimeout(function () { try { cb(updateManagerState.lastCheck); } catch (_) {} }, 0);
          } else if (!hasHostBridge()) {
            setTimeout(function () { try { cb({ hasUpdate: false }); } catch (_) {} }, 0);
          }
        },
        onUpdateReady: function (cb) {
          if (typeof cb !== 'function') return;
          updateManagerState.readyCbs.push(cb);
          if (updateManagerState.lastReady) {
            setTimeout(function () { try { cb({}); } catch (_) {} }, 0);
          }
        },
        onUpdateFailed: function (cb) {
          if (typeof cb !== 'function') return;
          updateManagerState.failedCbs.push(cb);
          if (updateManagerState.lastFailed) {
            setTimeout(function () { try { cb({}); } catch (_) {} }, 0);
          }
        },
        applyUpdate: function () {
          sendToHost('applyUpdate', {});
        }
      };
    },
    getNetworkType: function (opts) {
      return wrapAsync(opts, function (ok) { ok({ networkType: 'wifi', errMsg: 'getNetworkType:ok' }); });
    },
    onNetworkStatusChange: function (cb) { addAppListener('networkStatusChange', cb); },
    offNetworkStatusChange: function (cb) { removeAppListener('networkStatusChange', cb); },
    onUserCaptureScreen: function (cb) { addAppListener('userCaptureScreen', cb); },
    offUserCaptureScreen: function (cb) { removeAppListener('userCaptureScreen', cb); },
    onAppShow: function (cb) { addAppListener('appShow', cb); },
    offAppShow: function (cb) { removeAppListener('appShow', cb); },
    onAppHide: function (cb) { addAppListener('appHide', cb); },
    offAppHide: function (cb) { removeAppListener('appHide', cb); },
    onAppRoute: function (cb) { addAppListener('appRoute', cb); },
    offAppRoute: function (cb) { removeAppListener('appRoute', cb); },
    onPageNotFound: function (cb) { addAppListener('pageNotFound', cb); },
    offPageNotFound: function (cb) { removeAppListener('pageNotFound', cb); },
    onError: function (cb) { addAppListener('error', cb); },
    offError: function (cb) { removeAppListener('error', cb); },
    onUnhandledRejection: function (cb) { addAppListener('unhandledRejection', cb); },
    offUnhandledRejection: function (cb) { removeAppListener('unhandledRejection', cb); },
    onThemeChange: function (cb) { addAppListener('themeChange', cb); },
    offThemeChange: function (cb) { removeAppListener('themeChange', cb); },
    onWindowResize: function (cb) { addAppListener('windowResize', cb); },
    offWindowResize: function (cb) { removeAppListener('windowResize', cb); },
    onMemoryWarning: function (cb) { addAppListener('memoryWarning', cb); },
    offMemoryWarning: function (cb) { removeAppListener('memoryWarning', cb); },
    onKeyboardHeightChange: function (cb) { addAppListener('keyboardHeightChange', cb); },
    offKeyboardHeightChange: function (cb) { removeAppListener('keyboardHeightChange', cb); },
    showShareMenu: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'showShareMenu:ok' }); }); },
    hideShareMenu: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'hideShareMenu:ok' }); }); },
    updateShareMenu: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'updateShareMenu:ok' }); }); },
    nextTick: function (cb) { if (typeof cb === 'function') setTimeout(cb, 0); },
    createIntersectionObserver: function (comp, opts) {
      var rootEl = null;
      var rootSelector = null;
      var rootMargins = null;
      var rootMargin = '0px 0px 0px 0px';
      var thresholds = (opts && Array.isArray(opts.thresholds) && opts.thresholds.length) ? opts.thresholds : [0];
      var nativeObs = null;
      var disconnected = false;
      var targetSelectorSaved = null;
      var observerCb = null;
      var regEntry = null;
      function resolveOwnerPage(c) {
        var cur = c;
        var hops = 0;
        while (cur && hops < 32) {
          if (cur.__pageInstance) return cur.__pageInstance;
          if (pageStack.indexOf(cur) >= 0) return cur;
          if (!cur.__ownerInstance) break;
          cur = cur.__ownerInstance;
          hops++;
        }
        return pageStack.length ? pageStack[pageStack.length - 1] : null;
      }
      var ownerPage = resolveOwnerPage(comp);
      function fmtMargins(m) {
        if (!m) return '0px 0px 0px 0px';
        return (m.top || 0) + 'px ' + (m.right || 0) + 'px ' + (m.bottom || 0) + 'px ' + (m.left || 0) + 'px';
      }
      function attachObserver() {
        if (nativeObs) {
          try { nativeObs.disconnect(); } catch (_) {}
          nativeObs = null;
        }
        if (disconnected || typeof observerCb !== 'function') return;
        if (comp && comp.__detached) return;
        if (ownerPage && ownerPage.__unloaded) return;
        if (ownerPage && pageStack.length && pageStack[pageStack.length - 1] !== ownerPage) return;
        var scopeRoot = (comp && comp.__el) || (typeof document !== 'undefined' && document.getElementById && document.getElementById('__wx_page_root__')) || (typeof document !== 'undefined' ? document : null);
        if (comp && comp.__el && comp.__el.isConnected === false) return;
        if (rootSelector && scopeRoot) {
          rootEl = queryScopedOne(scopeRoot, rootSelector, comp);
        }
        var targets = (scopeRoot && targetSelectorSaved) ? queryScopedAll(scopeRoot, targetSelectorSaved, comp) : [];
        if (typeof global.IntersectionObserver === 'function' && targets.length) {
          try {
            nativeObs = new global.IntersectionObserver(function (entries) {
              for (var ei = 0; ei < entries.length; ei++) {
                if (disconnected || (comp && comp.__detached)) break;
                if (ownerPage && pageStack.length && pageStack[pageStack.length - 1] !== ownerPage) continue;
                var entry = entries[ei];
                var t = entry.target || {};
                if (t && t.isConnected === false) continue;
                var bcr = entry.boundingClientRect || { left: 0, right: 0, top: 0, bottom: 0, width: 0, height: 0 };
                if (bcr.width === 0 && bcr.height === 0 && bcr.top === 0 && bcr.bottom === 0 && !entry.isIntersecting) {
                  continue;
                }
                observerCb({
                  id: t.id || '',
                  dataset: Object.assign({}, t.dataset || {}),
                  intersectionRatio: entry.intersectionRatio || 0,
                  intersectionRect: entry.intersectionRect || { left: 0, right: 0, top: 0, bottom: 0, width: 0, height: 0 },
                  boundingClientRect: bcr,
                  relativeRect: entry.rootBounds || { left: 0, right: 390, top: 0, bottom: 844, width: 390, height: 844 },
                  time: Date.now()
                });
              }
            }, { root: rootEl, rootMargin: rootMargin, threshold: thresholds });
            targets.forEach(function (t) { nativeObs.observe(t); });
            return;
          } catch (_) {}
        }
        if (targets.length) {
          setTimeout(function () {
            for (var ti = 0; ti < targets.length; ti++) {
              if (disconnected || (comp && comp.__detached)) break;
              if (ownerPage && pageStack.length && pageStack[pageStack.length - 1] !== ownerPage) continue;
              var t = targets[ti];
              if (t && t.isConnected === false) continue;
              var rect = t.getBoundingClientRect ? t.getBoundingClientRect() : { left: 0, right: 0, top: 0, bottom: 0, width: 0, height: 0 };
              observerCb({
                id: t.id || '',
                dataset: Object.assign({}, t.dataset || {}),
                intersectionRatio: 1,
                intersectionRect: rect,
                boundingClientRect: rect,
                relativeRect: { left: 0, right: 390, top: 0, bottom: 844, width: 390, height: 844 },
                time: Date.now()
              });
            }
          }, 0);
        }
      }
      var ctrl = {
        relativeTo: function (selector, margins) {
          rootSelector = selector || null;
          rootMargins = margins || null;
          var scopeRoot = (comp && comp.__el) || (typeof document !== 'undefined' && document.getElementById && document.getElementById('__wx_page_root__')) || null;
          if (scopeRoot && selector) {
            rootEl = queryScopedOne(scopeRoot, selector, comp);
          }
          rootMargin = fmtMargins(margins);
          return ctrl;
        },
        relativeToViewport: function (margins) {
          rootSelector = null;
          rootMargins = margins || null;
          rootEl = null;
          rootMargin = fmtMargins(margins);
          return ctrl;
        },
        observe: function (targetSelector, cb) {
          if (typeof cb !== 'function' || disconnected) return ctrl;
          targetSelectorSaved = targetSelector;
          observerCb = cb;
          if (comp && Array.isArray(comp.__observers) && comp.__observers.indexOf(ctrl) < 0) {
            comp.__observers.push(ctrl);
          }
          if (ownerPage && Array.isArray(ownerPage.__activeIntersectionObservers) && !regEntry) {
            regEntry = { rebind: attachObserver, disconnect: ctrl.disconnect };
            ownerPage.__activeIntersectionObservers.push(regEntry);
          }
          attachObserver();
          return ctrl;
        },
        disconnect: function () {
          disconnected = true;
          if (nativeObs) { try { nativeObs.disconnect(); } catch (_) {} nativeObs = null; }
          if (ownerPage && Array.isArray(ownerPage.__activeIntersectionObservers) && regEntry) {
            ownerPage.__activeIntersectionObservers = ownerPage.__activeIntersectionObservers.filter(function (x) { return x !== regEntry; });
            regEntry = null;
          }
        }
      };
      return ctrl;
    },
    createMediaQueryObserver: function (comp) {
      var mql = null;
      var listener = null;
      var ctrl = {
        observe: function (descriptor, cb) {
          if (typeof cb !== 'function') return;
          var parts = [];
          if (descriptor) {
            if (descriptor.minWidth) parts.push('(min-width: ' + descriptor.minWidth + 'px)');
            if (descriptor.maxWidth) parts.push('(max-width: ' + descriptor.maxWidth + 'px)');
            if (descriptor.width) parts.push('(width: ' + descriptor.width + 'px)');
            if (descriptor.minHeight) parts.push('(min-height: ' + descriptor.minHeight + 'px)');
            if (descriptor.maxHeight) parts.push('(max-height: ' + descriptor.maxHeight + 'px)');
            if (descriptor.height) parts.push('(height: ' + descriptor.height + 'px)');
            if (descriptor.orientation) parts.push('(orientation: ' + descriptor.orientation + ')');
          }
          var query = parts.join(' and ') || 'all';
          if (typeof global.matchMedia === 'function') {
            mql = global.matchMedia(query);
            listener = function (ev) { cb({ matches: !!ev.matches }); };
            if (typeof mql.addEventListener === 'function') mql.addEventListener('change', listener);
            else if (typeof mql.addListener === 'function') mql.addListener(listener);
            setTimeout(function () { cb({ matches: !!mql.matches }); }, 0);
          } else {
            setTimeout(function () { cb({ matches: true }); }, 0);
          }
          if (comp && Array.isArray(comp.__observers)) comp.__observers.push(ctrl);
        },
        disconnect: function () {
          if (mql && listener) {
            if (typeof mql.removeEventListener === 'function') mql.removeEventListener('change', listener);
            else if (typeof mql.removeListener === 'function') mql.removeListener(listener);
          }
          mql = null;
          listener = null;
        }
      };
      return ctrl;
    },
    createSelectorQuery: function () {
      var scopeInst = null;
      var tasks = [];
      function measureElement(el, kind, fields) {
        if (!el) return null;
        var rect = (typeof el.getBoundingClientRect === 'function')
          ? el.getBoundingClientRect()
          : { left: 0, top: 0, right: 0, bottom: 0, width: 0, height: 0 };
        var ds = Object.assign({}, el.dataset || {});
        if (kind === 'rect') {
          return {
            id: el.id || '',
            dataset: ds,
            left: rect.left || 0,
            right: rect.right || 0,
            top: rect.top || 0,
            bottom: rect.bottom || 0,
            width: rect.width || 0,
            height: rect.height || 0
          };
        }
        if (kind === 'scrollOffset') {
          return {
            id: el.id || '',
            dataset: ds,
            scrollLeft: el.scrollLeft || 0,
            scrollTop: el.scrollTop || 0,
            scrollWidth: el.scrollWidth || 0,
            scrollHeight: el.scrollHeight || 0
          };
        }
        if (kind === 'context') {
          var tname = (el.tagName || '').toUpperCase();
          var cid = (el.getAttribute && el.getAttribute('canvas-id')) || el.id || '';
          if (tname === 'WX-VIDEO') return { context: global.wx.createVideoContext(el.id) };
          if (tname === 'WX-CANVAS') return { context: global.wx.createCanvasContext(cid, scopeInst) };
          if (tname === 'WX-MAP') return { context: global.wx.createMapContext(el.id, scopeInst) };
          return { context: {} };
        }
        var out = {};
        var f = fields || {};
        if (f.id) out.id = el.id || '';
        if (f.dataset) out.dataset = ds;
        if (f.mark) out.mark = collectElementMarks(el);
        if (f.rect) {
          out.left = rect.left || 0;
          out.right = rect.right || 0;
          out.top = rect.top || 0;
          out.bottom = rect.bottom || 0;
        }
        if (f.size) {
          out.width = rect.width || 0;
          out.height = rect.height || 0;
        }
        if (f.scrollOffset) {
          out.scrollLeft = el.scrollLeft || 0;
          out.scrollTop = el.scrollTop || 0;
          out.scrollWidth = el.scrollWidth || 0;
          out.scrollHeight = el.scrollHeight || 0;
        }
        if (Array.isArray(f.properties)) {
          f.properties.forEach(function (pn) {
            out[pn] = el.getAttribute ? el.getAttribute(pn) : el[pn];
          });
        }
        if (Array.isArray(f.computedStyle)) {
          var cs = typeof global.getComputedStyle === 'function' ? global.getComputedStyle(el) : null;
          f.computedStyle.forEach(function (sn) {
            var key = String(sn || '');
            var camel = toCamelCase(key);
            var val = cs ? (cs[camel] || cs[key] || (typeof cs.getPropertyValue === 'function' ? cs.getPropertyValue(key) : '')) : '';
            if (!val && el.style) val = el.style[camel] || el.style[key] || '';
            out[key] = val || '';
          });
        }
        if (f.node) {
          if ((el.tagName || '').toUpperCase() === 'WX-SCROLL-VIEW') {
            out.node = {
              scrollTo: function (o) {
                o = o || {};
                if (typeof o.top === 'number') el.scrollTop = o.top;
                if (typeof o.left === 'number') el.scrollLeft = o.left;
              },
              scrollIntoView: function (sel) {
                var target = sel && el.querySelector ? el.querySelector(sel) : null;
                if (target && typeof target.scrollIntoView === 'function') target.scrollIntoView({ behavior: 'smooth' });
              }
            };
          } else {
            out.node = el.__wxCanvasEl || el;
          }
        }
        return out;
      }
      function makeRef(targetType, selector) {
        return {
          boundingClientRect: function (cb) { tasks.push({ targetType: targetType, selector: selector, kind: 'rect', cb: cb }); return q; },
          scrollOffset: function (cb) { tasks.push({ targetType: targetType, selector: selector, kind: 'scrollOffset', cb: cb }); return q; },
          fields: function (fields, cb) { tasks.push({ targetType: targetType, selector: selector, kind: 'fields', fields: fields, cb: cb }); return q; },
          context: function (cb) { tasks.push({ targetType: targetType, selector: selector, kind: 'context', cb: cb }); return q; },
          node: function (cb) { tasks.push({ targetType: targetType, selector: selector, kind: 'fields', fields: { node: true }, cb: cb }); return q; }
        };
      }
      var q = {
        in: function (comp) { scopeInst = comp; return q; },
        select: function (selector) { return makeRef('one', selector); },
        selectAll: function (selector) { return makeRef('all', selector); },
        selectViewport: function () { return makeRef('viewport', ''); },
        exec: function (execCb) {
          setTimeout(function () {
            var root = (scopeInst && scopeInst.__el)
              ? scopeInst.__el
              : ((typeof document !== 'undefined' && document.getElementById && document.getElementById('__wx_page_root__')) || (typeof document !== 'undefined' ? document : null));
            var results = [];
            for (var i = 0; i < tasks.length; i++) {
              var t = tasks[i];
              var res = null;
              if (t.targetType === 'viewport') {
                var w = (typeof window !== 'undefined' && window.innerWidth) ? window.innerWidth : 390;
                var h = (typeof window !== 'undefined' && window.innerHeight) ? window.innerHeight : 844;
                var docEl = (typeof document !== 'undefined') ? (document.documentElement || document.body) : null;
                res = {
                  id: '',
                  dataset: {},
                  left: 0,
                  top: 0,
                  right: w,
                  bottom: h,
                  width: w,
                  height: h,
                  scrollLeft: (typeof window !== 'undefined' && window.scrollX) || 0,
                  scrollTop: (typeof window !== 'undefined' && window.scrollY) || 0,
                  scrollWidth: (docEl && docEl.scrollWidth) || w,
                  scrollHeight: (docEl && docEl.scrollHeight) || h
                };
              } else if (root && t.selector) {
                try {
                  if (t.targetType === 'all') {
                    var list = queryScopedAll(root, t.selector, scopeInst);
                    res = list.map(function (el) { return measureElement(el, t.kind, t.fields); });
                  } else {
                    var el = queryScopedOne(root, t.selector, scopeInst);
                    res = measureElement(el, t.kind, t.fields);
                  }
                } catch (_) {
                  res = t.targetType === 'all' ? [] : null;
                }
              } else {
                res = t.targetType === 'all' ? [] : null;
              }
              if (typeof t.cb === 'function') {
                try { t.cb(res); } catch (e) { console.error('SelectorQuery callback error:', e); }
              }
              results.push(res);
            }
            if (typeof execCb === 'function') {
              try { execCb(results); } catch (e) { console.error('SelectorQuery exec error:', e); }
            }
          }, 0);
        }
      };
      return q;
    },
    createAnimation: function (opts) {
      var baseOpt = Object.assign({
        duration: 400,
        timingFunction: 'linear',
        delay: 0,
        transformOrigin: '50% 50% 0'
      }, opts || {});
      var curStyles = {};
      var curTransformMap = {};
      var curTransformOrder = [];
      var actions = [];
      function setTransform(key, val) {
        if (!Object.prototype.hasOwnProperty.call(curTransformMap, key)) {
          curTransformOrder.push(key);
        }
        curTransformMap[key] = val;
      }
      function fmtLen(v) {
        if (typeof v === 'number') return v === 0 ? '0px' : (v + 'px');
        if (typeof v === 'string') {
          return v.replace(/(-?\d+(?:\.\d+)?)rpx/gi, function (_, n) { return rpxToCss(Number(n)); });
        }
        return String(v);
      }
      var anim = {
        opacity: function (v) { curStyles.opacity = String(v); return anim; },
        backgroundColor: function (v) { curStyles.backgroundColor = String(v); return anim; },
        width: function (v) { curStyles.width = fmtLen(v); return anim; },
        height: function (v) { curStyles.height = fmtLen(v); return anim; },
        top: function (v) { curStyles.top = fmtLen(v); return anim; },
        right: function (v) { curStyles.right = fmtLen(v); return anim; },
        bottom: function (v) { curStyles.bottom = fmtLen(v); return anim; },
        left: function (v) { curStyles.left = fmtLen(v); return anim; },
        translate: function (tx, ty) { setTransform('translate', 'translate(' + fmtLen(tx || 0) + ', ' + fmtLen(ty || 0) + ')'); return anim; },
        translateX: function (v) { setTransform('translateX', 'translateX(' + fmtLen(v || 0) + ')'); return anim; },
        translateY: function (v) { setTransform('translateY', 'translateY(' + fmtLen(v || 0) + ')'); return anim; },
        translateZ: function (v) { setTransform('translateZ', 'translateZ(' + fmtLen(v || 0) + ')'); return anim; },
        translate3d: function (tx, ty, tz) { setTransform('translate3d', 'translate3d(' + fmtLen(tx || 0) + ', ' + fmtLen(ty || 0) + ', ' + fmtLen(tz || 0) + ')'); return anim; },
        scale: function (sx, sy) {
          var s1 = sx !== undefined ? sx : 1;
          var s2 = sy !== undefined ? sy : s1;
          setTransform('scale', sy !== undefined ? ('scale(' + s1 + ', ' + s2 + ')') : ('scale(' + s1 + ')'));
          return anim;
        },
        scaleX: function (v) { setTransform('scaleX', 'scaleX(' + (v !== undefined ? v : 1) + ')'); return anim; },
        scaleY: function (v) { setTransform('scaleY', 'scaleY(' + (v !== undefined ? v : 1) + ')'); return anim; },
        scaleZ: function (v) { setTransform('scaleZ', 'scaleZ(' + (v !== undefined ? v : 1) + ')'); return anim; },
        scale3d: function (sx, sy, sz) { setTransform('scale3d', 'scale3d(' + (sx !== undefined ? sx : 1) + ', ' + (sy !== undefined ? sy : 1) + ', ' + (sz !== undefined ? sz : 1) + ')'); return anim; },
        rotate: function (deg) { setTransform('rotate', 'rotate(' + (deg || 0) + 'deg)'); return anim; },
        rotateX: function (deg) { setTransform('rotateX', 'rotateX(' + (deg || 0) + 'deg)'); return anim; },
        rotateY: function (deg) { setTransform('rotateY', 'rotateY(' + (deg || 0) + 'deg)'); return anim; },
        rotateZ: function (deg) { setTransform('rotateZ', 'rotateZ(' + (deg || 0) + 'deg)'); return anim; },
        rotate3d: function (x, y, z, deg) { setTransform('rotate3d', 'rotate3d(' + (x || 0) + ', ' + (y || 0) + ', ' + (z || 0) + ', ' + (deg || 0) + 'deg)'); return anim; },
        skew: function (ax, ay) { setTransform('skew', 'skew(' + (ax || 0) + 'deg, ' + (ay || 0) + 'deg)'); return anim; },
        skewX: function (deg) { setTransform('skewX', 'skewX(' + (deg || 0) + 'deg)'); return anim; },
        skewY: function (deg) { setTransform('skewY', 'skewY(' + (deg || 0) + 'deg)'); return anim; },
        matrix: function (a, b, c, d, tx, ty) {
          var vals = [a !== undefined ? a : 1, b || 0, c || 0, d !== undefined ? d : 1, tx || 0, ty || 0];
          setTransform('matrix', 'matrix(' + vals.join(', ') + ')');
          return anim;
        },
        matrix3d: function () {
          var ident = [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1];
          var args = Array.prototype.slice.call(arguments);
          for (var i = 0; i < 16; i++) {
            if (args[i] !== undefined) ident[i] = args[i];
          }
          setTransform('matrix3d', 'matrix3d(' + ident.join(', ') + ')');
          return anim;
        },
        step: function (stepOpts) {
          actions.push({
            styles: Object.assign({}, curStyles),
            transforms: curTransformOrder.map(function (k) { return curTransformMap[k]; }),
            option: Object.assign({}, baseOpt, stepOpts || {})
          });
          return anim;
        },
        export: function () {
          var out = actions.slice();
          actions = [];
          return { actions: out };
        }
      };
      return anim;
    },
    createInnerAudioContext: function () {
      var audioEl = typeof Audio === 'function' ? new Audio() : null;
      var cbs = { play: [], pause: [], stop: [], ended: [], error: [], timeupdate: [], canplay: [] };
      function emit(name, arg) {
        (cbs[name] || []).slice().forEach(function (fn) { try { fn(arg); } catch (_) {} });
      }
      if (audioEl) {
        audioEl.addEventListener('play', function () { emit('play'); });
        audioEl.addEventListener('pause', function () { emit('pause'); });
        audioEl.addEventListener('ended', function () { emit('ended'); });
        audioEl.addEventListener('timeupdate', function () { emit('timeupdate'); });
        audioEl.addEventListener('canplay', function () { emit('canplay'); });
        audioEl.addEventListener('error', function () { emit('error', { errCode: -1, errMsg: 'audio error' }); });
      }
      var ctx = {
        play: function () { if (audioEl && audioEl.play) { try { audioEl.play().catch(function () {}); } catch (_) {} } else emit('play'); },
        pause: function () { if (audioEl && audioEl.pause) audioEl.pause(); else emit('pause'); },
        stop: function () { if (audioEl) { audioEl.pause(); try { audioEl.currentTime = 0; } catch (_) {} } emit('stop'); },
        seek: function (pos) { if (audioEl) { try { audioEl.currentTime = Number(pos) || 0; } catch (_) {} } },
        destroy: function () { if (audioEl) { audioEl.pause(); audioEl.src = ''; } Object.keys(cbs).forEach(function (k) { cbs[k] = []; }); },
        onPlay: function (fn) { if (typeof fn === 'function') cbs.play.push(fn); },
        onPause: function (fn) { if (typeof fn === 'function') cbs.pause.push(fn); },
        onStop: function (fn) { if (typeof fn === 'function') cbs.stop.push(fn); },
        onEnded: function (fn) { if (typeof fn === 'function') cbs.ended.push(fn); },
        onError: function (fn) { if (typeof fn === 'function') cbs.error.push(fn); },
        onTimeUpdate: function (fn) { if (typeof fn === 'function') cbs.timeupdate.push(fn); },
        onCanplay: function (fn) { if (typeof fn === 'function') cbs.canplay.push(fn); },
        offPlay: function (fn) { cbs.play = fn ? cbs.play.filter(function (f) { return f !== fn; }) : []; },
        offPause: function (fn) { cbs.pause = fn ? cbs.pause.filter(function (f) { return f !== fn; }) : []; },
        offStop: function (fn) { cbs.stop = fn ? cbs.stop.filter(function (f) { return f !== fn; }) : []; },
        offEnded: function (fn) { cbs.ended = fn ? cbs.ended.filter(function (f) { return f !== fn; }) : []; },
        offError: function (fn) { cbs.error = fn ? cbs.error.filter(function (f) { return f !== fn; }) : []; },
        offTimeUpdate: function (fn) { cbs.timeupdate = fn ? cbs.timeupdate.filter(function (f) { return f !== fn; }) : []; }
      };
      if (audioEl && Object.defineProperty) {
        Object.defineProperty(ctx, 'src', {
          get: function () { return audioEl.src; },
          set: function (v) { audioEl.src = resolveAssetUrl(String(v || '')); }
        });
        Object.defineProperty(ctx, 'autoplay', {
          get: function () { return audioEl.autoplay; },
          set: function (v) { audioEl.autoplay = !!v; }
        });
        Object.defineProperty(ctx, 'loop', {
          get: function () { return audioEl.loop; },
          set: function (v) { audioEl.loop = !!v; }
        });
        Object.defineProperty(ctx, 'volume', {
          get: function () { return audioEl.volume; },
          set: function (v) { audioEl.volume = Math.max(0, Math.min(1, Number(v))); }
        });
        Object.defineProperty(ctx, 'playbackRate', {
          get: function () { return audioEl.playbackRate; },
          set: function (v) { audioEl.playbackRate = Number(v) || 1; }
        });
        Object.defineProperty(ctx, 'currentTime', { get: function () { return audioEl.currentTime || 0; } });
        Object.defineProperty(ctx, 'duration', { get: function () { return audioEl.duration || 0; } });
        Object.defineProperty(ctx, 'paused', { get: function () { return audioEl.paused !== false; } });
      }
      return ctx;
    },
    setInnerAudioOption: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'setInnerAudioOption:ok' }); }); },
    createVideoContext: function (id) {
      function findVideo() {
        if (typeof document === 'undefined' || !id) return null;
        var host = document.getElementById(String(id));
        return (host && host.__wxVideoEl) || (host && host.querySelector && host.querySelector('video')) || null;
      }
      return {
        play: function () { var v = findVideo(); if (v && v.play) try { v.play().catch(function () {}); } catch (_) {} },
        pause: function () { var v = findVideo(); if (v && v.pause) v.pause(); },
        stop: function () { var v = findVideo(); if (v) { v.pause(); try { v.currentTime = 0; } catch (_) {} } },
        seek: function (pos) { var v = findVideo(); if (v) try { v.currentTime = Number(pos) || 0; } catch (_) {} },
        playbackRate: function (r) { var v = findVideo(); if (v) v.playbackRate = Number(r) || 1; },
        requestFullScreen: function () { var v = findVideo(); if (v && v.requestFullscreen) try { v.requestFullscreen(); } catch (_) {} },
        exitFullScreen: function () { if (typeof document !== 'undefined' && document.exitFullscreen) try { document.exitFullscreen(); } catch (_) {} },
        sendDanmu: function () {}
      };
    },
    canvasToTempFilePath: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var canvasEl = (opts && opts.canvas) || null;
        if (!canvasEl && opts && opts.canvasId && typeof document !== 'undefined') {
          var host = document.getElementById(String(opts.canvasId));
          canvasEl = (host && host.__wxCanvasEl) || (host && host.querySelector && host.querySelector('canvas')) || null;
        }
        if (!canvasEl || typeof canvasEl.toDataURL !== 'function') {
          fail({ errMsg: 'canvasToTempFilePath:fail canvas not found' });
          return;
        }
        try {
          var fmt = (opts && opts.fileType === 'jpg') ? 'jpeg' : 'png';
          var quality = (opts && typeof opts.quality === 'number') ? opts.quality : 1;
          var dataUrl = canvasEl.toDataURL('image/' + fmt, quality);
          var b64 = String(dataUrl).split(',')[1] || '';
          var path = 'wxfile://usr/canvas_' + Date.now() + '_' + Math.floor(Math.random() * 1000) + '.' + (fmt === 'jpeg' ? 'jpg' : 'png');
          fsWriteBytes(path, base64ToBytes(b64));
          ok({ tempFilePath: path, errMsg: 'canvasToTempFilePath:ok' });
        } catch (e) {
          fail({ errMsg: 'canvasToTempFilePath:fail ' + (e && e.message || e) });
        }
      });
    },
    createOffscreenCanvas: function (opts) {
      if (typeof document !== 'undefined' && document.createElement) {
        var c = document.createElement('canvas');
        c.width = (opts && opts.width) || 300;
        c.height = (opts && opts.height) || 150;
        return c;
      }
      return { width: (opts && opts.width) || 300, height: (opts && opts.height) || 150, getContext: function () { return null; } };
    },
    createCanvasContext: function (canvasId, compInst) {
      var ops = [];
      var ctxProxy = {
        setFillStyle: function (v) { ops.push(function (c) { c.fillStyle = v; }); },
        setStrokeStyle: function (v) { ops.push(function (c) { c.strokeStyle = v; }); },
        setLineWidth: function (v) { ops.push(function (c) { c.lineWidth = v; }); },
        setLineCap: function (v) { ops.push(function (c) { c.lineCap = v; }); },
        setLineJoin: function (v) { ops.push(function (c) { c.lineJoin = v; }); },
        setFontSize: function (v) { ops.push(function (c) { c.font = v + 'px sans-serif'; }); },
        setGlobalAlpha: function (v) { ops.push(function (c) { c.globalAlpha = v; }); },
        setTextAlign: function (v) { ops.push(function (c) { c.textAlign = v; }); },
        setTextBaseline: function (v) { ops.push(function (c) { c.textBaseline = v; }); },
        fillRect: function (x, y, w, h) { ops.push(function (c) { c.fillRect(x, y, w, h); }); },
        strokeRect: function (x, y, w, h) { ops.push(function (c) { c.strokeRect(x, y, w, h); }); },
        clearRect: function (x, y, w, h) { ops.push(function (c) { c.clearRect(x, y, w, h); }); },
        fillText: function (t, x, y, mw) { ops.push(function (c) { mw !== undefined ? c.fillText(t, x, y, mw) : c.fillText(t, x, y); }); },
        strokeText: function (t, x, y, mw) { ops.push(function (c) { mw !== undefined ? c.strokeText(t, x, y, mw) : c.strokeText(t, x, y); }); },
        measureText: function (t) {
          if (typeof document !== 'undefined' && document.createElement) {
            try {
              var off = document.createElement('canvas');
              var octx = off && off.getContext ? off.getContext('2d') : null;
              if (octx && typeof octx.measureText === 'function') {
                return octx.measureText(String(t || ''));
              }
            } catch (_) {}
          }
          return { width: String(t || '').length * 8 };
        },
        beginPath: function () { ops.push(function (c) { c.beginPath(); }); },
        closePath: function () { ops.push(function (c) { c.closePath(); }); },
        moveTo: function (x, y) { ops.push(function (c) { c.moveTo(x, y); }); },
        lineTo: function (x, y) { ops.push(function (c) { c.lineTo(x, y); }); },
        arc: function (x, y, r, s, e, ccw) { ops.push(function (c) { c.arc(x, y, r, s, e, ccw); }); },
        rect: function (x, y, w, h) { ops.push(function (c) { c.rect(x, y, w, h); }); },
        quadraticCurveTo: function (cx, cy, x, y) { ops.push(function (c) { c.quadraticCurveTo(cx, cy, x, y); }); },
        bezierCurveTo: function (c1x, c1y, c2x, c2y, x, y) { ops.push(function (c) { c.bezierCurveTo(c1x, c1y, c2x, c2y, x, y); }); },
        fill: function () { ops.push(function (c) { c.fill(); }); },
        stroke: function () { ops.push(function (c) { c.stroke(); }); },
        clip: function () { ops.push(function (c) { c.clip(); }); },
        save: function () { ops.push(function (c) { c.save(); }); },
        restore: function () { ops.push(function (c) { c.restore(); }); },
        translate: function (x, y) { ops.push(function (c) { c.translate(x, y); }); },
        rotate: function (a) { ops.push(function (c) { c.rotate(a); }); },
        scale: function (x, y) { ops.push(function (c) { c.scale(x, y); }); },
        drawImage: function () { var args = arguments; ops.push(function (c) { try { c.drawImage.apply(c, args); } catch (_) {} }); },
        createLinearGradient: function (x0, y0, x1, y1) {
          var stops = [];
          return { addColorStop: function (o, col) { stops.push([o, col]); }, __stops: stops, __coords: [x0, y0, x1, y1] };
        },
        createCircularGradient: function (x, y, r) {
          var stops = [];
          return { addColorStop: function (o, col) { stops.push([o, col]); }, __stops: stops, __coords: [x, y, 0, x, y, r] };
        },
        draw: function (reserve, cb) {
          setTimeout(function () {
            if (typeof document !== 'undefined') {
              var scope = (compInst && compInst.__el) || document;
              var hostEl = scope.querySelector && (scope.querySelector('wx-canvas[canvas-id="' + canvasId + '"]') || scope.querySelector('#' + canvasId));
              var cvs = (hostEl && hostEl.__wxCanvasEl) || (hostEl && hostEl.tagName === 'CANVAS' ? hostEl : null);
              var ctx = cvs && cvs.getContext ? cvs.getContext('2d') : null;
              if (ctx) {
                if (!reserve) ctx.clearRect(0, 0, cvs.width, cvs.height);
                ops.forEach(function (fn) { try { fn(ctx); } catch (_) {} });
              }
            }
            ops = [];
            if (typeof cb === 'function') cb();
          }, 0);
        }
      };
      return ctxProxy;
    },
    getFileSystemManager: function () {
      var makeStat = function (isDir, size) {
        var nowSec = Math.floor(Date.now() / 1000);
        return {
          mode: isDir ? 16877 : 33188,
          size: size || 0,
          lastAccessedTime: nowSec,
          lastModifiedTime: nowSec,
          isDirectory: function () { return isDir; },
          isFile: function () { return !isDir; }
        };
      };
      var fsm = {
        accessSync: function (p) {
          var np = normWxFilePath(p);
          if (!wxFsDirs[np] && !Object.prototype.hasOwnProperty.call(wxFsFiles, np)) {
            throw new Error('accessSync:fail no such file or directory ' + p);
          }
        },
        readFileSync: function (p, encoding, position, length) {
          var filePath = p;
          var enc = encoding;
          var pos = position;
          var len = length;
          if (p && typeof p === 'object') {
            filePath = p.filePath;
            enc = p.encoding;
            pos = p.position;
            len = p.length;
          }
          var bytes = fsReadBytes(filePath);
          if (!bytes) throw new Error('readFileSync:fail no such file or directory ' + filePath);
          var start = typeof pos === 'number' && pos >= 0 ? Math.min(pos, bytes.length) : 0;
          var end = typeof len === 'number' && len >= 0 ? Math.min(start + len, bytes.length) : bytes.length;
          var slice = bytes.subarray(start, end);
          if (enc) return decodeBytesWithEncoding(slice, enc);
          return slice.slice().buffer;
        },
        writeFileSync: function (p, data, encoding) {
          var filePath = p;
          var payload = data;
          var enc = encoding;
          if (p && typeof p === 'object' && p.filePath !== undefined) {
            filePath = p.filePath;
            payload = p.data;
            enc = p.encoding;
          }
          var bytes;
          if (payload instanceof ArrayBuffer) bytes = new Uint8Array(payload);
          else if (ArrayBuffer.isView(payload)) bytes = new Uint8Array(payload.buffer, payload.byteOffset, payload.byteLength);
          else bytes = encodeStringWithEncoding(payload, enc);
          fsWriteBytes(filePath, bytes);
        },
        appendFileSync: function (p, data, encoding) {
          var prev = fsReadBytes(p) || new Uint8Array(0);
          var next = (data instanceof ArrayBuffer) ? new Uint8Array(data)
            : (ArrayBuffer.isView(data) ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength)
            : encodeStringWithEncoding(data, encoding));
          var merged = new Uint8Array(prev.length + next.length);
          merged.set(prev, 0);
          merged.set(next, prev.length);
          fsWriteBytes(p, merged);
        },
        unlinkSync: function (p) {
          var np = normWxFilePath(p);
          if (!Object.prototype.hasOwnProperty.call(wxFsFiles, np)) throw new Error('unlinkSync:fail no such file ' + p);
          delete wxFsFiles[np];
          persistFsPath(np, null);
        },
        mkdirSync: function (p, recursive) {
          var np = normWxFilePath(p);
          if (recursive) {
            var parts = np.split('/');
            var cur = parts[0] + '//' + parts[2];
            wxFsDirs[cur] = true;
            for (var i = 3; i < parts.length; i++) {
              cur += '/' + parts[i];
              wxFsDirs[cur] = true;
            }
          } else {
            wxFsDirs[np] = true;
          }
        },
        rmdirSync: function (p, recursive) {
          var np = normWxFilePath(p);
          if (recursive) {
            var prefix = np + '/';
            Object.keys(wxFsFiles).forEach(function (k) {
              if (k.indexOf(prefix) === 0) {
                delete wxFsFiles[k];
                persistFsPath(k, null);
              }
            });
            Object.keys(wxFsDirs).forEach(function (k) {
              if (k === np || k.indexOf(prefix) === 0) delete wxFsDirs[k];
            });
          } else {
            delete wxFsDirs[np];
          }
        },
        readdirSync: function (p) {
          var np = normWxFilePath(p);
          var prefix = np + '/';
          var names = {};
          Object.keys(wxFsFiles).forEach(function (k) {
            if (k.indexOf(prefix) === 0) names[k.slice(prefix.length).split('/')[0]] = true;
          });
          Object.keys(wxFsDirs).forEach(function (k) {
            if (k.indexOf(prefix) === 0) names[k.slice(prefix.length).split('/')[0]] = true;
          });
          return Object.keys(names).filter(Boolean);
        },
        statSync: function (p, recursive) {
          var np = normWxFilePath(p);
          var isDir = !!wxFsDirs[np];
          var bytes = wxFsFiles[np];
          if (!isDir && !bytes) throw new Error('statSync:fail no such file ' + p);
          if (recursive && isDir) {
            var prefix = np + '/';
            var list = [{ path: np, stats: makeStat(true, 0) }];
            Object.keys(wxFsDirs).forEach(function (k) {
              if (k.indexOf(prefix) === 0) list.push({ path: k, stats: makeStat(true, 0) });
            });
            Object.keys(wxFsFiles).forEach(function (k) {
              if (k.indexOf(prefix) === 0) list.push({ path: k, stats: makeStat(false, wxFsFiles[k].length) });
            });
            return list;
          }
          return makeStat(isDir, bytes ? bytes.length : 0);
        },
        copyFileSync: function (src, dest) {
          var b = fsReadBytes(src);
          if (!b) throw new Error('copyFileSync:fail no such file ' + src);
          fsWriteBytes(dest, b.slice());
        },
        renameSync: function (oldPath, newPath) {
          var b = fsReadBytes(oldPath);
          if (!b) throw new Error('renameSync:fail no such file ' + oldPath);
          var npOld = normWxFilePath(oldPath);
          fsWriteBytes(newPath, b);
          delete wxFsFiles[npOld];
          persistFsPath(npOld, null);
        },
        saveFileSync: function (tempPath, filePath) {
          var b = fsReadBytes(tempPath);
          if (!b) throw new Error('saveFileSync:fail no such file ' + tempPath);
          var dest = filePath ? normWxFilePath(filePath) : ('wxfile://usr/saved_' + (nextTmpFileId++));
          fsWriteBytes(dest, b.slice());
          return dest;
        },
        openSync: function (o) {
          var opts = typeof o === 'string' ? { filePath: o } : (o || {});
          var np = normWxFilePath(opts.filePath);
          var flag = String(opts.flag || 'r');
          var existing = fsReadBytes(np);
          if (flag === 'r' && !existing) throw new Error('openSync:fail no such file ' + opts.filePath);
          if ((flag === 'w' || flag === 'w+') || (!existing && (flag.indexOf('w') >= 0 || flag.indexOf('a') >= 0))) {
            fsWriteBytes(np, new Uint8Array(0));
          }
          var fd = String(nextFdId++);
          wxOpenFds[fd] = { path: np, flag: flag, pos: flag.indexOf('a') >= 0 && existing ? existing.length : 0 };
          return fd;
        },
        readSync: function (o) {
          o = o || {};
          var entry = wxOpenFds[String(o.fd)];
          if (!entry) throw new Error('readSync:fail bad file descriptor');
          var bytes = fsReadBytes(entry.path) || new Uint8Array(0);
          var pos = typeof o.position === 'number' && o.position >= 0 ? o.position : entry.pos;
          var ab = o.arrayBuffer;
          var offset = typeof o.offset === 'number' ? o.offset : 0;
          var len = typeof o.length === 'number' ? o.length : (ab ? ab.byteLength - offset : 0);
          var avail = Math.max(0, Math.min(len, bytes.length - pos));
          if (ab) {
            var target = ab instanceof ArrayBuffer ? new Uint8Array(ab) : new Uint8Array(ab.buffer, ab.byteOffset, ab.byteLength);
            target.set(bytes.subarray(pos, pos + avail), offset);
          }
          entry.pos = pos + avail;
          return { bytesRead: avail, arrayBuffer: ab };
        },
        writeSync: function (o) {
          o = o || {};
          var entry = wxOpenFds[String(o.fd)];
          if (!entry) throw new Error('writeSync:fail bad file descriptor');
          var prev = fsReadBytes(entry.path) || new Uint8Array(0);
          var src;
          if (typeof o.data === 'string') {
            src = encodeStringWithEncoding(o.data, o.encoding);
          } else if (o.data instanceof ArrayBuffer) {
            var off = typeof o.offset === 'number' ? o.offset : 0;
            var len = typeof o.length === 'number' ? o.length : (o.data.byteLength - off);
            src = new Uint8Array(o.data, off, len);
          } else if (ArrayBuffer.isView(o.data)) {
            var off2 = typeof o.offset === 'number' ? o.offset : 0;
            var len2 = typeof o.length === 'number' ? o.length : (o.data.byteLength - off2);
            src = new Uint8Array(o.data.buffer, o.data.byteOffset + off2, len2);
          } else {
            src = new Uint8Array(0);
          }
          var pos = typeof o.position === 'number' && o.position >= 0 ? o.position : entry.pos;
          var outLen = Math.max(prev.length, pos + src.length);
          var merged = new Uint8Array(outLen);
          merged.set(prev, 0);
          merged.set(src, pos);
          fsWriteBytes(entry.path, merged);
          entry.pos = pos + src.length;
          return { bytesWritten: src.length };
        },
        closeSync: function (o) {
          var fd = typeof o === 'object' ? (o && o.fd) : o;
          delete wxOpenFds[String(fd)];
        },
        fstatSync: function (o) {
          var entry = wxOpenFds[String(typeof o === 'object' ? (o && o.fd) : o)];
          if (!entry) throw new Error('fstatSync:fail bad file descriptor');
          return fsm.statSync(entry.path);
        },
        ftruncateSync: function (o) {
          o = o || {};
          var entry = wxOpenFds[String(o.fd)];
          if (!entry) throw new Error('ftruncateSync:fail bad file descriptor');
          var prev = fsReadBytes(entry.path) || new Uint8Array(0);
          var len = Math.max(0, Number(o.length || 0));
          var next = new Uint8Array(len);
          next.set(prev.subarray(0, Math.min(prev.length, len)), 0);
          fsWriteBytes(entry.path, next);
        },
        access: function (o) { return wrapAsync(o, function (ok, fail) { try { fsm.accessSync(o.path); ok({ errMsg: 'access:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        readFile: function (o) { return wrapAsync(o, function (ok, fail) { try { ok({ data: fsm.readFileSync(o.filePath, o.encoding, o.position, o.length), errMsg: 'readFile:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        writeFile: function (o) { return wrapAsync(o, function (ok, fail) { try { fsm.writeFileSync(o.filePath, o.data, o.encoding); ok({ errMsg: 'writeFile:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        appendFile: function (o) { return wrapAsync(o, function (ok, fail) { try { fsm.appendFileSync(o.filePath, o.data, o.encoding); ok({ errMsg: 'appendFile:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        unlink: function (o) { return wrapAsync(o, function (ok, fail) { try { fsm.unlinkSync(o.filePath); ok({ errMsg: 'unlink:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        mkdir: function (o) { return wrapAsync(o, function (ok) { fsm.mkdirSync(o.dirPath, !!(o && o.recursive)); ok({ errMsg: 'mkdir:ok' }); }); },
        rmdir: function (o) { return wrapAsync(o, function (ok) { fsm.rmdirSync(o.dirPath, !!(o && o.recursive)); ok({ errMsg: 'rmdir:ok' }); }); },
        readdir: function (o) { return wrapAsync(o, function (ok) { ok({ files: fsm.readdirSync(o.dirPath), errMsg: 'readdir:ok' }); }); },
        stat: function (o) { return wrapAsync(o, function (ok, fail) { try { ok({ stats: fsm.statSync(o.path, !!(o && o.recursive)), errMsg: 'stat:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        copyFile: function (o) { return wrapAsync(o, function (ok, fail) { try { fsm.copyFileSync(o.srcPath, o.destPath); ok({ errMsg: 'copyFile:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        rename: function (o) { return wrapAsync(o, function (ok, fail) { try { fsm.renameSync(o.oldPath, o.newPath); ok({ errMsg: 'rename:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        saveFile: function (o) { return wrapAsync(o, function (ok, fail) { try { ok({ savedFilePath: fsm.saveFileSync(o.tempFilePath, o.filePath), errMsg: 'saveFile:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        open: function (o) { return wrapAsync(o, function (ok, fail) { try { ok({ fd: fsm.openSync(o), errMsg: 'open:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        read: function (o) { return wrapAsync(o, function (ok, fail) { try { var r = fsm.readSync(o); ok({ bytesRead: r.bytesRead, arrayBuffer: r.arrayBuffer, errMsg: 'read:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        write: function (o) { return wrapAsync(o, function (ok, fail) { try { var r = fsm.writeSync(o); ok({ bytesWritten: r.bytesWritten, errMsg: 'write:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        close: function (o) { return wrapAsync(o, function (ok) { fsm.closeSync(o); ok({ errMsg: 'close:ok' }); }); },
        fstat: function (o) { return wrapAsync(o, function (ok, fail) { try { ok({ stats: fsm.fstatSync(o), errMsg: 'fstat:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); },
        ftruncate: function (o) { return wrapAsync(o, function (ok, fail) { try { fsm.ftruncateSync(o); ok({ errMsg: 'ftruncate:ok' }); } catch (e) { fail({ errMsg: e.message }); } }); }
      };
      return fsm;
    },
    saveFile: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        try {
          var saved = global.wx.getFileSystemManager().saveFileSync(opts && opts.tempFilePath, opts && opts.filePath);
          ok({ savedFilePath: saved, errMsg: 'saveFile:ok' });
        } catch (e) { fail({ errMsg: e.message }); }
      });
    },
    getSavedFileList: function (opts) {
      return wrapAsync(opts, function (ok) {
        var list = [];
        Object.keys(wxFsFiles).forEach(function (k) {
          if (k.indexOf('wxfile://usr/') === 0) {
            list.push({ filePath: k, size: wxFsFiles[k].length, createTime: Math.floor(Date.now() / 1000) });
          }
        });
        ok({ fileList: list, errMsg: 'getSavedFileList:ok' });
      });
    },
    removeSavedFile: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        try { global.wx.getFileSystemManager().unlinkSync(opts && opts.filePath); ok({ errMsg: 'removeSavedFile:ok' }); }
        catch (e) { fail({ errMsg: e.message }); }
      });
    },
    getFileInfo: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var b = fsReadBytes(opts && opts.filePath);
        if (!b) { fail({ errMsg: 'getFileInfo:fail file not found' }); return; }
        var alg = (opts && String(opts.digestAlgorithm || 'md5').toLowerCase()) === 'sha1' ? 'sha1' : 'md5';
        var digest = alg === 'sha1' ? sha1Hex(b) : md5Hex(b);
        ok({ size: b.length, digest: digest, errMsg: 'getFileInfo:ok' });
      });
    },
    getImageInfo: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var src = opts && opts.src;
        if (!src) { fail({ errMsg: 'getImageInfo:fail invalid src' }); return; }
        var resolved = resolveAssetUrl(src, (pageStack[pageStack.length - 1] && pageStack[pageStack.length - 1].route) || '');
        if (typeof Image === 'function') {
          var img = new Image();
          img.onload = function () {
            ok({ width: img.naturalWidth || 0, height: img.naturalHeight || 0, path: resolved, orientation: 'up', type: 'png', errMsg: 'getImageInfo:ok' });
          };
          img.onerror = function () { fail({ errMsg: 'getImageInfo:fail load failed' }); };
          img.src = resolved;
        } else {
          ok({ width: 0, height: 0, path: resolved, orientation: 'up', type: 'png', errMsg: 'getImageInfo:ok' });
        }
      });
    },
    getLogManager: function () { return { log: function () {}, info: function () {}, warn: function () {}, debug: function () {} }; },
    getRealtimeLogManager: function () {
      var logger = {
        info: function () {},
        warn: function () {},
        error: function () {},
        setFilterMsg: function () {},
        addFilterMsg: function () {},
        in: function () { return logger; },
        tag: function () { return logger; }
      };
      return logger;
    },
    reportAnalytics: function () {},
    reportMonitor: function () {},
    reportEvent: function () {},
    reportPerformance: function () {},
    getPerformance: function () { return { createObserver: function () { return { observe: function () {}, disconnect: function () {} }; } }; },
    getExtConfigSync: function () { return {}; },
    getExtConfig: function (opts) { return wrapAsync(opts, function (ok) { ok({ extConfig: {}, errMsg: 'getExtConfig:ok' }); }); },
    hideHomeButton: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'hideHomeButton:ok' }); }); },
    setBackgroundColor: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'setBackgroundColor:ok' }); }); },
    setBackgroundTextStyle: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'setBackgroundTextStyle:ok' }); }); },
    setNavigationBarTitle: function (opts) {
      return wrapAsync(opts, function (ok) { sendToHost('setNavigationBarTitle', opts); ok({ errMsg: 'setNavigationBarTitle:ok' }); });
    },
    setNavigationBarColor: function (opts) {
      return wrapAsync(opts, function (ok) { sendToHost('setNavigationBarColor', opts); ok({ errMsg: 'setNavigationBarColor:ok' }); });
    },
    showNavigationBarLoading: function (opts) {
      return wrapAsync(opts, function (ok) { sendToHost('showNavigationBarLoading', {}); ok({ errMsg: 'showNavigationBarLoading:ok' }); });
    },
    hideNavigationBarLoading: function (opts) {
      return wrapAsync(opts, function (ok) { sendToHost('hideNavigationBarLoading', {}); ok({ errMsg: 'hideNavigationBarLoading:ok' }); });
    },
    setTabBarBadge: function (opts) { return wrapAsync(opts, function (ok) { sendToHost('setTabBarBadge', opts); ok({ errMsg: 'setTabBarBadge:ok' }); }); },
    removeTabBarBadge: function (opts) { return wrapAsync(opts, function (ok) { sendToHost('removeTabBarBadge', opts); ok({ errMsg: 'removeTabBarBadge:ok' }); }); },
    showTabBarRedDot: function (opts) { return wrapAsync(opts, function (ok) { sendToHost('showTabBarRedDot', opts); ok({ errMsg: 'showTabBarRedDot:ok' }); }); },
    hideTabBarRedDot: function (opts) { return wrapAsync(opts, function (ok) { sendToHost('hideTabBarRedDot', opts); ok({ errMsg: 'hideTabBarRedDot:ok' }); }); },
    showTabBar: function (opts) { return wrapAsync(opts, function (ok) { sendToHost('showTabBar', opts); ok({ errMsg: 'showTabBar:ok' }); }); },
    hideTabBar: function (opts) { return wrapAsync(opts, function (ok) { sendToHost('hideTabBar', opts); ok({ errMsg: 'hideTabBar:ok' }); }); },
    setTabBarItem: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'setTabBarItem:ok' }); }); },
    setTabBarStyle: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'setTabBarStyle:ok' }); }); },
    setEnableDebug: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'setEnableDebug:ok' }); }); },
    vibrateShort: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        if (!hasHostBridge()) { ok({ errMsg: 'vibrateShort:ok' }); return; }
        sendToHost('vibrateShort', opts || {}, function (s, res) { s ? ok(res || { errMsg: 'vibrateShort:ok' }) : fail(res || { errMsg: 'vibrateShort:fail' }); });
      });
    },
    vibrateLong: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        if (!hasHostBridge()) { ok({ errMsg: 'vibrateLong:ok' }); return; }
        sendToHost('vibrateLong', opts || {}, function (s, res) { s ? ok(res || { errMsg: 'vibrateLong:ok' }) : fail(res || { errMsg: 'vibrateLong:fail' }); });
      });
    },
    setKeepScreenOn: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        if (!hasHostBridge()) { ok({ errMsg: 'setKeepScreenOn:ok' }); return; }
        sendToHost('setKeepScreenOn', opts || {}, function (s, res) { s ? ok(res || { errMsg: 'setKeepScreenOn:ok' }) : fail(res || { errMsg: 'setKeepScreenOn:fail' }); });
      });
    },
    getBatteryInfoSync: function () { return { level: 100, isCharging: true }; },
    setScreenBrightness: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        if (!hasHostBridge()) { ok({ errMsg: 'setScreenBrightness:ok' }); return; }
        sendToHost('setScreenBrightness', opts || {}, function (s, res) { s ? ok(res || { errMsg: 'setScreenBrightness:ok' }) : fail(res || { errMsg: 'setScreenBrightness:fail' }); });
      });
    },
    getScreenBrightness: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        if (!hasHostBridge()) { ok({ value: 0.8, errMsg: 'getScreenBrightness:ok' }); return; }
        sendToHost('getScreenBrightness', opts || {}, function (s, res) { s ? ok(res || { value: 0.8, errMsg: 'getScreenBrightness:ok' }) : fail(res || { errMsg: 'getScreenBrightness:fail' }); });
      });
    },
    getLocation: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('getLocation', opts || {}, function (s, res) {
          s ? ok(res) : fail(res || { errMsg: 'getLocation:fail permission denied' });
        });
      });
    },
    getFuzzyLocation: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('getFuzzyLocation', opts || {}, function (s, res) {
          s ? ok(res) : fail(res || { errMsg: 'getFuzzyLocation:fail permission denied' });
        });
      });
    },
    chooseLocation: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('chooseLocation', opts || {}, function (s, res) {
          s ? ok(res) : fail(res || { errMsg: 'chooseLocation:fail cancel' });
        });
      });
    },
    startLocationUpdate: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('startLocationUpdate', opts || {}, function (s, res) {
          s ? ok(res || { errMsg: 'startLocationUpdate:ok' }) : fail(res || { errMsg: 'startLocationUpdate:fail' });
        });
      });
    },
    startLocationUpdateBackground: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('startLocationUpdateBackground', opts || {}, function (s, res) {
          s ? ok(res || { errMsg: 'startLocationUpdateBackground:ok' }) : fail(res || { errMsg: 'startLocationUpdateBackground:fail' });
        });
      });
    },
    stopLocationUpdate: function (opts) {
      return wrapAsync(opts, function (ok) {
        sendToHost('stopLocationUpdate', {});
        ok({ errMsg: 'stopLocationUpdate:ok' });
      });
    },
    onLocationChange: function (cb) {
      if (typeof cb === 'function' && locationChangeListeners.indexOf(cb) < 0) locationChangeListeners.push(cb);
    },
    offLocationChange: function (cb) {
      locationChangeListeners = cb ? locationChangeListeners.filter(function (f) { return f !== cb; }) : [];
    },
    onLocationChangeError: function (cb) {
      if (typeof cb === 'function' && locationErrorListeners.indexOf(cb) < 0) locationErrorListeners.push(cb);
    },
    offLocationChangeError: function (cb) {
      locationErrorListeners = cb ? locationErrorListeners.filter(function (f) { return f !== cb; }) : [];
    },

    // Navigation
    navigateTo: function (opts) {
      opts = opts || {};
      return wrapAsync(opts, function (ok, fail) {
        var r = openPage('navigateTo', opts.url, opts);
        if (!r.ok) { fail({ errMsg: r.errMsg }); return; }
        ok({ eventChannel: r.eventChannel, errMsg: 'navigateTo:ok' });
      });
    },
    redirectTo: function (opts) {
      opts = opts || {};
      return wrapAsync(opts, function (ok, fail) {
        var r = openPage('redirectTo', opts.url, opts);
        if (!r.ok) { fail({ errMsg: r.errMsg }); return; }
        ok({ errMsg: 'redirectTo:ok' });
      });
    },
    reLaunch: function (opts) {
      opts = opts || {};
      return wrapAsync(opts, function (ok, fail) {
        var r = openPage('reLaunch', opts.url, opts);
        if (!r.ok) { fail({ errMsg: r.errMsg }); return; }
        ok({ errMsg: 'reLaunch:ok' });
      });
    },
    switchTab: function (opts) {
      opts = opts || {};
      return wrapAsync(opts, function (ok, fail) {
        var r = openPage('switchTab', opts.url, opts);
        if (!r.ok) { fail({ errMsg: r.errMsg }); return; }
        ok({ errMsg: 'switchTab:ok' });
      });
    },
    navigateBack: function (opts) {
      opts = opts || {};
      return wrapAsync(opts, function (ok, fail) {
        if (navigateBack(opts.delta || 1)) ok({ errMsg: 'navigateBack:ok' });
        else fail({ errMsg: 'navigateBack:fail cannot navigate back at first page' });
      });
    },
    navigateToMiniProgram: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('navigateToMiniProgram', opts, function (s, res) { s ? ok(res) : fail(res); });
      });
    },
    exitMiniProgram: function (opts) {
      return wrapAsync(opts, function (ok) {
        sendToHost('closeMiniProgram', {});
        ok({ errMsg: 'exitMiniProgram:ok' });
      });
    },
    navigateBackMiniProgram: function (opts) {
      return wrapAsync(opts, function (ok) {
        sendToHost('closeMiniProgram', opts || {});
        ok({ errMsg: 'navigateBackMiniProgram:ok' });
      });
    },
    hideKeyboard: function (opts) {
      return wrapAsync(opts, function (ok) {
        try {
          if (typeof document !== 'undefined' && document.activeElement && typeof document.activeElement.blur === 'function') {
            document.activeElement.blur();
          }
        } catch (_) {}
        sendToHost('hideKeyboard', {});
        ok({ errMsg: 'hideKeyboard:ok' });
      });
    },
    getSelectedTextRange: function (opts) {
      return wrapAsync(opts, function (ok) {
        var start = 0;
        var end = 0;
        try {
          if (typeof document !== 'undefined' && document.activeElement) {
            var ae = document.activeElement;
            if (typeof ae.selectionStart === 'number') start = ae.selectionStart;
            if (typeof ae.selectionEnd === 'number') end = ae.selectionEnd;
          }
        } catch (_) {}
        ok({ start: start, end: end, errMsg: 'getSelectedTextRange:ok' });
      });
    },
    showToast: function (opts) {
      return wrapAsync(opts, function (ok) { sendToHost('showToast', opts); ok({ errMsg: 'showToast:ok' }); });
    },
    hideToast: function (opts) {
      return wrapAsync(opts, function (ok) { sendToHost('hideToast', {}); ok({ errMsg: 'hideToast:ok' }); });
    },
    showLoading: function (opts) {
      return wrapAsync(opts, function (ok) { sendToHost('showLoading', opts); ok({ errMsg: 'showLoading:ok' }); });
    },
    hideLoading: function (opts) {
      return wrapAsync(opts, function (ok) { sendToHost('hideLoading', {}); ok({ errMsg: 'hideLoading:ok' }); });
    },
    showModal: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('showModal', opts, function (s, res) { s ? ok(res) : fail(res); });
      });
    },
    showActionSheet: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('showActionSheet', opts, function (s, res) { s ? ok(res) : fail(res); });
      });
    },
    pageScrollTo: function (opts) {
      opts = opts || {};
      var dur = typeof opts.duration === 'number' ? Math.max(0, opts.duration) : 300;
      var targetTop = typeof opts.scrollTop === 'number' ? opts.scrollTop : 0;
      if (opts.selector && typeof document !== 'undefined' && document.querySelector) {
        try {
          var targetEl = document.querySelector(String(opts.selector));
          if (targetEl && typeof targetEl.getBoundingClientRect === 'function') {
            var rect = targetEl.getBoundingClientRect();
            var curY = (typeof window !== 'undefined' && typeof window.scrollY === 'number') ? window.scrollY : 0;
            targetTop = curY + (rect.top || 0) + (Number(opts.offsetTop || 0) || 0);
          }
        } catch (_) {}
      } else if (typeof opts.offsetTop === 'number' && opts.scrollTop === undefined) {
        targetTop = opts.offsetTop;
      }
      if (typeof window !== 'undefined' && window.scrollTo) {
        window.scrollTo({ top: targetTop, behavior: dur > 0 ? 'smooth' : 'auto' });
      }
      return wrapAsync(opts, function (ok) {
        if (dur <= 0) ok({ errMsg: 'pageScrollTo:ok' });
        else setTimeout(function () { ok({ errMsg: 'pageScrollTo:ok' }); }, dur);
      });
    },
    previewImage: function (opts) {
      return wrapAsync(opts, function (ok) {
        function resolvePreviewUrl(u) {
          var s = String(u || '');
          if (s.indexOf('wxfile://') === 0) {
            var bytes = fsReadBytes(s);
            if (bytes) {
              var ext = (s.split('.').pop() || 'png').toLowerCase();
              var mime = (ext === 'jpg' || ext === 'jpeg') ? 'image/jpeg' : (ext === 'webp' ? 'image/webp' : 'image/png');
              return 'data:' + mime + ';base64,' + bytesToBase64(bytes);
            }
          }
          return resolveAssetUrl(s);
        }
        var payload = Object.assign({}, opts || {});
        if (Array.isArray(payload.urls)) {
          payload.urls = payload.urls.map(resolvePreviewUrl);
        }
        if (payload.current) {
          payload.current = resolvePreviewUrl(payload.current);
        }
        sendToHost('previewImage', payload);
        ok({ errMsg: 'previewImage:ok' });
      });
    },
    setClipboardData: function (opts) {
      return wrapAsync(opts, function (ok) { sendToHost('setClipboardData', opts); ok({ errMsg: 'setClipboardData:ok' }); });
    },
    getClipboardData: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('getClipboardData', {}, function (s, res) {
          if (s && res) ok(res);
          else ok({ data: '', errMsg: 'getClipboardData:ok' });
        });
      });
    },
    batchGetStorageSync: function (keyList) {
      return Array.isArray(keyList) ? keyList.map(function (k) { return global.wx.getStorageSync(k); }) : [];
    },
    batchSetStorageSync: function (kvList) {
      if (Array.isArray(kvList)) kvList.forEach(function (it) { if (it && it.key) global.wx.setStorageSync(it.key, it.value); });
    },
    batchGetStorage: function (opts) {
      return wrapAsync(opts, function (ok) {
        ok({ dataList: global.wx.batchGetStorageSync(opts && opts.keyList), errMsg: 'batchGetStorage:ok' });
      });
    },
    batchSetStorage: function (opts) {
      return wrapAsync(opts, function (ok) {
        global.wx.batchSetStorageSync(opts && opts.kvList);
        ok({ errMsg: 'batchSetStorage:ok' });
      });
    },

    // Storage
    setStorageSync: function (key, data) {
      try { storageSetItem(STORAGE_PREFIX + key, JSON.stringify({ v: data })); } catch (_) {}
    },
    getStorageSync: function (key) {
      try {
        var raw = storageGetItem(STORAGE_PREFIX + key);
        return raw ? JSON.parse(raw).v : '';
      } catch (_) { return ''; }
    },
    removeStorageSync: function (key) {
      storageRemoveItem(STORAGE_PREFIX + key);
    },
    clearStorageSync: function () {
      storageAllKeys().forEach(function (k) {
        if (k.startsWith(STORAGE_PREFIX)) storageRemoveItem(k);
      });
    },
    setStorage: function (opts) {
      return wrapAsync(opts, function (ok) { global.wx.setStorageSync(opts.key, opts.data); ok({ errMsg: 'setStorage:ok' }); });
    },
    getStorage: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var raw = storageGetItem(STORAGE_PREFIX + opts.key);
        if (raw === null) {
          fail({ errMsg: 'getStorage:fail data not found' });
        } else {
          try {
            ok({ data: JSON.parse(raw).v, errMsg: 'getStorage:ok' });
          } catch (_) {
            ok({ data: '', errMsg: 'getStorage:ok' });
          }
        }
      });
    },
    removeStorage: function (opts) {
      return wrapAsync(opts, function (ok) { global.wx.removeStorageSync(opts.key); ok({ errMsg: 'removeStorage:ok' }); });
    },
    clearStorage: function (opts) {
      return wrapAsync(opts, function (ok) { global.wx.clearStorageSync(); ok({ errMsg: 'clearStorage:ok' }); });
    },
    getStorageInfoSync: function () {
      var keys = [];
      storageAllKeys().forEach(function (k) {
        if (k.startsWith(STORAGE_PREFIX)) keys.push(k.slice(STORAGE_PREFIX.length));
      });
      return { keys: keys, currentSize: keys.length, limitSize: 10240 };
    },
    getStorageInfo: function (opts) {
      return wrapAsync(opts, function (ok) { ok(global.wx.getStorageInfoSync()); });
    },

    // Network, WebSocket, Transfer & WeChat Auth (bridged to Rust CGIs)
    request: function (opts) {
      opts = opts || {};
      var requestId = 'req_' + (nextRequestId++);
      var reqState = {
        aborted: false,
        finished: false,
        failFn: null,
        headersListeners: [],
        chunkListeners: [],
        progressListeners: []
      };
      activeRequests[requestId] = reqState;
      var p = wrapAsync(opts, function (ok, fail) {
        reqState.failFn = fail;
        var payload = Object.assign({}, opts, { requestId: requestId });
        sendToHost('request', payload, function (s, res) {
          delete activeRequests[requestId];
          if (reqState.aborted || reqState.finished) return;
          reqState.finished = true;
          if (!s) { fail(res); return; }
          if (res && res.isArrayBuffer && typeof res.dataBase64 === 'string') {
            res = Object.assign({}, res, { data: base64ToBytes(res.dataBase64).buffer });
            delete res.dataBase64;
            delete res.isArrayBuffer;
          }
          ok(res);
        });
      });
      p.abort = function () {
        if (reqState.aborted || reqState.finished) return;
        reqState.aborted = true;
        reqState.finished = true;
        delete activeRequests[requestId];
        sendToHost('abortRequest', { requestId: requestId });
        if (typeof reqState.failFn === 'function') reqState.failFn({ errMsg: 'request:fail abort' });
      };
      p.onHeadersReceived = function (fn) { if (typeof fn === 'function') reqState.headersListeners.push(fn); };
      p.offHeadersReceived = function (fn) { reqState.headersListeners = fn ? reqState.headersListeners.filter(function (f) { return f !== fn; }) : []; };
      p.onChunkReceived = function (fn) { if (typeof fn === 'function') reqState.chunkListeners.push(fn); };
      p.offChunkReceived = function (fn) { reqState.chunkListeners = fn ? reqState.chunkListeners.filter(function (f) { return f !== fn; }) : []; };
      return p;
    },
    downloadFile: function (opts) {
      opts = opts || {};
      var requestId = 'req_' + (nextRequestId++);
      var reqState = {
        aborted: false,
        finished: false,
        failFn: null,
        headersListeners: [],
        chunkListeners: [],
        progressListeners: []
      };
      activeRequests[requestId] = reqState;
      var p = wrapAsync(opts, function (ok, fail) {
        reqState.failFn = fail;
        var payload = Object.assign({}, opts, { requestId: requestId });
        sendToHost('downloadFile', payload, function (s, res) {
          delete activeRequests[requestId];
          if (reqState.aborted || reqState.finished) return;
          reqState.finished = true;
          if (!s || !res || typeof res.dataBase64 !== 'string') {
            fail(res || { errMsg: 'downloadFile:fail' });
            return;
          }
          var dest = opts.filePath ? normWxFilePath(opts.filePath) : ('wxfile://tmp/dl_' + (nextTmpFileId++));
          fsWriteBytes(dest, base64ToBytes(res.dataBase64));
          ok({ tempFilePath: dest, filePath: dest, statusCode: res.statusCode || 200, header: res.header || {}, errMsg: 'downloadFile:ok' });
        });
      });
      p.abort = function () {
        if (reqState.aborted || reqState.finished) return;
        reqState.aborted = true;
        reqState.finished = true;
        delete activeRequests[requestId];
        sendToHost('abortRequest', { requestId: requestId });
        if (typeof reqState.failFn === 'function') reqState.failFn({ errMsg: 'downloadFile:fail abort' });
      };
      p.onProgressUpdate = function (fn) { if (typeof fn === 'function') reqState.progressListeners.push(fn); };
      p.offProgressUpdate = function (fn) { reqState.progressListeners = fn ? reqState.progressListeners.filter(function (f) { return f !== fn; }) : []; };
      p.onHeadersReceived = function (fn) { if (typeof fn === 'function') reqState.headersListeners.push(fn); };
      p.offHeadersReceived = function (fn) { reqState.headersListeners = fn ? reqState.headersListeners.filter(function (f) { return f !== fn; }) : []; };
      return p;
    },
    uploadFile: function (opts) {
      opts = opts || {};
      var requestId = 'req_' + (nextRequestId++);
      var reqState = {
        aborted: false,
        finished: false,
        failFn: null,
        headersListeners: [],
        chunkListeners: [],
        progressListeners: []
      };
      activeRequests[requestId] = reqState;
      var p = wrapAsync(opts, function (ok, fail) {
        reqState.failFn = fail;
        var bytes = fsReadBytes(opts.filePath);
        if (!bytes) {
          delete activeRequests[requestId];
          reqState.finished = true;
          fail({ errMsg: 'uploadFile:fail file not found: ' + (opts.filePath || '') });
          return;
        }
        var payload = Object.assign({}, opts, {
          requestId: requestId,
          fileName: String(opts.filePath || 'upload.bin').split('/').pop() || 'upload.bin',
          fileBase64: bytesToBase64(bytes)
        });
        sendToHost('uploadFile', payload, function (s, res) {
          delete activeRequests[requestId];
          if (reqState.aborted || reqState.finished) return;
          reqState.finished = true;
          s ? ok(res) : fail(res);
        });
      });
      p.abort = function () {
        if (reqState.aborted || reqState.finished) return;
        reqState.aborted = true;
        reqState.finished = true;
        delete activeRequests[requestId];
        sendToHost('abortRequest', { requestId: requestId });
        if (typeof reqState.failFn === 'function') reqState.failFn({ errMsg: 'uploadFile:fail abort' });
      };
      p.onProgressUpdate = function (fn) { if (typeof fn === 'function') reqState.progressListeners.push(fn); };
      p.offProgressUpdate = function (fn) { reqState.progressListeners = fn ? reqState.progressListeners.filter(function (f) { return f !== fn; }) : []; };
      p.onHeadersReceived = function (fn) { if (typeof fn === 'function') reqState.headersListeners.push(fn); };
      p.offHeadersReceived = function (fn) { reqState.headersListeners = fn ? reqState.headersListeners.filter(function (f) { return f !== fn; }) : []; };
      return p;
    },
    connectSocket: function (opts) {
      opts = opts || {};
      var wsUrl = String(opts.url || '');
      var socketId = 'sock_' + (nextSocketId++);
      var ws = null;
      var hostBacked = hasHostBridge();
      var state = { socketId: socketId, readyState: 0, hostBacked: hostBacked, cbs: { open: [], message: [], close: [], error: [] } };
      activeSockets[socketId] = state;
      var emitSocket = function (ev, payload) {
        state.cbs[ev].slice().forEach(function (f) { try { f(payload); } catch (_) {} });
        if (globalSocketTask === task) {
          globalSocketListeners[ev].slice().forEach(function (f) { try { f(payload); } catch (_) {} });
        }
      };
      state.emit = emitSocket;
      var task = {
        send: function (so) {
          so = so || {};
          return wrapAsync(so, function (ok, fail) {
            if (state.hostBacked) {
              if (state.readyState !== 1) { fail({ errMsg: 'sendSocketMessage:fail WebSocket is not connected' }); return; }
              var isBin = (so.data instanceof ArrayBuffer) || ArrayBuffer.isView(so.data);
              var dataStr = isBin
                ? bytesToBase64(so.data instanceof ArrayBuffer ? new Uint8Array(so.data) : new Uint8Array(so.data.buffer, so.data.byteOffset, so.data.byteLength))
                : String(so.data !== undefined ? so.data : '');
              sendToHost('sendSocketMessage', { socketId: socketId, data: dataStr, isBase64: isBin }, function (s, res) {
                s ? ok(res || { errMsg: 'sendSocketMessage:ok' }) : fail(res || { errMsg: 'sendSocketMessage:fail' });
              });
              return;
            }
            if (!ws || ws.readyState !== 1) { fail({ errMsg: 'sendSocketMessage:fail WebSocket is not connected' }); return; }
            try { ws.send(so.data); ok({ errMsg: 'sendSocketMessage:ok' }); } catch (e) { fail({ errMsg: String(e) }); }
          });
        },
        close: function (co) {
          co = co || {};
          return wrapAsync(co, function (ok, fail) {
            if (state.hostBacked) {
              state.readyState = 3;
              sendToHost('closeSocket', { socketId: socketId, code: co.code || 1000, reason: co.reason || '' }, function (s, res) {
                delete activeSockets[socketId];
                s ? ok(res || { errMsg: 'closeSocket:ok' }) : fail(res || { errMsg: 'closeSocket:fail' });
              });
              return;
            }
            if (ws) { try { ws.close(co.code || 1000, co.reason || ''); } catch (_) {} }
            delete activeSockets[socketId];
            ok({ errMsg: 'closeSocket:ok' });
          });
        },
        onOpen: function (fn) { if (typeof fn === 'function') state.cbs.open.push(fn); },
        onMessage: function (fn) { if (typeof fn === 'function') state.cbs.message.push(fn); },
        onClose: function (fn) { if (typeof fn === 'function') state.cbs.close.push(fn); },
        onError: function (fn) { if (typeof fn === 'function') state.cbs.error.push(fn); }
      };
      globalSocketTask = task;
      if (hostBacked && /^wss?:\/\//i.test(wsUrl)) {
        var protoList = Array.isArray(opts.protocols) ? opts.protocols : (opts.protocols ? [String(opts.protocols)] : []);
        sendToHost('connectSocket', {
          socketId: socketId,
          url: wsUrl,
          header: opts.header || {},
          protocols: protoList,
          timeout: opts.timeout
        }, function (s, res) {
          if (s) {
            if (typeof opts.success === 'function') opts.success({ errMsg: 'connectSocket:ok' });
            if (typeof opts.complete === 'function') opts.complete({ errMsg: 'connectSocket:ok' });
          } else {
            delete activeSockets[socketId];
            var errObj = res || { errMsg: 'connectSocket:fail' };
            if (typeof opts.fail === 'function') opts.fail(errObj);
            if (typeof opts.complete === 'function') opts.complete(errObj);
          }
        });
      } else if (typeof global.WebSocket === 'function' && /^wss?:\/\//i.test(wsUrl)) {
        state.hostBacked = false;
        try {
          ws = Array.isArray(opts.protocols) ? new global.WebSocket(wsUrl, opts.protocols) : new global.WebSocket(wsUrl);
          ws.binaryType = 'arraybuffer';
          ws.onopen = function (ev) {
            state.readyState = 1;
            emitSocket('open', ev || {});
            if (typeof opts.success === 'function') opts.success({ errMsg: 'connectSocket:ok' });
            if (typeof opts.complete === 'function') opts.complete({ errMsg: 'connectSocket:ok' });
          };
          ws.onmessage = function (ev) {
            emitSocket('message', { data: ev && ev.data });
          };
          ws.onclose = function (ev) {
            state.readyState = 3;
            delete activeSockets[socketId];
            emitSocket('close', { code: (ev && ev.code) || 1000, reason: (ev && ev.reason) || '' });
          };
          ws.onerror = function () {
            emitSocket('error', { errMsg: 'WebSocket error' });
          };
        } catch (e) {
          delete activeSockets[socketId];
          if (typeof opts.fail === 'function') opts.fail({ errMsg: 'connectSocket:fail ' + e });
          if (typeof opts.complete === 'function') opts.complete({ errMsg: 'connectSocket:fail ' + e });
        }
      } else {
        delete activeSockets[socketId];
        setTimeout(function () {
          if (typeof opts.fail === 'function') opts.fail({ errMsg: 'connectSocket:fail WebSocket unavailable' });
          if (typeof opts.complete === 'function') opts.complete({ errMsg: 'connectSocket:fail WebSocket unavailable' });
        }, 0);
      }
      return task;
    },
    onSocketOpen: function (cb) { if (typeof cb === 'function') globalSocketListeners.open.push(cb); },
    onSocketMessage: function (cb) { if (typeof cb === 'function') globalSocketListeners.message.push(cb); },
    onSocketClose: function (cb) { if (typeof cb === 'function') globalSocketListeners.close.push(cb); },
    onSocketError: function (cb) { if (typeof cb === 'function') globalSocketListeners.error.push(cb); },
    sendSocketMessage: function (opts) {
      if (globalSocketTask) return globalSocketTask.send(opts);
      return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'sendSocketMessage:fail not connected' }); });
    },
    closeSocket: function (opts) {
      if (globalSocketTask) return globalSocketTask.close(opts);
      return wrapAsync(opts, function (ok) { ok({ errMsg: 'closeSocket:ok' }); });
    },
    login: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('login', opts, function (s, res) { s ? ok(res) : fail(res); });
      });
    },
    checkSession: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('checkSession', opts, function (s, res) {
          if (s) ok(res);
          else if (res && typeof res.errMsg === 'string' && res.errMsg.indexOf('host bridge unavailable') >= 0) ok({ errMsg: 'checkSession:ok' });
          else fail(res);
        });
      });
    },
    authorize: function (opts) {
      opts = opts || {};
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('authorize', opts, function (s, res) {
          if (!s) { fail(res); return; }
          if (res && res.needsConfirm) {
            var desc = res.scopeDesc || res.scope || opts.scope || '相关权限';
            var appTitle = res.appName || launchInfo.title || '当前小程序';
            global.wx.showModal({
              title: appTitle + ' 申请授权',
              content: '申请获取你的' + desc,
              showCancel: true,
              confirmText: '允许',
              cancelText: '拒绝',
              success: function (mr) {
                sendToHost('authorizeConfirm', { scope: res.scope || opts.scope, allow: !!mr.confirm }, function (cs, cres) {
                  cs ? ok(cres) : fail(cres);
                });
              },
              fail: function () { fail({ errMsg: 'authorize:fail auth deny' }); }
            });
            return;
          }
          ok(res);
        });
      });
    },
    getSetting: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('getSetting', opts, function (s, res) {
          var withSubs = !!(opts && opts.withSubscriptions);
          if (s) {
            var out = Object.assign({ authSetting: {} }, res || {});
            if (withSubs) {
              var existingSub = (out.subscriptionsSetting && typeof out.subscriptionsSetting === 'object') ? out.subscriptionsSetting : {};
              out.subscriptionsSetting = Object.assign(
                { mainSwitch: true },
                existingSub,
                { itemSettings: Object.assign({}, subscriptionItemSettings, existingSub.itemSettings || {}) }
              );
            }
            ok(out);
          }
          else if (res && typeof res.errMsg === 'string' && res.errMsg.indexOf('host bridge unavailable') >= 0) {
            var fallback = { authSetting: { 'scope.userInfo': true }, errMsg: 'getSetting:ok' };
            if (withSubs) {
              fallback.subscriptionsSetting = {
                mainSwitch: true,
                itemSettings: Object.assign({}, subscriptionItemSettings)
              };
            }
            ok(fallback);
          }
          else fail(res);
        });
      });
    },
    openSetting: function (opts) {
      return global.wx.getSetting(opts).then(function (res) {
        return { authSetting: (res && res.authSetting) || {}, errMsg: 'openSetting:ok' };
      });
    },
    getPrivacySetting: function (opts) {
      return wrapAsync(opts, function (ok) {
        ok(Object.assign({}, privacySettingState, { errMsg: 'getPrivacySetting:ok' }));
      });
    },
    openPrivacyContract: function (opts) {
      return wrapAsync(opts, function (ok) { ok({ errMsg: 'openPrivacyContract:ok' }); });
    },
    requirePrivacyAuthorize: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        if (!privacySettingState.needAuthorization || !privacyAuthListeners.length) {
          ok({ errMsg: 'requirePrivacyAuthorize:ok' });
          return;
        }
        var settled = false;
        var resolveFn = function (payload) {
          if (settled) return;
          settled = true;
          var ev = payload && payload.event;
          if (ev === 'disagree') fail({ errMsg: 'requirePrivacyAuthorize:fail privacy permission denied' });
          else ok({ errMsg: 'requirePrivacyAuthorize:ok' });
        };
        pendingPrivacyResolvers.push(resolveFn);
        privacyAuthListeners.slice().forEach(function (cb) {
          try { cb(resolveFn, { referrer: (opts && opts.referrer) || '' }); } catch (_) {}
        });
      });
    },
    onNeedPrivacyAuthorization: function (cb) {
      if (typeof cb === 'function' && privacyAuthListeners.indexOf(cb) < 0) privacyAuthListeners.push(cb);
    },
    getUserInfo: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('getUserInfo', opts || {}, function (s, res) {
          if (s && res) {
            ok(res);
          } else if (res && typeof res.errMsg === 'string' && res.errMsg.indexOf('host bridge unavailable') >= 0) {
            var ui = {
              nickName: accountInfo.accountDisplayName || accountInfo.accountUsername || '微信用户',
              avatarUrl: '',
              gender: 0,
              country: '',
              province: '',
              city: '',
              language: (opts && opts.lang) || 'zh_CN'
            };
            ok({ userInfo: ui, rawData: JSON.stringify(ui), signature: '', encryptedData: '', iv: '', errMsg: 'getUserInfo:ok' });
          } else {
            fail(res || { errMsg: 'getUserInfo:fail' });
          }
        });
      });
    },
    getUserProfile: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('getUserProfile', opts || {}, function (s, res) {
          if (s && res) {
            ok(res);
          } else if (res && typeof res.errMsg === 'string' && res.errMsg.indexOf('host bridge unavailable') >= 0) {
            var ui = {
              nickName: accountInfo.accountDisplayName || accountInfo.accountUsername || '微信用户',
              avatarUrl: '',
              gender: 0,
              country: '',
              province: '',
              city: '',
              language: (opts && opts.lang) || 'zh_CN'
            };
            ok({ userInfo: ui, rawData: JSON.stringify(ui), signature: '', encryptedData: '', iv: '', errMsg: 'getUserProfile:ok' });
          } else {
            fail(res || { errMsg: 'getUserProfile:fail' });
          }
        });
      });
    },
    operateWXData: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('operateWXData', opts, function (s, res) { s ? ok(res) : fail(res); });
      });
    },
    loadSubPackage: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var root = normalizePath((opts && (opts.root || opts.name)) || '');
        if (root && loadedSubPackages[root]) {
          ok({ errMsg: 'loadSubPackage:ok' });
          return;
        }
        var loadSeq = function (list) {
          var chain = Promise.resolve();
          (list || []).forEach(function (src) {
            chain = chain.then(function () { return loadScriptTag(src); });
          });
          return chain;
        };
        if (root && inFlightSubPackages[root]) {
          inFlightSubPackages[root].then(ok, fail);
          return;
        }
        var p = new Promise(function (resolveP, rejectP) {
          sendToHost('loadSubPackage', opts, function (s, res) {
            if (!s) {
              reportDiagnostic('loadSubPackage:fail', root + ': ' + ((res && res.errMsg) || res));
              rejectP(res);
              return;
            }
            if (!root) { resolveP(res); return; }
            if (res && res.pageConfigs && typeof res.pageConfigs === 'object') {
              cfg.page = cfg.page || {};
              Object.keys(res.pageConfigs).forEach(function (pk) {
                if (!cfg.page[pk]) cfg.page[pk] = res.pageConfigs[pk];
              });
            }
            var viewList = Array.isArray(res && res.viewScripts) && res.viewScripts.length ? res.viewScripts : null;
            var svcList = Array.isArray(res && res.serviceScripts) && res.serviceScripts.length ? res.serviceScripts : null;
            reportDiagnostic('loadSubPackage', root + ' views=' + (viewList ? viewList.length : 0) + ' svcs=' + (svcList ? svcList.length : 0));
            var evalTask = subPackageEvalChain.then(function () {
              enterViewWxmlContext();
              var beforeGwxRefs = {};
              Object.keys(global).forEach(function (k) {
                if (/^\$gwx/.test(k)) beforeGwxRefs[k] = global[k];
              });
              var beforeWxmlRefs = {};
              Object.keys(global.__wxAppCode__ || {}).forEach(function (k) {
                if (/\.wxml$/i.test(k)) beforeWxmlRefs[k] = global.__wxAppCode__[k];
              });
              var loadViews = viewList
                ? loadSeq(viewList)
                : Promise.all([
                    loadScriptTag('./' + root + '/page-frame.js'),
                    loadScriptTag('./' + root + '/app-wxss.js')
                  ]).then(function (loaded) {
                    if (!loaded[0] && !loaded[1]) return loadScriptTag('./' + root + '/webview.app.js');
                  });
              return loadViews.then(function () {
                Object.keys(global).forEach(function (k) {
                  if (/^\$gwx/.test(k) && typeof global[k] === 'function' && global[k] !== beforeGwxRefs[k]) {
                    viewGwxFns[k] = global[k];
                  }
                });
                Object.keys(global.__wxAppCode__ || {}).forEach(function (k) {
                  if (/\.wxml$/i.test(k) && global.__wxAppCode__[k] !== beforeWxmlRefs[k]) {
                    captureWxmlEntry(viewWxmlMap, k, global.__wxAppCode__[k]);
                  }
                });
                leaveViewWxmlContext();
                if (serviceWxmlGlobal) global.__WXML_GLOBAL__ = serviceWxmlGlobal;
                if (serviceGwxGlobal) global.__GWX_GLOBAL__ = serviceGwxGlobal;
                global.__wxRoute = undefined;
                global.__wxAppCurrentFile__ = undefined;
                if (svcList) return loadSeq(svcList);
                return loadScriptTag('./' + root + '/app-service.js').then(function (okSvc) {
                  if (!okSvc) {
                    return loadScriptTag('./' + root + '/common.app.js').then(function () {
                      return loadScriptTag('./' + root + '/appservice.app.js');
                    });
                  }
                });
              }, function (err) {
                leaveViewWxmlContext();
                throw err;
              }).then(function () {
                loadedSubPackages[root] = true;
                resolveWxmlMissCache = {};
              });
            });
            subPackageEvalChain = evalTask.catch(function () {});
            evalTask.then(function () { resolveP(res); }, rejectP);
          });
        });
        if (root) {
          inFlightSubPackages[root] = p;
          p.then(function () { delete inFlightSubPackages[root]; }, function () { delete inFlightSubPackages[root]; });
        }
        p.then(ok, fail);
      });
    },
    chooseImage: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('chooseImage', opts || {}, function (s, res) {
          if (!s) { fail(res || { errMsg: 'chooseImage:fail cancel' }); return; }
          var paths = Array.isArray(res && res.tempFilePaths) ? res.tempFilePaths.slice() : [];
          var files = Array.isArray(res && res.tempFiles) ? res.tempFiles.slice() : [];
          if (Array.isArray(res && res.base64Images)) {
            res.base64Images.forEach(function (b64, idx) {
              var p = 'wxfile://usr/img_' + Date.now() + '_' + idx + '.jpg';
              var bytes = base64ToBytes(b64);
              fsWriteBytes(p, bytes);
              paths.push(p);
              files.push({ path: p, size: bytes.length });
            });
          }
          ok({ tempFilePaths: paths, tempFiles: files, errMsg: 'chooseImage:ok' });
        });
      });
    },
    chooseMedia: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('chooseMedia', opts || {}, function (s, res) {
          if (!s) { fail(res || { errMsg: 'chooseMedia:fail cancel' }); return; }
          var files = Array.isArray(res && res.tempFiles) ? res.tempFiles.slice() : [];
          if (Array.isArray(res && res.base64Images)) {
            res.base64Images.forEach(function (b64, idx) {
              var p = 'wxfile://usr/media_' + Date.now() + '_' + idx + '.jpg';
              var bytes = base64ToBytes(b64);
              fsWriteBytes(p, bytes);
              files.push({ tempFilePath: p, size: bytes.length, fileType: 'image' });
            });
          }
          ok({ tempFiles: files, type: (res && res.type) || 'image', errMsg: 'chooseMedia:ok' });
        });
      });
    },
    chooseMessageFile: function (opts) {
      return global.wx.chooseImage({
        count: (opts && opts.count) || 9,
        success: function (r) {
          var tempFiles = (r.tempFiles || []).map(function (f, i) {
            return { path: f.path, size: f.size || 0, name: 'file_' + i + '.jpg', type: 'image', time: Math.floor(Date.now() / 1000) };
          });
          if (opts && opts.success) opts.success({ tempFiles: tempFiles, errMsg: 'chooseMessageFile:ok' });
          if (opts && opts.complete) opts.complete({ tempFiles: tempFiles, errMsg: 'chooseMessageFile:ok' });
        },
        fail: function (e) { if (opts && opts.fail) opts.fail(e); if (opts && opts.complete) opts.complete(e); }
      });
    },
    chooseVideo: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('chooseVideo', opts || {}, function (s, res) {
          s ? ok(Object.assign({ errMsg: 'chooseVideo:ok' }, res || {})) : fail(res || { errMsg: 'chooseVideo:fail cancel' });
        });
      });
    },
    saveImageToPhotosAlbum: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var fp = (opts && opts.filePath) || '';
        var payload = Object.assign({}, opts || {});
        if (fp.indexOf('wxfile://') === 0) {
          var bytes = fsReadBytes(fp);
          if (bytes) payload.base64 = bytesToBase64(bytes);
        }
        sendToHost('saveImageToPhotosAlbum', payload, function (s, res) {
          s ? ok(res || { errMsg: 'saveImageToPhotosAlbum:ok' }) : fail(res || { errMsg: 'saveImageToPhotosAlbum:fail' });
        });
      });
    },
    openDocument: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var fp = (opts && opts.filePath) || '';
        var payload = Object.assign({}, opts || {});
        if (fp.indexOf('wxfile://') === 0) {
          var bytes = fsReadBytes(fp);
          if (bytes) payload.base64 = bytesToBase64(bytes);
        }
        sendToHost('openDocument', payload, function (s, res) {
          s ? ok(res || { errMsg: 'openDocument:ok' }) : fail(res || { errMsg: 'openDocument:fail' });
        });
      });
    },
    showShareImageMenu: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var fp = (opts && opts.path) || '';
        var payload = Object.assign({}, opts || {});
        if (fp.indexOf('wxfile://') === 0) {
          var bytes = fsReadBytes(fp);
          if (bytes) payload.base64 = bytesToBase64(bytes);
        }
        sendToHost('showShareImageMenu', payload, function (s, res) {
          s ? ok(res || { errMsg: 'showShareImageMenu:ok' }) : fail(res || { errMsg: 'showShareImageMenu:fail' });
        });
      });
    },
    getSavedFileInfo: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var bytes = fsReadBytes(opts && opts.filePath);
        if (!bytes) { fail({ errMsg: 'getSavedFileInfo:fail file not found' }); return; }
        ok({ size: bytes.length, createTime: Math.floor(Date.now() / 1000), errMsg: 'getSavedFileInfo:ok' });
      });
    },
    makePhoneCall: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('makePhoneCall', opts || {}, function (s, res) {
          s ? ok(res || { errMsg: 'makePhoneCall:ok' }) : fail(res || { errMsg: 'makePhoneCall:fail' });
        });
      });
    },
    requestSubscribeMessage: function (opts) {
      return wrapAsync(opts, function (ok) {
        var res = { errMsg: 'requestSubscribeMessage:ok' };
        var ids = (opts && Array.isArray(opts.tmplIds)) ? opts.tmplIds : [];
        ids.forEach(function (id) {
          res[id] = 'accept';
          subscriptionItemSettings[id] = 'accept';
        });
        sendToHost('requestSubscribeMessage', { tmplIds: ids });
        ok(res);
      });
    },
    startPullDownRefresh: function (opts) {
      return wrapAsync(opts, function (ok) {
        sendToHost('startPullDownRefresh', {});
        var top = pageStack[pageStack.length - 1];
        if (top && typeof top.onPullDownRefresh === 'function') {
          try { top.onPullDownRefresh(); } catch (e) { console.error('onPullDownRefresh error:', e); }
        }
        ok({ errMsg: 'startPullDownRefresh:ok' });
      });
    },
    stopPullDownRefresh: function (opts) {
      return wrapAsync(opts, function (ok) {
        sendToHost('stopPullDownRefresh', {});
        ok({ errMsg: 'stopPullDownRefresh:ok' });
      });
    },
    getBackgroundAudioManager: (function () {
      var bgAudioInst = null;
      return function () {
        if (bgAudioInst) return bgAudioInst;
        var audioEl = (typeof document !== 'undefined' && document.createElement)
          ? document.createElement('audio')
          : (typeof global.Audio === 'function' ? new global.Audio() : null);
        var cbs = { play: [], pause: [], stop: [], ended: [], timeUpdate: [], error: [], waiting: [], canplay: [] };
        var meta = { src: '', title: '', epname: '', singer: '', coverImgUrl: '', webUrl: '', protocol: 'http', startTime: 0, playbackRate: 1 };
        function emit(k, payload) {
          (cbs[k] || []).slice().forEach(function (fn) { try { fn(payload || {}); } catch (_) {} });
        }
        if (audioEl && typeof audioEl.addEventListener === 'function') {
          audioEl.addEventListener('play', function () { emit('play'); });
          audioEl.addEventListener('pause', function () { emit('pause'); });
          audioEl.addEventListener('ended', function () { emit('ended'); });
          audioEl.addEventListener('timeupdate', function () { emit('timeUpdate'); });
          audioEl.addEventListener('error', function () { emit('error', { errCode: 10001, errMsg: 'audio error' }); });
          audioEl.addEventListener('waiting', function () { emit('waiting'); });
          audioEl.addEventListener('canplay', function () { emit('canplay'); });
        }
        bgAudioInst = {
          play: function () {
            if (audioEl && audioEl.play) {
              try { var pr = audioEl.play(); if (pr && pr.catch) pr.catch(function () {}); } catch (_) {}
            } else { emit('play'); }
          },
          pause: function () { if (audioEl && audioEl.pause) audioEl.pause(); else emit('pause'); },
          stop: function () {
            if (audioEl) { if (audioEl.pause) audioEl.pause(); try { audioEl.currentTime = 0; } catch (_) {} }
            emit('stop');
          },
          seek: function (pos) { if (audioEl) try { audioEl.currentTime = Number(pos) || 0; } catch (_) {} },
          onPlay: function (fn) { if (typeof fn === 'function') cbs.play.push(fn); },
          onPause: function (fn) { if (typeof fn === 'function') cbs.pause.push(fn); },
          onStop: function (fn) { if (typeof fn === 'function') cbs.stop.push(fn); },
          onEnded: function (fn) { if (typeof fn === 'function') cbs.ended.push(fn); },
          onTimeUpdate: function (fn) { if (typeof fn === 'function') cbs.timeUpdate.push(fn); },
          onError: function (fn) { if (typeof fn === 'function') cbs.error.push(fn); },
          onWaiting: function (fn) { if (typeof fn === 'function') cbs.waiting.push(fn); },
          onCanplay: function (fn) { if (typeof fn === 'function') cbs.canplay.push(fn); },
          onNext: function () {},
          onPrev: function () {}
        };
        if (Object.defineProperty) {
          Object.defineProperty(bgAudioInst, 'src', {
            get: function () { return meta.src; },
            set: function (v) {
              meta.src = resolveAssetUrl(String(v || ''));
              if (audioEl) { audioEl.src = meta.src; if (meta.src && audioEl.play) try { var p = audioEl.play(); if (p && p.catch) p.catch(function () {}); } catch (_) {} }
            }
          });
          ['title', 'epname', 'singer', 'coverImgUrl', 'webUrl', 'protocol', 'startTime'].forEach(function (k) {
            Object.defineProperty(bgAudioInst, k, { get: function () { return meta[k]; }, set: function (v) { meta[k] = v; } });
          });
          Object.defineProperty(bgAudioInst, 'playbackRate', {
            get: function () { return (audioEl && audioEl.playbackRate) || meta.playbackRate; },
            set: function (v) { meta.playbackRate = Number(v) || 1; if (audioEl) audioEl.playbackRate = meta.playbackRate; }
          });
          Object.defineProperty(bgAudioInst, 'currentTime', { get: function () { return (audioEl && audioEl.currentTime) || 0; } });
          Object.defineProperty(bgAudioInst, 'duration', { get: function () { return (audioEl && audioEl.duration) || 0; } });
          Object.defineProperty(bgAudioInst, 'paused', { get: function () { return audioEl ? audioEl.paused !== false : true; } });
          Object.defineProperty(bgAudioInst, 'buffered', { get: function () { return 0; } });
        }
        return bgAudioInst;
      };
    })(),
    createMapContext: function (mapId) {
      return {
        getCenterLocation: function (o) { return wrapAsync(o, function (ok) { ok({ longitude: 116.397128, latitude: 39.916527, errMsg: 'getMapCenterLocation:ok' }); }); },
        moveToLocation: function (o) { return wrapAsync(o, function (ok) { ok({ errMsg: 'moveToLocation:ok' }); }); },
        translateMarker: function (o) { return wrapAsync(o, function (ok) { if (o && typeof o.animationEnd === 'function') o.animationEnd(); ok({ errMsg: 'translateMarker:ok' }); }); },
        includePoints: function (o) { return wrapAsync(o, function (ok) { ok({ errMsg: 'includePoints:ok' }); }); },
        getRegion: function (o) { return wrapAsync(o, function (ok) { ok({ southwest: { longitude: 116.3, latitude: 39.8 }, northeast: { longitude: 116.5, latitude: 40.0 }, errMsg: 'getMapRegion:ok' }); }); },
        getScale: function (o) { return wrapAsync(o, function (ok) { ok({ scale: 16, errMsg: 'getMapScale:ok' }); }); },
        addMarkers: function (o) { return wrapAsync(o, function (ok) { ok({ errMsg: 'addMarkers:ok' }); }); },
        removeMarkers: function (o) { return wrapAsync(o, function (ok) { ok({ errMsg: 'removeMarkers:ok' }); }); },
        setCenterOffset: function (o) { return wrapAsync(o, function (ok) { ok({ errMsg: 'setCenterOffset:ok' }); }); },
        openMapApp: function (o) { return wrapAsync(o, function (ok) { sendToHost('openLocation', o || {}); ok({ errMsg: 'openMapApp:ok' }); }); }
      };
    },
    getRecorderManager: (function () {
      var recInst = null;
      return function () {
        if (recInst) return recInst;
        var cbs = { start: [], pause: [], resume: [], stop: [], frameRecorded: [], error: [], interruptionBegin: [], interruptionEnd: [] };
        var state = 'idle';
        var startedAt = 0;
        var mediaRec = null;
        var chunks = [];
        function emit(k, payload) {
          (cbs[k] || []).slice().forEach(function (fn) { try { fn(payload || {}); } catch (_) {} });
        }
        recInst = {
          start: function (opts) {
            opts = opts || {};
            startedAt = Date.now();
            chunks = [];
            if (typeof navigator !== 'undefined' && navigator.mediaDevices && typeof navigator.mediaDevices.getUserMedia === 'function' && typeof global.MediaRecorder === 'function') {
              navigator.mediaDevices.getUserMedia({ audio: true }).then(function (stream) {
                mediaRec = new global.MediaRecorder(stream);
                mediaRec.ondataavailable = function (ev) { if (ev && ev.data && ev.data.size > 0) chunks.push(ev.data); };
                mediaRec.onstop = function () {
                  var dur = Date.now() - startedAt;
                  var dest = 'wxfile://tmp/rec_' + (nextTmpFileId++) + '.' + (opts.format || 'aac');
                  fsWriteBytes(dest, new Uint8Array(0));
                  emit('stop', { tempFilePath: dest, duration: dur, fileSize: 0 });
                  try { stream.getTracks().forEach(function (t) { t.stop(); }); } catch (_) {}
                };
                mediaRec.start();
                state = 'recording';
                emit('start');
              }).catch(function (err) {
                emit('error', { errMsg: String(err) });
              });
            } else {
              state = 'recording';
              setTimeout(function () { emit('start'); }, 0);
            }
          },
          pause: function () {
            if (state !== 'recording') return;
            state = 'paused';
            if (mediaRec && mediaRec.pause) try { mediaRec.pause(); } catch (_) {}
            emit('pause');
          },
          resume: function () {
            if (state !== 'paused') return;
            state = 'recording';
            if (mediaRec && mediaRec.resume) try { mediaRec.resume(); } catch (_) {}
            emit('resume');
          },
          stop: function () {
            if (state === 'idle') return;
            state = 'idle';
            if (mediaRec && mediaRec.state !== 'inactive') {
              try { mediaRec.stop(); return; } catch (_) {}
            }
            var dur = Math.max(0, Date.now() - startedAt);
            var dest = 'wxfile://tmp/rec_' + (nextTmpFileId++) + '.mp3';
            fsWriteBytes(dest, new Uint8Array(0));
            setTimeout(function () { emit('stop', { tempFilePath: dest, duration: dur, fileSize: 0 }); }, 0);
          },
          onStart: function (fn) { if (typeof fn === 'function') cbs.start.push(fn); },
          onPause: function (fn) { if (typeof fn === 'function') cbs.pause.push(fn); },
          onResume: function (fn) { if (typeof fn === 'function') cbs.resume.push(fn); },
          onStop: function (fn) { if (typeof fn === 'function') cbs.stop.push(fn); },
          onFrameRecorded: function (fn) { if (typeof fn === 'function') cbs.frameRecorded.push(fn); },
          onError: function (fn) { if (typeof fn === 'function') cbs.error.push(fn); },
          onInterruptionBegin: function (fn) { if (typeof fn === 'function') cbs.interruptionBegin.push(fn); },
          onInterruptionEnd: function (fn) { if (typeof fn === 'function') cbs.interruptionEnd.push(fn); }
        };
        return recInst;
      };
    })(),
    createCameraContext: function () {
      return {
        takePhoto: function (o) { if (o && o.fail) o.fail({ errMsg: 'takePhoto:fail camera unavailable' }); },
        startRecord: function () {}, stopRecord: function () {}, setZoom: function () {},
        onCameraFrame: function () { return { start: function () {}, stop: function () {} }; }
      };
    },
    createLivePlayerContext: function () {
      return { play: function () {}, stop: function () {}, mute: function () {}, pause: function () {}, resume: function () {}, requestFullScreen: function () {}, exitFullScreen: function () {} };
    },
    createLivePusherContext: function () {
      return { start: function () {}, stop: function () {}, pause: function () {}, resume: function () {}, switchCamera: function () {}, snapshot: function () {}, toggleTorch: function () {} };
    },
    getPluginUpdateManager: function () {
      return { onCheckForUpdate: function () {}, onUpdateReady: function () {}, onUpdateFailed: function () {}, applyUpdate: function () {} };
    },
    onAudioInterruptionBegin: function () {},
    offAudioInterruptionBegin: function () {},
    onAudioInterruptionEnd: function () {},
    offAudioInterruptionEnd: function () {},
    onEmbeddedMiniProgramHeightChange: function () {},
    offEmbeddedMiniProgramHeightChange: function () {},
    updateWeChatApp: function (opts) {
      return wrapAsync(opts, function (ok) { ok({ errMsg: 'updateWeChatApp:ok' }); });
    },
    scanCode: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('scanCode', opts || {}, function (s, res) {
          s ? ok(res || { result: '', scanType: 'QR_CODE', charSet: 'utf8', errMsg: 'scanCode:ok' }) : fail(res || { errMsg: 'scanCode:fail cancel' });
        });
      });
    },
    openLocation: function (opts) {
      return wrapAsync(opts, function (ok) {
        sendToHost('openLocation', opts || {});
        ok({ errMsg: 'openLocation:ok' });
      });
    },
    openCustomerServiceChat: function (opts) {
      return wrapAsync(opts, function (ok) {
        sendToHost('openCustomerServiceChat', opts || {});
        ok({ errMsg: 'openCustomerServiceChat:ok' });
      });
    },
    getLocalIPAddress: function (opts) {
      return wrapAsync(opts, function (ok) {
        ok({ localip: '127.0.0.1', netmask: '255.255.255.0', errMsg: 'getLocalIPAddress:ok' });
      });
    },
    setPageScrollAttribute: function (opts) {
      return wrapAsync(opts, function (ok) { ok({ errMsg: 'setPageScrollAttribute:ok' }); });
    },
    checkIsSupportFacialRecognition: function (opts) {
      return wrapAsync(opts, function (_, fail) { fail({ errCode: 10001, errMsg: 'checkIsSupportFacialRecognition:fail not supported' }); });
    },
    getNFCAdapter: function () {
      return {
        startDiscovery: function (o) { if (o && o.fail) o.fail({ errCode: 13000, errMsg: 'startDiscovery:fail not supported' }); },
        stopDiscovery: function (o) { if (o && o.success) o.success({ errMsg: 'stopDiscovery:ok' }); },
        onDiscovered: function () {}, offDiscovered: function () {},
        getNdef: function () { return null; }
      };
    },
    openBluetoothAdapter: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errCode: 10001, errMsg: 'openBluetoothAdapter:fail not available' }); }); },
    closeBluetoothAdapter: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'closeBluetoothAdapter:ok' }); }); },
    getBluetoothAdapterState: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errCode: 10001, errMsg: 'getBluetoothAdapterState:fail not available' }); }); },
    startBluetoothDevicesDiscovery: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errCode: 10001, errMsg: 'startBluetoothDevicesDiscovery:fail not available' }); }); },
    stopBluetoothDevicesDiscovery: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'stopBluetoothDevicesDiscovery:ok' }); }); },
    getBluetoothDevices: function (opts) { return wrapAsync(opts, function (ok) { ok({ devices: [], errMsg: 'getBluetoothDevices:ok' }); }); },
    getConnectedBluetoothDevices: function (opts) { return wrapAsync(opts, function (ok) { ok({ devices: [], errMsg: 'getConnectedBluetoothDevices:ok' }); }); },
    createBLEConnection: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errCode: 10001, errMsg: 'createBLEConnection:fail not available' }); }); },
    closeBLEConnection: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'closeBLEConnection:ok' }); }); },
    getBLEDeviceServices: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errCode: 10001, errMsg: 'getBLEDeviceServices:fail not available' }); }); },
    getBLEDeviceCharacteristics: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errCode: 10001, errMsg: 'getBLEDeviceCharacteristics:fail not available' }); }); },
    readBLECharacteristicValue: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errCode: 10001, errMsg: 'readBLECharacteristicValue:fail not available' }); }); },
    writeBLECharacteristicValue: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errCode: 10001, errMsg: 'writeBLECharacteristicValue:fail not available' }); }); },
    notifyBLECharacteristicValueChange: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errCode: 10001, errMsg: 'notifyBLECharacteristicValueChange:fail not available' }); }); },
    onBluetoothAdapterStateChange: function () {},
    onBluetoothDeviceFound: function () {},
    onBLEConnectionStateChange: function () {},
    onBLECharacteristicValueChange: function () {},
    getExptInfoSync: function () { return {}; },
    getBackgroundFetchData: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'getBackgroundFetchData:fail no data' }); }); },
    setBackgroundFetchToken: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'setBackgroundFetchToken:ok' }); }); },
    onBackgroundFetchData: function () {},
    onBeforeAppRoute: function () {},
    offBeforeAppRoute: function () {},
    rewriteRoute: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'rewriteRoute:ok' }); }); },
    onNetworkWeakChange: function () {},
    offNetworkWeakChange: function () {},
    onLazyLoadError: function () {},
    onUserTriggerTranslation: function () {},
    onAgentHandoff: function () {},
    preloadAssets: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'preloadAssets:ok' }); }); },
    openLiteApp: function (opts) { return wrapAsync(opts, function (ok, fail) { sendToHost('openLiteApp', opts || {}, function (s, res) { s ? ok(res) : fail(res); }); }); },
    openWCPaySpecificView: function (opts) { return wrapAsync(opts, function (ok, fail) { sendToHost('openWCPaySpecificView', opts || {}, function (s, res) { s ? ok(res) : fail(res); }); }); },
    openUrl: function (opts) { return wrapAsync(opts, function (ok, fail) { sendToHost('openUrl', opts || {}, function (s, res) { s ? ok(res) : fail(res); }); }); },
    private_openUrl: function (opts) { return wrapAsync(opts, function (ok, fail) { sendToHost('private_openUrl', opts || {}, function (s, res) { s ? ok(res) : fail(res); }); }); },
    openEmbeddedMiniProgram: function (opts) { return wrapAsync(opts, function (ok, fail) { sendToHost('openEmbeddedMiniProgram', opts || {}, function (s, res) { s ? ok(res) : fail(res); }); }); },
    openBizProfile: function (opts) { return wrapAsync(opts, function (ok, fail) { sendToHost('openBizProfile', opts || {}, function (s, res) { s ? ok(res) : fail(res); }); }); },
    openOfficialAccountProfile: function (opts) { return wrapAsync(opts, function (ok, fail) { sendToHost('openOfficialAccountProfile', opts || {}, function (s, res) { s ? ok(res) : fail(res); }); }); },
    openBusinessView: function (opts) { return wrapAsync(opts, function (ok, fail) { sendToHost('openBusinessView', opts || {}, function (s, res) { s ? ok(res) : fail(res); }); }); },
    openChannelsLive: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'openChannelsLive:fail unsupported' }); }); },
    getChannelsLiveInfo: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'getChannelsLiveInfo:fail unsupported' }); }); },
    getChannelsLiveNoticeInfo: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'getChannelsLiveNoticeInfo:fail unsupported' }); }); },
    reserveChannelsLive: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'reserveChannelsLive:fail unsupported' }); }); },
    requestPayment: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'requestPayment:fail cancel' }); }); },
    requestOrderPayment: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'requestOrderPayment:fail cancel' }); }); },
    getBatteryInfoSync: function () { return { level: 100, isCharging: false }; },
    getBatteryInfo: function (opts) {
      return wrapAsync(opts, function (ok) { ok({ level: 100, isCharging: false, errMsg: 'getBatteryInfo:ok' }); });
    },
    compressImage: function (opts) {
      return wrapAsync(opts, function (ok) { ok({ tempFilePath: (opts && opts.src) || '', errMsg: 'compressImage:ok' }); });
    },
    saveVideoToPhotosAlbum: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        sendToHost('saveVideoToPhotosAlbum', opts || {}, function (s, res) {
          s ? ok(res || { errMsg: 'saveVideoToPhotosAlbum:ok' }) : fail(res || { errMsg: 'saveVideoToPhotosAlbum:fail' });
        });
      });
    },
    canvasGetImageData: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var cid = opts && opts.canvasId;
        var root = typeof document !== 'undefined' ? (document.getElementById('__wx_page_root__') || document) : null;
        var host = (root && cid && root.querySelector) ? (root.querySelector('#' + String(cid).replace(/"/g, '\\"')) || root.querySelector('[canvas-id="' + String(cid).replace(/"/g, '\\"') + '"]')) : null;
        var cvs = host && (host.__wxCanvasEl || (host.querySelector && host.querySelector('canvas')));
        var ctx = cvs && typeof cvs.getContext === 'function' ? cvs.getContext('2d') : null;
        if (!ctx || typeof ctx.getImageData !== 'function') {
          fail({ errMsg: 'canvasGetImageData:fail canvas not found' });
          return;
        }
        try {
          var img = ctx.getImageData(Number(opts.x || 0), Number(opts.y || 0), Number(opts.width || cvs.width || 0), Number(opts.height || cvs.height || 0));
          ok({ width: img.width, height: img.height, data: img.data, errMsg: 'canvasGetImageData:ok' });
        } catch (err) {
          fail({ errMsg: 'canvasGetImageData:fail ' + String(err) });
        }
      });
    },
    canvasPutImageData: function (opts) {
      return wrapAsync(opts, function (ok, fail) {
        var cid = opts && opts.canvasId;
        var root = typeof document !== 'undefined' ? (document.getElementById('__wx_page_root__') || document) : null;
        var host = (root && cid && root.querySelector) ? (root.querySelector('#' + String(cid).replace(/"/g, '\\"')) || root.querySelector('[canvas-id="' + String(cid).replace(/"/g, '\\"') + '"]')) : null;
        var cvs = host && (host.__wxCanvasEl || (host.querySelector && host.querySelector('canvas')));
        var ctx = cvs && typeof cvs.getContext === 'function' ? cvs.getContext('2d') : null;
        if (!ctx || typeof ctx.putImageData !== 'function' || !opts || !opts.data) {
          fail({ errMsg: 'canvasPutImageData:fail canvas not found' });
          return;
        }
        try {
          var arr = opts.data instanceof Uint8ClampedArray ? opts.data : new Uint8ClampedArray(opts.data);
          var imgData = typeof ImageData === 'function'
            ? new ImageData(arr, Number(opts.width || 0), Number(opts.height || 0))
            : { data: arr, width: Number(opts.width || 0), height: Number(opts.height || 0) };
          ctx.putImageData(imgData, Number(opts.x || 0), Number(opts.y || 0));
          ok({ errMsg: 'canvasPutImageData:ok' });
        } catch (err) {
          fail({ errMsg: 'canvasPutImageData:fail ' + String(err) });
        }
      });
    },
    getAvailableAudioSources: function (opts) {
      return wrapAsync(opts, function (ok) { ok({ audioSources: ['auto', 'buildInMic'], errMsg: 'getAvailableAudioSources:ok' }); });
    },
    showFavoriteGuide: function (opts) {
      return wrapAsync(opts, function (ok) { ok({ errMsg: 'showFavoriteGuide:ok' }); });
    },
    chooseAddress: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'chooseAddress:fail cancel' }); }); },
    chooseInvoiceTitle: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'chooseInvoiceTitle:fail cancel' }); }); },
    addPhoneContact: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'addPhoneContact:fail cancel' }); }); },
    startAccelerometer: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'startAccelerometer:ok' }); }); },
    stopAccelerometer: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'stopAccelerometer:ok' }); }); },
    onAccelerometerChange: function (cb) { addAppListener('accelerometerChange', cb); },
    offAccelerometerChange: function (cb) { removeAppListener('accelerometerChange', cb); },
    startCompass: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'startCompass:ok' }); }); },
    stopCompass: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'stopCompass:ok' }); }); },
    onCompassChange: function (cb) { addAppListener('compassChange', cb); },
    offCompassChange: function (cb) { removeAppListener('compassChange', cb); },
    startDeviceMotionListening: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'startDeviceMotionListening:ok' }); }); },
    stopDeviceMotionListening: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'stopDeviceMotionListening:ok' }); }); },
    onDeviceMotionChange: function (cb) { addAppListener('deviceMotionChange', cb); },
    offDeviceMotionChange: function (cb) { removeAppListener('deviceMotionChange', cb); },
    startBeaconDiscovery: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'startBeaconDiscovery:ok' }); }); },
    stopBeaconDiscovery: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'stopBeaconDiscovery:ok' }); }); },
    getBeacons: function (opts) { return wrapAsync(opts, function (ok) { ok({ beacons: [], errMsg: 'getBeacons:ok' }); }); },
    getConnectedWifi: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errCode: 12000, errMsg: 'getConnectedWifi:fail not supported' }); }); },
    getWifiList: function (opts) { return wrapAsync(opts, function (ok) { ok({ errMsg: 'getWifiList:ok' }); }); },
    navigateToBookshelf: function (opts) { return wrapAsync(opts, function (_, fail) { fail({ errMsg: 'navigateToBookshelf:fail unsupported' }); }); },
    queryBookshelf: function (opts) { return wrapAsync(opts, function (ok) { ok({ list: [], errMsg: 'queryBookshelf:ok' }); }); },
    createRewardedVideoAd: function () {
      return {
        load: function () { return Promise.resolve(); },
        show: function () { return Promise.resolve(); },
        destroy: function () {},
        onLoad: function () {},
        offLoad: function () {},
        onError: function () {},
        offError: function () {},
        onClose: function () {},
        offClose: function () {}
      };
    },
    createInterstitialAd: function () {
      return {
        load: function () { return Promise.resolve(); },
        show: function () { return Promise.resolve(); },
        destroy: function () {},
        onLoad: function () {},
        offLoad: function () {},
        onError: function () {},
        offError: function () {},
        onClose: function () {},
        offClose: function () {}
      };
    }
  };

  global.wx = wxBase;

  // Boot entry page once app-wxss.js and app-service.js have evaluated.
  global.__wxBootEntryPage__ = function () {
    var opts = makeLaunchOptions();
    var targetUrl = opts.path;
    var qPairs = Object.keys(opts.query || {}).map(function (k) {
      return encodeURIComponent(k) + '=' + encodeURIComponent(opts.query[k]);
    });
    if (qPairs.length) targetUrl += '?' + qPairs.join('&');
    openPage('reLaunch', targetUrl);
  };

  // Expose host-invokable navigation & lifecycle helpers.
  global.__wxNativeNavigateBack = function () { navigateBack(1); };
  global.__wxNativeSwitchTab = function (url) { openPage('switchTab', url); };
  var locationChangeListeners = [];
  var locationErrorListeners = [];
  global.__wxNativeLocationChange = function (loc) {
    locationChangeListeners.slice().forEach(function (fn) { try { fn(loc); } catch (_) {} });
  };
  global.__wxNativeLocationChangeError = function (err) {
    locationErrorListeners.slice().forEach(function (fn) { try { fn(err); } catch (_) {} });
  };
  global.__wxNativePullDownRefresh = function () {
    var top = pageStack[pageStack.length - 1];
    if (top && typeof top.onPullDownRefresh === 'function') {
      try { top.onPullDownRefresh(); } catch (e) { console.error('onPullDownRefresh error:', e); }
    }
  };
  global.__wxNativeShareAppMessage = function (shareCtx) {
    var top = pageStack[pageStack.length - 1];
    var res = {
      title: launchInfo.title || appId || '',
      path: top ? ('/' + top.route) : '/',
      imageUrl: ''
    };
    if (top && typeof top.onShareAppMessage === 'function') {
      try {
        var custom = top.onShareAppMessage(shareCtx || { from: 'menu' });
        if (custom && typeof custom === 'object') Object.assign(res, custom);
      } catch (e) {
        console.error('onShareAppMessage error:', e);
      }
    }
    sendToHost('shareAppMessage', res);
    return res;
  };
  global.__wxNativeAppShow = function () {
    var opts = makeLaunchOptions();
    if (appInstance && typeof appInstance.onShow === 'function') {
      try { appInstance.onShow(opts); } catch (e) { console.error('App.onShow error:', e); }
    }
    emitAppListeners('appShow', opts);
    var top = pageStack[pageStack.length - 1];
    if (top) {
      if (typeof top.onShow === 'function') { try { top.onShow(); } catch (e) {} }
      notifyComponentPageLifetimes(top, 'show');
    }
  };
  global.__wxNativeAppHide = function () {
    var top = pageStack[pageStack.length - 1];
    if (top) {
      if (typeof top.onHide === 'function') { try { top.onHide(); } catch (e) {} }
      notifyComponentPageLifetimes(top, 'hide');
    }
    if (appInstance && typeof appInstance.onHide === 'function') {
      try { appInstance.onHide(); } catch (e) { console.error('App.onHide error:', e); }
    }
    emitAppListeners('appHide', {});
  };
  global.__wxNativeThemeChange = function (theme) {
    applyThemeToDom(theme);
    var top = pageStack[pageStack.length - 1];
    if (top && cfg.darkmode) applyPageWindowConfig(top.route);
    var payload = { theme: currentTheme };
    if (appInstance && typeof appInstance.onThemeChange === 'function') {
      try { appInstance.onThemeChange(payload); } catch (e) { console.error('App.onThemeChange error:', e); }
    }
    emitAppListeners('themeChange', payload);
  };
  global.__wxNativeSocketEvent = function (socketId, eventType, payload) {
    var st = activeSockets[socketId];
    if (!st) return;
    payload = payload || {};
    if (eventType === 'open') {
      st.readyState = 1;
      st.emit('open', payload);
    } else if (eventType === 'message') {
      var data = payload.isBase64 && typeof payload.data === 'string'
        ? base64ToBytes(payload.data).buffer
        : payload.data;
      st.emit('message', { data: data });
    } else if (eventType === 'close') {
      st.readyState = 3;
      delete activeSockets[socketId];
      st.emit('close', { code: payload.code || 1000, reason: payload.reason || '' });
    } else if (eventType === 'error') {
      st.emit('error', { errMsg: payload.errMsg || 'WebSocket error' });
    }
  };
  global.__wxNativeRequestEvent = function (requestId, eventType, payload) {
    var st = activeRequests[requestId];
    if (!st || st.aborted) return;
    payload = payload || {};
    if (eventType === 'headersReceived') {
      st.headersListeners.slice().forEach(function (fn) { try { fn(payload); } catch (_) {} });
    } else if (eventType === 'chunkReceived') {
      var buf = typeof payload.dataBase64 === 'string' ? base64ToBytes(payload.dataBase64).buffer : payload.data;
      st.chunkListeners.slice().forEach(function (fn) { try { fn({ data: buf }); } catch (_) {} });
    } else if (eventType === 'progressUpdate') {
      st.progressListeners.slice().forEach(function (fn) { try { fn(payload); } catch (_) {} });
    }
  };
  global.__wxNativeUpdateEvent = function (eventType, payload) {
    if (eventType === 'checkForUpdate') {
      updateManagerState.lastCheck = payload || { hasUpdate: false };
      updateManagerState.checkCbs.slice().forEach(function (fn) { try { fn(updateManagerState.lastCheck); } catch (_) {} });
    } else if (eventType === 'updateReady') {
      updateManagerState.lastReady = true;
      updateManagerState.readyCbs.slice().forEach(function (fn) { try { fn(payload || {}); } catch (_) {} });
    } else if (eventType === 'updateFailed') {
      updateManagerState.lastFailed = true;
      updateManagerState.failedCbs.slice().forEach(function (fn) { try { fn(payload || {}); } catch (_) {} });
    }
  };
  global.__wxNativeKeyboardHeightChange = function (payload) {
    emitAppListeners('keyboardHeightChange', payload || { height: 0, duration: 0 });
  };
  global.__wxNativeNetworkStatusChange = function (payload) {
    emitAppListeners('networkStatusChange', payload || { isConnected: true, networkType: 'wifi' });
  };
  global.__wxNativeMemoryWarning = function (payload) {
    emitAppListeners('memoryWarning', payload || { level: 10 });
  };
  global.__wxNativeUserCaptureScreen = function (payload) {
    emitAppListeners('userCaptureScreen', payload || {});
  };
})(typeof window !== 'undefined' ? window : globalThis);
