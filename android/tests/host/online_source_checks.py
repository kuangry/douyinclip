#!/usr/bin/env python3
"""Compile and run real OnlineMediaSource host checks without Android or a network.

Example (PowerShell):
  python android/tests/host/online_source_checks.py --jdk 'E:\\临时工作区\\抖音视频提取\\检查结果\\android-tools\\jdk\\jdk-21.0.13.1+2'

Only the Java resources beside this script are stubs. The source under test is
android/app/src/main/java/com/douyinclip/mobile/OnlineMediaSource.java itself.
Javac output is transient inside this test directory and is removed on exit.
No APK, Android build directory, ADB, DNS, HTTP connection, or video file is used.
The single stdout line is JSON; a failed compile/check returns a nonzero status.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jdk", required=True, type=Path, help="JDK home containing bin/java and bin/javac")
    parser.add_argument("--verbose", action="store_true", help="Include every passed check name in JSON")
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    android = here.parents[1]
    source = android / "app/src/main/java/com/douyinclip/mobile/OnlineMediaSource.java"
    resources = here / "online_source_checks"
    suffix = ".exe" if sys.platform == "win32" else ""
    java = args.jdk / "bin" / ("java" + suffix)
    javac = args.jdk / "bin" / ("javac" + suffix)
    files = [source, *(resources / name for name in (
        "MediaDataSource.java", "DouyinExtractor.java", "OnlineMediaSourceChecks.java"
    ))]
    missing = [str(path) for path in [java, javac, *files] if not path.is_file()]
    if missing:
        print(json.dumps({"passed": 0, "failed": 1, "phase": "inputs", "missing": missing}, ensure_ascii=True))
        return 2
    try:
        source_hash = hashlib.sha256(source.read_bytes()).hexdigest()
        with tempfile.TemporaryDirectory(prefix=".online_source_checks_", dir=here) as temporary:
            classes = Path(temporary) / "classes"
            classes.mkdir()
            compile_result = subprocess.run(
                [str(javac), "-encoding", "UTF-8", "-sourcepath", str(resources),
                 "-d", str(classes), *(str(path) for path in files)],
                capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60,
            )
            if compile_result.returncode:
                print(json.dumps({"passed": 0, "failed": 1, "phase": "javac",
                                  "exit_code": compile_result.returncode,
                                  "diagnostic": compile_result.stdout + compile_result.stderr}, ensure_ascii=True))
                return 1
            run_result = subprocess.run(
                [str(java), "-Dfile.encoding=UTF-8", "-Xmx64m", "-cp", str(classes),
                 "com.douyinclip.mobile.OnlineMediaSourceChecks"],
                capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60,
            )
            try:
                result = json.loads(run_result.stdout)
            except (ValueError, TypeError):
                result = {"passed": 0, "failed": 1, "phase": "java-output",
                          "diagnostic": run_result.stdout}
            result["java_exit_code"] = run_result.returncode
            result["compiled_real_source"] = str(source)
            result["source_sha256"] = source_hash
            result["source_unchanged"] = hashlib.sha256(source.read_bytes()).hexdigest() == source_hash
            if not result["source_unchanged"]:
                result["failed"] = result.get("failed", 0) + 1
                result.setdefault("failures", []).append("production source changed during this run; rerun for a coherent result")
            if not args.verbose:
                result.pop("passed_checks", None)
            if run_result.stderr:
                result["stderr"] = run_result.stderr
            print(json.dumps(result, ensure_ascii=True, sort_keys=True))
            return 0 if run_result.returncode == 0 and result.get("failed") == 0 else 1
    except (OSError, subprocess.TimeoutExpired) as error:
        print(json.dumps({"passed": 0, "failed": 1, "phase": "subprocess", "diagnostic": str(error)}, ensure_ascii=True))
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
