"""Replay stored Galaxy measurements through an already-built debug module on a host JVM."""
import argparse
import os
import shutil
import subprocess
import tempfile
from pathlib import Path


def cached_jar(cache, group, name, version):
    folder = cache / group / name / version
    paths = sorted(p for p in folder.glob("*/*.jar")
                   if not p.name.endswith(("-sources.jar", "-javadoc.jar")))
    if len(paths) != 1:
        raise RuntimeError(f"Expected one binary jar in {folder}, found {len(paths)}")
    return str(paths[0])


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    for arg in ("raw", "observations", "schedule", "predictions"):
        cli.add_argument(arg, type=Path)
    cli.add_argument("--repo", type=Path, default=Path(__file__).resolve().parents[2])
    cli.add_argument("--java", default=shutil.which("java"))
    cli.add_argument("--gradle-cache", type=Path,
                     default=Path(os.environ.get("GRADLE_USER_HOME",Path.home()/".gradle")) / "caches/modules-2/files-2.1")
    args = cli.parse_args()
    app = args.repo / "app"
    compiled = app / "app/build/tmp/kotlin-classes/debug"
    def jar(group, name, version):
        return cached_jar(args.gradle_cache, group, name, version)
    def kotlin(name, version="2.2.20"):
        return jar("org.jetbrains.kotlin", name, version)
    shared = [kotlin("kotlin-stdlib"),jar("org.jetbrains","annotations","13.0")]
    compiler = [*shared, kotlin("kotlin-compiler-embeddable"),kotlin("kotlin-daemon-embeddable"),
                kotlin("kotlin-reflect","1.6.10"), kotlin("kotlin-script-runtime"),
                jar("org.jetbrains.kotlinx","kotlinx-coroutines-core-jvm","1.8.0")]
    libs = [*shared,str(compiled),str(app/"core-motion/build/libs/core-motion.jar")]
    libs += [jar("org.jetbrains.kotlinx", "kotlinx-serialization-"+name+"-jvm","1.7.3")
             for name in ("core","json")]
    with tempfile.TemporaryDirectory() as folder:
        subprocess.run([args.java, "-cp", os.pathsep.join(compiler),
                        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect",
                        "-jvm-target","17","-classpath",os.pathsep.join(libs),
                        "-Xfriend-paths="+str(compiled),"-d",folder,
                        str(Path(__file__).with_name("RacketMaskBenchmark.kt"))],check=True)
        subprocess.run([args.java,"-Xmx800m","-cp",os.pathsep.join([folder,*libs]),
                        "com.upphysical.app.tennis.RacketMaskBenchmarkKt",
                        *map(str,(args.raw,args.observations,args.schedule,args.predictions))],check=True)


if __name__ == "__main__":
    main()
