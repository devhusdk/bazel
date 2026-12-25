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
PS = r'C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe'
def run(tag, s, v):
  open(T + '/i.txt', 'w').write('A 1\nB 2\n')
  t = time.time()
  p = subprocess.run([PS, '-ExecutionPolicy', 'Bypass', '-File', 'proof/ps/%s.ps1' % s],
                     env={**v, **act, 'INFO_FILE': T + '/i.txt'}, capture_output=True, text=True, errors='replace')
  acl = subprocess.run(['icacls', T.replace('/', '\\') + '\\out.txt'], capture_output=True, text=True).stdout
  print('SUMMARY %6.1fs exit %d %-6s %s | %r | everyone=%s | %s' % (time.time() - t, p.returncode, s, tag,
        open(T + '/out.txt', 'rb').read(), 'Everyone' in acl, p.stderr.strip()[:160]), flush=True)
root = pick('SYSTEMROOT')
for k in E:
  if k.upper().startswith('PS'): print('SUMMARY', k, E[k])
for r in (1, 2, 3):
  for s in ('orig', 'import', 'net'): run('action env', s, root)
for k in sorted(E):
  if k.upper().startswith(('PSM', 'PROGRAM', 'COMMONPROGRAM', 'PATHEXT', 'ALLUSERS', 'APPDATA', 'WINDIR', 'SYSTEMDRIVE')):
    run('+' + k, 'orig', {**root, k: E[k]})
for k in sorted(E):
  if k.upper().startswith('PSM'): run('all but ' + k, 'orig', {a: b for a, b in E.items() if a != k})
