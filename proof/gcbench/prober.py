"""Takes a lock shared every 20 ms, as starting builds do, until stdin ends. Prints each wait in ms.

The JVM takes the same kind of lock, on all of the file.
"""

import fcntl
import json
import os
import select
import sys
import time

waits = []
print("!", end="", flush=True)
while not select.select([sys.stdin], [], [], 0.02)[0]:
    # Opened each time, as FileSystemLock does: closing it releases the lock.
    fd = os.open(sys.argv[1], os.O_RDWR | os.O_CREAT, 0o644)
    start = time.monotonic()
    fcntl.lockf(fd, fcntl.LOCK_SH)
    waits.append(round((time.monotonic() - start) * 1000, 2))
    os.close(fd)
print(json.dumps(waits))
