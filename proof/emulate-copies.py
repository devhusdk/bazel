import sys,os
f='src/main/java/com/google/devtools/build/lib/unix/UnixFileSystem.java'
s=open(f).read()
a='''  public boolean supportsSymbolicLinksNatively(PathFragment path) {
    return true;
  }
'''
assert a in s
s=s.replace(a,'''  public boolean supportsSymbolicLinksNatively(PathFragment path) {
    return !path.getPathString().contains(".runfiles");
  }
''')
a='''      throws IOException {
    var comp = Blocker.begin();
    try {
      run(() -> NativePosixFiles.symlink('''
assert s.count(a)==1
s=s.replace(a,'''      throws IOException {
    // MEASUREMENT ONLY: like Windows without --windows_enable_symlinks.
    if (!supportsSymbolicLinksNatively(linkPath)) {
      PathFragment target =
          targetFragment.isAbsolute()
              ? targetFragment
              : linkPath.getParentDirectory().getRelative(targetFragment);
      FileStatus stat = statIfFound(target, /* followSymlinks= */ true);
      if (stat != null && stat.isFile()) {
        java.nio.file.Files.copy(
            java.nio.file.Path.of(target.getPathString()),
            java.nio.file.Path.of(linkPath.getPathString()));
        return;
      }
    }
    var comp = Blocker.begin();
    try {
      run(() -> NativePosixFiles.symlink(''')
open(f,'w').write(s)
n=0
for f in ['src/main/java/com/google/devtools/build/lib/analysis/actions/SymlinkTreeAction.java','src/main/java/com/google/devtools/build/lib/analysis/RunfilesSupport.java']:
    s=open(f).read(); n+=s.count('OS.getCurrent() == OS.WINDOWS')
    open(f,'w').write(s.replace('OS.getCurrent() == OS.WINDOWS','OS.getCurrent() != OS.DARWIN'))
print(n)
