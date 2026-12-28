"""Windows build adapter for the existing Java sources. Run by Gradle from shellserver."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

env = os.environ
sdk = Path(env["ANDROID_HOME"])
jdk = Path(env.get("JEMREC_JAVA_HOME") or env["JAVA_HOME"]) / "bin"
platform = env.get("ANDROID_PLATFORM", "36")
tools = env.get("BUILD_TOOLS", "36.0.0")
major = env.get("JEMREC_JDK_MAJOR", "21")
javac = jdk / "javac.exe"
version = subprocess.check_output([javac, "--version"], text=True).split()[1]
if version.split(".")[0] != major:
    raise SystemExit(f"Expected JDK {major}, got {version}")
android = sdk / "platforms" / ("android-" + platform) / "android.jar"
d8 = sdk / "build-tools" / tools / "lib/d8.jar"
for dependency in (android, d8):
    if not dependency.is_file():
        raise SystemExit(f"Install missing Android SDK component for {dependency}")

# Keep one source of truth for the generated constant and use relative paths
# in response files so spaces in checkout names cannot split arguments.
config = Path("build.sh").read_text(encoding="utf8").split("<<'EOF'\n", 1)[1].split("\nEOF", 1)[0]
Path("build").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(dir="build") as folder:
    tmp = Path(folder).relative_to(Path.cwd()) if Path(folder).is_absolute() else Path(folder)
    classes = tmp / "classes"
    classes.mkdir()
    generated = tmp / "BuildConfig.java"
    generated.write_text(config + "\n", encoding="utf8")
    sources = tmp / "sources.txt"
    sources.write_text("".join(f'"{p.as_posix()}"\n' for p in [*sorted(Path("src").rglob("*.java")), generated]), encoding="utf8")
    subprocess.run([javac, "--release", "17", "-encoding", "UTF-8", "-nowarn", "-cp", android,
                    "-d", classes, "@" + str(sources)], check=True)
    archive = shutil.make_archive(str(tmp / "compiled"), "zip", classes)
    output = tmp / "result.jar"
    subprocess.run([jdk / "java.exe", "-cp", d8, "com.android.tools.r8.D8",
                    "--lib", android, "--min-api", "31", "--output", output, archive], check=True)
    output.replace("jemrec-capture.jar")
