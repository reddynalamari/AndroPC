"""Update APP_VERSION in andropc/version.py for CI release builds."""

import os
import re
from pathlib import Path


def main() -> None:
    rel_ver = os.environ["REL_VERSION"].strip()
    version_file = Path(__file__).resolve().parent.parent / "andropc" / "version.py"
    text = version_file.read_text(encoding="utf-8")
    updated = re.sub(r'APP_VERSION\s*=\s*"[^"]+"', f'APP_VERSION = "{rel_ver}"', text, count=1)
    version_file.write_text(updated, encoding="utf-8")
    print(f"Embedded APP_VERSION = {rel_ver}")


if __name__ == "__main__":
    main()
