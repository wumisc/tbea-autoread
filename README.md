# TBe+ 自动阅读

在 TBe+（`com.alibaba.android.rimet.tbea`）里自动读完「我的未读」：打开首页「新闻」→ 点「我的未读」→ 逐篇打开文章 → 滑到文章底部 → 点赞 → 返回 → 下一篇，直到未读列表清空。

- 纯本机无障碍自动化，**不需要 root / LSPosed / Shizuku**。
- 不申请联网权限，不收集、不上传任何内容。
- 包名：`io.github.wumisc.tbeaautoread`，最低 Android 8.0（API 26）。

## 使用步骤

1. 安装 APK，打开「TBe+ 自动阅读」。
2. 点「去开启」，在系统「无障碍」页面找到 **TBe+ 自动阅读** 并开启（Android 13 及以上的“受限设置”需先允许）。
3. 回到应用点 **开始自动阅读**。软件会自动拉起 TBe+ 并依次执行：
   1. TBe+ 首页点「新闻」；
   2. 文章管理页点右上角「我的未读」；
   3. 打开列表里第一篇未读；
   4. 反复上滑，直到出现底部「阅读量」与大拇指按钮；
   5. 点击 `aria-label=点赞` 的按钮，确认变为「取消点赞」；
   6. 系统返回，读取下一篇，直到「我的未读」清空。
4. 运行中可在通知栏点「停止」，或回到本应用点「停止自动阅读」。

### 注意

- 需要 **TBe+ 已登录**，且屏幕保持点亮；锁屏状态下无法操作。
- 截图中的「路况预览」悬浮窗会挡住右上角的「我的未读」。程序优先用无障碍节点 `ACTION_CLICK` 直接触发链接，可绕过普通悬浮窗；如果仍不生效，请先关闭/移开该悬浮窗，或手动进到「我的未读」列表后再点开始。
- 如果网络较慢、容易漏点，可在「节奏设置」中把「操作间隔」「翻页间隔」调大。
- 「最多阅读」默认为「全部」；也可以限制本次只读 N 篇。

## 实现说明

- `AutoReadAccessibilityService`：轮询当前活动窗口的无障碍树，状态机依次完成首页 → 我的未读 → 文章 → 滚动 → 点赞 → 返回。
- H5 页面结构依据实际站点代码适配：
  - 顶栏「我的未读」：`a.portal-user__link`，文本 `我的未读`；
  - 未读列表条目：`a.portal-list__item`，标题为 `h2`，下面为来源和日期；
  - 文章底栏：`span.read-num` 文本 `阅读量 N`，旁边 `button[aria-label="点赞"]`，点击后变为 `aria-label="取消点赞"`。
- 点击策略：优先 `AccessibilityNodeInfo.ACTION_CLICK`（可点击祖先链），失败再用 `dispatchGesture` 坐标点击；点赞后用 `取消点赞` 状态确认，未确认时不会重复点击以免把赞取消。
- 用已读标题集合避免列表刷新延迟时重复打开同一篇。
- 支持中途停止（每 100ms 检查停止标志）、通知栏停止、运行日志一键复制。

## 权限

- 无障碍服务：仅在 `com.alibaba.android.rimet.tbea` 内读取窗口内容并执行点击/滑动；
- `WAKE_LOCK`：运行期间保持屏幕点亮；
- `POST_NOTIFICATIONS`：显示运行进度和「停止」按钮（不授予也能用，只是看不到通知）。

## 构建

环境：JDK 21、Android SDK Platform 35、Build-Tools 35。

```bash
./gradlew :app:testDebugUnitTest :app:assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`。

签名密钥不打进仓库；若项目根目录存在 `keystore.properties` 则使用其中的 release 签名，否则自动回退 debug 签名，方便他人 clone 后直接编译。