"""Times build_data_writer.ps1 of rules_python 1.9.3 under different environments."""
import os, subprocess, sys, time
E = os.environ
T = sys.argv[1]
os.makedirs(T, exist_ok=True)
act = {'OUTPUT': T + '/out.txt', 'TARGET': '//foo', 'CONFIG_MODE': 'TARGET', 'STAMPED': 'FALSE',
       'INFO_FILE': '', 'VERSION_FILE': '', 'TMP': T, 'TEMP': T}
def pick(*ks): return {k: E[k] for k in ks if k in E}
V = {
  'action env as in Bazel': {},
  '+SYSTEMROOT': pick('SYSTEMROOT'),
  '+SYSTEMROOT LOCALAPPDATA': pick('SYSTEMROOT', 'LOCALAPPDATA'),
  '+SYSTEMROOT USERPROFILE': pick('SYSTEMROOT', 'USERPROFILE'),
  '+SYSTEMROOT PATH': pick('SYSTEMROOT', 'PATH'),
  '+SYSTEMROOT, only the system modules': {**pick('SYSTEMROOT'), 'PSModulePath': r'C:\Windows\system32\WindowsPowerShell\v1.0\Modules'},
  'everything': dict(E),
}
print('PSModulePath', E.get('PSModulePath'))
PS = r'C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe'
for r in (1, 2):
  for n, v in V.items():
    for s in ('orig', 'noacl', 'empty'):
      t = time.time()
      p = subprocess.run([PS, '-ExecutionPolicy', 'Bypass', '-File', 'proof/ps/%s.ps1' % s],
                         env={**v, **act}, capture_output=True, text=True, errors='replace')
      print('SUMMARY %d %6.1fs exit %d %-6s %s %s' % (r, time.time() - t, p.returncode, s, n, p.stderr.strip()[:160].replace('\n', ' ')), flush=True)
