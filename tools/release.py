import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

root = Path(__file__).resolve().parents[1]
props = dict(line.split("=", 1) for line in (root / "gradle.properties").read_text().splitlines() if "=" in line)
version = props["version"]
pack = json.loads((root / "VOLT/pack.json").read_text(encoding="utf-8"))
volt = root / "VOLT/dist" / f"VOLT-{pack['version']}.zip"
jar = root / "build/libs" / f"LuxelWave-{version}.jar"
docs = root / "docs/RELEASE.md"
out = root / "build/public/LuxelWave" / version
gradle = str(root / ("gradlew.bat" if os.name == "nt" else "gradlew"))


def check(path, required, prefixes):
    with ZipFile(path) as archive:
        names = archive.namelist()
        if archive.testzip() or len(set(names)) != len(names) or not required.issubset(names):
            raise ValueError(f"Invalid archive or missing files in {path}")
        for name in names:
            if name.endswith("/"):
                continue
            if ".." in name.split("/") or not name.startswith(prefixes) or name.endswith((".dll", ".exe", ".jar", ".so")):
                raise ValueError(f"Unexpected release file {name}")
        license_entry = "META-INF/LICENSE" if path == jar else "LICENSE"
        if archive.read(license_entry) != (root / "LICENSE").read_bytes():
            raise ValueError(f"Incorrect license in {path}")
        if path == jar:
            manifest = json.loads(archive.read("fabric.mod.json"))
            if manifest["version"] != version or manifest["environment"] != "client":
                raise ValueError("Invalid Fabric metadata")
            if manifest["id"] != "pathtracer" or manifest["name"] != "LuxelWave":
                raise ValueError("Unexpected Fabric ID or display name")
            if manifest.get("license") != "MPL-2.0":
                raise ValueError("Unexpected Fabric license")
            archive.read(manifest["icon"])
            for mode in ("srgb", "scrgb"):
                archive.read(f"assets/pathtracer/luts/aces2-{mode}.rgba16f.gz")
        elif set(names) != required:
            raise ValueError("Unexpected VOLT contents")


def main():
    subprocess.run([sys.executable, "VOLT/build.py"], cwd=root, check=True)
    for tasks in (["build", "packCheck"], ["packCheck", f"--args={volt.as_posix()}"]):
        subprocess.run([gradle, *sys.argv[1:], *tasks], cwd=root, check=True)
    check(jar, {"fabric.mod.json", "pathtracer.mixins.json", "META-INF/RELEASE.md",
                "assets/pathtracer/shaders/core/trace.comp", "dev/pathtracer/mc/PathTracerClient.class"},
          ("META-INF/", "fabric.mod.json", "pathtracer.mixins.json", "assets/pathtracer/",
           "dev/pathtracer/core/", "dev/pathtracer/mc/"))
    with ZipFile(jar) as archive:
        if any(name.startswith("dev/pathtracer/mc/compat/") and "Probes" in name for name in archive.namelist()):
            raise ValueError("Unexpected test probes in release")
    shaders = {p.relative_to(root / "VOLT").as_posix() for p in (root / "VOLT/shaders").rglob("*.glsl")}
    check(volt, {"LICENSE", "pack.json", "pack.png", pack["options_file"], *pack["entry_points"].values(), *shaders},
          ("LICENSE", "pack.json", "pack.png", "options.glsl", "shaders/"))
    install = docs.read_text(encoding="utf-8-sig")
    if jar.name not in install or volt.name not in install:
        raise ValueError("Update docs/RELEASE.md before publishing")
    out.mkdir(parents=True, exist_ok=True)
    bundle = out / f"LuxelWave-{version}-MC{props['minecraft_version']}-VOLT.zip"
    with ZipFile(bundle, "w") as archive:
        for folder, source in [("mods/", jar), ("shaderpacks/", volt), ("", docs)]:
            shutil.copyfile(source, out / source.name)
            archive.writestr(ZipInfo(folder + source.name), source.read_bytes(), compress_type=ZIP_DEFLATED)
    files = [out / source.name for source in (jar, volt, docs, bundle)]
    hashes = [f"{hashlib.sha256(file.read_bytes()).hexdigest()}  {file.name}\n" for file in files]
    (out / "SHA256SUMS.txt").write_text("".join(hashes), encoding="ascii", newline="\n")
    print(out)


if __name__ == "__main__":
    main()
