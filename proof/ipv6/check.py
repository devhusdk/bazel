"""Calls _HasIpv6DefaultRoute of a test_base.py, without the modules that only Bazel tests have.

    check.py TEST_BASE.py
"""

import ast
import socket
import subprocess
import sys

tree = ast.parse(open(sys.argv[1], encoding="utf-8").read())
[function] = [
    node for node in tree.body
    if isinstance(node, ast.FunctionDef) and node.name == "_HasIpv6DefaultRoute"
]
scope = {"socket": socket, "subprocess": subprocess}
exec(compile(ast.Module([function], []), sys.argv[1], "exec"), scope)
print(scope["_HasIpv6DefaultRoute"]())
