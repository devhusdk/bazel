def _flag(ctx):
    return []
int_setting = rule(implementation = _flag, build_setting = config.int(flag = True))
def _split(settings, attr):
    return {str(i): {"//:n": i} for i in range(50)}
_t = transition(implementation = _split, inputs = [], outputs = ["//:n"])
def _leaf(ctx):
    return [DefaultInfo()]
leaf = rule(implementation = _leaf, toolchains = ["//:my_type"])
def _fan(ctx):
    return [DefaultInfo()]
fan = rule(implementation = _fan, attrs = {"dep": attr.label(cfg = _t)})
def _impl(ctx):
    return [platform_common.ToolchainInfo()]
impl = rule(implementation = _impl)
