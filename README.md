# 抖音视频提取 · DouyinClip

Windows 中文桌面工具：以本地视频封面库为主界面，可搜索、按文件夹浏览及收藏；下载页保留原有抖音分享解析和视频保存功能。

v1.4.1 调整全屏播放器：视频占满窗口，工具栏以深色半透明浮层覆盖在画面上，不再占用底部画面空间。播放时鼠标静止约 2.2 秒自动隐藏工具栏和光标，移动鼠标后恢复；暂停、播放结束或正在操作进度与音量时保持显示。退出全屏恢复原主题工具栏。

v1.4.0 加入内置播放器。点击视频封面、视频菜单的「播放视频」或下载页的「打开视频」，直接在工具内播放。画面按原始比例显示，支持暂停、拖动进度、音量、静音与全屏；返回时保留视频库筛选，离开播放页或关闭程序会停止播放。

播放器快捷键：空格暂停/继续，左右方向键后退/前进 5 秒，上下方向键调整音量，M 静音，F 或双击画面切换全屏。Esc 先退出全屏，再按一次返回视频库。播放器使用 Windows 10/11 自带的 Media Foundation，无需安装额外播放器；文件格式和编码兼容性以系统内置解码支持为准。主题切换保留当前进度及暂停状态。

v1.3.0 加入 TENFOLD 十种主题。点击左侧「主题风格」，选择预览卡片后点击「应用主题」，即可同时切换视频库、收藏、下载页、菜单与窗口配色；选择会自动记住，下次打开继续使用。切换保留正在进行的下载、输入、搜索、排序和收藏。

可选风格：山间一盏（水墨）、今天很轻（玻璃）、小纸条（便签）、格序（瑞士排版）、不按常理（新粗野）、入夜（极光暗色）、植觉（自然植物）、支线（复古像素）、之间（建筑极简）、轨道（银色未来）。主题预览与装饰在本地绘制，无需联网加载。

[下载 Windows 版](https://github.com/kuangry/douyinclip/releases/latest) · [v1.4.1 全屏工具栏](https://github.com/kuangry/douyinclip/releases/tag/v1.4.1)

## 直接使用

1. 从 Release 下载 `DouyinClip-v1.4.1-Windows.zip`，解压后双击「抖音视频提取.exe」。无需安装 Python。
2. 首次进入「我的视频」封面墙。选择已保存视频的目录，即可按封面浏览并点击播放。
3. 新下载时点击左侧「下载视频」，粘贴抖音分享内容，选择保存目录后点击「解析并下载」。
4. 下载完成自动返回视频库。点击卡片的星标按钮可收藏，左侧「我的收藏」集中查看；默认目录为当前用户的 `Downloads\抖音视频`。

支持 `v.douyin.com` 短链接、`www.douyin.com/video/编号`、`iesdouyin.com/share/video/编号`、网页 `modal_id` 链接，也可以直接粘贴视频编号。一次处理一个视频。图片作品、直播、私密内容、分段/加密视频不在本版本支持范围内。

窗口标题栏随主题选择亮色或暗色，保留系统拖动、最小化、最大化和关闭操作。窗口大小可调整；较小屏幕可以向下滚动。快捷键 Ctrl+Enter 开始下载。取消会中断已建立响应的读取并清理临时文件；若还在 DNS 查询、连接或等待响应头，需要等待当前请求返回或超时。关闭窗口后程序会等待后台清理完成再退出。重名视频自动加编号，不覆盖旧文件。

## 视频库主界面

启动后进入「我的视频」封面墙。默认浏览原有的 `Downloads\抖音视频` 目录；「选择视频目录」可改为任意已有视频文件夹，包含其子目录。支持按名称/作者搜索、按文件夹筛选和排序；点封面在工具内播放，星标收藏会保存在本机，重启后仍保留。下载成功的视频自动加入列表。缩略图从本地文件提取并缓存在 `%LOCALAPPDATA%\DouyinClip\thumbnails`，不需要再次下载或转码；Windows 优先使用系统视频缩略图，若本机已有 FFmpeg 可作为备用。取不到封面的文件仍能从卡片打开播放。目录扫描不会复制、移动或删除原视频。

左侧「下载视频」打开原解析/下载界面；主界面右上角也有快速下载入口。快捷键 Ctrl+Enter 仍可开始下载，Ctrl+F 搜索，F5 刷新视频列表。

下载的视频按平台返回的文件原样保存，不重新编码或二次压缩；不能保证等同于作者原片或平台最高码率。

## 登录与验证

普通公开视频优先通过抖音公开分享接口解析。如果未返回信息，会尝试分享页面和开源 yt-dlp。

如果错误提示需要 Cookie，可以自行在浏览器中登录/完成验证，并导出 Netscape 格式的 `cookies.txt`，在「高级选项」选择这个文件后重试。这是可选功能；程序不会自动读取浏览器 Cookie，也不会要求账号密码。不要把 Cookie 文件发给他人。本程序只记录你选择的文件路径，不把 Cookie 内容写入配置和日志，也不会修改原始导出文件。

全部提取和下载在本机完成，只访问抖音及其返回的视频分发地址，不使用第三方在线解析服务。平台接口可能调整；某些链接即使在浏览器中可见，也可能无法由本工具提取。网络代理会沿用当前环境的设置。兼容 FlClash/Clash TUN 的 Fake-IP DNS（域名解析到 `198.18.0.0/15`）；仍拒绝直接填写的私网或 Fake-IP 地址。

## 从源码运行

需要 Windows、带 Tkinter 的 Python 3.11+。在仓库根目录执行以下命令安装依赖。封面显示使用 Pillow，发行版已内置，无需另装；视频帧优先由 Windows Shell 提取。

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe app.py
```

请先在仓库根目录执行以上命令创建 `.venv`，然后可双击同目录中的 `启动源码版.cmd`。虚拟环境不随发行包分发。

运行离线回归检查：

```powershell
.\.venv\Scripts\python.exe -m unittest discover -s . -p "test_*.py" -v
```

打包（在干净虚拟环境内执行，避免捆绑额外的 yt-dlp 可选依赖）：

```powershell
.\.venv\Scripts\python.exe -m pip install -r requirements-build.txt
.\.venv\Scripts\python.exe -m PyInstaller --noconfirm --clean --onefile --windowed --name 抖音视频提取 --icon assets/app.ico --add-data "assets;assets" --add-data "licenses;licenses" app.py
.\.venv\Scripts\python.exe package_release.py
```

生成的 `发布版` 目录和 `抖音视频提取_Windows.zip` 包含程序、源码与许可证；目录内 `SHA256.txt` 校验各文件，压缩包旁的 `.zip.sha256` 校验整个压缩包。发布脚本拒绝早于当前主程序源码的旧可执行文件。

## 开源来源与实现说明

- 参考项目：wujunwei928/parse-video-py，MIT 许可证。参考其抖音 `slidesinfo` 接口优先、分享页 `_ROUTER_DATA` 备用的流程；这里用 Python 标准库独立实现单视频下载，没有照搬整个项目。
  - 项目：https://github.com/wujunwei928/parse-video-py
  - 参考文件固定版本：https://github.com/wujunwei928/parse-video-py/blob/b9f135f043a08067ace7f3798810ed91da5042bc/src/parse_video_py/parser/douyin.py
- 可选备用解析器：yt-dlp 2026.11.23，使用 PyPI 的基础 wheel 和 Python API，没有捆绑其官方独立可执行文件。源码许可证 Unlicense。
  - 项目：https://github.com/yt-dlp/yt-dlp
- 桌面界面、文件保存、取消、校验及测试在本项目中实现。不会通过修改视频地址来承诺去水印；保存接口提供的视频，实际清晰度和水印以平台返回为准。
- 详细第三方声明和许可证见 `THIRD_PARTY_NOTICES.md` 与 `licenses/`。

本项目为本地视频库生成缩略图并缓存，不重新下载或编码媒体；Windows Shell 提取失败时仅在系统已安装 FFmpeg 的情况下尝试备用。
