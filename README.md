# DotKtX.AtomicFU

DotKtX.AtomicFU brings [kotlinx-atomicfu](https://github.com/Kotlin/kotlinx-atomicfu)
0.33.0 to Kotlin on the CLR. The runtime targets `net8.0` and uses DotKt 0.9.44.
Use the same version of the DotKt SDK, toolchain and standard library in the
consuming project.

## Runtime

Reference the runtime in your `.ktproj` to use the `kotlinx.atomicfu` API.

```xml
<ItemGroup>
  <PackageReference Include="DotKtX.AtomicFU" Version="[0.9.24]" />
</ItemGroup>
```

```kotlin
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.updateAndGet

class Counter {
    private val count = atomic(0L)

    fun next(): Long = count.incrementAndGet()
    fun add(delta: Long): Long = count.updateAndGet { it + delta }
}
```

By default, atomic properties hold wrappers backed by
`kotlin.concurrent.atomics`. The runtime also provides atomic arrays,
delegated properties, no-op tracing, monitor-based locks, `SynchronousMutex`
and thread parking. The `DotKt.Sdk.Mpp` project compiles `commonMain` and
`clrMain` into a single `DotKtX.AtomicFU.dll`. The package version is
`0.9.24+0.33.0`. NuGet uses `0.9.24` for restore.

## Build and test

Use .NET SDK 10 or later, the .NET 10 runtime for DotKt, the .NET 8 runtime
for the test executables and JDK 21 or later. NuGet.org supplies DotKt 0.9.44.

```bash
bash scripts/build.sh
bash scripts/verify.sh
bash scripts/pack.sh
```

`verify.sh` checks atomics, locks, parking and a separate Kotlin consumer.
`pack.sh` writes the runtime package to `artifacts/packages/`.
