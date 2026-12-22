"""Calls CreateActCtxW with each path, in the same way as GetAnsiCodePageOf in launcher_util.cc.

Prints a JSON list with two error codes per path, 0 for success: the one of CreateActCtxW and, to compare, the one
of GetFileAttributesW, which is documented to support long paths if LongPathsEnabled is 1.
"""

import ctypes
import json
import sys
from ctypes import wintypes


class ACTCTXW(ctypes.Structure):
    _fields_ = [
        ("cbSize", wintypes.ULONG),
        ("dwFlags", wintypes.DWORD),
        ("lpSource", wintypes.LPCWSTR),
        ("wProcessorArchitecture", wintypes.USHORT),
        ("wLangId", wintypes.WORD),
        ("lpAssemblyDirectory", wintypes.LPCWSTR),
        # MAKEINTRESOURCEW gives a number in place of the pointer.
        ("lpResourceName", ctypes.c_void_p),
        ("lpApplicationName", wintypes.LPCWSTR),
        ("hModule", wintypes.HMODULE),
    ]


ACTCTX_FLAG_LANGID_VALID = 0x2
ACTCTX_FLAG_RESOURCE_NAME_VALID = 0x8
INVALID_HANDLE_VALUE = ctypes.c_void_p(-1).value
INVALID_FILE_ATTRIBUTES = 0xFFFFFFFF

kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
kernel32.CreateActCtxW.argtypes = [ctypes.POINTER(ACTCTXW)]
kernel32.CreateActCtxW.restype = wintypes.HANDLE
kernel32.GetFileAttributesW.argtypes = [wintypes.LPCWSTR]
kernel32.GetFileAttributesW.restype = wintypes.DWORD


def create_act_ctx(path):
    source = ACTCTXW(
        cbSize=ctypes.sizeof(ACTCTXW),
        dwFlags=ACTCTX_FLAG_RESOURCE_NAME_VALID | ACTCTX_FLAG_LANGID_VALID,
        lpSource=path,
        wLangId=0,
        lpResourceName=1,
    )
    return ctypes.get_last_error() if kernel32.CreateActCtxW(source) == INVALID_HANDLE_VALUE else 0


def get_file_attributes(path):
    return ctypes.get_last_error() if kernel32.GetFileAttributesW(path) == INVALID_FILE_ATTRIBUTES else 0


print(json.dumps([[create_act_ctx(path), get_file_attributes(path)] for path in sys.argv[1:]]))
