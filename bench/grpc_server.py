"""A remote cache and Remote Asset server that only knows one archive.

Usage: grpc_server.py PORT DELAY_S STATS_FILE

FetchBlob answers after a fixed delay. The highest number of FetchBlob calls that waited at the same
time is written to STATS_FILE. The few messages it needs are encoded by hand, so no protos are built.
"""

import asyncio
import hashlib
import pathlib
import sys

import grpc

from server import archive

PORT, DELAY, STATS = int(sys.argv[1]), float(sys.argv[2]), pathlib.Path(sys.argv[3])
DATA = archive()


def varint(n):
    out = b""
    while n > 127:
        out += bytes([n & 127 | 128])
        n >>= 7
    return out + bytes([n])


def field(number, data):
    return varint(number << 3 | 2) + varint(len(data)) + data


def number(key, value):
    return varint(key << 3) + varint(value)


DIGEST = field(1, hashlib.sha256(DATA).hexdigest().encode()) + number(2, len(DATA))
# Status OK, blob_digest.
FETCH_RESPONSE = field(1, b"") + field(5, DIGEST)
NOT_FOUND = field(1, number(1, 5))
# cache_capabilities with SHA256, low_api_version 2.0, high_api_version 2.3.
CAPABILITIES = field(1, field(1, varint(1))) + field(4, number(1, 2)) + field(5, number(1, 2) + number(2, 3))
waiting = most = total = 0


async def fetch_blob(request, context):
    global waiting, most, total
    if b":18765/" not in request:
        return NOT_FOUND  # Bazel's own modules, which it then downloads itself.
    waiting += 1
    total += 1
    most = max(most, waiting)
    STATS.write_text(f"{most} {total}")
    await asyncio.sleep(DELAY)
    waiting -= 1
    return FETCH_RESPONSE


async def capabilities(request, context):
    return CAPABILITIES


async def read(request, context):
    # ReadResponse.data
    yield field(10, DATA)


async def main():
    server = grpc.aio.server()
    for service, methods in {
        "build.bazel.remote.asset.v1.Fetch": {"FetchBlob": grpc.unary_unary_rpc_method_handler(fetch_blob)},
        "build.bazel.remote.execution.v2.Capabilities": {
            "GetCapabilities": grpc.unary_unary_rpc_method_handler(capabilities)},
        "google.bytestream.ByteStream": {"Read": grpc.unary_stream_rpc_method_handler(read)},
    }.items():
        server.add_generic_rpc_handlers((grpc.method_handlers_generic_handler(service, methods),))
    server.add_insecure_port(f"127.0.0.1:{PORT}")
    await server.start()
    await server.wait_for_termination()


asyncio.run(main())
