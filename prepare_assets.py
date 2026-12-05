"""Prepare the icon and original license texts before a reproducible build."""
from importlib import metadata
from pathlib import Path
import shutil
import sys
import urllib.request

ROOT = Path(__file__).resolve().parent
LICENSES = ROOT / "licenses"
LICENSES.mkdir(exist_ok=True)
ASSETS = ROOT / "assets"
ASSETS.mkdir(exist_ok=True)

# Preserve original upstream legal text; no downloaded source is executed.
urls = {
    "parse-video-py-MIT.txt": "https://raw.githubusercontent.com/wujunwei928/parse-video-py/b9f135f043a08067ace7f3798810ed91da5042bc/LICENSE",
    "Tcl-license.terms": "https://raw.githubusercontent.com/tcltk/tcl/core-8-6-branch/license.terms",
    "Tk-license.terms": "https://raw.githubusercontent.com/tcltk/tk/core-8-6-branch/license.terms",
    "OpenSSL-LICENSE.txt": "https://raw.githubusercontent.com/openssl/openssl/openssl-3.0/LICENSE.txt",
}
for name, url in urls.items():
    target = LICENSES / name
    if not target.exists():
        request = urllib.request.Request(url, headers={"User-Agent": "DouyinClip-build/1.0"})
        with urllib.request.urlopen(request, timeout=30) as response:
            target.write_bytes(response.read())
    print("License:", name)

python_license = Path(sys.base_prefix) / "LICENSE.txt"
if not python_license.exists():
    raise SystemExit("The Python distribution must include its original LICENSE.txt")
shutil.copy2(python_license, LICENSES / "Python-LICENSE.txt")

for distribution, target_name, suffixes in (
    ("yt-dlp", "yt-dlp-LICENSE.txt", ("/LICENSE", "/LICENSE.txt")),
    ("pyinstaller", "PyInstaller-COPYING.txt", ("/COPYING.txt",)),
    ("Pillow", "Pillow-LICENSE.txt", ("/LICENSE", "/LICENSE.txt")),
):
    dist = metadata.distribution(distribution)
    choices = [file for file in (dist.files or ()) if str(file).replace("\\", "/").endswith(suffixes)]
    if not choices:
        raise SystemExit(f"Original license not found in {distribution}")
    shutil.copy2(dist.locate_file(choices[0]), LICENSES / target_name)
    print("License:", target_name)

from PIL import Image, ImageDraw
image = Image.new("RGBA", (256, 256), (0, 0, 0, 0))
draw = ImageDraw.Draw(image)
draw.rounded_rectangle((8, 8, 248, 248), radius=54, fill="#126A70")
draw.rounded_rectangle((56, 163, 200, 202), radius=12, outline="#FFFFFF", width=15)
draw.rectangle((109, 48, 147, 133), fill="#FFFFFF")
draw.polygon(((74, 117), (182, 117), (128, 169)), fill="#FFFFFF")
image.save(ASSETS / "app.ico", sizes=[(16,16), (24,24), (32,32), (48,48), (64,64), (128,128), (256,256)])
print("Icon ready")
