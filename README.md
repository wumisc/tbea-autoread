# TBe+ 自动阅读

在 TBe+（`com.alibaba.android.rimet.tbea`）里自动读完「我的未读」：打开首页「新闻」→ 点「我的未读」→ 逐篇打开文章 → 滑到文章底部 → 点赞 → 返回 → 下一篇，直到未读列表清空。

- 同一 APK 既是普通 App，也是 **LSPosed 模块**：TBe+ 的新闻页跑在 Nebula/UC WebView 里，WebView 不向无障碍树暴露 H5 内容，所以由模块向页面注入脚本完成点击、滚动和点赞。
- 完全由 LSPosed 模块模式运行，不申请、不依赖无障碍权限；自动阅读期间自动保持屏幕常亮，停止或读完后恢复。
- 不申请联网权限，不收集、不上传任何内容（脚本在 TBe+ 自己的 H5 页面里运行，网络请求由 TBe+ 发出）。
- 界面自动跟随系统深色模式（values / values-night 双套配色，状态栏、导航栏图标同步反色）。
- 包名：`io.github.wumisc.tbeaautoread`，最低 Android 8.0（API 26）。

## 更新记录

- **v1.2.7**：修复 v1.2.6 新增的 onPause 清理导致 LAST_ACTIVITY 被清空、导航轮询拿不到前台 Activity 就静默返回的问题：移除 onPause 清空逻辑，改为同时监听 `Activity.onResume` 与 `Activity.onWindowFocusChanged(true)` 跟踪真正拿到焦点的 TBe+ 前台 Activity；导航轮询增加可见诊断日志（等待原因、异常、可见文本/描述），首页「新闻」入口继续只精确匹配「新闻」二字，避免误点「新闻资讯」消息；兜底等待缩短到 1.5 秒。模块协议升到 v13。
- **v1.2.6**：修复「点击首页新闻」整步被跳过：每次开始先停掉旧脚本、清空上一轮残留的 WebView 状态并强制重新导航；Activity 恢复后至少等 2.2 秒让首页完成布局再走直达未读列表兜底，避免首页「新闻」还没画出来就绕过点击。只把前台可见且位于 tbeanews 的 WebView 当作目标，不再被后台缓存 WebView 抢焦点导致多份脚本同时运行、反复「文章页未打开」。保持亮屏改为双保险：TBe+ 模块进程与本应用进程各持有一个 `SCREEN_BRIGHT_WAKE_LOCK`，同时继续给前台窗口加 `FLAG_KEEP_SCREEN_ON`，停止/完成后全部释放。脚本升级到 v7，点文章未打开时直接按 href 打开文章链；模块协议升到 v12。
- **v1.2.5**：自动阅读期间保持屏幕常亮——模块给 TBe+ 当前前台 Activity 窗口加 `FLAG_KEEP_SCREEN_ON`，本应用运行中窗口同样常亮；停止、完成或出错后清除标记恢复系统息屏设置。模块协议升到 v11，覆盖安装后请强行停止 TBe+ 或重启手机。
- **v1.2.4**：模块导航增加兜底：Activity 一恢复立即尝试找「新闻」，若约 1.5 秒内找不到入口（例如 TBe+ 仍停在 LaunchHomeActivity 启动页，或首页「新闻」入口不是原生控件），就直接用 TBe+ 自带的 `dingtalk://dingtalkclient/page/link?url=…` 让 TBe+ 内置页面打开 `/pc/list?unread=1`，由 Hook 接管 WebView 并注入脚本；最多重试 4 次。模块协议升到 v10。
- **v1.2.3**：修复点击开始后模块被 onResume 的 4.5 秒心跳检查误判空闲的问题——TBe+ 主进程冷启动加载模块可能超过 15 秒，现在不会中途把运行状态清掉；开始指令持续幂等重发约 49 秒直到模块确认；首次探测模块延长到约 24 秒。此版本模块协议仍为 v9（模块代码未变，无需再次强停 TBe+）。
- **v1.2.2**：模块只在 TBe+ 主进程工作（`processName == 包名`），不再向 channel、gpu_process、normal_render_proc0 等子进程注入心跳与状态，修复多进程互相覆盖模块日志/状态的问题；未检测到模块时不再自动回退到无障碍模式；同时从安装包移除了无障碍服务声明和界面入口，本应用不再申请、也不使用无障碍权限；模块协议升到 v9。
- **v1.2.1**：彻底移除模块模式对无障碍辅助的依赖——模块在 TBe+ 进程内 Hook `Activity.onResume`，自己遍历首页原生控件点击「新闻」；若当前停在其它 Activity 会自动拉起 TBe+ 首页重试，并在日志里打印当前 Activity 与首页可见文字。同步修复脚本逻辑：点击「我的未读」后 2.8 秒未进入列表就直接跳 `/pc/list?unread=1`；文章点赞改为多轮确认并重试（每次记录按钮 aria-label、aria-pressed、disabled 状态），捕获页面异步异常；文章页返回列表从等待 10 秒缩短为 2.8 秒，超时立即直接跳回未读列表；脚本版本升级到 v6，避免复用旧注入对象。
- **v1.2.0**：模块协议升到 v7，重点修复“模块明明在线却收不到开始指令/看不到模块日志”的问题：模块每 2 秒发一次存活心跳并保留最近 80 条诊断日志，每次心跳/状态广播都带全量日志快照（App 按序号去重，广播丢失也能补齐）；开始指令带 runId，App 未收到模块确认时每 1.4 秒幂等重发（最多约 26 秒），模块对同一 runId 只启动一次；模块额外 hook WebView 构造器并轮询 getUrl()，即使页面不是经 loadUrl(String) 打开也能找到新闻 WebView；辅助脚本不再在新闻页里按返回键退栈，检测到已在「文章管理」H5 内直接交给注入脚本跳转未读列表。
- **v1.1.2**：App 与模块增加版本号校验（模块协议 v6）。若 TBe+ 进程里仍是旧版模块，模块状态会显示「需重启 TBe+」并拒绝以旧版模块启动，避免更新 APK 后旧代码继续运行却没有任何模块日志；同时提示到 设置→应用→TBe+→强行停止 或重启手机。
- **v1.1.1**：增加模块侧诊断日志（加载、Hook 的类与方法数、loadUrl、注入结果、START/STOP/PING、状态变化）并回传到 App 日志；模块模式下辅助流程会先回到 TBe+ 首页再点「新闻」，避免停在文章/评论子页面误判；脚本支持从普通新闻列表或未知页面直接跳到「我的未读」，返回失败时兜底跳转；放宽模块心跳判定时间。
- **v1.1.0**：改为 **LSPosed 模块 + H5 脚本注入**方案。Hook TBe+ 的 `UCWebView.loadUrl`，注入脚本自动点「我的未读」、逐篇打开、滚动到底、点「点赞」并确认变为「取消点赞」、返回列表，直到未读清空或达到上限；App 增加「LSPosed 模块」连接状态与心跳检测，仍保留无障碍模式作为回退。
- **v1.0.1**：适配系统深色模式；修复浅色界面文字颜色资源被误当作 ARGB 颜色导致文字偏淡/偏色的问题；增强进入「我的未读」的兼容性（支持 WebView 合并节点、点击无效时坐标重试、右上角坐标兜底，并在失败时输出界面结构日志）。
- **v1.0.0**：首个版本，实现「我的未读」自动逐篇阅读到底并点赞。

## 使用步骤

1. 安装 APK（覆盖安装即可），打开一次「TBe+ 自动阅读」。
2. **启用 LSPosed 模块**：打开 LSPosed 管理器 → 模块 → 启用 **TBe+ 自动阅读** → 作用域只勾选 **TBe+**（`com.alibaba.android.rimet.tbea`）→ 强制停止并重新打开 TBe+。
   - 每次覆盖安装新版 APK 后都必须做一次：设置 → 应用 → **TBe+** → **强行停止**（或直接重启手机）。只划掉后台不算，旧进程里的旧版模块代码不会自动更新。
3. 回到本应用，确认 **LSPosed 模块** 显示「已连接」（若显示「需重启 TBe+」，按上一步强停 TBe+ 后再回来）。连接后模块会自动接管 H5；无障碍服务只用于帮你点首页「新闻」，建议仍然开启（设置方法同旧版：点「去开启」，在系统无障碍里打开 **TBe+ 自动阅读**）。
4. 点 **开始自动阅读**。软件会拉起 TBe+，然后依次执行：
   1. 首页点「新闻」；
   2. 注入脚本在 H5 里点右上角「我的未读」；
   3. 打开列表第一篇未读，逐段滑到文章底部「阅读量」；
   4. 点击大拇指按钮，确认 `aria-label` 变为「取消点赞」；
   5. 返回列表读下一篇，直到「我的未读」清空或列表提示「已经到底部，没有更多内容了」。
5. 运行中回到本应用点「停止自动阅读」即可停止；App 会通知页面脚本停下。

### 注意

- 需要 **TBe+ 已登录**，且屏幕保持点亮；锁屏状态下无法操作。
- 必须在 LSPosed 中勾选作用域 **TBe+** 并重启 TBe+，否则 App 会显示「LSPosed 模块 未连接」，只能回退到旧的无障碍模式（H5 内容读不到）。
- 如果「路况预览」等悬浮窗挡住了「我的未读」，请先关掉或挪开；也可以先手动进到「我的未读」列表再点开始，脚本会直接从当前列表继续。
- 如果网络较慢、容易漏点，可在「节奏设置」中把「操作间隔」「翻页间隔」调大。
- 「最多阅读」默认为「全部」；也可以限制本次只读 N 篇。
- 页面脚本通过 `sessionStorage` 记录本次已处理的标题；TBe+ 页面刷新后会继续跳过已读文章。

## 实现说明

- `XposedInit` / `ModuleController`：LSPosed 模块入口，仅注入 `com.alibaba.android.rimet.tbea`；Hook `android.app.Application.attach` 注册广播接收器，Hook `com.alipay.mobile.nebulauc.impl.UCWebView` 与 `com.uc.webview.export.WebView` 的 `loadUrl`，在加载 `tbeanews.tbea.com` 后用 `evaluateJavascript` 注入脚本并轮询其状态。
- `AutoJs`：注入 H5 的自动化脚本：
  - 顶栏「我的未读」：`a.portal-user__link`，文本 `我的未读`；
  - 未读列表条目：`a.portal-list__item`，标题为 `h2`；加载更多触发点 `.portal-list__trigger`，结束文案「已经到底部，没有更多内容了」，空列表 `.portal-list__empty`；
  - 文章正文 `article.news-article`；底栏 `span.read-num` 文本 `阅读量 N`，旁边 `button[aria-label="点赞"]`，点击后 `aria-label` 变「取消点赞」、class 变 `praise-active`、`aria-pressed=true`；
  - 滚动同时兼容 `window` 滚动与内部 `overflow:auto` 容器；每一步按「翻页间隔」的 0.72 倍停顿；
  - 用标题集合避免列表刷新延迟时重复打开同一篇；会话级 `sessionStorage` 保存进度，支持页面重载后续跑。
- `ModuleStatusReceiver` / `ModuleBridge`：TBe+ 进程内模块通过显式广播把心跳、阶段、已读/点赞数、逐行日志回传给 App；App 每 6 秒无心跳即判定离线。
- `AutoReadAccessibilityService`：无障碍回退模式与模块辅助模式。模块模式下只负责点击 TBe+ 首页「新闻」，其余全部由 H5 脚本完成。
- 支持中途停止（脚本每次等待/滚动循环都检查停止标志）、通知栏停止（无障碍模式）、运行日志一键复制。

## 权限

- 无障碍服务：仅在 `com.alibaba.android.rimet.tbea` 内读取窗口内容并执行点击/滑动（模块模式下只用于点首页「新闻」）；
- LSPosed 作用域：仅 `com.alibaba.android.rimet.tbea`；
- `WAKE_LOCK`：无障碍模式运行期间保持屏幕点亮；
- `POST_NOTIFICATIONS`：显示运行进度和「停止」按钮（不授予也能用，只是看不到通知）。

## 构建

环境：JDK 21、Android SDK Platform 35、Build-Tools 35。

```bash
./gradlew :app:testDebugUnitTest :app:assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`。

签名密钥不打进仓库；若项目根目录存在 `keystore.properties` 则使用其中的 release 签名，否则自动回退 debug 签名，方便他人 clone 后直接编译。