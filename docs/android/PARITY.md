# Android / iOS 功能对齐与验收清单

> 2026-12-20：已合并 origin/dev2ios 解决 PR #2。合并带来的新增 iOS 功能面见文末「15. 合并 dev2ios 后的增量缺口」，随后第一批消息动作适配见「16. 首批消息动作适配」，第二批群管理与联系人写适配见「17. 第二批群管理与联系人写操作」，朋友圈互动写适配见「18. 朋友圈互动写入」，朋友圈发表见「20. 朋友圈发表（发表台账 + JNI 发布通道）」，聊天媒体发送见「21. 聊天媒体发送（图片 / 视频 / 文件 / 语音）」，好友请求与建群见「22. 好友请求、新的朋友与建群（请求/UI 层）」，表情库见「23. 表情库、表情发送与表情制作（请求/UI 层）」。云收藏管理与云笔记见「24. 云收藏标签目录、批量写入、附件导出与云笔记（请求/UI 层）」。语音通话与群通话见「25. 语音通话、来电横幅与群通话（请求/UI 层）」。私密会话见「26. 私密会话（协议 + 界面层）」，通知提醒与后台收信见「27. 通知提醒与后台收信（请求/UI 层）」，支付卡片动作见「28. 红包 / 转账 / 群收款卡片动作（请求/UI 层）」，网页查看器见「29. 微信网页查看器（GetA8Key + WebView，请求/UI 层）」，账号退出记录 / 路由刷新与诊断见「30. 账号退出记录、路由刷新与诊断（请求/UI 层）」，界面语言见「31. 界面语言（跟随系统 / 简体中文 / English，宿主单测）」，朋友圈分享链接与合并转发记录条目见「32. 朋友圈分享链接与合并转发记录条目（请求/UI 层）」，朋友圈媒体浏览见「33. 朋友圈媒体浏览（九宫格 / 查看器 / 相册保存，请求/UI 层）」，dev2ios 功能面（五栏、发现/我、PiliPlus、公众号、个人资料、扫码、搜一搜、小程序）见「34. dev2ios 功能面（五栏、发现 / 我、PiliPlus、公众号、个人资料、扫码、搜一搜、小程序，请求/UI 层）」，群 @、富文本、多附件草稿、朋友圈留存、媒体缓存、本机收藏、视频通话与 dev2ios 第二批见「35. M24：群 @、Markdown/LaTeX、多附件草稿、朋友圈留存、媒体缓存、本机收藏、视频通话与 dev2ios 第二批（请求/UI 层）」，视频号视频下载播放见「36. 视频号视频下载与播放（请求/UI 层）」，真机总验收见「37. 2026-12-21 真机总验收（Samsung SM-F9460 / Android 16）」。第 1–14 节保留 12-19 基线，已实现状态按后续各批更新。

基线日期：2026-12-19。目标：路线 A，Android 手机独立直连微信，与仓库 iOS 产品功能对齐。本文件是源码盘点与验收计划，**不是功能完成声明**。2026-12-19 本轮由主代理实际执行构建与设备测试：assembleDebug + assembleDebugAndroidTest 成功，当前 androidTest 源码树 33 套 348 项 instrument 真机通过（含早期基础10项），rust/ 下 cargo test --workspace 536 项通过。只读联系人/云收藏/朋友圈、卡片文字、SQLite草稿、keyset历史/搜索、外观/账号设置、静态图片和voice读取UI已接入；转发、聊天另存收藏与「正在输入」只到请求构造与状态层；真实网络媒体、在线发信/转发/收藏写入/朋友圈内容尚未验收。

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
| B01 | Kotlin → JNI → Rust | [XmNative.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/XmNative.kt)、[jni_bridge.c](../../android/app/src/main/cpp/jni_bridge.c) 包装 discovery、session call/cancel/free、foreground generation、text client ID、预览及诊断/保险库接口；并非完整 C ABI | [ ] 所有新增接口在目标 ABI 下链接；无悬挂句柄、越界或 UI 阻塞 |
| B02 | 授权保险库 | [AndroidKeystoreVault.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/security/AndroidKeystoreVault.kt) 已有 Keystore 平台实现；README 记录 AES-256-GCM、分槽密文及真机往返测试 | [ ] 锁屏、密钥失效、数据损坏、升级、删除、跨账号隔离 |
| B03 | WXGF 静态图 | [WxgfStillDecoder.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/media/WxgfStillDecoder.kt) 与 Rust 图片预览已接入；README 记录 32×24 fixture 使用软件 HEVC fallback | [ ] ≥1000px 图、硬件解码、多厂商与内存峰值；不能推论动态媒体已支持 |
| B04 | 扫码登录 | [LoginController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/login/LoginController.kt)、[LoginScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/login/LoginScreen.kt) 有 discover→begin→poll→finish→人工 accept；拒绝覆盖已有授权 | [ ] 码过期、取消、锁屏、网络切换、同账号重复配对、保存失败 |
| B05 | 已保存路由 | RouteStore与Settings/AccountsScreen已接真实账号列表、使用此账号、本机备注；移除/路由刷新仍缺 | [ ] 完整账号选择、别名、移除和路由刷新，不可将按钮名称等同完整多账号管理 |
| B06 | resume → sync | [InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) 已接入 [MessageStore.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/storage/MessageStore.kt)，分页消息与 cursor 同事务提交；前台保留 session，每批最多50页并继续追平，无更多时每3秒 sync；切后台关闭 | [ ] 有内容会话、超过页数上限续传、不漏页、不丢游标、重启恢复；实际有内容时间线与在线重启恢复仍需端到端验收；轮询不是推送唤醒 |
| B07 | 会话列表 | InboxScreen已接Contacts/CloudFavorites/Moments只读及搜索；ChatScreen已有富卡片文字、受控SQLite草稿、keyset历史刷新/定位高亮与有限媒体预览，标题仍主要原始ID | [ ] 正确名称、头像、未读、点击详情；历史 README 只记录真实空 sync；新增详情已接线，实际有消息 UI 仍待真机验收 |
| B08 | 构建与设备证据 | 历史README基础设备证据之外，本轮主代理实际执行：两个debug构建成功、33套348项instrument真机通过（含早期基础10项，见下）、Rust 536项通过 | [ ] populated inbox、在线实际发送与在线进程重启恢复仍待验证；本次构建/数据库测试不能替代完整产品验收 |

### 2026-12-19 增量验证记录

本轮由主代理实际执行（Samsung RFCW70RX3VA）：`assembleDebug` + `assembleDebugAndroidTest` 均成功；当前 `androidTest` 源码树全部 33 套 **348 项** instrument 真机通过（含早期基础 10 项）；`rust/` 下 `cargo test --workspace` 536 项通过、0 失败。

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

构建与离线/边界测试不证明真实发信、服务端回执/回声、在线重启恢复、网络媒体下载或朋友圈在线内容。联系人/云收藏/朋友圈不能从这 348 项推论网络验收通过。作者页与纯文字收藏 create 已接源码且模型/状态测试通过，但没有在线内容或 mutation 验收。本轮新增的转发、聊天另存收藏（文字/网页/位置/单聊图片视频）与「正在输入」只到请求构造、状态与宿主接线层，构造与状态测试已真机通过，但没有观察到任何在线转发、收藏写入或输入指示投递；收藏删除/编辑/标签命令已有构造器与测试，但没有 UI 入口。媒体发送、表情及其余收藏/朋友圈/好友/群/支付等写操作仍未移植；所有端到端验收框保持未勾选。

## 3. 导航、外观、账号与连接

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| A01 | 五个主标签：消息、通讯录、朋友圈、收藏、设置；[XiaoeMeiApp.swift](../../ios/App/XiaoeMeiApp.swift) `RootView` | 部分：消息、通讯录、云收藏/朋友圈读取、有限文字收藏新建与设置入口均已集成；采用页面导航，模块尚未全齐 | [ ] 五入口可达；各页状态保留、返回/深链/账号切换正确 |
| A02 | 简中 / English / 跟随系统；主屏幕应用名称；同上与 [AppAppearance.swift](../../ios/App/AppAppearance.swift) | 部分：`tr()` 覆盖 81 个文件 2200 处 / 1809 个键，生成英文表 1826 条，设置页语言切换（M20，宿主单测） | [ ] 全页面、错误、通知、本机标题语言一致；重启保留 |
| A03 | 跟随系统、浅色/深色及外观面板；AppAppearance | 部分：SettingsScreen/AppPreferences已接主题/字号及错误存储类型回退；5项偏好测试已真机通过，真实多设备回归待验 | [ ] 外观即时应用；文字缩放、读屏、横竖屏与折叠屏可用 |
| A04 | 直连发现、配对码刷新次数、可选 LAN 确认；[DirectPhoneSetup.swift](../../ios/App/DirectPhoneSetup.swift)、[NativePairingWindow.swift](../../ios/App/NativePairingWindow.swift)、[ConnectionSettingsUI.swift](../../ios/App/ConnectionSettingsUI.swift) | 部分：基本扫码 | [ ] 新码到期/刷新、扫描/批准/拒绝、LAN 开关、离开页面与锁屏取消 |
| A05 | 本机授权状态读取、记住/删除、已保存设备重新确认；[AccountConnection.swift](../../ios/App/AccountConnection.swift)、ConnectionSettingsUI | 部分：saved_status / remember / forget 请求构造器已有，退出 / 移除时先 best-effort forget；Keystore 保存/恢复；设备确认错误只有提示，`begin_saved_device` 重新确认 UI 尚缺 | [ ] saved_status / remember / forget / begin_saved_device 完整 UI 与状态；失败不丢原授权 |
| A06 | 多账号目录、别名、选择、增加、移除当前配置；DirectPhoneSetup、NativeWorkspace | 部分：AccountsScreen 真实账号选择、本机备注、新增登录、刷新路由 / 诊断 / 退出 / 移除（M19）已有；完整授权管理尚缺 | [ ] 切换释放旧会话；聊天、媒体、提醒与任务完全按账号隔离 |
| A07 | 路由刷新/覆盖检查/诊断；[NativeWorkspace.swift](../../ios/App/NativeWorkspace.swift)、DirectPhoneSetup | 部分（M19）：`refresh_direct_profile` + `direct_profiles_match` 校验后替换 route 并保留 vault；`direct_route_coverage` / `probe_direct_routes` 诊断入口 | [ ] DNS/VPN/IPv4/IPv6/网络切换后自动刷新 route，同时保留原 vault binding |
| A08 | 断开连接、本机移除、向微信提交退出的不同语义；NativeWorkspace / AccountLogoutJournal | 部分（M19）：AccountLogoutJournal 终态记账，在线退出二选一（向微信提交并断开 / 仅断开本机），移除走 forget；未决记录阻止恢复 | [ ] 三种操作提示准确；退出一次提交，结果不确定持久记账，重入仅核对 |
| A09 | 自动恢复、拒绝/过期/账号不匹配/授权不可用错误；NativeWorkspace | 部分：InboxController 处理部分错误且切后台关闭 | [ ] 临时错误可重试；永久错误进入正确恢复；不无限重配/覆盖凭据 |
| A10 | 系统权限设置与能力状态；ConnectionSettingsUI | 部分：SettingsScreen展示通知/麦克风/相机状态并跳转系统应用设置；按功能运行时权限闭环尚缺 | [ ] 通知、麦克风、相机、相册/SAF 按操作申请；拒绝后可恢复 |

## 4. 收信、持久化、搜索和时间线

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| R01 | 持续长连接推送、heartbeat、catch-up、联系人/朋友圈 pending 分流；[WorkspaceReception.swift](../../ios/App/WorkspaceReception.swift)、[ReceiveSchedule.swift](../../ios/CoreModules/Sources/ChatCore/ReceiveSchedule.swift)、[ForegroundReceiveWake.swift](../../ios/CoreModules/Sources/WeChatTransport/ForegroundReceiveWake.swift) | 部分：前台 session + 3秒 sync 轮询已接入；native foreground generation 已绑定，尚无完整推送唤醒/heartbeat 调度 | [ ] 在线收信/去重/游标推进；断线与回前台恢复；无忙轮询 |
| R02 | SQLite 消息、会话摘要、原始包/延迟投影与迁移；[SQLiteInbox.swift](../../ios/App/SQLiteInbox.swift)、[SQLiteConnection.swift](../../ios/CoreModules/Sources/ChatStorage/SQLiteConnection.swift) | 部分：SQLite持久消息/cursor、journal/deferred、read cutoff、draft/outbox/目录peers；15项设备测试含v1迁移/回滚/重开/有界outbox；在线恢复/容量仍待验 | [ ] 消息与 cursor 原子提交；崩溃重放不漏/重；升级迁移、存储满处理 |
| R03 | 稳定消息身份、outgoing 合并、撤回/收据/系统事件；[MessageIdentity.swift](../../ios/CoreModules/Sources/ChatCore/MessageIdentity.swift)、[ChatDisplay.swift](../../ios/App/ChatDisplay.swift)、Rust message_projection | 部分：按账号/会话/ID 去重、保留完整 payload、撤回及引用清理/重放防恢复已有设备测试；发送回声合并和完整事件消费者待验 | [ ] 同服务器 ID / 本机发送 ID 稳定；回声不重复；乱序与事件回放正确 |
| R04 | 会话头像、名称、置顶、折叠群、未读与列表搜索；XiaoeMeiApp、[DemoStore.swift](../../ios/App/DemoStore.swift) | 部分：SQLite 摘要查询支持未读计数，但当前列表仍是原始 ID，未接入完整未读/头像/名称/置顶展示 | [ ] 私聊/群/公众号/服务号/企业微信分类正确；名称异步补全不抖动 |
| R05 | 全局联系人/群/消息/其他检索、会话内历史检索与结果定位；XiaoeMeiApp、SQLiteInbox | 部分：MessageSearchScreen已接全局/会话本机消息搜索，每页50条、1000结果窗口；最近1000条命中定位高亮；完整联合联系人/群检索仍缺 | [ ] 中文/英文/关键词分页；结果跳转、前后页及返回最新正确 |
| R06 | 高效窗口化时间线、上翻锚点、阅读位置、回到底部、未读数；[ChatConversationUI.swift](../../ios/App/ChatConversationUI.swift)、[TimelineWindow.swift](../../ios/CoreModules/Sources/ChatCore/TimelineWindow.swift) | 部分：反向列表、回到最新、keyset加载更早及已加载窗口刷新；最近1000条搜索目标定位高亮；历史窗口上限1000、每会话outbox窗口100；完整阅读位置与媒体布局仍待验 | [ ] 长会话快速滚动不丢锚点；图片高度变化不跳；内存保持有界 |
| R07 | 前台消息可见满 250ms 才本机已读；单独微信已读同步及结果；ChatConversationUI、[DirectoryModel.swift](../../ios/App/DirectoryModel.swift)、Rust read_sync | 部分：数据库 markRead/readCutoff 单调隔离已测；250ms 可见判定与服务端 read intent 未接入 | [ ] 后台、屏外、快速掠过不误读；本机已读与服务端 read intent 分开 |
| R08 | 本机归档离线查看、会话删除与清理媒体、撤回保留记录；[LocalArchiveReader.swift](../../ios/App/LocalArchiveReader.swift)、[LocalConversationReader.swift](../../ios/App/LocalConversationReader.swift)、[SyncActivity.swift](../../ios/App/SyncActivity.swift) | 部分：SQLite 与本机文字详情可复用，撤回落盘已测；独立离线归档入口、会话删除/媒体清理未接入 | [ ] 断网查本机内容；删除只作用所选范围；保留/撤回标识清晰 |
| R09 | 同步活动与本机提及历史；SyncActivity、[LocalMentionHistory.swift](../../ios/App/LocalMentionHistory.swift) | 部分：同步事件/deferred journal 已持久，空 poll 不增长；事件查看、消费检查点与提及 UI 未接入 | [ ] 查看同步/撤回事件、定位提及源；事件不能伪装新未读 |
| R10 | 草稿恢复、隔离与过期检查；ChatConversationUI、[ChatComposerLayout.swift](../../ios/App/ChatComposerLayout.swift) | 部分：控制器以conflated信号+每会话pending map持久草稿actor，dispose排空；enqueue后仅清匹配快照，可信终态可恢复草稿且不覆盖新输入；2项控制器真机测试通过，在线流程仍待验 | [ ] 切会话、旋转/进程重启草稿不串号；发送后只清提交快照 |

## 5. 消息发送、富内容与转发

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| S01 | 文字发送、落盘 outbox、排队/取消/重试/结果不确定与回执；[TextOutbox.swift](../../ios/App/TextOutbox.swift)、DemoStore、NativeWorkspace | 部分：InboxController.sendText → 持久 outbox → send_text 已接入；queued/submitting/终态与 needs_review 恢复有设备测试，在线实际发送尚未验证，重试/任务核对 UI 未齐 | [ ] 会话与账号再次校验；断网/超时/杀进程后不自动重复发送 |
| S02 | 引用、原文跳转、引用失效/撤回占位；ChatConversationUI、TextOutbox | 部分：接收引用文字/缺失提示与撤回清理已有；主动引用发送/原文跳转未齐 | [ ] 引用身份与服务端原消息匹配；离线摘录不假称已核验 |
| S03 | 群 @成员 / @所有人、权限与名单刷新；ChatConversationUI、DirectoryModel | 部分：`mentions/` 的 `MentionRules.planSend` 校验名单并回写 `mentions` / `mention_everyone`，`MemberPicker` / `MentionChips` 与 Chat 附件行「提及成员」入口已接，发送时按 planSend 改写正文；本地提及历史索引已有但历史界面未接；仅宿主单测 | [ ] 文案与 mention IDs 一致；权限变化拒绝；普通联系人不出现群动作 |
| S04 | 压缩图片、原图、多选预览/排序/逐项停止；[PictureModel.swift](../../ios/App/PictureModel.swift)、[AttachmentModel.swift](../../ios/App/AttachmentModel.swift)、ChatConversationUI | 部分：Chat 附件入口已接多选≤9 图片，逐张降采样重编码为 JPEG≤4MiB 后经 outbox 发送，N≥2 共享 image_group_id/count 顺序提交、首张非 accepted 即停；原图/HEIC 转换/预览排序/逐项停止未做；编译未真机，在线投递未验 | [ ] 接收方可看缩略/原图；HEIC 转换、顺序、部分成功结果准确 |
| S05 | 压缩视频、原视频、封面、兼容转换；[VideoModel.swift](../../ios/App/VideoModel.swift)、ChatConversationUI | 部分：附件入口已接单个视频，不转码只收 MP4 ≤16MiB、1..120s，自动生成 0 秒帧封面（≤320 长边，4KiB..192KiB）；压缩/原视频/兼容转换/进度停止/续发未做；编译未真机，在线投递未验 | [ ] MOV→MP4、两分钟压缩路径限制、原件完整性、进度/停止与续发 |
| S06 | 文件 / 按原文件发送、大文件 FD 流式上传与 journal；AttachmentModel、[TaskActivity.swift](../../ios/App/TaskActivity.swift) | 部分：附件入口已接 SAF 选文件，文件名校验后 ≤16MiB 读取并经 outbox 发送（字节不入库）；FD 流式上传、大文件 journal、发送进度未做；编译未真机，在线投递未验 | [ ] SAF URI 权限与临时副本生命周期；大文件不整体装入 JNI/内存 |
| S07 | 录音、导入音频、试听、分段语音及剩余段续发；[VoiceModel.swift](../../ios/App/VoiceModel.swift)、[VoicePanels.swift](../../ios/App/VoicePanels.swift)、TaskActivity | 部分：输入栏已接按住录音（AudioRecord 16kHz/mono/PCM16，上限 60s，运行时 RECORD_AUDIO），单段整包发送；试听、导入音频、SILK 分段与续发未做；编译未真机，在线投递未验 | [ ] 麦克风拒绝/中断；SILK 收发互通；取消只停止尚未提交段 |
| S08 | 单表情、动图、导入文件与制作表情后发送；[StickerModel.swift](../../ios/App/StickerModel.swift)、[StickerMaker.swift](../../ios/App/StickerMaker.swift)、[StickerMakerPanel.swift](../../ios/App/StickerMakerPanel.swift) | 部分：聊天附件行「表情」入口 + 整页面板（收藏 / 已添加 / 发现 + 表情包详情）；收藏表情原图经 library_sticker 读取、静帧只用于显示、发送用原图并过 can_send；移至首位/上移/下移/移除、添加/移除表情包、相册制作并保存收藏均有 UI 与台账；表情包归档下载、从消息收藏、动图预览未做；编译未真机，在线读写未验 | [ ] 静图/动图/视频裁剪产物兼容；大小/帧率/时长限制与失败原因 |
| S09 | 网页链接卡片构建、预览与发送；[LinkPanels.swift](../../ios/App/LinkPanels.swift) `LinkComposePanel` | 部分：Chat 消息菜单「分享链接」表单（标题/URL/摘要/缩略图）构造 send_share，映射 accepted/rejected/not_submitted/needs_review；有构造单测，无在线发送验收 | [ ] 标题/摘要/缩略图/URL 保真；非法协议拒绝 |
| S10 | 音乐卡片 subtype 3/76、封面与内置音频播放器；LinkPanels `MusicCardComposePanel` / `MusicCardView` | 部分：收到音乐卡片的标题/歌手/专辑/时长文字已有；新增「分享音乐」表单构造 send_music_card（封面/歌词/时长可选）；在线投递、封面/播放未验收 | [ ] 两类卡片收发、播放/暂停、退出释放、原始信息查看与链接复制 |
| S11 | 联系人名片选择发送、名片资料/添加好友；[ContactCardPickerSheet.swift](../../ios/App/ContactCardPickerSheet.swift) | 部分：Chat 菜单「分享名片」从本地普通联系人目录筛选并构造 send_contact_card，映射 sent/rejected/needs_review；无在线发送验收 | [ ] 普通联系人/企业身份区分；确认接收方；名片凭据不复用到错误账号 |
| S12 | 拍一拍发送、撤回、解析与头像/气泡动画；ChatConversationUI、NativeWorkspace | 部分：收到拍一拍显示系统通知文字；Chat 菜单「拍一拍」按 iOS 目标规则（出站自己/群发送者/私聊对端）构造 send_pat 并读 patReply.accepted；无在线回执、撤回或动画验收 | [ ] 单聊/群目标正确；动作回执、撤回与重复事件不重触发 |
| S13 | 群接龙查看/编辑/发起；[GroupNotePanels.swift](../../ios/App/GroupNotePanels.swift)、NativeWorkspace `sendGroupNote` | 部分：收到群接龙标题/条目文字已有；群聊消息菜单可按 attachedGroupNote 解析种子并「参与接龙」或「发起接龙」，表单构造 send_group_note 并读 groupNoteReply.accepted；无在线发送验收 | [ ] 条目、标题、参与者、原 noteID 保真；一次提交和失败核对 |
| S14 | 单条、逐条、合并转发，卡片/位置/名片/富消息/聊天记录与媒体来源核验；[ForwardedModel.swift](../../ios/App/ForwardedModel.swift)、[ForwardedPanels.swift](../../ios/App/ForwardedPanels.swift)、DemoStore | 部分：[ChatActionRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatActionRequests.kt) 的 forwardPlan 按条目类型选择 send_forward_text / send_saved_card_forward / send_saved_record_forward / send_saved_rich_forward / send_combined_forward；名片不可合并、kind 87 缺 url/title/des 的富卡片不可合并时直接拒绝；媒体条目须经 MediaNative.forwardSourceEligible 来源核验，失效来源给出原因而不盲转；目标会话由 InboxScreen 的宿主选择框提供。构造与判定有真机测试，但没有任何在线转发验收；逐条转发与部分提交处理未接入 | [ ] 预览目标和条目顺序；失效来源不可盲转；部分提交不整批重发 |
| S15 | 合并聊天记录展开、头像、缩略图、原图/视频/文件按需读取；ForwardedPanels、NativeWorkspace `loadForwardedMedia` | 部分：合并转发标题/摘要/transcript文字与截断提示已有；已投影条目（发送者/标题/描述/链接）在卡片内列出前 5 条并可在站内打开网页；完整展开/头像/媒体未接入 | [ ] 嵌套路径、原顺序、外链确认、直属媒体及下载限制 |
| S16 | 撤回自己消息、撤回状态投影；ChatConversationUI、DemoStore、Rust recall | 部分：接收撤回落盘、清理附件和引用并防重放已有设备测试；主动撤回菜单经 outbox 凭据调用 recall 并映射回执的源码已接，尚无在线验收 | [ ] 可撤回边界正确；服务端拒绝不能显示成功；跨端回声一致 |
| S17 | Markdown 标题/列表/代码/表格/引用与 LaTeX；[RichMessageContentView.swift](../../ios/App/RichMessageContentView.swift)、[MathFormulaView.swift](../../ios/App/MathFormulaView.swift) | 部分：`richtext/` 的 `RichMessageParser` / `RichMessageContentView` 支持 Markdown 标题/列表/代码/表格/引用，`MathParser` / `MathFormulaView` 支持 LaTeX，已接 `MessageContent` 纯文本消息；仅宿主单测 | [ ] 与纯文本复制/引用一致；长代码与公式不阻塞滚动 |
| S18 | 位置、公众号、小程序/LiteApp、视频号视频/直播、系统/通话/支付卡与未知消息降级；[MessageCardTile.swift](../../ios/App/MessageCardTile.swift)、ChatDisplay、LinkPanels | 部分：MessageContent已有位置/链接/名片/小程序/接龙/通话/支付等安全文字投影和未知降级；业务动作/目标运行/鉴权网页未接入 | [ ] 已知卡片保真、支持动作可达；未知类型可看安全占位/原文；不声称任意小程序或直播可运行 |
| S19 | 图片/文件/视频粘贴、拖入、系统 picker、多附件草稿与文字组合；AttachmentModel、ChatComposerLayout、ChatConversationUI | 部分：`composer/` 的 `AttachmentComposer` / `AttachmentDraftBar`、剪贴板粘贴、`ComposerDraftStore` 与 `ComposerSendPlanner` 已接 `ChatScreen`，多附件草稿与文字按序组合提交；仅宿主单测 | [ ] Android Photo Picker/SAF/剪贴板等价入口；顺序、撤销、选取中切账号和取消 |
| S20 | 原始消息查看/复制、文本/链接复制、媒体共享；ChatConversationUI、LinkPanels | 部分：富卡片文字可选择复制；原始包不暴露UI，原始内容检查/媒体共享尚缺 | [ ] 复制内容准确；账号/私密信息与媒体临时文件不越权泄露 |

## 6. 媒体下载、缓存、表情与任务中心

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| M01 | 图片预览/原图、图片组折叠/展开、画廊与原消息定位；PictureModel、ChatConversationUI、[ConversationMediaShelf.swift](../../ios/App/ConversationMediaShelf.swift) | 部分：MediaReader与MediaPreviewDialog已接消息绑定、显式静态缩略/标准图片读取/预览；原图/动态/图片组/画廊未齐，preview撤回/lease失效清理已修源码，尚无端到端验证；网络读取未验 | [ ] JPEG/PNG/HEIC/WXGF/GIF/WebP；静态/动态分开验收，切后台停止播放 |
| M02 | 视频、本机缓存、视频号下载及播放；VideoModel、ChatConversationUI、Rust channels_playback | 部分：M25 视频号视频（channelsPacket → xm_session_fetch_channels_into → 校验 byteCount/sha256 → VideoView 播放 + 保存到文件）已接；普通聊天视频仍是临时文件、缺持久缓存 | [ ] 封面、原件校验、拖动/暂停/后台、过期 URL 与不可导出状态 |
| M03 | 语音接收/SILK 解码与播放；VoiceModel、VoicePanels、Rust voices | 部分：voice显式读取为有界PCM WAVE并有点击播放UI；本地WAVE边界已测，真实网络SILK/音频路由未验 | [ ] 时长、扬声器/听筒/蓝牙、并发播放互斥、中断恢复 |
| M04 | 文件下载、校验、原件保留、预览/共享；AttachmentModel、TaskActivity | 部分：[MessageFileReader.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/MessageFileReader.kt) 已接32MiB有界普通文件下载、私有暂存、verifiedFile长度/独立SHA-256复核；[MessageFileDialog.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/MessageFileDialog.kt) 接SAF选目标后显式导出；5项测试已真机通过，真实网络/导出未验 | [ ] 文件名/长度/摘要一致；取消清理半成品；SAF 导出失败不误报 |
| M05 | Wi-Fi/移动流量开关、按类型大小限制、自动预览与队列停止/重试；[WorkspaceMedia.swift](../../ios/App/WorkspaceMedia.swift)、ConnectionSettingsUI | 部分：AutoDownloadPolicy 按账号字节上限 + AutoDownloadPrefetch 仅按大小阈值预取（视为 Wi-Fi） | [ ] 网络计费状态切换、额度预留、并发上限；不自动下载超限内容 |
| M06 | O(1) 内存淘汰、磁盘索引/配额、保留原件与分类清理；[MediaCacheIndex.swift](../../ios/CoreModules/Sources/ChatStorage/MediaCacheIndex.swift)、WorkspaceMedia、[LocalPerformance.swift](../../ios/App/LocalPerformance.swift)、ConnectionSettingsUI | 部分：`mediacache/` 的 `MediaCacheStore`（SQLite 索引、按账号配额、分类清理、保留原件）、设置页「媒体缓存」入口与 `LiteTalkApplication` 低内存回调已接；没有播放器/预取使用这个缓存，iOS 的 14 天过期与 1024 条上限未对齐 | [ ] LRU/配额/缺文件重建；清缓存不删保留原件或消息；低内存回收 |
| M07 | 发送/下载中心、凭据、诊断、取消、续发/重新选择原件；TaskActivity | 部分：文字与图片/视频/文件/语音共用持久 outbox 与气泡状态；媒体任务列表、取消、续发与完整核对中心未接入 | [ ] 任务可定位会话；pending/confirmed/rejected/uncertain 区分；进程重启后可核对 |
| M08 | 保存相册、批量导出、系统共享与预览副本；[PhotosMediaExport.swift](../../ios/App/PhotosMediaExport.swift)、[BatchExportPanel.swift](../../ios/App/BatchExportPanel.swift) | 部分：普通文件MessageFileDialog已有SAF CreateDocument/显式导出及取消清理；照片/批量/共享等未齐；真实provider和端到端未验 | [ ] MediaStore/SAF 权限与容量失败；逐项结果；保留 MIME 与真实文件格式 |
| M09 | 收藏表情分页、去重缓存、排序/删除、导入与诊断；[StickerLibrary.swift](../../ios/App/StickerLibrary.swift)、[StickerLibraryPanels.swift](../../ios/App/StickerLibraryPanels.swift)、[StickerPanels.swift](../../ios/App/StickerPanels.swift) | 部分：`sticker_library` saved/reconcile 读取、收藏网格与排序（move_saved/remove_saved，expected_order 现值）、按账号 journal 登记、一次提交不重试、needs_review 保留待核销；去重缓存分页与导入未做；编译未真机 | [ ] opaque-only cursor、终止循环；修改后读回；导入恶意/损坏文件可拒绝 |
| M10 | 已添加表情包、按需下载/解包、网格与本机清理；[StickerPackCache.swift](../../ios/App/StickerPackCache.swift)、StickerLibraryPanels | 部分：已添加/发现两栏（packs added + more 翻页）、表情包详情 entries 与添加/移除（set_pack）、原条目按需读取；归档下载/解包与本机清理未做；编译未真机 | [ ] 下载并发不阻塞收信；包损坏和路径穿越拒绝；清本机副本不等同云端移除 |

## 7. 通讯录、好友和群管理

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| C01 | 私聊/群/企业微信/服务号/公众号目录分类、搜索、排序；[ContactsFeatureUI.swift](../../ios/App/ContactsFeatureUI.swift)、DirectoryModel、[WorkspaceDirectory.swift](../../ios/App/WorkspaceDirectory.swift) | 部分：Contacts只读分页/分类/搜索/名称补全已集成；ContactDirectoryStore按账号SQLite名录缓存、完整普通目录替换/OpenIM只合并与白名单字段已接，6项缓存测试已真机通过；不以缓存证明发送权限/当前群成员，在线未验 | [ ] 全量分页/增量联系人变更、OpenIM 同步、中文排序、删除投影 |
| C02 | 资料详情、头像缓存、朋友/企业字段、共同群、发起会话；ContactsFeatureUI、DirectoryModel | 部分：Contacts只读资料/头像读取已接；共同群/完整缓存/角色及好友流程未齐 | [ ] 头像异步解码/过期、群成员缓存不完整标识；失联/移除联系人行为 |
| C03 | 好友查找/请求、问候与权限草稿、确认及防重复 journal；[FriendRequestPanel.swift](../../ios/App/FriendRequestPanel.swift)、[FriendRequests.swift](../../ios/App/FriendRequests.swift) | 部分：通讯录顶栏「添加朋友」→ [FriendPanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/FriendPanels.kt)，`discover_friend` 查询 → 候选（多人歧义列出多行）→ 验证消息 + 企业微信两个隐私开关 → `send_friend_request` 一次提交；本机 journal 阻止同目标重复申请，submitting/needs_review 锁定；无在线验收 | [ ] 手机/微信号查询、多人歧义、拒绝与频控；超时先核对 |
| C04 | 新朋友列表、接受、历史与本机删除；[IncomingFriendsPanel.swift](../../ios/App/IncomingFriendsPanel.swift)、FriendRequests | 部分：通讯录顶栏「新的朋友」→ [IncomingFriendsPanel.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/IncomingFriendsPanel.kt)；列表由 sync 页 `friendRequests` 投影（MessageStore v4，最新 200 条），接受/拒绝/回复验证各一次提交，企业微信不支持回复，删除只删本机记录；无在线验收 | [ ] 请求过期/已处理、版本/身份变更、接受结果回读；本机删除语义明确 |
| C05 | 备注修改、标签浏览/成员归属补全；[ContactRemarkPanel.swift](../../ios/App/ContactRemarkPanel.swift)、ContactsFeatureUI `ContactLabelsPanel` | 部分：联系人详情页的 [ContactWriteDialogs.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactWriteDialogs.kt) / [ContactWriteRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactWriteRequests.kt) 接入备注保存/清空（版本→提交→outcome）；标签浏览/成员归属补全未接入 | [ ] 备注保存/清空、并发修改 stale；标签只浏览能力不擅称完整标签管理 |
| C06 | 仅聊天 / 不看对方朋友圈 / 不让对方看；[ContactPrivacyPanel.swift](../../ios/App/ContactPrivacyPanel.swift) | 部分：联系人详情页「朋友权限」对话框接入三个开关，open→version→submit→outcome；无在线验收 | [ ] fresh baseline 后确认写入；仅聊天时保留原限制；回读与待核对锁定 |
| C07 | 删除联系人、状态核验、保留本机记录；[ContactRemovalPanel.swift](../../ios/App/ContactRemovalPanel.swift) | 部分：删除确认对话框接入 open_contact_removal→submit_contact_removal，needs_review/不确定后禁止重试；无在线验收，本机记录语义未验证 | [ ] 明确对象和后果；重复点击不重复提交；重新添加不破坏旧记录 |
| G01 | 创建群：选择成员、预览确认、结果核验；[GroupCreationPanel.swift](../../ios/App/GroupCreationPanel.swift)、DirectoryModel | 部分：通讯录顶栏「发起群聊」→ [GroupCreationDialog.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/GroupCreationDialog.kt)；直连联系人多选 2..40、可选群名，`create_chatroom` 一次提交，created 后按 roomID 跳转；无在线验收 | [ ] 最小人数/非法成员、部分拒绝、名称、创建后跳转；不确定结果不自动重建 |
| G02 | 群成员名单/搜索/角色、添加/移除成员；[GroupManagementPanel.swift](../../ios/App/GroupManagementPanel.swift) | 部分：群聊顶栏的 [GroupManagementDialog.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/GroupManagementDialog.kt) 读取快照/角色并邀请/移出成员；群搜索和权限回读未接入 | [ ] 群主/管理员权限变化与不完整名单；确认对象、回读结果 |
| G03 | 改群名称/我在群昵称、群备注、保存到通讯录；GroupManagementPanel | 部分：群管理对话框接入改群名、我在本群昵称、群备注、保存到通讯录/移除；无在线验收 | [ ] 允许清空字段按 iOS 行为；账号服务端状态与本机显示一致 |
| G04 | 群公告查看/编辑/清空、群二维码；GroupManagementPanel、[GroupQRCodeSheet.swift](../../ios/App/GroupQRCodeSheet.swift) | 部分：群管理对话框接入公告设/清与二维码只读展示；二维码过期/保存和权限回读未接入 | [ ] 权限、公告更新失效、二维码过期/保存与重新读取 |
| G05 | 退出群并保留本机历史；GroupManagementPanel | 部分：群管理对话框有退出确认→一次提交→onLeft；在线回执与本机历史语义未验收 | [ ] 清晰确认、一次提交与核验；退出后不允许发送或管理 |
| G06 | 免打扰/置顶、折叠群联动；[ThreadPreferencesPanel.swift](../../ios/App/ThreadPreferencesPanel.swift) | 部分：ThreadPreferences + open_thread_preferences / edit_thread_preference，会话行置顶 / 免打扰，在途预览与回滚 | [ ] 先读取微信端设置再改；pending 操作不重复；通知策略同步更新 |

## 8. 朋友圈

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| P01 | 时间线、刷新/更多、详情、单人朋友圈；[MomentsPanel.swift](../../ios/App/MomentsPanel.swift)、[MomentsModel.swift](../../ios/App/MomentsModel.swift) | 部分：Moments只读feed/刷新/更多/详情及返回点赞评论文字已集成；作者朋友圈页已接独立精确游标/刷新/更多与账号校验，新增6项模型状态测试通过；真实在线内容未验 | [ ] cursor/maxId/MD5、刷新合并去重、无更多、不可见与删除状态 |
| P02 | SQLite + 密封本机留存、500 活跃窗口、本机删除/核验；MomentsPanel、MomentsModel、SQLiteInbox | 部分：`moments/retention/` 的 `MomentsRetentionStore` 提供按账号本机快照、500 活跃窗口与本机删除（不触发云端删除），`MomentsScreen` 已恢复缓存并可「删除本机记录」；仅宿主单测 | [ ] 账号隔离、重启/离线查看；本机删除不触发云端删除 |
| P03 | 九宫格/展开全部、大图/视频/相册保存、WXGF/GIF/WebP/ISAAC64；[MomentsMedia.swift](../../ios/App/MomentsMedia.swift) | 部分：九宫格（单图 / 4 图两列 / 三列，超过 9 项收起可展开）、评论图片/表情缩略图、左右翻页查看器（320px 预览缓存、1600px 原图或 VideoView）、重试与 MediaStore 相册保存已接到 JNI `xm_session_fetch_moments_into`，回执按 iOS 规则校验；WXGF/GIF/WebP 原件解码未验；新增 11 项宿主测试，仅构建未真机 | [ ] 原件解密/校验、并发取消；解码失败不显示假成功 |
| P04 | 网页/文章、视频号视频/直播、音乐/听一听、小程序/LiteApp 多类型解析与发布卡片；MomentsModel、MomentsPanel、[MomentsComposer.swift](../../ios/App/MomentsComposer.swift) | 部分：Moments分享/位置等元数据文字已有，分享卡片的文章地址可在站内打开，动态图片/视频可查看（M22）；音乐/听一听、视频号视频/直播、小程序/LiteApp 卡片打开/播放/发布及全contentStyle未齐 | [ ] 每种 contentStyle 分别对照 fixture/真机；可解析卡片不等于可运行所有目标 |
| P05 | 点赞/取消赞、评论/回复、删本人评论、删本人动态并保留标注副本；MomentsPanel、NativeWorkspace、Rust moments | 部分：详情页已接 version 门控的点赞/取消赞、评论/回复、删本人评论、删本人动态；未确认结果锁定编辑并要求重读详情，不自动重试；新增 16+3 项请求/状态测试，但按当前指示只编译未真机，在线投递未验 | [ ] 权属/状态回读、部分失败、提交后离线与重复点击；与官方客户端对照 |
| P06 | 纯文、1–9 图、单视频发表、朋友/仅自己可见；MomentsComposer | 部分：朋友圈顶栏已接发表入口，文字/1–9 图/单视频与 friends/only_me 可见性经 JNI publishMoment 一次调用提交，持久台账锁定重复发表；位置、分享卡片、visible_to/hidden_from、提醒谁看未做；新增请求/台账/状态机测试，但按当前指示只编译未真机，在线投递未验 | [ ] 图片顺序/视频封面/文本编码/可见性正确；取消与发布待核对锁不误解锁 |
| P07 | 互动收件箱、未读与全部已读/清空；MomentsPanel `MomentsInteractionsPanel`、NativeWorkspace | 部分：朋友圈顶栏已接入互动收件箱（未读徽标、全部已读、清空、点条目跳详情），列表由 `moments_sync` 回包增量累积进本机台账；随消息页下发的远端已读水位未消费、后台仅每分钟随收信同步一次、标签页无徽标；新增 9+11 项模型/控制器测试，仅编译未真机 | [ ] 点赞/评论事件增量不重复提醒；可定位详情，清空只按本机语义 |

## 9. 云端收藏、本机收藏与笔记

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| F01 | 云收藏全量分页同步、停止/续传/防循环；[CloudFavoritesPanel.swift](../../ios/App/CloudFavoritesPanel.swift)、[FavoritesModel.swift](../../ios/App/FavoritesModel.swift) | 部分：CloudFavorites只读分页/详情已集成；持久续传未齐；纯文字create有journal接线和6项新增状态测试，在线内容/写入未验 | [ ] opaque cursor、断线重启续传、删除同步、重复页与全量核对 |
| F02 | 类型/日期/标签/关键词筛选、摘要搜索、正文按需搜索最多12条且不持久化；同上 | 部分：已读取收藏的关键词/类型/标签筛选已有；日期筛选/正文按需搜索未齐 | [ ] 筛选组合与日期边界；正文读取数量/取消；未同步内容不冒充全量搜索 |
| F03 | 缺失日期/标签/摘要批量补全；同上 | 部分：只为 `tags == null` 且未删除的行按每批 ≤20 条调用 `cloud_favorite_tag_index`，命中后并入标签筛选、搜索与行展示（[CloudFavoritesScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoritesScreen.kt)）；整批失败即停止、不反复重试；日期与摘要补全仍缺；仅编译未真机 | [ ] 批量边界与进度、停止/恢复、失败单项提示 |
| F04 | 文字/网页/图片/视频/短视频/文件/SILK 原件校验下载与播放导出；CloudFavoritesPanel、FavoritesModel、WorkspaceMedia | 部分：详情 `rich.assets` 中的 image / video / file 可逐项经 `xm_session_fetch_favorite_into` 下载到私有缓存并流式写入 SAF 目标，回执必须是 `verifiedFile` 且字节数与 SHA-256 与本地文件一致（[FavoriteAssetReader.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/FavoriteAssetReader.kt)）；`kind = body` 的笔记正文只用于编辑；缩略图显示、视频播放、过期原件与 >200 MiB 流式下载未做；仅编译未真机 | [ ] 每类型源权限/摘要/长度、过期原件、流式大文件、正确 MIME |
| F05 | 收藏聊天记录、原顺序/外链确认/直属媒体；CloudFavoritesPanel、ForwardedPanels | 部分：`favorites/local/` 的 `ChatRecordFavoriteDialog` 从多选消息生成聊天记录快照（原顺序、外链确认、直属媒体需下载回调），多选底栏已接；`downloadMedia` 未注入，直接媒体暂不可选 | [ ] 嵌套记录与原件路径不串项；只下载用户选择项目 |
| F06 | 新建/编辑文字网页收藏；聊天另存文字/网页/单聊原图原视频；[FavoritesPanel.swift](../../ios/App/FavoritesPanel.swift)、CloudFavoritesPanel | 部分：文字新建、链接新建（`save_link`）与链接编辑（`edit_link`，带 id + sequence）统一走 [CloudFavoriteCreate.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoriteCreate.kt) 的 `FavoriteCreator`（按账号持久 journal、单次提交、不确定结果锁定）；聊天另存文字/网页/位置/单聊图片视频已由 [ChatScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt) 的 runFavorite 按 favoriteDecision 分发（batch2 构造测试真机通过）；全部未做在线 mutation | [ ] 预览确认与 read-back；云端写入一次提交、未知结果锁定核对 |
| F07 | 单条删除、批量 2–10 删除/追加标签；CloudFavoritesPanel、FavoritesModel | 部分：单条删除/改文字/改标签已有入口；新增标签目录面板（`cloud_favorite_catalog` 的 rename / delete / bind / unbind / create，带 revision，异常或 `needs_review` 即锁定需重读）与批量面板（`delete_batch` 2–10、`add_tags_batch` 2–20、每条 1–12 个标签），回执 `deleteResults` / `tagResults` 逐项展示（[FavoriteManagePanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/FavoriteManagePanels.kt)）；没有在线写入验收，仅编译未真机 | [ ] 数量边界、每项回读、部分成功、不重复写入 |
| F08 | 云笔记结构化编辑：段落、链接、待办、分隔线、PDF、同账号位置卡；云收藏原件适配 | 部分：云笔记新建与编辑已接（`favorite_notes::Request` 的 `create` / `edit`，经 `xm_session_favorite_upload`）；编辑前先取回 `body` 原件并用严格解析器还原段落与媒体锚点，识别不了的标记一律只读，保留的附件按锚点原样送回（[FavoriteNotes.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/FavoriteNotes.kt)）；笔记内媒体上传、链接/待办/分隔线/PDF/位置卡未做；仅编译未真机 | [ ] 读取→编辑→预览→发布→回读；原结构和附件关系保留；HEIC/MOV→JPEG/MP4 |
| F09 | 按账号本机收藏、笔记草稿；发布配置预检/预览确认；[FavoritesPanel.swift](../../ios/App/FavoritesPanel.swift)、FavoritesModel | 部分：`favorites/local/` 的 `LocalFavoritesScreen` 提供按账号本机收藏、笔记草稿与发布预览确认（确认后才写云端），MeTab「本机收藏」入口已接；仅宿主单测 | [ ] 本机新增/编辑/删除/重启恢复；未点发布不写云端；切账号不串草稿 |

## 10. 通话、通知、后台与安全

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| V01 | 单聊语音/视频呼出、来电横幅、确认接听/拒绝、结束与结果；[WorkspaceCalls.swift](../../ios/App/WorkspaceCalls.swift)、[CallFeatureUI.swift](../../ios/App/CallFeatureUI.swift) | 部分：语音呼出（`dial_voice_call` 带 peer / confirmed_peer / created_at，仅直聊非群非文件传输非自己）、前台同步页 `callEvents` 驱动的来电横幅（接听 / 拒接，按 id 去重、过期丢弃、`consumed` 不回放）、320 ms `voice_call_state` 轮询（`busy` 160 ms 重试、65 分钟上限）与终态文案已接（[CallController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallController.kt)、[CallNotices.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallNotices.kt)、[CallUi.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallUi.kt)）；视频呼出与在线通话未验收，仅编译未真机 | [ ] 双真机互通；忙线、取消、超时、远端挂断与权限拒绝 |
| V02 | 麦克风采集、音频播放、静音/扬声器/耳机路由；[CallDeviceAudio.swift](../../ios/App/CallDeviceAudio.swift)、Rust call_audio | 部分：`ready` 时经 `xm_session_take_call_audio` 取端口，由本机 AudioRecord / AudioTrack（16 kHz 单声道 PCM16、320 样本帧）收发，麦克风默认静音、解除静音后采集 generation 变化，可静音与切换扬声器（[CallAudioEngine.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallAudioEngine.kt) 与 [jni_bridge.c](../../android/app/src/main/cpp/jni_bridge.c) 通话端口段）；回声消除、蓝牙与耳机路由、音频焦点与中断隔离未做，仅编译未真机 | [ ] AudioRecord/Track 或等效实时链路；回声、蓝牙、音频焦点、中断与 generation 隔离 |
| V03 | 视频解码显示、摄像头采集编码/开关/切换与关键帧；[CallVideo.swift](../../ios/App/CallVideo.swift)、[CallVideoSender.swift](../../ios/App/CallVideoSender.swift) | 部分：`calls/video/` 的 `CallVideoRenderer` / `CallCameraEncoder` 用 MediaCodec + Camera2 解码采集编码，`CallController` READY 后取视频端口、所有 teardown 关闭会话；仅宿主单测，无真机 | [ ] MediaCodec/Camera 路径、旋转/镜像、前后台、重连关键帧、资源释放 |
| V04 | 群语音/视频创建、加入、邀请成员、名册与多轨显示；CallFeatureUI、WorkspaceCalls | 部分：群会话可 `create_conference`（成员 ≤40）、通话中 `invite_conference_members`（45 秒内未回执即视为未确认，不再重发）、横幅可 `join_conference` 加入，名册与邀请摘要按回执展示（[CallController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallController.kt)）；多轨混音与群视频未做，仅编译未真机 | [ ] 多人不同版本、角色/成员变化、只语音/观看视频、个别轨失败 |
| V05 | 应用内悬浮/全屏/停靠/系统画中画与通话中聊天；CallFeatureUI、WorkspaceCalls | 部分：`calls/video/` 提供 DOCKED/FULLSCREEN/FLOATING 布局、`CallVideoForegroundService` 与系统 PiP（API 31+ autoEnter，API 26–30 `onUserLeaveHint`），`CallVideoHost` 的 voiceContent 承接通话界面；仅编译/宿主单测 | [ ] Android PiP/前台服务等价行为；导航/旋转/锁屏不意外结束或泄漏画面 |
| N01 | 前台横幅、声音开关、阅读中/静音会话/已读抑制、节流；[WorkspaceNotifications.swift](../../ios/App/WorkspaceNotifications.swift)、[MessageAlertPolicy.swift](../../ios/CoreModules/Sources/ChatCore/MessageAlertPolicy.swift)、SyncActivity | 部分：MessageAlerts 逐行移植 iOS 策略（追平后判定、2 秒/120 秒窗口、未读与免打扰/阅读中/不可用抑制、每键只判一次）；仅后台收信时发系统通知（每会话一条、不含正文、点按定位会话）；前台应用内横幅、声音与节流未做；宿主单测 12 项，投递只编译 | [ ] 已提交消息驱动提醒；不重复通知历史；Android channel/DND/音量策略实际验证 |
| N02 | 系统权限面板/测试通知、角标、通知点击定位与快捷回复；[MessageNotificationsUI.swift](../../ios/App/MessageNotificationsUI.swift)、XiaoeMeiApp | 部分：设置页有通知权限状态/系统设置跳转；通知点击定位会话已接（MainActivity → WorkspaceShell）；测试通知/角标/快捷回复未接入 | [ ] 权限拒绝/关闭 channel、锁屏隐藏内容、PendingIntent 账号隔离、回复再次确认目标 |
| N03 | 后台现有连接 passive push/heartbeat、低电量/锁屏受保护数据处理；WorkspaceNotifications、WorkspaceReception、NativeWorkspace | 部分：设置「离开后继续接收消息」按账号保存（默认关）；开启后界面不可见时启动 specialUse 前台服务（常驻通知 +「停止接收」+ 部分唤醒锁），复用现有 sync 循环（后台 15 秒一轮、每分钟同步朋友圈互动），「返回」退到后台；Rust passive push / wake 回调 / 事件位未接；只编译，无 Doze/厂商验证 | [ ] 前台服务类型/常驻通知与用户控制、Doze/省电/厂商限制/断网；不承诺无限后台收信 |
| Q01 | 普通/私密模式、一对一公钥配对卡/QR/指纹、导入核验；[PrivateConversationUI.swift](../../ios/App/PrivateConversationUI.swift)、[PrivateMessageCodec.swift](../../ios/App/PrivateMessageCodec.swift) | 部分：单聊顶栏「私密模式」本机开关、公钥名片文本导入/导出与指纹核对、重置配对、Keystore + 生物识别解锁；名片二维码未做，只编译 | [ ] Android↔iOS 双向协议互通；错误对端、重置与旧卡拒绝 |
| Q02 | 私密文字/图/视频/语音/表情/文件封装 `.xmepriv`；PrivateMessageCodec、[PrivateMessageVault.swift](../../ios/App/PrivateMessageVault.swift) | 部分：Kotlin 实现同一信封格式（P-256 HPKE 双封装 + AES-GCM 256KiB 分块），宿主单测打开 Swift 向量、Swift 复核脚本打开 Android 密文；文字/图片/视频/文件/语音入口已接，表情未接；未真机 | [ ] P256/封装/序列化精确兼容；maxEnvelope 16MiB、maxPayload 15MiB、256KiB chunk 边界；损坏/错误配对拒绝 |
| Q03 | 私密本机密封、解锁/重锁、撤回/重试、生物识别销毁本机记录与配对；PrivateConversationUI、PrivateMessageVault | 部分：每会话保险库目录、后台即锁、FLAG_SECURE、生物识别销毁本机密文与配对并删除本地消息；撤回/重试未做，只编译 | [ ] BiometricPrompt/Keystore；后台锁定；销毁失败一致性；不能删除对方副本 |
| Q04 | App switcher 隐私遮罩、受保护数据不可用时暂停、账号隔离；[AppSwitcherPrivacy.swift](../../ios/App/AppSwitcherPrivacy.swift)、NativeWorkspace | 部分：登录与 inbox 锁屏暂停；无完整遮罩 | [ ] 最近任务缩略图/截屏策略；密钥/通知/临时预览与明文日志检查 |
| Q05 | 网络目标、原件来源、句柄/取消与会话 lease 生命周期；[NativeLink.swift](../../ios/App/NativeLink.swift)、[RustSession.swift](../../ios/CoreModules/Sources/WeChatTransport/RustSession.swift)、[SpecializedOperations.swift](../../ios/CoreModules/Sources/WeChatTransport/SpecializedOperations.swift) | 部分：RustSession生命周期锁、generation/featureCall lease、MediaNative受控transfer与当前消息回查已有；推送/实时端口及长期并发仍待验 | [ ] 取消/close/回调并发压力；过期会话不能写入新账号；media 队列不阻塞控制链路 |

## 11. 支付与鉴权网页

| ID | iOS 功能与实现源 | Android 状态 | 验收清单 |
| --- | --- | --- | --- |
| W01 | 红包卡片、领取前检查、拆开、详情/刷新；[PaymentPanels.swift](../../ios/App/PaymentPanels.swift)、NativeWorkspace、Rust payments 扩展 | 部分：卡片可点开，红包检查 / 一次性拆开 / 明细翻页已接到请求层与 journal；只编译未在线 | [ ] 已领取/过期/他人红包/群红包；真实授权账号一次操作与回读，明确待核对结果 |
| W02 | 转账卡片、查询、收款、退还确认、事件驱动只读状态；PaymentPanels | 部分：转账查询 / 确认收款 / 退还（二次确认）已接到请求层；只编译未在线 | [ ] 接收方、金额和状态准确；已收款/过期/退还；不得把 UI 点击当服务端成功 |
| W03 | 本机 WCPaySign 密钥设置/校验/恢复默认；PaymentPanels `WCPaySignKeySettingsRow` | 部分：AndroidKeyStore 保存的 32 位十六进制密钥输入 / 校验 / 留空删除 / 默认值；只编译未在线 | [ ] 32位十六进制输入、安全存储、账号作用域核对、不出日志 |
| W04 | 群收款说明和未知支付内容降级；PaymentPanels | 部分：群收款详情查询与付款人列表已接到请求层；发红包 / 主动转账不在范围；只编译未在线 | [ ] 支持动作与只读说明明确；不外推“发红包/主动转账/完整钱包”能力 |
| W05 | GetA8Key 五路由、鉴权 WebView、UA/重定向 headers/WeixinJSBridge；[WeChatWebViewerCore.swift](../../ios/CoreModules/Sources/ChatCore/WeChatWebViewerCore.swift) | 部分：`web_a8key`（platform=android）解析、MicroMessenger UA、httpHeaders 主帧注入/同主机重载、换账号清空 cookie/存储/HTTP 认证、weixin110 与 actionCode 4 横幅；只编译与宿主单测，WeixinJSBridge 未接 | [ ] minor/mp/pay/general/3rd 分别核验；Android WebView 登录态、跳转、TLS 与 cookie 范围 |
| W06 | 聊天/朋友圈/本机收藏/云收藏/合并转发统一网页入口；LinkPanels、MomentsPanel、FavoritesPanel、CloudFavoritesPanel、ForwardedPanels | 部分：聊天消息（attachedLink / forwardRich.fields.url）与云收藏详情链接在站内 `WeChatWebScreen` 打开；朋友圈分享卡片（`mp.weixin.qq.com/s` 文章地址，scene=3）与合并转发记录条目内的 `linkUrl`（scene=1/2）也在站内打开；本机收藏入口依赖 F09，未接 | [ ] 默认站内打开；公众号阅读/点赞/评论真机验证；不支持链接有明确降级 |

## 12. Rust / 平台桥接交付边界

权威清单为 [ProtocolBridge.h](../../ios/App/ProtocolBridge.h)、[session_ffi.rs](../../rust/crates/protocol-bridge/src/session_ffi.rs)、[session_ffi_moments.rs](../../rust/crates/protocol-bridge/src/session_ffi_moments.rs) 和 iOS 的 SpecializedOperations。Android `XmNative` 的早期注释所说“通用 JSON 暴露完整协议”只覆盖 `Request` 控制面；以下专用接口必须独立绑定，不能把大文件、二进制音视频或回调塞进 2MiB JSON 回复路径。

| 桥接族 | 必须保持的契约 | Android 现状 / 验收 |
| --- | --- | --- |
| JSON 控制请求 | `xm_session_call` / `xm_session_call_forwarded`、账号与 generation；普通 request 64KiB、reply 2MiB；转发等有独立上限 | 基本 call、foreground generation、text client ID 已有，forwarded 专用入口未包装；[ ] 按动作边界与错误码验证，不放宽全局大小掩盖问题 |
| 路由/授权 | prepare/refresh/is_direct/coverage/probe/profiles_match、direct_route 的原 vault binding | discovery/new 已有；[ ] 补齐管理接口与原槽不变性 |
| FD 传输 | `xm_file_transfer_new/cancel/progress/free`、`send_file_from_fd`、`send_original_picture/video`、各 `fetch_*_into` | MediaNative.Transfer及file/video/original-picture只读fetchInto已包装；上传接口与普通文件新增 `xm_session_fetch_file_into_bounded` 与MessageFileReader/SAF接线（32MiB上限），网络未验；视频/原图产品流程未齐；[ ] FD 所有权、取消、落盘 journal、短写/磁盘满、检查摘要 |
| 图片/音频/表情 | send_picture/video/voice/sticker、fetch_voice/sticker/library/pack、decode_imported_silk、make/save_prepared_sticker、preview/reservation/eligibility | 已有picture/voice preview、offer与transfer取消/进度，MediaReader仅开放静态图/WAVE；表情与媒体发送仍缺；[ ] 二进制边界、状态/trace、临时内存释放 |
| 朋友圈媒体 | prepare_moments_media → 独立 job_into → job_free、publish_moment | 未包装；[ ] admission 与独立下载队列、one-shot/job 生命周期 |
| 收信唤醒 | push_foreground、set_push_wake、take_push_events、passive_push、network_path、update_push_cursor、scene_parked、drain_push | 仅 push_foreground generation 已包装，完整唤醒族未齐；[ ] 回调跨 JNI 线程 attach/detach、关闭后不回调、无电量忙轮询 |
| 实时通话 | take_call_audio/video/conference_video；audio render/capture/mute/generation；video pop/free/watch/resync/camera 与 conference tracks/identity | 未包装；[ ] 端口生命周期和实时线程；native frame 确保一次释放 |
| 宿主回调 | `xm_vault_*` 与 `xm_decode_wxgf_still` | 已有基础；[ ] 不能因为两个回调通过就宣称全部平台接口可用 |
| 模型/本机逻辑 | ChatCore 的身份、提醒、窗口、接收调度；ChatStorage 的 SQLite/缓存索引 | Android 已有 SQLite MessageStore 与部分策略，尚无等价完整实现；[ ] 共用 Fixtures 的序列化/策略/投影金样对照 |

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

## 15. 2026-12-20 合并 dev2ios 后新增的 iOS 能力（增量缺口）

2026-12-20 解决 PR #2 冲突并合并 `origin/dev2ios`（merge c8a98bdb；随后 aa85ad45 把 `Extensions/` 移入 `ios/` 以匹配 Xcode 工程路径）。合并后 iOS 非测试 Swift 201 文件 212,583 行（其中 `ios/App` 113 文件），Android 65 个 Kotlin 文件 20,827 行。dev2ios 新增 176 个非测试 Swift 文件（约 +148k 行）、13 个 protocol-bridge 新源文件和新 crate `rust/crates/wechat-ext-miniprogram`。合并后 `cargo test --workspace` 796 项通过；Android assembleDebug/assembleDebugAndroidTest 成功；34 套 351 项 instrument 在 RFCW70RX3VA 通过。Android 本轮唯一源码适配是 `send_typing` 契约（`thread_id` 字段、`typing_status` 回执）。

本轮在 `android/app/src/main` 全量关键词检索（miniprogram、piliplus、send_picture、send_video、send_voice、send_sticker、red_packet、WebView、OCR、NotificationChannel 等均 0 命中），并对照 `session_ffi::Request`：合并新增 20 个 variant，Android 的 17 个 action 中 0 个引用它们。以下为新出现的功能面，状态均为「未接入」（尚无实现，不是验收失败）：

| 增量领域 | iOS / 共享 Rust 新实现（合并后） | Android 现状 |
| --- | --- | --- |
| 小程序 / 小游戏运行时 | `ios/CoreModules/Sources/ChatCore` 下 MiniProgram* + MiniGame* 69 文件 42,093 行，另有 MiniProgramBuiltIns 内建小程序 55 文件；新 crate `rust/crates/wechat-ext-miniprogram`；`session_ffi_miniprogram.rs`、`miniprogram_card.rs`；`ios/App/MiniProgramPanels.swift` 2,298 行 | 部分（M23）：`miniprogram/` 已接 usage / search / launch + progress 的目录面板；asset / bridge / attr / send_mini_program_card 只有构造器；wxapp 运行时与图标未接，见第 34 节 |
| PiliPlus 页签 | `ios/App/PiliPlus*.swift` 17 文件 28,763 行（API、Protobuf/gRPC、播放器、PGC、动态、设置、分享） | 部分（M23）：推荐/热门/排行/直播/番剧/搜索/视频详情/弹幕/评论直连 bilibili，写操作未接，见第 34 节 |
| 视频号、看一看、听一听、微信状态、位置共享 | TextStatusAndTingPanels.swift 7,340 行、FinderAndUtilitiesPanels.swift 5,223 行、TopStoryPanel.swift 1,901 行、VideoStreaming.swift 446 行、LocationAndTrackRoomPanels.swift 512 行；`video_stream.rs`、`session_ffi_video.rs` | 未接入（只有消息卡片文字投影） |
| 公众号 / 服务号 hub、文章阅读与搜索 | OfficialAccountsAndSearchPanels.swift 4,495 行、OfficialAccountsHub.swift 519 行；ChatCore 的 OfficialArticleReader.swift、WeChatWebViewerTools.swift | 部分（M23）：公众号列表/订阅号流/搜索/资料页/关注，文章走 WeChatWebScreen，见第 34 节 |
| 通讯录增强 | ContactsHome.swift 556 行、ContactLabelsUI.swift 442 行、DirectoryToolsPanel.swift 1,446 行；新 Rust `directory_tools` / `edit_directory` action | 未接入（Android 仅有只读目录） |
| 个人资料 / 在线设备 / 扫码 | ProfileAndOnlineDevicesPanels.swift 2,531 行、QRScannerAndPersonalQR.swift 1,984 行 | 部分（M23）：个人资料/隐私/在线设备/我的二维码/电脑登录确认与九类扫码结果页，见第 34 节 |
| 翻译与 OCR | MessageTranslateAndOCR.swift 601 行；wechat-ext-compat 的 msg_translate.rs、voice_trans.rs | 未接入（只有纯文本消息） |
| 云笔记 / 云收藏媒体 | CloudNoteEditor.swift 1,173 行、CloudFavoriteMedia.swift 418 行；favorite_assets.rs、favorite_chat.rs、favorite_notes.rs、favorite_tags.rs；`cloud_favorite_catalog` action | 未接入（Android 云收藏只有分页只读与文字新建） |
| 发现页 / 工具 / 功能桥 | DiscoverAndMeTabs.swift 421 行、MobileFeaturesBridge.swift 1,927 行 | 部分（M23）：五栏（消息/通讯录/发现/PiliPlus/我）+ 发现/我两页 + global_web_search 面板，见第 34 节 |
| 系统扩展 | `ios/Extensions/XiaoeMeiShareExtension`、`XiaoeMeiWidgetExtension`（分享扩展与小组件） | 无 Android 等价入口 |

另外，dev2ios 与上游 4.8.0 同步带来的通话路由 / voipmt 群呼、撤回后重新编辑、联系人资料回填等仍属第 7、10 节已记的既有缺口（Android 的支付仍未接入，通话、私密会话、后台通知已分别在 25、26、27 节部分适配；表情与媒体发送已在第 21、23 节部分适配，群管理与联系人写操作已在第 17 节部分适配）。Android 的出站 typing 已按新契约接线（thread_id；返回 typing_status）；入站 typing 的 `take_typing_pushes` 在合并中用空 shim 保持编译，没有实际推送来源。

本节只核对新增的缺口规模，没有逐项改写第 1–14 节的既有状态（仍多为「未接入 / 部分」）；后续实现需各自补充证据后再更新。

## 16. 2026-12-20 首批消息动作适配

本轮在合并后的 `main` 上接入五个消息动作，均为请求构造 + Chat 真实菜单/表单入口，**没有新的 Rust 协议实现，也没有在线发送或回执验收**：

- 拍一拍：消息菜单按 iOS 规则选目标（出站自己、群入站发送者、私聊入站对端），调用 `send_pat`，只有 `patReply.accepted` 才显示成功。
- 群接龙：群聊消息菜单提供「发起接龙」；消息有 `attachedGroupNote` 种子时提供「参与接龙」并带原 `note_id`/`author`，把原条目录入 `entries` 三元组后追加本次内容。种子不完整时禁用并给出原因。
- 分享名片：`ContactCardPickerDialog` 从本地普通联系人目录加载/搜索，构造 `send_contact_card`；企业身份和自身不会进入候选。
- 分享链接：表单字段标题/URL/摘要/缩略图，构造 `send_share` 并映射四种交付回执。
- 分享音乐：表单字段标题/URL/歌手/专辑/封面/音频/歌词/时长，构造 `send_music_card`（`subtype` 由 Rust 默认）。

实现位置：[ChatActionRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatActionRequests.kt)、[ChatScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt)、[MessageActionDialogs.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/MessageActionDialogs.kt)、[MessageActionSheet.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/MessageActionSheet.kt)、[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt)、[InboxScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt)。

同时修正功能请求 binding 白名单：`ACTIONS_WITH_ACCOUNT` 21 项、`ACTIONS_WITHOUT_GENERATION` 37 项；新增脚本 [check_feature_action_bindings.py](../../android/scripts/check_feature_action_bindings.py) 直接对照 `session_ffi.rs` 的 `Request` enum。

2026-12-20 在 Samsung RFCW70RX3VA / Android 16 上实际执行：`assembleDebug` 与 `assembleDebugAndroidTest` 成功；`androidTest` **34 套 364 项** instrument 通过（33 套非 Compose 345 项一次通过，`PyPrimitivesTest` 19 项单独一次通过）；`cargo test --workspace` 796 项通过、0 失败。新增/更新测试：[ChatActionRequestsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/chat/ChatActionRequestsTest.kt) 35 项（+10）、[FeatureRequestBindingTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/FeatureRequestBindingTest.kt) 12 项（+3）。没有在线发送、回执、动画、重试/核对 UI 或 UI 自动化截图证据，相关验收框保持未勾选；其余缺口仍见第 4–15 节。

## 17. 2026-12-20 第二批：群管理与联系人写操作

本轮在合并后的 `main` 上添加群管理对话框和联系人写对话框，均为共享 Rust 请求构造 + 产品入口 + 结果状态机；没有新的 Rust 协议实现，也没有在线验收。

- 群管理：聊天顶栏入口 `GroupManagementDialog` 先 `open_group_management` 取快照与 version，支持群名、我在本群的昵称、群公告设/清、群备注、邀请/移出成员、保存到通讯录、二维码只读展示、退出群。每次写都使用新的 lowercase UUID operation + 已读 version；`needs_review` / `approvalRequired` / 非终态 / 无法解析 / 异常后锁定编辑，只能重新读取快照，不自动重试。公告校验镜像上游上限（字符数、UTF-8 字节、bidi、换行与首尾空白）。
- 联系人：联系人详情页入口 `ContactWriteDialogs` 接入备注、朋友权限（仅聊天 / 不看对方朋友圈 / 不让对方看）和删除联系人；open → version → submit → outcome。`needs_review` / `awaiting_readback` / `approvalRequired` / `partial_pending` / 结果无法确认时锁定并提示关闭重开，不自动重试。删除成功返回并刷新目录，备注或权限成功回读后刷新详情。
- 实现：[GroupManagementRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/GroupManagementRequests.kt)、[GroupManagementDialog.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/GroupManagementDialog.kt)、[ContactWriteRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactWriteRequests.kt)、[ContactWriteDialogs.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactWriteDialogs.kt)、[ChatScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt)、[ContactsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactsScreen.kt)。
- 测试与证据：2026-12-20 在 Samsung RFCW70RX3VA / Android 16 上实际执行 `assembleDebug`、`assembleDebugAndroidTest` 成功；35 套非 Compose 376 项一次 `am instrument` 通过；`ContactWriteDialogsTest` 2 项另有前台单独通过记录。设备重新连接后，`PyPrimitivesTest` 19 项也完成了本轮复跑并全部通过，但证据是**按方法分段**而非一次连续运行：5 项组前 4 项通过后第 5 项挂起，该第 5 项单独通过；其余 14 项单方法运行中 11 项直接通过，3 项因 30 s 息屏超时，`svc power stayon usb` 后重跑通过。合并的 Compose 分组运行在本机会挂起。新增 [GroupManagementRequestsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/contacts/GroupManagementRequestsTest.kt) 16 项、[ContactWriteRequestsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/contacts/ContactWriteRequestsTest.kt) 12 项、[ContactWriteDialogsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/contacts/ContactWriteDialogsTest.kt) 2 项，[FeatureRequestBindingTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/FeatureRequestBindingTest.kt) 15 项（+3）。`check_feature_action_bindings.py` 输出 21 个带 account 动作、37 个不带 generation 动作。
- 边界：没有在线群或联系人写验收；没有验证权限变更、服务端读回、退群投递、朋友圈权限组合、二维码过期/保存、标签浏览/成员归属补全或删除好友后的本机历史语义。请求构造与 UI 锁态测试不能视为端到端完成；相关验收框保持未勾选。

## 18. 2026-12-20 朋友圈互动写入（请求/UI 层）

本轮在合并后的 `main` 上接入朋友圈详情页的互动写入，仍复用共享 Rust 的 `moments_submit` / `moments_forget`，**没有新增 Rust 协议实现，也没有在线投递或服务端回读验收**。按用户当前指示，全部功能对齐前不做真机测试，本节只有编译证据。

- 协议形状：intent 逐键对齐 [moments.rs](../../rust/crates/protocol-bridge/src/moments.rs) 的 `Intent`（`account`/`operation`/`post`/`version`/`kind`/`content`/`comment`/`reply_comment_id`/`reply_comment_id2`/`reply_username`），可选键一律显式写 `null`；`generation` 仍由 `InboxController.bindFeatureRequest` 注入，`account` 只写在 intent 里。
- 版本门控：每次写入使用刚读取详情的 `version`（64 位小写十六进制）和新的小写 UUID operation；详情重读成功后才解除锁定，写入期间禁止读取与第二次写入。
- 交互约束：仅在服务端报告 `liked=false` 时提供点赞、`liked=true` 时提供取消赞，`liked=null` 时两者都拒绝并提示重读详情；评论正文按 UTF-8 字节校验 2000 上限；回复目标必须按 (`username`,`id`,`id2`) 在当前详情里唯一定位，缺编号或无 id2 规范串时禁用；删除评论限本人评论或本人动态下的评论，删除动态限本人。
- 结果语义：只有回执 `status=accepted` 才应用返回的快照/单条并解锁；`not_submitted` / `needs_review` / `rejected` / `approval_required` / 回执不匹配/畸形/异常一律锁定编辑并提示重新读取详情，不自动重试。后台或关闭详情打断写入时同样锁定并提示结果未知，绝不重发。`delete_post` 接受后从本地列表移除该动态并关闭详情。
- 实现：[MomentsWriteRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsWriteRequests.kt)、[MomentsWritePanel.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsWritePanel.kt)、[MomentsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsScreen.kt)、[MomentsModel.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsModel.kt)。
- 测试与证据：新增 [MomentsWriteRequestsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/moments/MomentsWriteRequestsTest.kt) 16 项、[MomentsModelTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/MomentsModelTest.kt) 17 项（+3）。2026-12-20 本机实际执行 `./gradlew :app:compileDebugKotlin` 与 `:app:compileDebugAndroidTestKotlin` 均 BUILD SUCCESSFUL，`check_feature_action_bindings.py` 仍输出 21 个带 account 动作、37 个不带 generation 动作。**这些测试尚未在设备上运行**，不能替代 instrument 记录。
- 边界：未做发布（纯文/1–9 图/单视频、可见性、位置、媒体上传）；互动收件箱见第 19 节；`moments_forget` 只有构造器、没有 UI 入口。P06 仍为未接入，P05 的验收框保持未勾选。

## 19. 2026-12-21 朋友圈互动收件箱（本机台账 + moments_sync）

本轮接入朋友圈互动收件箱。共享 Rust 没有「读取互动通知列表」的动作，列表由客户端累积每次 `moments_sync` 回包的 `interactions` 得到，因此这是**本机台账语义**而非服务端通知列表；本节只有编译证据，没有真机或在线验收。

- 协议形状：`moments_sync` 只带宿主注入的 `generation` 与可选的 base64 游标，不带 `account`；`moment_notices_read` 由宿主注入 `account`+`generation`，只带 `through`。
- 台账：MessageStore 升级到 v3，新增 `moments_interactions(account TEXT PRIMARY KEY, value BLOB NOT NULL)`；提交为乐观并发（先比对库中旧 blob，再整块替换），单块上限 2 MiB。台账含游标、互动列表（≤300，按时间降序）、未读集合、已读水位与远端清零去重集合。
- 同步：一次触发只发一次 `moments_sync`，不追 `has_more`；回执 `kind`/`account` 不符、缺 `momentsSync`、游标 base64 非法或超过 4096 字节，以及「游标回退」（回执游标为空而台账已有游标）都判为回执无效，内存与台账都不动；落库失败同样不动内存。
- 未读：只有他人发起、且 `created_at` 大于已读水位的互动才计入未读，自己给自己的互动不计；按 id 去重。
- 已读（本地优先）：先把新状态落库，成功后才改内存并放行；落库失败保留未读且不发协议。水位只有真正前进、且不超过 `now + 300 s` 时才发 `moment_notices_read`；回执未确认或失败时保留本机已读并提示其他设备尚未确认。「清空」只清本机列表，保留游标与水位，不发协议。
- 定位详情：点条目先本机标已读，再按 `post_id` 打开详情；编号不是规范非 0 u64 时提示编号无效，不加载占位动态。
- 实现：[MomentsInteractionsModel.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsInteractionsModel.kt)、[MomentsInteractionsController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsInteractionsController.kt)、[MomentsInteractionsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsInteractionsScreen.kt)，以及 [MessageStore.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/storage/MessageStore.kt) 的 v3 台账、[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) 的宿主、[WorkspaceShell.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt) 的控制器提升、[MomentsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsScreen.kt) 的顶栏入口与面板分支、`MomentsReadState.openPostById`。
- 测试与证据：新增 [MomentsInteractionsModelTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/moments/MomentsInteractionsModelTest.kt) 9 项、[MomentsInteractionsControllerTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/moments/MomentsInteractionsControllerTest.kt) 11 项。2026-12-21 本机执行 `./gradlew :app:compileDebugKotlin` 与 `:app:compileDebugAndroidTestKotlin` 均 BUILD SUCCESSFUL，`check_feature_action_bindings.py` 仍输出 21 个带 account 动作、37 个不带 generation 动作。**这些测试尚未在设备上运行**，不能替代 instrument 记录。
- 边界：随消息页下发的远端已读水位（`momentNoticesRead`、`readControls` op 7）未消费；没有后台或消息页触发的同步宿主；只有朋友圈顶栏有未读徽标，标签页没有；`moments_sync` 回包内的 `moments` 快照与 `moments_feed` 回包是否同构未确认；P07 验收框保持未勾选。

## 20. 2026-12-21 朋友圈发表（发表台账 + JNI 发布通道）

朋友圈顶栏新增发表入口，支持纯文字、1–9 张图片或单个视频（图与视频互斥）以及「朋友可见 / 仅自己可见」。发表不进 outbox：控制 JSON（`{generation, intent}`）与媒体字节数组经新增的 JNI `publishMoment` 一次调用提交到 `xm_session_publish_moment`，Rust 在任何网络 I/O 之前记录 operation 与 `last_publish_time`，同一 operation 不可能被发表两次。本节只有编译证据，没有真机或在线验收。

- 意图形状：`account`、`operation`（规范 UUID）、`createdAt`（u32 秒，必须大于上次发表时间且与当前时间相差 ≤60 s）、`visibility`、`visibleUsers` / `visibleTagIds` / `hiddenUsers` / `hiddenTagIds` / `remindUsers`、`content`（≤16 KiB，只允许制表/换行/回车）、`mediaKind`（`none` / `images` / `video`）、`videoDurationSeconds`、`fileEncrypted`；`platformContext` 由设备信息构造，为空时不写。多余键会被 Rust `deny_unknown_fields` 拒绝。
- 媒体：图片一律重编码为 JPEG（4 B..4 MiB）按 2400/1800/1200 阶梯压缩，PNG 不会原样上传；视频不转码，只收 MP4 ≤16 MiB 且 1..120 s，并用 0 秒帧生成封面（长边 320/260/200，4 KiB..192 KiB）。`images` 需 1..9 项，`video` 需恰好 2 项（MP4 + 封面 JPEG）。
- 台账：`PreferencesMomentsPublishJournal`（SharedPreferences，128 KiB 上限）记录 prepared → submitting → 终态，同账号同时只有一条未决发表。`createdAt` 单调预约，设备时间倒退或超前 60 s 以上时停用发表。进程重启后停在 submitting 的记录降级为 needs_review 并保持锁定。
- 回执：`accepted` / `accepted_sync_pending` 清空草稿并强制刷新列表；`not_submitted` / `rejected` 解除预约、保留草稿；`needs_review`、异常或等待被中断则锁定入口，需用户在官方微信核对后手动解锁。发送前有「只发表一次这条朋友圈？」确认对话框。
- 回执：`accepted` / `accepted_sync_pending` 清空草稿并强制刷新列表；`not_submitted` / `rejected` 解除预约、保留草稿；`needs_review`、异常或等待被中断则锁定入口，需用户在官方微信核对后手动解锁。发送前有「只发表一次这条朋友圈？」确认对话框；页面在提交协程启动之前被关闭时直接丢弃预约（此时尚未发生网络提交）。
- 实现：[MomentsPublishRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsPublishRequests.kt)、[MomentsPublishLedger.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsPublishLedger.kt)、[MomentsPlatformContext.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsPlatformContext.kt)、[MomentsOutgoingMedia.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsOutgoingMedia.kt)、[MomentsComposer.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsComposer.kt)，以及 [MomentsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsScreen.kt) 的入口与发表提示、[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) 的 `publishMoment`、[WorkspaceShell.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt) 的 transport 和 JNI 桥（[jni_bridge.c](../../android/app/src/main/cpp/jni_bridge.c)、[XmNative.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/XmNative.kt)、[RustSession.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/RustSession.kt)）。
- 测试与证据：新增 [MomentsPublishRequestsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/moments/MomentsPublishRequestsTest.kt) 22 项（意图键集合、可见性与名单上限、内容字节上限、媒体边界、回执映射与拒收分支）、[MomentsPublishLedgerTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/moments/MomentsPublishLedgerTest.kt) 18 项（单调预约、深拷贝、阶段迁移、重启降级与台账损坏停用）、[MomentsPublisherTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/moments/MomentsPublisherTest.kt) 14 项（成功、空回执、异常、needs_review、已有未决与校验失败不打通道），共 54 项。2026-12-21 本机 `:app:compileDebugKotlin` 与 `:app:compileDebugAndroidTestKotlin` 均 BUILD SUCCESSFUL，`check_feature_action_bindings.py` 输出不变。**这些测试尚未在设备上运行**。
- 边界：位置、分享卡片（链接/文章/音乐/小程序等 12 种）、`visible_to` / `hidden_from` 可见性与「提醒谁看」只有构造器、无 UI；没有上传进度；在线投递未验证。P06 验收框保持未勾选。

## 21. 2026-12-21 聊天媒体发送（图片 / 视频 / 文件 / 语音）

聊天输入栏新增附件入口：多选 ≤9 张图片、单个视频、文件与按住录音。它们复用文字的 outbox 与回执规则：SQLite 只保存控制元数据（气泡显示「[图片]」「[视频]」「[文件] name」「[语音] n″」），媒体字节直接进 native 调用、绝不入库。本节只有编译证据，没有真机或在线验收。

- 图片：`PictureInput` 七个公共字段 + 成对的可选 `image_group_id` / `image_group_count`（N≥2 时共享，逐张顺序提交）与 `quote_server_id` / `quote_created_at`。逐张降采样重编码为 JPEG ≤4 MiB（2400/0.89 → 1800/0.80 → 1200/0.73）；整组先全部准备好，任何一张不可读就整组不发；首张非 accepted 即停止，不自动重试。
- 视频：`VideoSubmissionInput` = 图片形状 + `seconds`（1..120）。不转码，只收 MP4 ≤16 MiB；封面用 0 秒帧（≤320 长边，4 KiB..192 KiB）。
- 文件：`FileSubmissionInput` + `name`（非空、已 trim、≤255 字节、无 `/ \ :`、控制字符与双向控制符）。≤16 MiB 一次读入；FD 流式上传未做。
- 语音：`AudioRecord` 16 kHz / mono / PCM16，上限 60 s；PCM 长度必须为偶数且在 3 200..1 920 000 字节之间，整包发送，不做 SILK 分段与续发。
- 回执：`accepted` / `rejected` / `not_submitted` / `needs_review`，与文字完全一致；回执为 null 落 `needs_review` 并提示结果待确认，不误报失败。控制 JSON ≤4096 字节。
- 实现：[MediaSendRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/MediaSendRequests.kt)、[ChatOutgoingMedia.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatOutgoingMedia.kt)、[ChatScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt)（附件菜单、选择器、录音条、运行时权限）、[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt)（`sendPicture` / `sendPictureGroup` / `sendVideo` / `sendFile` / `sendVoice` 与 `submitMediaOperation`）、[InboxScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt) 的接线与 [AndroidManifest.xml](../../android/app/src/main/AndroidManifest.xml) 的 `RECORD_AUDIO`。
- 测试与证据：新增 [MediaSendRequestsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/chat/MediaSendRequestsTest.kt) 18 项（成对字段、多余键省略、文件名非法、seconds 越界、PCM 奇数/超限、回执映射）。2026-12-21 本机 `:app:compileDebugKotlin` 与 `:app:compileDebugAndroidTestKotlin` 均 BUILD SUCCESSFUL。**这些测试尚未在设备上运行**。
- 边界：表情面板与表情库见第 23 节；HEIC/HEVC 转换、原图/高清图、压缩视频、进度与取消、SILK 分段、大文件流式上传均未做；在线投递未验证。S04–S08 与 M07 验收框保持未勾选。

## 22. 2026-12-21 好友请求、新的朋友与建群（请求/UI 层）

通讯录顶栏新增「添加朋友」「新的朋友」「发起群聊」三个入口，只接共享 Rust 已有的 `discover_friend` / `send_friend_request` / `accept_incoming_friend` / `reject_incoming_friend` / `reply_incoming_friend` / `create_chatroom`，**没有新增 Rust 协议实现，也没有在线投递或服务端回读验收**。本节只有编译证据。

- 查找与申请：`discover_friend` 只接受 1..512 字节、字母数字与 `_`/`-`（可带 `+` 前缀）的查询；回执 `discovery` 列候选，多个候选时按行展示来源（scene 15 手机号 / 1 QQ / 17 名片 / 3 微信号 / 群聊）。验证消息按 UTF-8 字节 ≤4096 且拒绝控制字符与 U+061C、U+200E、U+200F、U+202A–202E、U+2066–2069。企业微信（`@openim`）额外提供「仅聊天」「不让他看我」两个隐私开关，`hide_their_posts` 在 UI 上不出现。
- 防重复：本机 journal（SharedPreferences，键 `journal`，上限 512 条）按 Rust `target_key` 规则归一化目标（`@stranger` 去掉后缀、`@openim` 保留后缀、统一小写），同一目标存在 `submitting` / `accepted` / `added` / `needs_review` 记录时直接拒绝再发并提示先核对结果。提交一次后不自动重试；异常、回执畸形、`approval_required` 一律落 `needs_review` 并锁定该目标。
- 新的朋友：列表来自同步页的 `friendRequests` 投影（MessageStore 升级到 v4，新增 `friend_requests(account,server_id,peer,stamp,payload)`，最新 200 条按 `stamp` 倒序）。Rust 同时投影我方发出的申请（`incoming=false`、`eligible=false`、无 `protectedPacket`），这些行只展示、不可接受/拒绝。接受可带「仅聊天」「不让他看我」；拒绝与回复验证各发一次；企业微信验证消息不支持回复（Rust `reply_packet_target` 直接拒绝 `@openim`），回复正文 ≤1024 字节且拒绝控制字符与双向控制符（Rust `safe_text` 会静默剔除，故客户端提前拒绝）。删除只删本机 `friend_requests` 行，不改微信上的好友关系。
- 建群：候选为直连联系人，按名称排序，勾选 2..40 人；群名可选，非空时 ≤512 字节、必须已 trim、不含控制字符与 U+202A–202E/U+2066–2069。成员 id 统一小写并排序后随 `create_chatroom` 一次提交；`created` 且 roomID 规范（`@chatroom` 后缀、非空、不含 `@`）才跳转到该会话，`not_submitted`（含同时给的 approvalRequired）/`rejected`/`needs_review` 只提示不重试。
- 实现：[FriendRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/FriendRequests.kt)、[FriendRequestLedger.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/FriendRequestLedger.kt)、[FriendPanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/FriendPanels.kt)、[IncomingFriendsPanel.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/IncomingFriendsPanel.kt)、[GroupCreationDialog.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/GroupCreationDialog.kt)、[ContactsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/contacts/ContactsScreen.kt)（入口与返回栈）、[MessageStore.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/storage/MessageStore.kt)（v4 `friend_requests`）、[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt)（`friendRequestRows` / `forgetFriendRequest`）与 [WorkspaceShell.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt) 的接线。
- 测试与证据：新增 [FriendRequestsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/contacts/FriendRequestsTest.kt) 19 项与 [FriendRequestLedgerTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/contacts/FriendRequestLedgerTest.kt) 8 项（请求键集合、查询字母表、验证/回复上限与控制字符、privacy 仅在非空时写入、outcome 映射与锁定集合、目标归一化、建群成员/名称/回执、台账往返）。2026-12-21 本机 `:app:compileDebugKotlin` 与 `:app:compileDebugAndroidTestKotlin` 均 BUILD SUCCESSFUL。**这些测试尚未在设备上运行**。
- 边界：查询频控与服务端「请求已过期/已处理」的回执未验证；`@openim` 的 `hide_their_posts` 未在 UI 暴露；建群的部分成员拒绝、创建后成员列表回读未验证；无在线投递。C03、C04、G01 的验收框保持未勾选。


## 23. 2026-12-21 表情库、表情发送与表情制作（请求/UI 层）

聊天附件行新增「表情」入口，打开整页表情面板（收藏 / 已添加 / 发现 + 表情包详情 + 本地制作）。全部复用共享 Rust 的 `sticker_library` 控制面与既有表情 FFI，**没有新增协议实现，也没有在线投递或真机验收**。本节只有编译证据。

- 控制面：`Request::StickerLibrary { query, generation: Option<u64> }`。Rust 只允许 `reconcile` 携带 generation（宿主注入当前前台租约），其余命令带 generation 会被判 `invalid_request`，所以 Android 的 `StickerLibrary.request` 只在 reconcile 时写 generation；`sticker_library` 不在 `featureCall` 白名单内，走 `withNativeLease` + `RustSession.call`。命令形状严格对齐 `#[serde(tag = "command", deny_unknown_fields)]`：Option 字段有值才写（`anchor` / `expected_order`），多余键整包被拒。
- 读取与发送：收藏列表 `saved`、表情包 `packs`（`added` + `more` 翻页）、详情 `detail`；表情原图经 `xm_session_library_sticker` 读取（上限 16 MiB，状态码按 stickers.rs ReadError 映射文案），只把解出的静帧用于显示，发送永远用原图并先过 `xm_sticker_can_send`。`send_sticker` 复用 M10 的 outbox 流水（control + gif，不入库字节）。
- 写操作与台账：`move_saved` / `remove_saved` / `set_pack` 先登记到按账号的 journal（同一对象 key 同时只允许一条未决，operation 只发一次），再提交一次、不重试。`accepted` 只有在回执确实兑现这次编辑（`StickerEdit.verified`：save/remove 看列表成员、move 看相邻位置、pack 看完整 added feed）时才销账；`not_submitted` / `rejected` 直接销账；`needs_review` 保留记录并提示刷新核对，后续一次读取结果会核销。
- 表情制作：相册图片（源 ≤12 MiB）→ `xm_make_sticker`（edge 160/240/320/512）→ `xm_session_save_prepared_sticker`（id 必须等于 GIF 内容的 MD5，Android 用同一摘要镜像计算），成功后回到收藏栏刷新。
- 实现：[StickerLibrary.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/stickers/StickerLibrary.kt)、[StickerLibraryJournal.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/stickers/StickerLibraryJournal.kt)、[StickerHost.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/stickers/StickerHost.kt)、[StickerPanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/stickers/StickerPanels.kt)、[ChatScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt)（入口）、[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt)（`stickerHost` / `stickerJournal`）、[InboxScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt)（接线）以及 JNI 侧的 `jni_bridge.c` / `XmNative.kt` / `RustSession.kt` 新增包装。
- 测试与证据：新增 [StickerLibraryTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/stickers/StickerLibraryTest.kt) 21 项（标识与请求构造、回执严格解析、编辑兑现判定、错误文案、媒体上限与摘要）与 [StickerLibraryJournalTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/stickers/StickerLibraryJournalTest.kt) 15 项（登记/结算/核销、互斥、落盘回滚、不可信台账整体忽略）。2026-12-21 本机 `:app:compileDebugKotlin` 与 `:app:compileDebugAndroidTestKotlin` 均 BUILD SUCCESSFUL，`check_feature_action_bindings.py` 输出不变。**这些测试尚未在设备上运行。**
- 边界：表情包归档下载/解包（`xm_session_download_sticker_pack`）、从收到消息收藏表情（`save_received` 只有构造器，消息菜单无入口）、动图预览、在线读取与发送均未验证。S08、M09、M10 的验收框保持未勾选。

## 24. 2026-12-21 云收藏标签目录、批量写入、附件导出与云笔记（请求/UI 层）

收藏页从只读分页 + 单条编辑扩到标签目录、批量写入、链接收藏、云笔记与附件导出。全部复用共享 Rust 已有的
`cloud_favorite_catalog` / `cloud_favorite_tag_index` / `cloud_favorite_write` 与 `xm_session_favorite_upload` /
`xm_session_fetch_favorite_into`，**没有新增 Rust 协议实现，也没有在线写入或服务端回读验收**。本节只有编译证据。

- 标签目录：读取回执给 (revision, rows)，rename / delete / bind / unbind / create 都带上读取到的 revision；
  `needs_review`、畸形回执或异常都锁定面板（只能重新读取目录再继续），不自动重试。标签名沿用 Rust 规则：非空、
  ≤80 字节、已 trim、不含逗号与控制字符。
- 批量写入：多选 2–10 条走 `delete_batch`，2–20 条走 `add_tags_batch`（每条 1–12 个标签、每个 ≤80 字节），目标
  按 id 严格递增排序后一次提交；回执 `deleteResults` / `tagResults` 逐项展示，不做拆分重试。
- 链接收藏：`save_link` 新建、`edit_link`（id + sequence）整体替换标题与地址；标题 ≤256 字节，地址 ≤8192 字节、
  不含空白或控制字符、必须带 `://`。
- 云笔记：新建走 `favorite_notes::Request` 的 `create`、编辑走 `edit`（id/sequence/revision 乐观并发）。编辑前先经
  `xm_session_fetch_favorite_into` 取回 `kind = body` 的原件，用严格 HTML 解析器还原段落与媒体锚点
  （`<p>` / `<br/>` / `<object id>`，其余标记一律判为只读），保留的非正文附件按锚点原样送回，因此编辑不会丢附件。
  正文上限沿用 Rust：≤61 块、≤100000 字、单行 ≤10000 字。
- 附件导出：详情列出 `rich.assets` 里可导出的 image / video / file，逐项按 (id, sequence, revision, index, thumbnail)
  下载到私有缓存（≤200 MiB）再流式写入 SAF 目标；回执必须是 `verifiedFile`，字节数与 SHA-256 都要与本地文件一致，
  失败会删掉半成品文档。
- 标签索引补全：只为 `tags == null` 且未删除的行按每批 ≤20 条调用 `cloud_favorite_tag_index`，命中后并入筛选、
  搜索与行展示；整批失败即停止，不反复重试。
- 台账：新建/编辑沿用按账号的提交 journal（`favorite-create-` + 账号摘要，≤64 KiB）。同一草稿指纹只提交一次，
  `submitting` 中断或回执不明一律落 `needs_review` 并锁定，必须人工核对后才能解锁。
- 实现：[FavoriteManagement.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/FavoriteManagement.kt)、[FavoriteNotes.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/FavoriteNotes.kt)、[FavoriteManagePanels.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/FavoriteManagePanels.kt)、[CloudFavoriteCreate.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoriteCreate.kt)、[CloudFavoritesScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoritesScreen.kt)、[FavoriteAssetReader.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/FavoriteAssetReader.kt)、[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt)（`uploadFavoriteNote` / `readFavoriteAsset`）、[WorkspaceShell.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt) 以及 JNI 侧 [jni_bridge.c](../../android/app/src/main/cpp/jni_bridge.c)（`favoriteUpload`）、[media_bridge.c](../../android/app/src/main/cpp/media_bridge.c)（`fetchFavoriteInto`）、[XmNative.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/XmNative.kt)、[MediaNative.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/MediaNative.kt) 与 [RustSession.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/RustSession.kt) 的新增包装。
- 测试与证据：新增 [FavoriteManagementTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/favorites/FavoriteManagementTest.kt)、[FavoriteNotesTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/favorites/FavoriteNotesTest.kt)、[FavoriteCreatorTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/favorites/FavoriteCreatorTest.kt)、[FavoriteAssetReaderTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/native/FavoriteAssetReaderTest.kt) 共 94 项（目录/目录请求/标签索引/批量结果回执/链接编辑/附件控制与 MIME、笔记块往返/严格 HTML 解析/锚点摘要、创建器各 draft 的请求形状与指纹、JSON 档案校验/提交一次/锁定、读取器的控制与文件校验），全部仅编译。2026-12-21 本机 `:app:externalNativeBuildDebug`、`:app:compileDebugKotlin` 与 `:app:compileDebugAndroidTestKotlin` 均 BUILD SUCCESSFUL。**这些测试尚未在设备上运行**。
- 边界：笔记内媒体上传（`upload` 块）只发文本并按锚点保留既有附件；链接预览卡、笔记里的位置卡、收藏聊天记录、
  本机收藏与发布前预览确认未做；过期原件、>200 MiB 流式下载、视频播放未验证。F03–F09 的验收框保持未勾选。
## 25. 2026-12-21 语音通话、来电横幅与群通话（请求/UI 层）

- 呼出与接听：聊天附件行的「通话」入口只对直聊开放（非群、非文件传输、非自己），`dial_voice_call` 带 `peer` / `confirmed_peer` / `created_at`；前台同步页的 `callEvents`（voice / video / cancelled / conference / conference_cancelled）驱动列表顶部的来电横幅，可接听、拒接或加入群通话。事件按 id 去重、过期丢弃，`consumed` 集合内的 id 不再回放。
- 轮询与终态：每通电话每 320 ms 调 `voice_call_state`（回执 `error = busy` 时 160 ms 后重试），最长 65 分钟；终态（ended / not_submitted / relay_unavailable / peer_busy / peer_declined / declined / no_answer / unconfirmed）时按 peerOutcome、phase、terminalReceipt、diagnostic 与邀请摘要拼接文案。
- 实时音频：`ready` 时经 `xm_session_take_call_audio` 取端口，由本机 AudioRecord / AudioTrack（16 kHz 单声道 PCM16、320 样本帧）收发；麦克风默认静音，解除静音后采集 generation 随每次 unmute 变化。通话页可静音、切换扬声器、邀请群成员。
- 群通话：群会话可 `create_conference`（成员 ≤40），通话中 `invite_conference_members`；45 秒内没有回执即视为未确认，本次通话不再重发邀请。
- 台账：每通电话先在按账号的 journal 里 `reserve(id)`，同一 id 不重复提交；拒接也先落台账再发 `decline_call`。中断或结果不明的操作保留到人工确认（`acknowledgeInterrupted`），不自动重试。
- 实现：[CallRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallRequests.kt)、[CallActionJournal.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallActionJournal.kt)、[CallAudioEngine.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallAudioEngine.kt)、[CallNotices.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallNotices.kt)、[CallController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallController.kt)、[CallUi.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/calls/CallUi.kt)、[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt)（`callController` 与同步页 `callEvents`）、[InboxScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt)（横幅与通话页）、[ChatScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt)（`onStartCall`）以及 JNI 通话端口段 [jni_bridge.c](../../android/app/src/main/cpp/jni_bridge.c)、[XmNative.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/XmNative.kt) 与 [RustSession.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/RustSession.kt)。
- 测试与证据：新增 [CallRequestsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/calls/CallRequestsTest.kt) 14 项、[CallNoticesTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/calls/CallNoticesTest.kt) 7 项、[CallActionLedgerTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/calls/CallActionLedgerTest.kt) 5 项，共 26 项，全部仅编译。2026-12-21 本机 `:app:externalNativeBuildDebug`、`:app:compileDebugKotlin` 与 `:app:compileDebugAndroidTestKotlin` 均 BUILD SUCCESSFUL。**这些测试尚未在设备上运行**。
- 边界：视频解码显示与摄像头采集编码（V03）、应用内悬浮/系统画中画与通话前台服务（V05）、群视频端口、蓝牙与耳机路由、音频焦点与回声处理均未做；没有任何在线通话验收。V01–V05 的验收框保持未勾选。



## 26. 2026-12-21 私密会话（协议 + 界面层）

本批对齐 Q01–Q03。按用户要求本阶段不跑真机：协议部分有宿主证据（见下），Keystore、生物识别与界面部分只经过编译。

**已实现**

- 模式开关：普通单聊顶栏「私密模式」→ 确认后开启；开关只存本机（SharedPreferences），群聊不显示入口，开启后聊天页被私密会话页替换，可返回普通模式。
- 配对：本机生成 P-256 身份（AndroidKeyStore AES-256-GCM 包裹私钥，强生物识别、每次使用都要认证、无设备凭据回退）；公钥名片以「XME1:」文本导出/导入，要求名片 account/peer 与本会话完全一致；显示指纹，勾选核对后确认；可重置配对。
- 信封：".xmepriv" 与 iOS 逐字节同构——magic "XMEP"、JSON 头（pair digest、fromFirst、id、length、两个 HPKE 封装、两个封装后的内容密钥）、256 KiB 分块 AES-GCM，AAD 为前缀的 SHA-256；上限 16 MiB / 载荷 15 MiB。
- 收发：文字（≤64 KiB）、图片、视频、文件、16 kHz 单声道语音先在本机封装，再按普通文件消息发送；来信封留存进每会话保险库，解锁后解密预览，语音/视频从保险库临时目录播放（离开页面即清）。
- 闸门：消息搜索排除私密会话；私密信封不能从普通聊天页读出、导出或转发；"FLAG_SECURE"；退到后台或断线即锁定并丢弃明文身份与预览。
- 销毁：生物识别通过后记录销毁水位 → 删除本机密文记录、配对与包裹私钥 → 删除该会话截至水位的本地消息；不触碰对方副本与服务端文件。

**互操作证据（宿主，非真机）**

- [generate_private_kat.swift](../../android/scripts/xme-interop/generate_private_kat.swift)（CryptoKit 复刻 iOS seal）生成 3 条 Swift 向量，冻结为 [private-message-kat.json](../../android/app/src/androidTest/assets/private-message-kat.json)。
- JVM 单测 [PrivateMessageCodecInteropTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/privatechat/PrivateMessageCodecInteropTest.kt)（":app:testDebugUnitTest"，2 项通过）用 Android 实现以双方身份打开全部 3 条向量，并把 Android 封装的密文写到 "build/outputs/xme-android-sealed.json"。
- [verify_android_sealed.swift](../../android/scripts/xme-interop/verify_android_sealed.swift) 用 CryptoKit 以双方身份打开 Android 密文 → "ALL ANDROID-SEALED ENVELOPES OPEN"。
- 局限：Swift 侧是复刻脚本而非编译的生产代码；向量使用软件 P-256 密钥，未覆盖 Keystore 硬件密钥与生物识别。

**实现**：privatechat/PrivateMessageCodec.kt、PrivateKeyStore.kt（含 PrivateKeyBlob、PrivateBiometrics）、PrivateVault.kt（含 PreferencesPrivatePrefs）、PrivateConversationController.kt、PrivateConversationScreen.kt；workspace/InboxController.kt（privateHost、setPrivateMode、privateEnvelopes、readChecked）、workspace/InboxScreen.kt、chat/ChatScreen.kt（onPrivateMode）、search/MessageSearchScreen.kt、storage/MessageStore.kt（destroyThreadMessages）、MainActivity.kt（改 FragmentActivity 以使用 BiometricPrompt）；新增依赖 androidx.biometric:biometric:1.1.0 与 JVM 单测依赖 junit 4.13.2 / org.json。

**测试与证据**：androidTest 仅编译——PrivateMessageCodecTest 9、PrivateVaultTest 7、PrivateKeyBlobTest 1、PrivateEnvelopeAndWavTest 3、PrivateThreadDestructionTest 2；宿主单测 PrivateMessageCodecInteropTest 2 项通过；":app:compileDebugKotlin"、":app:compileDebugAndroidTestKotlin" 通过。未做任何真机或在线发送。

**未覆盖**：名片二维码、私密会话内的表情、私密消息撤回/重试、缩略图、模式开关在控制器层的群聊校验（目前只在入口层隐藏）、真机上的 Keystore/生物识别流程、与 iOS 真机互通。

Q01–Q03 的验收框保持未勾选，待真机总验收阶段复验。


## 27. 2026-12-21 通知提醒与后台收信（请求/UI 层）

本批对齐 N01–N03，并补上 P07 的后台触发。按用户要求本阶段不跑真机：提醒策略有宿主证据（见下），系统通知投递、前台服务与界面接线只经过编译。

**已实现**

- 提醒策略：`MessageAlerts` 逐行移植 iOS `MessageAlertPolicy`——每轮 sync 页提交后判定一次，取窗口内（本轮开始前 2 秒、最长回溯 120 秒、不得超前 10 秒以上）最新一条仍未读、且未因免打扰/正在阅读/会话不可用被抑制的来信；每个键只判一次，迟到或被跳过的消息不重复提醒；自己发的、系统通知、拍一拍、通话记录与不计未读的行不提醒。
- 系统通知：仅当账号开启「离开后继续接收消息」且界面不可见时投递；每个会话一条（新消息覆盖旧通知，打开会话即清除），标题为会话名，正文固定「发来一条新消息」，不含消息内容；点按打开对应会话。朋友圈新互动按「赞了你的朋友圈 / 评论了你的朋友圈：…」摘要通知，多条合并为「朋友圈新互动」。
- 后台收信：设置页新增按账号保存的「离开后继续接收消息」（默认关闭；同一分区提供通知权限申请与电池优化豁免入口）。开启后界面不可见时启动 `specialUse` 前台服务（低优先级常驻通知「正在接收消息」+「停止接收」动作，持部分唤醒锁）；服务不持有会话，仍由 InboxController 的 sync 循环收信，前台判定 = 界面可见 ∨ 已请求后台收信 ∨ 服务在运行；后台每 15 秒一轮（前台 3 秒），每 60 秒同步一次朋友圈互动。「停止接收」后本次离开不再自动重启，回到界面解除；关闭开关或连接失败即停止服务。开启后台收信的账号在工作区按「返回」退到后台而不是销毁会话。
- 前台：界面可见时不发系统通知，仍只有应用内提示。

**实现**：notify/MessageAlerts.kt、MessageNotifier.kt（渠道 messages / moments / receive_status）、ReceiveService.kt；workspace/InboxController.kt（collectAlertCandidates、deliverAlerts、syncMomentsInBackground、deliverMomentsNotice、onAppVisibilityChanged、后台轮询间隔）、moments/MomentsInteractionsController.kt（onFresh 回调）、workspace/WorkspaceShell.kt（前台判定改由控制器返回）、settings/AppPreferences.kt（backgroundReceive）、settings/SettingsScreen.kt（后台收信分区）、MainActivity.kt（通知点按定位会话；返回退到后台）、AndroidManifest.xml（FOREGROUND_SERVICE_SPECIAL_USE / REQUEST_IGNORE_BATTERY_OPTIMIZATIONS / WAKE_LOCK 与 service 声明）。

**测试与证据**：宿主单测 test/java/dev/agentwechat/litetalk/notify/MessageAlertsTest.kt 12 项通过（`:app:testDebugUnitTest`；前两项向量取自 iOS CoreBoundariesTests）；系统通知投递、前台服务与界面接线只通过 `:app:compileDebugKotlin`，未做任何真机或在线验证。

**未覆盖**：Rust 被动推送入口（enter/resume passive push、set_push_wake 回调、take_push_events 事件位）；Doze 与厂商省电策略；锁屏通知可见性、渠道关闭、DND、声音、角标、快捷回复；前台应用内横幅与节流；通知点按未按账号隔离（PendingIntent 只带会话，切到别的账号时打开的是当前账号的同名会话）。

N01–N03 的验收框保持未勾选，待真机总验收阶段复验。



## 28. 2026-12-21 红包 / 转账 / 群收款卡片动作（请求/UI 层）

本批对齐 W01–W04。按用户要求本阶段不跑真机：支付卡片点开后的检查、拆开、查询、收款、退还与群收款详情只经过编译与请求构造测试。

- **入口**：聊天里的转账 / 红包 / 群收款卡片从纯文字卡片改为可点开（`PaymentDetailDialog`）。目标从行载荷的 `applicationMessage.paymentCard` 与 `paymentKey` / `paymentRole` 解析，只接受 64 位十六进制 key；已撤回、空载荷或没有 key 的行没有入口，旧版本同步且没有 `protectedPacket` 的卡片提示「缺少原始报文」。
- **红包**：先 `red_packet` `check`，封面回执决定动作——`outcome == available` 才显示「拆红包」，`canViewDetail` 显示「查看领取明细」，refused / realName / intercepted / phone / notSubmitted / unknown 用 iOS 原文案。拆开是一次性写入：按账号的 `PaymentJournal` 在请求前 `reserve(key)`，同一红包不拆第二次；opened / settled / refused 等确定结果 `resolve`，unknown 或中断保留为待核实（「领取结果待核实，请刷新状态，不要重复领取」）。`detail` 用 `page.offset` / `beforeTimestamp` 翻页，明细回执只提升封面（`receiveStatus == 2` → opened，`hbStatus` 4–6 → settled）。
- **转账**：`transfer_query` 读 `status_desc` / `trans_status`（2000 待收款、2001 已收款、2002 已退还、2003 已过期、2004 延迟到账、2005 已关闭）、分单位手续费与付款 / 收款方。「确认收款」与「退还」只对收款方、报文合法且 `retcode == 0 && transStatus == 2000` 开放，退还需二次确认；动作后重新查询而不把点击当作服务端成功。
- **群收款**：`mobile_feature` `group_aa_detail`（peer、msg_id、packet_base64）返回账单、进度、角色金额与付款人列表（自己显示「我」）；`retcode` 非零显示 `retmsg`。
- **签名密钥**：WCPaySign 密钥保存在 AndroidKeyStore（`WcPaySignKey`，AES-256-GCM，不写日志）。服务返回 `signing_key_not_configured` / `invalid_signing_key` 时弹出 32 位十六进制输入框，校验并保存后重新查询；值先 trim，留空即删除，首次读取写入默认值，与 iOS 一致。
- **服务错误**：`kind: error` 回执显示「服务返回错误：<reason>」；回执畸形、key 不符或缺体按 `invalid_reply` 处理，一律不当作成功。

**实现**：[PaymentRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/payments/PaymentRequests.kt)、[PaymentCards.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/payments/PaymentCards.kt)、[PaymentDetailDialog.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/payments/PaymentDetailDialog.kt)、[PaymentJournal.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/payments/PaymentJournal.kt)、[WcPaySignKey.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/payments/WcPaySignKey.kt)；接线在 [ChatScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt)（卡片点按）、[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt)（`paymentHost` / `paymentJournal`）与 [InboxScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt)。请求构造不自带 `account`（`red_packet` 由宿主注入 account + generation；`transfer_query` / `transfer_action` / `mobile_feature` 只补 generation），`check_feature_action_bindings.py` 结果不变。

**测试与证据**：新增 [PaymentRequestsTest.kt](../../android/app/src/androidTest/java/dev/agentwechat/litetalk/payments/PaymentRequestsTest.kt) 20 项（key 与报文校验、三类目标解析、红包三类请求字段、转账省略空签名密钥、群收款信封、封面 / 明细 / 转账 / 群收款解析、回执 key 不符被拒、签名错误与服务错误区分、`applyReceipt` 升级、journal 只拆一次、密钥校验）。2026-12-21 本机 `:app:compileDebugKotlin` 与 `:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL。**这些测试尚未在设备上运行**，没有任何在线支付动作验收。

**未覆盖**：发红包、主动转账、完整钱包；sync 页的 `payment` 状态更新与本地支付观测记录（iOS PaymentUpdate）；无 `protectedPacket` 的历史卡片；WCPay 支付密码流程；红包 / 转账真实授权账号的一次操作与回读。W01–W04 的验收框保持未勾选，待真机总验收阶段复验。


## 29. 2026-12-21 微信网页查看器（GetA8Key + WebView，请求/UI 层）

本批对齐 W05 与 W06 的聊天 / 云收藏入口。按用户要求本阶段不跑真机：网页解析与 WebView 行为只经过宿主单元测试与编译。

- **解析**：`WebA8Key.request(url, scene, reason, peerID, referer, cookieBase64)` 只接受 http/https（≤8192 字节），固定 `platform: android`、`language: zh_CN`，场景 1 单聊 / 2 群聊 / 14 云收藏；宿主 `bindFeatureRequest` 补 `generation`（`web_a8key` 不在带 account 的动作表里）。回执 `webA8Key` 由 `WebA8Key.resolve` 严格校验：≤32 个 header、名称正则、value / UA ≤8192，畸形回执抛出而不是当作成功。
- **WebView**：`WeChatWebController` 按 `WebPolicy.needsA8KeyUpgrade`（mp.weixin / open.weixin / mp.weixinbridge 与 *.weixin.qq.com / *.qq.com / *.wechat.com，`pass_ticket` / `exportkey` 链接除外）决定是否先解析；解析结果设 UA、`activeAuthHosts` 与 headers，只对主帧解析主机注入。`WebNavigation.decide` 处理跨主机升级（重新解析）与同主机缺 header（带 header 重载），非 http/https/about/blob/data 的 scheme 一律阻断，`tel:` / `mailto:` / `sms:` 弹确认，`weixin://` 公众号 / 小程序给「尚待接入」提示。
- **横幅与降级**：weixin110 页显示「微信客户端安全拦截了当前跳转」与「直接加载」（默认 UA 直接加载初始 URL）；`actionCode 4` 显示「微信建议在外部浏览器打开此页面」与「直接加载」/「浏览器打开」；`actionCode 3` 且带 `username` 显示「关联公众号」。主帧错误显示「网页没有载入 / 重试」，重试强制重新解析。JS 存储打开、文件与内容访问关闭、定位一律拒绝，`onJsAlert` 用系统对话框。
- **账号分区**：`WebSession.ensureAccount` 记录上次账号，换账号时清空 cookie、WebStorage 与 HTTP 认证。
- **入口**：`ChatScreen` 点按带链接的消息（`WebLinks.of(payload)`：attachedLink.url 或 forwardRich.fields.url，已撤回不开）→ `InboxScreen` 以单聊 / 群聊场景打开；`CloudFavoritesScreen` 详情的链接下增加「在应用内打开网页」，场景为云收藏。

**实现**：[WebPolicy.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/web/WebPolicy.kt)、[WebA8KeyRequests.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/web/WebA8KeyRequests.kt)、[WebNavigation.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/web/WebNavigation.kt)、[WebSession.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/web/WebSession.kt)、[WeChatWebScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/web/WeChatWebScreen.kt)；接线在 [ChatScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt)（`onOpenLink`）、[InboxScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt) 与 [CloudFavoritesScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoritesScreen.kt)。

**测试与证据**：宿主 [WebPolicyTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/web/WebPolicyTest.kt) 5、[WebA8KeyRequestsTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/web/WebA8KeyRequestsTest.kt) 6、[WebNavigationTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/web/WebNavigationTest.kt) 6，`:app:testDebugUnitTest` 5 个文件 31 项通过；2026-12-21 `:app:compileDebugKotlin`、`:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL；`check_feature_action_bindings.py` OK（21 带 account，37 不带 generation）。**没有任何设备运行或在线页面加载**。

**未覆盖**：朋友圈、本机收藏、合并转发记录内的链接入口；WeixinJSBridge、阅读模式、iOS 的五路由（minor/mp/pay/general/3rd）逐一核验、分享地址选择与公众号主页跳转；小程序与 `weixin://` 打开。W05 / W06 的验收框保持未勾选，待真机总验收阶段复验。


## 30. 2026-12-21 账号退出记录、路由刷新与诊断（请求/UI 层）

本批对齐 A06 / A07 / A08 与 A05 的退出侧。按用户要求本阶段不跑真机：退出记账、路由刷新与诊断只经过宿主单元测试与编译，没有任何在线退出、路由刷新或探测。

- **退出记账**：`AccountLogoutJournal`（SharedPreferences `logout_journal/account.<小写>`，只存意图与终态回执、不存凭据）与 iOS `AccountLogoutJournal` 同语义：在线退出先落盘 `submitting` 再发一次 `logout`（带 `account` + `operation`，无 `generation`）；回执只有在 account / operation 与意图一致且形态可验证时才采信（`confirmed` ⇔ `serviceCode 0`，`rejected` ⇔ 非零，`unknown` / `not_submitted` 无码），否则降级为 `unknown`。未决记录阻止该账号恢复连接（`InboxController.restore` 提示重新扫码），只在重新 `accept_discovered` 后清除。
- **三种语义**：「向微信提交退出并断开本机」走上面的记账流程；「仅断开本机」与「移除」先 best-effort `forget`，`forget` 失败时保留本机授权（`local_only` / retained）；「移除」再删 `RouteStore` 绑定。退出 / 移除当前账号通过 `WorkspaceShell.onLoggedOut` 回到账号选择页。
- **路由刷新**：`xm_session_refresh_direct_profile` 重新解析引导地址，只有 `xm_session_direct_profiles_match(fresh, vault)` 仍描述同一授权时才用 `withRoute` 替换 route（vault 不变）；解析失败、不匹配或 `updateRoute` 失败都保留原路由并给出对应提示。
- **诊断**：`xm_session_direct_route_coverage` 的位（主登录 / 头像 / 表情 / 企业微信媒体 / 视频号封面 / 短长 IPv6）与 `xm_session_probe_direct_routes` 的短 / 长连接 connect-and-close 结果组成一行诊断文案。

**实现**：[AccountLogoutJournal.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/AccountLogoutJournal.kt)、[AccountOperations.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountOperations.kt)、[RouteStore.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/RouteStore.kt)（`updateRoute` / `forget` / `RouteBindings.withRoute`）、[AccountsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AccountsScreen.kt)、[InboxController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt)（`restore` 阻断、`logoutCall`）、[LoginController.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/login/LoginController.kt)（重新授权后清除记录）、[RustSession.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/RustSession.kt) 与 [jni_bridge.c](../../android/app/src/main/cpp/jni_bridge.c)（四个新入口）。

**测试与证据**：宿主 [RouteBindingsTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/workspace/RouteBindingsTest.kt) 7、[AccountLogoutJournalTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/workspace/AccountLogoutJournalTest.kt) 9、[AccountOperationsTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/settings/AccountOperationsTest.kt) 8，`:app:testDebugUnitTest` 8 个文件 55 项通过；2026-12-21 `:app:compileDebugKotlin`、`:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL；`check_feature_action_bindings.py` OK（21 带 account，37 不带 generation）。

**未覆盖**：网络切换后的自动路由刷新、`saved_status` 状态展示与 `begin_saved_device` 重新确认 UI、`remember` 的显式入口、折叠群与通知策略联动；A05 / A06 / A07 / A08 / M05 / G06 的验收框保持未勾选，待真机总验收阶段复验。


## 31. 2026-12-21 界面语言（跟随系统 / 简体中文 / English，宿主单测）

本批对齐 A02。按用户要求本阶段不跑真机：语言切换只经过宿主单元测试与编译，没有在设备上切换语言或截图。

- **取词**：`app/src/main/java` 下 81 个文件 2200 处展示文案改为 `tr()`（键为中文源文，1809 个不同键）；中文直接返回源文，英文查生成表，缺键回退中文；`{0}` 占位按参数下标替换，与语言无关，支持多位下标。
- **入口与持久化**：设置页新增「语言」分段控件（跟随系统 / 简体中文 / English），`AppPreferences` 写 `language` 键，`MainActivity.onCreate` 在 `setContent` 前 `AppLocale.select(...)`；`tr` 读快照状态，切换后整树重组。`values-en/strings.xml` 的 `app_name` 为 LiteTalk，中文资源仍为 小而美。
- **惰性化**：原先在类初始化时定死语言的 `const val` 提示改为 getter；7 个把展示文案放在构造参数里的枚举（`MediaFileAction`、`ContactCategory`、`FriendRequestOutcome`、`PrivateKind`、`AutoDownloadLimit`、`ConversationCategory`、`AppLanguage`）改为保存中文原文、在 `title` / `label` getter 里翻译。
- **翻译表**：`android/i18n/english.json` 1826 条（键即 Kotlin 字面量原文，其中 234 条与 iOS `Localizable.xcstrings` 的英文一致，17 条只经枚举原文取用）；`android/scripts/i18n_translations.py` 生成 `EnglishStrings.kt`，缺译、空白译文或占位不一致时拒绝生成（`--check` 只校验）。

**实现**：[AppLanguage.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/i18n/AppLanguage.kt)、[EnglishStrings.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/i18n/EnglishStrings.kt)（生成）、[AppPreferences.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/AppPreferences.kt)、[SettingsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/settings/SettingsScreen.kt)、[MainActivity.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/MainActivity.kt)、[values-en/strings.xml](../../android/app/src/main/res/values-en/strings.xml)。

**测试与证据**：宿主 [AppLanguageTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/i18n/AppLanguageTest.kt) 9 项（默认中文、`AppLanguage.of`、查表与回退、占位顺序含 `{10}`、畸形占位、译文表自检、英文下枚举文案无中文、扫描源码断言每个 `tr()` 键都有英文），`:app:testDebugUnitTest` 9 个文件 64 项通过；2026-12-21 `:app:compileDebugKotlin`、`:app:compileDebugUnitTestKotlin`、`:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL；`i18n_translations.py --check` 通过；`check_feature_action_bindings.py` OK（21 带 account，37 不带 generation）。**没有任何设备运行或在线验收**。

**未覆盖**：设备上切换语言与截图核对、英文措辞逐页人工校对、系统通知与后台标题的英文、日期与数字等区域格式；A02 的验收框保持未勾选，待真机总验收阶段复验。

## 32. 2026-12-21 朋友圈分享链接与合并转发记录条目（请求/UI 层）

本批补齐 W06 的朋友圈与合并转发记录入口，并让 S15 的条目投影可见。按用户要求本阶段不跑真机：只经过宿主单元测试与编译。

- **朋友圈分享卡片**：[MomentShareLink.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentShareLink.kt) 按 iOS `LinkCard` 校验地址——文章地址必须是 `https://mp.weixin.qq.com/s…` 且 query 只含已知参数名，其余卡片回退到规范化的 `web_url`，其余一律不可点按；[MomentsModel.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsModel.kt) 投影 `shareUrl` / `shareSubtitle`，[MomentsScreen.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsScreen.kt) 在列表、作者页与详情里用 `WebScene.Moments` 打开站内 `WeChatWebScreen`。
- **合并转发记录条目**：[ForwardedRecords.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/chat/ForwardedRecords.kt) 解析 `attachedForward.items`（camelCase 键，同时接受 iOS 风格的 `linkURL`；最多 200 条、4 层嵌套），记录卡片列出前 5 条（发送者与标题/描述），通过 `WebPolicy.isHttpUrl` 的 `linkUrl` 可点按，经 `ChatScreen` 的 `onOpenLink` 以会话场景在站内打开。
- **翻译**：新增 15 条英文，`android/i18n/english.json` 1841 条，生成器 `--check` 通过。

**测试与证据**：宿主 [MomentShareLinkTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/moments/MomentShareLinkTest.kt) 6 项、[ForwardedRecordsTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/chat/ForwardedRecordsTest.kt) 9 项，`:app:testDebugUnitTest` 11 个文件 79 项通过；2026-12-21 `:app:compileDebugKotlin`、`:app:compileDebugUnitTestKotlin`、`:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL；`check_feature_action_bindings.py` OK（21 带 account，37 不带 generation）。**没有任何设备运行或在线验收**。

**未覆盖**：合并转发记录的完整展开、头像与媒体（S15），本机收藏入口（依赖 F09）；W06 / S15 / P04 的验收框保持未勾选，待真机总验收阶段复验。

## 33. 2026-12-21 朋友圈媒体浏览（九宫格 / 查看器 / 相册保存，请求/UI 层）

本批把 P03 的媒体浏览接通到 JNI 下载通道，列表、作者页与详情不再显示「媒体暂不可查看」的占位。按用户要求本阶段不跑真机：只经过宿主单元测试、编译与 APK 构建。

- **模型**：[MomentsModel.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsModel.kt) 投影 `media[]`、评论 `images[]` / `emojis[]` 与 `media_issue`，按 iOS `MomentMedia.valid` 规则校验（尺寸 1..32768、64 位小写 hex cacheKey、index < 128、来源域名 ≤2、不可用原因 ≤64）；元数据与 `media_count` 不符时 `mediaMatched=false`，UI 显示「N 项媒体的元数据未匹配 · mediaIssue」而不是整条动态失败。
- **下载**：[MomentsMedia.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsMedia.kt) 生成 Rust 控制面 `{account, generation, post, version, index, preview[, comment_index, comment_kind]}` 并校验 `verifiedFile` 回执（1..32 MiB、64 位 hex sha256、kind ∈ image/video/sticker）；错误信封按 iOS `MomentMediaFailure` 转成文案（`[M-<STAGE>] HTTP n · CDN n · host` 诊断、route/dns/connect 与 busy 可原地重试，其余按错误码固定文案）。`MediaNative.fetchMomentsInto` / `media_bridge.c` 暴露 `xm_session_fetch_moments_into`（legacy 同步包装）写入空 regular 文件描述符；[MomentsMediaReader.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/native/MomentsMediaReader.kt) 在会话租约内调用、校验长度与 sha256、关闭时删除暂存文件；`InboxController.readMomentMedia` / `momentsMediaTransport` 是唯一下载通道。
- **界面**：[MomentsMediaViews.kt](../../android/app/src/main/java/dev/agentwechat/litetalk/moments/MomentsMediaViews.kt) 的 `MomentMediaGrid` 按 iOS 网格（单图 ≤ 228dp、4 图两列 182dp、其余三列 272dp；超过 9 项先收起、可展开全部），方块下载 320px 预览并以 LruCache 缓存 48 张缩略图；`MomentMediaViewer` 左右翻页、仅当前项下载原件（1600px 图片或 `VideoView`）、失败可重试，`MomentAlbumSave` 在 API 29+ 经 MediaStore 写入 Pictures/Movies，低版本或失败时改存到「文件」。`MomentCommentMedia` 以同样方式渲染评论图片与表情。
- **接线**：`MomentsScreen` / `WorkspaceShell` 传入 `controller.momentsMediaTransport()`；没有通道时仍显示「尚未接入」提示。

**测试与证据**：宿主 [MomentsMediaTest.kt](../../android/app/src/test/java/dev/agentwechat/litetalk/moments/MomentsMediaTest.kt) 11 项，`:app:testDebugUnitTest` 12 个文件 90 项通过；2026-12-21 `:app:assembleDebug` + `:app:assembleDebugAndroidTest` BUILD SUCCESSFUL（含 native 桥编译）；`i18n_translations.py --check` 通过（1888 条）；`check_feature_action_bindings.py` OK（21 带 account，37 不带 generation）。**没有任何设备运行或在线验收**：解码、下载与相册写入均未在真机验证。

**未覆盖**：WXGF/GIF/WebP/ISAAC64 原件与 GIF 动图、视频号视频/直播、小程序/轻应用卡片目标（P04），朋友圈 SQLite 本机留存（P02）；P03 / P04 的验收框保持未勾选，待真机总验收阶段复验。

## 34. 2026-12-21 dev2ios 功能面（五栏、发现 / 我、PiliPlus、公众号、个人资料、扫码、搜一搜、小程序，请求/UI 层）

本批对齐合并 dev2ios 带来的首批新增功能面，并把工作区改回 iOS 的五栏。按用户要求本阶段不跑真机：只经过编译与宿主单元测试，没有相机取景、网络请求或 WebView 的设备验证。

- **五栏与发现 / 我**：`workspace/WorkspaceShell.kt` 的标签改为 消息 / 通讯录 / 发现 / PiliPlus / 我（发现角标 = 朋友圈互动未读）；`workspace/DiscoverTab.kt` 的发现根页列 朋友圈、扫一扫、搜一搜、公众号与服务号、小程序；`workspace/MeTab.kt` 的「我」有 `get_own_profile` 表头（头像 / 昵称 / 微信号）与 我的二维码、个人信息、朋友权限与隐私、已登录设备、收藏、设置。`workspace/QrResultPage.kt` 对九类扫码结果分别给动作：支付（副设备提示 + 复制 + 打开官方微信）、电脑登录确认、个人名片 / 群与公众号（`web_a8key` 场景 4 + `discover_friend`，gh_ 打开公众号）、微信链接 / 网页（`WeChatWebScreen`）、小程序、聊天迁移（仅说明）、纯文本（复制）。
- **扫码**：`scanner/QrScannerScreen.kt` 用 camera2 + zxing core 3.5.3 取帧解码（AndroidManifest 加 CAMERA 与非必需 camera feature）；`scanner/QrScanResult.kt` 移植 iOS `QRKind.classify` 的九类分类。
- **搜一搜**：`search/GlobalSearchPanel.kt` 走 `global_web_search` 分页，落地页 / 热搜与搜索历史、文章与网页结果行；文章、链接交给 `WeChatWebScreen`。
- **公众号 / 服务号**：`official/OfficialAccountsPanel.kt` / `OfficialAccountDetail.kt` 走 `biz_profile_v2`、`biz_search`、`biz_follow`、`directory` / `directory_names`，列表 / 订阅号流 / 搜索 / 资料页 / 关注切换；文章用 `WeChatWebScreen` 打开。收听音频、图条、`biz_menu_click` 未做。
- **个人资料**：`profile/ProfilePanel.kt`（`get_own_profile` / `mod_own_profile` / `mod_pat_suffix` / `upload_hd_head_img`，PickVisualMedia 选头像）、`PrivacyPanel.kt`、`OnlineDevicesPanel.kt`（`get_online_info` / `ext_device_action`）、`PersonalQrPanel.kt`（`personal_qrcode`）、`DesktopLoginConfirmPanel.kt`（`ext_device_login_confirm`）。
- **PiliPlus**：`piliplus/PiliPlusTab.kt` 直连 api.bilibili.com（`HttpURLConnection`，WBI 签名 + cookie 导入），推荐 / 热门 / 排行 / 直播 / 番剧 / 搜索 / 视频详情（`VideoView`）/ 弹幕 / 评论；全部写操作（点赞、投币、收藏、发评）未接。
- **小程序**：`miniprogram/MiniProgramDirectoryPanel.kt` 走 `miniprogram_usage_list`、`miniprogram_search`、`miniprogram_launch`、`miniprogram_launch_progress`；启动成功后的 `openableUrl`（仅 http/https）交给网页查看器。`MiniProgramRequests` / `MiniProgramReplies` / `MiniProgramState` 还覆盖 `miniprogram_asset`、`miniprogram_bridge`、`miniprogram_attr_lookup`、`miniprogram_attr_batch`、`send_mini_program_card` 的构造与解析（仅构造器，UI 未接）；`wxapp://` 运行时、JSBridge、图标下载与星标 / 历史编辑未接。

**测试与证据**：`:app:testDebugUnitTest` 40 个文件 501 项通过（official 8 文件 133、piliplus 7 文件 78、profile 2 文件 67、miniprogram 4 文件 76、scanner 3 文件 24、search 3 文件 29、workspace 3 文件 20 等）；`:app:compileDebugKotlin`、`:app:compileDebugUnitTestKotlin`、`:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL（2026-12-21）；`i18n_translations.py --check` 通过（2321 条）；`check_feature_action_bindings.py` 未变（21 with account, 37 without generation）；`git diff --check` 干净。

**未覆盖**：视频号 / 看一看 / 听一听 / 微信状态 / 位置共享、通讯录增强（群聊目录、标签、directory_tools）、翻译与 OCR、朋友圈本机留存、视频与媒体缓存 / 发送中心、视频通话与画中画等仍为「未接入」；小程序运行时与 PiliPlus 写操作、扫码结果页的「直接打开小程序」入口（无 QR 场景启动入口）未接。本节各验收框保持未勾选，待 p-final 真机总验收。

## 35. 2026-12-21 M24：群 @、Markdown/LaTeX、多附件草稿、朋友圈留存、媒体缓存、本机收藏、视频通话与 dev2ios 第二批（请求/UI 层）

按用户要求本阶段仍不跑真机，只做编译与宿主单元测试。

- **群 @ 成员 / @ 所有人（S03）**：`mentions/` 的 `MentionRules.planSend` 校验 roster 并生成 `mentions` / `mention_everyone`，`MemberPicker` / `MentionChips` 与 Chat 附件行「提及成员」入口已接；`InboxController.sendTextWithMentions` / `sendQuoteWithMentions` 在发送前按 planSend 改写正文；本地提及历史索引已有，历史界面未接。
- **富文本（S17）**：`richtext/` 的 `RichMessageParser` / `RichMessageContentView`（标题 / 列表 / 代码 / 表格 / 引用）与 `MathParser` / `MathFormulaView`（LaTeX）接进 `MessageContent` 的纯文本消息渲染。
- **多附件草稿（S19）**：`composer/` 的 `AttachmentComposer` / `AttachmentDraftBar`、剪贴板粘贴、`ComposerDraftStore`（按账号 + 会话）与 `ComposerSendPlanner`（文字 + 附件按序组合提交）已接 `ChatScreen`。
- **朋友圈留存（P02）**：`moments/retention/` 的 `MomentsRetentionStore` 提供按账号快照、500 活跃窗口与本机删除（不触发云端删除），`MomentsScreen` 恢复缓存并可「删除本机记录」。
- **媒体缓存（M06）**：`mediacache/` 的 `MediaCacheStore` / `SqliteMediaCacheIndex`（配额、分类清理、保留原件）与 `MediaCacheSettingsPanel` 已通过 设置 → 媒体缓存 进入；`LiteTalkApplication` 转接 onLowMemory / onTrimMemory。没有播放器或预取使用这个缓存。
- **本机收藏（F05/F09）**：`favorites/local/` 的 `LocalFavoritesScreen`（本机收藏、笔记草稿、发布预览确认）从「我 → 本机收藏」进入；`ChatRecordFavoriteDialog` 接在 ChatScreen 多选底栏的收藏按钮（`downloadMedia` 未注入，直接媒体暂不可选）。
- **视频通话（V03/V05）**：`calls/video/` 的 `CallVideoRenderer` / `CallCameraEncoder`（MediaCodec + Camera2，`xm_call_video_*` JNI）、`CallVideoSession`、`CallVideoUi` 与 `VideoCallPresentation`（停靠 / 全屏 / 悬浮）、`CallVideoPip`、`CallVideoForegroundService`；`CallController` 在 READY 后取视频端口，所有 teardown 关闭会话，`toggleMute` 同步麦克风。
- **dev2ios 第二批**：`status/`（`TextStatusPanel`）、`wallet/`（`CardAndWeRunPanel`：卡包与微信运动）、`emojistore/`（`EmojiStorePanel`）、`services/`（`MeServicesPanel`：红包封面 / 发票抬头 / 服务通知 / 关怀一键通话）、`radar/`（`RadarFriendsPanel` 与 `GroupChatDirectoryPanel`）、`migration/`（`ChatMigrationPanel`）、`translate/`（`TranslatePanel`）、`topstory/`（`TopStoryPanel`）、`location/`（`LocationPanel` / `LocationPickerPanel` / `LiveLocationPanel` / `TrackRoomController`）。入口分别接在「发现」「我」「通讯录」以及聊天附件行。

**测试与证据**：`:app:testDebugUnitTest` 101 个文件 1388 项通过（2026-12-21）；M24 新增 887 项：richtext 119、translate 93、status 87、composer 73、topstory 61、migration 61、location 56、emojistore 52、wallet 47、mentions 45、mediacache 43、radar 40、services 40、calls/video 37、moments retention 15、favorites/local 18。`:app:compileDebugKotlin`、`:app:compileDebugUnitTestKotlin`、`:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL；`i18n_translations.py --check` 通过（3101 条）；`check_feature_action_bindings.py` 未变（21 with account, 37 without generation）；`git diff --check` 干净。

**未覆盖**：视频号（Channels）、听一听（Ting）、联系人标签、聊天迁移的本地导入落盘、端上 OCR / 语音识别、PiliPlus 写操作、小程序运行时及其卡片入口；微信运动的系统步数源、部分子面板；本节验收框保持未勾选，待 p-final 真机总验收。

## 36. 2026-12-21 M25：视频号视频下载与播放（请求/UI 层）

- **视频号视频（M02）**：`channels/ChannelsPlayback` 从 `attachedLink`（`kind == "channels"` 且带 `channelsPacket`）构造 `{thread, server_id, packet}` 控制面；`channels/ChannelsPlaybackReader` 经 `media_bridge.c` 的 `fetchChannelsInto` → `xm_session_fetch_channels_into` 写入私有暂存文件，核对 `verifiedFile.byteCount` 与 sha256 后交给 `channels/ChannelsPlaybackPanel`；`MessageContent` 的视频号卡片显示「播放视频号视频」，`ChatScreen` 全屏承载播放器（`VideoView` 播放/暂停、重试、`CreateDocument` 保存到文件）；`InboxController.readChannelsVideo` 用当前前台租约。
- **未覆盖**：封面图、边下边播与后台播放；普通聊天视频仍为一次性暂存（无持久缓存）；本节验收框保持未勾选，待 p-final 真机总验收。

**测试与证据**：`test/java/dev/agentwechat/litetalk/channels/ChannelsPlaybackTest` 7 项（控制面 / 回执校验 / 失败文案）；`:app:testDebugUnitTest` 102 个文件 1395 项通过；`:app:compileDebugKotlin`、`:app:compileDebugUnitTestKotlin`、`:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL；`i18n_translations.py --check` 通过（3123 条）；`check_feature_action_bindings.py` 未变（21 with account, 37 without generation）；`git diff --check` 干净。

## 37. 2026-12-21 真机总验收（Samsung SM-F9460 / Android 16）

功能对齐阶段结束后（本文件已无「未接入」行），在 RFCW70RX3VA 上做了一次 androidTest 全量回归。设备：SM-F9460，Android 16，arm64。APK 由 `:app:installDebug :app:installDebugAndroidTest` 安装（versionName 0.1.0，lastUpdateTime 2026-12-21 11:52:11）。

- 59 个非 Compose 套件在一次 `am instrument` 中通过：`OK (713 tests)`，6.4s。
- `contacts/ContactWriteDialogsTest`（Compose，2 项）：`OK (2 tests)`，3.4s。
- `pyui/PyPrimitivesTest`（Compose，19 项）按方法逐个运行全部通过：首轮 15 项直接通过、4 项 60s 超时；重试后 3 项通过，最后 1 项（`horizontalScroller_showsOnlyTheOverflowingDirection`）单独再跑通过（1.2s）。整类连续运行在本环境会卡在随机一项（本轮卡在 `playBadge_isHiddenFromAccessibility`），与上一轮记录一致；所以这是按方法分段的 19/19，不是一次连续运行。
- 首次 697 项全量跑出 28 个失败，按 iOS 语义修了 fixture 与台账边界（8589aed7）；设备重连后又修了两个测试（879dc8ff）：`MomentsInteractionsControllerTest` 的新 controller 需 `start()`；`MomentsPublisherTest` 改断言 intent `mediaKind == "none"` 与 ledger `mediaCount == 0`。
- 其它检查：`:app:testDebugUnitTest` 102 文件 1395 项通过；`cargo test --workspace` 796 项通过；`i18n_translations.py --check` 3123 条；`check_feature_action_bindings.py` OK（21 with account, 37 without generation）；`git diff --check` 干净。
- 设备在测完后再次从 USB 消失，`svc power stayon false` 未能执行（设备重连后补做）。

**边界**：这些 instrument 测试覆盖本地状态、请求构造、回执解析、边界拒绝与 Compose 语义；没有用真实微信账号在新增功能上做在线验收（发送、支付、通话、发表、迁移、媒体下载等）。本文件各行验收框仍保持未勾选——真机 instrument 通过不等于在线端到端验收通过。
