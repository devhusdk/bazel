"""Runs ProbeWorker as a persistent worker."""

def _probe_impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".txt")
    args = ctx.actions.args()
    args.add(out)
    args.use_param_file("@%s", use_always = True)
    args.set_param_file_format("multiline")
    ctx.actions.run(
        executable = ctx.executable._worker,
        arguments = [args],
        outputs = [out],
        mnemonic = "Probe",
        execution_requirements = {
            "requires-worker-protocol": "json",
            "supports-workers": "1",
        },
    )
    return [DefaultInfo(files = depset([out]))]

probe = rule(
    implementation = _probe_impl,
    attrs = {
        "_worker": attr.label(
            default = "//probe:worker",
            executable = True,
            cfg = "exec",
        ),
    },
)
