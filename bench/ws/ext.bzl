def _r(rctx):
    rctx.download_and_extract(rctx.attr.url, type = "tar.gz", sha256 = "756d7085ad4bceb1764427b38935d29b6a284ea27176bacc08100a31e9432977")
repo = repository_rule(_r, attrs = {"url": attr.string()})
def _hub(rctx):
    rctx.file("BUILD.bazel", "filegroup(name='all', srcs=[%s], visibility=['//visibility:public'])" % ",".join(["'@r%d//:f0'" % i for i in range(rctx.attr.n)]))
hub = repository_rule(_hub, attrs = {"n": attr.int()})
def _e(mctx):
    n = int(mctx.getenv("BENCH_N", "400"))
    hosts = int(mctx.getenv("BENCH_HOSTS", "8"))
    for i in range(n):
        repo(name = "r%d" % i, url = "http://127.0.0.%d:%s/r%d.tar.gz" % (i % hosts + 1, mctx.getenv("BENCH_PORT"), i))
    hub(name = "hub", n = n)
e = module_extension(_e)
