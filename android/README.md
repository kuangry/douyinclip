# Android 原生应用

当前 APK 包名 `com.douyinclip.mobile`，版本 `0.3.1`，最低 Android 10/API 29，目标 Android 15/API 35。使用安卓平台自带的 UI、MediaPlayer、MediaStore 和 Storage Access Framework，没有额外运行库或 JNI `.so`，可在 ARM64 和模拟器架构上使用。

## 构建

需要 Python 3.10+、JDK 17+（本次使用 JDK 21）和官方 Android SDK 的 `platforms;android-35`、`build-tools;35.0.0`。不需要 Gradle、Python 手机运行时或外部解析后端。

从 Android Studio 的 SDK 管理器，或官方 `sdkmanager` 安装 SDK。设置 `JAVA_HOME` 和 `ANDROID_HOME`，为自己生成并保留同一份签名密钥，然后在此目录执行：

```powershell
# 使用自己的本地密钥，密码只从环境读取。
$env:DOUYINCLIP_STORE_PASS = '本地密钥库密码'
$env:DOUYINCLIP_KEY_PASS = $env:DOUYINCLIP_STORE_PASS
python build_apk.py --keystore 'C:\私有签名目录\mobile.p12' --key-alias douyinclip-mobile
```

也可以通过 `--java-home`、`--android-jar`、`--build-tools` 指定现有工具路径。构建脚本依次调用官方 aapt2、javac、D8、zipalign 和 apksigner；在独立临时目录处理资源，以兼容 Windows 中文项目路径。

输出位于 `dist/`，包括 APK、整包 SHA-256 和构建信息。签名密钥、密码、SDK、测试视频、构建目录均不提交。后续向同一设备覆盖安装更新时，需要使用相同包名和签名身份。

## 代码

| 文件 | 用途 |
| --- | --- |
| `app/src/main/java/com/douyinclip/mobile/MainActivity.java` | 原生触屏视频库、搜索、收藏、分享和主题入口 |
| `app/src/main/java/com/douyinclip/mobile/LibraryStore.java` | 本机元数据、SAF 导入、真实缩略图、Downloads 原字节保存 |
| `app/src/main/java/com/douyinclip/mobile/DouyinExtractor.java` | 分享识别、公开页面解析、逐跳地址校验、取消和完整 MP4 下载 |
| `app/src/main/java/com/douyinclip/mobile/DownloadService.java` | 可见前台下载服务、通知进度与取消 |
| `app/src/main/java/com/douyinclip/mobile/PlayerActivity.java` | 竖滑观看流、单 MediaPlayer 循环播放、收藏分享与生命周期释放 |
| `app/src/main/java/com/douyinclip/mobile/FeedPager.java` | 三页邻接视图、手势跟随、整页翻转及首尾回弹 |
| `app/src/main/java/com/douyinclip/mobile/PlaybackQueue.java` | 当前筛选顺序的私有有界快照，避免大列表塞入 Intent |
| `app/src/main/java/com/douyinclip/mobile/ThemeCatalog.java` | 与 PC 对齐的十种主题、兼容旧版手机主题编号 |
| `app/src/main/java/com/douyinclip/mobile/ThemeArtView.java` | 离线 Canvas 手机预览图与主题装饰纹理 |
| `app/src/main/java/com/douyinclip/mobile/ThemePickerActivity.java` | 自适应卡片画廊、当前和选中标识、显式应用与取消 |

## 验证

- `tests/extractor/`：主机离线测试，121 条断言。覆盖链接与作品匹配、签名 URL 保留、视频优先级、地址政策、原始字节、断传、备用地址、MP4、大小限制和取消；命令见该目录 README。
- `tests/device/MobileChecks.java`：独立设备 Instrumentation 测试源，正式 APK 不包含此类。需要单独构建同签名测试包并提供一个有权使用的本地 MP4 作为测试包 `assets/sample.mp4`。
- `tests/device/ThemeChecks.java`：验证十种预览确实不同、文本对比度、卡片选择与取消、应用持久化、重建后待选项以及草稿和搜索保留。
- `tests/device/FeedChecks.java`：以真实触摸和 MediaPlayer 检查指定条目起播、上下翻页、手势跟随、取消回弹、首尾边界、暂停继续、双击收藏、进度拖动、循环播放、快速换页及坏 URI 后继续浏览。
- 0.3.1 在 API 30 和 API 35 专用模拟器上分别通过 21 项基本功能和 45 项竖滑观看检查，包含声音按钮缺席、实体音量键调节系统媒体音量、真实播放与上下滑动。0.3.0 已通过相同系统上的 26 项功能和 71 项主题检查；本补丁未修改下载、解析和主题实现。没有连接实体一加 13；ColorOS 后台省电和具体真机解码表现仍待试用。

设备测试会在专用测试应用数据中重置视频库，并向模拟器 Download/DouyinClip 写入测试媒体。只在专用模拟器运行，不用于包含真实用户数据的手机。

## 数据与权限

仅申请联网、前台下载服务和通知相关权限。用户从系统文件选择器授权访问视频或目录；不自动读取相册全库、剪贴板、浏览器 Cookie 或账号。点击“粘贴”才读取剪贴板，点击“解析并下载”才访问抖音及其视频 CDN。

已导入的原文件不会被改动。公共视频在写入完成后才结束 `IS_PENDING`，取消/失败会清理本次不完整输出。移出视频库只移除条目。取消可以断开连接与流；系统 DNS 查询本身需要等到返回后处理取消。

桌面项目参考来源和许可证保留在仓库根目录。手机代码按项目 MIT 许可证发布；测试用的独立 org.json 主机 JAR 仅提供与安卓平台 JSON API 一致的测试环境，不打入 APK。
