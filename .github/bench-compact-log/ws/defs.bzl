"""Many cache-hit actions whose inputs share deep nested sets, as in a large build."""

def _lib_impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    deps = depset(transitive = [d[DefaultInfo].files for d in ctx.attr.deps] + [ctx.attr._tools[DefaultInfo].files])
    srcs = []
    for i in range(ctx.attr.nsrcs):
        f = ctx.actions.declare_file("%s.src%d" % (ctx.label.name, i))
        ctx.actions.write(f, "%s %d\n" % (ctx.label.name, i) * 64)
        srcs.append(f)
    ctx.actions.run_shell(
        inputs = depset(srcs, transitive = [deps]),
        outputs = [out],
        # The output depends on the target, so that every action has a distinct output.
        command = "head -c 65536 /dev/zero | tr '\\0' x > $1 && echo $2 >> $1",
        arguments = [out.path, ctx.label.name],
        mnemonic = "Lib",
    )
    return [DefaultInfo(files = depset([out], transitive = [deps]))]

lib = rule(
    implementation = _lib_impl,
    attrs = {
        "deps": attr.label_list(),
        "nsrcs": attr.int(default = 4),
        "_tools": attr.label(default = "//:tools"),
    },
)

def _tools_impl(ctx):
    files = []
    for i in range(ctx.attr.n):
        f = ctx.actions.declare_file("tools/t%d" % i)
        ctx.actions.write(f, "tool %d\n" % i)
        files.append(f)
    return [DefaultInfo(files = depset(files))]

tools = rule(implementation = _tools_impl, attrs = {"n": attr.int()})
