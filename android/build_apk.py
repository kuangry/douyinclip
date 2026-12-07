#!/usr/bin/env python3
"""Build a dependency-free Android APK using official SDK tools (no Gradle required).

Requires JDK 17+ and Android platform/build tools 35.0.0. Signing passwords are
read from environment variables, never from command-line arguments or the repo.
"""
from __future__ import annotations
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent
IS_WINDOWS = os.name == 'nt'


def run(command, **kwargs):
    print('>', Path(str(command[0])).name, str(command[1]) if len(command) > 1 else '', flush=True)
    subprocess.run([str(value) for value in command], check=True, **kwargs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, default=os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT'))
    parser.add_argument('--java-home', type=Path, default=os.environ.get('JAVA_HOME'))
    parser.add_argument('--android-jar', type=Path)
    parser.add_argument('--build-tools', type=Path)
    parser.add_argument('--keystore', type=Path, required=True)
    parser.add_argument('--key-alias', default='douyinclip-mobile')
    parser.add_argument('--out', type=Path, default=ROOT / 'dist' / 'DouyinClip-Android-v0.5.0-preview4.apk')
    args = parser.parse_args()
    if not args.java_home or not args.java_home.is_dir():
        parser.error('Set JAVA_HOME or --java-home to a JDK 17+ directory')
    android_jar = args.android_jar or (args.sdk / 'platforms/android-35/android.jar' if args.sdk else None)
    tools = args.build_tools or (args.sdk / 'build-tools/35.0.0' if args.sdk else None)
    if not android_jar or not android_jar.is_file() or not tools or not tools.is_dir():
        parser.error('Provide Android platform 35 and build-tools 35.0.0')
    if not args.keystore.is_file():
        parser.error('Provide an existing signing keystore (keep it outside this repository)')
    if not os.environ.get('DOUYINCLIP_STORE_PASS') or not os.environ.get('DOUYINCLIP_KEY_PASS'):
        parser.error('Set DOUYINCLIP_STORE_PASS and DOUYINCLIP_KEY_PASS')
    recorded_build = ROOT / 'build'
    if recorded_build.exists() and (recorded_build.is_symlink() or recorded_build.resolve().parent != ROOT.resolve()):
        raise ValueError('Unexpected build output path')
    temporary = tempfile.TemporaryDirectory(prefix='douyinclip-android-build-')
    build = Path(temporary.name)
    shutil.copy2(android_jar, build / 'android.jar')
    android_jar = build / 'android.jar'
    (build / 'classes').mkdir()
    (build / 'generated').mkdir()
    (build / 'dex').mkdir()
    env = dict(os.environ, JAVA_HOME=str(args.java_home))
    env['PATH'] = str(args.java_home / 'bin') + os.pathsep + env.get('PATH', '')
    aapt = tools / ('aapt2.exe' if IS_WINDOWS else 'aapt2')
    java = args.java_home / 'bin' / ('java.exe' if IS_WINDOWS else 'java')
    javac = args.java_home / 'bin' / ('javac.exe' if IS_WINDOWS else 'javac')
    zipalign = tools / ('zipalign.exe' if IS_WINDOWS else 'zipalign')
    source = ROOT / 'app/src/main'
    shutil.copytree(source / 'res', build / 'res')
    shutil.copy2(source / 'AndroidManifest.xml', build / 'AndroidManifest.xml')
    compiled = build / 'resources.zip'
    run([aapt, 'compile', '--dir', build / 'res', '-o', compiled], env=env)
    unsigned = build / 'unsigned.apk'
    run([aapt, 'link', '-o', unsigned, '-I', android_jar, '--manifest', build / 'AndroidManifest.xml',
         '--java', build / 'generated', '--min-sdk-version', '29', '--target-sdk-version', '35',
         '--auto-add-overlay', '-R', compiled], env=env)
    sources = sorted((source / 'java').rglob('*.java')) + sorted((build / 'generated').rglob('*.java'))
    response = build / 'java-sources.txt'
    response.write_text('\n'.join('"' + str(path).replace('\\', '/') + '"' for path in sources), encoding='utf-8')
    run([javac, '-J-Dfile.encoding=UTF-8', '--release', '8', '-encoding', 'UTF-8', '-classpath', android_jar,
         '-d', build / 'classes', '@' + str(response)], env=env)
    class_jar = build / 'classes.jar'
    with zipfile.ZipFile(class_jar, 'w', zipfile.ZIP_DEFLATED) as archive:
        for file in sorted((build / 'classes').rglob('*.class')):
            archive.write(file, file.relative_to(build / 'classes').as_posix())
    run([java, '-cp', tools / 'lib/d8.jar', 'com.android.tools.r8.D8', '--release', '--min-api', '29',
         '--lib', android_jar, '--output', build / 'dex', class_jar], env=env)
    with zipfile.ZipFile(unsigned, 'a', zipfile.ZIP_DEFLATED) as archive:
        for dex in sorted((build / 'dex').glob('*.dex')):
            archive.write(dex, dex.name)
    aligned = build / 'aligned.apk'
    run([zipalign, '-f', '-P', '16', '4', unsigned, aligned], env=env)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    signer = [java, '-jar', tools / 'lib/apksigner.jar']
    run([*signer, 'sign', '--ks', args.keystore, '--ks-key-alias', args.key_alias, '--ks-pass', 'env:DOUYINCLIP_STORE_PASS',
         '--key-pass', 'env:DOUYINCLIP_KEY_PASS', '--v1-signing-enabled', 'true', '--v2-signing-enabled', 'true',
         '--v3-signing-enabled', 'true', '--out', args.out, aligned], env=env)
    run([*signer, 'verify', '--verbose', '--print-certs', args.out], env=env)
    run([zipalign, '-c', '-P', '16', '4', args.out], env=env)
    digest = hashlib.sha256(args.out.read_bytes()).hexdigest()
    args.out.with_suffix('.apk.sha256').write_text(f'{digest}  {args.out.name}\n', encoding='ascii')
    record = {'apk': str(args.out), 'bytes': args.out.stat().st_size, 'sha256': digest,
              'package': 'com.douyinclip.mobile', 'version': '0.5.0-preview4', 'min_sdk': 29, 'target_sdk': 35,
              'native_libraries': [], 'signatures_verified': True, 'alignment_verified': True}
    args.out.with_suffix('.build.json').write_text(json.dumps(record, ensure_ascii=False, indent=2), encoding='utf-8')
    shutil.copytree(build, recorded_build, dirs_exist_ok=True)
    temporary.cleanup()
    print(json.dumps(record, ensure_ascii=False, indent=2), flush=True)


if __name__ == '__main__':
    main()
