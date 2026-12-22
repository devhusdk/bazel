"""Makes the wait for an empty repo contents cache report what the server did.

It waits up to a minute instead of 5 seconds, prints how long it took and the
server's log of the check, and still fails after 5 seconds.
"""

import re
import sys

NEW = '''  def sleepUntilCacheEmpty(self):
    start = time.monotonic()
    while time.monotonic() - start < 60:
      try:
        if not self.hasCacheEntry():
          break
      except FileNotFoundError:
        # The server deleted a directory between two calls.
        continue
      # Like the original, so that this disturbs the server as little.
      time.sleep(0.5)
    elapsed = time.monotonic() - start
    empty = not self.hasCacheEntry()
    print('MEASURED %s empty=%s after %.2f s' % (self.id(), empty, elapsed))
    for top, dirs, files in os.walk(self.repo_contents_cache):
      for name in dirs + files:
        path = os.path.join(top, name)
        try:
          print('LEFT %s mtime=%.1f' % (path, os.lstat(path).st_mtime))
        except OSError as e:
          print('LEFT %s %r' % (path, e))
    _, stdout, _ = self.RunBazel(['info', 'server_log'])
    self.RunBazel(['shutdown'])
    with open(stdout[0], encoding='utf-8', errors='replace') as f:
      lines = f.read().splitlines()
    for i, line in enumerate(lines):
      if re.search(
          'epo contents cache|idle task|Could not|Exception|exit code|'
          'AccessDenied|FileSystemException|Running command|bytes are',
          line,
      ):
        print('SERVER ' + line[:400])
    sys.stdout.flush()
    if elapsed > 5:
      self.fail('repo contents cache still not empty after 5 seconds')

'''

path = sys.argv[1]
with open(path, newline='') as f:
  text = f.read()
text, count = re.subn(
    r'  def sleepUntilCacheEmpty\(self\):\n.*?\n\n(?=  def )',
    lambda _: NEW,
    text,
    flags=re.S,
)
assert count == 1, count
text, count = re.subn(r'^import os\n', 'import os\nimport re\nimport sys\n', text, flags=re.M)
assert count == 1, count
with open(path, 'w', newline='') as f:
  f.write(text)
