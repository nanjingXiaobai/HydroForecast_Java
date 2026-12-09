"""Inspect ELF version requirements in the downloaded wheels and runtime, without executing them."""
import argparse
import json
import re
import struct
import tarfile
import zipfile
from pathlib import Path


def needed_versions(data):
    if data[:6] != b"\x7fELF\x02\x01":
        return []
    section_offset = struct.unpack_from("<Q", data, 40)[0]
    entry_size, count = struct.unpack_from("<HH", data, 58)
    sections = [struct.unpack_from("<IIQQQQIIQQ", data, section_offset + i * entry_size) for i in range(count)]
    versions = []
    for section in sections:
        if section[1] != 0x6FFFFFFE:  # SHT_GNU_verneed
            continue
        strings = sections[section[6]]
        string_data = data[strings[4]:strings[4] + strings[5]]
        offset, end = section[4], section[4] + section[5]
        while offset < end:
            _, aux_count, _, aux_offset, next_offset = struct.unpack_from("<HHIII", data, offset)
            aux = offset + aux_offset
            for _ in range(aux_count):
                _, _, _, name, next_aux = struct.unpack_from("<IHHII", data, aux)
                versions.append(string_data[name:].split(b"\0", 1)[0].decode("ascii"))
                if not next_aux:
                    break
                aux += next_aux
            if not next_offset:
                break
            offset += next_offset
    return versions


def audit(directory):
    checked, failures, other = 0, [], set()
    for archive in sorted(directory.glob("wheelhouse/*.whl")) + sorted(directory.glob("runtime/*.tar.gz")):
        if archive.suffix == ".whl":
            with zipfile.ZipFile(archive) as handle:
                entries = [(name, handle.read(name)) for name in handle.namelist() if name.endswith(".so") or ".so." in name]
        else:
            with tarfile.open(archive) as handle:
                entries = [(member.name, handle.extractfile(member).read()) for member in handle.getmembers()
                           if member.isfile() and ("/bin/python" in member.name or member.name.endswith(".so") or ".so." in member.name)]
        for name, data in entries:
            if data[:4] != b"\x7fELF":
                continue
            checked += 1
            for version in needed_versions(data):
                match = re.fullmatch(r"GLIBC_(\d+)\.(\d+)(?:\.(\d+))?", version)
                if match and tuple(map(int, match.groups(default="0"))) > (2, 19, 0):
                    failures.append(f"{archive.name}:{name}:{version}")
                elif version.startswith(("GLIBCXX_", "CXXABI_", "GCC_")):
                    other.add(version)
    report = {"elf_files_checked": checked, "glibc_limit": "2.19", "incompatible": sorted(set(failures)),
              "other_library_requirements": sorted(other),
              "note": "Static ELF check only. Kernel, CPU instruction support and native-library loading require target-host tests."}
    if not checked:
        raise RuntimeError("No ELF files were inspected")
    (directory / "glibc-audit.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps({"elf_files_checked": checked, "incompatible_count": len(set(failures))}))
    if failures:
        raise RuntimeError("Incompatible ELF dependencies; see glibc-audit.json")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    audit(parser.parse_args().directory)
