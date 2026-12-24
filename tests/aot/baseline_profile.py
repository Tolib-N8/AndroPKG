#!/usr/bin/env python3
"""Adds a baseline profile to an APK, assets/dexopt/baseline.prof, as Google's Gradle plugin does: every
second method that has code is hot. For scripts/test-mac.sh.  baseline_profile.py <apk>"""
import struct
import sys
import zipfile
import zlib


def uleb(data, pos):
    value = shift = 0
    while True:
        byte = data[pos]
        pos += 1
        value |= (byte & 0x7F) << shift
        shift += 7
        if not byte & 0x80:
            return value, pos


def methods_with_code(dex):
    classes, table = struct.unpack_from("<II", dex, 0x60)
    found = []
    for i in range(classes):
        pos, = struct.unpack_from("<I", dex, table + 32 * i + 24)  # class_data_off
        if not pos:
            continue
        counts = []
        for _ in range(4):  # static and instance fields, direct and virtual methods
            n, pos = uleb(dex, pos)
            counts.append(n)
        for _ in range(2 * (counts[0] + counts[1])):
            _, pos = uleb(dex, pos)
        for count in counts[2:]:
            index = 0
            for _ in range(count):
                delta, pos = uleb(dex, pos)
                _, pos = uleb(dex, pos)  # access flags
                code, pos = uleb(dex, pos)
                index += delta
                if code:
                    found.append(index)
    return sorted(found)


apk = zipfile.ZipFile(sys.argv[1], "a")
heads = bodies = b""
names = [n for n in apk.namelist() if n.startswith("classes") and n.endswith(".dex")]
total = 0
for name in names:
    dex = apk.read(name)
    hot = methods_with_code(dex)[::2]
    total += len(hot)
    region, last = b"", 0
    for n, index in enumerate(hot):
        # Every third method has an inline cache, at dex pc 4: of one class, or of too many (7).
        cache = [b"", struct.pack("<HBBBH", 4, 1, 0, 1, 0), struct.pack("<HB", 4, 7)][n % 9 // 3 if n % 3 == 0 else 0]
        region += struct.pack("<HH", index - last, 1 if cache else 0) + cache
        last = index
    method_ids, = struct.unpack_from("<I", dex, 0x58)
    label = ("base.apk" if name == "classes.dex" else "base.apk!" + name).encode()
    heads += struct.pack("<HHIII", len(label), 1, len(region), apk.getinfo(name).CRC, method_ids) + label
    bodies += region + struct.pack("<H", 0) + bytes((2 * method_ids + 7) // 8)  # (a class; run at startup, later)
packed = zlib.compress(heads + bodies)
apk.writestr("assets/dexopt/baseline.prof",
             b"pro\0" b"010\0" + struct.pack("<BII", len(names), len(heads + bodies), len(packed)) + packed)
print(total, "hot methods")
