"""Prints one line per repeat of a test case, and exits with 1 unless all of them passed.

Usage: repeats.py NAME EVENTS EXIT_CODE CLASS.METHOD REPEATS

A repeat passed only if its test.xml says that the case ran and didn't fail. For a repeat that
failed, the lines about direct memory and the stack below the first of them follow.
"""

import json
import os
import pathlib
import re
import sys
import urllib.parse
import urllib.request
import xml.etree.ElementTree

DIRECT_MEMORY = re.compile(r"Cannot reserve \d+ bytes of direct buffer memory")
# The test strips the lines that Bazel prints.
STACK_LINE = re.compile(r"^\s*at |^Caused by: |^\s*\.\.\. \d+ more")


def path_of(uri):
    return pathlib.Path(urllib.request.url2pathname(urllib.parse.urlparse(uri).path))


def read_results(event_file):
    """Returns the result of each repeat, and Bazel's exit code."""
    results, exit_code = {}, None
    with open(event_file, encoding="utf-8") as lines:
        for line in lines:
            event = json.loads(line)
            event_id = event.get("id", {})
            if "testResult" in event_id and "testResult" in event:
                results[event_id["testResult"].get("run", 1)] = event["testResult"]
            elif "buildFinished" in event_id and "finished" in event:
                exit_code = event["finished"].get("exitCode", {}).get("code", 0)
    return results, exit_code


def problem_in(xml_file, case_name):
    """Returns why the case didn't pass, or None, and its duration."""
    ran = []
    for case in xml.etree.ElementTree.parse(xml_file).iter("testcase"):
        class_name = case.get("classname", "").rsplit(".", 1)[-1]
        if f"{class_name}.{case.get('name')}" == case_name:
            ran.append(case)
    if len(ran) != 1:
        return f"the case ran {len(ran)} times", "?"
    [case] = ran
    if case.find("skipped") is not None or case.get("status") == "notrun":
        return "the case was skipped", "?"
    problems = case.findall("failure") + case.findall("error")
    if not problems:
        return None, case.get("time")
    message = " ".join((problems[0].get("message") or problems[0].text or "no message").split())
    return message if len(message) <= 400 else f"{message[:200]} ... {message[-200:]}", case.get("time")


def direct_memory_lines(log):
    """Returns the lines about direct memory, and the stack below the first one."""
    lines = log.splitlines()
    found = [index for index, line in enumerate(lines) if DIRECT_MEMORY.search(line)]
    if not found:
        return []
    # Lines of the progress bar can be long.
    texts = [lines[index].strip()[-300:] for index in found]
    stack = []
    for line in lines[found[0] + 1 :]:
        if not STACK_LINE.search(line):
            break
        stack.append(f"    {line.strip()}")
    return [*dict.fromkeys(texts), *stack[:60]]


def main(name, event_file, exit_code, case_name, repeats):
    results, reported_exit_code = read_results(event_file)
    lines, passed, direct_memory = [], 0, 0
    for repeat in range(1, int(repeats) + 1):
        if repeat not in results:
            lines.append(f"repeat {repeat}: FAIL, it has no result")
            continue
        result = results[repeat]
        files = {output["name"]: output["uri"] for output in result.get("testActionOutput", [])}
        log = ""
        try:
            problem, seconds = problem_in(path_of(files["test.xml"]), case_name)
            log = path_of(files["test.log"]).read_text(encoding="utf-8", errors="replace")
        except (KeyError, OSError, xml.etree.ElementTree.ParseError) as error:
            problem, seconds = f"its files can't be read: {error!r}", "?"
        status = result.get("status", "NO_STATUS")
        if status != "PASSED" and problem is None:
            problem = "the case passed, but the test didn't"
        attempts = ", ".join(re.findall(r"poison attempt \d+: interrupted=\w+ refetched=\w+", log))
        if problem is None:
            passed += 1
            lines.append(f"repeat {repeat}: PASS, {seconds} s, {attempts}")
            continue
        memory = direct_memory_lines(log)
        direct_memory += bool(memory)
        kind = "direct memory" if memory else "another cause"
        lines.append(f"repeat {repeat}: FAIL ({kind}), {status}, {seconds} s, {attempts or 'no attempt finished'}")
        lines += [f"  {line}" for line in [problem, *memory]]

    green = passed == int(repeats) and int(exit_code) == 0 and reported_exit_code == 0
    lines.append(
        f"{'GREEN' if green else 'RED'} {name}: {passed} of {repeats} repeats passed, {direct_memory} ran out of"
        f" direct memory; Bazel's exit code is {exit_code}, {os.cpu_count()} processors"
    )
    # The console of a Windows runner can't show every character of a message.
    sys.stdout.reconfigure(errors="backslashreplace")
    print("\n".join(lines))
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary, "a", encoding="utf-8") as file:
            # Indented, so that Markdown leaves the messages alone.
            file.write("\n" + "".join(f"    {line}\n" for line in lines) + "\n")
    return 0 if green else 1


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:]))
