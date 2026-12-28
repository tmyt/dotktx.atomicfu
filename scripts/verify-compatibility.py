#!/usr/bin/env python3
"""Compare Kotlin's AtomicFU compiler fixtures with the packaged DotKt plugin."""
import argparse
from collections import Counter
import concurrent.futures
import hashlib
import io
import os
from pathlib import Path
import re
import subprocess
import tarfile
import tempfile
from xml.sax.saxutils import escape

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "artifacts/verification/compat"
DEPS = OUT / "deps"
PACKAGES = Path(os.environ.get("NUGET_PACKAGES", Path.home() / ".nuget/packages")).resolve()
LIB = PACKAGES / "dotkt.toolchain/0.9.44/tools/kotc/lib"
KOTLIN = "9e595e8c8769c928d75875e38cf9daa27f10105e"  # v2.5.0
ATOMICFU = "fc175fc575419ca9eae0d3c14cefe9c5cd7ca351"  # 0.33.0
PLUGIN = "kotlin-atomicfu-compiler-plugin-embeddable-2.5.0.jar"
JARS = {
    PLUGIN: "25a67ca4a8e1022638b4b73a53acc0f3496f8c0f80e52bd3d804988d5eba2c74",
    "kotlin-test-2.5.0.jar": "6d174b485a4077f5f913fbd4d2ec5ac4db24dfc59cf9c79f4f063736c31bb569",
    "atomicfu-jvm-0.33.0.jar": "cdc94bfe4f739a0121860e61977d5c1e6a3d53c21f2471493393ba9e900d394e",
}
CHECKS = """package assertions
fun assertTrue(value: Boolean) = check(value)
fun assertFalse(value: Boolean) = check(!value)
fun assertNull(value: Any?) = check(value == null)
fun <T> assertEquals(expected: T, actual: T) = check(expected == actual) { "Expected $expected but got $actual" }
"""


def sources(repo, commit, tree):
    raw = subprocess.check_output(["git", "-C", repo, "archive", f"{commit}:{tree}"])
    with tarfile.open(fileobj=io.BytesIO(raw)) as archive:
        return {item.name: archive.extractfile(item).read().decode()
                for item in archive if item.name.endswith(".kt")}


def execute(log, args, timeout=240):
    with log.open("w") as output:
        try:
            return subprocess.run(args, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT,
                                  timeout=timeout).returncode == 0
        except subprocess.TimeoutExpired:
            print("TIMEOUT", file=output)
            return False


def jvm_build(folder, dependency=None):
    classes = folder / "classes"
    classpath = [LIB / "kotlin-stdlib-2.5.0.jar", DEPS / "atomicfu-jvm-0.33.0.jar", DEPS / "kotlin-test-2.5.0.jar"]
    if dependency:
        classpath.append(dependency / "classes")
    cmd = ["java", "-XX:ActiveProcessorCount=4", "-cp", str(LIB / "*"),
           "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
           "-Xreport-all-warnings", "-Xcompanion-blocks-and-extensions", "-Xrender-internal-diagnostic-names",
           f"-Xplugin={DEPS / PLUGIN}", "-classpath", os.pathsep.join(map(str, classpath)), "-d", classes]
    if not execute(folder / "build.log", cmd + sorted(folder.glob("*.kt"))):
        return None
    return ["java", "-cp", os.pathsep.join(map(str, [classes] + classpath)), "MainKt"]


def clr_build(folder, mode, dependency=None, library=False, friend=False, diagnostics=True):
    tfm = "net10.0" if folder.name.endswith("_net10") else "net8.0"
    project = folder / (folder.name + ".ktproj")
    plugin = '<PackageReference Include="DotKtX.AtomicFU.Compiler" Version="[0.9.24-experimental.5]" PrivateAssets="all" />'
    reference = f'<ProjectReference Include="{escape(str(dependency))}/{dependency.name}.ktproj" />' if dependency else ""
    kotc_options = "-Xreport-all-warnings"
    if friend:
        klib = ROOT / "artifacts/obj" / project.stem / "Release" / tfm / "klib" / (dependency.name + ".klib")
        kotc_options += f' -Xfriend-paths="{klib}"'
    project.write_text(f"""<Project Sdk="DotKt.Sdk">
  <PropertyGroup>
    <OutputType>{'Library' if library else 'Exe'}</OutputType>
    <TargetFramework>{tfm}</TargetFramework>
    <DotKtKotcOptions>{escape(kotc_options)}</DotKtKotcOptions>
    {'' if diagnostics else '<DotKtAtomicFuDiagnostics>false</DotKtAtomicFuDiagnostics>'}
  </PropertyGroup>
  <ItemGroup>
    <PackageReference Include="DotKtX.AtomicFU" Version="[0.9.24]" />
    {plugin if mode == 'direct' else ''}
    {reference}
  </ItemGroup>
</Project>""")
    options = [f"-p:RestorePackagesPath={OUT}/packages"]
    if not execute(folder / "restore.log", ["dotnet", "restore", project, "-s", ROOT / "artifacts/packages", *options]):
        raise RuntimeError(folder / "restore.log")
    if not execute(folder / "build.log", ["dotnet", "build", project, "-c", "Release", "--no-restore", "-v:q", *options]):
        return None
    dll = ROOT / "artifacts/bin" / project.stem / "Release" / tfm / (project.stem + ".dll")
    if not execute(folder / "assembly.il", ["ilspycmd", "--disable-updatecheck", "-il", dll]):
        raise RuntimeError(folder / "assembly.il")
    return ["dotnet" if tfm == "net10.0" else os.environ.get("DOTKT_TEST_DOTNET", "dotnet"), dll]


def library_folder(folder):
    suffix = "_net10" if folder.name.endswith("_net10") else ""
    return folder.with_name(folder.name.removesuffix(suffix) + "_lib" + suffix)


def run_group(mode, name, inputs):
    folder = OUT / f"Compat_{mode}_{name}"
    folder.mkdir(parents=True, exist_ok=True)
    dependency = None
    calls = {}
    if mode != "jvm":
        (folder / "Checks.kt").write_text(CHECKS)
    for key, source in inputs.items():
        package = "cases." + key.replace("/", "_").replace("-", "_").removesuffix(".kt")
        if "// MODULE: app(lib)" in source:
            dependency = library_folder(folder)
            dependency.mkdir(exist_ok=True)
            lib, source = source.split("// MODULE: app(lib)")
            (dependency / "Lib.kt").write_text(f"package {package}\n" + lib)
            if mode == "jvm":
                if not jvm_build(dependency):
                    raise RuntimeError(dependency / "build.log")
            elif not clr_build(dependency, mode, library=True):
                raise RuntimeError(dependency / "build.log")
        if mode != "jvm":
            source = source.replace("import kotlin.test.*", "import assertions.*")
        (folder / (package.split(".")[-1] + ".kt")).write_text(f"package {package}\n" + source)
        calls[key] = package + ".box()"
    return run_cases(mode, folder, calls, dependency)


def run_cases(mode, folder, calls, dependency=None, diagnostics=True):
    branches = []
    for i, (key, call) in enumerate(calls.items()):
        body = f'check({call} == "OK")' if key.startswith("box/") else call
        branches.append(f'        "{i}" -> {{ {body} }}')
    (folder / "Main.kt").write_text("fun main(args: Array<String>) {\n    when (args[0]) {\n" +
        "\n".join(branches) + '\n        else -> error("unknown case")\n    }\n    println("PASS")\n}\n')
    runner = jvm_build(folder, dependency) if mode == "jvm" else clr_build(folder, mode, dependency, diagnostics=diagnostics)
    results = {}
    for i, key in enumerate(calls):
        log = folder / f"run-{i}.log"
        if not runner:
            status = "BUILD"
        elif execute(log, runner + [str(i)], timeout=15) and log.read_text().splitlines()[-1:] == ["PASS"]:
            status = "PASS"
        else:
            status = "FAIL"
        results[key] = status
    print(folder.name, sum(s == "PASS" for s in results.values()), "/", len(results), flush=True)
    (folder / "results.tsv").write_text("".join(f"{key}\t{v}\n" for key, v in results.items()))
    return results


def common_tests(mode, source_files):
    folder = OUT / f"Compat_{mode}_common"
    folder.mkdir(exist_ok=True, parents=True)
    (folder / "Checks.kt").write_text(CHECKS)
    calls = {}
    for name, source in sorted(source_files.items()):
        package = re.search(r"^package (\S+)", source, re.M)[1]
        source = re.sub(r"^(?:@file:JvmName.*|import kotlin.jvm.JvmName|import kotlin.test.*)$", "", source, flags=re.M)
        source = source.replace(f"package {package}", f"package {package}\nimport assertions.*")
        # These tests normally have friend access to the internal constructor.
        source = source.replace(" = AtomicArray<", " = atomicArrayOfNulls<")
        def register(match):
            cls = re.findall(r"^class (\w+)", source[:match.start()], re.M)[-1]
            method = match[1]
            calls[f"common/{package}.{cls}.{method}"] = f"{package}.{cls}().{method}()"
            return "fun " + method
        source = re.sub(r"@Test\s+fun (\w+)", register, source)
        (folder / Path(name).name).write_text(source)
    assert len(calls) == 67
    # The runtime suite deliberately exposes public atomics, forbidden by the plugin checkers.
    return run_cases(mode, folder, calls, diagnostics=False)


def project_test(mode, name, fixtures):
    folder = OUT / f"Compat_{mode}_{name}"
    folder.mkdir(exist_ok=True, parents=True)
    for key, text in fixtures.items():
        if key.startswith("projects/" + name + "/"):
            (folder / Path(key).name).write_text(text)
    target = "bar.B" if name == "atomicExtension" else "bar.p1.B"
    return run_cases(mode, folder, {"projects/" + name: f"{target}().foo()"})


def diagnostic_test(mode, name, source):
    folder = OUT / f"Compat_{mode}_{Path(name).parent.name}_{Path(name).stem}"
    folder.mkdir(exist_ok=True, parents=True)
    expected = re.findall(r"<!([A-Z0-9_]+)!>", source)
    plain = re.sub(r"<![A-Z0-9_]+!>|<!>", "", source)
    dependency = None
    if "// MODULE: test()(lib)" in plain:
        dependency = library_folder(folder)
        dependency.mkdir()
        lib, plain = plain.split("// MODULE: test()(lib)")
        (dependency / "lib.kt").write_text(lib)
        if not clr_build(dependency, mode, library=True):
            raise RuntimeError(dependency / "build.log")
    parts = re.split(r"// FILE: (\S+.kt)\s*\n", plain)
    files = dict(zip(parts[1::2], parts[2::2])) if len(parts) > 1 else {Path(name).name: plain}
    for filename, code in files.items():
        if mode != "jvm":
            code = code.replace("import kotlin.test.*", "import assertions.*")
            if "@JvmInline" in code:
                code = "import kotlin.jvm.JvmInline\n" + code
        (folder / filename).write_text(code)
    if mode == "jvm":
        result = jvm_build(folder)
    else:
        (folder / "Checks.kt").write_text(CHECKS)
        result = clr_build(folder, mode, dependency, library=True, friend=dependency is not None)
    text = re.split(r"^Build (?:FAILED|succeeded)\.", (folder / "build.log").read_text(), flags=re.M)[0]
    codes = re.findall(r"(?:error|warning): \[([A-Z0-9_]+)\]" if mode == "jvm"
                       else r"(?:error|warning) ([A-Z0-9_]+):", text)
    found = list((Counter(codes) & Counter(expected)).elements())
    print(folder.name, "compiled" if result else "rejected", len(found), "/", len(expected), flush=True)
    (folder / "diagnostics.tsv").write_text(
        f"{name}\t{bool(result)}\t{','.join(expected)}\t{','.join(codes)}\n"
    )


def prepare_jars(fetch):
    DEPS.mkdir(exist_ok=True, parents=True)
    for name, digest in JARS.items():
        path = DEPS / name
        group = "kotlinx" if name.startswith("atomicfu-jvm") else "kotlin"
        artifact, version = path.stem.rsplit("-", 1)
        url = f"https://repo.maven.apache.org/maven2/org/jetbrains/{group}/{artifact}/{version}/{name}"
        if fetch and not path.exists():
            subprocess.run(["curl", "-fsSL", "-o", path, url], check=True)
        if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise SystemExit(f"Missing or incorrect {path}. Expected {url} (SHA-256 {digest})")


def box_groups(fixtures):
    # Isolate companion features so a target-framework error cannot mask a different case.
    groups = {}
    for key, source in fixtures.items():
        if key.startswith("box/"):
            suite = key.split("/")[1]
            if suite == "companion_blocks":
                group = "isolated_" + Path(key).stem
            else:
                group = {"atomic_extensions": "extensions", "atomics_basic": "basic"}.get(suite, "other")
            groups.setdefault(group, {})[key] = source
    return groups


def wrapper_fields(folder):
    """Count storage only. Retained functions may still have AtomicFU parameters."""
    if (folder / "classes").exists():
        if not execute(folder / "fields.txt", ["javap", "-p", "-s", *sorted((folder / "classes").rglob("*.class"))]):
            raise RuntimeError(folder / "fields.txt")
        pattern = r"^\s*descriptor: Lkotlinx/atomicfu/Atomic"
        text = (folder / "fields.txt").read_text()
    else:
        pattern = r"^\s*\.field .*\]kotlinx\.atomicfu\.Atomic"
        text = (folder / "assembly.il").read_text()
    return len(re.findall(pattern, text, re.M))


def summarize(folders):
    rows = ["group\tcase\tstatus\tmatched_diagnostics\texpected_diagnostics"]
    counts = Counter()
    gaps = False
    for folder in sorted(folders):
        group = folder.name.removeprefix("Compat_")
        mode = group.split("_")[0]
        if (folder / "diagnostics.tsv").exists():
            name, compiled, expected, actual = (folder / "diagnostics.tsv").read_text().strip("\n").split("\t")
            want = Counter(expected.split(","))
            got = Counter(actual.split(","))
            matches = sum((want & got).values())
            status = "ACCEPT" if compiled == "True" else "REJECT"
            rows.append(f"{group}\t{name}\t{status}\t{matches}\t{sum(want.values())}")
            label = f"{mode} {name.split('/')[0]}"
            counts[f"{label} {status}"] += 1
            counts[f"{label} matched"] += matches
            counts[f"{label} expected"] += sum(want.values())
            gaps |= matches != sum(want.values()) or status != "REJECT"
            continue
        results = (folder / "results.tsv").read_text().splitlines()
        for line in results:
            name, status = line.split("\t")
            suite = name.split("/")[0]
            if group.endswith("_net10"):
                suite += "-net10"
            rows.append(f"{group}\t{name}\t{status}\t\t")
            counts[f"{mode} {suite} {status}"] += 1
            gaps |= status != "PASS"
        if results[0].startswith("box/") and not any(line.endswith("\tBUILD") for line in results):
            n = wrapper_fields(folder)
            lib = library_folder(folder)
            if lib.is_dir():
                n += wrapper_fields(lib)
            counts[f"{mode} {suite} wrapper fields"] += n
            gaps |= mode != "none" and n != 0
    (OUT / "results.tsv").write_text("\n".join(rows) + "\n")
    for label, count in sorted(counts.items()):
        print(f"{label} = {count}")
    print(OUT / "results.tsv")
    return gaps


def main():
    global OUT
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kotlin", default=ROOT / "../kotlin.net/upstream")
    parser.add_argument("--atomicfu", default=ROOT / "upstream")
    parser.add_argument("--jobs", default=4, type=int)
    parser.add_argument("--fetch-jvm", action="store_true", help="download missing pinned JVM artifacts")
    modes = ["jvm", "direct", "none"]
    suites = ["box", "projects", "common", "diagnostics"]
    parser.add_argument("--modes", nargs="+", choices=modes, default=modes)
    parser.add_argument("--suites", nargs="+", choices=suites + ["backend"], default=suites,
                        help="backend separately probes Native diagnostic fixtures on DotKt")
    parser.add_argument("--net10", action="store_true", help="also run the box fixtures targeting net10.0")
    args = parser.parse_args()
    if set(args.suites) <= {"common", "backend"}:
        args.modes = [m for m in args.modes if m != "jvm"]
        if not args.modes:
            parser.error("common and backend tests need a DotKt mode")
    if "jvm" in args.modes:
        prepare_jars(args.fetch_jvm)
    OUT.mkdir(exist_ok=True, parents=True)
    OUT = Path(tempfile.mkdtemp(prefix="run-", dir=OUT))
    print(OUT, flush=True)
    if set(args.modes) != {"jvm"}:
        # Reuse only SDK dependencies. Always restore AtomicFU from this checkout.
        cache = OUT / "packages"
        cache.mkdir()
        for pattern in ("dotkt.toolchain", "dotkt.stdlib", "microsoft.*.app.*"):
            for dependency in PACKAGES.glob(pattern):
                (cache / dependency.name).symlink_to(dependency, target_is_directory=True)
    fixtures = sources(args.kotlin, KOTLIN, "plugins/atomicfu/atomicfu-compiler/testData") if set(args.suites) != {"common"} else {}
    common = sources(args.atomicfu, ATOMICFU, "atomicfu/src/commonTest/kotlin") if "common" in args.suites else {}
    with concurrent.futures.ThreadPoolExecutor(args.jobs) as executor:
        jobs = []
        for mode in dict.fromkeys(args.modes):
            if common and mode != "jvm":
                jobs.append(executor.submit(common_tests, mode, common))
            if "projects" in args.suites:
                for name in ("atomicExtension", "atomicHandler"):
                    jobs.append(executor.submit(project_test, mode, name, fixtures))
            if "box" in args.suites:
                for group, inputs in box_groups(fixtures).items():
                    jobs.append(executor.submit(run_group, mode, group, inputs))
                    if args.net10 and mode != "jvm":
                        jobs.append(executor.submit(run_group, mode, group + "_net10", inputs))
            for name, source in fixtures.items():
                if (name.startswith("diagnostics/") and "diagnostics" in args.suites and mode != "none" or
                        name.startswith("backendDiagnostic/") and "backend" in args.suites and mode != "jvm"):
                    jobs.append(executor.submit(diagnostic_test, mode, name, source))
        for job in jobs:
            job.result()
    folders = {p.parent for glob in ("*/results.tsv", "*/diagnostics.tsv") for p in OUT.glob(glob)}
    if len(folders) != len(jobs):
        raise RuntimeError("Incomplete verification run")
    return int(summarize(folders))


if __name__ == "__main__":
    raise SystemExit(main())
