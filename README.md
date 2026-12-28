# DotKtX.AtomicFU — kotlinx-atomicfu for the CLR

A port of [kotlinx-atomicfu](https://github.com/Kotlin/kotlinx-atomicfu)'s runtime library to the
**DotKt Kotlin/CLR** toolchain, built as a real **Kotlin
Multiplatform** library (`expect`/`actual`) via the **`DotKt.Sdk.Mpp`** SDK. Produces a single
assembly: **`artifacts/bin/DotKtX.AtomicFU/Release/net8.0/DotKtX.AtomicFU.dll`** (dll only — no klib), packaged as the NuGet package
**`DotKtX.AtomicFU` 0.9.24-rc2** (upstream 0.33.0). The current source uses DotKt SDK **0.9.44-rc2**;
the published `0.9.7` package was built with SDK `0.9.25`.

For SDK 0.9.44-rc2, reference the package built from this source:

```xml
<PackageReference Include="DotKtX.AtomicFU" Version="[0.9.24-rc2]" />
```

The package requires exactly `DotKt.Stdlib` 0.9.44-rc2. Build consumers with the same SDK and toolchain.
The library targets `net8.0` and runs on .NET 8 or newer.
The full package version is `0.9.24-rc2+0.33.0`. NuGet uses `0.9.24-rc2` for restore and the package filename.

## Why a runtime port (no compiler plugin)

On the JVM, atomicfu relies on a **compiler plugin** that rewrites boxed `atomic()` wrappers into
raw fields + `VarHandle`. kotlin/clr has no such plugin, so — exactly like atomicfu's own
**Kotlin/Native** source set — this is a *runtime* library: real `AtomicRef/Int/Long/Boolean`
wrapper classes. Each delegates to the CLR stdlib's `kotlin.concurrent.atomics.*` types, which are
already bound to `System.Threading.Interlocked` (lock-free Int/Long) / `System.Threading.Monitor`
(Boolean/Reference). No compiler special-casing — a plain *build-and-actualize over the stdlib*.

## MPP structure — one compilation, `expect` + `actual`, one dll

DotKt is single-target (CLR only), so MPP here is *one* compilation holding two source kinds:

- `src/DotKtX.AtomicFU/commonMain/kotlin/**` — the platform-agnostic `expect` declarations + the concrete inline RMW helpers,
  atomic arrays, and `TraceBase`/`TraceFormat` (tagged as the common set via `-Xcommon-sources`).
- `src/DotKtX.AtomicFU/clrMain/kotlin/**` — the CLR `actual`s (the wrapper bodies, Monitor locks, `SemaphoreSlim` parking).

`DotKt.Sdk.Mpp` sets `DotKtMultiplatform=true`; the project explicitly tags
`commonMain/kotlin/**/*.kt` with `DotKtCommon`. One `kotc` pass emits one fully-actualized dll.

## What's included (full parity + parking)

| Area | Types / functions | Backed by |
|------|-------------------|-----------|
| Atomics | `atomic(...)`, `AtomicRef<T>`, `AtomicInt`, `AtomicLong`, `AtomicBoolean` | `kotlin.concurrent.atomics.*` (Interlocked / Monitor) |
| RMW helpers | `loop`, `update`, `getAndUpdate`, `updateAndGet` (inline, common) | over `value`/`compareAndSet` |
| Arrays (deprecated) | `AtomicIntArray`, `AtomicLongArray`, `AtomicBooleanArray`, `AtomicArray<T>`, `atomicArrayOfNulls` | arrays of atomics |
| Trace | `TraceBase`/`None`, `TraceFormat`, `Trace()`, `named()`, `traceFormatDefault` | no-op (mirrors Native) |
| Locks | `SynchronizedObject`, `synchronized`, `ReentrantLock`, `reentrantLock`, `withLock` | `System.Threading.Monitor` |
| Mutex | `SynchronousMutex` + `withLock` | ported `NativeMutex` over `ParkingSupport` |
| Parking | `ParkingSupport`, `ParkingHandle`, `@ExperimentalThreadBlockingApi` | per-thread `System.Threading.SemaphoreSlim(0,1)` + `ThreadLocal` |

## Layout

```text
src/DotKtX.AtomicFU/
  DotKtX.AtomicFU.ktproj
  commonMain/kotlin/kotlinx/atomicfu/   expect + shared helpers/arrays/Trace
  clrMain/kotlin/kotlinx/atomicfu/      CLR actual implementations
tests/atomics-locks/                  same-module atomics + locks
tests/parking/                        same-module parking + mutex
tests/consumer/                       cross-module ProjectReference consumer
scripts/                              build.sh, verify.sh, pack.sh
artifacts/                            generated DLLs, packages, verification logs
upstream/                             optional reference clone, not needed to build or pack
```

Sources derive from the local reference checkout of `Kotlin/kotlinx-atomicfu`, tag **0.33.0**.
The Kotlin package remains `kotlinx.atomicfu`. NuGet IDs are case-insensitive, so version **0.9.3**
separates the renamed CLR assembly from the previous lowercase assembly in **0.9.2**.

## Build & verify

Build with .NET SDK 10 or later, the .NET 10 runtime required by DotKt, and Java 21 or later.
The verification projects run on .NET 8. The DotKt NuGet feed supplies
`DotKt.Sdk.Mpp`/`DotKt.Sdk`/`DotKt.Toolchain`/`DotKt.Stdlib` `0.9.44-rc2`.

```bash
bash scripts/build.sh
bash scripts/verify.sh
bash scripts/pack.sh
# Package: artifacts/packages/DotKtX.AtomicFU.0.9.24-rc2.nupkg
```

`verify.sh` runs three asserted gates: **atomics + locks**, **parking + SynchronousMutex** (including
cross-thread park/unpark), and the [cross-module consumer](tests/consumer/README.md), which references
the library via `ProjectReference`. It compares program stdout with each case's `expected.txt`.
Build logs and actual output are saved under `artifacts/verification/`.

Validation on 2026-11-17: Release build and all three functional gates passed with
.NET SDK `10.0.401` and DotKt SDK/Toolchain/Stdlib `0.9.25`. The `0.9.7+0.33.0`
package was checked for its assembly, Stdlib dependency, license and notice files.

Validation on 2026-11-18: the source Release build and all three functional gates
passed with .NET SDK `11.0.100` and DotKt SDK/Toolchain/Stdlib `0.9.27`.

IL soundness (optional): `ilverify` reports the **entire core surface clean** — atomics, factories,
Trace, `SynchronizedObject`/`synchronized`/`ReentrantLock`, `SynchronousMutex`, `ParkingSupport`/
`ParkingHandle`. The residual findings are the toolchain's documented strictness tail: `ReturnMissing`
on `while(true)`/`Nothing`-returning bodies (`loop`/`getAndUpdate`/`updateAndGet`, `NativeMutex`'s
loops) and one `DelegateCtor` on the deprecated `AtomicArray` init-lambda — all run correctly.

## Toolchain findings (kotlin/clr)

**Fixed across 0.9.6** (several credited "surfaced by the atomicfu CLR port"): cross-module re-import
`virtual` (#133); cross-module `inline` extension + lambda splice (#133); lambda→generic-`System.Func<T>`
(#133); external-generic `new` over a free type param (#123); the Library ilemit-reference gap; the
four issues this port filed — dotted-filename file-class round-trip (**#16**), direct property get/set
on a re-imported Kotlin type → `clrPropGet`/`clrPropSet` (**#17**), generic result member re-import
degrading to `Any?` (**#18**), and the lambda→delegate overload regression (**#19**, `Thread`/`Task.Run`).
As of 0.9.6-rc2 the **core cross-module consumption runs end-to-end** — atomics, the `update`/`getAndUpdate`
inline extensions, direct `value` get **and** set, `synchronized`, `withLock`, and cross-thread parking.

As of **0.9.6-rc4, cross-module consumption is complete — the *entire* public API runs end-to-end**
from a separate assembly (`tests/consumer/consumer.ktproj`, an asserted gate): atomics, `update`/`getAndUpdate`,
`value` get+set, the generic factories `atomic<T?>(null)` **and** `atomicArrayOfNulls<T>`, the atomic
arrays, `synchronized`, and `withLock`. All the issues this port surfaced (#16–#19, #25) are fixed;
no residual toolchain gaps remain for the port.
