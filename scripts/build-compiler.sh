#!/usr/bin/env bash
# Compile against the Kotlin compiler shipped in the restored DotKt.Toolchain.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
src=src/DotKtX.AtomicFU.Compiler
out=artifacts/compiler
toolchain=$(dotnet msbuild src/DotKtX.AtomicFU/DotKtX.AtomicFU.ktproj -getProperty:PkgDotKt_Toolchain)
lib="$toolchain/tools/kotc/lib"
jars=("$lib"/*.jar)
classpath=$(IFS=:; echo "${jars[*]}")
mkdir -p "$out"
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect \
    -opt-in=org.jetbrains.kotlin.K1Deprecation \
    -classpath "$classpath" "$src/kotlin" -d "$out/DotKtX.AtomicFU.Compiler.jar"
jar uf "$out/DotKtX.AtomicFU.Compiler.jar" -C "$src" META-INF
