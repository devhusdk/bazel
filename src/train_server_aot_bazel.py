#!/usr/bin/python3 -I
#
# Copyright 2026 The Bazel Authors. All rights reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""The bazel that src/train_server_aot.sh puts on PATH.

Runs the real one, but stops the shared build of `dx check` after TRAIN_LIMIT
seconds or when the disk is nearly full, and runs no tests.
"""

import os
import shutil
import signal
import subprocess
import sys
import time

args = sys.argv[1:]
mine = os.path.dirname(os.path.abspath(__file__))
os.environ["PATH"] = os.pathsep.join(
    d for d in os.environ["PATH"].split(os.pathsep) if d != mine
)
verb = next((a for a in args if not a.startswith("-")), "")
if verb in ("test", "coverage"):
  sys.exit("The training stops before " + verb)

start = time.monotonic()
bazel = subprocess.Popen([os.environ["TRAIN_BAZEL"], *args])
# dx names the profile of its shared build <...>-build.json.gz.
if verb == "build" and any("-build.json" in a for a in args):
  while bazel.poll() is None:
    time.sleep(2)
    if (
        time.monotonic() - start > float(os.environ["TRAIN_LIMIT"])
        or shutil.disk_usage(os.environ["TRAIN_BASE"]).free < 15e9
    ):
      bazel.send_signal(signal.SIGINT)
      break
status = bazel.wait()
sys.exit(status if status >= 0 else 128 - status)
