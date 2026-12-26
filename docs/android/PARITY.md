# Android / iOS 功能对齐与验收清单

> **证据等级图例**：**D0** 未实现 / 当前不可达 · **D1** 源码已接入（有 UI、请求或平台接线，当前 HEAD 尚无真机证据）· **D2** 宿主单测（当前源码可编译并运行单元/状态测试）· **D3** 真机 instrument 记录（仅覆盖 2026-12-21 M26 当时快照）· **D4** 在线端到端验收（尚无）。
>
> **2026-12-26 集成快照**：分支 `feat/android-parity-integration`，基线 `dev2ios @ 2c755576`，按序线性合入基线修复（`5da30ab3`→`03d48da8`、`9284490d`→`3346f56b`）与 Track 1/2/3 独有提交（`e402887a`→`7dcdb5dc`、`ab1713f8`→`778cd45f`、`00bd5b22`→`48f7b973`、`6c49b922`→`49397b48`、`24362589`→`32dd40ef`），另加集成期最小 SAF `readFile` 接线（`141653f8`）及 Rust 测试基线编译修正。基线 `dev2ios @ 2c755576` 本身存在 3 文件 5 处 Kotlin 编译错误与 `MiniProgramRuntimeTest` 编译阻塞，已由基线修复提交解决。**本分支实际执行的是宿主验证（`cargo test --workspace`、`./gradlew testDebugUnitTest assembleDebug` 与静态脚本检查），不是真机 instrument，也不是在线端到端验收**；第 1–14 节状态已按合入后源码核对，全部验收复选框保持未勾选。§15 是 2026-12-20 历史快照；§16/§17 保留 2026-12-21 源码落地记录并补充当前口径与 caveat；§18–§20 是 Track 1/2/3 合入后的复验占位与待真机验收清单。Track 1 最终提交 `c338a523`（等价提交 `f86b630d`）在首次集成时遗漏、后补入 `dev2ios`：对齐 Moments 发布 visibility wire 为 `friends/only_me/visible_to/hidden_from` 并新增 `MomentVisibilityWireTest`；该收尾仅执行定向单测与编译，未 clean 全量重跑。

基线日期：2026-12-19。目标：路线 A，Android 手机独立直连微信，与仓库 iOS 产品功能对齐。本文件是源码盘点与验收计划，**不是功能完成声明**。最后有记录的完整真机 instrument 运行是 2026-12-21 M26（Samsung SM-F9460 / Android 16 / arm64 / RFCW70RX3VA）：59 个非 Compose 套件一次 `am instrument` 713 项 + Compose 2 项 + PyPrimitives 19 项 = 61 套 734 项；宿主单测记录 102 文件 1,395 项；Rust `cargo test --workspace` 796 项。该快照只覆盖当时提交，不覆盖 12-22 之后及当前 HEAD，且仅覆盖本地状态、请求构造、回执解析、权限/边界拒绝与 Compose 语义，没有真实微信账号在线验收。更早快照：2026-12-19 33 套 348 项（Rust 536 项）；2026-12-20 34 套 351 项（Rust 796 项）。当前 HEAD 静态计数：主代码 339 个 `.kt` / 112,386 行；`androidTest` 50 文件 / 571 个 `@Test`；宿主 `src/test` 107 文件 / 1,422 个 `@Test`（其中 Track 1 收尾新增 1 个测试文件含 2 个 `@Test`；静态计数不等于运行结果；Track 1 删除了 `calls/`、`payments/`、`notify/` 0 引用遗留包及其测试）。

## 1. 状态与完成标准

- **部分**：Android 有相关代码，但交互、持久化或端到端行为尚不齐全。
- **已有基础**：Android 有平台实现，仍须按设备、版本与异常条件验收。
- **未接入**：本次盘点未在 Android 源码发现对应产品 UI / 状态 / 平台适配；共享 Rust 实现不代表 Android 已完成。
- **待确认**：只看到模型、文档或底层接口，不能确认存在可达且完整的 iOS 用户流程。
- 表中验收项均为未勾选；只有代码审查、自动验证与相应真机证据齐备后才能勾选。不得因 iOS 已实现或 `.so` 已链接便标记通过。

每个条目完成需要：可达入口、正常流程、取消/拒绝/超时/结果不确定处理、账号隔离、前后台切换、进程重启后恢复语义，以及与 iOS 相同的数据与协议语义。像素级平台控件不必相同，但不能以说明文字、诊断按钮或通用原始 JSON 面板替代功能。

源码链接均相对本文件。iOS UI 基线为 [App](../../ios/App/)，模块基线为 [CoreModules](../../ios/CoreModules/)。[中文 README](../../README.zh-CN.md) 是产品与历史验证说明；[Android README](../../android/README.md) 记录已有里程碑；[可行性报告](FEASIBILITY.md) 是历史架构评估，其中早期“仅 iOS”或规模统计不能代替当前源码状态。

## 2. 已核实的 Android 起点及证据边界

| 编号 | 范围 | 当前证据 / 限制 | 待验收 |
| --- | --- | --- | --- |
| B01 | Kotlin → JNI → Rust | **D1/D2 源码已接入**：[XmNative.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/XmNative.kt)、[jni_bridge.c](../../android/app/src/main/cpp/jni_bridge.c)、[media_bridge.c](../../android/app/src/main/cpp/media_bridge.c)、[call_bridge.c](../../android/app/src/main/cpp/call_bridge.c)、[upload_push_bridge.c](../../android/app/src/main/cpp/upload_push_bridge.c) 已覆盖 discovery、session call/cancel/free、foreground generation 与 push wake、deferred 重投影、直连路由接口、text client ID、视频流详情与 signal refcount、朋友圈流式媒体下载、实时通话与上传/FD 族；Track 1 新增的 `setPushWake`/`releasePushWake`/`reprojectDeferred`/`prepareDirectProfile`/`isDirectProfile`/`openVideoStream` 等仅 JNI/RustSession 包装已提供、**当前无生产调用点（D0）**（`releasePushWake` 仅作为 `RustSession.close()` 的兜底清理）；`g_wake` 注册表已加 `pthread_mutex_t` 互斥，视频流错误缓冲清空并补 NUL；本分支 `assembleDebug`/`assembleRelease`（arm64-v8a）通过，但仍非任意 C ABI 全覆盖且未做真机/全 ABI 验收 | [ ] 所有新增接口在目标 ABI 下链接；无悬挂句柄、越界或 UI 阻塞（当前仅 arm64-v8a 宿主构建验证） |
| B02 | 授权保险库 | [AndroidKeystoreVault.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/security/AndroidKeystoreVault.kt) 已有 Keystore 平台实现；README 记录 AES-256-GCM、分槽密文及真机往返测试 | [ ] 锁屏、密钥失效、数据损坏、升级、删除、跨账号隔离 |
| B03 | WXGF 静态图 | [WxgfStillDecoder.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/media/WxgfStillDecoder.kt) 与 Rust 图片预览已接入；README 记录 32×24 fixture 使用软件 HEVC fallback | [ ] ≥1000px 图、硬件解码、多厂商与内存峰值；不能推论动态媒体已支持 |
| B04 | 扫码登录 | [LoginController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/login/LoginController.kt)、[LoginScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/login/LoginScreen.kt) 有 discover→begin→poll→finish→人工 accept；拒绝覆盖已有授权 | [ ] 码过期、取消、锁屏、网络切换、同账号重复配对、保存失败 |
| B05 | 已保存路由 | **D1 源码已接入**：RouteStore 与 Settings/AccountsScreen 已接真实账号列表、使用此账号、本机备注；[AccountConnectionPanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountConnectionPanels.kt)/[AccountOperations.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountOperations.kt) 已接路由刷新/覆盖检查/TCP 拨测、移除与退出日志；未真机验收 | [ ] 完整账号选择、别名、移除和路由刷新，不可将按钮名称等同完整多账号管理 |
| B06 | resume → sync | [InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) 已接入 [MessageStore.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/storage/MessageStore.kt)，分页消息与 cursor 同事务提交；前台保留 session，每批最多 50 页并继续追平；**D1** 已接事件驱动前台推送（`start_push`/`takePushEvents`/`drainPush`/`foreground_heartbeat`）并在无事件时每 3 秒 sync 降级；Track 1 新增 `setPushWake`/`reprojectDeferred` 仅 JNI/RS 包装、当前无生产调用点（D0）；离开前台仍暂停会话，后台依赖用户开启的 `LiteTalkSyncService`（dataSync 前台服务，约 15 秒被动心跳），无 FCM/厂商推送 | [ ] 有内容会话、超过页数上限续传、不漏页、不丢游标、重启恢复；实际有内容时间线与在线重启恢复仍需端到端验收；轮询不是推送唤醒 |
| B07 | 会话列表 | **D1**：InboxScreen 已接 Contacts/CloudFavorites/Moments 读取及搜索；[ConversationRow.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/ConversationRow.kt) 已接头像/标题/未读/免打扰/置顶/左滑，DirectoryNamePeers/批量目录元数据补全已接；ChatScreen 已有富卡片文字、受控 SQLite 草稿、keyset 历史刷新/定位高亮与媒体预览；未真机验收 | [ ] 正确名称、头像、未读、点击详情；历史 README 只记录真实空 sync；实际有消息 UI 仍待真机验收 |
| B08 | 构建与设备证据 | 历史快照：2026-12-19 33 套 348 项 instrument 真机通过（Samsung RFCW70RX3VA）；2026-12-20 34 套 351 项；2026-12-21 M26 61 套 734 项（SM-F9460/Android 16/arm64），宿主 102 文件 1,395 项、Rust 796 项。**当前 HEAD 无新的真机 instrument 记录**；本分支第二轮修复后实际跑过宿主验证（Rust `cargo test --workspace` **811** 项；Android `testDebugUnitTest assembleDebug compileDebugAndroidTestKotlin` 成功，宿主单测 **107 份报告 / 1,420 项**；数值见 §18–§21 / 集成报告与修复报告），它们不等于真机或在线验收 | [ ] populated inbox、在线实际发送与在线进程重启恢复仍待验证；本次构建/数据库测试不能替代完整产品验收 |

### 2026-12-19 增量验证记录（历史基线快照）

当时由主代理实际执行（Samsung RFCW70RX3VA）：`assembleDebug` + `assembleDebugAndroidTest` 均成功；当时 `androidTest` 源码树全部 33 套 **348 项** instrument 真机通过（含早期基础 10 项）；`rust/` 下 `cargo test --workspace` 536 项通过、0 失败。该表是 2026-12-19 快照，**不代表当前 HEAD**；后续 12-20（34 套 351 项）与 12-21 M26（61 套 734 项）也没有覆盖 12-21 之后及 Track 1–3 的源码。

| 测试套件（均位于 android/app/src/androidTest/java/dev/agentwechat/litetalk） | 数量 | 覆盖 |
| --- | --- | --- |
| [MessageStoreTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/MessageStoreTest.kt) | 15 | 事务/真实ABORT回滚、隔离/去重、recall/quote replay、keyset、read cutoff、outbox恢复/取消终态、空poll journal，新增目录peer持久化/移除保护、窗口刷新/撤回、v1迁移、精确消息回查、按会话100条outbox窗口 |
| [MomentsModelTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/MomentsModelTest.kt) | 14 | 双层账号、累计/空/受限窗口、u64、可空计数、作者/回复/分享/位置/部分互动、旧评论、删除/错误形状；新增作者页6项：作者/账号/u64游标、独立分页/unchanged、刷新替换、重复游标、取消/后台晚回包、错误账号不替换 |
| [ContactsModelTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/ContactsModelTest.kt) | 9 | 分页预算/续传/重复游标、名称对数及OpenIM单独请求、标签来源、部分群名单/去重、OpenIM身份、取消及错误不发布；目录缓存另有6项真机通过测试，见下 |
| [CloudFavoritesModelTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/CloudFavoritesModelTest.kt) | 15 | 原有9项只读u32/cursor/防复活/账号详情/重试/取消/后台；新增纯文字create journal6项：先落盘后提交、重复/不确定恢复、仅明确未提交可新操作重试、离线/后台/无会话/非法文字阻断、日志失败不调用云端 |
| [InboxControllerTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/InboxControllerTest.kt) | 3 | 每会话草稿actor保留最新值、dispose排空/重开；只从数据库可信not_submitted/rejected恢复草稿，不覆盖新输入；queued启动恢复不能变成重发；已受理outbox与已同步历史发布撤回凭据 |
| [MediaBridgeTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/MediaBridgeTest.kt) | 4 | 无效session/FD/transfer、control边界、本地offer、无符号progress |
| [MediaReaderTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/MediaReaderTest.kt) | 4 | 消息图片projection/精确ID、未完成媒体拒绝、canonical base64/内存界限、PCM WAVE |
| [MessageContentTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/MessageContentTest.kt) | 7 | 撤回/通知、引用、安全惰性链接、静态卡片/小程序、合并转发/接龙文字、媒体元数据、未知降级 |
| [AppPreferencesTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/AppPreferencesTest.kt) | 5 | 系统默认、每种外观与字号跨实例保留、备注裁剪/长度/账号隔离、未知字符串独立回落不重写、错误类型回落并保留原值；不能推论设置UI已完成设备验收 |
| [ContactDirectoryStoreTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/ContactDirectoryStoreTest.kt) | 6 | v1迁移保留peers并新增空v2表、标签与名单重开/隔离/替换/合并、账号隔离与投影白名单、完整快照删除缺失普通ID而OpenIM合并不删、非法快照原子且不推进时间戳、离线与失败的部分刷新保留持久快照 |
| [MessageSearchTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/MessageSearchTest.kt) | 5 | 账号/会话隔离、相同时间戳全局keyset、中文/ASCII/literal通配符、撤回排除与引用清理、重开 |
| [MessageFileReaderTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/MessageFileReaderTest.kt) | 5 | u64消息ID、大小/包/附件拒绝、文件名清理、回执长度/摘要、bounded JNI cap/FD边界 |
| [MediaReaderVideoTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/MediaReaderVideoTest.kt) | 7 | 视频查找不带账号与标准上限、需packet与正副本数、标准优先回落原件、回执kind/长度/摘要/格式必须匹配、缩略图回执须为图片预览、缩略图缓存上限与最近最少使用淘汰、拒绝非正容量 |
| [FeatureRequestBindingTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/FeatureRequestBindingTest.kt) | 9 | generation/账号绑定边界：目录绑generation、联系人两者都不绑、只读各自保留键、云收藏读写强制会话账号、调用方入参不被改写、未知动作只绑generation、目录名称保留peers、已读通知两者都不绑 |
| [HostCallbackTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/HostCallbackTest.kt) | 8 | loopback自检、demo为真实静态图、WXGF经MediaCodec预览、未知字节不产出预览、Keystore按槽隔离往返、Kotlin与JNI保险库视图一致、只存密文 |
| [SessionBridgeTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/SessionBridgeTest.kt) | 2 | 畸形profile/installation被拒、discovery串行且close幂等 |
| [chat/ChatActionRequestsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/chat/ChatActionRequestsTest.kt) | 25 | 引用/撤回/收藏/转发请求体与回执词基线 |
| [chat/ChatActionRequestsBatch2Test.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/chat/ChatActionRequestsBatch2Test.kt) | 14 | 位置/网页/名片/富卡片/记录/媒体转发选择与wire、来源核验带combined与群发送者、位置与聊天媒体收藏字段名、收藏管理命令目标与排序、收藏判定覆盖支持与拒绝类型、媒体转发需eligible查询 |
| [chat/MessageActionStateTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/chat/MessageActionStateTest.kt) | 30 | 复制/转发/引用/收藏/撤回/多选可用性判定与拒绝原因 |
| [chat/TypingIndicatorControllerTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/chat/TypingIndicatorControllerTest.kt) | 8 | 仅个人单聊可发、5秒内节流、6秒空闲停止且输入刷新、空输入停止并取消定时器、切会话或账号停止旧目标、不支持或已禁用会话不发、发送文字跳过停止、发送失败被吞掉且dispose停止 |
| [chat/MediaDownloadStateTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/chat/MediaDownloadStateTest.kt) | 12 | 下载状态机：初始可下载、无进度/有进度、进度钳制、verified回到ready、保存生命周期、保存失败可重试不重下、仅忙时可取消、失败保留可读错误、不可用时忽略开始、重复开始与失败被忽略、预检拒绝原因、文件对话框主动作随步骤变化 |
| [chat/MediaViewerLogicTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/chat/MediaViewerLogicTest.kt) | 14 | 兄弟行收集去重与顺序、当前行恒在、邻接边界、索引钳制、视频需可播放副本与受保护packet、撤回行跳过、混合类型边界、触摸滑动方向/阈值/800ms/48px/1.5比率、减少动态效果时关闭翻页 |
| [favorites/FavoritesAutoLoadTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/favorites/FavoritesAutoLoadTest.kt) | 16 | 自动加载守卫与预取窗口、合并保留最新sequence并拒绝陈旧复活、刷新替换条件、游标不重复、请求中跳过、失败保留行等待手动重试、标签列表校验、mutation用新的十六进制operation并按回执报告、回执不匹配仍重载、详情回执 |
| [moments/MomentsAutoLoadTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/moments/MomentsAutoLoadTest.kt) | 12 | feed与作者页各自的游标与自动加载、刷新合并不重复ID、窗口增长续传、请求中跳过、失败保留旧内容、作者游标不被feed刷新影响、重复游标后停止并可刷新恢复 |
| [settings/AppPreferencesAutoDownloadTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/settings/AppPreferencesAutoDownloadTest.kt) | 6 | 默认关闭且读取不写、跨实例持久与按账号隔离、越界写入与读取都钳制、类型错误回落为关且不重写、非法账号键被忽略、既有偏好不被改动 |
| [settings/AutoDownloadPolicyTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/settings/AutoDownloadPolicyTest.kt) | 9 | 阈值为0全禁、等于阈值允许、超阈值拒绝、未知或非正大小不自动下载、仅Wi-Fi门控、越界钳制、选项与标题对应、按字节回落到不超过该值的最大选项 |
| [workspace/AutoDownloadPrefetchTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/workspace/AutoDownloadPrefetchTest.kt) | 8 | 阈值过滤未知与超限附件、单文件上限优先、阈值为0不选、已见行与重复跳过、上限截断、最新行优先、撤回/上传中/流式行跳过、只信任附件对象上的正数字节数 |
| [workspace/ConversationFilterTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/workspace/ConversationFilterTest.kt) | 11 | peer family与Rust规则一致、企业候选需合法gh后缀、群恒分类为群、直聊按family与business kind分类、空选择显示全部、选择过滤并隐藏不可分类项、未匹配显示空态、切换保持枚举声明顺序、编码往返、解码丢弃未知ID并容忍损坏 |
| [workspace/DirectoryMetadataBatchTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/workspace/DirectoryMetadataBatchTest.kt) | 12 | 每轮最多两个peer且跳过非法目标、批次失败停止本轮、调用失败停止本轮、回执无目录名停止、缺失peer补一次查询、补查失败被忽略、批量上限、非法批量大小被拒、合并显示布尔不覆盖pending与版本、缺失布尔保留并跳过非法会话、无显示布尔的profile被忽略、未知目标被跳过 |
| [workspace/ReadReceiptTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/workspace/ReadReceiptTest.kt) | 9 | 已读边界取最新合格入站行、跳过畸形serverId、优先payload内serverMessageID、回退serverMessageId键、无合格行返回null、已读意图形状与Rust一致、往返通过deny_unknown_fields、账本按会话与serverId去重、未读数默认与透传 |
| [workspace/ThreadPreferencesTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/workspace/ThreadPreferencesTest.kt) | 18 | 乐观预览、确认回执采纳快照并清pending、拒绝回执回滚并给出可读提示、陈旧回执采纳服务端状态、确认但无匹配观测视为歧义不重发、他人operation回执视为歧义、需审批时回滚、合并已读保留在途尝试、置顶排序稳定、空置顶不变、非法版本整体拒绝、解析确认字段、回执信封严格、意图恰七个协议键、折叠群仅在需要的操作上要求展开、可编辑目标镜像Rust、operationId为规范小写UUID |
| [workspace/WorkspacePreferencesTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/workspace/WorkspacePreferencesTest.kt) | 7 | 空存储用默认值且不写、筛选选择跨实例保留、损坏筛选回落空选择、确认偏好跨实例保留并为缺失字段保留默认、pending与未知版本不持久、损坏条目逐条丢弃、账号隔离 |
| [pyui/PyPrimitivesTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/pyui/PyPrimitivesTest.kt) | 19 | Compose基元无障碍与交互：图标按钮标签/最小触控目标/禁用吞点击、开关角色与未知态、通知礼貌与断言live region、spinner与播放徽标隐藏、进度环中心内容可读、图标注册表覆盖与未知回落、横向滚动条箭头显隐与触摸默认 |

运行方式与证据边界：

- 32 套非 Compose（329 项）在一次不间断的 `am instrument` 运行中全部通过。
- `PyPrimitivesTest` 依赖 `createComposeRule`，需要应用在前台；19 项分三段（5 + 1 + 13）通过，原因是两次整包运行被其他应用抢前台、必须释放设备。没有任何用例失败；分段是前台争用，不是产品结果。
- Rust：370（protocol-bridge）+ 60（favorites）+ 52（compat）+ 48（moments）+ 4（payments）+ 2（rpc）= 536 项通过，0 失败。
- 本轮修正一处测试源码：`ReadReceiptTest` 原用位置参数，在 `ChatRow` 新增 `delivery` 字段后落到该字段，改为具名参数；未改动生产代码。

构建与离线/边界测试不证明真实发信、服务端回执/回声、在线重启恢复、网络媒体下载或朋友圈在线内容。联系人/云收藏/朋友圈不能从这 348 项推论网络验收通过。作者页与纯文字收藏 create 已接源码且模型/状态测试通过，但没有在线内容或 mutation 验收。**以下为本段对应的 2026-12-19 时点结论**：当轮新增的转发、聊天另存收藏（文字/网页/位置/单聊图片视频）与「正在输入」只到请求构造、状态与宿主接线层，构造与状态测试已真机通过，但没有观察到任何在线转发、收藏写入或输入指示投递；收藏删除/编辑/标签命令当时已有构造器与测试但无 UI 入口。当时媒体发送、表情及其余收藏/朋友圈/好友/群/支付等写操作尚未移植（当前 12-26 源码状态见第 1–14 节与 §18–§20，仍全部未做当前 HEAD 真机/在线验收）；所有端到端验收框保持未勾选。

## 3. 导航、外观、账号与连接

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| A01 | 五个主标签：消息、通讯录、朋友圈、收藏、设置；[XiaoeMeiApp.swift](../../ios/App/XiaoeMeiApp.swift) `RootView` | 部分：**D1** 五栏壳 [WorkspaceShell.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt)（消息 / 通讯录 / 发现 / PiliPlus / 我）已集成；iOS 的独立收藏/朋友圈等页面在 Android 以发现/我内入口呈现，页面模块尚未与 iOS 一一对齐，未真机验收 | [ ] 五入口可达；各页状态保留、返回/深链/账号切换正确 |
| A02 | 简中 / English / 跟随系统；主屏幕应用名称；同上与 [AppAppearance.swift](../../ios/App/AppAppearance.swift) | **D1/D2**：`i18n/AppLanguage.kt` + `EnglishStrings.kt` + `tr()` + `AppPreferences.appLanguage` 与设置页语言卡片已接（i18n 静态检查通过）；仍有部分硬编码中文，未逐页面真机验证 | [ ] 全页面、错误、通知、本机标题语言一致；重启保留 |
| A03 | 跟随系统、浅色/深色及外观面板；AppAppearance | 部分：SettingsScreen/AppPreferences已接主题/字号及错误存储类型回退；5项偏好测试已真机通过，真实多设备回归待验 | [ ] 外观即时应用；文字缩放、读屏、横竖屏与折叠屏可用 |
| A04 | 直连发现、配对码刷新次数、可选 LAN 确认；[DirectPhoneSetup.swift](../../ios/App/DirectPhoneSetup.swift)、[NativePairingWindow.swift](../../ios/App/NativePairingWindow.swift)、[ConnectionSettingsUI.swift](../../ios/App/ConnectionSettingsUI.swift) | 部分 / **D1**：[QrScannerScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/scanner/QrScannerScreen.kt) 已有 Camera2+ZXing 扫描与相册识码，登录流程有 discover→begin→poll→finish/人工确认；新码到期、锁屏取消与 LAN 开关边界未真机验收 | [ ] 新码到期/刷新、扫描/批准/拒绝、LAN 开关、离开页面与锁屏取消 |
| A05 | 本机授权状态读取、记住/删除、已保存设备重新确认；[AccountConnection.swift](../../ios/App/AccountConnection.swift)、ConnectionSettingsUI | **D1**：Keystore 保存/恢复之外，[AccountConnectionPanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountConnectionPanels.kt)/[AccountOperations.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountOperations.kt) 已接 `saved_status` / `remember` / `forget` 与 `begin_saved_device` 确认路径；未真机验收 | [ ] saved_status / remember / forget / begin_saved_device 完整 UI 与状态；失败不丢原授权 |
| A06 | 多账号目录、别名、选择、增加、移除当前配置；DirectPhoneSetup、NativeWorkspace | **D1**：AccountsScreen 真实账号选择、本机备注、新增登录入口，以及 [AccountConnectionPanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountConnectionPanels.kt)（路由刷新/诊断/退出/移除）与 [AccountLogoutJournal.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/AccountLogoutJournal.kt) 已源码接入；未真机验收 | [ ] 切换释放旧会话；聊天、媒体、提醒与任务完全按账号隔离 |
| A07 | 路由刷新/覆盖检查/诊断；[NativeWorkspace.swift](../../ios/App/NativeWorkspace.swift)、DirectPhoneSetup | **D1**：[AccountConnectionPanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountConnectionPanels.kt) 已接路由覆盖检查、TCP 拨测与直连配置刷新（`refreshDirectProfile`/`directRouteCoverage`/`probeDirectRoutes`/`direct_profiles_match`），Track 1 补齐相关 JNI 桥接；原 vault binding 不变性与真机网络切换未验 | [ ] DNS/VPN/IPv4/IPv6/网络切换后刷新 route，同时保留原 vault binding |
| A08 | 断开连接、本机移除、向微信提交退出的不同语义；NativeWorkspace / AccountLogoutJournal | **D1**：[AccountLogoutJournal.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/AccountLogoutJournal.kt)、[AccountOperations.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountOperations.kt) 与 [AccountConnectionPanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountConnectionPanels.kt) 已接三级退出/不确定留痕；未真机/在线验收 | [ ] 三种操作提示准确；退出一次提交，结果不确定持久记账，重入仅核对 |
| A09 | 自动恢复、拒绝/过期/账号不匹配/授权不可用错误；NativeWorkspace | 部分：InboxController 处理部分错误且切后台关闭 | [ ] 临时错误可重试；永久错误进入正确恢复；不无限重配/覆盖凭据 |
| A10 | 系统权限设置与能力状态；ConnectionSettingsUI | 部分：SettingsScreen展示通知/麦克风/相机状态并跳转系统应用设置；按功能运行时权限闭环尚缺 | [ ] 通知、麦克风、相机、相册/SAF 按操作申请；拒绝后可恢复 |

## 4. 收信、持久化、搜索和时间线

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| R01 | 持续长连接推送、heartbeat、catch-up、联系人/朋友圈 pending 分流；[WorkspaceReception.swift](../../ios/App/WorkspaceReception.swift)、[ReceiveSchedule.swift](../../ios/CoreModules/Sources/ChatCore/ReceiveSchedule.swift)、[ForegroundReceiveWake.swift](../../ios/CoreModules/Sources/WeChatTransport/ForegroundReceiveWake.swift) | **D1**：[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) 已接 `start_push` / `foreground_sync` / `foreground_heartbeat` / `takePushEvents` / `drainPush`；Track 1 新增的 `setPushWake`/`reprojectDeferred` 仅 JNI/RS 包装，尚未接入前台循环（D0）；前台事件驱动并在无事件时每 3 秒 sync 降级；后台依赖用户开启 `LiteTalkSyncService`（dataSync 前台服务，约 15 秒被动心跳），离开前台仍暂停会话，无 FCM/厂商推送 | [ ] 在线收信/去重/游标推进；断线与回前台恢复；无忙轮询 |
| R02 | SQLite 消息、会话摘要、原始包/延迟投影与迁移；[SQLiteInbox.swift](../../ios/App/SQLiteInbox.swift)、[SQLiteConnection.swift](../../ios/CoreModules/Sources/ChatStorage/SQLiteConnection.swift) | 部分：SQLite持久消息/cursor、journal/deferred、read cutoff、draft/outbox/目录peers；15项设备测试含v1迁移/回滚/重开/有界outbox；在线恢复/容量仍待验 | [ ] 消息与 cursor 原子提交；崩溃重放不漏/重；升级迁移、存储满处理 |
| R03 | 稳定消息身份、outgoing 合并、撤回/收据/系统事件；[MessageIdentity.swift](../../ios/CoreModules/Sources/ChatCore/MessageIdentity.swift)、[ChatDisplay.swift](../../ios/App/ChatDisplay.swift)、Rust message_projection | 部分：按账号/会话/ID 去重、保留完整 payload、撤回及引用清理/重放防恢复已有设备测试；发送回声合并和完整事件消费者待验 | [ ] 同服务器 ID / 本机发送 ID 稳定；回声不重复；乱序与事件回放正确 |
| R04 | 会话头像、名称、置顶、折叠群、未读与列表搜索；XiaoeMeiApp、[DemoStore.swift](../../ios/App/DemoStore.swift) | **D1**：[ConversationRow.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/ConversationRow.kt) 已接头像/标题/未读/免打扰/置顶/左滑，DirectoryNamePeers/目录元数据批量补全与 SQLite 摘要未读计数已接；未真机验收 | [ ] 私聊/群/公众号/服务号/企业微信分类正确；名称异步补全不抖动 |
| R05 | 全局联系人/群/消息/其他检索、会话内历史检索与结果定位；XiaoeMeiApp、SQLiteInbox | 部分 / **D1**：MessageSearchScreen 已接本机会话/消息搜索（每页 50 条、1000 结果窗口、最近 1000 条命中定位）；[DiscoverEcosystemScreens.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/discover/DiscoverEcosystemScreens.kt) 的 `GlobalSearchScreen` 接 `mobile_feature` 联合搜索；Contacts 侧搜索仍独立，未在线验收 | [ ] 中文/英文/关键词分页；结果跳转、前后页及返回最新正确 |
| R06 | 高效窗口化时间线、上翻锚点、阅读位置、回到底部、未读数；[ChatConversationUI.swift](../../ios/App/ChatConversationUI.swift)、[TimelineWindow.swift](../../ios/CoreModules/Sources/ChatCore/TimelineWindow.swift) | 部分：反向列表、回到最新、keyset加载更早及已加载窗口刷新；最近1000条搜索目标定位高亮；历史窗口上限1000、每会话outbox窗口100；完整阅读位置与媒体布局仍待验 | [ ] 长会话快速滚动不丢锚点；图片高度变化不跳；内存保持有界 |
| R07 | 前台消息可见满 250ms 才本机已读；单独微信已读同步及结果；ChatConversationUI、[DirectoryModel.swift](../../ios/App/DirectoryModel.swift)、Rust read_sync | **D1/D3**：数据库 markRead/readCutoff 单调隔离之外，[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) 已有 `delay(250)` 可见判定与 `ReadReceiptLedger`/`read_sync`；`ReadReceiptTest` 曾纳入 12-19/12-21 快照，当前 HEAD 未重跑真机 | [ ] 后台、屏外、快速掠过不误读；本机已读与服务端 read intent 分开 |
| R08 | 本机归档离线查看、会话删除与清理媒体、撤回保留记录；[LocalArchiveReader.swift](../../ios/App/LocalArchiveReader.swift)、[LocalConversationReader.swift](../../ios/App/LocalConversationReader.swift)、[SyncActivity.swift](../../ios/App/SyncActivity.swift) | 部分：SQLite 与本机文字详情可复用，撤回落盘已测；独立离线归档入口、会话删除/媒体清理未接入 | [ ] 断网查本机内容；删除只作用所选范围；保留/撤回标识清晰 |
| R09 | 同步活动与本机提及历史；SyncActivity、[LocalMentionHistory.swift](../../ios/App/LocalMentionHistory.swift) | 部分 / **D1**：同步事件/deferred journal 已持久；[ConversationToolsPanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ConversationToolsPanels.kt) 的 `MentionHistoryDialog` 已接入 `ChatScreen`；事件查看与消费检查点仍待确认 | [ ] 查看同步/撤回事件、定位提及源；事件不能伪装新未读 |
| R10 | 草稿恢复、隔离与过期检查；ChatConversationUI、[ChatComposerLayout.swift](../../ios/App/ChatComposerLayout.swift) | 部分：控制器以conflated信号+每会话pending map持久草稿actor，dispose排空；enqueue后仅清匹配快照，可信终态可恢复草稿且不覆盖新输入；2项控制器真机测试通过，在线流程仍待验 | [ ] 切会话、旋转/进程重启草稿不串号；发送后只清提交快照 |

## 5. 消息发送、富内容与转发

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| S01 | 文字发送、落盘 outbox、排队/取消/重试/结果不确定与回执；[TextOutbox.swift](../../ios/App/TextOutbox.swift)、DemoStore、NativeWorkspace | 部分：InboxController.sendText → 持久 outbox → send_text 已接入；queued/submitting/终态与 needs_review 恢复有设备测试，在线实际发送尚未验证，重试/任务核对 UI 未齐 | [ ] 会话与账号再次校验；断网/超时/杀进程后不自动重复发送 |
| S02 | 引用、原文跳转、引用失效/撤回占位；ChatConversationUI、TextOutbox | **D1**：[ChatScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt) 已接 pendingQuote/quotedJumpID 与引用清理；`ChatActionRequests.quoteObject`/`InboxController.sendQuote` 已接；在线引用发送未验收 | [ ] 引用身份与服务端原消息匹配；离线摘录不假称已核验 |
| S03 | 群 @成员 / @所有人、权限与名单刷新；ChatConversationUI、DirectoryModel | **D1**：`mentions/`、ChatScreen 提及选择/显示与 `InboxController.sendTextWithMentions` 已接；未在线验收 | [ ] 文案与 mention IDs 一致；权限变化拒绝；普通联系人不出现群动作 |
| S04 | 压缩图片、原图、多选预览/排序/逐项停止；[PictureModel.swift](../../ios/App/PictureModel.swift)、[AttachmentModel.swift](../../ios/App/AttachmentModel.swift)、ChatConversationUI | **D1**：多选 ≤9 图、压缩/原图、image_group 与 [MediaViewer.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/MediaViewer.kt)/[MediaPreviewDialog.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/MediaPreviewDialog.kt) 已接；HEIC/在线验收未验 | [ ] 接收方可看缩略/原图；HEIC 转换、顺序、部分成功结果准确 |
| S05 | 压缩视频、原视频、封面、兼容转换；[VideoModel.swift](../../ios/App/VideoModel.swift)、ChatConversationUI | **D1**：压缩视频/原画视频/封面/时长经 `ChatComposerTray`、`MediaUploadController`、`MediaSendRequests` 接入；Track 1 补齐视频流 JNI 详情/引用计数；在线验收未验 | [ ] MOV→MP4、两分钟压缩路径限制、原件完整性、进度/停止与续发 |
| S06 | 文件 / 按原文件发送、大文件 FD 流式上传与 journal；AttachmentModel、[TaskActivity.swift](../../ios/App/TaskActivity.swift) | **D1**：文件发送/大文件 FD/`sendOriginalPicture`/`sendOriginalVideo` 经 [upload_push_bridge.c](../../android/app/src/main/cpp/upload_push_bridge.c)、`UploadPushNative`、`MediaUploadController` 接入；仅宿主构建/单测验证，网络未验 | [ ] SAF URI 权限与临时副本生命周期；大文件不整体装入 JNI/内存 |
| S07 | 录音、导入音频、试听、分段语音及剩余段续发；[VoiceModel.swift](../../ios/App/VoiceModel.swift)、[VoicePanels.swift](../../ios/App/VoicePanels.swift)、TaskActivity | 部分 / **D1**：16kHz PCM 按住录音/上滑取消/波形/上限 60s（`ChatComposerTray.VoiceRecorderTray` + `MediaUploadController`）已接；SILK/分段续发仍缺，真机录音未验 | [ ] 麦克风拒绝/中断；SILK 收发互通；取消只停止尚未提交段 |
| S08 | 单表情、动图、导入文件与制作表情后发送；[StickerModel.swift](../../ios/App/StickerModel.swift)、[StickerMaker.swift](../../ios/App/StickerMaker.swift)、[StickerMakerPanel.swift](../../ios/App/StickerMakerPanel.swift) | **D1（入口注意）**：`ChatComposerTray.StickerPickerTray` 已接内置/收藏/商店包/制作表情；`StickerHost.kt`/`EmojiStorePanel.kt` 源码存在，但独立「表情商店」页入口在 `1e1cca60` 后不可达；未真机验收 | [ ] 静图/动图/视频裁剪产物兼容；大小/帧率/时长限制与失败原因 |
| S09 | 网页链接卡片构建、预览与发送；[LinkPanels.swift](../../ios/App/LinkPanels.swift) `LinkComposePanel` | **D1**：`ChatComposerTray` 分享链接表单 + `ChatMediaPreparer.sendShareRequest` 已接；未在线验收 | [ ] 标题/摘要/缩略图/URL 保真；非法协议拒绝 |
| S10 | 音乐卡片 subtype 3/76、封面与内置音频播放器；LinkPanels `MusicCardComposePanel` / `MusicCardView` | 部分 / **D1**：`ChatComposerTray.MusicCardComposerDialog` 构造 `send_music_card`，`MessageContent.kt` 解析音乐元数据；内置音频播放器仍待确认，未在线验收 | [ ] 两类卡片收发、播放/暂停、退出释放、原始信息查看与链接复制 |
| S11 | 联系人名片选择发送、名片资料/添加好友；[ContactCardPickerSheet.swift](../../ios/App/ContactCardPickerSheet.swift) | **D1**：`ChatComposerTray` 名片选择/`send_contact_card` 与 `prepare_card_friend` 入口已接；未在线验收 | [ ] 普通联系人/企业身份区分；确认接收方；名片凭据不复用到错误账号 |
| S12 | 拍一拍发送、撤回、解析与头像/气泡动画；ChatConversationUI、NativeWorkspace | 部分 / **D1**：`ChatComposerTray` 已接 sendPat，`ChatScreen` 已接 `recall_pat`；动画未确认，未在线验收 | [ ] 单聊/群目标正确；动作回执、撤回与重复事件不重触发 |
| S13 | 群接龙查看/编辑/发起；[GroupNotePanels.swift](../../ios/App/GroupNotePanels.swift)、NativeWorkspace `sendGroupNote` | **D1**：`ChatComposerTray` 已接参与/发起接龙并构造 `send_group_note`；未在线验收 | [ ] 条目、标题、参与者、原 noteID 保真；一次提交和失败核对 |
| S14 | 单条、逐条、合并转发，卡片/位置/名片/富消息/聊天记录与媒体来源核验；[ForwardedModel.swift](../../ios/App/ForwardedModel.swift)、[ForwardedPanels.swift](../../ios/App/ForwardedPanels.swift)、DemoStore | 部分：[ChatActionRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatActionRequests.kt) 的 forwardPlan 按条目类型选择 send_forward_text / send_saved_card_forward / send_saved_record_forward / send_saved_rich_forward / send_combined_forward；名片不可合并、kind 87 缺 url/title/des 的富卡片不可合并时直接拒绝；媒体条目须经 MediaNative.forwardSourceEligible 来源核验，失效来源给出原因而不盲转；目标会话由 InboxScreen 的宿主选择框提供。构造与判定有真机测试，但没有任何在线转发验收；逐条转发与部分提交处理未接入 | [ ] 预览目标和条目顺序；失效来源不可盲转；部分提交不整批重发 |
| S15 | 合并聊天记录展开、头像、缩略图、原图/视频/文件按需读取；ForwardedPanels、NativeWorkspace `loadForwardedMedia` | 部分 / **D1**：[RichMessagePanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/RichMessagePanels.kt) 的 `ForwardedRecordDialog` 已接嵌套头像/媒体/展开；未在线验收 | [ ] 嵌套路径、原顺序、外链确认、直属媒体及下载限制 |
| S16 | 撤回自己消息、撤回状态投影；ChatConversationUI、DemoStore、Rust recall | **D1**：接收撤回落盘/清理附件引用防重放之外，`ChatScreen.kt` `onRecall` + `ChatActionRequests.recall` + `InboxController` 已接主动撤回；未在线验收 | [ ] 可撤回边界正确；服务端拒绝不能显示成功；跨端回声一致 |
| S17 | Markdown 标题/列表/代码/表格/引用与 LaTeX；[RichMessageContentView.swift](../../ios/App/RichMessageContentView.swift)、[MathFormulaView.swift](../../ios/App/MathFormulaView.swift) | **D1/D2**：`richtext/`（`RichMessageParser`/`RichMessageContentView`/`MathParser`/`MathFormulaView`）已接入 `MessageContent`；宿主机测存在，未真机/在线验收 | [ ] 与纯文本复制/引用一致；长代码与公式不阻塞滚动 |
| S18 | 位置、公众号、小程序/LiteApp、视频号视频/直播、系统/通话/支付卡与未知消息降级；[MessageCardTile.swift](../../ios/App/MessageCardTile.swift)、ChatDisplay、LinkPanels | 部分 / **D1**：MessageContent 已有位置/链接/名片/小程序/接龙/通话/支付等安全文字投影和未知降级；[web/WeChatWebScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/web/WeChatWebScreen.kt) 与 [webview/WeChatWebViewer.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/webview/WeChatWebViewer.kt) 双轨保留（Track 1 未做破坏性单轨合并），GetA8Key/WeixinJSBridge 与 OfficialAccountsScreen 已接；未在线/真机验收 | [ ] 已知卡片保真、支持动作可达；未知类型可看安全占位/原文；不声称任意小程序或直播可运行 |
| S19 | 图片/文件/视频粘贴、拖入、系统 picker、多附件草稿与文字组合；AttachmentModel、ChatComposerLayout、ChatConversationUI | **D1**：`composer/`（多附件草稿/剪贴板/`ComposerSendPlan`）已接入 `ChatScreen`；未真机验收 | [ ] Android Photo Picker/SAF/剪贴板等价入口；顺序、撤销、选取中切账号和取消 |
| S20 | 原始消息查看/复制、文本/链接复制、媒体共享；ChatConversationUI、LinkPanels | 部分：富卡片文字可选择复制；原始包不暴露UI，原始内容检查/媒体共享尚缺 | [ ] 复制内容准确；账号/私密信息与媒体临时文件不越权泄露 |

## 6. 媒体下载、缓存、表情与任务中心

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| M01 | 图片预览/原图、图片组折叠/展开、画廊与原消息定位；PictureModel、ChatConversationUI、[ConversationMediaShelf.swift](../../ios/App/ConversationMediaShelf.swift) | 部分 / **D1**：MediaReader/MediaPreviewDialog 已接消息绑定与静态图片预览；媒体查看器/相册组/原图/缩略图/`ConversationMediaShelfDialog` 已接；动态/WXGF/HEIC 与网络读取未验 | [ ] JPEG/PNG/HEIC/WXGF/GIF/WebP；静态/动态分开验收，切后台停止播放 |
| M02 | 视频、本机缓存、视频号下载及播放；VideoModel、ChatConversationUI、Rust channels_playback | **D1**：视频/视频号播放经 `channels/ChannelsPlayback.kt`、`discover/FinderVideoStreamPlayer.kt`（前缀实时解密/边下边播）接入；Track 1 补齐视频流详情与 signal refcount JNI；未真机/在线验收 | [ ] 封面、原件校验、拖动/暂停/后台、过期 URL 与不可导出状态 |
| M03 | 语音接收/SILK 解码与播放；VoiceModel、VoicePanels、Rust voices | 部分：voice显式读取为有界PCM WAVE并有点击播放UI；本地WAVE边界已测，真实网络SILK/音频路由未验 | [ ] 时长、扬声器/听筒/蓝牙、并发播放互斥、中断恢复 |
| M04 | 文件下载、校验、原件保留、预览/共享；AttachmentModel、TaskActivity | 部分：[MessageFileReader.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/MessageFileReader.kt) 已接32MiB有界普通文件下载、私有暂存、verifiedFile长度/独立SHA-256复核；[MessageFileDialog.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/MessageFileDialog.kt) 接SAF选目标后显式导出；5项测试已真机通过，真实网络/导出未验 | [ ] 文件名/长度/摘要一致；取消清理半成品；SAF 导出失败不误报 |
| M05 | Wi-Fi/移动流量开关、按类型大小限制、自动预览与队列停止/重试；[WorkspaceMedia.swift](../../ios/App/WorkspaceMedia.swift)、ConnectionSettingsUI | 部分 / **D1**：`settings/AutoDownloadPolicy.kt` + `AppPreferencesAutoDownload`/`AutoDownloadPrefetch` + `InboxController` 预取已接；仅 Wi-Fi 开关未暴露，未在线验收 | [ ] 网络计费状态切换、额度预留、并发上限；不自动下载超限内容 |
| M06 | O(1) 内存淘汰、磁盘索引/配额、保留原件与分类清理；[MediaCacheIndex.swift](../../ios/CoreModules/Sources/ChatStorage/MediaCacheIndex.swift)、WorkspaceMedia、[LocalPerformance.swift](../../ios/App/LocalPerformance.swift)、ConnectionSettingsUI | **D1**：`mediacache/MediaCacheStore.kt`+`MediaCacheIndex.kt`+`MediaCacheSettingsPanel`（配额/分类清理/保护原件）与 `storage/AccountMediaCache.kt` 已接；Track 1 新增 Build 144 有界远程图片缓存 [`BoundedRemoteImageCache.kt`](../../android/app/src/main/java/dev/agentwechat/litetalk/mediacache/BoundedRemoteImageCache.kt)（默认 **24 MiB / 128 项 / 单图 8 MiB**，替换 emoji/official/topstory/avatar 及 `services/ServicesUi.kt` 远程图片入口；第二轮修复将 `readBounded` 连续零读循环设为有界拒绝）；`MediaCacheStore` 尚无播放器/全量预取接入，未真机验收 | [ ] LRU/配额/缺文件重建；清缓存不删保留原件或消息；低内存回收 |
| M07 | 发送/下载中心、凭据、诊断、取消、续发/重新选择原件；TaskActivity | 部分：文字 outbox 持久状态与 UI 气泡状态已有；媒体任务、取消/续发与完整核对中心未接入 | [ ] 任务可定位会话；pending/confirmed/rejected/uncertain 区分；进程重启后可核对 |
| M08 | 保存相册、批量导出、系统共享与预览副本；[PhotosMediaExport.swift](../../ios/App/PhotosMediaExport.swift)、[BatchExportPanel.swift](../../ios/App/BatchExportPanel.swift) | **D1**：单张图片/视频经 `ConversationMediaShelfDialog` 可存相册；Track 3 新增批量导出（[BatchMediaExportPanel.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/BatchMediaExportPanel.kt)/`BatchMediaExportIo`/`BatchMediaExportState`：MediaStore 保存图片/视频 + SAF `OpenDocumentTree` 导出目录，逐项进度、取消与半成品清理）；集成提交 `141653f8` 在 `ChatScreen` 调用点补传 `readFile`，使 SAF 可流式导出普通文件；普通文件 `MessageFileDialog` 单条 SAF 导出保留。第二轮修复：Android API 26–28 增加 `WRITE_EXTERNAL_STORAGE`（`maxSdkVersion=28`）清单/运行时申请与 SAF 降级提示；`IS_PENDING=0` update 返回值必须 >0 否则失败并清理；取消早于协程启动不再卡死 `Cancelling`；SAF cleanup 失败写入结果明细；`readBounded` 有界零读；真实 provider/真机未验 | [ ] MediaStore/SAF 权限与容量失败；逐项结果；保留 MIME 与真实文件格式 |
| M09 | 收藏表情分页、去重缓存、排序/删除、导入与诊断；[StickerLibrary.swift](../../ios/App/StickerLibrary.swift)、[StickerLibraryPanels.swift](../../ios/App/StickerLibraryPanels.swift)、[StickerPanels.swift](../../ios/App/StickerPanels.swift) | 部分 / **D1（入口注意）**：聊天表情面板已接收藏/排序/删除/导入/下载包；`EmojiStorePanel` 独立商店页入口在 `1e1cca60` 后不可达；未真机验收 | [ ] opaque-only cursor、终止循环；修改后读回；导入恶意/损坏文件可拒绝 |
| M10 | 已添加表情包、按需下载/解包、网格与本机清理；[StickerPackCache.swift](../../ios/App/StickerPackCache.swift)、StickerLibraryPanels | **D1**：`ChatComposerTray` 可下载表情包（`downloadStickerPack`）；已添加表情包缓存/系统管理仍不完整，未真机验收 | [ ] 下载并发不阻塞收信；包损坏和路径穿越拒绝；清本机副本不等同云端移除 |

## 7. 通讯录、好友和群管理

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| C01 | 私聊/群/企业微信/服务号/公众号目录分类、搜索、排序；[ContactsFeatureUI.swift](../../ios/App/ContactsFeatureUI.swift)、DirectoryModel、[WorkspaceDirectory.swift](../../ios/App/WorkspaceDirectory.swift) | 部分：Contacts只读分页/分类/搜索/名称补全已集成；ContactDirectoryStore按账号SQLite名录缓存、完整普通目录替换/OpenIM只合并与白名单字段已接，6项缓存测试已真机通过；不以缓存证明发送权限/当前群成员，在线未验 | [ ] 全量分页/增量联系人变更、OpenIM 同步、中文排序、删除投影 |
| C02 | 资料详情、头像缓存、朋友/企业字段、共同群、发起会话；ContactsFeatureUI、DirectoryModel | 部分：Contacts只读资料/头像读取已接；共同群/完整缓存/角色及好友流程未齐 | [ ] 头像异步解码/过期、群成员缓存不完整标识；失联/移除联系人行为 |
| C03 | 好友查找/请求、问候与权限草稿、确认及防重复 journal；[FriendRequestPanel.swift](../../ios/App/FriendRequestPanel.swift)、[FriendRequests.swift](../../ios/App/FriendRequests.swift) | **D1**：`contacts/FriendRequests.kt`+`ContactsWritePanels.kt`+`FriendPanels.kt` 已接搜人/加好友/权限/防重台账；未在线验收 | [ ] 手机/微信号查询、多人歧义、拒绝与频控；超时先核对 |
| C04 | 新朋友列表、接受、历史与本机删除；[IncomingFriendsPanel.swift](../../ios/App/IncomingFriendsPanel.swift)、FriendRequests | **D1**：`contacts/IncomingFriendsPanel.kt`、`FriendRequestLedger.kt` 已接入 `ContactsScreen`；未在线验收 | [ ] 请求过期/已处理、版本/身份变更、接受结果回读；本机删除语义明确 |
| C05 | 备注修改、标签浏览/成员归属补全；[ContactRemarkPanel.swift](../../ios/App/ContactRemarkPanel.swift)、ContactsFeatureUI `ContactLabelsPanel` | 部分 / **D1**：`contacts/ContactsWritePanels.kt`（备注/描述/标签/权限）与 `ContactLabelsBrowser` 已接；标签管理仍只浏览，未在线验收 | [ ] 备注保存/清空、并发修改 stale；标签只浏览能力不擅称完整标签管理 |
| C06 | 仅聊天 / 不看对方朋友圈 / 不让对方看；[ContactPrivacyPanel.swift](../../ios/App/ContactPrivacyPanel.swift) | **D1**：联系人写入面板含仅聊天/不看/不让看/黑名单（`ContactsWritePanels.kt`）；未在线验收 | [ ] fresh baseline 后确认写入；仅聊天时保留原限制；回读与待核对锁定 |
| C07 | 删除联系人、状态核验、保留本机记录；[ContactRemovalPanel.swift](../../ios/App/ContactRemovalPanel.swift) | **D1**：删除联系人/黑名单/写入面板源码已接（`ContactsWritePanels.kt`）；未在线验收 | [ ] 明确对象和后果；重复点击不重复提交；重新添加不破坏旧记录 |
| G01 | 创建群：选择成员、预览确认、结果核验；[GroupCreationPanel.swift](../../ios/App/GroupCreationPanel.swift)、DirectoryModel | **D1**：`contacts/GroupCreationDialog.kt` + `CreateGroupScreen` 已接入 `ContactsScreen`；未在线验收 | [ ] 最小人数/非法成员、部分拒绝、名称、创建后跳转；不确定结果不自动重建 |
| G02 | 群成员名单/搜索/角色、添加/移除成员；[GroupManagementPanel.swift](../../ios/App/GroupManagementPanel.swift) | **D1**：`contacts/GroupManagementPanels.kt` 群成员/管理已接；角色/不完整名单边界待验收 | [ ] 群主/管理员权限变化与不完整名单；确认对象、回读结果 |
| G03 | 改群名称/我在群昵称、群备注、保存到通讯录；GroupManagementPanel | **D1**：群改名/群昵称/群备注/保存通讯录源码在 `GroupManagementPanels.kt`；未在线验收 | [ ] 允许清空字段按 iOS 行为；账号服务端状态与本机显示一致 |
| G04 | 群公告查看/编辑/清空、群二维码；GroupManagementPanel、[GroupQRCodeSheet.swift](../../ios/App/GroupQRCodeSheet.swift) | 部分：群公告/群二维码在 `GroupManagementPanels.kt` 仅部分，需核对二维码入口；未在线验收 | [ ] 权限、公告更新失效、二维码过期/保存与重新读取 |
| G05 | 退出群并保留本机历史；GroupManagementPanel | **D1**：退出群/保留历史在 `GroupManagementPanels.kt`；在线回读未验 | [ ] 清晰确认、一次提交与核验；退出后不允许发送或管理 |
| G06 | 免打扰/置顶、折叠群联动；[ThreadPreferencesPanel.swift](../../ios/App/ThreadPreferencesPanel.swift) | 部分 / **D1**：`workspace/ThreadPreferences.kt` + `ConversationRow` 置顶/免打扰已接；折叠群联动待核对，未真机验收 | [ ] 先读取微信端设置再改；pending 操作不重复；通知策略同步更新 |

## 8. 朋友圈

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| P01 | 时间线、刷新/更多、详情、单人朋友圈；[MomentsPanel.swift](../../ios/App/MomentsPanel.swift)、[MomentsModel.swift](../../ios/App/MomentsModel.swift) | 部分：Moments只读feed/刷新/更多/详情及返回点赞评论文字已集成；作者朋友圈页已接独立精确游标/刷新/更多与账号校验，新增6项模型状态测试通过；真实在线内容未验 | [ ] cursor/maxId/MD5、刷新合并去重、无更多、不可见与删除状态 |
| P02 | SQLite + 密封本机留存、500 活跃窗口、本机删除/核验；MomentsPanel、MomentsModel、SQLiteInbox | **D1**：`moments/MomentsSealedArchive.kt`（Keystore AES-GCM、500 窗口、相册封面/BGM/营销折叠/共同回忆）已接入 `MomentsScreen`；基线修复提交 `03d48da8` 修复其 `state.snapshot` 编译；未真机/离线验收 | [ ] 账号隔离、重启/离线查看；本机删除不触发云端删除 |
| P03 | 九宫格/展开全部、大图/视频/相册保存、WXGF/GIF/WebP/ISAAC64；[MomentsMedia.swift](../../ios/App/MomentsMedia.swift) | **D1**：MomentsScreen 媒体九宫格/查看器/评论图、`InboxController.fetchMomentMedia`、MediaStore 保存已接；Track 1 补齐朋友圈流式媒体下载（`media_bridge.c` `xm_session_prepare_moments_media`/`fetchMomentsInto` + `MomentsMediaReceipt`）；离线/在线内容未验 | [ ] 原件解密/校验、并发取消；解码失败不显示假成功 |
| P04 | 网页/文章、视频号视频/直播、音乐/听一听、小程序/LiteApp 多类型解析与发布卡片；MomentsModel、MomentsPanel、[MomentsComposer.swift](../../ios/App/MomentsComposer.swift) | 部分 / **D1**：`moments/MomentsWritePanels.kt` 富内容发表（链接/文章/音乐/听一听/小程序/视频号）+ 可见范围/位置已接；实际发送未在线验，全 contentStyle 未齐 | [ ] 每种 contentStyle 分别对照 fixture/真机；可解析卡片不等于可运行所有目标 |
| P05 | 点赞/取消赞、评论/回复、删本人评论、删本人动态并保留标注副本；MomentsPanel、NativeWorkspace、Rust moments | **D1**：`moments/MomentsWritePanels.kt`（点赞/评论/回复/删除）与 `MomentsInteractionsModel.kt` 已接入 `MomentsScreen`；未在线验收 | [ ] 权属/状态回读、部分失败、提交后离线与重复点击；与官方客户端对照 |
| P06 | 纯文、1–9 图、单视频发表、朋友/仅自己可见；MomentsComposer | **D1（注意死代码）**：`MomentsWritePanels.kt` 的可达 `MomentsComposerScreen`（支持富卡片+位置）已接；`moments/MomentsComposer.kt` 的 ledger/publisher 重载当前无调用方；未在线验收 | [ ] 图片顺序/视频封面/文本编码/可见性正确；取消与发布待核对锁不误解锁 |
| P07 | 互动收件箱、未读与全部已读/清空；MomentsPanel `MomentsInteractionsPanel`、NativeWorkspace | 部分 / **D1**：`MomentsWritePanels.kt` 的 `MomentsInteractionsInboxScreen` 已接入 `MomentsScreen`；`MomentsFeedReadState.kt` 源码存在但发现页红点接线在 `1e1cca60` 被移除；未在线验收 | [ ] 点赞/评论事件增量不重复提醒；可定位详情，清空只按本机语义 |

## 9. 云端收藏、本机收藏与笔记

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| F01 | 云收藏全量分页同步、停止/续传/防循环；[CloudFavoritesPanel.swift](../../ios/App/CloudFavoritesPanel.swift)、[FavoritesModel.swift](../../ios/App/FavoritesModel.swift) | 部分 / **D1**：`CloudFavoritesScreen` 分页/详情/创建/删除/编辑/标签/网页收藏/批量标签已接；全量断线续传仍部分，未在线验收 | [ ] opaque cursor、断线重启续传、删除同步、重复页与全量核对 |
| F02 | 类型/日期/标签/关键词筛选、摘要搜索、正文按需搜索最多12条且不持久化；同上 | 部分 / **D0**：已读取收藏的关键词/类型/标签筛选与日期显示已有；日期筛选控件与正文按需搜索未实现 | [ ] 筛选组合与日期边界；正文读取数量/取消；未同步内容不冒充全量搜索 |
| F03 | 缺失日期/标签/摘要批量补全；同上 | 未接入（**D0**） | [ ] 批量边界与进度、停止/恢复、失败单项提示 |
| F04 | 文字/网页/图片/视频/短视频/文件/SILK 原件校验下载与播放导出；CloudFavoritesPanel、FavoritesModel、WorkspaceMedia | **D1**：收藏媒体附件展示/下载（`CloudFavoritesScreen` 接 `fetchAsset`、`favorite_assets` 路径）已接；真实网络/导出未验 | [ ] 每类型源权限/摘要/长度、过期原件、流式大文件、正确 MIME |
| F05 | 收藏聊天记录、原顺序/外链确认/直属媒体；CloudFavoritesPanel、ForwardedPanels | 未接入 | [ ] 嵌套记录与原件路径不串项；只下载用户选择项目 |
| F06 | 新建/编辑文字网页收藏；聊天另存文字/网页/单聊原图原视频；[FavoritesPanel.swift](../../ios/App/FavoritesPanel.swift)、CloudFavoritesPanel | 部分 / **D1**：[CloudFavoriteCreate.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoriteCreate.kt) 纯文字新建 journal 已接；`CloudFavoritesScreen` 已接 `save_link`、编辑文字/链接（`edit_text`/`edit_link`）、标签批量；聊天另存由 `ChatScreen` 的 runFavorite 分发；未做在线 mutation 验收 | [ ] 预览确认与 read-back；云端写入一次提交、未知结果锁定核对 |
| F07 | 单条删除、批量 2–10 删除/追加标签；CloudFavoritesPanel、FavoritesModel | 部分 / **D1（入口注意）**：`CloudFavoritesScreen` 有单条删除/编辑/标签/批量标签入口；批量删除 UI 入口需核对，目录管理 `FavoriteCatalogScreen`/批量面板当前不可达；未在线验收 | [ ] 数量边界、每项回读、部分成功、不重复写入 |
| F08 | 云笔记结构化编辑：段落、链接、待办、分隔线、PDF、同账号位置卡；云收藏原件适配 | **D1**：[CloudNoteEditorScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudNoteEditorScreen.kt) + [FavoriteNotes.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/FavoriteNotes.kt) + `InboxController.uploadFavoriteNote` 已接云笔记块编辑/附件；未在线验收 | [ ] 读取→编辑→预览→发布→回读；原结构和附件关系保留；HEIC/MOV→JPEG/MP4 |
| F09 | 按账号本机收藏、笔记草稿；发布配置预检/预览确认；[FavoritesPanel.swift](../../ios/App/FavoritesPanel.swift)、FavoritesModel | **D1 / 接线缺失**：`favorites/local/`（`LocalFavoritesScreen`/`LocalFavoritesStore`/`ChatRecordFavoriteDialog`）源码存在，但 Me 页入口在 `1e1cca60` 被移除（当前不可达），聊天多选「存本机」未见入口；未真机验收 | [ ] 本机新增/编辑/删除/重启恢复；未点发布不写云端；切账号不串草稿 |

## 10. 通话、通知、后台与安全

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| V01 | 单聊语音/视频呼出、来电横幅、确认接听/拒绝、结束与结果；[WorkspaceCalls.swift](../../ios/App/WorkspaceCalls.swift)、[CallFeatureUI.swift](../../ios/App/CallFeatureUI.swift) | **D1**：`call/CallController.kt` + `call/CallScreen.kt` + 来电通知（`NotificationCenter.postIncomingCallNotification`）与 Telecom ConnectionService 已接；旧 `calls/` 0 引用遗留包（含 `calls/CallRequests.kt`）已由 Track 1 删除；未双真机验收 | [ ] 双真机互通；忙线、取消、超时、远端挂断与权限拒绝 |
| V02 | 麦克风采集、音频播放、静音/扬声器/耳机路由；[CallDeviceAudio.swift](../../ios/App/CallDeviceAudio.swift)、Rust call_audio | **D1**：`call/CallAudioEngine.kt`（AudioRecord/Track、AEC/NS、路由/蓝牙/静音）与 `call_bridge.c` 已接；未双真机验 | [ ] AudioRecord/Track 或等效实时链路；回声、蓝牙、音频焦点、中断与 generation 隔离 |
| V03 | 视频解码显示、摄像头采集编码/开关/切换与关键帧；[CallVideo.swift](../../ios/App/CallVideo.swift)、[CallVideoSender.swift](../../ios/App/CallVideoSender.swift) | **D1**：`call/CallVideoEngine.kt`（Camera2+MediaCodec H.264/HEVC）与 `call_bridge.c` 实时视频桥已接；Track 1 补齐视频流详情与 signal refcount JNI；未双真机验 | [ ] MediaCodec/Camera 路径、旋转/镜像、前后台、重连关键帧、资源释放 |
| V04 | 群语音/视频创建、加入、邀请成员、名册与多轨显示；CallFeatureUI、WorkspaceCalls | **D1**：`CallController` 的 `create_conference`/`join_conference` 与 `CallNative` conference grid 已接；未验收 | [ ] 多人不同版本、角色/成员变化、只语音/观看视频、个别轨失败 |
| V05 | 应用内悬浮/全屏/停靠/系统画中画与通话中聊天；CallFeatureUI、WorkspaceCalls | 部分 / **D1 + 接线缺口**：`MainActivity.enterCallPictureInPicture`、`supportsPictureInPicture=true`、悬浮球/停靠/全屏源码已接；Track 1 已删除 0 引用且未注册的 `calls/video/CallVideoForegroundService.kt`，PiP 后台前台服务保活仍缺（后续需补注册+启停+真机验收） | [ ] Android PiP/前台服务等价行为；导航/旋转/锁屏不意外结束或泄漏画面 |
| N01 | 前台横幅、声音开关、阅读中/静音会话/已读抑制、节流；[WorkspaceNotifications.swift](../../ios/App/WorkspaceNotifications.swift)、[MessageAlertPolicy.swift](../../ios/CoreModules/Sources/ChatCore/MessageAlertPolicy.swift)、SyncActivity | **D1**：`notifications/NotificationCenter.kt` + `notifications/LiteTalkSyncService.kt` 已接消息/来电/同步通知；旧 `notify/MessageAlerts.kt`、`notify/MessageNotifier.kt` 等 0 引用遗留包及其测试已由 Track 1 删除；未真机/在线验收 | [ ] 已提交消息驱动提醒；不重复通知历史；Android channel/DND/音量策略实际验证 |
| N02 | 系统权限面板/测试通知、角标、通知点击定位与快捷回复；[MessageNotificationsUI.swift](../../ios/App/MessageNotificationsUI.swift)、XiaoeMeiApp | 部分 / **D1**：设置页权限状态/系统设置跳转与 `NotificationCenter` 渠道/测试通知/点击 PendingIntent 已接；快捷回复/角标等仍未实现，未真机验收 | [ ] 权限拒绝/关闭 channel、锁屏隐藏内容、PendingIntent 账号隔离、回复再次确认目标 |
| N03 | 后台现有连接 passive push/heartbeat、低电量/锁屏受保护数据处理；WorkspaceNotifications、WorkspaceReception、NativeWorkspace | 部分 / **D1 + 缺口**：`LiteTalkSyncService`（dataSync 前台服务，用户可在设置开启，约 15 秒被动心跳）已在 Manifest 注册；旧 `notify/ReceiveService.kt` 等未注册/无调用 0 引用遗留包已由 Track 1 删除；无 FCM/厂商推送，离开前台仍暂停会话 | [ ] 前台服务类型/常驻通知与用户控制、Doze/省电/厂商限制/断网；不承诺无限后台收信 |
| Q01 | 普通/私密模式、一对一公钥配对卡/QR/指纹、导入核验；[PrivateConversationUI.swift](../../ios/App/PrivateConversationUI.swift)、[PrivateMessageCodec.swift](../../ios/App/PrivateMessageCodec.swift) | **D1/D2**：`privatechat/PrivateMessageCodec.kt`/`PrivateMessageVault.kt`/`PrivateChatScreen.kt` 已接（XME1 配对卡/HPKE/P-256/Keystore/Biometric）；`PrivateMessageCodecInteropTest` 为宿主测试，未在线互发验收 | [ ] Android↔iOS 双向协议互通；错误对端、重置与旧卡拒绝 |
| Q02 | 私密文字/图/视频/语音/表情/文件封装 `.xmepriv`；PrivateMessageCodec、[PrivateMessageVault.swift](../../ios/App/PrivateMessageVault.swift) | **D1/D2**：codec 源码已接，互操作向量宿主测试存在；在线互发未验 | [ ] P256/封装/序列化精确兼容；maxEnvelope 16MiB、maxPayload 15MiB、256KiB chunk 边界；损坏/错误配对拒绝 |
| Q03 | 私密本机密封、解锁/重锁、撤回/重试、生物识别销毁本机记录与配对；PrivateConversationUI、PrivateMessageVault | **D1**：`PrivateMessageVault.kt`/`PrivateChatScreen.kt` Keystore 密封+生物识别销毁源码已接；未真机验 | [ ] BiometricPrompt/Keystore；后台锁定；销毁失败一致性；不能删除对方副本 |
| Q04 | App switcher 隐私遮罩、受保护数据不可用时暂停、账号隔离；[AppSwitcherPrivacy.swift](../../ios/App/AppSwitcherPrivacy.swift)、NativeWorkspace | 部分：登录与 inbox 锁屏暂停；无完整遮罩 | [ ] 最近任务缩略图/截屏策略；密钥/通知/临时预览与明文日志检查 |
| Q05 | 网络目标、原件来源、句柄/取消与会话 lease 生命周期；[NativeLink.swift](../../ios/App/NativeLink.swift)、[RustSession.swift](../../ios/CoreModules/Sources/WeChatTransport/RustSession.swift)、[SpecializedOperations.swift](../../ios/CoreModules/Sources/WeChatTransport/SpecializedOperations.swift) | 部分：RustSession生命周期锁、generation/featureCall lease、MediaNative受控transfer与当前消息回查已有；推送/实时端口及长期并发仍待验 | [ ] 取消/close/回调并发压力；过期会话不能写入新账号；media 队列不阻塞控制链路 |

## 11. 支付与鉴权网页

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| W01 | 红包卡片、领取前检查、拆开、详情/刷新；[PaymentPanels.swift](../../ios/App/PaymentPanels.swift)、NativeWorkspace、Rust payments 扩展 | **D1**：`payment/PaymentPanels.kt` + `PaymentStore.kt` 已接红包 check/open/detail 与本地 `PaymentActionJournal`；旧 `payments/` 0 引用遗留包（`PaymentCards`/`PaymentDetailDialog`/`PaymentRequests` 等）已由 Track 1 删除；未真机/在线回读验收 | [ ] 已领取/过期/他人红包/群红包；真实授权账号一次操作与回读，明确待核对结果 |
| W02 | 转账卡片、查询、收款、退还确认、事件驱动只读状态；PaymentPanels | **D1**：`PaymentPanels.kt` 已接 `transfer_query`/`transfer_action`（收款/退还）；未在线验 | [ ] 接收方、金额和状态准确；已收款/过期/退还；不得把 UI 点击当服务端成功 |
| W03 | 本机 WCPaySign 密钥设置/校验/恢复默认；PaymentPanels `WCPaySignKeySettingsRow` | **D1**：`WCPaySignKeyStore`（Keystore AES-GCM）已接入 `PaymentPanels.kt` `PaymentServicesScreen`；密钥不落日志/账号隔离未真机验 | [ ] 32位十六进制输入、安全存储、账号作用域核对、不出日志 |
| W04 | 群收款说明和未知支付内容降级；PaymentPanels | 部分 / **D1**：`PaymentPanels.kt` 已接 `group_aa_detail` 查询与支付类型文字降级；完整群收款说明/所有业务动作未全，未在线验收 | [ ] 支持动作与只读说明明确；不外推“发红包/主动转账/完整钱包”能力 |
| W05 | GetA8Key 五路由、鉴权 WebView、UA/重定向 headers/WeixinJSBridge；[WeChatWebViewerCore.swift](../../ios/CoreModules/Sources/ChatCore/WeChatWebViewerCore.swift) | **D1**：[webview/WeChatWebViewer.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/webview/WeChatWebViewer.kt) + [web/](../../android/app/src/main/java/dev/agentwechat/litetalk/web/)（WebPolicy/WebNavigation/WebA8KeyRequests）双轨保留（Track 1 未破坏性合并）已接 A8Key/UA/JSBridge/重定向；未真机验 | [ ] minor/mp/pay/general/3rd 分别核验；Android WebView 登录态、跳转、TLS 与 cookie 范围 |
| W06 | 聊天/朋友圈/本机收藏/云收藏/合并转发统一网页入口；LinkPanels、MomentsPanel、FavoritesPanel、CloudFavoritesPanel、ForwardedPanels | 部分 / **D1**：`WorkspaceShell` 全局 `WeChatWebViewerScreen` 与 ChatScreen/Moments/TopStory 网页入口已接；收藏/转发全部统一入口仍待核对，未真机验 | [ ] 默认站内打开；公众号阅读/点赞/评论真机验证；不支持链接有明确降级 |

## 12. Rust / 平台桥接交付边界

权威清单为 [ProtocolBridge.h](../../ios/App/ProtocolBridge.h)、[session_ffi.rs](../../rust/crates/protocol-bridge/src/session_ffi.rs)、[session_ffi_moments.rs](../../rust/crates/protocol-bridge/src/session_ffi_moments.rs) 和 iOS 的 SpecializedOperations。Android `XmNative` 的早期注释所说“通用 JSON 暴露完整协议”只覆盖 `Request` 控制面；以下专用接口必须独立绑定，不能把大文件、二进制音视频或回调塞进 2MiB JSON 回复路径。

| 桥接族 | 必须保持的契约 | Android 现状 / 验收 |
| --- | --- | --- |
| JSON 控制请求 | `xm_session_call` / `xm_session_call_forwarded`、账号与 generation；普通 request 64KiB、reply 2MiB；转发等有独立上限 | **D1**：基本 call、foreground generation、text client ID 已有，`call_bridge.c` 已包装 `xm_session_call_forwarded`（Track 1 补齐）；[ ] 按动作边界与错误码验证，不放宽全局大小掩盖问题 |
| 路由/授权 | prepare/refresh/is_direct/coverage/probe/profiles_match、direct_route 的原 vault binding | **D1/D0**：discovery/new 与既有管理接口已接入（`AccountConnectionPanels` 走 `refreshDirectProfile`/`directRouteCoverage`/`probeDirectRoutes`）；Track 1 新增 `prepare_direct_profile`/`is_direct_profile`/`new_with_direct_route` 仅 JNI/RustSession 包装、当前无生产调用点（D0）；原槽不变性未真机验；[ ] 真机网络切换验证 |
| FD 传输 | `xm_file_transfer_new/cancel/progress/free`、`send_file_from_fd`、`send_original_picture/video`、各 `fetch_*_into` | **D1**：`MediaNative.Transfer`、file/video/original-picture fetchInto、`media_bridge.c`、`upload_push_bridge.c`（send_picture/video/original/voice/file/from_fd/sticker）与 `xm_session_fetch_file_into_bounded`（32MiB）/MessageFileReader/SAF 接线已包装；Track 1 补齐朋友圈/视频流等 fetch；仅宿主构建/单测验证；[ ] FD 所有权、取消、落盘 journal、短写/磁盘满、检查摘要 |
| 图片/音频/表情 | send_picture/video/voice/sticker、fetch_voice/sticker/library/pack、decode_imported_silk、make/save_prepared_sticker、preview/reservation/eligibility | **D1**：picture/voice preview、upload_push_bridge 媒体/表情发送、SILK/PCM 编解码已接；MediaReader 仍仅开放静态图/WAVE；未真机验；[ ] 二进制边界、状态/trace、临时内存释放 |
| 朋友圈媒体 | prepare_moments_media → 独立 job_into → job_free、publish_moment | **D1**：Track 1 已包装 `xm_session_prepare_moments_media` / `xm_moments_media_job_into`（Android 流式路径；`fetch_moments_into` 仅旧 fetchInto kind 3）/ `publishMoment`；`MomentsMediaReceipt` 除校验回执字段外，`InboxController` 落地文件后独立重算并比对 `sha256`（不匹配拒绝缓存）；[ ] admission 与独立下载队列、one-shot/job 生命周期真机验证 |
| 收信唤醒 | push_foreground、set_push_wake、take_push_events、passive_push、network_path、update_push_cursor、scene_parked、drain_push | **D1（既有）/D0（Track 1 新增）**：既有 `takePushEvents`/`drainPush` 由 `InboxController` 生产消费；Track 1 新增 `xm_session_set_push_wake`（`jni_bridge.c`）与 deferred 重投影仅有 JNI/RustSession 包装、当前无生产调用点（D0），`g_wake[8]` 由 `pthread_mutex_t` 保护；跨 JNI 线程/关闭回调边界未真机验；[ ] 回调 attach/detach、关闭后不回调、无电量忙轮询 |
| 实时通话 | take_call_audio/video/conference_video；audio render/capture/mute/generation；video pop/free/watch/resync/camera 与 conference tracks/identity | **D1**：`call_bridge.c` + `CallNative` 已包装 audio/video/conference/identity；Track 1 补齐视频流详情与 signal refcount（**`openVideoStream` 等仅包装、无产品播放器调用点，D0 接线缺口**；错误缓冲已清空+补 NUL、`VideoStreamFailure.reason` 拒绝无终止符短写）；未真机；[ ] 端口生命周期和实时线程；native frame 确保一次释放 |
| 宿主回调 | `xm_vault_*` 与 `xm_decode_wxgf_still` | 已有基础；[ ] 不能因为两个回调通过就宣称全部平台接口可用 |
| 模型/本机逻辑 | ChatCore 的身份、提醒、窗口、接收调度；ChatStorage 的 SQLite/缓存索引 | **D1**：Android 已有 SQLite MessageStore、composer、richtext、mediacache、mentions、有界远程图片缓存等；仍非 ChatCore 等价完整实现，未真机；[ ] 共用 Fixtures 的序列化/策略/投影金样对照 |

## 13. 真机矩阵与发布门槛

所有模块至少保存：commit / APK 版本、设备和 API、账号类别、操作步骤、期望/实际、脱敏日志或录屏、失败与未测项。测试账号不得把真实凭据、私密明文、支付密钥或扫码授权码写入文档。

- [ ] Android 最低支持 API、当前 target/API、多厂商 arm64；x86_64 如宣称支持须单独运行，不能只看交叉编译。
- [ ] iOS↔Android 与 Android↔官方微信互通；单聊、群、企业联系人、公众号分别覆盖。
- [ ] 冷启动、force-stop 后手动启动、进程回收、覆盖升级、旋转/折叠/分屏、锁屏/解锁。
- [ ] Wi-Fi↔蜂窝、VPN/Fake-IP、DNS 更新、飞行模式、限速/超时、流量计费变化。
- [ ] 通知权限拒绝、channel 关闭、DND、铃声静音、锁屏隐私；蓝牙/有线耳机/音频焦点。
- [ ] 大历史/高消息速率、长文本/富内容/大文件/多媒体组、内存压力/磁盘满、损坏与截断媒体。
- [ ] 在线写入逐类核验：好友、群管理、发送/撤回/转发、朋友圈、云收藏、红包、收款/退还；必须比较服务端/官方端结果与本机回读。
- [ ] 保留已有有效授权时使用覆盖安装；Android README 提醒 connected-test 任务可能卸载重装，验证优先独立测试应用 ID / 专用设备，不能损坏用户授权。
- [ ] 端到端检查不能只用 fixture、空 sync 或原始 JSON 回包替代真实 UI、数据库与重启恢复。

README 明确指出 iOS 的云收藏写入、朋友圈发表/删除、红包/转账与拍一拍在线写入，以及静音声音行为仍待真机验收。移植这些代码后，Android 和 iOS 的相应结果都需要新证据；不能继承“iOS 已完全验收”的假设。Android 后台能力受系统和厂商约束，前台服务/推送 hint 是否采用须由实际实现与验收决定，声明权限或路线图不算实现。

## 14. 源模块覆盖与尚未确认的边界

本次 Android 增量源码入口（便于核对表内状态）：

- 导航与只读页：[InboxScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt)、[ContactsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactsScreen.kt)、[CloudFavoritesScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoritesScreen.kt)、[MomentsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsScreen.kt)。这些入口已接入；作者页由 [MomentsAuthorState.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsAuthorState.kt) 接只读分页，纯文字收藏新建由独立journal控制，均未通过在线内容/写入验收。
- 本机聊天/搜索：[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt)、[MessageStore.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/storage/MessageStore.kt)、[MessageSearchScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/search/MessageSearchScreen.kt)、[MessageContent.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/MessageContent.kt)。卡片文字是惰性展示，不能等同卡片关联媒体/业务能力完成。
- 外观与账号：[SettingsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/SettingsScreen.kt)、[AppPreferences.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AppPreferences.kt)、[AccountsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountsScreen.kt)。账号备注只在本机显示，不修改微信昵称。
- 有限媒体读取：[MediaNative.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/MediaNative.kt)、[MediaReader.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/MediaReader.kt)、[MediaPreviewDialog.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/MediaPreviewDialog.kt)。图片只允许静态有界预览，语音只允许已完成的有界WAVE；读取前后校验当前账号/会话并回查数据库消息，弹窗退出/取消释放预算。普通文件另已接有界读取/SAF UI，相关回归已真机通过；原图/视频只读FD桥不等同产品流程完成，网络下载尚无本轮成功证据。
- 聊天动作与输入指示：[ChatActionRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatActionRequests.kt)、[MessageActionState.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/MessageActionState.kt)、[TypingIndicatorController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/TypingIndicatorController.kt)。转发/收藏/撤回/引用的请求构造与可用性判定在此；「正在输入」走 Rust 核心的 `send_typing`，`ios/` 下没有对应产品 UI，因此它是 Android 端新增能力而非 iOS 对齐项，同样没有在线投递验收。

上表逐组覆盖 `ios/App` 的产品源文件；以下辅助模型/模块已纳入相应编号，避免只清点可见页面：

| 源文件或模块 | 对应编号 / 作用 |
| --- | --- |
| AccountConnection、DirectPhoneSetup、NativePairingWindow、ConnectionSettingsUI | A04–A10：配对、授权、路由、账号与存储/媒体设置 |
| XiaoeMeiApp、AppAppearance、AppSwitcherPrivacy | A01–A03、N02、Q04：导航、外观、通知入口、隐私 |
| DemoStore、SQLiteInbox、LocalConversationReader、LocalArchiveReader、OfflineTimelineFixture、LocalPerformance | R02–R10、M06：状态、历史/归档、离线测试数据与性能；fixture 不是在线功能 |
| NativeWorkspace、NativeLink、WorkspaceReception、WorkspaceDirectory、WorkspaceMedia、WorkspaceNotifications、WorkspaceCalls | 各业务状态入口及 R01、N、V、Q05；Kotlin 需保留 lease / generation 安全边界 |
| ChatConversationUI、ChatComposerLayout、ChatDisplay、MessageCardTile、RichMessageContentView、MathFormulaView、TextOutbox | R、S：时间线、输入、解析、展示、发送与回执 |
| AttachmentModel、PictureModel、VideoModel、VoiceModel、VoicePanels、ConversationMediaShelf、PhotosMediaExport、BatchExportPanel | S04–S07、S19、M01–M08：选择/传输/浏览/导出 |
| ForwardedModel、ForwardedPanels、LinkPanels、ContactCardPickerSheet、GroupNotePanels、PaymentPanels | S09–S15、W：卡片、转发、群接龙、支付和网页 |
| DirectoryModel、ContactsFeatureUI、ContactRemarkPanel、ContactPrivacyPanel、ContactRemovalPanel、FriendRequests、FriendRequestPanel、IncomingFriendsPanel、GroupCreationPanel、GroupManagementPanel、GroupQRCodeSheet、ThreadPreferencesPanel | C、G：目录/好友/群与设置模型和页面 |
| StickerModel、StickerPanels、StickerLibrary、StickerLibraryPanels、StickerPackCache、StickerMaker、StickerMakerPanel | S08、M09–M10：表情资产、制作与缓存 |
| MomentsModel、MomentsPanel、MomentsMedia、MomentsComposer | P01–P07：动态/互动/媒体与发布 |
| FavoritesModel、FavoritesPanel、CloudFavoritesPanel | F01–F09：云收藏、本机收藏和笔记 |
| PrivateMessageCodec、PrivateMessageVault、PrivateConversationUI | Q01–Q03：跨端格式、密封与会话 UI |
| CallDeviceAudio、CallVideo、CallVideoSender、CallFeatureUI | V01–V05：系统音视频和通话 UI |
| MessageNotificationsUI、SyncActivity、TaskActivity、LocalMentionHistory | R09、M07、N：提醒、活动、任务及提及记录 |
| CoreModules/ChatCore：MessageAlertPolicy、MessageIdentity、ReceiveSchedule、TimelineWindow、WeChatWebViewerCore | R01/R03/R06、N01、W05：纯策略及网页实现不能只绑定 Rust |
| CoreModules/ChatStorage：SQLiteConnection、MediaCacheIndex；WeChatTransport：RustSession、ReceiveCommand、ForegroundReceiveWake、SpecializedOperations | R02、M06、Q05、第12节：数据库、缓存、接收与专用 ABI |

尚未确认 / 不能外推的范围：

1. TextOutbox / DemoStore 保留 `KeywordForwardRule`、Webhook receipt 等模型，Rust provisioning 也有 keyword webhook / summary URL 字段；本次没有找到完整可达的关键词自动转发、Webhook 或模型摘要产品 UI / 运行链路。记为**待确认**，不能据模型宣称 iOS 或 Android 有完整自动化功能，也不能擅自发送外部内容。
2. 当前 iOS 支付主要是收到卡片后的领取/查询/收款/退还和群收款说明；未证明主动发红包、主动转账、钱包余额或银行卡管理属于当前可用功能。
3. 链接、小程序、视频号直播等“可解析/可展示/可发布卡片”与“原生执行目标应用/直播播放”须分别验收；未支持动作应沿用 iOS 降级语义。
4. 未把可行性报告提及的 App Intents 等系统能力视作已完成产品入口；若后续发现 entitlement、target 或独立入口，应补源码证据和验收项。
5. 本文件基于盘点时 Android 源码快照。并行实现、后续新增模块或协议变更必须更新对应状态和验证记录，不能保留过时的“未接入”或仅靠开发口述改成“完成”。

## 15. 2026-12-20 合并 dev2ios 后的增量缺口（历史快照）

> **当前口径（2026-12-26 集成快照）**：本节保留 2026-12-20 合并时点的缺口清单，仅作历史对照。后续 12-21 批次与 12-22～26（Build 145、Track 1–3）已把其中大部分领域源码接入（通常为 **D1**，尚无当前 HEAD 真机/在线验收）。旧句「以下状态均为未接入」「Android 的通话、群管理、支付、私密会话、表情、媒体发送、后台通知仍未接入」已不成立；逐项当前状态见下表新增的「2026-12-26 当前状态」列与第 2 节。仍真缺的项（PiliPlus gRPC、小程序双线程/WebGL/RTMP/原生 map/云数据库 Watch、系统扩展等）保留为 **D0**。

2026-12-20 解决 PR #2 冲突并合并 `origin/dev2ios`（merge c8a98bdb；随后 aa85ad45 把 `Extensions/` 移入 `ios/` 以匹配 Xcode 工程路径）。合并后 iOS 非测试 Swift 201 文件 212,583 行（其中 `ios/App` 113 文件），Android 65 个 Kotlin 文件 20,827 行。dev2ios 新增 176 个非测试 Swift 文件（约 +148k 行）、13 个 protocol-bridge 新源文件和新 crate `rust/crates/wechat-ext-miniprogram`。合并后 `cargo test --workspace` 796 项通过；Android assembleDebug/assembleDebugAndroidTest 成功；34 套 351 项 instrument 在 RFCW70RX3VA 通过。Android 本轮唯一源码适配是 `send_typing` 契约（`thread_id` 字段、`typing_status` 回执）。

本轮在 `android/app/src/main` 全量关键词检索（miniprogram、piliplus、send_picture、send_video、send_voice、send_sticker、red_packet、WebView、OCR、NotificationChannel 等均 0 命中），并对照 `session_ffi::Request`：合并新增 20 个 variant，Android 的 17 个 action 中 0 个引用它们。以下为 2026-12-20 时点新出现的功能面与当时状态（均为「未接入」，历史快照，不是当前状态）：

| 增量领域 | iOS / 共享 Rust 新实现（合并后） | Android 现状（2026-12-20 历史快照） | 2026-12-26 集成后当前状态 |
| --- | --- | --- | --- |
| 小程序 / 小游戏运行时 | `ios/CoreModules/Sources/ChatCore` 下 MiniProgram* + MiniGame* 69 文件 42,093 行，另有 MiniProgramBuiltIns 内建小程序 55 文件；新 crate `rust/crates/wechat-ext-miniprogram`；`session_ffi_miniprogram.rs`、`miniprogram_card.rs`；`ios/App/MiniProgramPanels.swift` 2,298 行 | 未接入：0 命中；8 个 `mini_program_*` action 未包装（launch / asset / bridge / search / usage / attr 等） | **D1**：单 WebView 宿主（`miniprogram/`）已接 launch/asset/bridge/设备 API/`wx.cloud`（CRUD/云函数/临时文件 URL）；Track 3 补齐内置离线资产（寂静地球 3 文件 / 更好生活指南 52 文件，资产 3,248,875 B 未压缩、APK 内压缩 1,547,512 B，`https://appassets.androidplatform.net/miniprogram/` 安全域）与 4 类不支持能力显式降级；第二轮修复补同步 `getSystemInfoSync`/storage JS API 与 JSON 类型保持（`invokeSync`）、`onPageStarted` 提前注入、运行时小程序拒绝本地资产、错误重试前 teardown、严格 UTF-8 路径解码；**D0**：双线程逻辑/渲染隔离、WebGL 小游戏、RTMP 推流、原生地图/相机覆盖层、云数据库实时 Watch；未真机 |
| PiliPlus 页签 | `ios/App/PiliPlus*.swift` 17 文件 28,763 行（API、Protobuf/gRPC、播放器、PGC、动态、设置、分享） | 未接入 | **D1**：可达 `PiliPlusTabScreen` 原生 Compose 客户端（推荐/热门/番剧/直播/专栏/动态/私信/搜索/登录/设置/离线缓存/DLNA）；**Media3/ExoPlayer 1.5.1** 可达播放支持 B 站 DASH 直链分轨（`.m4s` 等，用 `ProgressiveMediaSource` 分别承载再 `MergingMediaSource` 合并；**不是** MPD，只有真 `.mpd` 才用 `DashMediaSource`、未实现 B 站 MPD 清单支持）、durl/`streamUrl` 失败回退、直播 HLS/FLV 分类、本地文件、倍速/弹幕/睡眠定时（直播弹幕动画窗口取 `danmakuSpeed`；倍速与睡眠定时为会话内内存态，持久化的是播放器/弹幕/手势/省流设置）；播放失败在视频页展示并可重试/网页播放；HTTP 数据源已禁用跨协议重定向（Cookie/Referer 不随 https→http 降级），旧 PiliPlus API 仅手动跟随经校验的 HTTPS 重定向且跨源剥离 Cookie。可达搜索为旧 `PiliPlusTabScreen` 四页签（视频/直播/番剧/专栏）、固定第 1 页、非 WBI 搜索 endpoint；可达设置对话框的默认清晰度/弹幕/睡眠/过滤等生效，手势开关控制播放器触摸隐藏/自动隐藏，省流开关将清晰度压至 ≤480P（qn≤32）并选低带宽轨。新 `PiliPrefs` 默认清晰度已统一到 `pili_player_default_qn`（旧 `default_qn` 仅迁移）；远程图片缓存手动逐跳跟随重定向并逐跳校验 HTTPS/主机（`BoundedRemoteImages.fetchBoundedWithFetcher` 假 opener 单测覆盖 301/302 https→https、相对 Location、https→http 拒绝、非 http scheme、跳数超限/体量上限）。**D0 不可达**：六页签分页 WBI 搜索（`PiliPlusSearchScreen`）与新高阶设置页（`PiliPlusSettings`）位于无调用方的 `PiliPlusTab` 新栈中；新旧两套 PiliPlus 子系统未在本轮合并（L14 后续）。协议层不引 gRPC（REST+JSON/轻量 Protobuf 弹幕读取器）；评论翻译/搜索留后续；未真机/在线验收 |
| 视频号、看一看、听一听、微信状态、位置共享 | TextStatusAndTingPanels.swift 7,340 行、FinderAndUtilitiesPanels.swift 5,223 行、TopStoryPanel.swift 1,901 行、VideoStreaming.swift 446 行、LocationAndTrackRoomPanels.swift 512 行；`video_stream.rs`、`session_ffi_video.rs` | 未接入（只有消息卡片文字投影） | **D1**：discover/workspace 内嵌 `TopStoryScreen`/`GlobalSearchScreen`、`FinderVideoStreamPlayer`（前缀实时解密边下边播）、`channels/ChannelsPlayback` 等已接；Track 1 JNI 补齐视频流详情与 signal refcount；部分独立面板（`TopStoryPanel`、`GlobalSearchPanel`）入口不可达；未真机/在线验收 |
| 公众号 / 服务号 hub、文章阅读与搜索 | OfficialAccountsAndSearchPanels.swift 4,495 行、OfficialAccountsHub.swift 519 行；ChatCore 的 OfficialArticleReader.swift、WeChatWebViewerTools.swift | 未接入 | **D1**：`webview/OfficialAccountsScreen.kt`、`webview/WeChatWebViewer.kt` 与 `web/`（WebPolicy/WebNavigation/WebA8KeyRequests）双轨保留（Track 1 未做破坏性单轨合并），GetA8Key/WeixinJSBridge 已接；未真机/在线验收 |
| 通讯录增强 | ContactsHome.swift 556 行、ContactLabelsUI.swift 442 行、DirectoryToolsPanel.swift 1,446 行；新 Rust `directory_tools` / `edit_directory` action | 未接入（Android 仅有只读目录） | **D1**：`contacts/ContactsWritePanels.kt`、`GroupManagementPanels.kt`、`FriendRequests.kt`、`IncomingFriendsPanel.kt`、`GroupCreationDialog.kt` 等已接好友/联系人写/群管理；未在线验收 |
| 个人资料 / 在线设备 / 扫码 | ProfileAndOnlineDevicesPanels.swift 2,531 行、QRScannerAndPersonalQR.swift 1,984 行 | 未接入 | 部分 **D1**：`scanner/`、资料/设备与账号连接面板已接基础；Track 1 未合并新的扫码 UI 接线，扫码仅保留既有 Camera2+ZXing/相册识码基础；未真机验收 |
| 翻译与 OCR | MessageTranslateAndOCR.swift 601 行；wechat-ext-compat 的 msg_translate.rs、voice_trans.rs | 未接入（只有纯文本消息） | **D1/D2**：消息翻译面板与远程 `ocr_image`/`voice_transcribe` 已接；端侧离线中文 OCR（`com.google.mlkit:text-recognition-chinese:16.0.1`，未压缩约 13.0 MiB，APK 内压缩 12.42 MiB）+ 一键翻译已接入可达路径：聊天长按图片 OCR 本地优先（`ChatImageOcrPolicy` + `MlKitChineseImageOcrEngine`），本地不可用/失败/超时给出明确提示并允许用户显式改用远程 `ocr_image`（会上传图片）；`TranslatePanel` 经设置页「翻译与图片 OCR」可达并带返回；修复 `TranslatePanel` 单 `ocrJob` 代际竞态/翻译中编辑覆盖、位图替换/清除/dispose 回收、超时/取消关闭 ML Kit recognizer（`OcrTaskRunner` fake 回调单测覆盖超时/协程取消仅关闭一次与迟到回调）、EXIF 5/7 矩阵次序、EXIF OOM 明确失败提示；含缺失运行时如实降级；宿主机测覆盖，未真机/在线验收 |
| 云笔记 / 云收藏媒体 | CloudNoteEditor.swift 1,173 行、CloudFavoriteMedia.swift 418 行；favorite_assets.rs、favorite_chat.rs、favorite_notes.rs、favorite_tags.rs；`cloud_favorite_catalog` action | 未接入（Android 云收藏只有分页只读与文字新建） | **D1**：`favorites/CloudNoteEditorScreen.kt`、`FavoriteNotes.kt`、`CloudFavoritesScreen.kt`（附件/搜索/标签/编辑/网页保存）已接；未在线验收 |
| 发现页 / 工具 / 功能桥 | DiscoverAndMeTabs.swift 421 行、MobileFeaturesBridge.swift 1,927 行 | 未接入；20 个新 Request 中 cloud_favorite_catalog、moment_notices_read、mobile_feature、red_packet、renew_rejected、reject_incoming_friend、reply_incoming_friend、send_mini_program_card、take_typing_pushes、call_diagnostics 等 0 引用 | **D1**：`mobile_feature`、`red_packet`、好友申请、小程序卡片、typing 推送等大部分已接入 discover/workspace/payment/contacts；部分独立面板入口在 `1e1cca60` 后不可达（`FavoriteCatalogScreen`、`LocalFavoritesScreen`、`EmojiStorePanel`、`MeServicesPanel`、`TopStoryPanel`、`GlobalSearchPanel`、`StickerHost` 等）；未真机/在线验收 |
| 系统扩展 | `ios/Extensions/XiaoeMeiShareExtension`、`XiaoeMeiWidgetExtension`（分享扩展与小组件） | 无 Android 等价入口 | **D0**：仍无 Android 分享扩展/桌面小组件等价入口 |

另外，dev2ios 与上游 4.8.0 同步带来的通话路由 / voipmt 群呼、撤回后重新编辑、联系人资料回填等仍属第 7、10 节已记的既有缺口（12-20 时点 Android 的通话、群管理、支付、私密会话、表情、媒体发送、后台通知尚未接入；12-21 批次与 Track 1–3 已补齐源码，见第 2 节当前状态与 §18–§20，但仍均为 D1 且未真机/在线验收）。Android 的出站 typing 已按新契约接线（thread_id；返回 typing_status）；入站 typing 的 `take_typing_pushes` 在合并中用空 shim 保持编译，没有实际推送来源。

本节只保留 12-20 时点的缺口规模历史记录；第 1–14 节已按 2026-12-26 合入后源码逐行更新为 D0/D1/D2/D3 口径，后续每一项仍需对应真机与在线证据才能勾选验收框。

## 16. 2026-12-21 第 4 批 & 第 5 批 Android 对齐源码落地（落地时点未编译；后续 M26 只覆盖当时快照，待设备复验）

本次在 `android/` 源码树新增并接线了第 4 批（鉴权网页/公众号、支付、端到端私密聊天、局域网聊天迁移）与第 5 批（1:1 音视频通话 + 画中画、发现/我生态中心、小程序运行时、PiliPlus 页签及五栏导航对齐）的 Kotlin/Compose 与 C11 JNI 实现。落地时点容器未安装 JDK / Android SDK / NDK / Rust 工具链，**所有模块仅完成源码落地与静态检查，未在该时点执行 Gradle 编译、真机单测或在线联调，第 1–14 节对应验收复选框维持未勾选**。

> **当前口径（2026-12-26 第二轮修复快照）**：本表可达能力为 **D1 源码已接入**。2026-12-21 M26 的 61 套/734 项真机运行只覆盖当时快照，不覆盖本表；2026-12-22～26 与 Track 1–3 之后也未记录新的真机全量。仍然存在的接线 caveat：PiP 前台服务 `calls/video/CallVideoForegroundService` 落地时未注册、无调用方，Track 1 已删除该 0 引用文件，PiP 后台保活仍未补齐；`notify/ReceiveService` 未注册/无调用（Track 1 删除遗留包）；可达聊天迁移入口 `ChatMigrationScreen` 未消费 poll 的 messages/mediaImports、未写 MessageStore；小程序双线程/RTMP/WebGL/原生 map/云 DB Watch 仍缺；`MomentsComposer.kt` 重载无调用方；`EmojiStorePanel`/`MeServicesPanel`/`LocalFavoritesScreen`/`FavoriteCatalogScreen` 等独立面板入口当前不可达；PiliPlus 六页签分页 WBI 搜索与新高阶设置页（`PiliPlusTab`/`PiliPlusSearchScreen`/`PiliPlusSettings`）不可达（D0）；Track 1 新增 `setPushWake`/`releasePushWake`/`reprojectDeferred`/`prepareDirectProfile`/`isDirectProfile`/`openVideoStream` 仅 JNI/RustSession 包装、当前无生产调用点（D0）。本分支仅完成宿主构建/单测/androidTest 编译验证，真机与在线验收仍待执行。

| 批次 / 模块 | 新增 / 改造文件 | 已落地能力（源码级） | 待本地验证 |
| --- | --- | --- | --- |
| JNI 桥接与权限 | `cpp/call_bridge.c`、`cpp/CMakeLists.txt`、`native/CallNative.kt`、`native/RustSession.kt`、`AndroidManifest.xml` | 封装 `xm_session_call_forwarded`、`xm_session_suspend_for_call_pip`、`xm_session_take/restore/free_miniprogram`、`xm_call_audio_*`、`xm_call_video_*`、`xm_video_stream_*`；声明通话权限与 `supportsPictureInPicture="true"` | [ ] NDK 链接 `libxiaomei_protocol_bridge.a` 与全 ABI 编译通过 |
| 鉴权网页 & 公众号 | `webview/WeChatWebViewer.kt`、`webview/OfficialAccountsScreen.kt` | `web_a8key` 鉴权路由解析、站内 `WebView` + `WeixinJSBridge`、`biz_profile_v2` / `biz_follow` / `biz_menu_click` / `biz_search` 公众号中心 | [ ] A8Key 票据换取、重定向、公众号阅读与 JSBridge 真机验证 |
| 支付面板与服务 | `payment/PaymentStore.kt`、`payment/PaymentPanels.kt` | 红包（`check`/`open`/`detail`）、转账（`transfer_query`/`transfer_action`）、群 AA 详情、`WCPaySignKeyStore`（Keystore AES-GCM）、发票抬头与收货地址 | [ ] 真机红包/转账回读、密钥不落日志与账号隔离验证 |
| 端到端私密聊天 | `privatechat/PrivateMessageCodec.kt`、`PrivateMessageVault.kt`、`PrivateChatScreen.kt` | 兼容 iOS `XME1:` 配对卡与 P-256 HPKE Auth 模式 `.xmepriv` 封装、Keystore 密封存储、生物识别确认销毁本机记录 | [ ] Android↔iOS 双向加解密金样互通与 BiometricPrompt 验收 |
| 局域网聊天迁移 | `migration/ChatMigrationScreen.kt` | `migration_inspect_qr`/`resolve_qr`/`start`/`poll`/`cancel`/`accept_mobile` 与本机 IPv4 探测 | [ ] 真实局域网扫码导入聊天记录验证 |
| 1:1 音视频通话 & PiP | `call/CallAudioEngine.kt`、`CallVideoEngine.kt`、`CallController.kt`、`CallScreen.kt`、`MainActivity.kt` | 16kHz 单声道 20ms PCM16 全双工（AEC/NS + 路由）、Camera2 + MediaCodec H.264/HEVC 编解码、全屏/悬浮球/Android 系统画中画 | [ ] 双真机语音/视频互通、蓝牙/听筒/扬声器切换、PiP 后台保活 |
| 发现 & 我生态中心 | `discover/DiscoverEcosystemScreens.kt` | 发现（朋友圈、视频号、听一听、看一看、搜一搜、小程序、公众号、聊天迁移）、我（资料/二维码、微信状态、微信运动、卡包、支付服务、云收藏、设置） | [ ] 各 `mobile_feature` 在线响应字段与播放/互动联调 |
| 小程序运行时 | `miniprogram/MiniProgramRuntime.kt`、`MiniProgramScreen.kt` | 最近使用/搜索/手动 AppID/内置示例、启动进度轮询、`shouldInterceptRequest` 拦截虚拟域加载 `miniprogram_asset`、`miniprogram_bridge` JSAPI 桥；第二轮补同步 JS API/存储 JSON 类型/`onPageStarted` 注入/本地资产隔离/重试 teardown | [ ] 内置示例与线上 wxapkg 真机运行与重连恢复；同步桥与 WebView 拦截真机验证 |
| PiliPlus 页签 & 五栏壳 | `piliplus/PiliPlusApi.kt`、`PiliPlusTabScreen.kt`、`workspace/WorkspaceShell.kt`、`InboxScreen.kt`、`ChatScreen.kt`、`InboxController.kt` | 原生 Compose B 站客户端（推荐/热门/番剧/直播/搜索/我的、WBI 签名、扫码登录、弹幕播放、一键 `send_share` 分享到微信会话）；底部五栏对齐 **消息 / 通讯录 / 发现 / PiliPlus / 我** | [ ] `./gradlew assembleDebug`、B 站播放/扫码与微信卡片分享真机验证 |

## 17. 2026-12-21 第 1、2、3 批 Android 对齐源码落地（落地时点未编译；后续 M26 只覆盖当时快照，待设备复验）

本次在 `android/` 源码树补齐了第 1 批（聊天富媒体发送、语音录制、表情库、富卡片、群 @ 提醒、合并转发逐条阅读、翻译/OCR 与富文本解析）、第 2 批（好友发现与申请处理、联系人备注/标签/权限/拉黑与删除、建群与群管理、朋友圈发布与评论互动）及第 3 批（云笔记富文本编辑与云收藏附件/标签、Android 通知通道与前台被动推送保活、多账号连接诊断与防窥/语言偏好）的 Kotlin/Compose 与 C11 JNI 源码。落地时点容器无 JDK / Android SDK / NDK / Rust 工具链，**所有模块仅完成源码落地与静态检查，未在该时点执行 Gradle 编译、真机单测或在线联调，第 1–14 节对应验收复选框维持未勾选**。

> **当前口径（2026-12-26 第二轮修复快照）**：本表可达能力为 **D1 源码已接入**（可编译、宿主回归已跑，见 §18–§21），尚无当前 HEAD 真机/在线验收。注意：旧独立面板入口在 `1e1cca60` 被移除后仍不可达（`EmojiStorePanel`/`LocalFavoritesScreen`/`MeServicesPanel` 等），不得据源码存在宣称可达；本表第 1 批的 OCR 弹窗已本地优先并在本地不可用时允许用户显式降级远程 `ocr_image`，`TranslatePanel` 经设置页可达；Track 3 端侧 OCR/批量导出已在第二轮接线加固；Track 1 已删除 0 引用遗留 `notify/`、`calls/`、`payments/` 包（保留 `notifications/`、`call/`、`payment/`、`web/`、`webview/`、`scanner/`）。

| 批次 / 模块 | 新增 / 改造文件 | 已落地能力（源码级） | 待本地验证 |
| --- | --- | --- | --- |
| 上传 / 表情 / 推送 / 路由 JNI | `cpp/upload_push_bridge.c`、`cpp/CMakeLists.txt`、`native/UploadPushNative.kt`、`native/RustSession.kt`、`pyui/PyIcons.kt` | 封装 `xm_file_transfer_*`、`xm_session_send_{picture,original_picture,video,original_video,voice,file,file_from_fd,sticker}`、`xm_session_publish_moment`、`xm_session_favorite_upload`、SILK/PCM 语音与表情编解码、`xm_session_*passive_push*`/`drain_push`、直连路由探测与比对 | [ ] NDK 链接 `libxiaomei_protocol_bridge.a` 与全 ABI 编译通过 |
| 第 1 批：聊天发送、语音、表情、卡片、翻译与转发阅读 | `chat/MediaUploadController.kt`、`chat/ChatComposerTray.kt`、`chat/RichMessagePanels.kt`、`chat/ChatScreen.kt` | 图片/原图/视频/原视频/文件（含大文件 FD 流式上传）、16kHz PCM 录音发送、内建与表情库选择/收藏发送、链接/音乐/名片/群接龙/拍一拍卡片发送、群聊 `@` 成员/所有人选择、合并转发逐条展开与单条保存/打开、消息翻译 / 图片 OCR（本地优先 + 显式远程降级）/ 语音转文字弹窗 | [ ] 真机发送图/视频/语音/文件/表情与合并转发/翻译联调 |
| 第 2 批：好友、通讯录写、建群/群管理、朋友圈发布互动 | `contacts/ContactsWritePanels.kt`、`contacts/GroupManagementPanels.kt`、`contacts/ContactsScreen.kt`、`moments/MomentsWritePanels.kt`、`moments/MomentsScreen.kt`、`moments/MomentsModel.kt` | 搜人加好友、收到好友申请同意/拒绝/回复与权限配置、联系人备注/描述/标签/朋友圈权限/星标/黑名单/删除、建群（多选成员）、群改名/加踢人/群公告/群昵称/退群；朋友圈文字/图文/视频/链接发布（含可见范围与位置）、点赞/评论/回复/删除、互动消息收件箱与已读同步 | [ ] 好友验证、群管理变更回读、朋友圈发布与评论真机联调 |
| 第 3 批：云笔记/收藏、通知保活、账号连接与防窥偏好 | `favorites/CloudNoteEditorScreen.kt`、`favorites/CloudFavoritesScreen.kt`、`notifications/NotificationCenter.kt`、`notifications/LiteTalkSyncService.kt`、`settings/AccountConnectionPanels.kt`、`settings/AppPreferences.kt`、`settings/SettingsScreen.kt`、`MainActivity.kt`、`LiteTalkApplication.kt`、`AndroidManifest.xml`、`workspace/InboxController.kt`、`workspace/InboxScreen.kt`、`workspace/WorkspaceShell.kt` | 云笔记正文+附件上传与编辑、收藏链接弹窗、标签批量管理；Android O+ 消息/通话/后台同步通知渠道（含免打扰/当前会话抑制/锁屏隐藏预览与 `dataSync` 前台推送保活服务）；多账号连接与直连路由诊断、退出不确定态日志、应用切换防窥（`FLAG_SECURE`）与语言/通知偏好持久化 | [ ] `./gradlew assembleDebug`、通知渠道/前台保活/FLAG_SECURE 与多账号切换真机验证 |

## 18. Track 1 合并后复验：JNI / 有界远程图片缓存 / CI / 遗留包清理

- **合并 commit**：基线修复 `5da30ab3` → `03d48da8`、`9284490d` → `3346f56b`；Track 1 独有提交 `e402887a` → `7dcdb5dc`（Rust JNI 桥接与朋友圈流式媒体）、`ab1713f8` → `778cd45f`（Build 144 有界远程图片缓存）、`00bd5b22` → `48f7b973`（删除 0 引用遗留包 + APK 发布工作流）。Rust 测试基线编译修正见 `0b702679`（`dev2ios @ 2c755576` 自带的 `chat_migration.rs` 测试编译错误，与 Track 1–3 无关）。
- **变更入口**：`android/app/src/main/cpp/{jni_bridge.c,media_bridge.c,call_bridge.c}`、`native/{XmNative.kt,CallNative.kt,MediaNative.kt,RustSession.kt,VideoStreamFailure.kt}`、`workspace/InboxController.kt`、`moments/MomentsMediaReceipt.kt`、`mediacache/{BoundedRemoteImageCache.kt,BoundedRemoteImages.kt}` 及 `emoji/official/topstory/avatar` 远程图片入口、`LiteTalkApplication.kt`、`MomentsScreen.kt` 等；删除 `calls/`、`payments/`、`notify/` 0 引用遗留包及对应遗留测试；新增 `.github/workflows/release-android-apk.yml`（**未在远端运行过**，仅源码提交，归属本分支）。
- **已确认口径**：
  - Rust→Android JNI 桥接补齐：朋友圈流式媒体下载（`prepare_moments_media`/`xm_moments_media_job_into`/`MomentsMediaReceipt`，落地后独立重算 `sha256` 校验）、push wake 与跨 JNI 回调、deferred 重投影、直连路由接口、视频流详情 + signal refcount；其中 Track 1 新增 `setPushWake`/`reprojectDeferred`/`prepareDirectProfile`/`isDirectProfile`/`openVideoStream` 仅 JNI/RustSession 包装、无生产调用点（D0）。
  - Build 144 有界远程图片缓存：默认 **24 MiB / 128 项 / 单图 8 MiB**，替换 emoji/official/topstory/avatar 的远程图片加载入口。
  - `web/` 与 `webview/` 双轨保留（未做破坏性单轨合并）；`scanner/` 仅保留既有基础（Camera2+ZXing/相册识码），未合并新的扫码 UI 接线。
  - PiP 的 `calls/video/CallVideoForegroundService` 原本 0 引用且未在 Manifest 注册，Track 1 已随遗留包删除；PiP 后台前台服务保活仍是后续事项。
- **第二轮修复（2026-12-26）**：按 owner 安全回退，`setPushWake`/`releasePushWake`/`reprojectDeferred`/`prepareDirectProfile`/`isDirectProfile`/`openVideoStream` 保持仅 JNI/RustSession 包装、无生产调用点（D0），未接入 `InboxController`/`AccountConnectionPanels`；`jni_bridge.c` 以 `pthread_mutex_t` 保护 `g_wake[8]`；`call_bridge.c`/`RustSession`/`VideoStreamFailure` 清空错误缓冲、补 NUL 并拒绝无终止符短写；朋友圈流式落地后独立重算 `sha256` 并比对回执。
- **验证证据**：第二轮后 `cargo test --workspace` **811 passed / 0 failed / 0 ignored**（92+62+107+65+4+5+476）；`./gradlew testDebugUnitTest assembleDebug assembleRelease compileDebugAndroidTestKotlin` 成功，宿主单测由 `TEST-*.xml` 复核 **107 份报告 / 1,420 项 / 0 失败 / 0 错误 / 0 跳过**；arm64-v8a debug APK **99,635,359 B（95.02 MiB）**，release-unsigned APK **87,634,192 B（83.57 MiB）**；`check_feature_action_bindings.py`、`i18n_translations.py --check`、`git diff --check` 均通过。上述均为宿主验证，**不是真机 instrument 或在线验收**。
- **Track 1 最终提交 `c338a523` 迟到补入（2026-12-26，`dev2ios @ f86b630d` 及后续文档提交）**：Track 1 最终提交 `c338a523`（基于 `00bd5b22`）在首次集成 cherry-pick 时遗漏，`dev2ios @ 3cc8fe1c` 的 `MomentsWritePanels.kt` 仍发送 `public/private/include/exclude`，会被 Rust `moments::accepts_publish`（`only_me/friends/visible_to/hidden_from`）以 `invalid_visibility` 拒绝；已在 `fix/moments-visibility-wire` 以 `git cherry-pick -x c338a523` 生成等价提交 `f86b630d` 并 fast-forward 合入 `dev2ios`，将 Moments 发布 visibility wire 对齐为 `friends/only_me/visible_to/hidden_from`（与 iOS `MomentsComposer` 一致）并新增 `MomentVisibilityWireTest`（2 个 `@Test`）。该收尾仅执行定向验证：`./gradlew :app:testDebugUnitTest --tests 'dev.agentwechat.litetalk.moments.MomentVisibilityWireTest'`（2 tests / 0 failed）与 `./gradlew :app:compileDebugKotlin :app:assembleDebug`（BUILD SUCCESSFUL）；**未 clean、未全量重跑 cargo 或 gradle 全量单测**。静态计数：宿主 `src/test` 106→107 文件、`@Test` 1,420→1,422（新增测试文件含 2 个 `@Test`；先前 1,421 的预估按单个 `@Test` 估算，实际为 2 个）。所有在线验收框保持未勾选。
- **关闭/更新项**：B01、§12 JSON/路由/FD/朋友圈媒体/收信唤醒/实时通话/模型本机逻辑相关行、R01、M06 与 M02 相关 JNI；遗留包 N01/N03/V05/W01/W02/W03 文件引用已按删除后的真实源码改写。
- **保持未勾选**：所有真机与在线验收框。

## 19. Track 2 合并后复验：PiliPlus Media3 / 搜索分类与设置

- **合并 commit**：`6c49b922` → `49397b48`（`feat(android): upgrade piliplus playback to Media3 and add search/settings parity`；无冲突）。
- **变更入口**：`android/app/src/main/java/dev/agentwechat/litetalk/piliplus/{PiliMedia3.kt,PiliPlayUrl.kt,PiliDanmakuFilter.kt,PiliPlusSearchScreen.kt,PiliPlusSettings.kt,PiliPlusSettingsStore.kt,PiliPlusPlayer.kt,PiliPlusTabScreen.kt,PiliPlusApi.kt,PiliPlusParsers.kt,...}` 与 `android/app/build.gradle.kts`。
- **已确认口径**：PiliPlus 播放内核升级为 **AndroidX Media3 / ExoPlayer 1.5.1**（`media3-exoplayer`、`media3-exoplayer-dash`、`media3-exoplayer-hls`、`media3-ui` 四行依赖与 Track 3 的 `com.google.mlkit:text-recognition-chinese:16.0.1` 在 `dependencies` 块中同时保留）。第二轮及第二份评审修复后：B 站 DASH 直链分轨映射为 `DashTracks`（`ProgressiveMediaSource` + `MergingMediaSource`），只有真 `.mpd` 走 `DashMediaSource`（**未实现/不宣称 B 站 MPD 清单支持**）；DASH+durl/仅 durl/仅 `streamUrl` fixture 已断言不会生成 `DashMediaSource`；视频页 `onError` 可见并可重试/回退备用直链/网页播放；直播 HLS/FLV 分类统一；直播弹幕过滤窗口取 `danmakuSpeed*1000`；`Media3` HTTP 数据源关闭跨协议重定向，旧 `PiliPlusApi` 仅手动跟随 HTTPS 重定向且跨源剥离 Cookie；远程图片缓存手动逐跳跟随重定向并逐跳校验 HTTPS/主机（假 opener 测试 301/302 https→https、相对 Location、https→http 拒绝、非 http scheme、跳数超限）；新 `PiliPrefs` 默认清晰度统一到 `PiliPlayerSettings` 的 `pili_player_default_qn`（旧 `default_qn` 仅迁移读取）；可达 `PiliPlusTabScreen` 设置为四页签搜索（视频/直播/番剧/专栏，固定第 1 页、非 WBI endpoint），设置对话框中手势开关控制播放器触摸隐藏/自动隐藏、省流开关压至 ≤480P 并选低带宽轨，倍速/睡眠定时为会话内内存态而播放器/弹幕/手势/省流设置持久化；六页签分页 WBI 搜索与新高阶设置页（`PiliPlusTab`/`PiliPlusSearchScreen`/`PiliPlusSettings`）**D0 不可达**，新旧两套 PiliPlus 子系统未在本轮合并（L14 后续）；协议层决定**不引入 gRPC**（REST+JSON/轻量 Protobuf 弹幕读取器覆盖核心体验，评论翻译/搜索留后续）。
- **验证证据**：第二轮后 `./gradlew testDebugUnitTest assembleDebug assembleRelease` 成功；`PiliDanmakuFilterTest`、`PiliPlayUrlTest`、`PiliSearchParsersTest`、`PiliSettingsStoreTest`、`PiliSafeRedirectTest` 计入 107 份 / 1,420 项宿主单测且 0 失败（含 DASH 直链建源规划、durl/streamUrl 回退、HLS/FLV 分类、跨协议重定向拒绝、默认清晰度键统一、设置消费测试）。未做 Bilibili 在线或真机播放/登录/分享验收。
- **保持未勾选**：所有在线验收框；保留 gRPC 为 iOS-only 的说明。

## 20. Track 3 合并后复验：内置小程序离线资产 / 端侧 OCR / 批量导出

- **合并 commit**：`24362589` → `32dd40ef`（`feat(android): bundle built-in mini-programs, on-device OCR, and batch media export`；`android/app/build.gradle.kts` 自动合并保留 Track 2 四行 Media3 与 Track 3 一行 ML Kit）。集成期最小接线：`141653f8`（`ChatScreen` 媒体库调用点传入既有 `readFile`，使 SAF 普通文件批量导出可流式读取而不再归入跳过）。
- **变更入口**：`miniprogram/{MiniProgramLocalAssets.kt,MiniProgramHostOverlays.kt,MiniProgramBuiltIns.kt,MiniProgramScreen.kt,MiniProgramRuntime.kt,...}`、`app/src/main/assets/miniprogram/{silent-earth,howtolivebetter}/`、`translate/{ImageOcrEngine.kt,ImageOcrLogic.kt,TranslatePanel.kt}`、`chat/{BatchMediaExportIo.kt,BatchMediaExportPanel.kt,BatchMediaExportState.kt,ConversationToolsPanels.kt}`。
- **已确认口径**：
  - 内置小程序离线资产：寂静地球 **3 个文件** / 更好生活指南 **52 个文件**，未压缩共 **3,248,875 B（3.10 MiB）**，APK 内压缩 **1,547,512 B（约 1.48 MiB）**；经 `https://appassets.androidplatform.net/miniprogram/` 安全域加载本地入口，网页版仅作显式降级，不静默跳转；宿主体验打磨与 4 类不支持能力显式降级（WebGL 小游戏、RTMP 直播推流、原生地图覆盖层、云数据库实时 Watch）。
  - 端侧离线中文 OCR：`com.google.mlkit:text-recognition-chinese:16.0.1`，端侧离线识别与一键翻译，含超时/取消与运行时缺失时如实返回不可用；第二轮已接入聊天图片长按 OCR 本地优先路径与设置页 `TranslatePanel` 入口，本地失败/不可用时明确提示并允许用户显式远程 `ocr_image` 降级；修复 `TranslatePanel` 代际竞态/翻译中编辑覆盖、位图替换/清除/dispose 回收、超时/取消关闭 ML Kit recognizer（`OcrTaskRunner` fake 回调单测覆盖超时/协程取消仅关闭一次与迟到回调）、EXIF 5/7 矩阵次序与 EXIF OOM 明确失败提示（含纯矩阵与 androidTest 位图测试）。APK 内 ML Kit OCR 负载压缩共 **13,019,224 B（12.42 MiB）**（原生库 `libmlkit_google_ocr_pipeline.so` 11,064,544 B + 模型资产 2,490,310 B 未压缩/1,954,680 B 压缩，未压缩合计 13,554,854 B / 约 13.0 MiB）。
  - 媒体批量导出：MediaStore（图片/视频，`IS_PENDING`）与 SAF `OpenDocumentTree` 目录导出（含普通文件），逐项进度/取消/失败与半成品清理；集成期 SAF `readFile` 接线已落地，普通文件在 SAF 路径可导出，MediaStore 模式仍按设计提示普通文件跳过。第二轮修复 API 26–28 所需 `WRITE_EXTERNAL_STORAGE` 清单/运行时申请与 SAF 降级提示、`IS_PENDING` 发布 update 返回值校验、取消早于启动的 `Cancelling` 卡死兜底、SAF cleanup 失败结果记录、无媒体租约时隐藏音视频候选/禁用相册模式并回退 SAF 文件导出、`readBounded` 零读保护。
  - 基线修复：`dev2ios @ 2c755576` 本身存在 3 文件 5 处 Kotlin 编译错误与 `MiniProgramRuntimeTest` 编译阻塞，已由 `03d48da8`（来源 `5da30ab3`）与 `3346f56b`（来源 `9284490d`，等价 Track 2/3 的 `3ec4cfa3`/`95c40f43`）修复；集成后 `MiniProgramRuntime.kt` 同时含 Build 145 符号与 Track 3 改动。
- **验证证据**：`MiniProgramLocalAssetsTest`、`MiniProgramRuntimeTest`、`ImageOcrTranslateTest`、`BatchMediaExportTest`、`BoundedRemoteImagesTest`、`MomentsMediaReceiptTest` 计入宿主单测 **1,420 项**全部通过；`compileDebugAndroidTestKotlin` 成功（`androidTest` 50 文件 / 571 `@Test` 可编译，含新增 EXIF 位图测试）；`assembleDebug`/`assembleRelease` 成功；debug APK 实测 **99,635,359 B（95.02 MiB）**，release-unsigned APK **87,634,192 B（83.57 MiB）**。未做真机/在线验收。
- **保持未勾选**：所有在线验收框。

### 集成分支实测验证记录（2026-12-26，`feat/android-parity-integration` @ 含 `0b702679`）

| 检查项 | 命令 | 结果 |
| --- | --- | --- |
| Rust workspace 测试 | `cd rust && cargo test --workspace` | **811 passed / 0 failed / 0 ignored**（92 compat + 62 favorites + 107 miniprogram + 65 moments + 4 payments + 5 rpc + 476 protocol-bridge）；修正基线 `chat_migration.rs` 测试编译错误后运行 |
| Android 宿主单测 + debug/release 构建 + androidTest 编译 | `cd android && ANDROID_HOME=/opt/homebrew/share/android-commandlinetools ./gradlew testDebugUnitTest assembleDebug assembleRelease compileDebugAndroidTestKotlin` | **BUILD SUCCESSFUL**；`TEST-*.xml` 复核 **107 份报告 / 1,420 tests / 0 failures / 0 errors / 0 skipped**；androidTest 50 文件 / 571 `@Test` 可编译（仅编译，未上真机） |
| Debug APK | `android/app/build/outputs/apk/debug/app-debug.apk` | **99,635,359 B（95.02 MiB）**，arm64-v8a（清理重建后实测；较第一轮旧值 99,602,083 B 增加 33,276 B） |
| Release APK | `android/app/build/outputs/apk/release/app-release-unsigned.apk` | **87,634,192 B（83.57 MiB）**，arm64-v8a unsigned（`assembleRelease` 首次纳入全量验证） |
| 动作绑定检查 | `python3 android/scripts/check_feature_action_bindings.py` | 通过（`OK: 21 actions with account, 37 without generation`） |
| i18n 检查 | `python3 android/scripts/i18n_translations.py --check` | 通过（`EnglishStrings.kt is up to date (3123 entries)`） |
| 空白/格式检查 | `git diff --check` | 通过 |

**证据边界**：以上是第二轮修复后 HEAD 的编译/宿主单测/静态检查结果，**不是** 12-19（33 套 348 项）、12-20（34 套 351 项）或 12-21 M26（61 套 734 项）真机 instrument 的复测，也**不是**在线账号端到端验收。当前 androidTest 源码树已在本分支编译（`compileDebugAndroidTestKotlin` 成功）但未上真机；所有在线端到端验收框保持 `[ ]`。

### Track 1–3 真机验收清单建议（全部待执行，保持未勾选）

- [ ] 在设备上用 `adb install -r` 安装 `android/app/build/outputs/apk/debug/app-debug.apk` 与 `assembleDebugAndroidTest` 产物，运行 `am instrument` 记录当前分支的套件/项数/失败（不要复用 12-21 的 734 项）。
- [ ] 真机复验 Track 1：朋友圈流式媒体下载及 `sha256` 重算校验、有界远程图片缓存上限/重定向逐跳校验/清理；Track 1 新增 `setPushWake`/`reprojectDeferred`/`prepareDirectProfile`/`isDirectProfile`/`openVideoStream` 仅包装（D0），若后续接入产品流程需另行补齐并真机验证；PiP 后台保活（需后续补前台服务）；`web/` 与 `webview/` 双轨、扫码基础流程。
- [ ] 真机复验 Track 2：PiliPlus Media3 点播/直播（DASH 直链分轨、durl/`streamUrl` 回退、HLS/FLV 分类）、`onError` 提示/重试、倍速/弹幕（含直播动画窗口）/睡眠定时、手势与省流开关、可达四页签搜索与设置持久化；六页签分页 WBI 搜索与新高阶设置页为 D0 不可达，如需上线需后续接线或显式移除；B 站在线播放/登录/微信卡片分享。
- [ ] 真机复验 Track 3：两个内置离线小程序启动与页面交互、4 类不支持能力降级提示、同步 JS API/存储 JSON 类型、运行时本地资产隔离、错误重试 teardown；聊天图片本地优先 OCR 与显式远程降级、设置页「图片 OCR 与翻译」入口、EXIF 5/7 方向位图、权限/超时/缺运行时降级与一键翻译；MediaStore（含 API 26–28 权限）与 SAF 批量导出（含普通文件 `readFile` 接线）、取消/清理失败记录。
- [ ] 在线验收矩阵：真实微信账号发送/撤回/转发/收藏写入/朋友圈发布/支付/通话/局域网迁移/通知，逐项记录 commit、设备、API、账号类别、期望/实际与脱敏日志。
- [ ] 后续事项（不在本次集成范围）：PiP 前台服务注册与启停、聊天迁移 `ChatMigrationScreen` 消费 messages/mediaImports 写入 MessageStore、发现页 Moments 红点 `MomentsFeedReadState` 接线、不可达独立面板（`LocalFavoritesScreen`/`FavoriteCatalogScreen`/`EmojiStorePanel`/`MeServicesPanel`/`TopStoryPanel`/`GlobalSearchPanel`/`StickerHost`）入口接回或显式移除、小程序双线程/WebGL/RTMP/原生 map/云 DB Watch、PiliPlus 评论翻译与搜索及 gRPC 评估、PiliPlus 新旧两套子系统收敛（L14）、远程图片缓存 singleflight（第二份评审 L10，可选优化本轮记为后续）及 H-03/L1 仅包装 JNI 的生产接入（若后续需要）、L-04 第三方资产 LICENSE/署名、L-05 大量硬编码中文 i18n、L-10 NotificationCenter 提醒策略等价测试、P0/P1 测试补强（Media3 真机播放、非零句柄 JNI、Track 3 UI/I/O、MiniProgram WebView/JSAPI、Track 4 历史接线缺口）。

## 21. 第二轮评审缺陷修复复验（2026-12-26）

- **修复提交链**：`bf3f9b46`（PiliPlus DASH 直链建源/回退/设置消费）、`36f1e739`（端侧 OCR 可达/竞态/EXIF）、`b5b7fdb9`（Track 1 原生互斥/缓冲；生产接线后被 `8c546377` 按 owner 安全回退为仅包装 D0）、`4bdfa2af`（批量导出/有界读）、`f8e06bc0`（小程序同步桥/隔离）、`8ebcf1e3`（CI 权限与发布隔离）、`7a70ef55`（跨协议重定向/缓存逐跳校验/默认清晰度键统一）、`ce562fd3`（Moments 摘要校验/批量导出 lease 门禁/OCR 资源释放）；Track 1 收尾迟到提交 `c338a523` → 等价提交 `f86b630d`（Moments 发布 visibility wire 对齐 + `MomentVisibilityWireTest`，仅定向测试+编译）；文档提交见最终 HEAD。
- **状态摘要**：第一份评审 B-01/H-01/H-02/H-03（H-03 按 owner 回退为仅包装 D0，文档统一降级）、M-01~M-08、L-01~L-03/L-06~L-09 已处理；第二份评审 H1/M1/M2/M3、L2/L3/L4/L6/L7/L8/L9/L11/L12/L13 已处理，L1 统一按 D0 文档、L5 已修、L10（singleflight）与 L14（两套 PiliPlus 子系统收敛）记为后续；L-04/L-05/L-10 及更大范围 P0/P1/真机测试与 Track 4 历史缺口列为后续事项。逐条证据见 `/Users/luyuchao/.orca/bots/dsh/reports/litetalk-integration-fix-report.md`。
- **验证**：`cargo test --workspace` 811 passed；`./gradlew testDebugUnitTest assembleDebug assembleRelease compileDebugAndroidTestKotlin` 成功（107 份 XML / 1,420 tests / 0 failed）；debug APK **99,635,359 B**、release-unsigned APK **87,634,192 B**；`check_feature_action_bindings.py`、`i18n_translations.py --check`（3123 entries）、`git diff --check` 通过；未推送、未合并 main/dev2ios、未删除 worktree（以上为第二轮集成分支记录）。Track 1 收尾仅追加定向测试 `MomentVisibilityWireTest`（2 tests / 0 failed）与 `compileDebugKotlin :app:assembleDebug`（成功），未 clean 全量重跑；当前静态宿主测试 107 文件 / 1,422 `@Test`。
