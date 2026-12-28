#!/usr/bin/env bash
# Run from any working directory; additional arguments are passed to dotnet pack.
set -euo pipefail
REPO="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
cd "$REPO"
dotnet pack "$REPO/src/DotKtX.AtomicFU/DotKtX.AtomicFU.ktproj" --configuration Release "$@"
bash scripts/build-compiler.sh
dotnet pack src/DotKtX.AtomicFU.Compiler/DotKtX.AtomicFU.Compiler.nuspec -o artifacts/packages
