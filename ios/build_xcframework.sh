#!/bin/bash
# vcat-d-ios (Video Codec Acid Test: iOS Decode)
#
# SPDX-FileCopyrightText: Copyright (C) 2020-2026 vcat-d-ios authors and RoncaTech
# SPDX-License-Identifier: GPL-3.0-or-later
#
# This file is part of vcat-d-ios.
#
# vcat-d-ios is free software: you can redistribute it and/or modify it
# under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# vcat-d-ios is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with vcat-d-ios. If not, see <https://www.gnu.org/licenses/gpl-3.0.html>.
#
# For proprietary/commercial use cases, a written GPL-3.0 waiver or
# a separate commercial license is required from RoncaTech LLC.
#
# All vcat artwork is owned exclusively by RoncaTech LLC. Use of vcat logos
# and artwork is permitted for the purpose of discussing, documenting,
# or promoting vcat-d-ios itself. Any other use requires prior written permission
# from RoncaTech LLC.
#
# Contact: legal@roncatech.com

#
# Builds the iOS output of this plugin: build/dist/<artifact>.xcframework -- one dynamic library
# (a device and a simulator build of the same framework), self-describing, ready to drop into
# vcat-d-ios's decoder-plugins/ folder. The Android output is built by Gradle (`./gradlew dist`)
# and ignores this directory; this script ignores app/ and needs no Android SDK or NDK.
#
# Everything plugin-specific comes from ../plugin.json, the same file Gradle reads for the pinned
# dav1d ref. Per platform slice (iphoneos, iphonesimulator; arm64):
#   1. build dav1d at the pinned ref as a static library (meson + ninja)
#   2. compile native/vcat_plugin_dav1d.c against a header generated from plugin.json, which
#      carries the plugin identity and the manifest JSON (embedded in __TEXT,__vcat_manifest)
#   3. link shim + libdav1d.a into the framework's dynamic library, exporting only
#      _vcat_plugin_entry -- dav1d stays private to this library, and every plugin has its own
#      symbol namespace anyway, so plugins can never collide
#   4. verify the export and the embedded manifest
# then wrap both slices in an XCFramework.
#
# Host prerequisites: Xcode (xcode-select pointing at it), meson, ninja (`brew install meson ninja`).
#
# Overrides:
#   DAV1D_REF=<ref> / DAV1D_REMOTE=<url>   build a different dav1d than plugin.json pins
#   DAV1D_SRC=<path>                       build from a local dav1d checkout
#   VCAT_PLUGIN_API_DIR=<dir>              where vcat_decoder_plugin.h lives
#                                          (default: ../vcat-d-ios/plugin-api next to this repo)
#   IPHONEOS_DEPLOYMENT_TARGET=<ver>       minimum iOS version (default 17.0)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PLUGIN_JSON="$ROOT/plugin.json"

json() { plutil -extract "$1" raw -o - "$PLUGIN_JSON"; }

PLUGIN_ID="$(json id)"
PLUGIN_VERSION="$(json version)"
PLUGIN_MIME="$(json mimeType)"
NAME_PREFIX="$(json decoderNamePrefix)"
ARTIFACT="$(json artifact)"
LICENSE_TEXT="$(json license)"
DAV1D_REF="${DAV1D_REF:-$(json source.ref)}"
DAV1D_REMOTE="${DAV1D_REMOTE:-$(json source.remote)}"

# Framework name from the id: "vcat.dav2d.st-arm" -> "vcatd_dav2d_st_arm". Unique per plugin, so
# two plugins never share a framework (or bundle id) inside the app.
case "$PLUGIN_ID" in
    vcat.*) ;;
    *) echo "build_xcframework.sh: plugin id '$PLUGIN_ID' must start with 'vcat.'" >&2; exit 1 ;;
esac
FW_NAME="vcatd_$(printf '%s' "${PLUGIN_ID#vcat.}" | tr '.-' '__')"
BUNDLE_ID="com.roncatech.$PLUGIN_ID"

API_DIR="${VCAT_PLUGIN_API_DIR:-$ROOT/../vcat-d-ios/plugin-api}"
API_HEADER="$API_DIR/vcat_decoder_plugin.h"
[ -f "$API_HEADER" ] || { echo "build_xcframework.sh: $API_HEADER not found (set VCAT_PLUGIN_API_DIR)" >&2; exit 1; }
API_VERSION="$(sed -n 's/^#define VCAT_PLUGIN_API_VERSION \([0-9]*\)u.*/\1/p' "$API_HEADER")"

command -v meson >/dev/null 2>&1 || { echo "build_xcframework.sh: meson not found -- brew install meson ninja" >&2; exit 1; }
command -v ninja >/dev/null 2>&1 || { echo "build_xcframework.sh: ninja not found -- brew install meson ninja" >&2; exit 1; }

WORK="$ROOT/build/ios"
DIST="$ROOT/build/dist"
SRC_DIR="$WORK/dav1d-src"
GEN_DIR="$WORK/generated"
DEPLOYMENT_TARGET="${IPHONEOS_DEPLOYMENT_TARGET:-17.0}"
mkdir -p "$WORK" "$DIST" "$GEN_DIR"

echo "== $PLUGIN_ID $PLUGIN_VERSION  framework=$FW_NAME  dav1d=$DAV1D_REF  api=v$API_VERSION"

# --- dav1d source at the pinned ref ------------------------------------------------------------
if [ -n "${DAV1D_SRC:-}" ]; then
    rm -rf "$SRC_DIR"
    cp -R "$DAV1D_SRC" "$SRC_DIR"
elif [ ! -d "$SRC_DIR/.git" ]; then
    git clone --depth 1 --branch "$DAV1D_REF" "$DAV1D_REMOTE" "$SRC_DIR"
else
    # A shallow fetch of a tag populates FETCH_HEAD but not the tag itself; check that out.
    git -C "$SRC_DIR" fetch --depth 1 --force origin "$DAV1D_REF"
    git -C "$SRC_DIR" checkout -f --detach FETCH_HEAD
fi

# --- manifest + identity header, generated from plugin.json ------------------------------------
LINKER_FLAGS_JSON="$(plutil -extract linkerFlags json -o - "$PLUGIN_JSON")"
MANIFEST="$GEN_DIR/vcat-plugin.json"
cat > "$MANIFEST" <<EOF
{
  "id": "$PLUGIN_ID",
  "version": "$PLUGIN_VERSION",
  "mimeType": "$PLUGIN_MIME",
  "apiVersion": $API_VERSION,
  "framework": "$FW_NAME",
  "bundleIdentifier": "$BUNDLE_ID",
  "decoderNamePrefix": "$NAME_PREFIX",
  "decoderSource": "dav1d $DAV1D_REF",
  "linkerFlags": $LINKER_FLAGS_JSON,
  "license": "$LICENSE_TEXT"
}
EOF
plutil -extract id raw -o /dev/null "$MANIFEST" \
    || { echo "build_xcframework.sh: generated manifest is not valid JSON" >&2; exit 1; }

{
    echo "/* Generated by ios/build_xcframework.sh from plugin.json -- do not edit. */"
    echo "#pragma once"
    echo "#define VCAT_PLUGIN_ID \"$PLUGIN_ID\""
    echo "#define VCAT_PLUGIN_MIME \"$PLUGIN_MIME\""
    echo "#define VCAT_DECODER_NAME_PREFIX \"$NAME_PREFIX\""
    echo "/* The manifest, NUL-terminated, in its own section so tools can read it from the binary. */"
    echo "__attribute__((used, section(\"__TEXT,__vcat_manifest\")))"
    echo "static const char vcat_plugin_manifest[] = {"
    { cat "$MANIFEST"; printf '\0'; } | xxd -i
    echo "};"
} > "$GEN_DIR/vcat_plugin_manifest.h"

# --- one slice per platform --------------------------------------------------------------------
build_slice() {
    local platform="$1" sdk_path deploy_arg subsystem supported_platform
    case "$platform" in
        iphoneos)
            sdk_path="$(xcrun --sdk iphoneos --show-sdk-path)"
            deploy_arg="-miphoneos-version-min=$DEPLOYMENT_TARGET"
            subsystem="ios"
            supported_platform="iPhoneOS" ;;
        iphonesimulator)
            sdk_path="$(xcrun --sdk iphonesimulator --show-sdk-path)"
            deploy_arg="-mios-simulator-version-min=$DEPLOYMENT_TARGET"
            subsystem="ios-simulator"
            supported_platform="iPhoneSimulator" ;;
    esac

    local slice="$WORK/$platform"
    local dav1d_build="$slice/dav1d-build" dav1d_install="$slice/dav1d-install"
    local stamp="$dav1d_install/.dav1d-ref"
    mkdir -p "$slice"

    # 1. dav1d, cached per platform by ref.
    if [ -n "${DAV1D_SRC:-}" ] || [ ! -f "$stamp" ] || [ "$(cat "$stamp")" != "$DAV1D_REF" ] \
            || [ ! -f "$dav1d_install/lib/libdav1d.a" ]; then
        local cross="$slice/cross.meson"
        cat > "$cross" <<EOF
[binaries]
c = ['clang', '-arch', 'arm64', '-isysroot', '$sdk_path']
cpp = ['clang++', '-arch', 'arm64', '-isysroot', '$sdk_path']
ar = 'ar'
strip = 'strip'

[built-in options]
c_args = ['$deploy_arg']
cpp_args = ['$deploy_arg']
c_link_args = ['$deploy_arg']
cpp_link_args = ['$deploy_arg']

[properties]
needs_exe_wrapper = true

[host_machine]
system = 'darwin'
subsystem = '$subsystem'
kernel = 'xnu'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
EOF
        rm -rf "$dav1d_build" "$dav1d_install"
        meson setup "$dav1d_build" "$SRC_DIR" --cross-file="$cross" --buildtype=release \
            --default-library=static --prefix="$dav1d_install" \
            -Denable_tools=false -Denable_tests=false
        ninja -C "$dav1d_build"
        ninja -C "$dav1d_build" install
        echo "$DAV1D_REF" > "$stamp"
    fi

    # 2. The shim.
    xcrun clang -arch arm64 -isysroot "$sdk_path" "$deploy_arg" -O2 -std=c11 -Wall -Wextra \
        -fvisibility=hidden \
        -I "$dav1d_install/include" -I "$API_DIR" -I "$GEN_DIR" \
        -c "$ROOT/native/vcat_plugin_dav1d.c" -o "$slice/shim.o"

    # 3. The framework: dynamic library + Info.plist.
    local fw="$slice/$FW_NAME.framework"
    rm -rf "$fw"
    mkdir -p "$fw"
    xcrun clang -dynamiclib -arch arm64 -isysroot "$sdk_path" "$deploy_arg" \
        -install_name "@rpath/$FW_NAME.framework/$FW_NAME" \
        -Wl,-exported_symbol,_vcat_plugin_entry -Wl,-dead_strip \
        "$slice/shim.o" "$dav1d_install/lib/libdav1d.a" \
        -o "$fw/$FW_NAME"

    cat > "$fw/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleDevelopmentRegion</key><string>en</string>
    <key>CFBundleExecutable</key><string>$FW_NAME</string>
    <key>CFBundleIdentifier</key><string>$BUNDLE_ID</string>
    <key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
    <key>CFBundleName</key><string>$FW_NAME</string>
    <key>CFBundlePackageType</key><string>FMWK</string>
    <key>CFBundleShortVersionString</key><string>$PLUGIN_VERSION</string>
    <key>CFBundleVersion</key><string>$PLUGIN_VERSION</string>
    <key>CFBundleSupportedPlatforms</key><array><string>$supported_platform</string></array>
    <key>MinimumOSVersion</key><string>$DEPLOYMENT_TARGET</string>
    <key>VCATDecoderPlugin</key><true/>
</dict>
</plist>
EOF

    # 4. Verify: exactly one export, and the manifest is readable from the binary.
    local exports
    exports="$(nm -gUj "$fw/$FW_NAME" | sed '/^$/d')"
    if [ "$exports" != "_vcat_plugin_entry" ]; then
        echo "build_xcframework.sh: $platform library must export only _vcat_plugin_entry, got:" >&2
        echo "$exports" >&2
        exit 1
    fi
    # segedit extracts the raw section bytes (otool -s prints words in target byte order).
    xcrun segedit "$fw/$FW_NAME" -extract __TEXT __vcat_manifest "$slice/manifest.bin"
    tr -d '\0' < "$slice/manifest.bin" | cmp -s - "$MANIFEST" \
        || { echo "build_xcframework.sh: $platform library's embedded manifest doesn't match" >&2; exit 1; }
    echo "== $platform: $FW_NAME.framework exports _vcat_plugin_entry, manifest embedded"
}

build_slice iphoneos
build_slice iphonesimulator

# --- package ------------------------------------------------------------------------------------
XCF="$DIST/$ARTIFACT.xcframework"
rm -rf "$XCF"
xcodebuild -create-xcframework \
    -framework "$WORK/iphoneos/$FW_NAME.framework" \
    -framework "$WORK/iphonesimulator/$FW_NAME.framework" \
    -output "$XCF" >/dev/null

echo "== built $XCF"
