def _repo_impl(rctx):
    rctx.download("http://127.0.0.1:8000/" + rctx.original_name, "file")
    rctx.file("BUILD", "exports_files(['file'], visibility = ['//visibility:public'])")

repo = repository_rule(_repo_impl)

def _hub_impl(rctx):
    srcs = ["@r%d//:file" % i for i in range(400)]
    rctx.file("BUILD", "filegroup(name = 'all_repos', srcs = %r)" % srcs)

hub = repository_rule(_hub_impl)

def _ext_impl(mctx):
    for i in range(400):
        repo(name = "r%d" % i)
    hub(name = "hub")

ext = module_extension(_ext_impl)
