# Instagram 自律（InstaFocus）

[English](README.md) | **简体中文**

一个用于 Instagram（`com.instagram.android`）的 LSPosed / Xposed 自律模块。屏蔽首页 Feed、Reels 短视频与发现页推荐瀑布流，把 Instagram 还原为纯粹的沟通与查阅工具；主动搜索与搜索结果、私信（DM）、个人主页、通知页以及从私信或搜索点开的单个帖子与 Reels 详情页均照常可用。

<p align="center">
  <img src="docs/screenshots/shield-explore.png" width="240" alt="日间极简纸白遮罩（保留发现页搜索框）" />
  &nbsp;&nbsp;
  <img src="docs/screenshots/shield-dark.png" width="240" alt="夜间 AMOLED 纯黑遮罩（冷静期锁定）" />
</p>

## 功能

- **三大被动流屏蔽**：统一屏蔽首页 Feed、Reels 短视频流以及发现页（Explore）下方的推荐瀑布流；完整保留发现页顶部搜索框与全部搜索结果，并默认清理搜索框内的轮播联想提示。
- **焦点门控静音**：在屏蔽页面下静音自动播放音轨，防止首页视频与 Reels 后台漏音；切入私信、搜索结果或单条帖子与 Reels 详情页立即恢复正常播放与出声。
- **深浅自适应遮罩**：默认跟随 Instagram 浅色纸白与深色纯黑主题，也可在规则页锁定全天 AMOLED 纯黑。
- **限时放风 / 永久屏蔽**：默认单次放风 15 分钟（可选 5 / 10 / 15 分钟或自定义），结束后强制锁定 2 小时，支持随时提前结束；亦可开启「永久屏蔽模式」彻底移除放风入口。
- **可选约束与精简**：支持每日总配额、夜间或专注宵禁，以及隐藏底部 Reels 按钮、隐藏底部 `+` 发帖按钮与屏蔽首页顶部 Stories 快拍栏（以上扩展均默认关闭）。
- **免自启直读同步与轻量日志**：Material 3 面板与中英双语切换，基于 LSPosed `XSharedPreferences` 免重启直读同步（无需自启动权限），内置可配置日志策略（关闭 / 仅错误 / 完整诊断及条数上限）。

## 使用

1. 前往 [Releases](../../releases) 下载安装 APK。
2. 在 LSPosed 管理器中启用模块，作用域仅勾选 **Instagram**。
3. 彻底退出并重启 Instagram 即可生效。

## 编译

需要 JDK 17+ 与 Android SDK（API 35）：

```bash
./gradlew testDebugUnitTest assembleDebug
```

## 说明与协议

- 支持 Android 8.1 至 17、LSPosed v1.9 至 v2.x，已在 Instagram `457.0.0.55.73` 实测通过。
- 第三方个人开源项目，与 Instagram / Meta 官方无任何关联；纯本地 UI 遮挡与静音，零联网、零数据收集，仅供个人数字健康使用。
- 开源协议：[GPL-3.0](LICENSE)
