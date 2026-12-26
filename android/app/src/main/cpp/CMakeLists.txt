cmake_minimum_required(VERSION 3.22)
project(xiaomei C)

# Built by the `cargoBuild` Gradle task from the shared Rust workspace, one
# archive per ABI: <RUST_LIB_DIR>/<ANDROID_ABI>/libxiaomei_protocol_bridge.a
set(RUST_LIB_DIR "" CACHE PATH "Directory holding per-ABI Rust static libraries")
set(RUST_STATICLIB "${RUST_LIB_DIR}/${ANDROID_ABI}/libxiaomei_protocol_bridge.a")

if(NOT RUST_LIB_DIR OR NOT EXISTS "${RUST_STATICLIB}")
  message(FATAL_ERROR
    "libxiaomei_protocol_bridge.a missing for ${ANDROID_ABI}: '${RUST_STATICLIB}'. "
    "Run ./gradlew cargoBuild (or assembleDebug, which depends on it).")
endif()

add_library(xiaomei SHARED jni_bridge.c media_bridge.c call_bridge.c upload_push_bridge.c)

# dl and m are required by the Rust standard library; log keeps Android-side
# diagnostics available to the JNI layer.
target_link_libraries(xiaomei "${RUST_STATICLIB}" dl m log)

target_link_options(xiaomei PRIVATE -Wl,--build-id=sha1 -Wl,--no-undefined)
