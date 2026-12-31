#!/usr/bin/env bash
# Test actual NuGet imports, including removal of a previously enabled plugin.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
bash scripts/pack.sh "$@"

project=tests/compiler/compiler.ktproj
dll=artifacts/bin/compiler/Release/net8.0/compiler.dll
logs="$PWD/artifacts/verification/compiler"
mkdir -p "$logs"
dotnet pack tests/compiler/Indirect.nuspec -o "$logs"

# A new cache ensures repeated experiments with the same package version use this build.
cache=$(mktemp -d "$logs/cache.XXXXXXXX")
trap 'rm -rf "$cache"' EXIT
packages=$(dotnet msbuild src/DotKtX.AtomicFU/DotKtX.AtomicFU.ktproj -getProperty:NuGetPackageRoot)
for dependency in "$packages"/dotkt.{toolchain,stdlib} "$packages"/microsoft.*.app.*; do
    if [[ -d $dependency ]]; then
        ln -s "$dependency" "$cache/"
    fi
done

require_il() {
    if ! grep -Fq "$1" "$2"; then
        echo "Missing '$1' in $2" >&2
        exit 1
    fi
}

for mode in none direct indirect; do
    options=(-p:CompilerReference="$mode" -p:RestorePackagesPath="$cache")
    # Isolate these local packages from the release runner's source mappings.
    dotnet restore "$project" "${options[@]}" --configfile tests/compiler/local-feed.config
    if [[ $mode == direct ]]; then
        # This project deliberately uses escaped wrappers and a public atomic.
        if dotnet build "$project" "${options[@]}" --no-restore -c Release -v:q > "$logs/diagnostics.log" 2>&1; then
            echo "Expected the default AtomicFU checkers to reject invalid usages" >&2
            exit 1
        fi
        require_il "error PUBLIC_ATOMICS_ARE_FORBIDDEN" "$logs/diagnostics.log"
        require_il "error ATOMIC_EXTENSION_MUST_BE_NON_PUBLIC_INLINE" "$logs/diagnostics.log"
        require_il "error ATOMIC_PROPERTY_ACCESS_WITHOUT_OPERATION" "$logs/diagnostics.log"
        options+=(-p:DotKtAtomicFuDiagnostics=false)
    fi
    dotnet build "$project" "${options[@]}" --no-restore -c Release -v:q
    timeout 30s "${DOTKT_TEST_DOTNET:-dotnet}" "$dll" "$mode" > "$logs/$mode.txt"
    grep -Fxq OK "$logs/$mode.txt"
    ilspycmd --disable-updatecheck -il "$dll" > "$logs/$mode.il"
    counter="$logs/$mode.counter.il"
    sed -n '/^\.class .* Counter$/,/^} .*end of class Counter$/p' "$logs/$mode.il" > "$counter"
    loops="$logs/$mode.loops.il"
    sed -n '/^\.class .* InlineCounter`/,/end of method InlineCounter`.*::run$/p' "$logs/$mode.il" > "$loops"
    extensions="$logs/$mode.extensions.il"
    sed -n '/instance int32 early ()/,/end of method Extensions`.*::run$/p' "$logs/$mode.il" > "$extensions"
    storage="$logs/$mode.storage.il"
    sed -n -e '/^\.class .* Storage`/,/^} .*end of class Storage`/p' \
           -e '/^\.class .* Delegates$/,/^} .*end of class Delegates$/p' \
           -e '/^\.class .* Delayed$/,/^} .*end of class Delayed$/p' \
           -e '/^\.class .* Traced$/,/^} .*end of class Traced$/p' "$logs/$mode.il" > "$storage"
    if [[ $mode == direct ]]; then
        # Exercise the actual lowered operations, including the cases where a
        # wrapper would also make the runtime assertions pass.
        require_il 'Base::atomicfu$incrementAndGet$state()' "$logs/$mode.il"
        require_il "AtomicInt '<sharedState>" "$logs/$mode.il"
        require_il '.field private static int32 overloaded' "$logs/$mode.il"
        require_il '.field private int32[] cells' "$logs/$mode.il"
        require_il '.field private static object[] suspendedRefs' "$logs/$mode.il"
        require_il '.field private object cell' "$logs/$mode.il"
        sed -n '/^\.class .* Reordered$/,/end of class Reordered$/p' "$logs/$mode.il" > "$logs/reordered.il"
        require_il 'Interlocked::CompareExchange(object&' "$logs/reordered.il"
        stores="$logs/stores.il"
        sed -n -e '/^\.class .* StoreBuffering$/,/end of class StoreBuffering$/p' \
               -e '/^\.class .* ArrayEvaluation$/,/end of class ArrayEvaluation$/p' \
               -e '/^\.class .* SemanticsKt$/,/end of class SemanticsKt$/p' \
               -e '/^\.class .* Delegates$/,/end of class Delegates$/p' "$logs/$mode.il" > "$stores"
        for type in int32 int64 object; do
            require_il "Interlocked::Exchange($type&" "$stores"
        done
        if grep -Fq 'Volatile::Write' "$stores"; then
            echo "Regular scalar, array and delegated stores must use Exchange" >&2
            exit 1
        fi
        require_il 'ldflda int32 Counter::count' "$counter"
        require_il 'ldflda int64 Counter::total' "$counter"
        for type in int32 int64; do
            for op in Volatile::Read Volatile::Write Interlocked::Add Interlocked::Exchange Interlocked::CompareExchange; do
                require_il "System.Threading.$op($type&" "$counter"
            done
        done
        require_il '.field private int64 state' "$loops"
        require_il 'Volatile::Read(int64&)' "$loops"
        require_il 'Interlocked::CompareExchange(int32&' "$loops"
        require_il 'Interlocked::CompareExchange(int64&' "$loops"
        if grep -E 'kotlinx\.atomicfu|call(virt)? .*::atomicfu\$' "$counter" "$loops"; then
            echo "Unexpected wrapper or non-inlined helper in lowered code" >&2
            exit 1
        fi
        require_il 'Interlocked::CompareExchange(int32&' "$extensions"
        require_il 'Volatile::Read(int32&)' "$extensions"
        require_il '.field private int32 bits' "$logs/$mode.il"
        require_il '.field private int64 wide' "$logs/$mode.il"
        require_il '.field private int32 counter' "$logs/$mode.il"
        for field in 'int32 publicInInternal' 'int32[] bitsArray' 'object[] labels' 'int32 readyFlag' \
                     'int32 contextInt' 'int32[] contextArray' 'static int64 staticCount'; do
            require_il ".field private $field" "$logs/$mode.il"
        done
        require_il 'ldsflda int64 StaticStorage::staticCount' "$logs/$mode.il"
        require_il 'RemoteStorage::atomicfu$addAndGet$publicInInternal' "$logs/$mode.il"
        require_il 'RemoteStorage::atomicfu$getAndSet$labels' "$logs/$mode.il"
        require_il 'ldsflda int64 StorageKt::top' "$logs/$mode.il"
        require_il '.field private static object topRef' "$logs/$mode.il"
        require_il 'Volatile::Read<object>(!!0&)' "$storage"
        require_il 'Volatile::Write<object>(!!0&, !!0)' "$storage"
        require_il 'Interlocked::Exchange(object&, object)' "$storage"
        require_il 'Interlocked::CompareExchange(object&' "$storage"
        if grep -E 'atomicfu\$(volatile(Read|Write)|interlocked(Compare)?Exchange)Ref' "$logs/$mode.il"; then
            echo "Unsubstituted CLR intrinsic in consumer assembly" >&2
            exit 1
        fi
        if grep -F '::exposeProjectedArguments(' "$storage"; then
            echo "Unexpected projected array staging in lowered storage" >&2
            exit 1
        fi
        for field in 'int32 flag' 'object ref' 'object generic' 'int32[] ints' 'int64[] longs' \
                     "int32[] 'flags'" 'object[] refs' 'int32 backing' 'int64 wide$delegate' \
                     'int32 start' 'object end' 'int32 current' 'object cast'; do
            require_il ".field private $field" "$storage"
        done
        for type in Int32 Int64 Object; do
            require_il "ldelema [System.Runtime]System.$type" "$storage"
        done
        if grep -F 'kotlinx.atomicfu' "$extensions" "$storage"; then
            echo "Unexpected runtime access in lowered extension or storage" >&2
            exit 1
        fi
        require_il "AtomicInt '<shared>" "$logs/$mode.il"
        require_il "AtomicLong '<nonInline>" "$logs/$mode.il"
        require_il "AtomicInt '<escaped>" "$logs/$mode.il"
        require_il "AtomicLong '<referenced>" "$logs/$mode.il"
        require_il "AtomicInt '<exposed>" "$logs/$mode.il"
    else
        require_il "AtomicInt '<count>" "$counter"
        require_il "AtomicLong '<total>" "$counter"
        require_il "AtomicLong '<state>" "$loops"
        require_il "AtomicInt '<bits>" "$logs/$mode.il"
        require_il "AtomicBoolean '<flag>" "$storage"
        require_il "AtomicIntArray '<ints>" "$storage"
    fi
    echo "PASS compiler ($mode)"
done
