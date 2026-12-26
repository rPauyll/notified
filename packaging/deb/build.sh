#!/usr/bin/env bash
# packaging/deb/build.sh <program> <amd64|arm64> <version> <out.deb>
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(mktemp -d); trap 'rm -rf "$root"' EXIT; chmod 755 "$root"
install -Dm755 "$1" "$root/usr/bin/notified"
install -Dm644 "$here/notified.service" "$root/lib/systemd/system/notified.service"
install -Dm755 "$here/postinst" "$root/DEBIAN/postinst"
install -Dm755 "$here/prerm" "$root/DEBIAN/prerm"
cat > "$root/DEBIAN/control" <<C
Package: notified
Version: $3
Architecture: $2
Maintainer: rpauyll <209895970+rPauyll@users.noreply.github.com>
Depends: passwd
Section: net
Priority: optional
Homepage: https://github.com/rPauyll/notified
Description: Clean notifications from your own server, with buttons that work
C
dpkg-deb --root-owner-group --build "$root" "$4"
