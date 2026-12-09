#!/bin/sh
# IQScanner Link 1.1.9.4: host tests of the USB video changes, run on a computer (Linux or
# macOS) with cmake, a C and a C++ compiler, and a JDK (for jni.h: JAVA_HOME, or javac on the
# PATH).  Not part of the app's build (ndk-build does not look in this folder).
#   mjpeg_live_test.cpp  UVCCamera/MjpegLive.cpp: frames that lost data into the live picture
#   stream_test.c        libuvc/src/stream.c: where a frame lost data, errored transfers
# The project's own libjpeg-turbo is built for the computer first (once, into $OUT).
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
JNI=$(dirname "$HERE")
OUT=${OUT:-${TMPDIR:-/tmp}/iqscanner-jni-tests}
mkdir -p "$OUT"

if [ ! -f "$OUT/jpeg/libjpeg.a" ] || [ ! -f "$OUT/jpeg/libturbojpeg.a" ]; then
    echo "building libjpeg-turbo for this computer into $OUT/jpeg"
    cmake -S "$JNI/libjpeg-turbo" -B "$OUT/jpeg" -DCMAKE_BUILD_TYPE=Release \
        -DENABLE_SHARED=OFF -DWITH_SIMD=OFF >"$OUT/jpeg-cmake.log"
    cmake --build "$OUT/jpeg" --target jpeg-static turbojpeg-static >"$OUT/jpeg-build.log"
fi

echo "== MjpegLive"
c++ -O2 -std=c++11 -I"$JNI/UVCCamera" -I"$OUT/jpeg" -I"$JNI/libjpeg-turbo" \
    "$HERE/mjpeg_live_test.cpp" "$JNI/UVCCamera/MjpegLive.cpp" \
    "$OUT/jpeg/libturbojpeg.a" "$OUT/jpeg/libjpeg.a" -o "$OUT/mjpeg_live_test"
"$OUT/mjpeg_live_test"

echo "== libuvc stream.c"
if [ -z "$JAVA_HOME" ] && command -v javac >/dev/null 2>&1; then
    JAVAC=$(command -v javac)
    JAVAC=$(readlink -f "$JAVAC" 2>/dev/null || echo "$JAVAC")
    JAVA_HOME=$(cd "$(dirname "$JAVAC")/.." && pwd)
fi
if [ ! -f "$JAVA_HOME/include/jni.h" ]; then
    echo "no jni.h: set JAVA_HOME to a JDK"
    exit 1
fi
cc -O1 -w -I"$HERE/host" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I"$JAVA_HOME/include/darwin" \
    -I"$JNI/libuvc/include" -I"$JNI/libusb/libusb" -I"$JNI" \
    "$HERE/stream_test.c" -o "$OUT/stream_test" -lpthread
"$OUT/stream_test"
