"""Linker shim for building libphotonp_core.so with the Android NDK on Windows.

rustc 1.99 appends `--eh-frame-hdr=llvm` to the link command. The NDK clang
drivers (26.3 and 27.0) reject that spelling with "unsupported option". The
flag arrives inside rustc's `@linker-arguments` response file, so the shim
expands response files, drops the flag, writes a filtered response file, and
calls the real NDK clang with that.

Set PROTONP_NDK_CLANG to the NDK's aarch64-linux-android26-clang.cmd before
running cargo. tools/android_linker.cmd calls this script.
"""

import os
import shlex
import subprocess
import sys
import tempfile

REJECTED_ARGS = {"--eh-frame-hdr=llvm"}


def expand(args: list[str]) -> list[str]:
    """Inline @response files so the rejected flag is visible, then drop it."""
    out: list[str] = []
    for arg in args:
        if arg.startswith("@") and os.path.isfile(arg[1:]):
            with open(arg[1:], encoding="utf-8") as handle:
                out.extend(shlex.split(handle.read()))
        else:
            out.append(arg)
    return [arg for arg in out if arg not in REJECTED_ARGS]


def write_response_file(path: str, args: list[str]) -> None:
    """Writes args one per line, quoted and escaped the way rustc writes them."""
    with open(path, "w", encoding="utf-8") as handle:
        for arg in args:
            escaped = arg.replace("\\", "\\\\").replace('"', '\\"')
            handle.write(f'"{escaped}"\n')


def main() -> int:
    clang = os.environ.get("PROTONP_NDK_CLANG")
    if not clang:
        print("android_linker: set PROTONP_NDK_CLANG to the NDK clang driver", file=sys.stderr)
        return 2
    args = expand(sys.argv[1:])
    handle, response = tempfile.mkstemp(suffix=".rsp")
    os.close(handle)
    try:
        write_response_file(response, args)
        return subprocess.call([clang, f"@{response}"])
    finally:
        os.remove(response)


if __name__ == "__main__":
    sys.exit(main())
