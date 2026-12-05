# Third-party notices

## parse-video-py

The primary parsing flow was informed by the Douyin parser in
wujunwei928/parse-video-py (MIT), especially its public slidesinfo endpoint
and embedded share-page JSON fallback. The local desktop interface and
standard-library implementation in this project are newly written.

Project: https://github.com/wujunwei928/parse-video-py
Referenced revision: b9f135f043a08067ace7f3798810ed91da5042bc
License: licenses/parse-video-py-MIT.txt

## yt-dlp

The optional fallback imports the base PyPI yt-dlp wheel, version 2026.11.23.
It is used via YoutubeDL.extract_info(download=False). The official prebuilt
yt-dlp executable is NOT redistributed. No optional mutagen/curl-cffi/media
postprocessing dependency or FFmpeg binary is included by this project.

Project: https://github.com/yt-dlp/yt-dlp
License: Unlicense; licenses/yt-dlp-LICENSE.txt

## Desktop runtime and build tools

The Windows executable bundles CPython 3.12 and its Tcl/Tk runtime. Original
license documents are included in licenses/. Python standard-library components
may carry additional notices in the Python license document, including bundled
cryptographic components. OpenSSL, Tcl and Tk license documents are included.

PyInstaller 6.22.3 is a build tool. Its bootloader is covered by the PyInstaller
license with the bootloader exception; the generated application is not thereby
required to use the GPL. See licenses/PyInstaller-COPYING.txt.

Pillow 13.0.0 is used only to generate the icon and inspect the source interface;
PIL is explicitly excluded from the executable. Other build-only dependencies
are not intentionally packaged as runtime libraries.

Project links:
- https://www.python.org/
- https://www.tcl.tk/
- https://github.com/openssl/openssl
- https://github.com/pyinstaller/pyinstaller
- https://github.com/python-pillow/Pillow

The generated release includes the applicable notices; retain them when
redistributing the application.
