#!/usr/bin/env python3
"""Build and validate the Android Installer APK signed by the shared app key."""

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

from build_versions import ROOT, build_environment

sys.path.insert(0, str(ROOT / "Packaging/new/scripts"))
from android_toolchain import java_home


def signer(apksigner, apk, environment):
    output = subprocess.check_output(
        [apksigner, "verify", "--print-certs", apk], env=environment, text=True,
    )
    certificates = re.findall(
        r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", output, re.MULTILINE,
    )
    if len(certificates) != 1:
        raise ValueError(f"Expected a single signing certificate in {apk}")
    return certificates[0]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--installer-version", help="Must match versions.json")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--reference-apk", type=Path, action="append", default=[])
    args = parser.parse_args()
    version = build_environment(ROOT)["VOYAH_INSTALLER_VERSION"]
    if args.installer_version and args.installer_version != version:
        parser.error("--installer-version must match versions.json")
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        parser.error("Set ANDROID_HOME to the Android SDK")
    tools = Path(sdk).resolve() / "build-tools/36.0.0"
    for tool in ("aapt", "apksigner"):
        if not (tools / tool).is_file():
            parser.error(f"Android build tool missing: {tools / tool}")

    jdk = java_home(os.environ.get("VOYAH_ANDROID_JAVA_HOME"))
    build_env = {
        **os.environ,
        "ANDROID_HOME": str(Path(sdk).resolve()),
        "JAVA_HOME": str(jdk),
        "PATH": str(jdk / "bin") + os.pathsep + os.environ.get("PATH", ""),
        "VOYAH_INSTALLER_VERSION": version,
    }
    project = ROOT / "Installer/android"
    references = [signer(tools / "apksigner", apk, build_env) for apk in args.reference_apk]
    if len(set(references)) > 1:
        raise ValueError("Native and RestoreMode APK certificates do not match")
    subprocess.run(
        [project / "gradlew", "--no-daemon", "assembleRelease"],
        cwd=project,
        check=True,
        env=build_env,
    )
    apk = project / "build/outputs/apk/release/VoyahTuneInstaller-release.apk"
    certificate = signer(tools / "apksigner", apk, build_env)
    if any(reference != certificate for reference in references):
        raise ValueError("Android Installer is signed with a different key from the payload")
    badging = subprocess.check_output([tools / "aapt", "dump", "badging", apk], env=build_env, text=True)
    if not re.search(
        rf"^package: name='ru\.voyahtune\.installer' versionCode='\d+' versionName='{re.escape(version)}'",
        badging, re.MULTILINE,
    ) or "application-debuggable" in badging.splitlines():
        raise ValueError("Unexpected Android Installer package, version, or build type")

    output = args.output.resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".android-installer-", dir=output.parent) as temp:
        staged = Path(temp) / output.name
        shutil.copy2(apk, staged)
        staged.replace(output)
    print(f"Android Installer {version}: {output} (certificate SHA-256 {certificate})")


if __name__ == "__main__":
    main()
