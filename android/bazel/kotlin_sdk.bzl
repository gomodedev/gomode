"""Compile a generated Kotlin SDK without Android dependencies."""

load("@rules_kotlin//kotlin:jvm.bzl", "kt_jvm_library")

def kotlin_sdk(name):
    kt_jvm_library(
        name = name,
        srcs = native.glob(["src/main/kotlin/**/*.kt"]),
        kotlinc_opts = "//android/bazel:sdk_kotlinc",
        plugins = ["//android/bazel:serialization"],
        visibility = ["//visibility:public"],
        deps = [
            "@gomode_android_deps//:sdk_com_squareup_okhttp3_okhttp",
            "@gomode_android_deps//:sdk_com_squareup_okhttp3_okhttp_sse",
            "@gomode_android_deps//:sdk_com_squareup_okio_okio_jvm",
            "@gomode_android_deps//:sdk_org_jetbrains_kotlinx_kotlinx_coroutines_core_jvm",
            "@gomode_android_deps//:sdk_org_jetbrains_kotlinx_kotlinx_serialization_core_jvm",
            "@gomode_android_deps//:sdk_org_jetbrains_kotlinx_kotlinx_serialization_json_jvm",
        ],
    )
