# Android 原生应用

当前 APK 包名 `com.douyinclip.mobile`，版本 `0.5.0-preview4`（versionCode `10`），最低 Android 10/API 29，目标 Android 15/API 35。使用安卓平台自带的 UI、MediaPlayer、MediaDataSource、ContentProvider、MediaStore 和 Storage Access Framework；新下载保存在应用内部，MediaStore 仅用于用户确认后的相册导出。没有额外运行库或 JNI `.so`，架构支持 ARM64 和模拟器，实体一加 13 仍未验证。

0.5.0-preview4 延续原生在线片单和独立播放器，并压缩本地播放页底部布局：播放画面隐藏作者、标题默认两行且可点按展开/收起，收藏/分享/进度的操作区域维持不变；视频库仍保留作者元数据和搜索能力。常规收藏入口不使用 WebView，也不跳转外部应用。在线片单由用户手动添加公开分享链接，不提供抖音账号登录或收藏同步，不读取 Cookie、令牌或账号密码。签名 APK 已在 API 35 专用模拟器完成本地播放及既有离线回归，并发布为 [GitHub 预览版](https://github.com/kuangry/douyinclip/releases/tag/android-v0.5.0-preview4)。历史上从同签名 0.3.2 覆盖升级到 0.4.0 已验证，但该历史升级用例未在本轮重跑。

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
| `app/src/main/java/com/douyinclip/mobile/MainActivity.java` | 原生触屏视频库、搜索、本地收藏、分享、主题和在线片单入口 |
| `app/src/main/java/com/douyinclip/mobile/OnlineCollectionActivity.java` | 软件内原生在线片单、显式粘贴、添加、搜索、分享链接和确认移除 |
| `app/src/main/java/com/douyinclip/mobile/OnlineCollectionStore.java` | 独立的最多 300 条分享链接与基础元数据；不保存临时媒体地址或账号凭据 |
| `app/src/main/java/com/douyinclip/mobile/OnlinePlayerActivity.java` | 独立原生网络播放器、后台解析、暂停继续、定位、重新解析和生命周期释放 |
| `app/src/main/java/com/douyinclip/mobile/OnlineMediaSource.java` | 受控 HTTPS Range 读取、逐跳公网地址校验、206/MP4/2GiB 限制、8 个对齐 64KiB 页组成的 512KiB 内存缓存及可取消连接；不创建视频文件 |
| `app/src/main/java/com/douyinclip/mobile/OnlineMediaDispatcher.java` | 独立网络线程中的读取调度和取消 |
| `app/src/main/java/com/douyinclip/mobile/DouyinOnlineActivity.java` | 历史网页试用容器，源码保留但不再由正常收藏入口打开；不属于原生片单播放流程 |
| `app/src/main/java/com/douyinclip/mobile/LibraryStore.java` | 本机元数据、SAF 导入、真实缩略图、内部 `files/videos` 原字节保存与显式相册导出 |
| `app/src/main/java/com/douyinclip/mobile/PrivateVideoProvider.java` | 只读私有视频 URI、路径校验、供播放与临时授权分享读取 |
| `app/src/main/java/com/douyinclip/mobile/DouyinExtractor.java` | 分享识别、公开页面解析、逐跳地址校验、取消和完整 MP4 下载 |
| `app/src/main/java/com/douyinclip/mobile/DownloadService.java` | 可见前台下载服务、通知进度与取消 |
| `app/src/main/java/com/douyinclip/mobile/PlayerActivity.java` | 竖滑观看流、单 MediaPlayer 循环播放、收藏分享与生命周期释放 |
| `app/src/main/java/com/douyinclip/mobile/FeedPager.java` | 三页邻接视图、手势跟随、整页翻转及首尾回弹 |
| `app/src/main/java/com/douyinclip/mobile/PlaybackQueue.java` | 当前筛选顺序的私有有界快照，避免大列表塞入 Intent |
| `app/src/main/java/com/douyinclip/mobile/ThemeCatalog.java` | 与 PC 对齐的十种主题、兼容旧版手机主题编号 |
| `app/src/main/java/com/douyinclip/mobile/ThemeArtView.java` | 离线 Canvas 手机预览图与主题装饰纹理 |
| `app/src/main/java/com/douyinclip/mobile/ThemePickerActivity.java` | 自适应卡片画廊、当前和选中标识、显式应用与取消 |

## 验证

0.5.0-preview4 在 Android 15/API 35 专用模拟器完成以下本地回归：

- `NativeOnlineChecks` 100 项、基础功能 `MobileChecks` 21 项、本地竖滑与紧凑播放页 `FeedChecks` 55 项，以及私有存储与导出 `PrivateStorageChecks` 88 项通过。55 项 Feed 回归包含标题折叠/展开、播放界面不展示作者、媒体库作者元数据保留及收藏/分享/进度触控区域检查。
- `OnlineMediaSource` 主机离线测试历史结果为 149/149（225,780 条断言），覆盖 8 页 LRU 缓存、对齐读取、倒序/重复定位、边界/失败补页与取消等；使用伪连接，不访问网络、不保存视频。`DouyinExtractor` 离线测试历史结果为 121 条断言。
- 先前 preview3 上的 `NativePlaybackChecks` 曾完成 36 项真实匿名公开视频测试；该结果是旧构建和旧网络条件下的历史记录，不属于 preview4 本地播放页回归。

本轮未重跑 API 30、主题专项、真实网络播放/下载或完整旧版升级流程，也未连接实体一加 13。Instrumentation 的通过依据包括 `INSTRUMENTATION_RESULT: result=PASS`、完整结束标记及期望检查数，不能只看 adb 退出码。

- 先前 `NativePlaybackChecks` 的匿名视频在线播放通过结果仅代表 preview3 的历史样例；此前探针中的 TLS 错误与 DNS 暂态失败也是历史诊断，不是 preview4 本轮验证，也未证明根因已定位。播放器维持 HTTPS 证书校验，没有强制特定 TLS 模式或绕过证书。

历史 0.5.0-preview2 在 API 35 模拟器通过 117 项离线网页容器检查，覆盖入口与导航边界、桌面 UA、权限限制、合成 Cookie/localStorage 清除、返回和合成媒体生命周期，并核对本地库与私有视频不变。独立、无账号 `OnlineEntryProbe` 使用新建 WebView 数据目录，截图确认官方验证码／密码登录窗口；公开视频 readyState=4，播放时间约 0.08 秒至 2.60 秒。以上仅是历史登录窗口和短时播放观察，不证明账号登录、收藏访问、声音、长期播放或真机兼容性；`DIAGNOSTIC_COMPLETE`、定位错误或中断的 UI 流程均不代表功能全通过。

历史网页已知问题：2026-12-06 在同一 API 35 模拟器重新打开官网并操作登录入口后，WebView 渲染进程发生 `SIGSEGV（code 11）`，应用显示“网页进程已退出”并返回说明页，未见主应用随之崩溃，但最终未能持续停在可操作的登录窗口。原因尚未定位；正常收藏入口已移除此容器。历史记录见项目外层 `检查结果/在线观看-0.5.0/preview2-renderer-exit-diagnostic.json`，不作为 preview4 本地播放页回归通过依据。

以下为测试用途与历史结果，版本分别注明：

- `tests/extractor/`：主机离线测试，已有 121 条断言通过的基线。覆盖链接与作品匹配、签名 URL 保留、视频优先级、地址政策、原始字节、断传、备用地址、MP4、大小限制和取消；命令见该目录 README。
- `tests/device/MobileChecks.java`：独立设备 Instrumentation 测试源，正式 APK 不包含此类。需要单独构建同签名测试包并提供一个有权使用的本地 MP4 作为测试包 `assets/sample.mp4`。
- `tests/device/ThemeChecks.java`：验证十种预览确实不同、文本对比度、卡片选择与取消、应用持久化、重建后待选项以及草稿和搜索保留。
- `tests/device/FeedChecks.java`：以真实触摸和 MediaPlayer 检查指定条目起播、上下翻页、手势跟随、取消回弹、首尾边界、暂停继续、双击收藏、进度拖动、循环播放、快速换页及坏 URI 后继续浏览。
- `tests/device/PrivateStorageChecks.java`、`ShareProbeActivity.java`：0.4.0 已在 API 35 专用模拟器通过 88 项检查，涵盖私有文件与原始 SHA-256、真实缩略图与系统解码、不新增公共媒体、重复下载不覆盖、Provider 只读与路径限制、不同 UID 下无授权拒绝及临时授权读取、显式导出和取消/失败清理。
- 0.4.0 在同一 API 35 模拟器通过基础功能 21 项、包含真实公开视频下载的完整功能 26 项，以及竖滑观看 45 项检查。26 项完整功能包含 21 项基础检查；已实测下载期间切换主题、下载完成自动入库及私有保存提示。另通过 5 项实际界面核对：下载保存说明、长按导出入口、确认目的目录、取消确认，以及确认导出后原视频库条目保留。
- `tests/device/UpgradeChecks.java`：0.3.2 上的 3 项旧版测试数据准备检查，以及同包名、同签名覆盖安装 0.4.0 后的 6 项检查，均已在 API 35 专用模拟器通过。升级后保留旧公开视频及其可读字节、全部库元数据、收藏与时间戳、主题选择。
- 历史验证：0.3.1 在 API 30 和 API 35 专用模拟器上分别通过 21 项基本功能和 45 项竖滑观看检查，包含声音按钮缺席、实体音量键调节系统媒体音量、真实播放与上下滑动。0.3.0 已通过相同系统上的 26 项功能和 71 项主题检查。这些历史结果不代表已完成 0.4.0 新存储行为的验证。

没有连接实体一加 13；ColorOS 后台省电和具体真机解码表现仍待验证。

设备测试可能重置专用测试应用的视频库，并在内部 `files/videos`、公共 `Download/DouyinClip`（旧版兼容测试）及 `Movies/DouyinClip`（导出测试）创建测试媒体。只在专用模拟器运行，不用于包含真实用户数据的手机。

## 数据与权限

仅申请联网、前台下载服务和通知相关权限，不申请广泛存储权限。用户从系统文件选择器授权访问视频或目录；不自动读取相册全库或剪贴板，点击“粘贴”才读取剪贴板。原有下载功能在点击“解析并下载”后访问抖音及其视频 CDN，仍会单独保存完整视频。

原生在线片单手动保存最多 300 条公开分享链接及标题、作者等基础元数据；添加、搜索、分享链接和确认移除不解析视频。不提供账号登录、账号收藏读取或同步，不读取账号密码、Cookie 或令牌，也不接收旧网页容器的登录状态。只有点击“在线播放”后才匿名解析公开作品并串流，重新解析由用户显式发起；正常收藏入口使用 `OnlineCollectionActivity`、`OnlineCollectionStore`、`OnlinePlayerActivity`、`OnlineMediaSource` 和 `OnlineMediaDispatcher`，不创建 WebView。

原生在线源仅支持可匿名访问的单个 MP4，使用 HTTPS 并逐跳检查公网目标，要求有效的 HTTP 206 Range 响应，单个视频上限 2GiB。网络媒体页缓存使用 8 个对齐的 64KiB LRU 页（页数据总预算 512KiB，不含系统播放器及网络栈开销）。本流程不创建视频文件、不加入本地视频库、不写入 MediaStore 或相册；系统网络、解码器及其他系统组件可能有自己的运行数据，不能绝对承诺系统层面零磁盘写入。需要登录、Cookie、人机验证、直播、图文、加密或分段视频不在支持范围内。切到后台或退出会停止网络与播放，回来需手动继续；preview3 的历史样例播放结果不代表 preview4 重新验证了真实媒体流，具体覆盖范围及限制见上方验证记录。

历史 preview2 网页容器仅保留源码，已从正常收藏入口移除。旧流程在用户显式打开官网后才创建 WebView，启用 JavaScript、DOM Storage 和第一方 Cookie；禁用第三方 Cookie、文件/content URI 访问、混合内容与自动弹窗，不暴露 JavaScript 原生桥接。顶层页面限校验后的 HTTPS 抖音域名，允许 HTTPS 子框架，优先桌面模式；这些兼容设置不保证官网持续支持 WebView。旧容器不读取收藏接口、不提取视频地址、不向下载或原生在线解析器传递网页登录凭据，也不自动入库或写相册。

旧容器的“清除网页登录状态”经确认清除本应用 WebView 的 Cookie、WebStorage 和普通缓存并关闭网页，不操作本地视频库、系统浏览器或抖音 App；只验证过合成 Cookie/localStorage 清除，不能承诺清除 IndexedDB、Service Worker 等全部现代网页存储。网页可能产生缓存；外部应用与此 WebView 不共享登录状态。官方登录窗口、短时公开视频和渲染进程崩溃均为上述历史观察，真实账号登录与收藏展示、播放仍未验证。

0.4.0 新下载的完整视频耐久保存在应用内部 `files/videos`，不写入 MediaStore，默认不进入相册。该目录不同于缓存目录：系统清理应用缓存不会删除这些视频，卸载应用或清除应用数据会删除；重要视频须在此前手动导出。保存取消或失败时会清理本次新建的临时文件与未完成输出，不删除已有视频或条目。

`PrivateVideoProvider` 仅提供只读访问，清单声明 `exported=false`、`grantUriPermissions=true`，并校验生成的文件名与规范路径。应用使用其 `content://` URI 播放私有下载；跨应用分享显式添加 `FLAG_GRANT_READ_URI_PERMISSION` 与对应的 `ClipData`，只向接收方临时授予所选 URI 的读取权限，不授予写入或整个目录的访问权。

长按视频卡片 →“导出到相册”→ 确认“导出”后，才通过 MediaStore 在公共 `Movies/DouyinClip` 新建副本。复制完整后才结束 `IS_PENDING`；取消或失败会清理本次新副本，原视频和视频库不变。导出不移动、不重新编码原视频。

旧版保存在公共 `Download/DouyinClip` 的视频和经系统选择器导入的视频继续使用原位置及 URI，不迁移、不删除；此次更新不能自动将这些已有视频从相册隐藏。导入不改动原文件，移出视频库仅移除元数据、不删除原文件；应用内下载移出后可能无法从列表找到，请先导出。

取消可以断开连接与流；系统 DNS 查询本身需要等到返回后处理取消。

桌面项目参考来源和许可证保留在仓库根目录。手机代码按项目 MIT 许可证发布；测试用的独立 org.json 主机 JAR 仅提供与安卓平台 JSON API 一致的测试环境，不打入 APK。
