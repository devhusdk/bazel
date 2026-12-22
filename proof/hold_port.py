"""Makes the test helper of an unpatched Bazel give its remote worker the port of a Bazel server.

Usage: hold_port.py PATH_TO_TEST_BASE_PY

The helper asks the kernel for a port that is free for an IPv4 socket. This replaces only that
choice: it starts a Bazel server and binds the server's port in the same way, which fails if the
helper would have noticed that the port is taken.
"""

import pathlib
import sys

OLD = "    s.bind(('', 0))\n"
NEW = """\
    other_base = tempfile.mkdtemp(dir=self._tests_root)
    self.RunBazel(['--output_base=' + other_base, 'info', 'server_pid'])
    with open(os.path.join(other_base, 'server', 'command_port')) as f:
      address = f.read().strip()
    print('Another Bazel server listens on ' + address)
    s.bind(('', int(address.rsplit(':', 1)[1])))
    print('and its port looks free')
"""

path = pathlib.Path(sys.argv[1])
source = path.read_text()
assert source.count(OLD) == 1
path.write_text(source.replace(OLD, NEW))
