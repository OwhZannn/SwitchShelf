from pathlib import Path
import sys, zipfile, stat, struct, warnings
root = Path(sys.argv[1])
root.mkdir(parents=True, exist_ok=True)
def make(name, pairs):
    with zipfile.ZipFile(root / (name + '.zip'), 'w', zipfile.ZIP_DEFLATED) as z:
        for key, value in pairs:
            z.writestr(key, value)
skill = "---\nname: fact-check\ndescription: Review\n---\nReview facts.\n"
make("valid", [("skills/fact-check/SKILL.md", skill), ("skills/write/SKILL.md", "# Write\nWrite clearly."), (".claude-plugin/plugin.json", "{}"), ("reference/assets.txt", "inert")])
make("traversal", [("../SKILL.md", skill)])
make("absolute", [("/SKILL.md", skill)])
link = zipfile.ZipInfo("assets/link")
link.create_system = 3
link.external_attr = (stat.S_IFLNK | 0o777) << 16
make("link", [("SKILL.md", skill), (link, "../outside")])
with warnings.catch_warnings():
    warnings.simplefilter("ignore")
    make("duplicate", [("SKILL.md", skill), ("skill.md", skill)])
make("large", [("SKILL.md", "X" * (128 * 1024 + 1))])
make("missing", [(".claude-plugin/plugin.json", "{}")])
make("wildcard", [("a[bc]/SKILL.md", skill)])
(root / "malformed.zip").write_bytes(b"not a zip")
make("badcrc", [("SKILL.md", skill)])
p = root / "badcrc.zip"
b = bytearray(p.read_bytes())
i = b.index(b"PK\x01\x02")
b[i+16:i+20] = b"\x00"*4
p.write_bytes(b)
make("encrypted", [("SKILL.md", skill)])
p = root / "encrypted.zip"
b = bytearray(p.read_bytes())
i = b.index(b"PK\x01\x02")
b[6] |= 1
b[i+8] |= 1
p.write_bytes(b)
make("localmismatch", [("SKILL.md", skill)])
p = root / "localmismatch.zip"
b = bytearray(p.read_bytes())
b[30] = ord("X")
p.write_bytes(b)
