"""Runs a Python integration test of a Bazel tree with a given binary and prints where its time goes.

usage: times.py <tree> <bazel binary> <test module> <output dir> [test methods]
"""
import collections
import gzip
import importlib
import json
import os
import sys
import time

tree, binary, module, out = sys.argv[1:5]
tree, binary, out = map(os.path.abspath, (tree, binary, out))
os.makedirs(os.path.join(out, 't'), exist_ok=True)
manifest = os.path.join(out, 'MANIFEST')
with open(manifest, 'w', encoding='utf-8', newline='\n') as f:
  for k, v in [
      ('io_bazel/src/bazel', binary),
      (
          'io_bazel/src/test/tools/bzlmod/MODULE.bazel.lock',
          os.path.join(tree, 'src/test/tools/bzlmod/MODULE.bazel.lock'),
      ),
  ]:
    f.write(k + ' ' + v.replace('\\', '/') + '\n')
os.environ['RUNFILES_MANIFEST_FILE'] = manifest
os.environ['RUNFILES_MANIFEST_ONLY'] = '1'
os.environ.pop('RUNFILES_DIR', None)
os.environ['TEST_TMPDIR'] = os.path.join(out, 't')
sys.path.insert(0, tree)
from src.test.py.bazel import test_base  # pylint: disable=g-import-not-at-top

rows = []  # method, command, seconds, {profile phase: seconds}, {span: seconds}
profile = os.path.join(out, 'profile.gz')


def ReadProfile():
  try:
    with gzip.open(profile, 'rt', encoding='utf-8') as f:
      events = json.load(f)['traceEvents']
  except (OSError, ValueError):
    return {}, []
  marks = sorted(
      (e['ts'], e['name'])
      for e in events
      if e.get('cat') == 'build phase marker'
  )
  end = max((e['ts'] + e.get('dur', 0) for e in events if 'ts' in e), default=0)
  phases = {
      n: (nxt - ts) / 1e6
      for (ts, n), nxt in zip(marks, [m[0] for m in marks[1:]] + [end])
  }
  spans = sorted(
      (
          (e['dur'] / 1e6, e.get('cat', ''), e['name'])
          for e in events
          if e.get('dur', 0) > 700000
      ),
      reverse=True,
  )
  return phases, spans[:14]


if os.environ.get('NO_REPO_CONTENTS_CACHE'):
  test_base.TestBase.UsePrivateRepoContentsCache = lambda self: None

run = test_base.TestBase.RunBazel


def RunBazel(self, args, *a, **k):
  args = list(args)
  shown = args
  if args[0] in ('build', 'test'):
    if os.path.exists(profile):
      os.remove(profile)
    args = [args[0], '--profile=' + profile] + args[1:]
  start = time.monotonic()
  try:
    return run(self, args, *a, **k)
  finally:
    took = time.monotonic() - start
    phases, spans = ReadProfile() if args is not shown and args[0] in (
        'build', 'test') else ({}, [])
    rows.append((self._testMethodName, ' '.join(shown), took))
    print(
        '  %6.1fs %s | %s'
        % (
            took,
            ' '.join(shown)[:70],
            ', '.join('%s %.1f' % p for p in phases.items() if p[1] >= 0.1),
        ),
        flush=True,
    )
    for dur, cat, name in spans:
      print('            %6.1fs [%s] %s' % (dur, cat, name[:110]), flush=True)


test_base.TestBase.RunBazel = RunBazel

for name in ('setUp', 'tearDown'):

  def Wrap(f, name=name):
    def Timed(self):
      start = time.monotonic()
      if name == 'setUp':
        self._times_start = start
        print('== ' + self._testMethodName, flush=True)
      f(self)
      if name == 'tearDown':
        print(
            '== %s total %.1fs' % (self._testMethodName, time.monotonic() - self._times_start),
            flush=True,
        )
        totals[self._testMethodName] = time.monotonic() - self._times_start

    return Timed

  setattr(test_base.TestBase, name, Wrap(getattr(test_base.TestBase, name)))

totals = {}
test = importlib.import_module(module)
for n, v in list(vars(test).items()):
  if isinstance(v, type) and issubclass(v, test_base.TestBase):
    globals()[n] = v
del n, v
sys.argv = [sys.argv[0]] + sys.argv[5:]
try:
  test_base.absltest.main()
finally:
  kinds = collections.Counter()
  for _, c, s in rows:
    kinds[c.split()[0]] += s
  print('SUMMARY total %.1fs; bazel %s; rest %.1fs' % (
      sum(totals.values()),
      ', '.join('%s %.1f' % x for x in kinds.most_common()),
      sum(totals.values()) - sum(kinds.values()),
  ))
  for n, s in sorted(totals.items()):
    print('SUMMARY %7.1fs %s' % (s, n))
