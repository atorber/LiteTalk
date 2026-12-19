# 安卓 UI 组件约定（pyui 设计系统）

维护者：ui-tokens。适用于所有改造安卓页面的代理（波 2）。源码：[`android/app/src/main/java/dev/agentwechat/litetalk/pyui/`](../../android/app/src/main/java/dev/agentwechat/litetalk/pyui/)。

本文件是**用法约定**，不是完成声明：pyui 已通过离线 Kotlin 编译（K2 2.2.10 + Compose 编译器插件，classpath 取自 Gradle 缓存），但**尚未经过 Gradle 构建与真机渲染验证**。

## 1. 入口

```kotlin
// MainActivity 已包 PyTheme；页面里直接读令牌即可。
val colors = PyTheme.colors   // @Composable @ReadOnlyComposable
val dim = PyTheme.dim         // 纯常量，可在任意位置读
val type = PyTheme.type       // 纯常量，可在任意位置读
```

- `PyTheme.colors` **必须在 `PyTheme { ... }` 内读取**，否则抛 `IllegalStateException`（不要 try/catch 掩盖）。
- `PyTheme` 同时提供 `MaterialTheme(colorScheme / typography / shapes)`：未改造的 Material3 组件（AlertDialog、TextField、CircularProgressIndicator、NavigationBar、Snackbar…）自动获得 iOS 配色，不需要页面再传 `MaterialTheme.colorScheme.*`。
- 深浅色跟随 `AppPreferences` 的 appearance（system / light / dark）；字号倍率走 `LocalDensity.fontScale`（紧凑 0.9 / 跟随 1 / 大字 1.15），**不要**在页面里再乘倍率。
- `AppPreferencesTheme` 保留原签名，内部委托给 `PyTheme`。

## 2. 颜色语义（`PyColors`）

| 字段 | 用途 |
| --- | --- |
| `accent` | 强调色（XiaoeAccent）：图标、选中态、链接、主按钮底 |
| `chatCanvas` | 聊天页底色（消息列表背景） |
| `incomingBubble` / `outgoingBubble` | 对方 / 自己气泡底色 |
| `onIncomingBubble` / `onOutgoingBubble` | 气泡内文字色 |
| `groupedBackground` | 分组页面底色（iOS systemGroupedBackground），Scaffold `containerColor` 用它 |
| `cardBackground` | 分组卡片 / 搜索框 / 底栏底色 |
| `primaryText` / `secondaryText` / `tertiaryText` | 主 / 次 / 三级文字（label / secondaryLabel / tertiaryLabel） |
| `separator` | 分隔线 |
| `unreadBadge` / `onUnreadBadge` | 未读胶囊底 / 字 |
| `destructive` / `warning` | 删除等破坏性操作 / 警告（系统 red / orange） |
| `tintIndigo` / `tintBlue` / `tintOrange` / `tintTeal` | 头像 tint 四色（由 `PyAvatar` 按 id 稳定散列） |

规则：**不要在页面里写死色值**，一律取 `PyTheme.colors`；需要透明度用 `.copy(alpha = …)`；需要"半透明叠在某个底上"用 `.compositeOver(底色)`。

### 两处有意偏差（已与主代理确认）

1. **主按钮前景色**：`PyPrimaryButton` 不写死白字，按 `accent.luminance()` 自动选白字 / 深墨字。深色模式 XiaoeAccent 是高亮薄荷绿 `#79CFB6`，白字对比度仅约 1.8:1；深墨字约 9.7:1。浅色模式仍是白字。页面自绘 accent 底色按钮时请调用 `colors.accentContentColor()`（`teal` 底用 `colors.tealContentColor()`）。
2. **次要文字 / 分隔线用 iOS 标准语义色**：`secondaryText` = `#3C3C43` 60%（浅）/ `#EBEBF5` 60%（深）；`tertiaryText` 同基色 30%；`separator` = `#3C3C43` 29%（浅）/ `#545458` 65%（深）。

## 3. 字号（`PyType`，颜色为 `Color.Unspecified`，由调用方给）

| 令牌 | 字号 / 字重 | 典型用途 |
| --- | --- | --- |
| `largeTitle` | 34sp SemiBold | 页面大标题（`PyLargeTitle`） |
| `navTitle` | 17sp SemiBold | 导航栏内联标题 |
| `headline` | 17sp SemiBold | 列表主标题、分组标题、按钮文字 |
| `body` | 17sp Normal | 正文、输入框文字 |
| `subheadline` | 15sp Normal | 次要正文、副标题、聊天气泡 |
| `footnote` | 13sp Normal | 说明文字、分组小标题 |
| `caption` | 12sp Normal | 辅助说明、底栏标签 |
| `caption2` | 11sp Normal | 最小字号 |
| `unread` | 11sp Bold | 未读数 |

写法：`Text(text, style = type.body, color = colors.primaryText)`——**style 与 color 分开给**。

## 4. 尺寸（`PyDim`）

`pagePadding` 16 · `rowVertical` 7 · `rowSpacing` 12 · `avatar` 46 · `avatarCornerRatio` 0.29 · `bubbleCorner` 17 · `bubblePaddingHorizontal` 14 · `bubblePaddingVertical` 10 · `bubbleMaxWidth` 0.82（相对行宽）· `messageSpacing` 12 · `cardCorner` 15 · `smallCorner` 11 · `composerCorner` 20 · `minTouch` 44。

## 5. 组件与留白约定（重要）

| 组件 | 自带留白 | 调用方注意 |
| --- | --- | --- |
| `PyLargeTitle(title, modifier, subtitle, actions)` | 左右 `pagePadding` + 上 8 / 下 6 | 页面顶层 Column **不要再加横向 padding**；正文内容区自行 `padding(horizontal = PyDim.pagePadding)` |
| `PyInlineTopBar(title, modifier, onBack, actions)` | 左右 4dp，高 ≥ 44dp | `onBack != null` 才显示返回图标（tint = accent，点击区 44dp）；标题居中单行省略 |
| `PyAvatar(id, modifier, size, symbol)` | 无 | 底色 = tint × 0.14，圆角 = size × 0.29；同一 id 永远同色；`symbol != null` 显示图标，否则显示首字符大写 |
| `PyUnreadBadge(count, modifier)` | 内边距横 7 纵 3 | `count <= 0` 不渲染；> 99 显示 `99+` |
| `PySearchField(value, onValueChange, placeholder, modifier, onSubmit)` | 胶囊内边距，高 ≥ 36dp | 有内容时右侧出现清除按钮；键盘"搜索"键触发 `onSubmit`；只读入口可在外层叠一个可点击 Box |
| `PyEmptyState(icon, title, modifier, description)` | 左右 `pagePadding`、上下 32、内容最大宽 320 | 外层只负责居中，**不要再加横向 padding**（否则 32dp 双倍缩进） |
| `PySectionHeader(text, modifier)` | 仅下留白 6dp | 横向缩进由外层容器决定 |
| `PyGroupedCard(modifier, content)` | 内边距 0 | 每行自己加横向 16 / 纵向 7；行间用 `PyRowDivider()` |
| `PyRowDivider(modifier)` | 0.5dp 高，`separator` 色 | — |
| `PyPrimaryButton(text, onClick, modifier, enabled)` | 最小高 44dp，12dp 圆角 | 前景色见 §2 偏差 1 |
| `PySecondaryButton(text, onClick, modifier, enabled)` | 最小高 44dp，1dp accent 描边 | 透明底、accent 文字 |

所有组件都是纯展示，不含业务状态；`modifier` 一律作为第一个可选参数，页面用 `Modifier.fillMaxWidth()` 等外扩。

## 6. 图标

统一从 `PyIcons` 取，**不要在页面里 `import androidx.compose.material.icons.*`**：

`messages` Forum · `contacts` Groups · `moments` PhotoLibrary · `favorites` Bookmark · `settings` Settings · `back` AutoMirrored.ArrowBackIos · `search` Search · `compose` Create · `pin` PushPin · `muted` NotificationsOff · `refresh` Refresh · `image` Image · `voice` Mic · `file` AutoMirrored.InsertDriveFile · `download` Download · `play` PlayArrow · `pause` Pause · `close` Close · `more` MoreVert · `chevronRight` ChevronRight · `add` Add · `check` Check · `warning` Warning。

依赖：`androidx.compose.material:material-icons-extended`（BOM 2024.10.01 → 1.7.5，版本由 BOM 管理）。

按名字取图标（对齐 client-ui 的 `LUCIDE_ICONS`）用 `PyIconRegistry.get(name)` / `PyIcon(name, contentDescription, size, tint)`：42 个键，未命中回退到 `PyIcons.messages`。注册表在 `PyIcons` 之上只做加法——`PyIcons` 的 23 个映射键与值都不动，只有 `moments` 在注册表层换成 client-ui 的自绘光圈（`PyIcons.moments` 仍是 `PhotoLibrary`）。键：`messages contacts favorites settings back search compose pin muted refresh image voice file download play pause close more chevronRight add check warning moments forward recall undo copy quote select trash wifi info success error help chat people plus chevron chevronLeft reply send`。

## 7. 禁止事项

- 不要写死状态栏 / 导航栏颜色；不要加运行时权限或网络。
- 不要新增 pyui 之外的依赖；不要引入第三方 UI 库。
- 不要在页面里自建 `MaterialTheme` 或覆盖 `LocalDensity`。
- 不要把 `PyTheme.colors` 的读取放到 `PyTheme` 之外（含 `remember { }` 的非 composable 块、ViewModel）。

## 8. client-ui 原语（pyui 新增）

来源：`packages/client-ui/src/primitives/*` 与 `ui.tsx`，语义对齐、写法按 Compose 习惯。全部 `internal`，包 `dev.agentwechat.litetalk.pyui`；**纯加法**，没有删除或改名任何既有符号，也没有给既有符号加必填参数。尺寸常量集中在 `PyPrimitiveDim`，动效开关在 `PyMotion`。

| 组件 | 文件 | client-ui 对应 |
| --- | --- | --- |
| `PyIconButton` | `PyIconButton.kt` | `primitives/icon-button.tsx` |
| `PyModalHeader` / `PyDialog` | `PyDialog.kt` | `primitives/modal-header.tsx` / `primitives/dialog.tsx` |
| `PySwitch` | `PySwitch.kt` | `primitives/switch.tsx` |
| `PySpinner` / `PyProgressRing` / `PyPlayBadge` | `PyFeedback.kt` | `primitives/spinner.tsx` / `progress-ring.tsx` / `play-badge.tsx` |
| `PyHorizontalScroller` / `PyHorizontalScrollerRow` | `PyHorizontalScroller.kt` | `primitives/horizontal-scroller.tsx` |
| `PyNotice` / `PyNoticeTitle` / `PyNoticeDescription` / `PyNoticeActionButton` / `PyErrorNotice` / `PyNoticeAction` | `PyNotice.kt` | `ui.tsx` 的 `Notice` / `ErrorNotice` |
| `PyIconRegistry` / `PyIcon` | `PyIconRegistry.kt` | `ui.tsx` 的 `LUCIDE_ICONS` |
| `rememberPyAnimationsEnabled()` / `rememberPySpinAngle()` | `PyMotion.kt` | 系统「移除动画」开关 |

新增颜色令牌（同样只加不改）：`PyColors.tokenWhite`（恒白，开关滑块 / 播放角标压在强调色或图片上时用）、`PyColors.scrim`（对话框遮罩，浅色 `primaryText@44%`、深色黑@62%）。

### 8.1 用法要点

- **命中区**：`PyIconButton` 视觉尺寸可以是 18/20/24/34/40dp，但命中区一律 ≥ `PyDim.minTouch`（44dp）。
- **无障碍**：`PyIconButton.label` 必填并作为 `contentDescription`；`PySwitch` 用 `Role.Switch` + `stateDescription`（`unknown` 时不暴露开关语义、只显示「−」）；`PySpinner` 只有传 `label` 才设 `liveRegion`/`contentDescription`，否则 `clearAndSetSemantics {}` 隐藏；`PyPlayBadge` 默认隐藏；普通 `PyNotice` 用 `LiveRegionMode.Polite`，`tone = Error` 与 `PyErrorNotice` 用 `Assertive`。
- **动效**：全应用只有 `PySpinner` 与不定态 `PyProgressRing`（`progress == null`）会无限旋转；系统关闭动画（`Settings.Global.ANIMATOR_DURATION_SCALE == 0f`）时退化为静态图标；需要确定性渲染时传 `animationsEnabled = false`（`PySwitch` / `PySpinner` / `PyProgressRing` 都有这个可选参数）。
- **对话框**：`PyDialog` 建在 Compose `Dialog` 之上（不自造 window）；遮罩点击关闭用「按下与松手都落在遮罩上」双判定，等价于 client-ui 的 `onDragOver` / `onDrop`「拖拽松手不误关」；`closeDisabled` 时返回键、遮罩、标题栏关闭按钮全部失效；尺寸 `Sm400 / Md460 / Lg600 / Xl760`；`padded = false` 是 flush 模式，内容自己管内边距与滚动。
- **横向滚动**：`PyHorizontalScroller(scrollLeftLabel, scrollRightLabel, …, content: LazyListScope.() -> Unit)` 用 `LazyRow` + `derivedStateOf` 判断溢出；**默认 `showArrows = false`**（安卓恒为触屏，只保留可滑动），需要箭头（平板 / 键鼠）时显式传 `true`。`PyHorizontalScrollerRow` 是非 lazy 的 `@Composable () -> Unit` 版本。

### 8.2 测试

`android/app/src/androidTest/java/dev/agentwechat/litetalk/pyui/PyPrimitivesTest.kt`（`createComposeRule`，19 个用例，确定性、不联网）。依赖 `androidTestImplementation("androidx.compose.ui:ui-test-junit4")` 与 `debugImplementation("androidx.compose.ui:ui-test-manifest")`（版本由 compose-bom 2024.10.01 管理），目前已写在 `app/build.gradle.kts`；如果那段被回退，需要补回才能跑这套测试。
