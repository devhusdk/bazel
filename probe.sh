#!/bin/bash
addr=2001:4860:4860::8888
state() {
  echo "=== $1"
  echo "--- netstat -rn -f inet6 (default lines)"; netstat -rn -f inet6 | grep '^default'
  echo "--- route -n get -inet6 $addr"; route -n get -inet6 $addr 2>/tmp/err; echo "exit $?"; echo "stderr: $(cat /tmp/err)"
  if (exec 3<>/dev/udp/$addr/53) 2>/tmp/err; then r=yes; else r="no: $(cat /tmp/err)"; fi
  echo "RESULT $1: bash /dev/udp: $r"
  python3 - $addr <<'P'
import socket, sys
try:
  with socket.socket(socket.AF_INET6, socket.SOCK_DGRAM) as s:
    s.connect((sys.argv[1], 53)); print("RESULT python connect: yes")
except OSError as e: print("RESULT python connect: no:", e)
P
}
echo "bash $BASH_VERSION"
echo "=== full table"; netstat -rn -f inet6
state "as it is"
sudo ifconfig lo0 inet6 2001:db8::1 prefixlen 64 alias
sudo route -n add -inet6 default 2001:db8::1
state "with a usable default route"
sudo route -n delete -inet6 default
for i in $(netstat -rn -f inet6 | awk '/^default/{print $NF}'); do sudo route -n delete -inet6 default -ifscope "$i"; done
state "without a default route"
exit 0
