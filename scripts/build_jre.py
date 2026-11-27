"""Assembles the trimmed Android JRE that is shipped as app/src/main/assets/jre.zip.

Only needed when the bundled runtime changes — the result is committed, so a normal build just uses it.

Inputs (not in this repository, they are third-party packages):
  * the Termux openjdk-21 package for aarch64, extracted
  * zlib / libandroid-shmem / libandroid-spawn / libc++ from the same Termux repository
  * a real cacerts trust store (the Termux package symlinks one to its own path, which does not exist here)

Two patches have to be applied to the extracted JDK first, because the app's linker namespace cannot resolve
`libz.so.1` (Android ships `libz.so`, and the Android Gradle plugin only packages `lib*.so`):

  lib/libjli.so, lib/libzip.so:  DT_NEEDED "libz.so.1" -> "libz.so\\0\\0"   (in place, same length)

Usage:
  python -I build_jre.py <jdk-dir> <extra-libs-dir> <cacerts> <out.zip>
"""

import os
import sys
import zipfile

# Only what the JVM needs to run Geyser. No compiler, no jmods, no demos, no man pages.
KEEP = ["bin", "conf", "lib", "legal", "release", "etc"]
SKIP_FILES = {
    os.path.join("lib", "ct.sym"),
    os.path.join("lib", "jrt-fs.jar"),
    os.path.join("lib", "classlist"),
}
SKIP_DIRS = {os.path.join("lib", "jfr")}
# Android does not ship these; they come from Termux and are needed by libjvm.so.
EXTRA_LIBS = ["libandroid-shmem.so", "libandroid-spawn.so", "libc++_shared.so"]


def main():
    jre, extra_libs, cacerts, out_zip = sys.argv[1:5]
    if os.path.exists(out_zip):
        os.remove(out_zip)

    count = 0
    with zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for top in KEEP:
            source_top = os.path.join(jre, top)
            if not os.path.isdir(source_top):
                continue
            for root, dirs, files in os.walk(source_top):
                rel_root = os.path.relpath(root, jre)
                dirs[:] = [d for d in dirs if os.path.join(rel_root, d) not in SKIP_DIRS]
                for name in files:
                    rel = os.path.normpath(os.path.join(rel_root, name))
                    if rel in SKIP_FILES or rel == os.path.join("lib", "security", "cacerts"):
                        continue
                    path = os.path.join(root, name)
                    if os.path.islink(path):
                        continue
                    z.write(path, rel)
                    count += 1

        z.write(cacerts, os.path.join("lib", "security", "cacerts"))
        for lib in EXTRA_LIBS:
            z.write(os.path.join(extra_libs, lib), os.path.join("lib", lib))
        count += 1 + len(EXTRA_LIBS)

    print(f"entries={count} zip={os.path.getsize(out_zip) / 1024 / 1024:.0f}MB")


if __name__ == "__main__":
    main()
