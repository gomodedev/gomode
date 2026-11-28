"""Import the exact external Android variants from the experiment's dependency lock."""

_REPOSITORIES = [
    "https://dl.google.com/dl/android/maven2/",
    "https://maven-central.storage-download.googleapis.com/maven2/",
]

# Resolve the Android runtime variants once using Gradle. Pinned Maven artifacts make
# each experiment build independent of Gradle and its local cache.
def _import_dependencies(ctx):
    locked = json.decode(ctx.read(ctx.attr.lock))
    rules = [
        'load("@rules_android//android:rules.bzl", "aar_import", "android_library")',
        'load("@rules_kotlin//kotlin:jvm.bzl", "kt_jvm_import")',
        'package(default_visibility = ["//visibility:public"])',
    ]
    pending = []
    for name, artifact in locked["artifacts"].items():
        if "alias" in artifact:
            rules.append("alias(name = %r, actual = %r)" % (name, artifact["alias"]))
            continue
        deps = [":" + dep for dep in artifact.get("deps", [])]
        path = artifact["path"]
        output = "artifacts/" + path
        pending.append(ctx.download(
            url = [repository + path for repository in _REPOSITORIES],
            output = output,
            sha256 = artifact["sha256"],
            block = False,
        ))
        if path.endswith(".aar"):
            rules.append("aar_import(name = %r, aar = %r, package = %r, deps = %r)" % (
                name,
                output,
                artifact["package"],
                deps,
            ))
        else:
            rules.append("kt_jvm_import(name = %r, jars = [%r], neverlink = %r, deps = %r)" % (
                name,
                output,
                artifact.get("neverlink", False),
                deps,
            ))
    for download in pending:
        download.wait()

    for scope in ["compile", "runtime"]:
        rules.append("android_library(name = %r, exports = %r)" % (
            scope,
            [":" + name for name in locked[scope]],
        ))
    ctx.file("BUILD.bazel", "\n\n".join(rules) + "\n")
    return ctx.repo_metadata(reproducible = True)

_dependency_repository = repository_rule(
    implementation = _import_dependencies,
    attrs = {"lock": attr.label(mandatory = True, allow_single_file = [".json"])},
)

def _app_deps_impl(ctx):
    _dependency_repository(name = "gomode_android_deps", lock = "//android/bazel:app_deps.json")
    return ctx.extension_metadata(reproducible = True)

app_deps = module_extension(implementation = _app_deps_impl)
