"""Update APP_VERSION in andropc/version.py and version_info.txt for CI release builds."""

import os
import re
from pathlib import Path


def main() -> None:
    rel_ver = os.environ["REL_VERSION"].strip()
    root = Path(__file__).resolve().parent.parent

    version_file = root / "andropc" / "version.py"
    text = version_file.read_text(encoding="utf-8")
    updated = re.sub(r'APP_VERSION\s*=\s*"[^"]+"', f'APP_VERSION = "{rel_ver}"', text, count=1)
    version_file.write_text(updated, encoding="utf-8")

    parts = [int(x) for x in re.findall(r"\d+", rel_ver)][:3]
    while len(parts) < 3:
        parts.append(0)
    ver_tuple = f"({parts[0]}, {parts[1]}, {parts[2]}, 0)"
    ver_str = f"{parts[0]}.{parts[1]}.{parts[2]}.0"

    vi_file = root / "version_info.txt"
    if vi_file.exists():
        vi = vi_file.read_text(encoding="utf-8")
        vi = re.sub(r"filevers=\([^)]+\)", f"filevers={ver_tuple}", vi)
        vi = re.sub(r"prodvers=\([^)]+\)", f"prodvers={ver_tuple}", vi)
        vi = re.sub(r"StringStruct\(u'FileVersion', u'[^']+'\)", f"StringStruct(u'FileVersion', u'{ver_str}')", vi)
        vi = re.sub(r"StringStruct\(u'ProductVersion', u'[^']+'\)", f"StringStruct(u'ProductVersion', u'{rel_ver}')", vi)
        vi_file.write_text(vi, encoding="utf-8")

    print(f"Embedded APP_VERSION = {rel_ver}")


if __name__ == "__main__":
    main()
