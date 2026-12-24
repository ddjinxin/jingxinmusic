cmake_minimum_required(VERSION 3.22)
project(jingxin_lx LANGUAGES C)

set(CMAKE_C_STANDARD 11)
# 体积优先：-Os + 死代码消除；关闭异常/RTTI（纯 C）
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -Os -ffunction-sections -fdata-sections -fno-unwind-tables -fno-asynchronous-unwind-tables")
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,--gc-sections")

add_library(lxquickjs SHARED
        lx_jni.c
        quickjs/quickjs.c
        quickjs/libregexp.c
        quickjs/libunicode.c
        quickjs/cutils.c
        quickjs/dtoa.c)

target_include_directories(lxquickjs PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/quickjs)
# CONFIG_VERSION 原版由 Makefile 注入；Android 构建改由 CMake 传入
file(STRINGS ${CMAKE_CURRENT_SOURCE_DIR}/quickjs/VERSION QJS_VERSION_STR)
target_compile_definitions(lxquickjs PRIVATE CONFIG_VERSION="${QJS_VERSION_STR}")

find_library(log-lib log)
target_link_libraries(lxquickjs ${log-lib})
