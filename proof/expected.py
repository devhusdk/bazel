"""What the tests of each step must show. Each part in a "failed" list is in the message of one failure."""

LAUNCHER_TEST = "//src/tools/launcher:launcher_test"
UTIL_TEST = "//src/tools/launcher/util:util_test"
PYTHON_TEST = "//src/test/py/bazel:launcher_test"


def python_case(name, java):
    return f"LauncherTest.testWindowsJavaLauncherNonAsciiClasspathInFlagfile (name={name!r}, java={java!r})"


CAFE, SO, QUOTE = "caf\u00e9", "\u30bd", "\uff02"
# Bazel's java.exe and the one of the toolchain.
UTF8_CASES = [python_case(name, "UTF-8") for name in (CAFE, SO, QUOTE)]
SYSTEM_CASES = [python_case(name, "system code page") for name in (CAFE, SO, QUOTE)]

STEPS = {
    "change": {
        LAUNCHER_TEST: {
            "run": [
                "LauncherCodePageTest.UsesSystemCodePageByDefault",
                "LauncherCodePageTest.PrefersManifestWithoutLanguage",
                "LauncherCodePageTest.FindsManifestInEnglishOnly",
                "LauncherCodePageTest.TreatsManifestInOtherLanguageLikeWindows",
                "LauncherCodePageTest.ReadsManifestOfLongExePath",
            ],
            "failed": {},
        },
        UTIL_TEST: {
            "run": [
                "LaunchUtilTest.EncodeForJavaFlagfileTest",
                "LaunchUtilTest.EncodeForJavaFlagfileDoublesTrailingBackslashByte",
                "LaunchUtilTest.EncodeForJavaFlagfileRejectsMissingCharacters",
            ],
            "failed": {},
        },
        PYTHON_TEST: {"run": UTF8_CASES + SYSTEM_CASES, "failed": {}},
    },
    "encoding": {
        LAUNCHER_TEST: {
            "run": ["LauncherCodePageTest.UsesSystemCodePageByDefault"],
            "failed": {
                "LauncherCodePageTest.PrefersManifestWithoutLanguage": ["GetAnsiCodePageOf(exe)"],
                "LauncherCodePageTest.FindsManifestInEnglishOnly": ["GetAnsiCodePageOf(exe)"],
                "LauncherCodePageTest.ReadsManifestOfLongExePath": ["GetAnsiCodePageOf(exe)"],
            },
        },
        UTIL_TEST: {
            "run": ["LaunchUtilTest.EncodeForJavaFlagfileTest"],
            "failed": {
                # Code pages 932, 936 and 950.
                "LaunchUtilTest.EncodeForJavaFlagfileDoublesTrailingBackslashByte": ["result"] * 3,
                "LaunchUtilTest.EncodeForJavaFlagfileRejectsMissingCharacters": ["Actual: true"] * 4,
            },
        },
    },
    # The launcher before the change always writes UTF-8. On code page 1252, java.exe reads the first path
    # wrongly, and there is no error for the other two.
    "before": {
        PYTHON_TEST: {
            "run": UTF8_CASES,
            "failed": dict(zip(SYSTEM_CASES, [["['false'] != ['true']"], ["0 != 1"], ["0 != 1"]])),
        },
    },
}
