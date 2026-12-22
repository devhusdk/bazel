# Adds a pause after the three errors of the fake servers in ByteStreamUploaderTest.
set -e
test=src/test/java/com/google/devtools/build/lib/remote/ByteStreamUploaderTest.java
error='^ {18}streamObserver\.onError\(Status\.DEADLINE_EXCEEDED\.asException\(\)\);$'
[[ $(grep -cE "$error" "$test") == 3 ]]
sed -i -E "s/$error/&\n                  java.util.concurrent.locks.LockSupport.parkNanos(300_000_000L);/" "$test"
[[ $(grep -c 'LockSupport.parkNanos(300_000_000L);' "$test") == 3 ]]
