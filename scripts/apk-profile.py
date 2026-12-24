#!/usr/bin/env python3
"""The hot methods of an app, from the baseline profile in its APK (assets/dexopt/baseline.prof), as
text for profman --create-profile-from. Exits with 1 if there is none that fits its dex files.
  scripts/apk-profile.py <apk>
The file is the one androidx.profileinstaller unpacks on a phone: "pro\\0", "010\\0", the number of
dex files, two sizes, then deflated: a header for each dex file, and for each its hot methods (with
inline caches), its classes and two bits a method (run at startup, run later)."""
import struct
import sys
import zipfile
import zlib


class Reader:
    def __init__(self, data, pos=0):
        self.data, self.pos = data, pos

    def get(self, fmt):
        values = struct.unpack_from("<" + fmt, self.data, self.pos)
        self.pos += struct.calcsize("<" + fmt)
        return values if len(values) > 1 else values[0]


def hot_methods(profile):
    """{(dex checksum, number of methods): indices of hot methods}"""
    if profile[:8] != b"pro\0" + b"010\0":
        raise ValueError("unknown version %r" % profile[4:8])
    count, size, packed = Reader(profile, 8).get("BII")
    r = Reader(zlib.decompress(profile[17:17 + packed]))
    if len(r.data) != size:
        raise ValueError("wrong size")
    headers = []
    for _ in range(count):
        name, classes, region, checksum, methods = r.get("HHIII")
        r.pos += name
        headers.append((classes, region, checksum, methods))
    found = {}
    for classes, region, checksum, methods in headers:
        hot, index, end = [], 0, r.pos + region
        while r.pos < end:
            delta, caches = r.get("HH")
            index += delta
            hot.append(index)
            for _ in range(caches):
                _, types = r.get("HB")
                for _ in range(0 if types in (6, 7) else types):  # (6, 7: missing, too many)
                    _, n = r.get("BB")
                    r.pos += 2 * n
        if r.pos != end:
            raise ValueError("wrong hot methods")
        r.pos += 2 * classes + (2 * methods + 7) // 8
        found[checksum, methods] = hot
    return found


class Dex:
    def __init__(self, data):
        self.data = data
        self.strings, self.types, self.protos, _, self.methods = (
            struct.unpack_from("<II", data, 0x38 + 8 * i) for i in range(5))

    def u32(self, pos):
        return struct.unpack_from("<I", self.data, pos)[0]

    def string(self, i):
        pos = self.u32(self.strings[1] + 4 * i)
        while self.data[pos] & 0x80:  # (its length)
            pos += 1
        return self.data[pos + 1:self.data.index(b"\0", pos + 1)].decode("utf-8", "surrogateescape")

    def type(self, i):
        return self.string(self.u32(self.types[1] + 4 * i))

    def method(self, i):
        owner, proto, name = struct.unpack_from("<HHI", self.data, self.methods[1] + 8 * i)
        _, result, params = struct.unpack_from("<III", self.data, self.protos[1] + 12 * proto)
        types = struct.unpack_from("<%dH" % self.u32(params), self.data, params + 4) if params else ()
        return "%s->%s(%s)%s" % (self.type(owner), self.string(name), "".join(map(self.type, types)), self.type(result))


def main(path):
    with zipfile.ZipFile(path) as apk:
        names = set(apk.namelist())
        if "assets/dexopt/baseline.prof" not in names:
            return "no baseline profile"
        try:
            found = hot_methods(apk.read("assets/dexopt/baseline.prof"))
        except (ValueError, struct.error, zlib.error) as e:
            return "baseline profile: %s" % e
        lines, n = [], 1
        while (name := "classes%s.dex" % (n if n > 1 else "")) in names:
            dex = Dex(apk.read(name))
            hot = found.get((apk.getinfo(name).CRC, dex.methods[0]), ())
            lines += ["H" + dex.method(i) for i in hot]
            n += 1
    if not lines:
        return "the baseline profile is not of these dex files"
    sys.stdout.buffer.write(("\n".join(lines) + "\n").encode("utf-8", "surrogateescape"))


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
