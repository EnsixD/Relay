#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
dest="$PWD/dist"
mkdir -p "$dest"
temp="$(mktemp -d)"
trap 'rm -rf "$temp"' EXIT
version=$(sed -n 's/^pkgver=//p' packaging/PKGBUILD)
git archive --prefix=relay/ HEAD > "$temp/relay-$version.tar"
cp packaging/PKGBUILD "$temp/"
cd "$temp"
export PKGDEST="$dest"
makepkg --force --clean
