"""Removes the JUnit test methods whose names start with a prefix.

Usage: drop_tests.py PREFIX FILE
"""

import re
import sys

prefix, path = sys.argv[1:]
with open(path, encoding="utf-8") as f:
    source = f.read()
source, count = re.subn(rf"  @Test\n  public void {prefix}\w*\(.*?\n  }}\n", "", source, flags=re.DOTALL)
print(f"Removed {count} tests")
if not count:
    sys.exit(1)
with open(path, "w", encoding="utf-8") as f:
    f.write(source)
