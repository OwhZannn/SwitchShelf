#!/usr/bin/env python3
"""Release text for a macOS Dev build, from macos/RELEASE_NOTES.md.

release_notes.py CURRENT                  check the file
release_notes.py CURRENT PREVIOUS COMMIT  print the release text

Update RELEASE_NOTES.md with every change users can notice. Major: new
features or changed behaviour. Minor: fixes and small improvements. When the
file is the same as in the previous build, a short minor note is printed, so
old features are never announced twice.
"""
import re
import sys

SECTIONS = {"English": "Type", "Bahasa Indonesia": "Jenis"}


def check(text):
    kinds = set()
    for name, label in SECTIONS.items():
        found = re.search(rf"^## {name}\n{label}: (Major|Minor)\n((?:(?!^## ).*\n?)*)", text, re.M)
        if not found or not re.search(r"^- \S", found[2], re.M):
            sys.exit(f'RELEASE_NOTES.md: "## {name}" needs "{label}: Major" or "{label}: Minor" and at least one "- " line')
        kinds.add(found[1])
    if len(kinds) != 1:
        sys.exit("RELEASE_NOTES.md: both languages must have the same type")


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read().strip() + "\n"


def main(args):
    notes = read(args[0])
    check(notes)
    if len(args) == 1:
        return
    previous, commit = args[1:]
    if notes == read(previous):
        notes = ("## English\nType: Minor\n\n- Internal changes only.\n\n"
                 "## Bahasa Indonesia\nJenis: Minor\n\n- Hanya perubahan internal.\n")
        check(notes)
    print(notes + f"\n## Build\nDevelopment channel, ARM64, not notarized. Commit {commit}.")


if __name__ == "__main__":
    main(sys.argv[1:])
