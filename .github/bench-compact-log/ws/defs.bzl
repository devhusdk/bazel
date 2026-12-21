"""Cache-hit actions whose inputs and outputs include directories, as in a large build."""

def _tree_impl(ctx):
    out = ctx.actions.declare_directory(ctx.label.name)
    ctx.actions.run_shell(
        outputs = [out],
        command = "for d in $(seq 1 $2); do mkdir -p $1/d$d; for f in $(seq 1 $3); do echo $4 $d $f > $1/d$d/f$f; done; done",
        arguments = [out.path, str(ctx.attr.dirs), str(ctx.attr.files), ctx.label.name],
        mnemonic = "Tree",
    )
    return [DefaultInfo(files = depset([out]))]

tree = rule(
    implementation = _tree_impl,
    attrs = {"dirs": attr.int(default = 20), "files": attr.int(default = 50)},
)

def _lib_impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    src = ctx.actions.declare_file(ctx.label.name + ".src")
    ctx.actions.write(src, ctx.label.name * 64)
    inputs = depset([src], transitive = [d[DefaultInfo].files for d in ctx.attr.deps] + [ctx.attr._srcdir[DefaultInfo].files])
    ctx.actions.run_shell(
        inputs = inputs,
        outputs = [out],
        command = "echo $2 > $1",
        arguments = [out.path, ctx.label.name],
        mnemonic = "Lib",
    )
    return [DefaultInfo(files = depset([out]))]

lib = rule(
    implementation = _lib_impl,
    attrs = {
        "deps": attr.label_list(),
        "_srcdir": attr.label(default = "//:srcdir"),
    },
)
