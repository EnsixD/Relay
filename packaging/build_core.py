"""Cross-compile the same Go module for all Relay clients with no external linker."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]
ABIS = {"arm64-v8a": "arm64", "armeabi-v7a": "arm", "x86_64": "amd64"}


def build(targets, go):
    built = {}
    def compile_core(system, arch, path):
        out = ROOT / path
        out.parent.mkdir(parents=True, exist_ok=True)
        env = dict(os.environ, CGO_ENABLED="0", GOOS=system, GOARCH=arch)
        if arch == "arm":
            env["GOARM"] = "7"
        key = (system, arch)
        if key in built:
            shutil.copy2(built[key], out)
        else:
            # Go already aligns ARM binaries at 64 KiB. Match Android's 16 KiB
            # page support on x86_64 without changing the Windows PE layout.
            flags = "-s -w -R 16384" if key == ("linux", "amd64") else "-s -w"
            subprocess.run([go, "build", "-mod=readonly", "-trimpath", "-buildvcs=false",
                            "-ldflags=" + flags, "-o", str(out), "."], cwd=ROOT, env=env, check=True)
            built[key] = out
        print(f"{path}  {out.stat().st_size:,} bytes", flush=True)

    if "windows" in targets:
        compile_core("windows", "amd64", "windows/publish/relay-net.exe")
    if "linux" in targets:
        compile_core("linux", "amd64", "relay-net")
        compile_core("linux", "arm64", "relay-net-arm64")
    if "android" in targets:
        for abi, arch in ABIS.items():
            compile_core("linux", arch, f"android/app/src/main/jniLibs/{abi}/librelaynet.so")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--go", default="go")
    parser.add_argument("--target", action="append", choices=["windows", "linux", "android"])
    args = parser.parse_args()
    build(args.target or ("windows", "linux", "android"), args.go)
