#!/usr/bin/env bash
# Tests one commit in the checkout in the current directory:
#
#     arm.sh SHA [--base REF] [--without FILE | --edit FILE SED_SCRIPT] TARGET... [-- VERDICT_ARGS...]
#
# --without puts FILE back to its content at REF, by default the parent of the commit; the tests of the commit
# stay. --edit changes FILE with sed instead.
set -euo pipefail
proof=$(cd "$(dirname "$0")" && pwd)
sha=$1
base=$sha^
shift
git checkout -q -f --detach "$sha"
while [[ "$1" == --* ]]; do
  case "$1" in
    --base)
      base=$2
      shift 2
      ;;
    --without)
      git restore --source="$base" -- "$2"
      shift 2
      ;;
    --edit)
      sed -i "$3" "$2"
      shift 3
      ;;
    *)
      echo "unknown: $1" >&2
      exit 1
      ;;
  esac
  # An arm that undoes nothing proves nothing.
  if [[ "$1" != --* ]] && git diff --quiet; then
    echo "nothing changed" >&2
    exit 1
  fi
done
git diff --stat
# Maven Central often answers "429 Too Many Requests".
printf '%s\n' \
  'rewrite (repo1.maven.org)/maven2/(.*) https://maven-central.storage-download.googleapis.com/maven2/$2' \
  'rewrite (repo1.maven.org)/(.*) https://$1/$2' >> bazel_downloader.cfg
targets=()
while (($#)) && [[ "$1" != -- ]]; do
  targets+=("$1")
  shift
done
if (($#)); then shift; fi
startup=()
if [[ "$RUNNER_OS" == Windows ]]; then
  startup=(--output_user_root=C:/b)
fi
events=$(mktemp "$RUNNER_TEMP/events.XXXXXX")
code=0
bazel ${startup[@]+"${startup[@]}"} test --test_output=errors --keep_going --build_tests_only --verbose_failures \
  --build_event_json_file="$events" "${targets[@]}" || code=$?
python3 "$proof/bazel-verdict.py" "$events" "$code" "${targets[@]}" "$@"
