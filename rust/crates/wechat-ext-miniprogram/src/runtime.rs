//! Cross-platform Mini Program WebView runtime generator, virtual asset host, and optional loopback server.

use anyhow::{Context, Result};
use serde_json::json;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

use crate::launch::MiniProgramLaunchContext;
use crate::protocol::MiniProgramMetadata;
use crate::publiclib::{read_public_lib_file, PUBLIC_LIB_VERSION};
use crate::wxapkg::{
    mime_type_for_path, normalize_asset_path, normalize_route, MiniProgramPackage,
};

pub const RUNTIME_JS: &str = include_str!("runtime_js.js");

const BASE_CSS: &str = r#"
@layer wx-base {
:root { --safe-area-inset-top: 0px; --safe-area-inset-bottom: 0px; --safe-area-inset-left: 0px; --safe-area-inset-right: 0px; }
@supports (bottom: constant(safe-area-inset-bottom)) { :root { --safe-area-inset-top: constant(safe-area-inset-top); --safe-area-inset-bottom: constant(safe-area-inset-bottom); --safe-area-inset-left: constant(safe-area-inset-left); --safe-area-inset-right: constant(safe-area-inset-right); } }
@supports (bottom: env(safe-area-inset-bottom)) { :root { --safe-area-inset-top: env(safe-area-inset-top); --safe-area-inset-bottom: env(safe-area-inset-bottom); --safe-area-inset-left: env(safe-area-inset-left); --safe-area-inset-right: env(safe-area-inset-right); } }
*, *::before, *::after { -webkit-tap-highlight-color: transparent; }
wx-button, wx-textarea, .wx-picker-sheet, .wx-picker-select, .wx-picker-native-input { box-sizing: border-box; }
html { margin: 0; padding: 0; width: 100%; height: 100%; }
body { margin: 0; padding: 0; width: 100%; min-height: 100%; color-scheme: light; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Helvetica Neue", sans-serif; background: #ffffff; color: #191919; font-size: 16px; }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]), :where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) body { color-scheme: dark; background: #111111; color: #f2f2f2; }
wx-view, wx-scroll-view, wx-swiper, wx-swiper-item, wx-navigator, wx-form, wx-label, wx-cover-view, wx-checkbox-group, wx-radio-group, wx-picker, wx-movable-area, wx-progress, wx-video, wx-open-data { display: block; }
wx-root-portal, wx-slot { display: contents; }
#__wx_portal_root__ { position: fixed; inset: 0; z-index: 9990; pointer-events: none; }
#__wx_portal_root__ > *, .wx-portal-content > * { pointer-events: auto; }
.wx-portal-content { position: fixed; inset: 0; z-index: 9990; pointer-events: none; width: 100vw; height: 100vh; }
wx-picker-view { display: flex; position: relative; width: 100%; height: 240px; overflow: hidden; text-align: center; }
wx-picker-view-column { position: relative; flex: 1; height: 100%; overflow: hidden; }
.wx-picker-col-scroller { width: 100%; height: 100%; overflow-y: auto; scroll-snap-type: y mandatory; -webkit-overflow-scrolling: touch; scrollbar-width: none; box-sizing: border-box; }
.wx-picker-col-scroller::-webkit-scrollbar { display: none; width: 0; height: 0; }
.wx-picker-col-scroller > * { min-height: 34px; line-height: 34px; scroll-snap-align: center; }
.wx-picker__mask { position: absolute; inset: 0; z-index: 3; pointer-events: none; background-image: linear-gradient(180deg, rgba(255,255,255,0.95), rgba(255,255,255,0.6)), linear-gradient(0deg, rgba(255,255,255,0.95), rgba(255,255,255,0.6)); background-position: top, bottom; background-repeat: no-repeat; background-size: 100% calc(50% - 17px); }
.wx-picker__indicator { position: absolute; left: 0; right: 0; top: 50%; height: 34px; transform: translateY(-50%); z-index: 4; pointer-events: none; box-sizing: border-box; }
.wx-picker__indicator::before { content: ""; position: absolute; left: 0; right: 0; top: 0; border-top: 1px solid #e5e5e5; transform: scaleY(0.5); transform-origin: 0 0; }
.wx-picker__indicator::after { content: ""; position: absolute; left: 0; right: 0; bottom: 0; border-bottom: 1px solid #e5e5e5; transform: scaleY(0.5); transform-origin: 0 100%; }
.wx-picker-view-item-active { font-weight: 600; color: #07c160; }
wx-video { position: relative; width: 300px; height: 225px; background: #000; overflow: hidden; }
wx-video > video { width: 100%; height: 100%; display: block; object-fit: contain; }
iframe.wx-web-view, wx-web-view { position: fixed; inset: 0; width: 100%; height: 100%; border: none; margin: 0; padding: 0; display: block; background: #ffffff; z-index: 10; }
wx-open-data { display: inline-block; overflow: hidden; }
.wx-refresher { display: flex; align-items: center; justify-content: center; flex-shrink: 0; width: 100%; height: 0; overflow: hidden; font-size: 12px; color: #888; transition: height 0.18s ease; }
.wx-refresher.active { height: 48px; }
wx-text { display: inline; }
wx-text[selectable], wx-text[user-select] { user-select: text; -webkit-user-select: text; }
wx-rich-text { display: block; }
wx-icon { display: inline-flex; align-items: center; justify-content: center; font-size: 23px; line-height: 1; }
.wx-icon-success, .wx-icon-success_no_circle, .wx-icon-success_circle, .wx-icon-safe_success, .wx-icon-info_circle, .wx-icon-download { color: #09bb07; }
.wx-icon-info, .wx-icon-waiting, .wx-icon-waiting_circle { color: #10aeff; }
.wx-icon-warn { color: #f76260; }
.wx-icon-safe_warn { color: #ffbe00; }
.wx-icon-cancel { color: #f43530; }
.wx-icon-search, .wx-icon-clear { color: #b2b2b2; }
.wx-icon-circle { color: #c9c9c9; }
wx-scroll-view { display: block; width: 100%; overflow: auto; -webkit-overflow-scrolling: touch; }
wx-scroll-view[data-enable-flex="true"] { display: flex; }
wx-scroll-view[data-hide-scrollbar="true"] { scrollbar-width: none; }
wx-scroll-view[data-hide-scrollbar="true"]::-webkit-scrollbar { display: none; width: 0; height: 0; }
wx-swiper { display: block; position: relative; overflow: hidden; height: 150px; }
.wx-swiper-slides { position: relative; width: 100%; height: 100%; overflow: hidden; box-sizing: border-box; }
.wx-swiper-slide-frame { display: flex; width: 100%; height: 100%; will-change: transform; }
wx-swiper[data-vertical="true"] .wx-swiper-slide-frame { flex-direction: column; }
wx-swiper-item { display: block; width: 100%; height: 100%; flex-shrink: 0; }
.wx-swiper-dots { position: absolute; display: flex; justify-content: center; align-items: center; gap: 6px; pointer-events: none; z-index: 10; }
.wx-swiper-dots-horizontal { left: 0; right: 0; bottom: 8px; flex-direction: row; }
.wx-swiper-dots-vertical { right: 8px; top: 0; bottom: 0; flex-direction: column; }
.wx-swiper-dot { width: 8px; height: 8px; border-radius: 50%; transition: background-color 0.2s; }
.navigator-hover { background-color: rgba(0,0,0,0.1); opacity: 0.7; }
wx-checkbox, wx-radio, wx-switch { display: inline-flex; align-items: center; gap: 6px; }
.wx-checkbox-input { appearance: none; -webkit-appearance: none; width: 22px; height: 22px; border-radius: 4px; border: 1px solid #d1d1d1; background: #ffffff; position: relative; margin: 0; cursor: pointer; flex-shrink: 0; }
.wx-checkbox-input.wx-checkbox-input-checked { background: var(--wx-check-color, #07c160); border-color: var(--wx-check-color, #07c160); }
.wx-checkbox-input.wx-checkbox-input-checked::after { content: ""; position: absolute; left: 7px; top: 3px; width: 5px; height: 10px; border: solid #ffffff; border-width: 0 2px 2px 0; transform: rotate(45deg); }
.wx-radio-input { appearance: none; -webkit-appearance: none; width: 22px; height: 22px; border-radius: 50%; border: 1px solid #d1d1d1; background: #ffffff; position: relative; margin: 0; cursor: pointer; flex-shrink: 0; }
.wx-radio-input.wx-radio-input-checked { background: var(--wx-check-color, #07c160); border-color: var(--wx-check-color, #07c160); }
.wx-radio-input.wx-radio-input-checked::after { content: ""; position: absolute; left: 7px; top: 3px; width: 5px; height: 10px; border: solid #ffffff; border-width: 0 2px 2px 0; transform: rotate(45deg); }
.wx-switch-input, wx-switch > input[type="checkbox"] { appearance: none; -webkit-appearance: none; width: 52px; height: 32px; border-radius: 16px; background: #dfdfdf; position: relative; transition: background 0.2s; cursor: pointer; margin: 0; flex-shrink: 0; }
.wx-switch-input::after, wx-switch > input[type="checkbox"]::after { content: ""; position: absolute; top: 2px; left: 2px; width: 28px; height: 28px; border-radius: 50%; background: #ffffff; box-shadow: 0 1px 3px rgba(0,0,0,0.2); transition: transform 0.2s; }
.wx-switch-input:checked, wx-switch > input[type="checkbox"]:checked { background: var(--wx-switch-color, #07c160); }
.wx-switch-input:checked::after, wx-switch > input[type="checkbox"]:checked::after { transform: translateX(20px); }
wx-slider { display: flex; align-items: center; gap: 8px; width: 100%; }
wx-slider > input[type="range"] { flex: 1; accent-color: #07c160; }
.wx-slider-value, .wx-progress-info { font-size: 13px; color: #888; min-width: 36px; text-align: right; }
wx-progress { display: flex; align-items: center; gap: 8px; width: 100%; }
.wx-progress-track { flex: 1; height: 6px; background: #ebebeb; border-radius: 3px; overflow: hidden; }
.wx-progress-fill { height: 100%; background: #07c160; transition: width 0.2s ease; }
wx-movable-area { position: relative; overflow: hidden; }
wx-movable-view { position: absolute; top: 0; left: 0; }
wx-canvas { display: block; width: 300px; height: 150px; }
wx-page-container { position: fixed; inset: 0; z-index: 900; pointer-events: none; }
wx-page-container.wx-pc-open { pointer-events: auto; }
.wx-page-container-overlay { position: fixed; inset: 0; background: rgba(0,0,0,0.7); opacity: 0; transition: opacity 0.3s ease; pointer-events: none; }
wx-page-container.wx-pc-open .wx-page-container-overlay { opacity: 1; pointer-events: auto; }
.wx-page-container-content { position: fixed; background: #ffffff; max-height: 85vh; overflow: auto; box-sizing: border-box; transition: transform 0.3s ease, opacity 0.3s ease; pointer-events: auto; }
.wx-page-container-content[data-position="bottom"], .wx-page-container-content:not([data-position]) { left: 0; right: 0; bottom: 0; width: 100%; transform: translate3d(0, 100%, 0); }
.wx-page-container-content[data-position="top"] { left: 0; right: 0; top: 0; width: 100%; transform: translate3d(0, -100%, 0); }
.wx-page-container-content[data-position="right"] { top: 0; right: 0; bottom: 0; width: 100%; max-height: 100vh; transform: translate3d(100%, 0, 0); }
.wx-page-container-content[data-position="center"] { left: 50%; top: 50%; width: auto; max-width: 90vw; transform: translate3d(-50%, -50%, 0) scale(0.7); opacity: 0; }
wx-page-container.wx-pc-open .wx-page-container-content[data-position="bottom"],
wx-page-container.wx-pc-open .wx-page-container-content:not([data-position]),
wx-page-container.wx-pc-open .wx-page-container-content[data-position="top"],
wx-page-container.wx-pc-open .wx-page-container-content[data-position="right"] { transform: translate3d(0, 0, 0); }
wx-page-container.wx-pc-open .wx-page-container-content[data-position="center"] { transform: translate3d(-50%, -50%, 0) scale(1); opacity: 1; }
.wx-page-container-content[data-round="true"][data-position="bottom"],
.wx-page-container-content[data-round="true"]:not([data-position]) { border-radius: 20px 20px 0 0; }
.wx-page-container-content[data-round="true"][data-position="top"] { border-radius: 0 0 20px 20px; }
.wx-page-container-content[data-round="true"][data-position="center"] { border-radius: 16px; }
wx-button { display: flex; position: relative; margin-left: auto; margin-right: auto; padding: 0 14px; flex-direction: row; justify-content: center; align-items: center; line-height: 2.55555556; font-size: 18px; border-radius: 5px; border: none; background-color: #f8f8f8; color: #000000; text-align: center; cursor: pointer; overflow: hidden; }
wx-button::after { content: " "; width: 200%; height: 200%; position: absolute; top: 0; left: 0; border: 1px solid rgba(0,0,0,0.2); transform: scale(0.5); transform-origin: 0 0; box-sizing: border-box; border-radius: 10px; pointer-events: none; }
wx-button[size="mini"] { display: inline-flex; line-height: 2.3; font-size: 13px; padding: 0 1.34em; }
wx-button[type="primary"] { background-color: #1aad19; color: #ffffff; }
wx-button[type="warn"] { background-color: #e64340; color: #ffffff; }
wx-button[plain] { background-color: transparent; border: 1px solid #353535; color: #353535; }
wx-button[plain]::after { border-width: 0; }
wx-button[type="primary"][plain] { background-color: transparent; border-color: #1aad19; color: #1aad19; }
wx-button[type="warn"][plain] { background-color: transparent; border-color: #e64340; color: #e64340; }
.button-hover { color: rgba(0,0,0,0.6); background-color: #dedede; }
.button-hover[type="primary"] { color: rgba(255,255,255,0.6); background-color: #179b16; }
.button-hover[type="warn"] { color: rgba(255,255,255,0.6); background-color: #ce3c39; }
.button-hover[plain] { color: rgba(53,53,53,0.6); border-color: rgba(53,53,53,0.6); background-color: transparent; }
:where(html[data-wx-style="v2"]) wx-button { padding: 8px 24px; width: 184px; line-height: 1.41176471; font-size: 17px; font-weight: 700; border-radius: 4px; background-color: #f2f2f2; color: #06ae56; }
:where(html[data-wx-style="v2"]) wx-button::after { display: none; }
:where(html[data-wx-style="v2"]) wx-button[type="primary"] { background-color: #07c160; color: #ffffff; }
:where(html[data-wx-style="v2"]) wx-button[type="warn"] { background-color: #f2f2f2; color: #fa5151; }
:where(html[data-wx-style="v2"]) wx-button[size="mini"] { width: auto; padding: 0 0.75em; line-height: 2; font-size: 16px; }
:where(html[data-wx-style="v2"]) wx-button[plain] { background-color: transparent; border: 1px solid #353535; color: #353535; }
:where(html[data-wx-style="v2"]) wx-button[type="primary"][plain] { background-color: transparent; border-color: #07c160; color: #07c160; }
:where(html[data-wx-style="v2"]) wx-button[type="warn"][plain] { background-color: transparent; border-color: #fa5151; color: #fa5151; }
.wx-button-loading { display: inline-block; width: 14px; height: 14px; margin-right: 6px; border: 2px solid currentColor; border-right-color: transparent; border-radius: 50%; vertical-align: -2px; animation: wx-spin 0.7s linear infinite; }
wx-input { display: block; height: 1.4rem; min-height: 1.4rem; overflow: hidden; white-space: nowrap; text-overflow: clip; }
wx-input > input { width: 100%; height: 100%; border: none; outline: none; background: transparent; font: inherit; color: inherit; padding: 0; margin: 0; text-align: inherit; line-height: inherit; vertical-align: middle; }
wx-textarea { display: block; width: 300px; height: 150px; position: relative; overflow: hidden; }
wx-textarea[data-auto-height="true"] { height: auto; min-height: 0; }
wx-textarea > textarea { width: 100%; height: 100%; min-height: inherit; border: none; outline: none; background: transparent; font: inherit; color: inherit; padding: 0; margin: 0; resize: none; }
wx-image { display: inline-block; width: 320px; height: 240px; overflow: hidden; line-height: 0; vertical-align: middle; }
wx-cover-image { display: block; width: 100%; height: 100%; overflow: hidden; line-height: 0; }
wx-image > img, wx-cover-image > img { width: 100%; height: 100%; display: block; object-fit: fill; }
wx-image[data-mode="widthFix"], wx-cover-image[data-mode="widthFix"] { height: auto; }
wx-image[data-mode="widthFix"] > img, wx-cover-image[data-mode="widthFix"] > img { width: 100%; height: auto; }
wx-image[data-mode="heightFix"], wx-cover-image[data-mode="heightFix"] { width: auto; }
wx-image[data-mode="heightFix"] > img, wx-cover-image[data-mode="heightFix"] > img { width: auto; height: 100%; }
img { max-width: 100%; display: inline-block; }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) wx-button { background-color: #2c2c2c; color: rgba(255,255,255,0.85); }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) wx-button::after { border-color: rgba(255,255,255,0.16); }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) wx-button[plain] { background-color: transparent; border-color: #e5e5e5; color: #e5e5e5; }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) wx-button[type="warn"] { background-color: #2c2c2c; color: #fa5151; }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .wx-checkbox-input,
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .wx-radio-input { background-color: #2c2c2c; border-color: #555555; }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .wx-switch-input,
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) wx-switch > input[type="checkbox"] { background-color: #3a3a3c; }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) wx-textarea { color: #f2f2f2; }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .input-placeholder { color: rgba(255,255,255,0.45); }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .wx-picker__mask { background-image: linear-gradient(180deg, rgba(25,25,25,0.95), rgba(25,25,25,0.6)), linear-gradient(0deg, rgba(25,25,25,0.95), rgba(25,25,25,0.6)); }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .wx-picker__indicator::before,
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .wx-picker__indicator::after { border-color: rgba(255,255,255,0.15); }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .wx-page-container-content { background: #1e1e1e; color: #f2f2f2; }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .wx-icon-search,
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .wx-icon-clear,
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) .wx-icon-circle { color: rgba(255,255,255,0.45); }
}
wx-button[disabled]:where(:not([type]):not([plain])) { color: rgba(0,0,0,0.3); background-color: #f7f7f7; cursor: not-allowed; }
wx-button[type="primary"][disabled]:where(:not([plain])) { color: rgba(255,255,255,0.6); background-color: #9ed99d; cursor: not-allowed; }
wx-button[type="warn"][disabled]:where(:not([plain])) { color: rgba(255,255,255,0.6); background-color: #ec8b89; cursor: not-allowed; }
wx-button[plain][disabled] { color: rgba(0,0,0,0.2); border-color: rgba(0,0,0,0.2); background-color: transparent; cursor: not-allowed; }
:where(html[data-wx-style="v2"]) wx-button[disabled]:where(:not([plain])) { color: rgba(0,0,0,0.18); background-color: #f2f2f2; cursor: not-allowed; }
:where(html[data-wx-style="v2"]) wx-button[plain][disabled] { color: rgba(0,0,0,0.2); border-color: rgba(0,0,0,0.2); background-color: transparent; cursor: not-allowed; }
:where(html[data-wx-darkmode="true"][data-wx-theme="dark"]) wx-button[disabled]:where(:not([type]):not([plain])) { color: rgba(255,255,255,0.28); background-color: #2c2c2c; }
[hidden] { display: none !important; }
[data-wx-tap="true"] { cursor: pointer; }
wx-page { display: block; width: 100%; min-height: 100%; }
#__wx_page_root__ { display: contents; }
#__wx_page_root__ > wx-page { display: block; width: 100%; min-height: 100%; }
#__wx_custom_tabbar__ { position: fixed; left: 0; right: 0; bottom: 0; z-index: 1000; pointer-events: none; }
#__wx_custom_tabbar__ > * { pointer-events: auto; }
@keyframes wx-spin { to { transform: rotate(360deg); } }
#__wx_picker_overlay__ { position: fixed; inset: 0; z-index: 2000; background: rgba(0,0,0,0.45); display: flex; flex-direction: column; justify-content: flex-end; }
.wx-picker-sheet { background: #ffffff; color: #191919; border-radius: 14px 14px 0 0; overflow: hidden; padding-bottom: env(safe-area-inset-bottom, 12px); }
#__wx_picker_overlay__[data-wx-theme="dark"] .wx-picker-sheet { background: #1e1e1e; color: #f2f2f2; }
.wx-picker-header { display: flex; justify-content: space-between; align-items: center; padding: 10px 16px; border-bottom: 1px solid rgba(128,128,128,0.18); }
.wx-picker-btn { background: none; border: none; font-size: 16px; padding: 4px 8px; cursor: pointer; }
.wx-picker-cancel { color: #888; }
.wx-picker-confirm { color: #07c160; font-weight: 600; }
.wx-picker-body { max-height: 260px; overflow-y: auto; padding: 8px 0; }
.wx-picker-list { display: flex; flex-direction: column; }
.wx-picker-item { padding: 11px 16px; text-align: center; font-size: 16px; cursor: pointer; }
.wx-picker-item.selected { color: #07c160; font-weight: 600; background: rgba(7,193,96,0.08); }
.wx-picker-cols { display: flex; gap: 8px; padding: 12px 16px; }
.wx-picker-select { flex: 1; font-size: 16px; padding: 8px; border-radius: 8px; border: 1px solid rgba(128,128,128,0.3); background: transparent; color: inherit; }
.wx-picker-native-input { display: block; margin: 16px auto; font-size: 18px; padding: 8px 12px; border-radius: 8px; border: 1px solid rgba(128,128,128,0.3); background: transparent; color: inherit; }
.wx-fallback-page { padding: 16px; font-family: ui-monospace, Menlo, monospace; font-size: 13px; white-space: pre-wrap; color: #555; }
"#;

/// Build `window.__wxConfig` JSON embedding `app-config.json` + WeChat launch context.
pub fn build_wx_config_json(
    pkg: &MiniProgramPackage,
    launch: &MiniProgramLaunchContext,
) -> serde_json::Value {
    let entry = pkg.config.normalized_entry_page();
    let (resolved_route, merged_query) = launch.resolved_route_and_query_for_config(&pkg.config);
    let mut val = serde_json::to_value(&pkg.config).unwrap_or_else(|_| json!({}));
    if let Some(obj) = val.as_object_mut() {
        obj.insert("appId".to_string(), json!(pkg.app_id));
        obj.insert(
            "launchInfo".to_string(),
            json!({
                "appId": pkg.app_id,
                "username": launch.username,
                "resolvedRoute": resolved_route,
                "pagePath": launch.page_path,
                "query": merged_query,
                "scene": launch.scene,
                "shareTicket": launch.share_ticket,
                "version": launch.version,
                "versionType": launch.version_type,
                "title": launch.title,
                "sourceDisplayName": launch.source_display_name,
                "chatPeerId": launch.chat_peer_id,
                "referrerInfo": launch.referrer_info,
            }),
        );
        obj.insert(
            "accountInfo".to_string(),
            json!({
                "accountUsername": launch.account_username,
                "accountDisplayName": launch.account_display_name,
            }),
        );
        if let Some(theme_bytes) = pkg.get_file("/theme.json") {
            if let Ok(theme_json) = serde_json::from_slice::<serde_json::Value>(theme_bytes) {
                obj.insert("themeConfig".to_string(), theme_json);
            }
        }
    }
    val
}

pub(crate) fn is_extended_lib_provider(provider: &str) -> bool {
    matches!(provider, "wxfa43a4a7041a84de" | "wx0354ba48aadc0ab2")
}

fn extended_lib_enabled(val: &serde_json::Value) -> bool {
    match val {
        serde_json::Value::Bool(b) => *b,
        serde_json::Value::String(s) => !s.trim().is_empty() && s != "false",
        serde_json::Value::Object(_) => true,
        _ => false,
    }
}

pub fn collect_separated_plugins(pkg: &MiniProgramPackage) -> Vec<serde_json::Value> {
    let mut providers: Vec<String> = pkg
        .files
        .keys()
        .filter_map(|k| {
            let rest = k
                .strip_prefix("/__plugins__/")
                .or_else(|| k.strip_prefix("/__extended__/"))?;
            let provider = rest.split('/').next().filter(|s| !s.is_empty())?;
            Some(provider.to_string())
        })
        .collect();
    providers.sort();
    providers.dedup();

    let mut subpkg_by_provider: std::collections::BTreeMap<String, String> =
        std::collections::BTreeMap::new();
    if let Some(plugins_val) = pkg.config.plugins.as_object() {
        for item in plugins_val.values() {
            if let (Some(provider), Some(sp)) = (
                item.get("provider").and_then(|v| v.as_str()),
                item.get("subpackage").and_then(|v| v.as_str()),
            ) {
                let norm = format!("/{}", sp.trim().trim_matches('/'));
                if norm != "/" {
                    subpkg_by_provider.insert(provider.to_string(), format!("{norm}/"));
                }
            }
        }
    }
    let root_ext = pkg
        .config
        .extra
        .get("useExtendedLib")
        .and_then(|v| v.as_object());
    let root_weui = root_ext
        .and_then(|m| m.get("weui"))
        .is_some_and(extended_lib_enabled);
    let root_kbone = root_ext
        .and_then(|m| m.get("kbone"))
        .is_some_and(extended_lib_enabled);
    for sp in &pkg.config.sub_packages {
        let norm_root = format!("/{}", sp.root.trim().trim_matches('/'));
        if norm_root == "/" {
            continue;
        }
        if let Some(plugins_val) = sp.extra.get("plugins").and_then(|v| v.as_object()) {
            for item in plugins_val.values() {
                if let Some(provider) = item.get("provider").and_then(|v| v.as_str()) {
                    subpkg_by_provider.insert(provider.to_string(), format!("{norm_root}/"));
                }
            }
        }
        if let Some(ext) = sp.extra.get("useExtendedLib").and_then(|v| v.as_object()) {
            if !root_weui && ext.get("weui").is_some_and(extended_lib_enabled) {
                subpkg_by_provider
                    .entry("wxfa43a4a7041a84de".to_string())
                    .or_insert_with(|| format!("{norm_root}/"));
            }
            if !root_kbone && ext.get("kbone").is_some_and(extended_lib_enabled) {
                subpkg_by_provider
                    .entry("wx0354ba48aadc0ab2".to_string())
                    .or_insert_with(|| format!("{norm_root}/"));
            }
        }
    }

    providers
        .into_iter()
        .map(|provider| {
            let subpkg = subpkg_by_provider
                .get(&provider)
                .cloned()
                .unwrap_or_default();
            let prefix_path = if is_extended_lib_provider(&provider) {
                String::new()
            } else {
                format!("__plugins__/{provider}")
            };
            json!({
                "plugin_id": provider,
                "prefix_path": prefix_path,
                "subpackage": subpkg,
            })
        })
        .collect()
}

/// A compiled Mini Game can contain app-config.json and a root game.js
/// without game.json. It is not an empty WXML application. Never infer this
/// from a title, AppID, or missing page scripts, and prefer a real page app.
pub fn is_mini_game(pkg: &MiniProgramPackage) -> bool {
    if pkg.get_file("/game.js").is_none() {
        return false;
    }
    let page_entry = pkg
        .config
        .entry_page_path
        .as_deref()
        .is_some_and(|p| !matches!(p.trim_matches('/'), "" | "game.js"));
    if page_entry
        || !pkg.config.pages.is_empty()
        || !pkg.config.page.is_empty()
        || [
            "/app-service.js",
            "/appservice.app.js",
            "/page-frame.html",
            "/page-frame.js",
            "/webview.app.js",
        ]
        .iter()
        .any(|path| pkg.get_file(path).is_some_and(|v| !v.is_empty()))
    {
        return false;
    }
    true
}

fn mini_game_plan(
    pkg: &MiniProgramPackage,
    metadata: Option<&MiniProgramMetadata>,
) -> Option<serde_json::Value> {
    if !is_mini_game(pkg) {
        return None;
    }
    let entry = pkg.get_file("/game.js")?;
    let (domains, excluded) = crate::game_resources::plan(pkg);
    // Names only. Read code via the session-bound asset loader, never as
    // part of HTML or an inline configuration value.
    let modules: Vec<_> = pkg
        .files
        .iter()
        .filter(|(key, bytes)| {
            key.as_str() != "/game.js"
                && !excluded.iter().any(|prefix| key.starts_with(prefix))
                && key.ends_with(".js")
                && !key.starts_with("/__")
                && !bytes.is_empty()
        })
        .take(257)
        .map(|(key, bytes)| json!({ "path": key, "bytes": bytes.len(), "sha256": crate::game_plugins::sha256(bytes) }))
        .collect();
    let orientation = ["/app-config.json", "/game.json"]
        .iter()
        .filter_map(|p| pkg.get_file(p))
        .filter_map(|data| serde_json::from_slice::<serde_json::Value>(data).ok())
        .find_map(|cfg| match cfg["deviceOrientation"].as_str() {
            Some("landscape") => Some("landscape"),
            Some("portrait") => Some("portrait"),
            _ => None,
        })
        .unwrap_or("portrait");
    Some(json!({
        "entry": "/game.js",
        "bytes": entry.len(),
        "modules": modules,
        "orientation": orientation,
        "sha256": crate::game_plugins::sha256(entry),
        "dependencies":crate::game_plugins::plan(pkg,metadata),
        "domains": domains,
    }))
}

/// Build official __wxConfig JSON for the page runtime or a Mini Game.
pub fn build_official_wx_config_json(
    pkg: &MiniProgramPackage,
    launch: &MiniProgramLaunchContext,
    metadata: Option<&MiniProgramMetadata>,
) -> serde_json::Value {
    let mut val = pkg
        .get_file("/app-config.json")
        .and_then(|bytes| serde_json::from_slice::<serde_json::Value>(bytes).ok())
        .filter(|v| v.is_object())
        .unwrap_or_else(|| serde_json::to_value(&pkg.config).unwrap_or_else(|_| json!({})));

    let entry = pkg.config.normalized_entry_page();
    let (resolved_route, merged_query) = launch.resolved_route_and_query_for_config(&pkg.config);
    // A mixed archive can use a classic app-service and split view scripts.
    // Select the service entry by what is actually present, not a view filename.
    let nonempty = |path| pkg.get_file(path).is_some_and(|v| !v.is_empty());
    let is_lazy_load = (nonempty("/common.app.js") && nonempty("/appservice.app.js"))
        || (!nonempty("/app-service.js")
            && (pkg.config.lazy_code_loading.as_deref() == Some("requiredComponents")
                || (nonempty("/common.app.js") && nonempty("/webview.app.js"))));
    let env_version = match launch.version_type {
        1 => "develop",
        2 => "trial",
        _ => "release",
    };
    let app_version = metadata
        .map(|m| m.app_version)
        .filter(|&v| v > 0)
        .or(launch.version)
        .unwrap_or(0);
    let nickname = metadata
        .map(|m| m.nickname.as_str())
        .filter(|s| !s.is_empty())
        .or(launch.title.as_deref())
        .or(launch.source_display_name.as_deref())
        .unwrap_or("微信小程序");
    let icon_url = metadata
        .map(|m| m.icon_url.as_str())
        .filter(|s| !s.is_empty())
        .or(launch.icon_url.as_deref())
        .unwrap_or("");
    let separated_plugins = collect_separated_plugins(pkg);

    if let Some(obj) = val.as_object_mut() {
        let entry_html = if entry.ends_with(".html") {
            entry.clone()
        } else {
            format!("{entry}.html")
        };
        obj.entry("entryPagePath".to_string())
            .or_insert_with(|| json!(entry_html));

        let top_window = obj.get("window").cloned().unwrap_or_else(|| json!({}));
        if !obj.contains_key("global") {
            obj.insert("global".to_string(), json!({ "window": top_window }));
        } else if let Some(global_obj) = obj.get_mut("global").and_then(|v| v.as_object_mut()) {
            if !global_obj.contains_key("window") {
                global_obj.insert("window".to_string(), top_window);
            }
        }

        obj.insert("appId".to_string(), json!(pkg.app_id));
        obj.insert("SDKVersion".to_string(), json!(PUBLIC_LIB_VERSION));
        obj.insert("envVersion".to_string(), json!(env_version));
        obj.insert("isIsolateContext".to_string(), json!(true));
        obj.insert("isLazyLoad".to_string(), json!(is_lazy_load));
        obj.insert("nativeBufferEnabled".to_string(), json!(false));
        // This host runs WAWebview, not the native Skyline engine. Keep the
        // manifest preference in the plan and consistently select a web view
        // in page-level overrides when the archive supplies fallback scripts.
        obj.insert("renderer".to_string(), json!("webview"));
        for key in ["window", "global"] {
            if let Some(item) = obj.get_mut(key) {
                force_webview_renderer(item);
                if let Some(window) = item.get_mut("window") {
                    force_webview_renderer(window);
                }
            }
        }
        let pages = obj.entry("page".to_string()).or_insert_with(|| json!({}));
        if let Some(pages) = pages.as_object_mut() {
            for (name, page) in &pkg.config.page {
                pages.entry(name.clone()).or_insert_with(|| json!(page));
            }
            normalize_webview_renderer_in_page_configs(pages);
        }
        obj.insert("preload".to_string(), json!(false));
        obj.insert("debug".to_string(), json!(false));
        obj.insert("expt".to_string(), json!({}));
        obj.insert(
            "host".to_string(),
            json!({
                "env": "WeChat",
                "appId": "",
                "version": 402670880
            }),
        );
        obj.insert(
            "accountInfo".to_string(),
            json!({
                "appId": pkg.app_id,
                "nickname": nickname,
                "icon": icon_url,
                "appVersion": app_version,
                "envVersion": env_version,
                "accountUsername": launch.account_username,
                "accountDisplayName": launch.account_display_name,
            }),
        );
        obj.insert(
            "appLaunchInfo".to_string(),
            json!({
                "path": resolved_route,
                "query": merged_query,
                "scene": launch.scene,
                "shareTicket": launch.share_ticket,
                "referrerInfo": launch.referrer_info,
                "appversion": app_version,
            }),
        );
        obj.insert("separatedPlugins".to_string(), json!(separated_plugins));
        obj.remove("__ltMiniGame");
        if let Some(plan) = mini_game_plan(pkg, metadata) {
            if pkg.get_file("/app-config.json").is_none()
                && pkg.config.navigate_to_mini_program_app_id_list.is_empty()
            {
                if let Some(game) = pkg.get_file("/game.json").filter(|b| b.len() <= 256 * 1024)
                    .and_then(|b| serde_json::from_slice::<serde_json::Value>(b).ok())
                {
                    if let Some(ids) = game["navigateToMiniProgramAppIdList"].as_array() {
                        obj.insert("navigateToMiniProgramAppIdList".to_string(), json!(ids));
                    }
                }
            }
            obj.insert("__ltMiniGame".to_string(), plan);
        }
        if let Some(theme_bytes) = pkg.get_file("/theme.json") {
            if let Ok(theme_json) = serde_json::from_slice::<serde_json::Value>(theme_bytes) {
                obj.insert("themeConfig".to_string(), theme_json);
            }
        }
    }
    val
}

fn force_webview_renderer(entry: &mut serde_json::Value) {
    if let Some(renderer) = entry.get_mut("renderer") {
        if renderer == "skyline" || renderer.get("default").is_some_and(|r| r == "skyline") {
            *renderer = json!("webview");
        }
    }
}

/// Rewrite Skyline renderer preferences to `"webview"` in merged `pageConfigs`.
pub fn normalize_webview_renderer_in_page_configs(
    pages: &mut serde_json::Map<String, serde_json::Value>,
) {
    for page in pages.values_mut() {
        force_webview_renderer(page);
        if let Some(window) = page.get_mut("window") {
            force_webview_renderer(window);
        }
    }
}

/// Plan the ordered View-layer scripts for a specific route matching official `WAPCAdapter` rules.
pub fn collect_dual_page_scripts(pkg: &MiniProgramPackage, raw_route: &str) -> serde_json::Value {
    let route = normalize_route(raw_route);
    let mut matched_root: Option<String> = None;
    let mut matched_independent = false;
    for sp in &pkg.config.sub_packages {
        let sp_root = sp.root.trim().trim_matches('/');
        if sp_root.is_empty() {
            continue;
        }
        if route == sp_root || route.starts_with(&format!("{sp_root}/")) {
            let should_replace = matched_root
                .as_ref()
                .is_none_or(|cur| sp_root.len() > cur.len());
            if should_replace {
                matched_root = Some(sp_root.to_string());
                matched_independent = sp.independent.unwrap_or(false);
            }
        }
    }

    let mut pkg_roots: Vec<String> = Vec::new();
    if let Some(ref root) = matched_root {
        if !matched_independent {
            pkg_roots.push("/".to_string());
        }
        pkg_roots.push(format!("/{root}/"));
    } else {
        pkg_roots.push("/".to_string());
    }

    let has_non_empty = |path: &str| pkg.get_file(path).is_some_and(|b| !b.is_empty());
    let has_inline = |path: &str| {
        pkg.get_file(path)
            .and_then(|b| std::str::from_utf8(b).ok())
            .is_some_and(|html| !extract_html_scripts(html).is_empty())
    };
    let mut scripts: Vec<String> = Vec::new();
    let push_unique = |list: &mut Vec<String>, item: String| {
        if !list.contains(&item) {
            list.push(item);
        }
    };
    let mut is_lazy = false;
    // Resolve every package independently. Mixed classic/split archives are
    // common, and an independent subpackage must never import a main template.
    for p in &pkg_roots {
        let common = format!("{p}common.app.js");
        let view = format!("{p}webview.app.js");
        let html = format!("{p}page-frame.html");
        let style = format!("{p}app-wxss.js");
        let frame = ["page-frame.js", "pageframe.js"]
            .map(|name| format!("{p}{name}"))
            .into_iter()
            .find(|path| has_non_empty(path));
        let split = has_non_empty(&view);
        let uses_common = has_non_empty(&common);
        let has_frame = frame.is_some();
        let frame_is_stub = frame
            .as_deref()
            .and_then(|path| pkg.get_file(path))
            .is_some_and(|b| b.len() < 256);
        if !split || !uses_common {
            if let Some(path) = frame {
                push_unique(&mut scripts, path);
                if frame_is_stub && !has_non_empty(&style) && has_inline(&html) {
                    push_unique(&mut scripts, format!("/__dual__/html_script{html}"));
                }
            } else if has_inline(&html) {
                push_unique(&mut scripts, format!("/__dual__/html_script{html}"));
            }
        } else if !has_non_empty(&style) && has_inline(&html) {
            push_unique(&mut scripts, format!("/__dual__/html_script{html}"));
        }
        if has_non_empty(&style) {
            push_unique(&mut scripts, style);
        }
        if split && (uses_common || !has_frame) {
            if uses_common {
                push_unique(&mut scripts, common);
                is_lazy = true;
            }
            push_unique(&mut scripts, view);
            // Standalone view chunks have no lazy loader to request them.
            if !uses_common {
                let prefix = format!("{p}chunk_");
                for (key, data) in &pkg.files {
                    if !data.is_empty()
                        && key.starts_with(&prefix)
                        && key.ends_with(".webview.js")
                        && !key[prefix.len()..].contains('/')
                    {
                        push_unique(&mut scripts, key.clone());
                    }
                }
            }
        }
    }
    // An HTML shell with no inline view code must not mask a real view script.
    if !route.is_empty() {
        let html = format!("/{route}.html");
        let view = format!("/{route}.webview.js");
        if has_inline(&html) {
            push_unique(&mut scripts, format!("/__dual__/html_script{html}"));
        } else if has_non_empty(&view) {
            push_unique(&mut scripts, view);
        }
    }

    let mut plugin_entries: Vec<(String, String)> = pkg
        .files
        .keys()
        .filter_map(|k| {
            let (tag, rest) = k
                .strip_prefix("/__plugins__/")
                .map(|r| ("/__plugins__/", r))
                .or_else(|| k.strip_prefix("/__extended__/").map(|r| ("/__extended__/", r)))?;
            let provider = rest.split('/').next().filter(|s| !s.is_empty())?;
            Some((provider.to_string(), format!("{tag}{provider}")))
        })
        .collect();
    plugin_entries.sort();
    plugin_entries.dedup();
    let mut extended_view_scripts: Vec<String> = Vec::new();
    let mut ordinary_plugin_view_scripts: Vec<String> = Vec::new();
    for (provider, prefix) in plugin_entries {
        let target_list = if is_extended_lib_provider(&provider) {
            &mut extended_view_scripts
        } else {
            &mut ordinary_plugin_view_scripts
        };
        for name in ["app-wxss.js", "page-frame.js", "pageframe.js"] {
            let p = format!("{prefix}/{name}");
            if has_non_empty(&p) {
                push_unique(target_list, p);
            }
        }
        let pf_html = format!("{prefix}/page-frame.html");
        if has_inline(&pf_html) {
            push_unique(target_list, format!("/__dual__/html_script{pf_html}"));
        }
        let wv = format!("{prefix}/webview.app.js");
        if has_non_empty(&wv) {
            let common = format!("{prefix}/common.app.js");
            if has_non_empty(&common) {
                push_unique(target_list, common);
            }
            push_unique(target_list, wv);
        }
    }
    if !extended_view_scripts.is_empty() {
        extended_view_scripts.extend(scripts);
        scripts = extended_view_scripts;
    }
    for item in ordinary_plugin_view_scripts {
        push_unique(&mut scripts, item);
    }

    let page = pkg
        .config
        .page
        .get(&format!("{route}.html"))
        .or_else(|| pkg.config.page.get(&route));
    let global = pkg.config.global.as_ref();
    let requested_renderer = [
        page.and_then(|p| p.extra.get("renderer")),
        page.and_then(|p| p.window.as_ref()?.extra.get("renderer")),
        pkg.config.renderer.as_ref(),
        global.and_then(|g| g.extra.get("renderer")),
        global.and_then(|g| g.window.as_ref()?.extra.get("renderer")),
        pkg.config
            .window
            .as_ref()
            .and_then(|w| w.extra.get("renderer")),
    ]
    .into_iter()
    .flatten()
    .find_map(|r| r.as_str().or_else(|| r.get("default")?.as_str()))
    .unwrap_or("webview");
    json!({
        "route": route,
        "requestedRenderer": requested_renderer,
        "isLazy": is_lazy,
        "subpackageRoot": matched_root.map(|r| format!("/{r}/")).unwrap_or_default(),
        "scripts": scripts,
    })
}

/// Cross-platform browser dual-iframe runner serving official `publicLib` over loopback HTTP.
pub fn build_dual_web_harness_html(
    pkg: &MiniProgramPackage,
    launch: &MiniProgramLaunchContext,
    metadata: Option<&MiniProgramMetadata>,
) -> String {
    let wx_config = build_official_wx_config_json(pkg, launch, metadata);
    let wx_config_str = serde_json::to_string(&wx_config).unwrap_or_else(|_| "{}".to_string());
    let title = html_escape(launch.title.as_deref().unwrap_or("微信小程序"));
    let app_id = html_escape(&pkg.app_id);
    format!(
        r#"<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover">
<title>{title}</title>
<style>
html,body{{margin:0;padding:0;width:100%;height:100%;overflow:hidden;font-family:-apple-system,BlinkMacSystemFont,sans-serif;display:flex;flex-direction:column;background:#fff;color:#111;}}
#nav{{height:44px;display:flex;align-items:center;padding:0 12px;border-bottom:1px solid rgba(0,0,0,.08);gap:8px;flex-shrink:0;}}
#nav.hidden{{display:none;}}
#nav-back{{border:0;background:transparent;font-size:18px;cursor:pointer;display:none;padding:4px 8px;}}
#nav-title{{font-size:16px;font-weight:600;flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}}
#stage{{position:relative;flex:1;width:100%;overflow:hidden;}}
#svc{{display:none;}}
.view-frame{{position:absolute;inset:0;width:100%;height:100%;border:0;background:#fff;display:none;}}
.view-frame.active{{display:block;}}
#webview-overlay{{position:absolute;inset:0;width:100%;height:100%;border:0;display:none;z-index:20;background:#fff;}}
#tabbar{{height:48px;display:none;border-top:1px solid rgba(0,0,0,.08);align-items:center;justify-content:space-around;flex-shrink:0;background:#fff;}}
</style>
</head>
<body>
<div id="nav"><button id="nav-back">‹</button><div id="nav-title">{title}</div></div>
<div id="stage"><iframe id="svc"></iframe><iframe id="webview-overlay"></iframe></div>
<div id="tabbar"></div>
<script>
(function(){{
  var wxCfg = {wx_config_str};
  var appId = '{app_id}';
  var svcFrame = document.getElementById('svc');
  var stage = document.getElementById('stage');
  var navEl = document.getElementById('nav');
  var navBackEl = document.getElementById('nav-back');
  var navTitleEl = document.getElementById('nav-title');
  var tabBarEl = document.getElementById('tabbar');
  var webOverlay = document.getElementById('webview-overlay');
  var pageStack = [];
  var tabPages = {{}};
  var nextWvId = 1;
  var routeTail = Promise.resolve();
  var themeVars = {{}};

  function normRoute(u){{
    var b = String(u || '').split('?')[0].trim();
    if (b.indexOf('./') === 0) b = b.slice(2);
    if (b.indexOf('/') === 0) b = b.slice(1);
    if (b.slice(-5) === '.html') b = b.slice(0, -5);
    return b;
  }}

  function resolveTheme(val){{
    if (typeof val !== 'string' || val.indexOf('@') !== 0) return val;
    var dark = window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches && wxCfg.darkmode;
    var mode = dark ? 'dark' : 'light';
    var k = val.slice(1);
    return (themeVars[mode] && themeVars[mode][k]) || (themeVars.light && themeVars.light[k]) || val;
  }}

  function kvKey(sid, k){{ return 'wxkv:' + appId + ':' + (sid || 0) + ':' + k; }}

  function fetchTextSync(url){{
    var xhr = new XMLHttpRequest();
    xhr.open('GET', url, false);
    xhr.send(null);
    return (xhr.status >= 200 && xhr.status < 300) ? xhr.responseText : null;
  }}

  async function callBridge(method, params){{
    try {{
      var res = await fetch('/__bridge__', {{
        method: 'POST',
        headers: {{ 'Content-Type': 'application/json' }},
        body: JSON.stringify({{ method: method, params: params || {{}} }})
      }});
      if (res.ok) return await res.json();
    }} catch (_) {{}}
    return {{ ok: false, result: {{ errMsg: method + ':fail bridge unavailable' }} }};
  }}

  function enqueueRoute(fn){{
    routeTail = routeTail.then(fn, fn);
    return routeTail;
  }}

  function updateNavAndTabUI(route){{
    var win = ((wxCfg.page && (wxCfg.page[route + '.html'] || wxCfg.page[route])) || {{}}).window || (wxCfg.global && wxCfg.global.window) || {{}};
    navTitleEl.textContent = win.navigationBarTitleText || '{title}';
    var bg = resolveTheme(win.navigationBarBackgroundColor || '#ffffff');
    navEl.style.backgroundColor = bg;
    var fg = resolveTheme(win.navigationBarTextStyle || 'black') === 'white' ? '#ffffff' : '#111111';
    navEl.style.color = fg;
    navBackEl.style.color = fg;
    navEl.classList.toggle('hidden', (win.navigationStyle || '').toLowerCase() === 'custom');
    navBackEl.style.display = pageStack.length > 1 ? 'inline-block' : 'none';
    var tb = wxCfg.tabBar;
    var isTab = !!(tb && Array.isArray(tb.list) && tb.list.some(function(i){{ return normRoute(i.pagePath) === route; }}));
    tabBarEl.style.display = (isTab && !tb.custom) ? 'flex' : 'none';
  }}

  function createViewPage(route, rawPath, isFirstPage){{
    return new Promise(function(resolve){{
      var wvId = nextWvId++;
      var iframe = document.createElement('iframe');
      iframe.className = 'view-frame';
      iframe.src = '/__publiclib__/WAPageFrame.html';
      stage.appendChild(iframe);
      var page = {{ id: wvId, route: route, rawPath: rawPath, iframe: iframe, loaded: false, pending: [] }};
      iframe.addEventListener('load', async function(){{
        var vw = iframe.contentWindow;
        var cfg = Object.assign({{}}, wxCfg, {{ platform: 'mac', isFirstPage: !!isFirstPage, path: route + '.html', preload: false, isReady: true, nativeBufferEnabled: false }});
        vw.__wxConfig = cfg;
        vw.__deviceInfo__ = {{ pixelRatio: window.devicePixelRatio || 2, width: stage.clientWidth || window.innerWidth, height: stage.clientHeight || window.innerHeight }};
        vw.WeixinJSCore = {{
          invokeHandler: function(ev, p, cb){{ handleInvoke(ev, p, cb, wvId, vw); }},
          publishHandler: function(ev, p){{ publishToService(ev, p, wvId); }}
        }};
        var libCode = fetchTextSync('/__publiclib__/WAWebview.js');
        if (libCode) vw.eval(libCode);
        if (vw.WeixinJSBridge && vw.WeixinJSBridge.subscribeHandler) {{
          vw.WeixinJSBridge.subscribeHandler('onWxConfigReady', {{}}, wvId);
        }}
        var planText = fetchTextSync('/__dual__/page_scripts.json?path=' + encodeURIComponent(route));
        var plan = planText ? JSON.parse(planText) : {{ scripts: [] }};
        for (var i = 0; i < (plan.scripts || []).length; i++) {{
          var sc = fetchTextSync(plan.scripts[i]);
          if (sc) vw.eval(sc);
        }}
        page.loaded = true;
        page.pending.forEach(function(it){{
          vw.WeixinJSBridge && vw.WeixinJSBridge.subscribeHandler(it.ev, it.params, wvId);
        }});
        page.pending = [];
        resolve(page);
      }}, {{ once: true }});
    }});
  }}

  function publishToView(ev, paramsStr, idsStr){{
    var params = {{}};
    try {{ params = JSON.parse(paramsStr || '{{}}'); }} catch (_) {{}}
    var ids = [];
    try {{ ids = JSON.parse(idsStr || '[]'); }} catch (_) {{}}
    var targets = ids.length ? pageStack.filter(function(p){{ return ids.indexOf(p.id) >= 0; }}) : pageStack;
    targets.forEach(function(p){{
      if (!p.loaded) {{ p.pending.push({{ ev: ev, params: params }}); return; }}
      var vw = p.iframe.contentWindow;
      vw && vw.WeixinJSBridge && vw.WeixinJSBridge.subscribeHandler(ev, params, p.id);
    }});
  }}

  function publishToService(ev, paramsStr, wvId){{
    var sw = svcFrame.contentWindow;
    var params = {{}};
    try {{ params = JSON.parse(paramsStr || '{{}}'); }} catch (_) {{}}
    sw && sw.WeixinJSBridge && sw.WeixinJSBridge.subscribeHandler(ev, params, wvId);
  }}

  function showPage(page){{
    pageStack.forEach(function(p){{ p.iframe.classList.toggle('active', p === page); }});
    updateNavAndTabUI(page.route);
  }}

  async function openRoute(openType, rawUrl, isFirst){{
    var route = normRoute(rawUrl);
    var page = await createViewPage(route, rawUrl, isFirst);
    if (openType === 'redirectTo' && pageStack.length) {{
      var old = pageStack.pop();
      old.iframe.remove();
    }} else if (openType === 'reLaunch') {{
      pageStack.forEach(function(p){{ p.iframe.remove(); }});
      pageStack = [];
    }}
    pageStack.push(page);
    showPage(page);
    var routeData = {{ path: route + '.html', rawPath: rawUrl, query: {{}}, openType: openType, webviewId: page.id, notFound: false }};
    publishToService('onAppRoute', JSON.stringify(routeData), page.id);
    publishToService('onAppRouteDone', JSON.stringify(routeData), page.id);
  }}

  function replyCb(targetWin, cbId, resObj){{
    if (!cbId || !targetWin || !targetWin.WeixinJSBridge) return;
    targetWin.WeixinJSBridge.invokeCallbackHandler(cbId, resObj);
  }}

  function handleInvoke(ev, paramsStr, cbId, wvId, targetWin){{
    var p = {{}};
    try {{ p = typeof paramsStr === 'string' ? JSON.parse(paramsStr || '{{}}') : (paramsStr || {{}}); }} catch (_) {{}}
    if (ev === 'getSystemInfo' || ev === 'getSystemInfoSync' || ev === 'getWindowInfo' || ev === 'getDeviceInfo' || ev === 'getAppBaseInfo') {{
      return JSON.stringify({{ errMsg: ev + ':ok', platform: 'devtools', brand: 'Desktop', model: 'Web', pixelRatio: window.devicePixelRatio || 2, windowWidth: stage.clientWidth || window.innerWidth, windowHeight: stage.clientHeight || window.innerHeight, screenWidth: window.innerWidth, screenHeight: window.innerHeight, statusBarHeight: 0, SDKVersion: '3.17.5' }});
    }}
    if (ev === 'getStorage' || ev === 'getStorageSync') {{
      var raw = localStorage.getItem(kvKey(p.storageId, p.key));
      if (!raw) return JSON.stringify({{ errMsg: ev + ':fail data not found' }});
      return JSON.stringify(Object.assign({{ errMsg: ev + ':ok' }}, JSON.parse(raw)));
    }}
    if (ev === 'setStorage' || ev === 'setStorageSync') {{
      localStorage.setItem(kvKey(p.storageId, p.key), JSON.stringify({{ data: p.data, dataType: p.dataType || typeof p.data }}));
      return JSON.stringify({{ errMsg: ev + ':ok' }});
    }}
    if (ev === 'removeStorage' || ev === 'removeStorageSync') {{
      localStorage.removeItem(kvKey(p.storageId, p.key));
      return JSON.stringify({{ errMsg: ev + ':ok' }});
    }}
    if (ev === 'clearStorage' || ev === 'clearStorageSync') {{
      localStorage.clear();
      return JSON.stringify({{ errMsg: ev + ':ok' }});
    }}
    if (ev === 'navigateTo' || ev === 'redirectTo' || ev === 'reLaunch' || ev === 'switchTab') {{
      enqueueRoute(function(){{ return openRoute(ev, p.url || '', false); }}).then(function(){{
        replyCb(targetWin, cbId, {{ errMsg: ev + ':ok' }});
      }});
      return;
    }}
    if (ev === 'navigateBack') {{
      enqueueRoute(async function(){{
        var delta = Math.min(Math.max(1, p.delta || 1), Math.max(0, pageStack.length - 1));
        for (var i = 0; i < delta; i++) {{ pageStack.pop().iframe.remove(); }}
        if (pageStack.length) showPage(pageStack[pageStack.length - 1]);
      }}).then(function(){{
        replyCb(targetWin, cbId, {{ errMsg: 'navigateBack:ok' }});
      }});
      return;
    }}
    if (ev === 'insertHTMLWebView' || ev === 'updateHTMLWebView') {{
      if (p.src) {{ webOverlay.src = p.src; webOverlay.style.display = 'block'; }}
      replyCb(targetWin, cbId, {{ errMsg: ev + ':ok', webviewId: p.htmlId || 1 }});
      return;
    }}
    if (ev === 'removeHTMLWebView') {{
      webOverlay.style.display = 'none'; webOverlay.src = 'about:blank';
      replyCb(targetWin, cbId, {{ errMsg: 'removeHTMLWebView:ok' }});
      return;
    }}
    if (ev === 'setNavigationBarTitle' && p.title) {{ navTitleEl.textContent = p.title; replyCb(targetWin, cbId, {{ errMsg: ev + ':ok' }}); return; }}
    if (ev === 'login' || ev === 'refreshSession' || ev === 'checkSession' || ev === 'getSetting' || ev === 'operateWXData' || ev === 'loadSubPackage' || ev === 'verifyPlugin' || ev === 'batchGetContact' || ev === 'checkUpdate' || ev === 'loadPlugin') {{
      callBridge(ev, p).then(function(res){{ replyCb(targetWin, cbId, res.result || {{ errMsg: ev + ':ok' }}); }});
      return;
    }}
    replyCb(targetWin, cbId, {{ errMsg: ev + ':ok' }});
  }}

  navBackEl.addEventListener('click', function(){{
    enqueueRoute(async function(){{
      if (pageStack.length > 1) {{
        pageStack.pop().iframe.remove();
        showPage(pageStack[pageStack.length - 1]);
      }}
    }});
  }});

  if (wxCfg.darkmode) {{
    var tTxt = fetchTextSync('/' + (wxCfg.themeLocation || 'theme.json'));
    if (tTxt) {{ try {{ themeVars = JSON.parse(tTxt); }} catch (_) {{}} }}
  }}
  if (wxCfg.tabBar && Array.isArray(wxCfg.tabBar.list)) {{
    wxCfg.tabBar.list.forEach(function(item){{
      var btn = document.createElement('button');
      btn.textContent = item.text || '';
      btn.style.cssText = 'border:0;background:transparent;font-size:12px;cursor:pointer;flex:1;height:100%;';
      btn.addEventListener('click', function(){{ enqueueRoute(function(){{ return openRoute('switchTab', item.pagePath, false); }}); }});
      tabBarEl.appendChild(btn);
    }});
  }}

  svcFrame.src = 'about:blank';
  svcFrame.addEventListener('load', function(){{
    var sw = svcFrame.contentWindow;
    sw.__wxConfig = Object.assign({{}}, wxCfg);
    sw.WeixinJSCore = {{
      invokeHandler: function(ev, p, cb){{ return handleInvoke(ev, p, cb, 0, sw); }},
      publishHandler: function(ev, p, ids){{ publishToView(ev, p, ids); }}
    }};
    var svcCode = fetchTextSync('/__publiclib__/WAServiceMainContext.js');
    if (svcCode) sw.eval(svcCode);
    var entry = (wxCfg.appLaunchInfo && wxCfg.appLaunchInfo.path) || wxCfg.entryPagePath || 'pages/index/index';
    enqueueRoute(function(){{ return openRoute('appLaunch', entry, true); }});
  }}, {{ once: true }});
}})();
</script>
</body>
</html>"#
    )
}

/// Extract inline `<script>...</script>` bodies from an HTML document (e.g. `page-frame.html`).
pub fn extract_html_scripts(html: &str) -> String {
    let lower = html.to_ascii_lowercase();
    let mut scripts = Vec::new();
    let mut pos = 0usize;
    while let Some(rel_start) = lower[pos..].find("<script") {
        let tag_start = pos + rel_start;
        let Some(rel_gt) = html[tag_start..].find('>') else {
            break;
        };
        let open_end = tag_start + rel_gt + 1;
        let open_tag_lower = &lower[tag_start..open_end];
        let Some(rel_close) = lower[open_end..].find("</script>") else {
            break;
        };
        let body_end = open_end + rel_close;
        if !open_tag_lower.contains("src=") {
            let body = html[open_end..body_end].trim();
            if !body.is_empty() {
                scripts.push(body);
            }
        }
        pos = body_end + "</script>".len();
    }
    scripts.join(";\n")
}

/// Discover all template/WXSS (view-layer) and app-service (logic-layer) scripts separately.
pub fn collect_boot_script_groups(pkg: &MiniProgramPackage) -> (Vec<String>, Vec<String>) {
    let mut view_scripts = Vec::new();
    let mut service_scripts = Vec::new();
    let push_unique = |list: &mut Vec<String>, s: String| {
        if !list.contains(&s) {
            list.push(s);
        }
    };
    let has_non_empty = |path: &str| pkg.get_file(path).is_some_and(|b| !b.is_empty());

    // 1. Main template / WXSS scripts
    let has_main_wxss = has_non_empty("/app-wxss.js");
    let has_main_pf = has_non_empty("/page-frame.js");
    if has_main_wxss {
        push_unique(&mut view_scripts, "./app-wxss.js".to_string());
    }
    if has_main_pf {
        push_unique(&mut view_scripts, "./page-frame.js".to_string());
    }
    if !has_main_wxss && !has_main_pf && has_non_empty("/page-frame.html") {
        push_unique(&mut view_scripts, "./__page_frame__.js".to_string());
    } else if !has_main_wxss && !has_main_pf && has_non_empty("/webview.app.js") {
        push_unique(&mut view_scripts, "./webview.app.js".to_string());
        let mut chunks: Vec<String> = pkg
            .files
            .iter()
            .filter(|(k, v)| {
                !v.is_empty()
                    && k.starts_with("/chunk_")
                    && k.ends_with(".webview.js")
                    && !k[1..].contains('/')
            })
            .map(|(k, _)| format!(".{k}"))
            .collect();
        chunks.sort();
        for c in chunks {
            push_unique(&mut view_scripts, c);
        }
    }

    // 2. Plugin template / WXSS scripts (`/__plugins__/<provider>/...` or `/__extended__/<provider>/...`)
    let mut plugin_prefixes: Vec<String> = pkg
        .files
        .keys()
        .filter_map(|k| {
            let (tag, rest) = k
                .strip_prefix("/__plugins__/")
                .map(|r| ("/__plugins__/", r))
                .or_else(|| k.strip_prefix("/__extended__/").map(|r| ("/__extended__/", r)))?;
            let provider = rest.split('/').next().filter(|s| !s.is_empty())?;
            Some(format!("{tag}{provider}"))
        })
        .collect();
    plugin_prefixes.sort();
    plugin_prefixes.dedup();

    for prefix in &plugin_prefixes {
        let mut has_view = false;
        for name in ["app-wxss.js", "page-frame.js", "pageframe.js"] {
            let p = format!("{prefix}/{name}");
            if has_non_empty(&p) {
                push_unique(&mut view_scripts, format!(".{p}"));
                has_view = true;
            }
        }
        if !has_view && has_non_empty(&format!("{prefix}/page-frame.html")) {
            push_unique(
                &mut view_scripts,
                format!("./__html_scripts__{prefix}/page-frame.html.js"),
            );
        } else if !has_view && has_non_empty(&format!("{prefix}/webview.app.js")) {
            push_unique(&mut view_scripts, format!(".{prefix}/webview.app.js"));
            let mut chunks: Vec<String> = pkg
                .files
                .iter()
                .filter(|(k, v)| {
                    !v.is_empty()
                        && k.starts_with(&format!("{prefix}/chunk_"))
                        && k.ends_with(".webview.js")
                })
                .map(|(k, _)| format!(".{k}"))
                .collect();
            chunks.sort();
            for c in chunks {
                push_unique(&mut view_scripts, c);
            }
        }
    }

    // 3. Subpackage template / WXSS scripts
    let mut sub_tpl: Vec<String> = pkg
        .files
        .iter()
        .filter(|(k, v)| {
            !v.is_empty()
                && !k.starts_with("/__plugins__/")
                && k[1..].contains('/')
                && (k.ends_with("/app-wxss.js") || k.ends_with("/page-frame.js"))
        })
        .map(|(k, _)| format!(".{k}"))
        .collect();
    sub_tpl.sort();
    for s in sub_tpl {
        push_unique(&mut view_scripts, s);
    }

    let mut sub_html_pf: Vec<String> = pkg
        .files
        .iter()
        .filter(|(k, v)| {
            if v.is_empty()
                || k.starts_with("/__plugins__/")
                || !k[1..].contains('/')
                || !k.ends_with("/page-frame.html")
            {
                return false;
            }
            let prefix = &k[..k.len() - "/page-frame.html".len()];
            !has_non_empty(&format!("{prefix}/page-frame.js"))
                && !has_non_empty(&format!("{prefix}/app-wxss.js"))
        })
        .map(|(k, _)| format!("./__html_scripts__{k}.js"))
        .collect();
    sub_html_pf.sort();
    for s in sub_html_pf {
        push_unique(&mut view_scripts, s);
    }

    let mut sub_lazy_view_prefixes: Vec<String> = pkg
        .files
        .iter()
        .filter(|(k, v)| {
            if v.is_empty()
                || k.starts_with("/__plugins__/")
                || !k[1..].contains('/')
                || !k.ends_with("/webview.app.js")
            {
                return false;
            }
            let prefix = &k[..k.len() - "/webview.app.js".len()];
            !has_non_empty(&format!("{prefix}/app-wxss.js"))
                && !has_non_empty(&format!("{prefix}/page-frame.js"))
                && !has_non_empty(&format!("{prefix}/pageframe.js"))
                && !has_non_empty(&format!("{prefix}/page-frame.html"))
        })
        .map(|(k, _)| k[..k.len() - "/webview.app.js".len()].to_string())
        .collect();
    sub_lazy_view_prefixes.sort();
    for prefix in sub_lazy_view_prefixes {
        push_unique(&mut view_scripts, format!(".{prefix}/webview.app.js"));
        let mut chunks: Vec<String> = pkg
            .files
            .iter()
            .filter(|(k, v)| {
                !v.is_empty()
                    && k.starts_with(&format!("{prefix}/chunk_"))
                    && k.ends_with(".webview.js")
            })
            .map(|(k, _)| format!(".{k}"))
            .collect();
        chunks.sort();
        for c in chunks {
            push_unique(&mut view_scripts, c);
        }
    }

    // 4. Plugin service scripts (must load before main app-service.js calls requirePlugin)
    for prefix in &plugin_prefixes {
        let mut has_svc = false;
        for name in ["app-service.js", "appservice.js"] {
            let p = format!("{prefix}/{name}");
            if has_non_empty(&p) {
                push_unique(&mut service_scripts, format!(".{p}"));
                has_svc = true;
            }
        }
        if !has_svc {
            if has_non_empty(&format!("{prefix}/common.app.js")) {
                push_unique(&mut service_scripts, format!(".{prefix}/common.app.js"));
            }
            if has_non_empty(&format!("{prefix}/appservice.app.js")) {
                push_unique(&mut service_scripts, format!(".{prefix}/appservice.app.js"));
            }
            let mut chunks: Vec<String> = pkg
                .files
                .iter()
                .filter(|(k, v)| {
                    !v.is_empty()
                        && k.starts_with(&format!("{prefix}/chunk_"))
                        && k.ends_with(".appservice.js")
                })
                .map(|(k, _)| format!(".{k}"))
                .collect();
            chunks.sort();
            for c in chunks {
                push_unique(&mut service_scripts, c);
            }
        }
    }

    // 5. Main service / logic scripts
    if has_non_empty("/app-service.js") {
        push_unique(&mut service_scripts, "./app-service.js".to_string());
    } else {
        if has_non_empty("/common.app.js") {
            push_unique(&mut service_scripts, "./common.app.js".to_string());
        }
        if has_non_empty("/appservice.app.js") {
            push_unique(&mut service_scripts, "./appservice.app.js".to_string());
        }
        let mut svc_chunks: Vec<String> = pkg
            .files
            .iter()
            .filter(|(k, v)| {
                !v.is_empty()
                    && k.starts_with("/chunk_")
                    && k.ends_with(".appservice.js")
                    && !k[1..].contains('/')
            })
            .map(|(k, _)| format!(".{k}"))
            .collect();
        svc_chunks.sort();
        for c in svc_chunks {
            push_unique(&mut service_scripts, c);
        }
    }

    // 6. Subpackage service / logic scripts
    let mut sub_svc: Vec<String> = pkg
        .files
        .iter()
        .filter(|(k, v)| {
            !v.is_empty()
                && !k.starts_with("/__plugins__/")
                && k[1..].contains('/')
                && k.ends_with("/app-service.js")
        })
        .map(|(k, _)| format!(".{k}"))
        .collect();
    sub_svc.sort();
    for s in sub_svc {
        push_unique(&mut service_scripts, s);
    }

    let mut sub_lazy_prefixes: Vec<String> = pkg
        .files
        .iter()
        .filter(|(k, v)| {
            if v.is_empty()
                || k.starts_with("/__plugins__/")
                || !k[1..].contains('/')
                || !k.ends_with("/appservice.app.js")
            {
                return false;
            }
            let prefix = &k[..k.len() - "/appservice.app.js".len()];
            !has_non_empty(&format!("{prefix}/app-service.js"))
        })
        .map(|(k, _)| k[..k.len() - "/appservice.app.js".len()].to_string())
        .collect();
    sub_lazy_prefixes.sort();
    for prefix in sub_lazy_prefixes {
        if has_non_empty(&format!("{prefix}/common.app.js")) {
            push_unique(&mut service_scripts, format!(".{prefix}/common.app.js"));
        }
        push_unique(&mut service_scripts, format!(".{prefix}/appservice.app.js"));
        let mut chunks: Vec<String> = pkg
            .files
            .iter()
            .filter(|(k, v)| {
                !v.is_empty()
                    && k.starts_with(&format!("{prefix}/chunk_"))
                    && k.ends_with(".appservice.js")
            })
            .map(|(k, _)| format!(".{k}"))
            .collect();
        chunks.sort();
        for c in chunks {
            push_unique(&mut service_scripts, c);
        }
    }

    (view_scripts, service_scripts)
}

/// Discover all template/WXSS and app-service scripts to load at boot time.
pub fn collect_boot_scripts(pkg: &MiniProgramPackage) -> Vec<String> {
    let (mut view_scripts, service_scripts) = collect_boot_script_groups(pkg);
    view_scripts.extend(service_scripts);
    view_scripts
}

/// Discover template/WXSS and app-service scripts belonging to a dynamically loaded subpackage root.
pub fn collect_subpackage_script_groups(
    pkg: &MiniProgramPackage,
    root: &str,
) -> (Vec<String>, Vec<String>) {
    let trimmed = root.trim().trim_matches('/');
    if trimmed.is_empty() {
        return (Vec::new(), Vec::new());
    }
    let prefix = format!("/{trimmed}");
    let mut view_scripts = Vec::new();
    let mut service_scripts = Vec::new();
    let push_unique = |list: &mut Vec<String>, s: String| {
        if !list.contains(&s) {
            list.push(s);
        }
    };
    let has_non_empty = |path: &str| pkg.get_file(path).is_some_and(|b| !b.is_empty());

    let mut has_view = false;
    for name in ["app-wxss.js", "page-frame.js", "pageframe.js"] {
        let p = format!("{prefix}/{name}");
        if has_non_empty(&p) {
            push_unique(&mut view_scripts, format!(".{p}"));
            has_view = true;
        }
    }
    if !has_view && has_non_empty(&format!("{prefix}/page-frame.html")) {
        push_unique(
            &mut view_scripts,
            format!("./__html_scripts__{prefix}/page-frame.html.js"),
        );
    } else if !has_view && has_non_empty(&format!("{prefix}/webview.app.js")) {
        push_unique(&mut view_scripts, format!(".{prefix}/webview.app.js"));
        let mut chunks: Vec<String> = pkg
            .files
            .iter()
            .filter(|(k, v)| {
                !v.is_empty()
                    && k.starts_with(&format!("{prefix}/chunk_"))
                    && k.ends_with(".webview.js")
            })
            .map(|(k, _)| format!(".{k}"))
            .collect();
        chunks.sort();
        for c in chunks {
            push_unique(&mut view_scripts, c);
        }
    }

    if has_non_empty(&format!("{prefix}/app-service.js")) {
        push_unique(&mut service_scripts, format!(".{prefix}/app-service.js"));
    } else {
        if has_non_empty(&format!("{prefix}/common.app.js")) {
            push_unique(&mut service_scripts, format!(".{prefix}/common.app.js"));
        }
        if has_non_empty(&format!("{prefix}/appservice.app.js")) {
            push_unique(&mut service_scripts, format!(".{prefix}/appservice.app.js"));
        }
        let mut chunks: Vec<String> = pkg
            .files
            .iter()
            .filter(|(k, v)| {
                !v.is_empty()
                    && k.starts_with(&format!("{prefix}/chunk_"))
                    && k.ends_with(".appservice.js")
            })
            .map(|(k, _)| format!(".{k}"))
            .collect();
        chunks.sort();
        for c in chunks {
            push_unique(&mut service_scripts, c);
        }
    }

    (view_scripts, service_scripts)
}

/// Generate the boot HTML document that loads `__runtime__.js` and all discovered `.wxapkg` bundles.
pub fn build_boot_html(pkg: &MiniProgramPackage, launch: &MiniProgramLaunchContext) -> String {
    let wx_config = build_wx_config_json(pkg, launch);
    let wx_config_str = serde_json::to_string(&wx_config).unwrap_or_else(|_| "{}".to_string());
    let (view_scripts, service_scripts) = collect_boot_script_groups(pkg);
    let view_script_tags = view_scripts
        .into_iter()
        .map(|src| format!(r#"<script src="{}"></script>"#, html_escape(&src)))
        .collect::<Vec<_>>()
        .join("\n");
    let service_script_tags = service_scripts
        .into_iter()
        .map(|src| format!(r#"<script src="{}"></script>"#, html_escape(&src)))
        .collect::<Vec<_>>()
        .join("\n");

    format!(
        r#"<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover">
<title>{title}</title>
<style>{BASE_CSS}</style>
<script>window.__wxConfig = {wx_config_str};</script>
<script src="./__runtime__.js"></script>
</head>
<body>
<div id="__wx_page_root__"></div>
<div id="__wx_custom_tabbar__"></div>
<div id="__wx_portal_root__"></div>
<script>
(function(){{
  try {{
    var cfg = window.__wxConfig || {{}};
    var li = cfg.launchInfo || {{}};
    var q = li.query || {{}};
    if (Object.keys(q).length) return;
    var route = String(li.resolvedRoute || '').replace(/^\/+/, '').replace(/\.html?$/i, '');
    if (!route) return;
    var ver = li.version || 0;
    var appId = cfg.appId || '';
    var raw = window.localStorage && window.localStorage.getItem('wx_irc:' + appId + ':' + ver + ':' + route);
    if (!raw) return;
    var snap = JSON.parse(raw);
    if (!snap || typeof snap.html !== 'string' || !snap.html) return;
    if (snap.css) {{
      var st = document.createElement('style');
      st.id = '__wx_irc_style__';
      st.textContent = String(snap.css);
      if (document.head) document.head.appendChild(st);
    }}
    var root = document.getElementById('__wx_page_root__');
    if (root) {{
      root.innerHTML = snap.html.replace(/<script\b[\s\S]*?<\/script>/gi, '');
      root.__wxRenderedOwner = '__wx_irc__';
      window.__wxIrcHydratedRoute__ = route;
      window.__wxIrcHydratedAt__ = Date.now();
    }}
    var tb = document.getElementById('__wx_custom_tabbar__');
    if (tb && typeof snap.tabbarHtml === 'string' && snap.tabbarHtml) {{
      tb.innerHTML = snap.tabbarHtml.replace(/<script\b[\s\S]*?<\/script>/gi, '');
      tb.__wxRenderedOwner = '__wx_irc__';
    }}
    var pEntry = (cfg.page && (cfg.page[route + '.html'] || cfg.page[route])) || {{}};
    var pWin = pEntry.window || pEntry || {{}};
    var navStyle = pWin.navigationStyle || (cfg.global && cfg.global.window && cfg.global.window.navigationStyle) || (cfg.window && cfg.window.navigationStyle) || 'default';
    var mh = window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.wxMiniProgram;
    if (mh && typeof mh.postMessage === 'function') {{
      mh.postMessage({{ method: 'firstPaint', params: {{ route: route, cached: true, navigationStyle: navStyle }} }});
    }}
  }} catch (_) {{}}
}})();
</script>
{view_script_tags}
<script>
if (typeof window.__wxSnapshotViewGwx__ === 'function') {{
  window.__wxSnapshotViewGwx__();
}}
</script>
{service_script_tags}
<script>
if (typeof window.__wxBootEntryPage__ === 'function') {{
  window.__wxBootEntryPage__();
}}
</script>
</body>
</html>"#,
        title = html_escape(launch.title.as_deref().unwrap_or("微信小程序")),
    )
}

fn html_escape(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
}

/// Platform-agnostic virtual asset resolver for both iOS `WKURLSchemeHandler` and desktop HTTP hosts.
pub struct MiniProgramVirtualHost<'a> {
    pub package: &'a MiniProgramPackage,
    pub launch: &'a MiniProgramLaunchContext,
    pub metadata: Option<&'a MiniProgramMetadata>,
}

fn percent_decode_utf8(raw: &str) -> String {
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hi = (bytes[i + 1] as char).to_digit(16);
            let lo = (bytes[i + 2] as char).to_digit(16);
            if let (Some(h), Some(l)) = (hi, lo) {
                out.push(((h << 4) | l) as u8);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8(out).unwrap_or_else(|_| raw.to_string())
}

fn query_param(raw_path: &str, key: &str) -> Option<String> {
    let (_, query) = raw_path.split_once('?')?;
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k == key {
                return Some(percent_decode_utf8(v));
            }
        }
    }
    None
}

fn resolve_plugin_fallback(pkg: &MiniProgramPackage, norm: &str) -> Option<Vec<u8>> {
    let lookup_with_frame_alias = |prefix: &str, rest: &str| -> Option<Vec<u8>> {
        if let Some(bytes) = pkg.get_file(&format!("{prefix}{rest}")) {
            return Some(bytes.to_vec());
        }
        let alt_rest = if let Some(stem) = rest.strip_suffix("/pageframe.js") {
            Some(format!("{stem}/page-frame.js"))
        } else if let Some(stem) = rest.strip_suffix("/page-frame.js") {
            Some(format!("{stem}/pageframe.js"))
        } else if let Some(stem) = rest.strip_suffix("/appservice.js") {
            Some(format!("{stem}/app-service.js"))
        } else if let Some(stem) = rest.strip_suffix("/app-service.js") {
            Some(format!("{stem}/appservice.js"))
        } else {
            None
        };
        if let Some(alt) = alt_rest {
            if let Some(bytes) = pkg.get_file(&format!("{prefix}{alt}")) {
                return Some(bytes.to_vec());
            }
        }
        // Split-package fallback: synthesize appservice.js / pageframe.js when only
        // modular entries (`common.app.js` + `appservice.app.js` / `webview.app.js` / `app-wxss.js`) exist.
        if let Some(stem) = rest
            .strip_suffix("/appservice.js")
            .or_else(|| rest.strip_suffix("/app-service.js"))
        {
            let mut combined = Vec::new();
            for name in ["common.app.js", "appservice.app.js"] {
                if let Some(bytes) = pkg
                    .get_file(&format!("{prefix}{stem}/{name}"))
                    .filter(|b| !b.is_empty())
                {
                    if !combined.is_empty() {
                        combined.extend_from_slice(b"\n;\n");
                    }
                    combined.extend_from_slice(bytes);
                }
            }
            if !combined.is_empty() {
                return Some(combined);
            }
        }
        if let Some(stem) = rest
            .strip_suffix("/pageframe.js")
            .or_else(|| rest.strip_suffix("/page-frame.js"))
        {
            let mut combined = Vec::new();
            let mut push_piece = |bytes: &[u8]| {
                if !bytes.is_empty() {
                    if !combined.is_empty() {
                        combined.extend_from_slice(b"\n;\n");
                    }
                    combined.extend_from_slice(bytes);
                }
            };
            if let Some(bytes) = pkg.get_file(&format!("{prefix}{stem}/app-wxss.js")) {
                push_piece(bytes);
            }
            if let Some(html_bytes) = pkg.get_file(&format!("{prefix}{stem}/page-frame.html")) {
                if let Ok(html) = std::str::from_utf8(html_bytes) {
                    let inline = extract_html_scripts(html);
                    if !inline.is_empty() {
                        push_piece(inline.as_bytes());
                    }
                }
            }
            for name in ["common.app.js", "webview.app.js"] {
                if let Some(bytes) = pkg.get_file(&format!("{prefix}{stem}/{name}")) {
                    push_piece(bytes);
                }
            }
            if !combined.is_empty() {
                return Some(combined);
            }
        }
        None
    };

    if let Some(idx) = norm.find("/__extended__/") {
        let rest = &norm[idx + "/__extended__/".len()..];
        if let Some(bytes) = lookup_with_frame_alias("/__extended__/", rest)
            .or_else(|| lookup_with_frame_alias("/__plugins__/", rest))
            .or_else(|| lookup_with_frame_alias("/__plugin__/", rest))
        {
            return Some(bytes);
        }
    }
    if let Some(idx) = norm.find("/__plugins__/") {
        let rest = &norm[idx + "/__plugins__/".len()..];
        if let Some(bytes) = lookup_with_frame_alias("/__plugins__/", rest)
            .or_else(|| lookup_with_frame_alias("/__plugin__/", rest))
            .or_else(|| lookup_with_frame_alias("/__extended__/", rest))
        {
            return Some(bytes);
        }
    }
    if let Some(idx) = norm.find("/__plugin__/") {
        let rest = &norm[idx + "/__plugin__/".len()..];
        if let Some(bytes) = lookup_with_frame_alias("/__plugin__/", rest)
            .or_else(|| lookup_with_frame_alias("/__plugins__/", rest))
            .or_else(|| lookup_with_frame_alias("/__extended__/", rest))
        {
            return Some(bytes);
        }
    }
    None
}

impl<'a> MiniProgramVirtualHost<'a> {
    pub fn read_asset(&self, raw_path: &str) -> Option<(&'static str, Vec<u8>)> {
        let norm = normalize_asset_path(raw_path);
        match norm.as_str() {
            "/" | "/__boot__.html" | "/index.html" => Some((
                "text/html; charset=utf-8",
                build_boot_html(self.package, self.launch).into_bytes(),
            )),
            "/__dual__/web.html" => Some((
                "text/html; charset=utf-8",
                build_dual_web_harness_html(self.package, self.launch, self.metadata).into_bytes(),
            )),
            "/__dual__/wx_config.json" => {
                let val = build_official_wx_config_json(self.package, self.launch, self.metadata);
                Some((
                    "application/json; charset=utf-8",
                    serde_json::to_vec(&val).unwrap_or_else(|_| b"{}".to_vec()),
                ))
            }
            "/__dual__/page_scripts.json" => {
                let route = query_param(raw_path, "path")
                    .unwrap_or_else(|| self.package.config.normalized_entry_page());
                let val = collect_dual_page_scripts(self.package, &route);
                Some((
                    "application/json; charset=utf-8",
                    serde_json::to_vec(&val).unwrap_or_else(|_| b"{}".to_vec()),
                ))
            }
            "/__runtime__.js" => Some((
                "application/javascript; charset=utf-8",
                RUNTIME_JS.as_bytes().to_vec(),
            )),
            "/__page_frame__.js" => {
                let html = self.package.get_text("/page-frame.html")?;
                Some((
                    "application/javascript; charset=utf-8",
                    extract_html_scripts(&html).into_bytes(),
                ))
            }
            other if other.starts_with("/__publiclib__/") => read_public_lib_file(other),
            other if other.starts_with("/__dual__/html_script/") => {
                let inner = &other["/__dual__/html_script".len()..];
                let html = self.package.get_text(inner)?;
                Some((
                    "application/javascript; charset=utf-8",
                    extract_html_scripts(&html).into_bytes(),
                ))
            }
            other if other.starts_with("/__html_scripts__/") && other.ends_with(".js") => {
                let inner = &other["/__html_scripts__".len()..other.len() - ".js".len()];
                let html = self.package.get_text(inner)?;
                Some((
                    "application/javascript; charset=utf-8",
                    extract_html_scripts(&html).into_bytes(),
                ))
            }
            other => {
                if let Some(bytes) = self.package.get_file(other) {
                    return Some((mime_type_for_path(other), bytes.to_vec()));
                }
                if let Some(bytes) = resolve_plugin_fallback(self.package, other) {
                    return Some((mime_type_for_path(other), bytes));
                }
                None
            }
        }
    }
}

/// Cross-platform loopback HTTP server so desktop/Android/CLI viewers can run any `.wxapkg` in a browser.
pub async fn serve_loopback_once_ready(
    pkg: MiniProgramPackage,
    launch: MiniProgramLaunchContext,
    bind_addr: &str,
) -> Result<(String, tokio::task::JoinHandle<()>)> {
    let listener = TcpListener::bind(bind_addr)
        .await
        .context("Failed to bind Mini Program loopback server")?;
    let local = listener.local_addr()?;
    let base_url = format!("http://127.0.0.1:{}/__boot__.html", local.port());

    let handle = tokio::spawn(async move {
        loop {
            let Ok((mut stream, _)) = listener.accept().await else {
                break;
            };
            let pkg = pkg.clone();
            let launch = launch.clone();
            tokio::spawn(async move {
                let mut buf = vec![0u8; 8192];
                let Ok(n) = stream.read(&mut buf).await else {
                    return;
                };
                let req = String::from_utf8_lossy(&buf[..n]);
                let first_line = req.lines().next().unwrap_or("");
                let path = first_line
                    .split_whitespace()
                    .nth(1)
                    .unwrap_or("/__boot__.html");
                let host = MiniProgramVirtualHost {
                    package: &pkg,
                    launch: &launch,
                    metadata: None,
                };
                if let Some((mime, body)) = host.read_asset(path) {
                    let hdr = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: {mime}\r\nContent-Length: {}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
                        body.len()
                    );
                    let _ = stream.write_all(hdr.as_bytes()).await;
                    let _ = stream.write_all(&body).await;
                } else {
                    let body = b"Not Found";
                    let hdr = format!(
                        "HTTP/1.1 404 Not Found\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        body.len()
                    );
                    let _ = stream.write_all(hdr.as_bytes()).await;
                    let _ = stream.write_all(body).await;
                }
            });
        }
    });

    Ok((base_url, handle))
}

#[cfg(test)]
mod tests {
    use super::{BASE_CSS, RUNTIME_JS};

    #[test]
    fn runtime_js_and_base_css_support_core_wechat_semantics() {
        assert!(BASE_CSS.contains(
            "wx-swiper-item { display: block; width: 100%; height: 100%; flex-shrink: 0; }"
        ));
        assert!(BASE_CSS.contains("--safe-area-inset-bottom: env(safe-area-inset-bottom);"));
        assert!(BASE_CSS.contains("wx-page { display: block; width: 100%; min-height: 100%; }"));
        assert!(BASE_CSS.contains(".wx-swiper-slides"));
        assert!(BASE_CSS.contains(".wx-picker__indicator"));
        assert!(BASE_CSS.contains(".wx-page-container-overlay"));
        assert!(BASE_CSS.contains(".wx-portal-content"));
        assert!(BASE_CSS.contains(
            "wx-button[type=\"primary\"] { background-color: #1aad19; color: #ffffff; }"
        ));
        assert!(RUNTIME_JS.contains("__webview_engine_version__ = 0.02"));
        assert!(RUNTIME_JS.contains("if (opts && opts.allowDefault) return {};"));
        assert!(RUNTIME_JS.contains("function isDeepEqual("));
        assert!(RUNTIME_JS.contains("function applyAnimation("));
        assert!(RUNTIME_JS.contains("measureElement(el, t.kind, t.fields)"));
        assert!(RUNTIME_JS.contains("compInst.__slotCtx"));
        assert!(RUNTIME_JS.contains("hideKeyboard: function"));
        assert!(RUNTIME_JS.contains("navigateBackMiniProgram: function"));
        assert!(RUNTIME_JS.contains("function bindManagedListener("));
        assert!(RUNTIME_JS.contains("function reconcileChildren("));
        assert!(RUNTIME_JS.contains("function reconcileRoot("));
    }

    #[test]
    fn dual_page_scripts_decodes_percent_encoded_subpackage_path() {
        use crate::wxapkg::{AppConfig, MiniProgramPackage, SubPackageEntry};
        use std::collections::BTreeMap;

        let mut files = BTreeMap::new();
        files.insert("/app-wxss.js".to_string(), b"/*main*/".to_vec());
        files.insert("/common.app.js".to_string(), b"/*common*/".to_vec());
        files.insert("/webview.app.js".to_string(), b"/*webview*/".to_vec());
        files.insert("/sub/webview.app.js".to_string(), b"/*sub*/".to_vec());

        let pkg = MiniProgramPackage {
            app_id: "wxtest".to_string(),
            files,
            config: AppConfig {
                entry_page_path: Some("pages/index/index.html".to_string()),
                pages: vec![
                    "pages/index/index".to_string(),
                    "sub/pages/index".to_string(),
                ],
                sub_packages: vec![SubPackageEntry {
                    root: "sub/".to_string(),
                    name: Some("sub".to_string()),
                    pages: vec!["pages/index".to_string()],
                    ..Default::default()
                }],
                ..Default::default()
            },
        };
        let launch = crate::MiniProgramLaunchContext::default();
        let host = super::MiniProgramVirtualHost {
            package: &pkg,
            launch: &launch,
            metadata: None,
        };
        let (mime, body) = host
            .read_asset("/__dual__/page_scripts.json?path=sub%2Fpages%2Findex")
            .expect("page_scripts.json should resolve");
        assert!(mime.starts_with("application/json"));
        let val: serde_json::Value = serde_json::from_slice(&body).expect("valid json");
        assert_eq!(
            val.get("route").and_then(|v| v.as_str()),
            Some("sub/pages/index")
        );
        assert_eq!(
            val.get("subpackageRoot").and_then(|v| v.as_str()),
            Some("/sub/")
        );
        let scripts: Vec<&str> = val
            .get("scripts")
            .and_then(|v| v.as_array())
            .into_iter()
            .flatten()
            .filter_map(|v| v.as_str())
            .collect();
        assert!(scripts.contains(&"/sub/webview.app.js"));
    }

    #[test]
    fn plugin_fallback_resolves_both_singular_and_plural_prefixes_and_dual_web_harness_supports_routing(
    ) {
        use crate::wxapkg::{AppConfig, MiniProgramPackage};
        use std::collections::BTreeMap;

        let mut files = BTreeMap::new();
        files.insert("/__plugin__/wxabc/index.js".to_string(), b"/*p1*/".to_vec());
        files.insert(
            "/__plugins__/wxdef/index.js".to_string(),
            b"/*p2*/".to_vec(),
        );
        files.insert(
            "/__plugins__/wxplug/app-service.js".to_string(),
            b"/*plugin-svc*/".to_vec(),
        );

        let pkg = MiniProgramPackage {
            app_id: "wxtest".to_string(),
            files,
            config: AppConfig {
                entry_page_path: Some("pages/index/index.html".to_string()),
                pages: vec!["pages/index/index".to_string()],
                ..Default::default()
            },
        };
        let launch = crate::MiniProgramLaunchContext::default();
        let host = super::MiniProgramVirtualHost {
            package: &pkg,
            launch: &launch,
            metadata: None,
        };
        assert!(host.read_asset("/__plugins__/wxabc/index.js").is_some());
        assert!(host.read_asset("/__plugin__/wxdef/index.js").is_some());
        let (_, plug_svc) = host
            .read_asset("/pages/common/__plugins__/wxplug/appservice.js")
            .expect("plugin appservice.js should resolve via app-service.js alias");
        assert_eq!(plug_svc, b"/*plugin-svc*/");

        let (_, html_bytes) = host
            .read_asset("/__dual__/web.html")
            .expect("web.html should render");
        let html = String::from_utf8_lossy(&html_bytes);
        assert!(html.contains("openRoute('appLaunch', entry, true)"));
        assert!(html.contains("openRoute(ev, p.url || '', false)"));
        assert!(html.contains("/__bridge__"));
    }
}
