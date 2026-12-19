cmake_minimum_required(VERSION 3.22.1)
project(hdrtube_native C CXX)

set(CMAKE_CXX_STANDARD 17)

# Static dav1d + FFmpeg built by native/build_native.sh (run automatically by
# the :app:buildNativeLibs Gradle task).
set(NATIVE_PREFIX "${NATIVE_OUT_DIR}/${ANDROID_ABI}")
if(NOT EXISTS "${NATIVE_PREFIX}/lib/libdav1d.a")
  message(FATAL_ERROR "Missing ${NATIVE_PREFIX}; run native/build_native.sh ${ANDROID_ABI}")
endif()

add_library(softdec SHARED softdec.c sdremote.c softdec_jni.cc hwpresent.cc)
target_include_directories(softdec PRIVATE "${NATIVE_PREFIX}/include")
target_compile_options(softdec PRIVATE -O3 -Wall)
if(ANDROID_ABI STREQUAL "armeabi-v7a")
  target_compile_options(softdec PRIVATE -mfpu=neon)
endif()
# Keep only the JNI entry points exported.
set_target_properties(softdec PROPERTIES C_VISIBILITY_PRESET hidden CXX_VISIBILITY_PRESET hidden)
target_link_options(softdec PRIVATE "-Wl,--exclude-libs,ALL" "-Wl,-z,max-page-size=16384"
                    "-Wl,-Bsymbolic")
target_link_libraries(softdec PRIVATE
  "${NATIVE_PREFIX}/lib/libavcodec.a"
  "${NATIVE_PREFIX}/lib/libavutil.a"
  "${NATIVE_PREFIX}/lib/libdav1d.a"
  log m EGL GLESv3 android dl)
