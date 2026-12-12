//! Built-in compiled `.wxapkg` demo generator for offline verification and launcher smoke tests.

use anyhow::Result;

use crate::wxapkg::MiniProgramPackage;

const DEMO_APP_CONFIG: &str = r##"{
  "entryPagePath": "pages/index/index.html",
  "pages": ["pages/index/index", "pages/detail/index"],
  "page": {
    "pages/index/index.html": {
      "window": {
        "navigationBarTitleText": "小程序运行时演示"
      }
    },
    "pages/detail/index.html": {
      "window": {
        "navigationBarTitleText": "启动上下文详情"
      }
    }
  },
  "global": {
    "window": {
      "navigationBarBackgroundColor": "#07c160",
      "navigationBarTextStyle": "white",
      "navigationBarTitleText": "LiteTalk 小程序"
    }
  },
  "tabBar": {
    "color": "#666666",
    "selectedColor": "#07c160",
    "backgroundColor": "#ffffff",
    "list": [
      { "pagePath": "pages/index/index.html", "text": "首页" },
      { "pagePath": "pages/detail/index.html", "text": "参数" }
    ]
  }
}"##;

const DEMO_APP_WXSS: &str = r#"
var __mainPageFrameReady__ = __mainPageFrameReady__ || function(){};
$gwx = function(path) {
  if (path === './pages/index/index.wxml') {
    return function(data) {
      return {
        tag: 'wx-view',
        attr: { class: 'container' },
        children: [
          {
            tag: 'wx-view',
            attr: { class: 'card' },
            children: [
              { tag: 'wx-text', attr: { class: 'badge' }, children: ['REA + Rust 跨平台运行时'] },
              { tag: 'wx-view', attr: { class: 'title' }, children: [data.title || '微信小程序'] },
              { tag: 'wx-view', attr: { class: 'meta' }, children: ['AppID: ' + (data.appId || '')] },
              { tag: 'wx-view', attr: { class: 'meta' }, children: ['场景值 Scene: ' + (data.scene || '')] },
              { tag: 'wx-view', attr: { class: 'meta' }, children: ['当前账号: ' + (data.account || '离线演示')] },
              { tag: 'wx-view', attr: { class: 'meta' }, children: ['点击计数: ' + String(data.count || 0)] }
            ]
          },
          {
            tag: 'wx-button',
            attr: { class: 'btn', bindtap: 'onIncrement' },
            children: ['+1 测试 setData 与本地存储']
          },
          {
            tag: 'wx-button',
            attr: { class: 'btn', type: 'default', bindtap: 'onShowModal' },
            children: ['测试原生弹窗 wx.showModal']
          },
          {
            tag: 'wx-button',
            attr: { class: 'btn', type: 'default', bindtap: 'onOpenDetail' },
            children: ['跳转到详情页 (wx.navigateTo)']
          }
        ]
      };
    };
  }
  if (path === './pages/detail/index.wxml') {
    return function(data) {
      return {
        tag: 'wx-view',
        attr: { class: 'container' },
        children: [
          {
            tag: 'wx-view',
            attr: { class: 'card' },
            children: [
              { tag: 'wx-view', attr: { class: 'title' }, children: ['启动上下文 (LaunchOptions)'] },
              { tag: 'wx-view', attr: { class: 'mono' }, children: [data.launchJson || '{}'] }
            ]
          },
          {
            tag: 'wx-button',
            attr: { class: 'btn', type: 'default', bindtap: 'onBack' },
            children: ['返回上一页 (wx.navigateBack)']
          }
        ]
      };
    };
  }
  return function() { return { tag: 'wx-view', attr: {}, children: [] }; };
};

__wxAppCode__['pages/index/index.wxss'] = setCssToHead([
  ".container{padding:", [0, 32], ";display:flex;flex-direction:column;gap:", [0, 24], ";}\n",
  ".card{background:#fff;border-radius:", [0, 20], ";padding:", [0, 28], ";box-shadow:0 2px 10px rgba(0,0,0,0.05);}\n",
  ".badge{display:inline-block;background:#e8f8ef;color:#07c160;font-size:", [0, 24], ";padding:", [0, 6], " ", [0, 14], ";border-radius:", [0, 8], ";margin-bottom:", [0, 12], ";}\n",
  ".title{font-size:", [0, 36], ";font-weight:700;margin-bottom:", [0, 12], ";}\n",
  ".meta{font-size:", [0, 26], ";color:#666;line-height:1.6;word-break:break-all;}\n",
  ".mono{font-size:", [0, 22], ";font-family:ui-monospace,Menlo,monospace;white-space:pre-wrap;color:#333;background:#f5f5f5;padding:", [0, 16], ";border-radius:", [0, 12], ";}\n",
  ".btn{margin-top:", [0, 8], ";}\n"
], undefined, { path: './pages/index/index.wxss' });
__wxAppCode__['pages/detail/index.wxss'] = __wxAppCode__['pages/index/index.wxss'];
__wxAppCode__['pages/index/index.wxml'] = $gwx('./pages/index/index.wxml');
__wxAppCode__['pages/detail/index.wxml'] = $gwx('./pages/detail/index.wxml');
__mainPageFrameReady__();
"#;

const DEMO_APP_SERVICE: &str = r#"
define("app.js", function(require, module, exports) {
  App({
    onLaunch: function(opts) {
      this.globalLaunch = opts;
    }
  });
});
require("app.js");

__wxRoute = "pages/index/index";
__wxRouteBegin = true;
define("pages/index/index.js", function(require, module, exports) {
  Page({
    data: { title: "微信小程序", appId: "", scene: "", account: "", count: 0 },
    onLoad: function() {
      var opts = wx.getLaunchOptionsSync();
      var acc = wx.getAccountInfoSync();
      var saved = Number(wx.getStorageSync("demo_count") || 0);
      var cfgAcc = (global.__wxConfig && global.__wxConfig.accountInfo) || {};
      var launchInfo = (global.__wxConfig && global.__wxConfig.launchInfo) || {};
      this.setData({
        title: launchInfo.title || "LiteTalk 小程序演示",
        appId: acc.miniProgram.appId,
        scene: String(opts.scene),
        account: cfgAcc.accountDisplayName || cfgAcc.accountUsername || "离线演示",
        count: saved
      });
    },
    onIncrement: function() {
      var next = (this.data.count || 0) + 1;
      wx.setStorageSync("demo_count", next);
      this.setData({ count: next });
      wx.showToast({ title: "已保存计数: " + next, icon: "success" });
    },
    onShowModal: function() {
      wx.showModal({
        title: "原生桥接确认",
        content: "当前运行在跨平台 WKWebView + Rust 运行时中，是否重置计数？",
        success: function(res) {
          if (res.confirm) {
            wx.setStorageSync("demo_count", 0);
            var pages = getCurrentPages();
            if (pages.length) pages[pages.length - 1].setData({ count: 0 });
          }
        }
      });
    },
    onOpenDetail: function() {
      wx.navigateTo({ url: "/pages/detail/index?from=demo" });
    }
  });
});
require("pages/index/index.js");

__wxRoute = "pages/detail/index";
__wxRouteBegin = true;
define("pages/detail/index.js", function(require, module, exports) {
  Page({
    data: { launchJson: "{}" },
    onLoad: function(query) {
      var opts = wx.getLaunchOptionsSync();
      var info = (global.__wxConfig && global.__wxConfig.launchInfo) || {};
      this.setData({
        launchJson: JSON.stringify({ pageQuery: query, launchOptions: opts, launchInfo: info }, null, 2)
      });
    },
    onBack: function() {
      wx.navigateBack({ delta: 1 });
    }
  });
});
require("pages/detail/index.js");
"#;

pub fn build_demo_wxapkg_bytes() -> Result<Vec<u8>> {
    MiniProgramPackage::build_plain_wxapkg(&[
        ("/app-config.json", DEMO_APP_CONFIG.as_bytes()),
        ("/app-wxss.js", DEMO_APP_WXSS.as_bytes()),
        ("/app-service.js", DEMO_APP_SERVICE.as_bytes()),
    ])
}
