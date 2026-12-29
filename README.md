<div align="center">
  <img src="icon_ref/default.png" width="96" alt="随心听书图标" />
  <h1>随心听书 FreeListening</h1>
  <p>听你想听 · 随心而听</p>
  <p><a href="https://github.com/zhisynlim/FreeListening/releases/latest"><strong>下载最新版 APK（v0.3.1）</strong></a></p>
</div>

随心听书是一款开源的安卓原生听书与播客客户端，界面采用 Material You（M3 / M3 Expressive）与动态取色设计。聚合喜马拉雅、哔哩哔哩、RSS 与 JS 插件书源，覆盖发现、收藏、播放、离线下载与跨设备备份的完整收听体验。

## 功能概览

- **多源内容聚合**
  - 内置喜马拉雅、哔哩哔哩：榜单、分类、搜索、详情与完整分集列表。
  - 支持导入 RSS / Atom、OPML 订阅，以及 ZIP 格式 JS 插件包（含 `manifest.json` 与脚本），也可通过分享链接解析主流播客内容。
  - 插件书源管理：文件或网址导入、书源可用性检测、高延迟阈值自定义、按状态筛选、批量启用/停用与删除。
- **书架与详情**
  - 书架分四个标签：书架、最近播放、书签、已下载，支持自定义分组、分组排序与多选管理。
  - 详情页展示官方信息、封面、简介与章节列表；支持正倒序、50/100/250/500 集分段、搜索与快速定位当前集。
  - 书签记录时间点与备注，一键跳转回原集进度。
- **播放体验**
  - Media3 / ExoPlayer 播放内核与前台服务，支持后台播放、锁屏与通知栏媒体控制、耳机与蓝牙按键。
  - 保留 M3 Expressive 波浪进度条（播放波动、暂停静止）与逐集断点续播。
  - 倍速 0.5x–3.0x、多种播放模式、定时关闭（按时间/按集/自定义）、按书记忆的环形音量、片头片尾跳过、睡眠定时与书签。
  - 安卓原生预测性返回动画，全应用逐级返回上一级。
- **下载与预缓存**
  - 支持单集下载、批量与区间下载，已下载内容优先离线播放。
  - 自动预缓存后续章节，可配置集数、Wi-Fi 限制与存储上限。
- **账号与数据同步**
  - 喜马拉雅支持短信验证码、扫码与 Cookie 登录，最多保存 3 个账号；主账号置顶，听时不足时自动尝试其他账号，并支持听时查询与领取。哔哩哔哩支持密码、验证码与扫码登录。
  - 坚果云 WebDAV 手动备份与恢复书架、收听进度、书签、订阅源与账号配置。
- **个性化设置**
  - Material You 动态取色或自选主题色、字体大小、底栏顺序与显隐、默认启动页。
  - 多套「耳机 + 书本」应用图标切换，启动页样式与时长自定义。

## 下载与安装

- **正式版 Release**：前往 [Releases](https://github.com/zhisynlim/FreeListening/releases) 下载 [FreeListening-v0.3.1.apk](https://github.com/zhisynlim/FreeListening/releases/download/v0.3.1/FreeListening-v0.3.1.apk)。
- **系统要求**：Android 8.0（API 26）及以上。
- 项目内调试与 Release 构建使用固定签名，覆盖安装可直接升级并保留数据。

## 技术栈与构建

- Kotlin · Jetpack Compose · Material 3（含 M3 Expressive）
- Media3 / ExoPlayer · MediaSessionService
- Hilt · Room · DataStore · OkHttp · Coil · kotlinx.serialization
- minSdk 26 · targetSdk 35 · JDK 17 · Gradle 8.9

```bash
cd android
gradle :app:assembleRelease
```

构建产物：`android/app/build/outputs/apk/release/app-release.apk`（已开启 R8 压缩与资源裁剪）。推送到 `main` 的代码变更会由 GitHub Actions 自动构建 Release APK。

## 工程结构

```text
android/
├── app/            # 应用入口、主题、导航与签名配置
├── domain/         # 领域模型与仓库接口
├── core/           # player / database / network / common / ui
├── data/           # 内容源适配、JS 插件引擎、下载、同步与仓库实现
└── feature/        # library / discover / player / profile
```

## 声明

- 应用包名 `com.freelist.app`。喜马拉雅、哔哩哔哩等内容来自各平台公开接口，本项目为非官方客户端，仅供个人学习与收听使用；部分内容依赖有效账号或服务端规则，版权归原平台与作者所有。
- 账号凭据与同步配置仅保存在本机，云备份仅写入用户自己的坚果云空间。
