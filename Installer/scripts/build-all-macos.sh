#!/bin/bash
# Rebuild selected desktop tools using macOS and the prepared Colima builders.
set -euo pipefail

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
cd "$ROOT"

CHECK=0
CATALOG_URL=''
PAYLOAD=''
OUTPUT=''
MAC=0
WINDOWS=0
WINDOWS_ARCH=''
LINUX_BUILD=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --help|-h)
      echo 'Usage: ./Installer/scripts/build-all-macos.sh [--catalog-url HTTPS_URL] [--payload DIRECTORY] [--output Releases/build/DIRECTORY] [--mac] [--windows] [--windows-arch x64|x86|arm64] [--linux]'
      echo 'Default: macOS Universal + Windows x64/x86/ARM64, GUI with ADB; optional offline payload.'
      echo '--windows builds all three architectures; --windows-arch selects one. Linux requires --linux.'
      echo 'Use ./make_release.sh VERSION --minimum-installer-version INSTALLER_MIN_VERSION --minimum-ota-version OTA_BASE_VERSION --installers for the complete release.'
      echo '--check: check the prepared build environment without building.'
      exit 0
      ;;
    --pi|--od)
      echo 'Only the unified runtime is supported; omit --pi/--od.' >&2
      exit 2
      ;;
    --catalog-url)
      [[ $# -ge 2 ]] || { echo 'Missing --catalog-url value' >&2; exit 2; }
      CATALOG_URL=$2
      shift 2
      ;;
    --check)
      CHECK=1
      shift
      ;;
    --mac)
      MAC=1
      shift
      ;;
    --windows)
      WINDOWS=1
      shift
      ;;
    --linux)
      LINUX_BUILD=1
      shift
      ;;
    --windows-arch)
      [[ $# -ge 2 ]] || { echo 'Missing --windows-arch value' >&2; exit 2; }
      [[ $2 == x64 || $2 == x86 || $2 == arm64 ]] || { echo 'Windows architecture must be x64, x86 or arm64' >&2; exit 2; }
      WINDOWS_ARCH=$2
      WINDOWS=1
      shift 2
      ;;
    --payload|--output)
      [[ $# -ge 2 ]] || { echo "Missing value for $1" >&2; exit 2; }
      if [[ $1 == --payload ]]; then
        PAYLOAD=$2
      else
        OUTPUT=$2
      fi
      shift 2
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

CATALOG_ARGS=()
if [[ -n "$CATALOG_URL" ]]; then
  CATALOG_ARGS+=(--catalog-url "$CATALOG_URL")
fi
if [[ $MAC == 0 && $WINDOWS == 0 && $LINUX_BUILD == 0 ]]; then
  MAC=1
  WINDOWS=1
fi
WINDOWS_ARCHITECTURES=(x64 x86 arm64)
if [[ -n "$WINDOWS_ARCH" ]]; then
  WINDOWS_ARCHITECTURES=("$WINDOWS_ARCH")
fi
WINDOWS_TARGETS=()
for architecture in "${WINDOWS_ARCHITECTURES[@]}"; do
  case "$architecture" in
    x64) WINDOWS_TARGETS+=(x86_64-pc-windows-msvc) ;;
    x86) WINDOWS_TARGETS+=(i686-pc-windows-msvc) ;;
    arm64) WINDOWS_TARGETS+=(aarch64-pc-windows-msvc) ;;
  esac
done

TOOLCHAIN=$(python3 -c 'import tomllib; print(tomllib.load(open("Installer/rust-toolchain.toml","rb"))["toolchain"]["channel"])')
REMOTE=0
if [[ $WINDOWS == 1 || $LINUX_BUILD == 1 ]]; then
  REMOTE=1
fi
if [[ $CHECK != 1 ]]; then
  PACKAGE_VERSION=$(python3 -c 'import json; print(json.load(open("versions.json"))["installer"])')
  if [[ -n "$PAYLOAD" ]]; then
    PAYLOAD=$(python3 -c 'from pathlib import Path; import sys; print(Path(sys.argv[1]).resolve())' "$PAYLOAD")
  fi
  DEFAULT_OUTPUT="$ROOT/Releases/build/installers-$PACKAGE_VERSION"
  if [[ -n "$WINDOWS_ARCH" ]]; then
    DEFAULT_OUTPUT="$DEFAULT_OUTPUT-windows-$WINDOWS_ARCH"
  fi
  OUTPUT=${OUTPUT:-"$DEFAULT_OUTPUT"}
  OUTPUT=$(python3 - "$OUTPUT" "$ROOT/Releases" <<'PYLOAD'
import sys
from pathlib import Path

output = Path(sys.argv[1]).resolve()
releases = Path(sys.argv[2]).resolve()
assert output.is_relative_to(releases) and len(output.relative_to(releases).parts) >= 2, (
    'Output must be a release subdirectory inside Releases/build or Releases/dist'
)
print(output)
PYLOAD
)
fi

[[ $(uname -s) == Darwin ]] || { echo 'This script requires macOS' >&2; exit 1; }
TOOLS=(node npm python3)
if [[ $REMOTE == 1 ]]; then
  TOOLS+=(docker colima rsync)
fi
if [[ $MAC == 1 ]]; then
  TOOLS+=(xcrun lipo)
fi
for tool in "${TOOLS[@]}"; do
  command -v "$tool" >/dev/null || { echo "Missing command: $tool" >&2; exit 1; }
done
python3 -c 'import sys; assert sys.version_info >= (3,12), "Python 3.12+ required"'
if [[ $MAC == 1 ]]; then
  xcrun --find clang >/dev/null
fi

export COLIMA_HOME="$ROOT/Releases/cache/colima"
DOCKER=(docker --host "unix://$COLIMA_HOME/v/docker.sock")
mkdir -p "$ROOT/Releases/build" "$ROOT/Releases/cache"
LOCK="$ROOT/Releases/build/.installer-all.lock"
mkdir "$LOCK" || { echo "Another build is running, or a stale lock exists: $LOCK" >&2; exit 1; }
LOGS=$(mktemp -d "$ROOT/Releases/cache/installer-all-XXXXXX")
STAGE=''
STARTED_VM=0
STARTED_CONTAINERS=()
COMPLETED=0

cleanup() {
  result=$?
  if [[ $result == 0 && $COMPLETED != 1 ]]; then
    result=1
  fi
  trap - EXIT
  if [[ ${#STARTED_CONTAINERS[@]} -gt 0 ]]; then
    "${DOCKER[@]}" stop "${STARTED_CONTAINERS[@]}" >>"$LOGS/cleanup.log" 2>&1 || true
  fi
  if [[ $STARTED_VM == 1 ]]; then
    colima stop v >>"$LOGS/cleanup.log" 2>&1 || true
  fi
  [[ -z "$STAGE" ]] || rm -rf "$STAGE"
  rmdir "$LOCK"
  if [[ $result != 0 ]]; then
    echo "Build failed. Logs: $LOGS" >&2
  fi
  exit "$result"
}

trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
echo "Logs: $LOGS"
if [[ $REMOTE == 1 ]]; then
  # Colima falls back to its default home if COLIMA_HOME does not exist.
  mkdir -p "$COLIMA_HOME"
  if ! "${DOCKER[@]}" info >"$LOGS/docker.log" 2>&1; then
    if [[ ! -f "$COLIMA_HOME/v/colima.yaml" ]]; then
      echo "Missing prepared Colima profile v in $COLIMA_HOME. See Installer/BUILDING.md for setup." >&2
      exit 1
    fi
    echo 'Starting Colima profile v…'
    colima start v --activate=false >"$LOGS/colima.log" 2>&1
    STARTED_VM=1
    if ! "${DOCKER[@]}" info >"$LOGS/docker.log" 2>&1; then
      cat "$LOGS/docker.log" >&2
      echo "Docker is unavailable at unix://$COLIMA_HOME/v/docker.sock after starting Colima." >&2
      exit 1
    fi
  fi

  PAIRS=()
  if [[ $WINDOWS == 1 ]]; then
    PAIRS+=('vti-windows:windows')
  fi
  if [[ $LINUX_BUILD == 1 ]]; then
    PAIRS+=('vti-linux-amd64:linux-amd64')
  fi
  for pair in "${PAIRS[@]}"; do
    container=${pair%%:*}
    host_directory="$ROOT/Releases/build/hosts/${pair#*:}"
    if ! "${DOCKER[@]}" container inspect "$container" >"$LOGS/$container.json" 2>"$LOGS/$container-inspect.log"; then
      cat "$LOGS/$container-inspect.log" >&2
      echo "Cannot inspect prepared container $container. See Installer/BUILDING.md for setup." >&2
      exit 1
    fi
    python3 - "$LOGS/$container.json" "$host_directory" <<'PY'
import json
import sys
from pathlib import Path

container = json.loads(Path(sys.argv[1]).read_text())[0]
host_directory = Path(sys.argv[2]).resolve()
assert any(
    mount['Destination'] == '/work'
    and mount['Type'] == 'bind'
    and mount['RW']
    and Path(mount['Source']).resolve() == host_directory
    for mount in container['Mounts']
), f"Wrong /work mount in {container['Name']}; refusing to build in another checkout"
PY
    if [[ $("${DOCKER[@]}" container inspect -f '{{.State.Running}}' "$container") != true ]]; then
      "${DOCKER[@]}" start "$container" >/dev/null
      STARTED_CONTAINERS+=("$container")
    fi
  done

  if [[ $WINDOWS == 1 ]]; then
    "${DOCKER[@]}" exec vti-windows sh -c 'command -v cargo-xwin && command -v 7z' >"$LOGS/windows-environment.log"
    if [[ $CHECK != 1 ]]; then
      "${DOCKER[@]}" exec vti-windows rustup target add --toolchain "$TOOLCHAIN" "${WINDOWS_TARGETS[@]}" >>"$LOGS/windows-environment.log" 2>&1
    fi
    "${DOCKER[@]}" exec vti-windows rustup target list --toolchain "$TOOLCHAIN" --installed >"$LOGS/windows-targets.log"
    for target in "${WINDOWS_TARGETS[@]}"; do
      if ! grep -Fx "$target" "$LOGS/windows-targets.log" >/dev/null; then
        echo "Missing Windows Rust target $target for toolchain $TOOLCHAIN. See Installer/BUILDING.md for setup." >&2
        exit 1
      fi
    done
  fi
  if [[ $LINUX_BUILD == 1 ]]; then
    "${DOCKER[@]}" exec vti-linux-amd64 sh -c \
      'test "$(uname -m)" = x86_64 && command -v node && command -v cargo && command -v patchelf && command -v strip' \
      >"$LOGS/linux-environment.log"
  fi
fi

if [[ -d "$ROOT/Releases/cache/cargo" && -z ${CARGO_HOME:-} ]]; then
  export CARGO_HOME="$ROOT/Releases/cache/cargo"
  export RUSTUP_HOME="$ROOT/Releases/cache/rustup"
  export PATH="$CARGO_HOME/bin:$PATH"
fi
if [[ $MAC == 1 ]]; then
  rustup target list --toolchain "$TOOLCHAIN" --installed >"$LOGS/macos-targets.log"
  grep -Fx aarch64-apple-darwin "$LOGS/macos-targets.log" >/dev/null
  grep -Fx x86_64-apple-darwin "$LOGS/macos-targets.log" >/dev/null
fi

PINNED_DEPLOYER="$ROOT/Releases/cache/linuxdeploy-x86_64-new.AppImage"
PINNED_DEPLOYER_SHA256='36afdc02a991409fc418c110ecc23b1d0e89b792b437551d64a165c585efb0a1'
PINNED_DEPLOYER_OFFSET=944632
if [[ $LINUX_BUILD == 1 && ( $(uname -m) == arm64 || -f "$PINNED_DEPLOYER" ) ]]; then
  python3 - "$PINNED_DEPLOYER" "$PINNED_DEPLOYER_SHA256" <<'PY'
import hashlib
import sys
from pathlib import Path

deployer = Path(sys.argv[1])
if not deployer.is_file():
    raise SystemExit(f"Missing verified Rosetta deployer: {deployer}. See Installer/BUILDING.md.")
expected_sha256 = sys.argv[2]
if hashlib.sha256(deployer.read_bytes()).hexdigest() != expected_sha256:
    raise SystemExit(f"Wrong deployer checksum: {deployer}. See Installer/BUILDING.md.")
PY
fi
if [[ $CHECK == 1 ]]; then
  COMPLETED=1
  echo 'Environment checks passed. No tools rebuilt.'
  exit 0
fi

VERSION=$(python3 -c 'import tomllib; print(tomllib.load(open("Installer/Cargo.toml","rb"))["workspace"]["package"]["version"])')
STAGE=$(mktemp -d "$ROOT/Releases/build/.installer-tools-XXXXXX")

# Snapshot both container sources before any host build mutates generated resources.
if [[ $REMOTE == 1 ]]; then
  for pair in "${PAIRS[@]}"; do
    host=${pair#*:}
    rsync -a --delete --exclude target --exclude node_modules --exclude resources \
      --exclude binaries --exclude dist --exclude gen \
      --exclude /android/build --exclude /android/.gradle --exclude /android/.kotlin \
      --exclude /android/local.properties --exclude '*.jks' --exclude '*.keystore' \
      --exclude /android/.android --exclude '*.pem' --exclude '*.p12' --exclude '*.pkcs12' \
      --exclude '/android/*.apk' \
      Installer/ "Releases/build/hosts/$host/Installer/"
    mkdir -p "Releases/build/hosts/$host/Packaging"
    rsync -a --delete Packaging/ "Releases/build/hosts/$host/Packaging/"
    cp versions.json "Releases/build/hosts/$host/versions.json"
    if [[ -n "$PAYLOAD" ]]; then
      mkdir -p "Releases/build/hosts/$host/Releases/build/embedded-payload"
      rsync -a --delete "$PAYLOAD/" "Releases/build/hosts/$host/Releases/build/embedded-payload/"
    fi
  done
fi
if [[ $LINUX_BUILD == 1 && -f "$PINNED_DEPLOYER" ]]; then
  mkdir -p Releases/build/hosts/linux-amd64/Releases/cache
  cp "$PINNED_DEPLOYER" Releases/build/hosts/linux-amd64/Releases/cache/linuxdeploy-pinned.AppImage
fi

PAYLOAD_ARGS=()
REMOTE_PAYLOAD_ARGS=()
if [[ -n "$PAYLOAD" ]]; then
  PAYLOAD_ARGS=(--payload "$PAYLOAD")
  REMOTE_PAYLOAD_ARGS=(--payload /work/Releases/build/embedded-payload)
fi
if [[ $MAC == 1 ]]; then
  echo "macOS Universal tooling ${VERSION}…"
  CARGO_TARGET_DIR="$ROOT/Installer/target" node Installer/scripts/build.mjs \
    ${CATALOG_ARGS[@]+"${CATALOG_ARGS[@]}"} --bundles app ${PAYLOAD_ARGS[@]+"${PAYLOAD_ARGS[@]}"} \
    >"$LOGS/macos.log" 2>&1
  MAC_APP="$ROOT/Installer/target/universal-apple-darwin/release/bundle/macos/VoyahTune Installer.app"
  COPYFILE_DISABLE=1 tar -czf "$STAGE/macos-universal.tar.gz" -C "$(dirname "$MAC_APP")" "$(basename "$MAC_APP")"
fi

# Build the common web frontend natively. In emulated x64 containers esbuild can
# fail inside the Go garbage collector; only Rust and packaging run there.
if [[ $REMOTE == 1 ]]; then
  if [[ $MAC != 1 ]]; then
    (
      cd Installer/desktop
      npm ci --cache "$ROOT/Releases/cache/npm"
      npm run build
    ) >"$LOGS/frontend.log" 2>&1
  fi
  for pair in "${PAIRS[@]}"; do
    host=${pair#*:}
    mkdir -p "Releases/build/hosts/$host/Releases/build/frontend"
    rsync -a --delete Installer/desktop/dist/ "Releases/build/hosts/$host/Releases/build/frontend/"
  done
fi

if [[ $WINDOWS == 1 ]]; then
  for index in "${!WINDOWS_ARCHITECTURES[@]}"; do
    architecture=${WINDOWS_ARCHITECTURES[$index]}
    target=${WINDOWS_TARGETS[$index]}
    echo "Windows $architecture tooling…"
    "${DOCKER[@]}" exec -w /work vti-windows node Installer/scripts/build.mjs \
      ${CATALOG_ARGS[@]+"${CATALOG_ARGS[@]}"} --frontend-dist /work/Releases/build/frontend \
      --target "$target" ${REMOTE_PAYLOAD_ARGS[@]+"${REMOTE_PAYLOAD_ARGS[@]}"} \
      >"$LOGS/windows-$architecture.log" 2>&1
    windows_release="$ROOT/Releases/build/hosts/windows/Installer/target/$target/release"
    installer="VoyahTune Installer_${PACKAGE_VERSION}_${architecture}-setup.exe"
    cp "$windows_release/bundle/nsis/$installer" "$STAGE/windows-$architecture.exe"
    "${DOCKER[@]}" exec vti-windows 7z t "/work/Installer/target/$target/release/bundle/nsis/$installer" \
      >"$LOGS/windows-$architecture-verify.log" 2>&1
  done
fi

if [[ $LINUX_BUILD == 1 ]]; then
  echo 'Linux x64 tooling…'
  "${DOCKER[@]}" exec -w /work vti-linux-amd64 node Installer/scripts/build.mjs \
    ${CATALOG_ARGS[@]+"${CATALOG_ARGS[@]}"} --frontend-dist /work/Releases/build/frontend \
    --no-bundle ${REMOTE_PAYLOAD_ARGS[@]+"${REMOTE_PAYLOAD_ARGS[@]}"} >"$LOGS/linux.log" 2>&1
  "${DOCKER[@]}" exec -i -w /work vti-linux-amd64 bash -s -- \
    "$PINNED_DEPLOYER_SHA256" "$PINNED_DEPLOYER_OFFSET" >"$LOGS/linux-package.log" 2>&1 <<'LINUX'
set -euo pipefail

deployer_sha256=$1
deployer_offset=$2
deployer=/work/Releases/cache/linuxdeploy-pinned.AppImage

mkdir -p /opt/target/release
cp Installer/target/release/voyahtune-desktop /opt/target/release/
rm -rf '/opt/target/release/bundle/appimage/VoyahTune Installer.AppDir' \
  /opt/target/release/bundle/appimage_deb
cd Installer/desktop
if ! CARGO_TARGET_DIR=/opt/target npm run tauri -- bundle --bundles appimage \
    --config src-tauri/tauri.release.conf.json >/tmp/vti-all-bundle.log 2>&1; then
  cat /tmp/vti-all-bundle.log
  grep -q 'failed to run linuxdeploy' /tmp/vti-all-bundle.log
  # Known Rosetta/static PIE output-plugin failure. Only use the verified deployer.
  printf '%s  %s\n' "$deployer_sha256" "$deployer" | sha256sum -c -
  # The AppImage runtime is also static PIE, so extract the pinned SquashFS directly.
  rm -rf /opt/vti-linuxdeploy-pinned
  unsquashfs -o "$deployer_offset" -d /opt/vti-linuxdeploy-pinned "$deployer"
  # The pinned static helper binaries can fail under x64 emulation as well.
  # Use the prepared container's dynamically linked tools; keep failures fatal.
  for helper in patchelf strip; do
    test -x "/usr/bin/$helper"
    ln -sf "/usr/bin/$helper" "/opt/vti-linuxdeploy-pinned/usr/bin/$helper"
  done
  cat >/root/.cache/tauri/linuxdeploy-x86_64.AppImage <<'DEPLOYER'
#!/bin/sh
if [ "${1:-}" = --appimage-extract-and-run ]; then
  shift
fi
export PATH="/root/.cache/tauri:$PATH"
exec /opt/vti-linuxdeploy-pinned/AppRun "$@"
DEPLOYER
  chmod +x /root/.cache/tauri/linuxdeploy-x86_64.AppImage
  mv /root/.cache/tauri/linuxdeploy-plugin-appimage.AppImage /opt/linuxdeploy-plugin-appimage.saved
  /root/.cache/tauri/linuxdeploy-x86_64.AppImage --appimage-extract-and-run \
    --appdir '/opt/target/release/bundle/appimage/VoyahTune Installer.AppDir' --plugin gtk --plugin gstreamer
else
  cat /tmp/vti-all-bundle.log
fi

cd /work
python3 Installer/scripts/package-linux.py \
  --appdir '/opt/target/release/bundle/appimage/VoyahTune Installer.AppDir' \
  --output /work/Releases/dist/linux-all-x64.run
/work/Installer/target/release/installer-build verify-host /work/Installer/desktop/src-tauri/resources/bundle
LINUX
  cp Releases/build/hosts/linux-amd64/Releases/dist/linux-all-x64.run "$STAGE/linux-x64.run"
  chmod +x "$STAGE/linux-x64.run"
fi

python3 - "$STAGE" "$OUTPUT" "$PAYLOAD" "$VERSION" "$CATALOG_URL" <<'PY'
import hashlib
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path('Installer/scripts').resolve()))
from release import payload_identity, payload_metadata, publish_outputs


def sha256(path):
    digest = hashlib.sha256()
    with path.open('rb') as source:
        for block in iter(lambda: source.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


stage, destination = map(Path, sys.argv[1:3])
payload = Path(sys.argv[3]) if sys.argv[3] else None
metadata = payload_metadata(payload) if payload else None
platforms = {}
for name, filename in [
    ('macos', 'macos-universal.tar.gz'),
    ('windows-x64', 'windows-x64.exe'),
    ('windows-x86', 'windows-x86.exe'),
    ('windows-arm64', 'windows-arm64.exe'),
    ('linux', 'linux-x64.run'),
]:
    artifact = stage / filename
    if not artifact.is_file():
        continue
    entry = {
        'file': filename,
        'sha256': sha256(artifact),
        'bytes': artifact.stat().st_size,
    }
    if name.startswith('windows-'):
        entry['architecture'] = name.removeprefix('windows-')
    platforms[name] = entry

info = {
    'catalogUrl': sys.argv[5] or None,
    'installerVersion': sys.argv[4],
    'engineVersion': sys.argv[4],
    'releaseVersion': metadata['releaseVersion'] if metadata else None,
    'payloadSha256': payload_identity(payload) if payload else None,
    'embeddedPayload': payload is not None,
    'platforms': platforms,
}
(stage / 'build-info.json').write_text(json.dumps(info, ensure_ascii=False, indent=2) + '\n')
publish_outputs([(stage, destination)])
print(f'Ready: {destination}')
PY
STAGE=''
COMPLETED=1
