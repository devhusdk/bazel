r"""Takes a part of the change out of launcher_util.cc.

Usage: mutate.py PART LAUNCHER_UTIL_CC
"""

import pathlib
import sys

SYSTEM_CODE_PAGE = ("return is_utf8 ? CP_UTF8 : GetACP()", "return GetACP()")
PARTS = {
    # All that the unit tests of the flagfile encoding are for.
    "encoding": [
        # No doubled 5C bytes.
        ("      *result += '\\\\';\n", ""),
        # Best-fit characters and question marks.
        ("is_utf8 ? WC_ERR_INVALID_CHARS : WC_NO_BEST_FIT_CHARS", "0"),
        ("= is_utf8 ? nullptr : &replaced", "= nullptr"),
        SYSTEM_CODE_PAGE,
    ],
    # Always the code page of the system.
    "code-page": [SYSTEM_CODE_PAGE],
    # CreateActCtxW gets a long path as it is, without \\?\.
    "prefix": [
        (
            """  const wstring path = executable.size() < MAX_PATH
                           ? executable
                           : AsAbsoluteWindowsPath(executable.c_str());
""",
            "  const wstring path = executable;\n",
        )
    ],
}

path = pathlib.Path(sys.argv[2])
source = path.read_text(encoding="utf-8")
for old, new in PARTS[sys.argv[1]]:
    if source.count(old) != 1:
        sys.exit(f"{source.count(old)} matches for {old!r}")
    source = source.replace(old, new)
path.write_text(source, encoding="utf-8", newline="\n")
