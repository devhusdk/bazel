#!/usr/bin/env python3
"""Moves a rules_dx MODULE.bazel.lock from devhusdk/10.0.0-dx9 to devhusdk/10.0.0-dx10, without Bazel.

  dx10-lock.py format <lock>          what dx10 writes with the pin still on dx9
  dx10-lock.py pin <lock>             the same, and the key of the build event protos moves to dx10
  dx10-lock.py shas <lock> <dir>      after the release: the six binaries, from the .sha256 assets in <dir>

dx10 reads only lock version 31 (dx9 writes 28) and embeds buildozer 10.3.0. No other module that it
embeds changed, and the entries of the module extensions keep their form. The protos are the same
files in both tags. The workflow "ab dx9 dx10" compares `format` with what dx10 itself writes.
Every replacement must match exactly once; otherwise nothing is written.
"""
import pathlib
import re
import sys

OLD, NEW = "devhusdk/10.0.0-dx9", "devhusdk/10.0.0-dx10"
REGISTRY = "https://bcr.bazel.build/modules/buildozer/"
BUILDOZER = {
    f'"{REGISTRY}10.1.0.bcr.1/MODULE.bazel": "637733ba15c237d790e3504cabe910c87523dc4a56cdc2177a4eee30cfa1869b"':
    f'"{REGISTRY}10.3.0/MODULE.bazel": "8c176d24f647511b30e5cf45302ec20a89ef04872485812e2ae233ef2ab0a35c"',
    f'"{REGISTRY}10.1.0.bcr.1/source.json": "2d10423740f536f02ff9e4dbebbbae2d9134a46960a5e4a6c5224d0b43671c4a"':
    f'"{REGISTRY}10.3.0/source.json": "aefcee5c92183679a064e23bb4d9d85df66c81c2e7ac05acd9e30b2c1d717977"',
}
PROTOS = '    "//cli/bep/proto:repo.bzl%build_event_stream": {\n      "'
BINARIES = '    "//tools/testing:extensions.bzl%nested_bazel": {\n      "'
PLATFORMS = ["darwin-arm64", "darwin-x86_64", "linux-arm64", "linux-x86_64", "windows-arm64", "windows-x86_64"]


def once(text, old, new):
    if text.count(old) != 1:
        sys.exit(f"expected one match, found {text.count(old)}: {old!r}")
    return text.replace(old, new)


def sha256(directory, platform):
    exe = ".exe" if platform.startswith("windows-") else ""
    name = f"bazel-{NEW.split('/')[1]}-{platform}{exe}"
    digest, _, file = (directory / f"{name}.sha256").read_text().strip().partition(" ")
    if not re.fullmatch("[0-9a-f]{64}", digest) or file.strip(" *") != name:
        sys.exit(f"bad checksum file for {name}")
    return digest


def main():
    if len(sys.argv) != {"format": 3, "pin": 3, "shas": 4}.get(sys.argv[1] if sys.argv[1:] else "", 0):
        sys.exit(__doc__)
    mode, lock = sys.argv[1], pathlib.Path(sys.argv[2])
    text = lock.read_bytes().decode()
    if mode == "shas":
        start = text.index(BINARIES)
        end = text.index("}", start + len(BINARIES))
        block = text[start:end]
        block = once(block, f'"{OLD}": {{', f'"{NEW}": {{')
        for platform in PLATFORMS:
            block, count = re.subn(
                f'("{platform}": )"[0-9a-f]{{64}}"', rf'\1"{sha256(pathlib.Path(sys.argv[3]), platform)}"', block)
            if count != 1:
                sys.exit(f"expected one {platform}, found {count}")
        text = text[:start] + block + text[end:]
    else:
        text = once(text, '  "lockFileVersion": 28,', '  "lockFileVersion": 31,')
        for old, new in BUILDOZER.items():
            text = once(text, old, new)
        if mode == "pin":
            text = once(text, f'{PROTOS}{OLD}"', f'{PROTOS}{NEW}"')
    lock.write_bytes(text.encode())


main()
