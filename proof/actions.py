"""Reads `aquery --output=text` from stdin and writes one sorted line per action to stdout.

A line holds the mnemonic, target, configuration and action key, so equal files mean equal actions.
"""

import re
import sys

FIELD = re.compile(r"^  (Mnemonic|Target|Configuration|Execution platform|ActionKey|AspectDescriptors): (.*)$")
actions = []
for line in sys.stdin:
    if line.startswith("action "):
        actions.append([line.rstrip("\n")])
        continue
    match = FIELD.match(line)
    if match and actions:
        actions[-1].append(f"{match[1]}={match[2]}")
sys.stdout.writelines("\t".join(action) + "\n" for action in sorted(actions))
