#!/bin/bash
# Runs the product's own shell, Java and Python route checks in each route state.
# Fails if an answer is wrong or the three disagree.
addr=2001:4860:4860::8888
raw=https://raw.githubusercontent.com/devhusdk/bazel
src=fc6b710cfd8b2ccf1785d14c6c9682090e588330
py=210ef76aafcad9d762cf87fceb04006b1f3b2351
work=$(mktemp -d)
bad=0

# The checks are cut out of the product files, so they can't differ from them.
curl -sSfL -o "$work/testenv.sh" "$raw/$src/src/test/shell/testenv.sh" || exit 1
curl -sSfL -o "$work/Setup.java" "$raw/$src/src/test/java/com/google/devtools/build/lib/blackbox/bazel/DefaultToolsSetup.java" || exit 1
curl -sSfL -o "$work/test_base.py" "$raw/$py/src/test/py/bazel/test_base.py" || exit 1
sed -n '/^function has_ipv6_default_route()/,/^}/p' "$work/testenv.sh" > "$work/check.sh"
{
  echo 'import java.io.IOException;'
  echo 'import java.net.InetSocketAddress;'
  echo 'import java.net.StandardProtocolFamily;'
  echo 'import java.nio.channels.DatagramChannel;'
  echo 'public class Check {'
  sed -n '/^  private static boolean hasIpv6DefaultRoute()/,/^  }/p' "$work/Setup.java"
  echo '  public static void main(String[] args) {'
  echo '    System.out.println(hasIpv6DefaultRoute() ? "yes" : "no");'
  echo '  }'
  echo '}'
} > "$work/Check.java"
{
  echo 'import socket'
  sed -n '/^def _HasIpv6DefaultRoute()/,/^class /p' "$work/test_base.py" | sed '$d'
  echo 'print("yes" if _HasIpv6DefaultRoute() else "no")'
} > "$work/check.py"
. "$work/check.sh"
cat "$work/check.sh" "$work/Check.java" "$work/check.py"
echo "bash $BASH_VERSION"; java -version 2>&1; python3 --version

# state NAME EXPECTED: EXPECTED is yes, no or any (the three only have to agree).
state() {
  echo "=== $1"
  show_routes
  local s j p
  if has_ipv6_default_route; then s=yes; else s=no; fi
  j=$(java "$work/Check.java") || j=error
  p=$(python3 "$work/check.py") || p=error
  local result=ok
  if [[ $s != "$j" || $s != "$p" || ( $2 != any && $s != "$2" ) ]]; then result=WRONG; bad=1; fi
  echo "RESULT $1: shell $s, java $j, python $p, expected $2: $result"
}
setup_failed() { echo "SETUP FAILED: $1"; bad=1; }

show_routes() {
  netstat -rn -f inet6
  echo "--- route -n get -inet6 $addr"; route -n get -inet6 "$addr" 2>&1
}
# --- macOS route states
state "as it is" any

sudo ifconfig lo0 inet6 2001:db8::1 prefixlen 64 alias
sudo route -n add -inet6 default 2001:db8::1 || setup_failed "could not add the default route"
state "usable default route" yes

sudo route -n delete -inet6 default
sudo ifconfig lo0 inet6 2001:db8::1 delete
for i in $(netstat -rn -f inet6 | awk '/^default/{print $NF}'); do
  sudo route -n delete -inet6 default -ifscope "$i"
done
netstat -rn -f inet6 | grep -q '^default' && setup_failed "a default route is left"
netstat -rn -f inet6 | grep -q '^fe80' || setup_failed "no link-local route"
state "link-local only" no

for i in $(ifconfig -l); do
  for a in $(ifconfig "$i" | awk '$1 == "inet6" && $2 ~ /^fe80/ {print $2}'); do
    sudo ifconfig "$i" inet6 "$a" delete
  done
done
netstat -rn -f inet6 | grep -q '^fe80' && setup_failed "a link-local route is left"
state "no route" no

exit $bad
