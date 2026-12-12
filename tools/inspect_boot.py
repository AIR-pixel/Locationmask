"""Inspect Android boot.img header (v0-v4) to check ramdisk & boot flags.

Usage:
    python tools/inspect_boot.py <path-to-boot.img>
"""
import struct
import sys

if len(sys.argv) < 2:
    sys.exit("Usage: python tools/inspect_boot.py <path-to-boot.img>")

p = sys.argv[1]
with open(p, "rb") as f:
    d = f.read(2048)

if d[:8] != b"ANDROID!":
    sys.exit(f"not a boot image: {d[:16].hex()}")

hv = struct.unpack("<I", d[40:44])[0]
print("header_version:", hv)

if hv >= 3:
    kernel_size = struct.unpack("<I", d[8:12])[0]
    ramdisk_size = struct.unpack("<I", d[12:16])[0]
    os_version = struct.unpack("<I", d[16:20])[0]
    header_size = struct.unpack("<I", d[20:24])[0]
    print("kernel_size   :", kernel_size)
    print("ramdisk_size  :", ramdisk_size, "(0 means no ramdisk)")
    print("os_version    :", os_version, "-> Android", (os_version >> 11) & 0x7F, "patch", os_version & 0x7FF)
    print("header_size   :", header_size)
    cmd = d[44:44 + 1536].split(b"\x00")[0].decode("utf-8", "ignore")
    print("cmdline       :", repr(cmd))
    for token in cmd.split():
        if any(k in token for k in ("verifiedbootstate", "device_state", "veritymode", "bootconfig")):
            print("  [flag]", token)
else:
    print("kernel_size   :", struct.unpack("<I", d[8:12])[0])
    print("ramdisk_size  :", struct.unpack("<I", d[16:20])[0])
    print("cmdline       :", repr(d[64:576].split(b"\x00")[0].decode("utf-8", "ignore")))
