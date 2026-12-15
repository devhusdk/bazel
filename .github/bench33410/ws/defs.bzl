def _tree_impl(ctx):
    out = ctx.actions.declare_directory(ctx.label.name)
    ctx.actions.run_shell(
        inputs = [ctx.file.seed],
        outputs = [out],
        command = """
set -e
base=$(grep -v '^#' "$1" | md5sum | cut -c1-32)
awk -v out="$2" -v n={n} -v id={id} -v base="$base" 'BEGIN {{
  for (d = 0; d < 20; d++) system("mkdir -p " out "/d" d)
  for (i = 0; i < n; i++) {{
    f = out "/d" (i % 20) "/f" i ".txt"
    print base, id, i > f
    close(f)
  }}
}}'
""".format(n = ctx.attr.files, id = ctx.attr.content_id),
        arguments = [ctx.file.seed.path, out.path],
        mnemonic = "TreeGen",
    )
    return [DefaultInfo(files = depset([out]))]

tree = rule(
    implementation = _tree_impl,
    attrs = {
        "seed": attr.label(allow_single_file = True),
        "files": attr.int(),
        "content_id": attr.string(),
    },
)

def _consumer_impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    ctx.actions.run_shell(
        inputs = [ctx.file.tree, ctx.file.seed],
        outputs = [out],
        command = 'echo "$(find "$1" -type f | wc -l) $(md5sum < "$2") {i}" > "$3"'.format(i = ctx.label.name),
        arguments = [ctx.file.tree.path, ctx.file.seed.path, out.path],
        mnemonic = "Consume",
    )
    return [DefaultInfo(files = depset([out]))]

consumer = rule(
    implementation = _consumer_impl,
    attrs = {
        "tree": attr.label(allow_single_file = True),
        "seed": attr.label(allow_single_file = True),
    },
)

def _burn_impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".out")
    ctx.actions.run_shell(
        inputs = [ctx.file.seed],
        outputs = [out],
        # CPU-bound for a fixed amount of work; seed.txt changes every round, so it never hits the cache.
        command = 'awk -v n={n} \'BEGIN {{ for (i = 0; i < n; i++) s += i * 3 % 7; print s }}\' > "$2"; cat "$1" >> "$2"'.format(n = ctx.attr.work),
        arguments = [ctx.file.seed.path, out.path],
        mnemonic = "Burn",
    )
    return [DefaultInfo(files = depset([out]))]

burn = rule(
    implementation = _burn_impl,
    attrs = {
        "seed": attr.label(allow_single_file = True),
        "work": attr.int(),
    },
)
