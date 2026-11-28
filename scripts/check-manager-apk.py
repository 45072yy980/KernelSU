#!/usr/bin/env python3
"""Offline structural checks for the FINAL, repacked manager APK (stdlib only).

Usage:
    python3 scripts/check-manager-apk.py manager.apk
    python3 scripts/check-manager-apk.py manager.apk --abi arm64-v8a --abi x86_64
    python3 scripts/check-manager-apk.py manager.apk --ghostkey-source path/to/libcve98260.so

Exit 0 means these structural/content checks passed; exit 1 reports validation
failures as JSON. Argument errors use argparse's exit 2. No member is extracted,
loaded or executed. APK signatures and signing certificates are NOT verified:
CI must separately run apksigner verify and check the expected certificate.

GhostKey format references (not needed at runtime):
  tools/exploit-re/ghostkey_profile.py: BODY=308, VERSION=4 and file offsets.
  docs/handoff-2026-11-15.md: section "profile / blob".
  GhostKeyRunner.kt: assets/exploit/ghostkey/profiles/<release>.bin.
Only the documented envelope/strings are checked, not kernel offsets or whether
an exploit would work. An intermediate Gradle APK without repacked ksud fails.
"""
from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import struct
import sys
import zipfile
import zlib


# Android ABI -> (ELF e_machine, EI_CLASS). All these ABIs are little-endian.
ELF_ABIS = {
    "arm64-v8a": (183, 2),      # EM_AARCH64, ELFCLASS64
    "armeabi-v7a": (40, 1),    # EM_ARM, ELFCLASS32
    "x86": (3, 1),             # EM_386, ELFCLASS32
    "x86_64": (62, 2),         # EM_X86_64, ELFCLASS64
    "riscv64": (243, 2),       # EM_RISCV, ELFCLASS64
}
GHOSTKEY = "lib/arm64-v8a/libcve98260.so"
PROFILE_ROOT = "assets/exploit/ghostkey/profiles/"
CHUNK_SIZE = 1024 * 1024
READ_ERRORS = (
    OSError, ValueError, EOFError, RuntimeError, zipfile.BadZipFile,
    zipfile.LargeZipFile, struct.error, zlib.error,
)


def fingerprint(stream):
    """Stream to EOF: bounded memory, also triggering ZipExtFile's CRC checks."""
    digest = hashlib.sha256()
    size = 0
    crc = 0
    while True:
        chunk = stream.read(CHUNK_SIZE)
        if not chunk:
            break
        digest.update(chunk)
        crc = zlib.crc32(chunk, crc)
        size += len(chunk)
    return {"sha256": digest.hexdigest(), "size": size}, crc & 0xFFFFFFFF


def read_at(stream, offset, size, file_size):
    if offset < 0 or size < 0 or offset + size > file_size:
        raise ValueError("ELF header/segment lies outside the file")
    stream.seek(offset)
    data = stream.read(size)
    if len(data) != size:
        raise ValueError("truncated ELF header/segment")
    return data


def inspect_elf(archive, info, abi, ghostkey=False):
    """Parse ELF headers as data, without invoking readelf, a linker or a payload."""
    expected_machine, expected_class = ELF_ABIS[abi]
    with archive.open(info) as stream:
        ident = read_at(stream, 0, 16, info.file_size)
        if ident[:4] != b"\x7fELF":
            raise ValueError("not an ELF file")
        if ident[4] != expected_class or ident[5] != 1 or ident[6] != 1:
            raise ValueError("wrong ELF class, byte order or version for " + abi)
        is_64 = ident[4] == 2
        header_size = 64 if is_64 else 52
        header_format = "<HHIQQQIHHHHHH" if is_64 else "<HHIIIIIHHHHHH"
        header = struct.unpack(
            header_format, read_at(stream, 16, header_size - 16, info.file_size)
        )
        (elf_type, machine, version, _entry, phoff, _shoff, _flags,
         ehsize, phentsize, phnum, _shentsize, _shnum, _shstrndx) = header
        if machine != expected_machine:
            raise ValueError("ELF e_machine={} does not match {} ({})".format(
                machine, abi, expected_machine
            ))
        if version != 1 or ehsize != header_size:
            raise ValueError("invalid ELF header version or size")
        if elf_type not in (2, 3):
            raise ValueError("payload must be ET_EXEC or ET_DYN")
        if ghostkey and elf_type != 3:
            raise ValueError("GhostKey must be ET_DYN (PIE), not ET_EXEC")
        expected_phsize = 56 if is_64 else 32
        if phnum == 0 or phnum == 0xFFFF:
            raise ValueError("missing or unsupported extended program-header count")
        if phentsize != expected_phsize or phoff < header_size:
            raise ValueError("invalid ELF program-header table")
        if phoff + phnum * phentsize > info.file_size:
            raise ValueError("truncated ELF program-header table")

        interp_spans = []
        for index in range(phnum):
            raw = read_at(stream, phoff + index * phentsize, phentsize, info.file_size)
            if is_64:
                kind, _pf, offset, _va, _pa, filesz, _ms, _al = struct.unpack(
                    "<IIQQQQQQ", raw
                )
            else:
                kind, offset, _va, _pa, filesz, _ms, _pf, _al = struct.unpack(
                    "<IIIIIIII", raw
                )
            if filesz and offset + filesz > info.file_size:
                raise ValueError("ELF segment lies outside the file")
            if kind == 3:  # PT_INTERP
                interp_spans.append((offset, filesz))
        if len(interp_spans) > 1:
            raise ValueError("multiple PT_INTERP segments")
        interpreter = None
        if interp_spans:
            offset, size = interp_spans[0]
            if not 2 <= size <= 4096:
                raise ValueError("invalid PT_INTERP string size")
            raw = read_at(stream, offset, size, info.file_size)
            if not raw.endswith(b"\0") or b"\0" in raw[:-1]:
                raise ValueError("PT_INTERP is not one NUL-terminated string")
            interpreter = raw[:-1].decode("ascii")
        if ghostkey and interpreter != "/system/bin/linker64":
            raise ValueError("GhostKey requires PT_INTERP=/system/bin/linker64")
        return {
            "class": 64 if is_64 else 32,
            "endianness": "little",
            "machine": machine,
            "type": "ET_DYN" if elf_type == 3 else "ET_EXEC",
            "interpreter": interpreter,
        }


def profile_string(blob, start, size):
    raw = blob[start:start + size]
    if b"\0" not in raw:
        raise ValueError("profile string is not NUL-terminated")
    text = raw.split(b"\0", 1)[0].decode("utf-8")
    if not text:
        raise ValueError("profile string is empty")
    return text


def inspect_profile(blob, path):
    # File offsets, including the 4-byte BE length prefix. Do not infer or
    # constrain numeric kernel addresses/offsets: they vary between profiles.
    filename = path[len(PROFILE_ROOT):]
    if "/" in filename or not filename.endswith(".bin") or filename == ".bin":
        raise ValueError("expected profiles/<release>.bin, without subdirectories")
    if len(blob) != 312:
        raise ValueError("profile must be exactly 312 bytes (4 + 308)")
    if struct.unpack_from(">I", blob, 0)[0] != 308:
        raise ValueError("profile BE length prefix must be 308")
    if blob[4:8] != b"C982":
        raise ValueError("profile magic must be C982")
    version = struct.unpack_from("<H", blob, 8)[0]
    if version != 4:
        raise ValueError("profile version must be 4, as generated by this repository")
    release = profile_string(blob, 92, 128)
    vuln_type = profile_string(blob, 220, 32)
    if filename[:-4] != release:
        raise ValueError("profile release does not match its asset filename")
    return {"version": version, "release": release, "vuln_type": vuln_type}


def inspect_archive(archive, expected_abi, report, check_source):
    errors = report["errors"]
    infos = archive.infolist()
    counts = Counter(info.filename for info in infos)
    duplicates = sorted(name for name, count in counts.items() if count > 1)
    report["duplicate_entries"] = duplicates
    if duplicates:
        errors.append("duplicate ZIP entries: " + ", ".join(duplicates))

    by_name = {}
    digests = {}
    actual_abi = set()
    report["zip_crc_ok"] = True
    for info in infos:
        name = info.filename
        by_name.setdefault(name, info)
        parts = name.rstrip("/").split("/")
        if (info.orig_filename != name or "\\" in name
                or any(part in ("", ".", "..") for part in parts)):
            errors.append("non-canonical ZIP entry path: " + repr(name))
        if parts[0] == "lib" and len(parts) >= 2:
            actual_abi.add(parts[1])
            if len(parts) == 2 and not info.is_dir():
                errors.append("native file is not under lib/<ABI>/: " + name)
        try:
            # Use the ZipInfo, never archive.read(name): duplicate names must not
            # mask the bytes/CRC of an earlier member. Check every entry to EOF.
            with archive.open(info) as stream:
                digest, crc = fingerprint(stream)
            if digest["size"] != info.file_size or crc != info.CRC:
                raise ValueError("ZIP size or CRC mismatch")
            digests.setdefault(name, digest)
            report["crc_entries_checked"] += 1
        except READ_ERRORS as exc:
            report["zip_crc_ok"] = False
            errors.append("ZIP integrity {}: {}".format(name, exc))

    report["abi"] = sorted(actual_abi)
    missing = sorted(set(expected_abi) - actual_abi)
    extra = sorted(actual_abi - set(expected_abi))
    if missing:
        errors.append("missing ABI directories: " + ", ".join(missing))
    if extra:
        errors.append("unexpected ABI directories: " + ", ".join(extra))

    def require_file(name):
        info = by_name.get(name)
        if info is None:
            errors.append("missing required entry: " + name)
            return None
        if info.is_dir() or info.file_size == 0:
            errors.append("required entry must be a nonempty file: " + name)
            return None
        return info

    def payload(name, abi=None, ghostkey=False):
        info = require_file(name)
        if info is None or name not in digests:
            return
        entry = dict(digests[name])
        report["payloads"][name] = entry
        if abi:
            try:
                entry["elf"] = inspect_elf(archive, info, abi, ghostkey)
            except READ_ERRORS as exc:
                errors.append("{}: {}".format(name, exc))

    for name in ("AndroidManifest.xml", "classes.dex", "resources.arsc"):
        require_file(name)
    payload("assets/fpdrop")
    for abi in expected_abi:
        payload("lib/{}/libksud.so".format(abi), abi)
    arm64_present = "arm64-v8a" in set(expected_abi) | actual_abi
    if arm64_present or check_source:
        payload(GHOSTKEY, "arm64-v8a", ghostkey=True)

    paths = sorted(
        name for name, info in by_name.items()
        if name.startswith(PROFILE_ROOT) and name.endswith(".bin") and not info.is_dir()
    )
    report["profile_paths"] = paths
    if arm64_present and not paths:
        errors.append("arm64 APK requires at least one " + PROFILE_ROOT + "<release>.bin")
    for name in paths:
        info = by_name[name]
        if info.file_size != 312:
            errors.append(name + ": profile must be exactly 312 bytes (4 + 308)")
            continue
        if name not in digests:
            continue  # The failed CRC/read already explains this member.
        try:
            with archive.open(info) as stream:
                blob = stream.read(313)
            details = inspect_profile(blob, name)
            details.update(digests[name])
            report["profiles"][name] = details
        except READ_ERRORS as exc:
            errors.append("{}: {}".format(name, exc))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("apk", type=Path, metavar="APK", help="final repacked manager APK")
    parser.add_argument("--abi", action="append", choices=sorted(ELF_ABIS),
                        help="exact expected ABI set; repeat for multiple (default: arm64-v8a)")
    parser.add_argument("--ghostkey-source", type=Path,
                        help="compare SHA256/size of this binary with the APK's libcve98260.so")
    args = parser.parse_args(argv)
    expected_abi = sorted(set(args.abi or ["arm64-v8a"]))
    report = {
        "ok": False,
        "apk": str(args.apk),
        "apk_sha256": None,
        "size": None,
        "abi": [],
        "expected_abi": expected_abi,
        "payloads": {},
        "profile_paths": [],
        "profiles": {},
        "zip_crc_ok": None,
        "crc_entries_checked": 0,
        "duplicate_entries": [],
        "ghostkey_source": None,
        "signature_verification": {
            "performed": False,
            "verified": False,
            "note": "NOT checked. CI must run apksigner verify and check the expected signing certificate.",
        },
        "errors": [],
    }
    try:
        with args.apk.open("rb") as stream:
            digest, _crc = fingerprint(stream)
            report["apk_sha256"] = digest["sha256"]
            report["size"] = digest["size"]
            stream.seek(0)
            with zipfile.ZipFile(stream, "r") as archive:
                inspect_archive(archive, expected_abi, report, args.ghostkey_source is not None)
    except READ_ERRORS as exc:
        report["errors"].append("APK: {}".format(exc))

    if args.ghostkey_source is not None:
        source = {"path": str(args.ghostkey_source), "sha256": None,
                  "size": None, "matches_apk": False}
        report["ghostkey_source"] = source
        try:
            with args.ghostkey_source.open("rb") as stream:
                digest, _crc = fingerprint(stream)
            source.update(digest)
            packaged = report["payloads"].get(GHOSTKEY)
            source["matches_apk"] = bool(
                packaged and packaged["sha256"] == source["sha256"]
                and packaged["size"] == source["size"]
            )
            if not source["matches_apk"]:
                report["errors"].append("GhostKey source SHA256/size does not match " + GHOSTKEY)
        except READ_ERRORS as exc:
            report["errors"].append("GhostKey source: {}".format(exc))

    report["ok"] = not report["errors"]
    json.dump(report, sys.stdout, indent=2, sort_keys=True)
    sys.stdout.write("\n")
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
