"""Guard the user-installable phone APK against the known ART VerifyError.

R8 rewrote the unusually large Kotlin coroutine
LuluDeviceToolBridge.respond(...) to u2.x.h(...), which ART rejected with an
Undefined high register. Do not silently ship the same optimized shape again.
This is NOT an emulator smoke test: runtime verification still needs a device.
"""
from __future__ import annotations

import pathlib
import struct
import sys
import zipfile


def check_perception(blobs):
    """Read actual code_item headers, not just references in the string pool."""
    owner = b"Lcom/jiacimu/lulu/data/ProactivePerceptionRuntime;"
    root = b"evaluateCharacterWithActivity"
    for dex in blobs:
        if owner not in dex:
            continue

        def word(pos):
            return struct.unpack_from("<I", dex, pos)[0]

        def leb(pos):
            value = 0
            for shift in range(0, 35, 7):
                byte = dex[pos]
                pos += 1
                value |= (byte & 127) << shift
                if byte < 128:
                    return value, pos
            raise ValueError("Invalid DEX ULEB128")

        def string(index):
            _, pos = leb(word(word(60) + index * 4))
            return dex[pos:dex.index(b"\x00", pos)]

        for index in range(word(96)):
            cls = word(100) + index * 32
            if string(word(word(68) + word(cls) * 4)) != owner:
                continue
            pos = word(cls + 24)
            counts = []
            for _ in range(4):
                count, pos = leb(pos)
                counts.append(count)
            for _ in range(sum(counts[:2]) * 2):
                _, pos = leb(pos)
            found = set()
            for count in counts[2:]:
                method = 0
                for _ in range(count):
                    delta, pos = leb(pos)
                    method += delta
                    _, pos = leb(pos)
                    code, pos = leb(pos)
                    name = string(word(word(92) + method * 8 + 4))
                    if not code or not name.startswith(root):
                        continue
                    regs = struct.unpack_from("<H", dex, code)[0]
                    units = word(code + 12)
                    print(f"DEX {name.decode('ascii')}: registers={regs}, code_units={units}")
                    found.add(name)
                    if name == root and units > 0x51C5 and regs > 722:
                        raise SystemExit("Perception coroutine still spans the #15065 failure location and register")
            if root not in found or not any(b"requestAndValidate" in n for n in found):
                raise SystemExit("Missing perception coroutine phase boundary")
            return
    raise SystemExit("Missing ProactivePerceptionRuntime definition")


def verify(apk: pathlib.Path) -> None:
    if not apk.is_file():
        raise SystemExit(f"Missing APK: {apk}")
    with zipfile.ZipFile(apk) as archive:
        corrupt = archive.testzip()
        if corrupt is not None:
            raise SystemExit(f"Corrupt APK archive entry: {corrupt}")
        dex_names = [name for name in archive.namelist()
                     if name.startswith("classes") and name.endswith(".dex")
                     and "/" not in name]
        if not dex_names:
            raise SystemExit("Phone APK has no classes*.dex")
        markers = [
            b"Lcom/jiacimu/lulu/system/LuluDeviceToolBridge;",
            b"Lcom/jiacimu/lulu/MigrationActivity;",
            b"Lcom/jiacimu/lulu/StartupFailureRecovery;",
        ]
        blobs = [archive.read(dex) for dex in dex_names]
        check_perception(blobs)
        missing = [name.decode("ascii") for name in markers
                   if not any(name in blob for blob in blobs)]
        if missing:
            raise SystemExit(
                "Phone APK does not contain original app class descriptors: "
                + ", ".join(missing)
                + ". R8/minify may have been re-enabled; do not publish the APK.")
    print(
        "OK: phone APK keeps the affected reply class unobfuscated. "
        "This guards against the previous R8 VerifyError, but cannot replace "
        "an Android 16 on-device launch test."
    )


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("Usage: python scripts/verify_phone_apk_bytecode.py <phone.apk>")
    verify(pathlib.Path(sys.argv[1]))
