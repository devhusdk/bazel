"""Undoes one part of the change at a time and checks that its tests fail.

    mutations.py BAZEL_CHECKOUT OUT_DIR [NAME...]

The tests that something is NOT shared or made read-only also pass without the change, so running
them with the sources from before it proves nothing. Here each fails once the check it is about is
gone. Others may fail with it; they are printed. Each edit must match the source exactly once.
"""

import importlib.util
import os
import pathlib
import subprocess
import sys

spec = importlib.util.spec_from_file_location(
    "bazel_verdict", pathlib.Path(__file__).with_name("bazel-verdict.py")
)
verdict = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verdict)

SOURCE = (
    "src/main/java/com/google/devtools/build/lib/bazel/repository/cache/LocalRepoContentsCache.java"
)
TARGET = "//src/test/java/com/google/devtools/build/lib/bazel/repository/cache:RepositoryCacheTests"

FILE_CHECK = '''if ((mode & 0222) != 0 || (int) attributes.get("nlink") > 1) {'''
DIR_CHECK = "if ((dirMode & 0222) != 0) {"
UNCHANGED_CHECK = "        if (key == null) {\n          continue;\n        }\n"
LOCKED_CHECK = "if (!create && (sharedContents.key == null || !hasKey(shared, sharedContents.key))) {"

LINK_CHECK = "if (!leased.contains(candidate.id()) && !usedSince(candidate, usedCutoff)) {"
SHARE = "shareIdenticalContents(leases, now.minus(SHARING_MIN_AGE), trashDir);"
LIST_CHECK = "\n              && !usedSince(candidate, usedCutoff)) {"
RECORD_HIT = """    entryOfRepo.put(repoName, candidate.contentsDir());
    if (commandAnalyzes) {"""
RECORD_NO_HIT = RECORD_HIT.replace("(commandAnalyzes)", "(commandAnalyzes && root == null)")
REPOSITORY_TESTS = "//src/test/java/com/google/devtools/build/lib/bazel/repository:RepositoryTests"

# (what is undone, [(old, new), ...], [test that must fail, ...], target if it isn't TARGET)
MUTATIONS = [
    (
        "entries aren't made read-only",
        [("makeReadOnly(cacheRepoDir, fetchedRepoDir.getBaseName(), eventHandler);", "")],
        [
            "moveToCache_readOnly_makesEntryReadOnly",
            "moveToCache_readOnlyFails_leavesEntryWritableAndWarns",
            "gc_deletesReadOnlyEntryThatAnOlderGcFailedToDelete",
        ],
    ),
    (
        "the flag also applies without Unix permissions",
        [
            (
                "path != null && supportsReadOnlyEntries(path);",
                "path != null && (supportsReadOnlyEntries(path) || path != null);",
            )
        ],
        ["readOnlyWithoutUnixPermissions_usesWritableEntries"],
    ),
    (
        "entries are made read-only without the flag",
        [
            (
                "if (readOnly) {\n        // Before the marker file",
                "if (entryDir != null) {\n        // Before the marker file",
            )
        ],
        [
            "moveToCache_notReadOnly_leavesEntryWritable",
            "moveToCache_readOnlyAndWritableEntriesAreSeparate",
        ],
    ),
    (
        "read-only and writable entries are in the same directory",
        [
            (
                '(readOnly ? READ_ONLY_PREFIX : "") + predeclaredInputHash',
                '(readOnly && root == null ? READ_ONLY_PREFIX : "") + predeclaredInputHash',
            )
        ],
        [
            "moveToCache_readOnlyAndWritableEntriesAreSeparate",
            "isLinkedToEntryWithOtherReadOnlySetting",
            "readOnlyEntries_areInDirectoriesThatOlderReleasesSkip",
        ],
    ),
    (
        "read-only entries are where older releases collect entries",
        [('READ_ONLY_PREFIX = "_read_only_";', 'READ_ONLY_PREFIX = "read_only_";')],
        ["readOnlyEntries_areInDirectoriesThatOlderReleasesSkip"],
    ),
    (
        "the targets of symlinks are made read-only",
        [
            (
                "// A symlink has the permissions of its target.\n"
                "        case SYMLINK, UNKNOWN -> {}",
                "case SYMLINK, UNKNOWN -> child.setWritable(false);",
            )
        ],
        ["moveToCache_readOnly_leavesSymlinkTargetsWritable"],
    ),
    (
        "files with other hard links are made read-only",
        [
            (
                '''(isFile && (int) attributes.get("nlink") > 1)''',
                '''(isFile && (int) attributes.get("nlink") < 1)''',
            )
        ],
        ["moveToCache_readOnly_leavesHardlinkedFilesWritable"],
    ),
    (
        "permissions aren't restored when an entry can't be made read-only",
        [
            (
                "setUnixMode(pathAndMode.getKey(), pathAndMode.getValue());",
                "pathAndMode.getKey().isWritable();",
            )
        ],
        ["moveToCache_readOnlyFails_leavesEntryWritableAndWarns"],
    ),
    (
        "a read-only directory isn't made writable before it moves to the trash",
        [
            (
                "if (contentsDir.isDirectory(Symlinks.NOFOLLOW) && !contentsDir.isWritable()) {",
                "if (contentsDir.isDirectory(Symlinks.NOFOLLOW) && !contentsDir.exists()) {",
            )
        ],
        ["gc_deletesReadOnlyEntryThatAnOlderGcFailedToDelete"],
    ),
    (
        "the digest has no permissions",
        [
            ("metadata.writeShort(dirMode & 07555);", "metadata.writeShort(0);"),
            ("metadata.writeShort(mode & 07555);", "metadata.writeShort(0);"),
        ],
        ["gc_readOnly_keepsEntriesThatDifferInPermissionsApart"],
    ),
    (
        "the digest has normalized symlink targets",
        [("child.readSymbolicLinkRaw()", "child.readSymbolicLink().getPathString()")],
        ["gc_readOnly_keepsEntriesApartWhoseSymlinkTargetsOnlyNormalizeToTheSamePath"],
    ),
    (
        "entries with a named pipe are shared",
        [
            (
                "case UNKNOWN -> {\n          return false;\n        }",
                "case UNKNOWN -> metadata.writeByte('u');",
            )
        ],
        ["gc_readOnly_neverSharesAnEntryWithANamedPipe"],
    ),
    (
        "entries with a hard-linked file are shared",
        [(FILE_CHECK, "if ((mode & 0222) != 0) {")],
        ["gc_readOnly_neverSharesAnEntryWithAHardlinkedFile"],
    ),
    (
        "entries that others can write are shared",
        [(FILE_CHECK, '''if ((int) attributes.get("nlink") > 1) {''')],
        ["gc_readOnly_neverSharesContentsThatOthersCanWrite"],
    ),
    (
        "writable entries are shared without the flag",
        [
            ("if (readOnly && !leasesUnreadable) {", "if (!leasesUnreadable) {"),
            (
                '''((int) unixAttributes(path).get("mode") & 0222) == 0''',
                '''((int) unixAttributes(path).get("mode") & 0222) >= 0''',
            ),
            (DIR_CHECK, "if ((dirMode & 0222) < 0) {"),
            (FILE_CHECK, "if (mode < 0) {"),
        ],
        ["gc_notReadOnly_keepsTheContentsInTheEntry"],
    ),
    (
        "a failure to set contents aside ends the garbage collection",
        [
            (
                "sharedContents.key = entry.key();\n      }\n    } catch (IOException e) {",
                "sharedContents.key = entry.key();\n      }\n    } catch (IOException e) {\n"
                "      if (contentsDir != null) {\n        throw new IllegalStateException(e);\n"
                "      }",
            )
        ],
        ["gc_readOnly_keepsTheContentsOfEntriesWhenSharedContentsCannotBeCreated"],
    ),
    (
        "contents aren't moved back when linking them fails",
        [("moveReadOnlyDirectory(ownContents, contentsDir);", "contentsDir.exists();")],
        [
            "gc_readOnly_movesTheContentsBackWhenLinkingThemFails",
            "gc_readOnly_keepsTheContentsOfAnEntryWhenSharedContentsCannotBeTouched",
        ],
    ),
    # Checks that keep other servers and commands safe.
    (
        "entries that a command uses are shared",
        [(LINK_CHECK, "if (!usedSince(candidate, usedCutoff)) {")],
        ["gc_readOnly_keepsTheContentsOfAnEntryThatACommandUses"],
    ),
    (
        "shared contents linked since the count are deleted",
        [
            (
                "if (isLinkedSince(name, countStart)) {",
                "if (isLinkedSince(name, countStart) && name.isEmpty()) {",
            )
        ],
        ["gc_keepsSharedContentsLinkedSinceItStartedToCountLinks"],
    ),
    (
        "shared contents are deleted although an entry can't be read",
        [("if (allReadable) {", "if (allReadable || root != null) {")],
        ["freeSpace_keepsSharedContentsThatAnUnreadableEntryMayLink"],
    ),
    (
        "a lease of one entry doesn't keep the others that share its contents",
        [
            (
                "if (leased.contains(candidate.id())) {\n        return false;",
                "if (leased.contains(candidate.id())) {\n        continue;",
            )
        ],
        ["gc_maxSizeAndFreeSpace_keepAllEntriesOfSharedContentsThatOneLeases"],
    ),
    (
        "smallest entries first",
        [("(Comparator.reverseOrder())", "(Comparator.naturalOrder())")],
        ["gc_readOnly_keepsTheProgressOfAnInterruptedRun"],
    ),
    (
        "digests are never remembered",
        [("if (lines.size() == 3\n", "if (lines.size() == 4\n")],
        [
            "gc_readOnly_hashesAnEntryOnceWhileItIsUnchanged",
            "gc_readOnly_goesOnHashingAnEntryWhereItWasInterrupted",
        ],
    ),
    (
        "digests are remembered after a change",
        [
            (
                '''String key = metadata + " " + tree.changeTimes.hash();''',
                '''String key = metadata + "";''',
            )
        ],
        [
            "gc_readOnly_hashesAnEntryAgainAfterItChanged",
            "gc_readOnly_hashesAnEntryAgainAfterAnOlderDirectoryReplacedOneOfIts",
            "gc_readOnly_neverSharesChangedContentsWithMoreEntries",
            "gc_readOnly_keepsAnEntryThatChangedAfterItWasHashed",
            "gc_readOnly_neverLinksSharedContentsThatChangedAfterTheyWereHashed",
        ],
    ),
    (
        "digests of shared contents are forgotten",
        [
            (
                "ImmutableList.of(SIZE_SUFFIX, CONTENTS_DIGEST_SUFFIX)) {",
                "ImmutableList.of(SIZE_SUFFIX)) {",
            )
        ],
        [
            "gc_readOnly_sharesTheContentsOfIdenticalEntries",
            "gc_readOnly_hashesAnEntryOnceWhileItIsUnchanged",
        ],
    ),
    (
        "the old layout waits for the sharing",
        [
            (
                "    try {\n      collectOldLayout(cutoff, orphanCutoff);",
                f"    {SHARE}\n    try {{\n      collectOldLayout(cutoff, orphanCutoff);",
            )
        ],
        ["gc_readOnly_collectsTheOldLayoutEvenIfItNeverFinishesHashing"],
    ),
    (
        "the limit on the size waits for the sharing",
        [
            (
                "if (maxSize > 0) {\n        collectLeastRecentlyUsed",
                f"if (maxSize > 0) {{\n        {SHARE}\n"
                "        collectLeastRecentlyUsed",
            )
        ],
        ["gc_readOnly_limitsTheSizeEvenIfItNeverFinishesHashing"],
    ),
    # Checks that keep entries from getting shared contents that something wrote to.
    (
        "entries are only checked before the lock is taken",
        [("if (!hasKey(contentsDir, entry.key())) {", "if (entry == null) {")],
        ["gc_readOnly_keepsAnEntryThatChangedAfterItWasHashed"],
    ),
    (
        "shared contents are only checked before the lock is taken",
        [(LOCKED_CHECK, "if (!create && !shared.isDirectory(Symlinks.NOFOLLOW)) {")],
        [
            "gc_readOnly_keepsTheContentsOfEntriesWhenSharedContentsAppearWritable",
            "gc_readOnly_neverLinksSharedContentsThatChangedAfterTheyWereHashed",
        ],
    ),
    (
        "changed or writable shared contents are linked",
        [
            (UNCHANGED_CHECK, ""),
            (LOCKED_CHECK, "if (!create && !shared.isDirectory(Symlinks.NOFOLLOW)) {"),
        ],
        [
            "gc_readOnly_neverSharesWritableContentsWithMoreEntries",
            "gc_readOnly_neverSharesChangedContentsWithMoreEntries",
        ],
    ),
    (
        "shared contents that no entry links stay",
        [
            (
                "deleteUnusedSharedContents(leases, trashDir);",
                "if (maxAge == null) {\n        deleteUnusedSharedContents(leases, trashDir);\n"
                "      }",
            )
        ],
        [
            "gc_readOnly_deletesSharedContentsThatACrashLeftWritable",
            "gc_readOnly_recoversFromACrashBetweenMovingContentsAndLinkingThem",
        ],
    ),
    (
        "contents aren't moved back when they can't be made read-only",
        [
            (
                "if (moved) {\n          target.renameTo(dir);",
                "if (moved && dir == null) {\n          target.renameTo(dir);",
            )
        ],
        ["gc_readOnly_movesTheContentsBackWhenTheyCannotBeMadeReadOnlyAgain"],
    ),
    # What the stack adds to the changes in it.
    (
        "recently used entries are shared",
        [(LIST_CHECK, ") {"), (LINK_CHECK, "if (!leased.contains(candidate.id())) {")],
        [
            "gc_readOnly_keepsTheContentsOfAnEntryForTwoHoursAfterItsLastUse",
            "gc_readOnly_keepsTheContentsOfAnEntryUsedSinceItWasHashed",
        ],
    ),
    (
        "the last use is only checked before the entry is hashed",
        [(LINK_CHECK, "if (!leased.contains(candidate.id())) {")],
        ["gc_readOnly_keepsTheContentsOfAnEntryUsedSinceItWasHashed"],
    ),
    (
        "directories of the cache that are symlinks are followed",
        [
            (
                "dir.isDirectory(Symlinks.NOFOLLOW)) {\n      return true;",
                "dir.isDirectory()) {\n      return true;",
            )
        ],
        [
            "gc_deletesAndMovesNothingThroughATrashThatIsASymlink",
            "gc_deletesNothingInASharedContentsDirThatIsASymlink",
        ],
    ),
    (
        "entries are sorted by mtimes that change",
        [
            (
                """            .map(repo -> new SortedRepo(repo, isQueryOnly(repo), lastAnalyzedNanos(repo)))
            .sorted(
                comparing(SortedRepo::queryOnly)
                    .thenComparing(comparingLong(SortedRepo::lastAnalyzedNanos).reversed()))
            .map(SortedRepo::repo)
""",
                """            .sorted(
                comparing(LocalRepoContentsCache::isQueryOnly)
                    .thenComparing(
                        comparingLong(LocalRepoContentsCache::lastAnalyzedNanos).reversed()))
""",
            )
        ],
        ["gc_sortsEntriesThatOtherServersTouchMeanwhile"],
    ),
    (
        "the trash is only deleted at the end",
        [
            (
                """    // for long enough to finish still frees disk space.
    deleteTrash(trashDir, stagedMarkerCutoff);
""",
                "",
            )
        ],
        ["gc_deletesTheTrashOfAnInterruptedGcFirst"],
    ),
    (
        "entries of queries stay as long as others",
        [("now.minus(QUERY_ONLY_MAX_AGE)", "cutoff")],
        [
            "gc_deletesEntriesOnlyQueriesUsedAfterADay",
            "gc_deletesOnlyTheLinkOfAnEntryOnlyQueriesUsed",
        ],
    ),
    (
        "a build's use of an entry isn't recorded",
        [(RECORD_HIT, RECORD_NO_HIT)],
        ["useIdenticalEntry_ofABuildKeepsAnEntryOfAQueryWithSharedContents"],
    ),
    (
        "a build's use of an entry isn't recorded (fetches)",
        [(RECORD_HIT, RECORD_NO_HIT)],
        ["fetch_ofABuildKeepsTheEntryThatAQueryOfAnotherServerAdded"],
        REPOSITORY_TESTS,
    ),
    (
        "an entry without contents replaces an older identical one",
        [
            (
                """                // Left by a garbage collection that died while it made the entry share its
                // contents.
                || !candidate.contentsDir().isDirectory())) {""",
                ")) {",
            )
        ],
        ["gc_keepsAnEntryInsteadOfANewerIdenticalOneWithoutContents"],
    ),
    (
        "warning: a disk smaller than the limit isn't noticed",
        [("if (totalSpace > 0 && minFreeSpace > totalSpace) {", "if (totalSpace < 0) {")],
        ["freeSpaceWarning_ifTheDiskIsSmallerThanTheLimit"],
    ),
    (
        "warning: missing space isn't noticed",
        [("spaceShortage = new SpaceShortage(path, minFreeSpace, missing);", "spaceShortage = null;")],
        ["freeSpaceWarning_ifGarbageCollectionCannotFreeEnough"],
    ),
    (
        "warning: also if enough was freed",
        [("if (missing > 0) {\n      spaceShortage", "if (minFreeSpace > 0) {\n      spaceShortage")],
        ["freeSpaceWarning_notIfGarbageCollectionFreedEnough"],
    ),
    (
        "warning: about another cache",
        [("        && shortage.path().equals(path)\n", "")],
        ["freeSpaceWarning_isAboutTheCurrentCache"],
    ),
    (
        "warning: only about the first of two caches",
        [
            (
                "if (warning.equals(lastSpaceWarning)) {",
                "if (lastSpaceWarning != null && lastSpaceWarning.minFreeSpace() == minFreeSpace) {",
            )
        ],
        ["freeSpaceWarning_isAboutTheCurrentCache"],
    ),
    (
        "warning: forgotten when a command sets the default path first",
        [
            (
                "    this.path = path;\n    this.root = path == null",
                "    if (!Objects.equals(path, this.path)) {\n      spaceShortage = null;\n"
                "      lastSpaceWarning = null;\n    }\n"
                "    this.path = path;\n    this.root = path == null",
            )
        ],
        ["freeSpaceWarning_customPath_isGivenByTheNextCommandOnly"],
    ),
    (
        "warning: although space has become free since",
        [("return usableSpace.of(root) < minFreeSpace;", "return usableSpace.of(root) >= 0;")],
        ["freeSpaceWarning_notIfTheUserHasFreedSpaceSince"],
    ),
    (
        "trash: an entry is deleted without looking for interrupts",
        [
            (
                "        deleteTreeInterruptibly(trashEntry);\n      } catch (IOException e) {\n"
                "        // Another garbage collection may be deleting it.",
                "        trashEntry.deleteTree();\n      } catch (IOException e) {\n"
                "        // Another garbage collection may be deleting it.",
            )
        ],
        ["deletingTheTrash_isInterruptedWithinAnEntry"],
    ),
    (
        "trash: an entry that is a symlink is followed",
        [("if (tree.isDirectory(Symlinks.NOFOLLOW)) {", "if (tree.isDirectory()) {")],
        ["deletingTheTrash_deletesProtectedDirectoriesButNoSymlinkTargets"],
    ),
    (
        "trash: symlinks in an entry are followed",
        [
            (
                """      if (dirent.getType() != Dirent.Type.DIRECTORY) {
        continue;
      }
      if (Thread.interrupted()) {""",
                """      if (!dir.getChild(dirent.getName()).isDirectory()) {
        continue;
      }
      if (Thread.interrupted()) {""",
            )
        ],
        ["deletingTheTrash_deletesProtectedDirectoriesButNoSymlinkTargets"],
    ),
]


def mutate(source, edits):
    for old, new in edits:
        if source.count(old) != 1:
            raise ValueError(f"{source.count(old)} matches of {old!r}")
        source = source.replace(old, new)
    return source


def check(checkout, events_path, must_fail, target):
    """Runs the tests and returns the problems and the other tests that failed."""
    command = ["bazel", "test", "--test_output=errors", "--build_tests_only"]
    command += [f"--build_event_json_file={events_path}", target]
    code = subprocess.run(command, cwd=checkout, check=False).returncode
    events = verdict.Events(events_path)
    problems = []
    if not code == events.exit_code == 3 or not events.complete:
        problems.append(f"exit code {code}, in the events {events.exit_code}, expected 3")
    runs, unclear = verdict.failures_by_run(events.results.get(target, []))
    problems += unclear
    failed = {case.rsplit("#", 1)[-1] for cases in runs.values() for case in cases}
    problems += [f"{case} did not fail" for case in must_fail if case not in failed]
    return problems, sorted(failed - set(must_fail))


def main(checkout, out_dir, *names):
    path = pathlib.Path(checkout, SOURCE)
    original = path.read_text(encoding="utf-8")
    # All of them first, so that a typo in the last one shows at once.
    mutated = [
        (name, mutate(original, edits), fail, target[0] if target else TARGET)
        for name, edits, fail, *target in MUTATIONS
        if not names or name in names
    ]
    if names and len(mutated) != len(names):
        raise ValueError(f"unknown names in {names}")
    lines = []
    red = 0
    for number, (name, source, must_fail, target) in enumerate(mutated):
        print(f"::group::{name}", flush=True)
        path.write_text(source, encoding="utf-8")
        try:
            events_path = pathlib.Path(out_dir, f"{number}.json")
            problems, others = check(checkout, events_path, must_fail, target)
        except (OSError, ValueError, KeyError) as error:
            problems, others = [f"can't read the events: {error!r}"], []
        print("::endgroup::", flush=True)
        red += bool(problems)
        lines.append(f"{'PROBLEM' if problems else 'ok'}: {name}: {', '.join(must_fail)}")
        lines += [f"  {problem}" for problem in problems]
        if others:
            lines.append(f"  also failed: {', '.join(others)}")
        print("\n".join(lines[-3:]), flush=True)
    path.write_text(original, encoding="utf-8")
    lines.append(f"{'RED' if red else 'GREEN'}: {len(mutated)} mutations, {red} with problems")
    print("\n".join(lines))
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary, "a", encoding="utf-8") as file:
            file.write("\n" + "".join(f"    {line}\n" for line in lines) + "\n")
    return 1 if red else 0


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:]))
