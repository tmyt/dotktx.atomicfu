#!/usr/bin/env bash
# Run from any working directory. Additional arguments go to the runtime project.
set -euo pipefail
REPO="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
cd "$REPO"
dotnet pack "$REPO/src/DotKtX.AtomicFU/DotKtX.AtomicFU.ktproj" --configuration Release "$@"
bash scripts/build-compiler.sh
# Direct nuspec packing needs explicit tokens for the release action's source check.
commit=${RepositoryCommit:-$(git rev-parse --verify HEAD 2>/dev/null || true)}
dotnet pack src/DotKtX.AtomicFU.Compiler/DotKtX.AtomicFU.Compiler.nuspec -o artifacts/packages \
    --property:RepositoryUrl="${RepositoryUrl:-https://github.com/tmyt/dotktx.atomicfu}" \
    --property:RepositoryCommit="$commit"
