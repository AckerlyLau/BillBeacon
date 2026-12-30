#!/usr/bin/env python3
"""Build the Release body from the checked-out changelog and the verified APK."""

import argparse
import hashlib
from pathlib import Path
import re
import subprocess


def required(pattern, text):
    match = re.search(pattern, text, re.MULTILINE)
    if not match:
        raise ValueError(f"Missing build metadata matching {pattern}")
    return match.group(1)


def default_version():
    gradle = Path("build.gradle.kts").read_text(encoding="utf-8")
    return required(r'gradleProperty\("versionName"\)\s*\.orElse\("([^"]+)"\)', gradle)


def changes(tag, version):
    changelog = Path("CHANGELOG.md")
    if changelog.is_file():
        sections = re.split(r"^##[ \t]+(.+?)[ \t]*$", changelog.read_text(encoding="utf-8"), flags=re.M)
        entries = dict(zip(sections[1::2], sections[2::2]))
        for heading in (tag, f"v{version}"):
            body = entries.get(heading, "").strip()
            if body:
                return body

    # A lightweight tag points to a commit, whose message is not a tag annotation.
    ref = f"refs/tags/{tag}"
    kind = subprocess.run(["git", "cat-file", "-t", ref], capture_output=True, text=True)
    if kind.stdout.strip() == "tag":
        note = subprocess.check_output(["git", "cat-file", "tag", ref], text=True).partition("\n\n")[2]
        note = re.split(r"^-----BEGIN .*SIGNATURE-----", note, maxsplit=1, flags=re.M)[0].strip()
        if note:
            return note
    return subprocess.check_output(["git", "log", "-1", "--format=%s", "HEAD"], text=True).strip()


def render(tag, version, code, signing, apk, badging):
    package = required(r"^package: name='([^']+)'", badging)
    apk_version = required(r"^package: .*versionName='([^']+)'", badging)
    apk_code = required(r"^package: .*versionCode='(\d+)'", badging)
    if (apk_version, apk_code) != (version, code):
        raise ValueError("Version metadata does not match the APK")
    minimum = required(r"^(?:minSdkVersion|sdkVersion):'(\d+)'", badging)
    target = required(r"^targetSdkVersion:'(\d+)'", badging)
    abi = required(r"^native-code: (.+)$", badging).replace("'", "")
    database = Path("core/src/main/java/org/ezbook/server/db/AppDatabase.kt")
    room = required(r"^\s*version\s*=\s*(\d+)\s*,", database.read_text(encoding="utf-8"))
    sums = (apk.parent / "SHA256SUMS.txt").read_text(encoding="utf-8")
    digest = required(r"^([0-9a-f]{64}) [ *]" + re.escape(apk.name) + r"$", sums)
    if hashlib.sha256(apk.read_bytes()).hexdigest() != digest:
        raise ValueError("APK SHA-256 does not match SHA256SUMS.txt")

    return f"""## 烽火识账 · BillBeacon {tag}

{changes(tag, version)}

### 构建信息

- Package ID: `{package}`
- Version: `{version}` (`{code}`)
- Min / Target SDK: `{minimum}` / `{target}` · ABI: `{abi}`
- Signing: `{signing}`
- Room DB: `v{room}`
- SHA-256 (`{apk.name}`): `{digest}`

### 开源与致谢

基于 [AutoAccountingOrg/AutoAccounting](https://github.com/AutoAccountingOrg/AutoAccounting)（Copyright © Ankio）二次开发。感谢 Ankio 和上游贡献者。本项目为非官方版本，按 GPL-3.0 开源，按原样提供，无担保。
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--default-version", action="store_true")
    parser.add_argument("--tag")
    parser.add_argument("--version")
    parser.add_argument("--code")
    parser.add_argument("--signing")
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--badging", type=Path)
    args = parser.parse_args()
    if args.default_version:
        print(default_version())
        return
    if not all((args.tag, args.version, args.code, args.signing, args.apk, args.badging)):
        parser.error("Supply tag, version, code, signing, apk and badging")
    body = render(args.tag, args.version, args.code, args.signing, args.apk,
                  args.badging.read_text(encoding="utf-8"))
    (args.apk.parent / "RELEASE_NOTES.md").write_text(body, encoding="utf-8")


if __name__ == "__main__":
    main()
