#!/usr/bin/env bash
# Pack both by default. A release tag selects --runtime-only or --compiler-only.
set -euo pipefail
REPO="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
cd "$REPO"
runtime=src/DotKtX.AtomicFU/DotKtX.AtomicFU.ktproj
case "${1:-}" in
    --compiler-only)
        # build-compiler.sh reads PkgDotKt_Toolchain from the restored project.
        dotnet restore "$runtime"
        ;;
    --runtime-only)
        shift
        exec dotnet pack "$runtime" --configuration Release "$@"
        ;;
    *) dotnet pack "$runtime" --configuration Release "$@" ;;
esac
bash scripts/build-compiler.sh
# Direct nuspec packing needs explicit tokens for the release action's source check.
commit=${RepositoryCommit:-$(git rev-parse --verify HEAD 2>/dev/null || true)}
dotnet pack src/DotKtX.AtomicFU.Compiler/DotKtX.AtomicFU.Compiler.nuspec -o artifacts/packages \
    --property:RepositoryUrl="${RepositoryUrl:-https://github.com/tmyt/dotktx.atomicfu}" \
    --property:RepositoryCommit="$commit"
