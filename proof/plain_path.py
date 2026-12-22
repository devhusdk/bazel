r"""Makes GetAnsiCodePageOf pass a long path to CreateActCtxW as it is, without \\?\."""

import pathlib
import sys

path = pathlib.Path(sys.argv[1])
source = path.read_text(encoding="utf-8")
old = """  const wstring path = executable.size() < MAX_PATH
                           ? executable
                           : AsAbsoluteWindowsPath(executable.c_str());
"""
if source.count(old) != 1:
    sys.exit(f"{source.count(old)} matches for {old!r}")
path.write_text(source.replace(old, "  const wstring path = executable;\n"), encoding="utf-8", newline="\n")
