"""Build the portable Linux archive, Arch source bundle and four release assets."""

import hashlib
import io
import os
import shutil
import subprocess
import tarfile
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent if HERE.name == "packaging" else HERE.parent / "Relay"
DIST = REPO.parent / "dist"
VERSION = "1.2.6"
RELEASE = f"Relay-{VERSION}"
LINUX_EXEC_NAMES = {"Relay", "relay-net", "relay-net-arm64", "discord-voice-zapret.sh", "build.sh"}

LINUX_FILES = [
    "Relay",
    "relay-net",
    "relay-net-arm64",
    "go.mod",
    "go.sum",
    "net.go",
    "geo.go",
    "geo_test.go",
    "routing/routing.bin",
    "routing/compile_geo.py",
    "routing/routing-sources.txt",
    "routing/Loyalsoldier-LICENSE.txt",
    "routing/pac.js",
    "meta.go",
    "meta_test.go",
    "games.go",
    "games_linux.go",
    "games_linux_test.go",
    "games_socket_test.go",
    "transparent_linux.go",
    "transparent_linux_test.go",
    "games_test.go",
    "resume.go",
    "net_test.go",
    "test_relay.py",
    "test_vps.py",
    "relay.py",
    "proxy_lease.py",
    "vps.py",
    "tray.py",
    "main.js",
    "preload.js",
    "ui.js",
    "locale.js",
    "index.html",
    "style.css",
    "appearance.css",
    "relay.svg",
    "local-hosts.txt",
    "direct-domains.json",
    "LICENSE",
    "NOTICE.md",
    "README.md",
    "packaging/PKGBUILD",
    "packaging/build.sh",
    "packaging/build_core.py",
    "packaging/relay-ai.desktop",
    "packaging/discord-voice-zapret.sh",
    "packaging/tcp_redirect.py",
]


def add_to_tar(tf: tarfile.TarFile, rel_path: str, prefix: str):
    src = REPO / rel_path
    if not src.is_file():
        raise FileNotFoundError(src)
    data = src.read_bytes()
    name = src.name
    # Normalize text/script files to Unix LF line endings
    if name not in {'relay-net', 'relay-net-arm64'} and src.suffix.lower() not in {'.png', '.ico', '.webp', '.ttf', '.bin'}:
        data = data.replace(b"\r\n", b"\n")
    info = tarfile.TarInfo(name=f"{prefix}/{rel_path}")
    info.size = len(data)
    info.mtime = int(src.stat().st_mtime)
    info.mode = 0o755 if name in LINUX_EXEC_NAMES else 0o644
    info.uid = 0
    info.gid = 0
    info.uname = "root"
    info.gname = "root"
    tf.addfile(info, io.BytesIO(data))


def verify_apk(apk):
    with zipfile.ZipFile(apk) as z:
        if z.testzip():
            raise ValueError("Invalid APK")
        for abi in ("arm64-v8a", "armeabi-v7a", "x86_64"):
            name = f"{abi}/librelaynet.so"
            if z.read(f"lib/{name}") != (REPO / "android/app/src/main/jniLibs" / name).read_bytes():
                raise ValueError(f"Stale Android core for {abi}")
        if z.read("assets/routing.bin") != (REPO / "routing/routing.bin").read_bytes():
            raise ValueError("Stale Android routing index")
        for name in ("direct-domains.json", "Go-dependencies.txt", "Go-LICENSE", "LICENSE", "NOTICE.md", "local-hosts.txt"):
            if f"assets/{name}" not in z.namelist():
                raise ValueError(f"Missing Android asset {name}")


def build(stage):
    release = stage / RELEASE
    linux = release / "Linux"
    arch = linux / "arch-pkgbuild"
    arch.mkdir(parents=True)
    apk = REPO / "android/app/build/outputs/apk/release/app-release.apk"
    exe = DIST / f"Relay-Setup-{VERSION}.exe"
    verify_apk(apk)
    if not exe.is_file() or exe.stat().st_size < 1_000_000:
        raise ValueError("Build the Windows installer before packaging")
    shutil.copy2(apk, release / f"{RELEASE}-android.apk")
    shutil.copy2(exe, release / exe.name)

    # Include only tracked documentation and icons. Never walk the working tree for binaries.
    resources = subprocess.check_output(
        ["git", "ls-files", "-z", "--", "docs", "icons", "typography"], cwd=REPO
    ).decode().strip("\0").split("\0")
    files = LINUX_FILES + resources
    if len(files) != len(set(files)):
        raise ValueError("Duplicate Linux file")
    for rel in files:
        p = REPO / rel
        if not p.is_file() or p.is_symlink() or REPO not in p.resolve().parents:
            raise ValueError(f"Invalid source {rel}")
        if p.suffix.lower() in {".pem", ".key", ".p12", ".so", ".exe", ".dll", ".apk"} or "private" in rel.lower():
            raise ValueError(f"Refusing private or platform-specific asset {rel}")
    source = arch / f"relay-{VERSION}.tar"
    with tarfile.open(linux / f"{RELEASE}-linux.tar.gz", "w:gz") as tgz, tarfile.open(source, "w") as tar:
        for rel in files:
            add_to_tar(tgz, rel, f"{RELEASE}-linux")
            if rel not in ("relay-net", "relay-net-arm64"):
                add_to_tar(tar, rel, "relay")
    checksum = hashlib.sha256(source.read_bytes()).hexdigest()
    pkg = (REPO / "packaging/PKGBUILD").read_text(encoding="utf-8")
    pkg = pkg.replace("sha256sums=('SKIP')", f"sha256sums=('{checksum}')")
    if checksum not in pkg:
        raise ValueError("Arch checksum missing")
    (arch / "PKGBUILD").write_bytes(pkg.encode())
    (release / "README.txt").write_bytes(f"""Relay {VERSION}

Keep the existing private relay://v1/ link.

Windows x64
  Run {exe.name}.

Android 9+
  Install {RELEASE}-android.apk. The package includes ARM64, ARMv7 and x86-64.

Arch Linux x86-64
  cd Linux/arch-pkgbuild
  makepkg -si

Portable Linux with the dependencies in packaging/PKGBUILD
  tar -xzf Linux/{RELEASE}-linux.tar.gz
  cd {RELEASE}-linux
  ./Relay

In Firefox, select Use system proxy settings. After disconnecting, leave Relay
in the tray and reload the tab. When the system returns to direct access,
cached HTTP and HTTPS requests to public sites go directly while Relay is open.
Telegram's explicit SOCKS proxy must be disabled inside Telegram.
On Android, global HTTP proxy mode requires ADB permission
and an empty app exclusion list. The local profile uses the Android VPN slot
for exclusions and scoped Meta routing. Relay adds no full-device default route.
""".encode())
    archive = stage / f"{RELEASE}-all-platforms.zip"
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for path in sorted(release.rglob("*")):
            if path.is_file():
                z.write(path, path.relative_to(stage).as_posix())
    with zipfile.ZipFile(archive) as z:
        if len(z.namelist()) != 6 or z.testzip():
            raise ValueError("Archive verification failed")
    return release, archive


def main():
    DIST.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=DIST, prefix=".pack-") as tmp:
        release, archive = build(Path(tmp))
        dest = DIST / release.name
        # Keep the previous set intact until packaging and integrity checks succeed.
        if dest.exists():
            if dest.is_symlink() or dest.resolve().parent != DIST.resolve():
                raise ValueError("Invalid release path")
            old = {p.relative_to(dest) for p in dest.rglob("*")}
            expected = {p.relative_to(release) for p in release.rglob("*")}
            if old - expected or any(p.is_symlink() for p in dest.rglob("*")):
                raise ValueError("Move unrelated files out of the release directory")
            dest.rename(Path(tmp) / "previous")
        try:
            release.rename(dest)
            os.replace(archive, DIST / archive.name)
        except Exception:
            if dest.exists():
                dest.rename(release)
            if (Path(tmp) / "previous").exists():
                (Path(tmp) / "previous").rename(dest)
            raise
        for p in [*sorted(dest.rglob("*")), DIST / archive.name]:
            if p.is_file():
                print(p.relative_to(DIST).as_posix(), p.stat().st_size)


if __name__ == "__main__":
    main()
