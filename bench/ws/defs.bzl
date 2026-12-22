"""Local actions that only sleep, so that the time depends only on the order in which they start."""

NARROW = 1200
CHAIN = 20

def _two_cpus(_os, _inputs):
    return {"cpu": 2, "memory": 1}

def _four_cpus(_os, _inputs):
    return {"cpu": 4, "memory": 1}

def _one_cpu(_os, _inputs):
    return {"cpu": 1, "memory": 1}

def _run(ctx, name, millis, wide = False, inputs = [], gpu = False):
    out = ctx.actions.declare_file("%s/%s" % (ctx.label.name, name))
    ctx.actions.run_shell(
        outputs = [out],
        inputs = inputs,
        command = "date +%s.%N > \"$1\"; sleep \"$2\"",
        arguments = [out.path, "%d.%s" % (millis // 1000, str(1000 + millis % 1000)[1:])],
        mnemonic = "Wide" if wide else "Narrow",
        resource_set = (_four_cpus if gpu else _two_cpus) if wide else _one_cpu,
        execution_requirements = {"resources:gpu:1": ""} if gpu else {},
    )
    return out

def _case_impl(ctx):
    gpu = ctx.label.name == "gpu"
    outs = [_run(ctx, "gpu_hold", 30000, gpu = True)] if gpu else []

    # The first wide action becomes ready when all CPUs are in use.
    ready = _run(ctx, "ready", 1000)
    last = _run(ctx, "wide_first", 1000, wide = True, inputs = [ready], gpu = gpu)
    outs += [ready, last]
    if ctx.label.name == "chain":
        for i in range(CHAIN):
            last = _run(ctx, "chain_%d" % i, 1000, inputs = [last])
            outs.append(last)
    for i in range(NARROW):
        # 50 to 349 ms, the same in every run.
        millis = 50 + (i * 7919) % 300
        wide = ctx.label.name == "many" and i % 10 == 0
        outs.append(_run(ctx, ("wide_%d" if wide else "narrow_%d") % i, millis, wide = wide))
    return [DefaultInfo(files = depset(outs))]

case = rule(implementation = _case_impl)
