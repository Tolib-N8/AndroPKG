#!/usr/bin/env python3
"""What the public SDK (android.jar) promises of its getters, for the test app to check:

    assets.py <android.jar> <directory>     (scripts/build-java.sh; writes getters.txt)

A line for each class with public methods that only tell something (get..., is..., query..., ...): the
class, then `name descriptor`, with "!" before those whose result is never null (@NonNull) and "=" before
static ones. The first line has the names of Context's services.
"""
import re
import struct
import sys
import zipfile
from pathlib import Path

GETTER = re.compile(r"(get|is|has|can|query|are|should|supports|list|find|check|resolve|describe)([A-Z].*|$)")
ACC_PUBLIC, ACC_STATIC, ACC_SYNTHETIC, ACC_ANNOTATION = 0x1, 0x8, 0x1000, 0x2000


class ClassFile:
    def __init__(self, data):
        self.d, self.at = data, 8
        self.pool()
        self.access, this, sup, n = self.u("HHHH")
        self.name = self.klass(this)
        self.u("H" * n)
        self.fields = self.members()
        self.methods = self.members()

    def u(self, fmt):
        v = struct.unpack_from(">" + fmt, self.d, self.at)
        self.at += struct.calcsize(">" + fmt)
        return v

    def pool(self):
        (n,) = self.u("H")
        self.cp, i = [None] * n, 1
        sizes = {3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
        while i < n:
            (tag,) = self.u("B")
            if tag == 1:
                (size,) = self.u("H")
                self.cp[i] = self.d[self.at:self.at + size].decode("utf-8", "replace")
                self.at += size
            else:
                self.cp[i] = self.d[self.at:self.at + sizes[tag]]
                self.at += sizes[tag]
            i += 2 if tag in (5, 6) else 1

    def klass(self, i):
        return self.cp[struct.unpack(">H", self.cp[i])[0]]

    def members(self):
        (n,) = self.u("H")
        out = []
        for _ in range(n):
            access, name, desc, attrs = self.u("HHHH")
            notes = set()
            for _ in range(attrs):
                what, size = self.u("HI")
                if self.cp[what].endswith("visibleAnnotations"):
                    # (Annotations without values are all that matter here.)
                    end, (count,) = self.at + size, self.u("H")
                    for _ in range(count):
                        kind, pairs = self.u("HH")
                        notes.add(self.cp[kind].rsplit("/", 1)[-1].rstrip(";"))
                        if pairs:
                            break
                    self.at = end
                else:
                    self.at += size
            out.append((access, self.cp[name], self.cp[desc], notes))
        return out


def main():
    jar = zipfile.ZipFile(sys.argv[1])
    lines = []
    for entry in sorted(jar.namelist()):
        if not entry.startswith("android/") or not entry.endswith(".class"):
            continue
        c = ClassFile(jar.read(entry))
        if c.name == "android/content/Context":
            lines.insert(0, "\t".join(f[1] for f in c.fields if f[1].endswith("_SERVICE")))
        if not c.access & ACC_PUBLIC or c.access & ACC_ANNOTATION or "/R$" in c.name:
            continue
        found = []
        for access, name, desc, notes in c.methods:
            if access & ACC_PUBLIC and not access & ACC_SYNTHETIC and GETTER.match(name) and not desc.endswith(")V"):
                found.append(("!" if notes & {"NonNull", "RecentlyNonNull"} else "") +
                             ("=" if access & ACC_STATIC else "") + name + " " + desc)
        lines.append("\t".join([c.name.replace("/", "."), *found]))
    Path(sys.argv[2], "getters.txt").write_text("\n".join(lines) + "\n")


main()
