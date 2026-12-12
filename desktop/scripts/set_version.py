"""Update AppInfo.APP_VERSION in desktop Protocol.kt for CI release builds."""

import os
import re
from pathlib import Path


def main() -> None:
    rel_ver = os.environ["REL_VERSION"].strip()
    proto = Path(__file__).resolve().parent.parent / "src" / "main" / "kotlin" / "com" / "andropc" / "desktop" / "net" / "Protocol.kt"
    text = proto.read_text(encoding="utf-8")
    updated = re.sub(r'const val APP_VERSION = "[^"]+"', f'const val APP_VERSION = "{rel_ver}"', text, count=1)
    proto.write_text(updated, encoding="utf-8")
    print(f"Embedded desktop APP_VERSION = {rel_ver}")


if __name__ == "__main__":
    main()
