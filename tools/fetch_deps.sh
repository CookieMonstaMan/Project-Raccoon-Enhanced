#!/bin/sh
# Fetch the pinned third-party sources used by the build into third_party/ (never committed):
#   - dxvk-native (zlib, Direct3D 11 -> Vulkan) at tag native-1.9.2b
#   - SDL 3.2.12 (zlib, Android window/input/gamepad/audio)
#   - libadrenotools (BSD-2-Clause, custom Vulkan driver loader)
#   - Mesa Turnip v26.0.0-R8 GMEM (MIT, Adreno 6xx/7xx Vulkan driver)
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TP=$ROOT/third_party

DXVK_REPO=https://github.com/Joshua-Ashton/dxvk-native.git
DXVK_TAG=native-1.9.2b

mkdir -p "$TP/dl"
cd "$TP"
get() { [ -s "$2" ] || curl -fsSL -o "$2" "$1"; }

# The runtime includes stb_vorbis.c directly.
if [ ! -f stb/stb_vorbis.c ]; then
  git init -q stb
  git -C stb fetch -q --depth 1 https://github.com/nothings/stb.git 21866938dc8288aec83f31bb02e655a0d3847cd7
  git -C stb checkout -q --detach FETCH_HEAD
fi

if [ ! -d dxvk-native/.git ]; then
  git clone -q --depth 1 --branch "$DXVK_TAG" "$DXVK_REPO" dxvk-native
  echo "dxvk-native $DXVK_TAG"
fi

if [ ! -d dxvk-gplall/.git ]; then
  git clone -q --depth 1 --branch GPLALL-master-2.6.9 https://github.com/Digger1955/dxvk-gplall.git dxvk-gplall
  echo "dxvk-gplall GPLALL-master-2.6.9"
fi

# The 2.6.9 source checkout uses pinned header submodules.
git -C dxvk-gplall submodule update --init --depth 1 include/native/directx include/vulkan include/spirv

# ZeroFG is pinned to the v1.3.0 release commit (Apache-2.0 option).
ZEROFG_REV=1e4b887c535d68d94051a9603026d04f60994e0b
[ -n "$ZEROFG_REV" ] || { echo "Cannot resolve ZeroFG v1.3.0" >&2; exit 1; }
if [ ! -d ZeroFG/.git ]; then
  git clone -q --depth 1 --branch v1.3.0 https://github.com/ZeroFGLabs/ZeroFG.git ZeroFG
fi
[ "$(git -C ZeroFG rev-parse HEAD)" = "$ZEROFG_REV" ] || {
  echo "ZeroFG checkout must be v1.3.0" >&2; exit 1;
}

[ -d SDL3-3.2.12 ] || {
  get https://github.com/libsdl-org/SDL/releases/download/release-3.2.12/SDL3-3.2.12.tar.gz dl/SDL3-3.2.12.tar.gz
  tar xzf dl/SDL3-3.2.12.tar.gz
}

if [ ! -f libadrenotools/CMakeLists.txt ]; then
  echo "fetch libadrenotools"
  git clone -q --depth 1 --recursive https://github.com/bylaws/libadrenotools.git libadrenotools
fi

if [ ! -f turnip/libvulkan_turnip.so ]; then
  echo "fetch Mesa Turnip v26.0.0-R8 GMEM"
  mkdir -p turnip
  TMPZIP=$(mktemp /tmp/turnip.XXXXXX.zip)
  if curl -fsSL -o "$TMPZIP" "https://github.com/K11MCH1/AdrenoToolsDrivers/releases/download/v26.0.0-rc08/Turnip_v26.0.0_R8_Gmem.zip"; then
    python3 -c 'import zipfile, sys; z=zipfile.ZipFile(sys.argv[1]); n=[x for x in z.namelist() if x.endswith(".so")][0]; open(sys.argv[2],"wb").write(z.read(n))' "$TMPZIP" turnip/libvulkan_turnip.so
  else
    echo "warning: could not fetch Turnip ZIP; building without bundled Turnip"
  fi
  rm -f "$TMPZIP"
fi

echo "third_party ready"
