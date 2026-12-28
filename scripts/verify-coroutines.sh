#!/usr/bin/env bash
# Build a private copy of dotktx.coroutines against the locally packed plugin.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
source_root=${COROUTINES_ROOT:-../dotktx.coroutines}
results="$PWD/artifacts/verification/coroutines"
mkdir -p "$results"
work=$(mktemp -d "$results/work.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
cp -R "$source_root/src" "$source_root/tests" "$work/"
cp -R tests/coroutines "$work/tests/segments"
project="$work/src/DotKtX.Coroutines/DotKtX.Coroutines.ktproj"
smoke="$work/tests/smoke/smoke.ktproj"
# Keep the SDK, output layout and package sources of this repository.
sed -i '/<PackageReference Include="DotKtX.AtomicFU"/c\    <PackageReference Include="DotKtX.AtomicFU" Version="[0.9.24]" />\n    <PackageReference Include="DotKtX.AtomicFU.Compiler" Version="[0.9.24]" PrivateAssets="all" />' "$project"
bash scripts/pack.sh "$@"
packages=$(dotnet msbuild src/DotKtX.AtomicFU/DotKtX.AtomicFU.ktproj -getProperty:NuGetPackageRoot)
options=(-p:RestorePackagesPath="$work/packages" -p:RestoreFallbackFolders="$packages" -p:CoroutinesProject="$project")
for test in "$smoke" "$work/tests/segments/segments.ktproj"; do
    dotnet restore "$test" "${options[@]}" -s "$PWD/artifacts/packages"
    dotnet build "$test" "${options[@]}" -c Release --no-restore -v:q
done
out=artifacts/bin/smoke/Release/net8.0
timeout 90s "${DOTKT_TEST_DOTNET:-dotnet}" "$out/DotKtX.Coroutines.Tests.Smoke.dll" > "$results/smoke.txt"
diff -u "$work/tests/smoke/expected.txt" "$results/smoke.txt"
timeout 90s "${DOTKT_TEST_DOTNET:-dotnet}" artifacts/bin/segments/Release/net8.0/segments.dll

ilspycmd --disable-updatecheck -il "$out/DotKtX.Coroutines.dll" > "$results/coroutines.il"
check_method() {
    local name=$1 method=$2 type=$3 field=$4
    local il="$results/$name.il"
    sed -n "/^\\.class .* kotlinx.coroutines.internal.$name\`/,/^} .*end of class kotlinx.coroutines.internal.$name\`/p" \
        "$results/coroutines.il" > "$il"
    grep -Fq ".field private $type $field" "$il"
    local body
    body=$(sed -n "/instance .* $method (/,/end of method .*::$method$/p" "$il")
    grep -Fq "ldflda $type " <<< "$body"
    grep -Fq "::$field" <<< "$body"
    grep -Fq "Volatile::Read($type&)" <<< "$body"
    grep -Fq "Interlocked::CompareExchange($type&" <<< "$body"
    echo "PASS $name.$method ($type $field)"
}
check_method Segment tryIncPointers int32 cleanedAndPointers
check_method LockFreeTaskQueueCore addLast int64 _state
check_references() {
    local name=$1 field=$2
    local il="$results/${name##*.}.il"
    sed -n "/^\\.class .* kotlinx.coroutines.$name\`/,/^} .*end of class kotlinx.coroutines.$name\`/p" \
        "$results/coroutines.il" > "$il"
    grep -Fq ".field private $field" "$il"
    for op in 'Volatile::Read<object>(!!0&)' \
              'Interlocked::Exchange(object&, object)' 'Interlocked::CompareExchange(object&, object, object)'; do
        grep -Fq "System.Threading.$op" "$il"
    done
    echo "PASS $name ($field)"
}
check_references internal.WorkaroundAtomicReference 'object ref'
check_references channels.ChannelSegment 'object[] data'
grep -Fq 'Volatile::Write<object>(!!0&, !!0)' "$results/ChannelSegment.il"
if grep -Fq 'Volatile::Write<object>' "$results/WorkaroundAtomicReference.il"; then
    echo "Unexpected release-only write in the regular reference setter" >&2
    exit 1
fi
echo "PASS coroutines"
