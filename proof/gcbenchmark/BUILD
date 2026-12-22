load("@rules_java//java:defs.bzl", "java_binary")

java_binary(
    name = "GcBenchmark",
    testonly = True,
    srcs = ["GcBenchmark.java"],
    # As the server has them.
    jvm_flags = [
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
        "--enable-native-access=ALL-UNNAMED",
    ],
    main_class = "com.google.devtools.build.lib.bazel.repository.cache.GcBenchmark",
    deps = [
        "//src/main/java/com/google/devtools/build/lib/bazel/repository/cache",
        "//src/main/java/com/google/devtools/build/lib/events",
        "//src/main/java/com/google/devtools/build/lib/server:idle_task",
        "//src/main/java/com/google/devtools/build/lib/util:file_system_lock",
        "//src/main/java/com/google/devtools/build/lib/vfs",
        "//src/test/java/com/google/devtools/build/lib/vfs/util",
    ],
)
