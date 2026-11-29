# Copyright (c) 2026 Rafael Melo Reis. Licensed under rmr/LICENSE_RMR.
"""Scoped APK ARM64 PT_LOAD gate; ZIP offsets are checked separately by zipalign."""
import struct
import sys
import zipfile

PAGE = 16384
LIBS = ("libofficialhash.so", "libforkhash.so", "librmrhash.so")


def validate(data):
    if len(data) < 64 or data[:7] != b"\x7fELF\x02\x01\x01":
        raise ValueError("ELF64_LE_REQUIRED")
    if struct.unpack_from("<HH", data, 16) != (3, 183):
        raise ValueError("ET_DYN_AARCH64_REQUIRED")
    phoff = struct.unpack_from("<Q", data, 32)[0]
    entsize, count = struct.unpack_from("<HH", data, 54)
    if entsize != 56 or not count or phoff < 64 or phoff + entsize * count > len(data):
        raise ValueError("INVALID_PROGRAM_TABLE")
    loads = 0
    for i in range(count):
        kind, _, off, vaddr, _, filesz, memsz, align = struct.unpack_from(
            "<IIQQQQQQ", data, phoff + i * entsize)
        if kind != 1:
            continue
        loads += 1
        if (align < PAGE or align & (align - 1) or off % align != vaddr % align
                or filesz > memsz or off + filesz > len(data)):
            raise ValueError("INVALID_PT_LOAD_ALIGNMENT_OR_BOUNDS")
    if not loads:
        raise ValueError("NO_PT_LOAD")


def selftest():
    elf = bytearray(120)
    elf[:7] = b"\x7fELF\x02\x01\x01"
    struct.pack_into("<HH", elf, 16, 3, 183)
    struct.pack_into("<Q", elf, 32, 64)
    struct.pack_into("<HH", elf, 54, 56, 1)
    struct.pack_into("<IIQQQQQQ", elf, 64, 1, 5, 0, 0, 0, 120, 120, PAGE)
    validate(elf)
    for offset, fmt, bad in ((18, "<H", 40), (112, "<Q", 4096),
                             (80, "<Q", 1), (56, "<H", 0),
                             (96, "<Q", 121), (64, "<I", 0)):
        sample = bytearray(elf)
        struct.pack_into(fmt, sample, offset, bad)
        try:
            validate(sample)
        except ValueError:
            continue
        raise AssertionError("negative fixture accepted: " + str(offset))
    print("SYNTHETIC_ELF_ALIGNMENT_TESTS=7/7")


if __name__ == "__main__":
    selftest()
    if len(sys.argv) != 2:
        raise SystemExit("usage: check_arm64_page_alignment.py APK | --selftest")
    if sys.argv[1] != "--selftest":
        with zipfile.ZipFile(sys.argv[1]) as apk:
            for lib in LIBS:
                name = "lib/arm64-v8a/" + lib
                if apk.namelist().count(name) != 1:
                    raise ValueError("MISSING_OR_DUPLICATE:" + name)
                validate(apk.read(name))
                print("ARM64_PT_LOAD_16K_PASS_SCOPED=" + name)
