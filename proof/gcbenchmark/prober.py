"""Takes a lock shared again and again, as the commands of other servers do, until stdin ends.

Then prints how long that took at most. The JVM takes the same kind of lock, on all of the file.
"""

import fcntl
import os
import select
import sys
import time

waits = []
print("!", end="", flush=True)
while not select.select([sys.stdin], [], [], 0.002)[0]:
    # Opened each time, as FileSystemLock does: closing it releases the lock.
    fd = os.open(sys.argv[1], os.O_RDWR | os.O_CREAT, 0o644)
    start = time.monotonic()
    fcntl.lockf(fd, fcntl.LOCK_SH)
    waits.append(time.monotonic() - start)
    os.close(fd)
waits.sort()
if waits:
    slow = sum(wait > 0.1 for wait in waits)
    print(
        f"another process waited at most {waits[-1] * 1000:.0f} ms"
        f" (median {waits[len(waits) // 2] * 1000:.1f} ms, {slow} of {len(waits)} over 100 ms)"
    )
else:
    print("another process didn't get the lock once")
