# 抖音视频提取 · DouyinClip

Windows 中文桌面工具：粘贴抖音分享文字或视频链接，解析并把视频保存到电脑。

[下载 Windows 版](https://github.com/kuangry/douyinclip/releases/latest) · [查看发行版本](https://github.com/kuangry/douyinclip/releases)

## 使用

1. 从 Release 下载 `DouyinClip-v1.0.0-Windows.zip`，解压后双击「抖音视频提取.exe」，无需安装 Python。
2. 在抖音的视频分享菜单选择「复制链接」，把整段文字粘贴到输入框。
3. 选择保存目录，点击「解析并下载」。也可先点「仅解析」查看作者、时长和分辨率。
4. 完成后点击「打开视频」或「打开目录」。默认位置为当前用户的 `Downloads\抖音视频`。

支持短链接、视频页面、`modal_id` 等分享链接和直接输入视频编号，一次处理一个视频。图片作品、直播、私密内容、分段或加密视频暂不支持。

下载时原样保存平台返回的文件，不重新编码、不做二次压缩。平台返回的视频通常已经压缩，无法保证等同于作者原片或平台最高码率；清晰度和水印以平台返回为准。

窗口可调整大小，快捷键 Ctrl+Enter 开始。重名自动编号，不覆盖旧视频。取消会中断已建立响应的读取并清理临时文件；DNS、连接或响应头等待阶段需要等待当前操作返回或超时。关闭窗口后会等待后台清理完成再退出。

## 登录、Cookie 与网络

公开分享接口优先，分享页面和开源 yt-dlp 作为备用。平台要求登录或验证时，可在浏览器中自行完成，再在「高级选项」选择导出的 Netscape Cookie 文件。这是可选功能：程序不会自动读取浏览器 Cookie，也不要求账号密码，仅记住所选文件的路径，不修改原导出文件。

本地解析和下载，不使用第三方在线解析服务。沿用当前环境的网络代理，兼容 FlClash/Clash TUN 的 Fake-IP DNS。平台接口可能变化，部分浏览器可见的视频仍可能无法提取。

## 从源码运行

需要 Windows、Python 3.11+ 和带 Tkinter 的标准 Python 发行版。在仓库根目录执行：

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe app.py
```

创建环境后也可双击 `启动源码版.cmd`。虚拟环境不随仓库和发行包分发。

运行全部回归测试：

```powershell
.\.venv\Scripts\python.exe -m unittest discover -s . -p "test_*.py" -v
```

当前 54 项测试覆盖链接、元数据、文件保存、网络取消、代理 DNS、真实 Tk 任务流程和打包。网络回归使用本地 HTTP 服务器与模拟 DNS；另已在 FlClash TUN 环境实测公开视频解析和下载。

## 构建 Windows 发行包

在干净虚拟环境内执行，避免意外捆绑其他可选依赖：

```powershell
.\.venv\Scripts\python.exe -m pip install -r requirements-build.txt
.\.venv\Scripts\python.exe -m PyInstaller --noconfirm --clean --onefile --windowed --name 抖音视频提取 --icon assets/app.ico --add-data "assets;assets" --add-data "licenses;licenses" --exclude-module PIL app.py
.\.venv\Scripts\python.exe package_release.py
```

生成 `发布版` 目录、`抖音视频提取_Windows.zip` 及 `.zip.sha256`。逐文件清单为发行目录中的 `SHA256.txt`。发布脚本拒绝早于当前主程序源码的旧可执行文件。

## 许可证与来源

项目采用 [MIT](LICENSE) 许可证。抖音解析流程参考 [parse-video-py](https://github.com/wujunwei928/parse-video-py) 的公开详情接口和分享页面备用流程，参考修订为 `b9f135f043a08067ace7f3798810ed91da5042bc`；备用解析器为 [yt-dlp](https://github.com/yt-dlp/yt-dlp) 2026.11.23。

完整声明和原文见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与 [licenses/](licenses/)。请仅保存拥有权利或获得授权的视频，尊重原作者署名及适用规则。
