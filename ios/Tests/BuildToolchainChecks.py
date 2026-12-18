"""Focused build-script checks with a fake Rustup; no installs or network."""
import os
import re
from pathlib import Path
import subprocess
import tempfile


IOS = Path(__file__).resolve().parents[1]
REPO = IOS.parent
# The pinned toolchain is shared by both platforms and lives at the
# repository root, next to the shared Rust workspace.
PIN = re.search(r'channel\s*=\s*"([0-9]+\.[0-9]+\.[0-9]+)"', (REPO / "rust-toolchain.toml").read_text()).group(1)

RUSTUP = r"""#!/bin/bash
# One shim plays rustup and, through the cargo/rustc symlinks, the pinned
# compiler: Tools/rust-toolchain.sh resolves both with
# `rustup which --toolchain <pin> <tool>` and then calls those absolute paths.
set -euo pipefail
printf '%s\n' "$*" >> "$MOCK_LOG"
test "$CARGO_HOME" = "$XM_RUST_BUILD_ROOT/cargo"
test "$RUSTUP_HOME" = "$XM_RUST_BUILD_ROOT/rustup"
case "$(basename "$0")" in
  cargo)
    test "${RUSTC:-}" = "$MOCK_RUSTC"
    test "$1" = build
    shift
    profile=debug
    target=""
    destination=""
    while (($#)); do
      case "$1" in
        --target) target="$2"; shift ;;
        --target-dir) destination="$2"; shift ;;
        --release) profile=release ;;
      esac
      shift
    done
    test -n "$destination"
    target_dir="$destination"
    if [[ -n "$target" ]]; then target_dir="$target_dir/$target"; fi
    mkdir -p "$target_dir/$profile"
    printf 'mock %s\n' "${target:-host}" > "$target_dir/$profile/libxiaomei_protocol_bridge.a"
    ;;
  rustup)
    case "$1" in
      which)
        test "$2" = "--toolchain" && test "$3" = "$EXPECTED_PIN"
        if [[ "${MOCK_NO_TOOLCHAIN:-}" = 1 ]]; then exit 1; fi
        case "$4" in
          cargo) printf '%s\n' "$MOCK_CARGO" ;;
          rustc) printf '%s\n' "$MOCK_RUSTC" ;;
          *) exit 70 ;;
        esac
        ;;
      target)
        test "$2" = list && test "$3" = --installed &&
          test "$4" = --toolchain && test "$5" = "$EXPECTED_PIN"
        printf 'aarch64-apple-ios\naarch64-apple-darwin\n'
        ;;
      *) exit 70 ;;
    esac
    ;;
  *) exit 71 ;;
esac
"""

XCRUN = r"""#!/bin/bash
set -euo pipefail
test "$1" = --sdk && test "$2" = macosx
if [[ "$3" = --show-sdk-path ]]; then
  printf '/fake/macosx/sdk\n'
  exit 0
fi
test "$3" = clang
while (($#)); do
  if [[ "$1" = -o ]]; then
    printf '#!/bin/bash\nexec /bin/cat "$1"\n' > "$2"
    chmod +x "$2"
    exit 0
  fi
  shift
done
exit 71
"""


def require(result, code, text=None):
    assert result.returncode == code, result.stderr
    if text:
        assert text in result.stderr, result.stderr


def main():
    with tempfile.TemporaryDirectory(prefix="xiaomei-toolchain-checks-") as path:
        temp = Path(path)
        root = temp / "checkout"
        # Mirrors the two-platform checkout: ios/ sits beside the shared
        # Rust workspace and the pinned toolchain at the repository root.
        srcroot = root / "ios"
        (root / "rust").mkdir(parents=True)
        (srcroot / "ProtocolBridge").mkdir(parents=True)
        (srcroot / "Tools").symlink_to(IOS / "Tools", target_is_directory=True)
        (srcroot / "App").symlink_to(IOS / "App", target_is_directory=True)
        config = root / "rust-toolchain.toml"
        pin_line = f'channel = "{PIN}"'
        config.write_text(f'[toolchain]\n{pin_line} # newly pinned by upstream\n')

        toolchain = temp / "rust with spaces"
        bin_dir = toolchain / "cargo/bin"
        bin_dir.mkdir(parents=True)
        for name, stub in [("rustup", RUSTUP), ("xcrun", XCRUN)]:
            entry = bin_dir / name
            entry.write_text(stub)
            entry.chmod(0o755)
        # rustup which resolves the pinned tools to these absolute paths.
        for name in ("cargo", "rustc"):
            link = bin_dir / name
            link.symlink_to(bin_dir / "rustup")
        mock_cargo, mock_rustc = str(bin_dir / "cargo"), str(bin_dir / "rustc")
        log = temp / "rustup.log"
        derived = temp / "derived"
        derived.mkdir()
        app = temp / "XiaoeMei.app"
        app.mkdir()
        profile = temp / "synthetic.json"
        profile.write_text('{"fixture": true}\n')
        dest = app / "XiaoeMeiAuthorizedProfile.json"
        env = dict(os.environ, PATH="/usr/bin:/bin", SRCROOT=str(srcroot),
                   XM_RUST_BUILD_ROOT=str(toolchain), RUSTUP_TOOLCHAIN="ignored",
                   MOCK_LOG=str(log), EXPECTED_PIN=PIN, DERIVED_FILE_DIR=str(derived),
                   MOCK_CARGO=mock_cargo, MOCK_RUSTC=mock_rustc,
                   TARGET_BUILD_DIR=str(temp), UNLOCALIZED_RESOURCES_FOLDER_PATH=app.name,
                   XM_AUTHORIZED_PROFILE="", PLATFORM_NAME="iphoneos")

        def run(script, **override):
            log.write_text("")
            return subprocess.run(["/bin/bash", str(IOS / script)],
                                  env=env | override, capture_output=True, text=True)

        require(run("build-protocol.sh"), 0)
        assert (derived / "libxiaomei_protocol_bridge.a").read_text() == "mock aarch64-apple-ios\n"
        assert "build --locked --release -p xiaomei-protocol-bridge --target aarch64-apple-ios" in log.read_text()
        require(run("build-protocol.sh", PLATFORM_NAME="iphonesimulator", CURRENT_ARCH="arm64"), 2,
                f"rustup target add aarch64-apple-ios-sim --toolchain {PIN}")
        assert "build " not in log.read_text(), "missing target must stop before Cargo"
        require(run("build-protocol.sh", MOCK_NO_TOOLCHAIN="1"), 2, f"rustup toolchain install {PIN}")
        assert "build " not in log.read_text()

        config.write_text(f'[toolchain]\n{pin_line}\n{pin_line}\n')
        require(run("build-protocol.sh"), 2, "Expected one pinned Rust version")
        assert not log.read_text()
        config.write_text(f'[toolchain]\n{pin_line}\n')

        dest.write_text("stale fixture")
        require(run("bundle-authorized-profile.sh", MOCK_NO_TOOLCHAIN="1"), 0)
        assert not dest.exists() and not log.read_text(), "demo bundling needs no host compiler"
        dest.write_text("stale fixture")
        require(run("bundle-authorized-profile.sh", XM_AUTHORIZED_PROFILE=str(profile), MOCK_NO_TOOLCHAIN="1"),
                2, f"rustup toolchain install {PIN}")
        assert not dest.exists(), "failed validation must not leave a prior profile in the bundle"

        require(run("bundle-authorized-profile.sh", XM_AUTHORIZED_PROFILE=str(profile)), 0)
        assert dest.read_bytes() == profile.read_bytes()
        assert "build --lib --locked" in log.read_text()

    print("Toolchain checks passed: shared pin, device archive, missing-target/installation diagnostics, and fail-closed bundling.")


if __name__ == "__main__":
    main()
