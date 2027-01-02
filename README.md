# DotKtX.AtomicFU

DotKtX.AtomicFU brings [kotlinx-atomicfu](https://github.com/Kotlin/kotlinx-atomicfu)
0.33.0 to Kotlin on the CLR. The runtime targets `net8.0` and uses DotKt 0.9.45.
The published `0.9.25` runtime pins `DotKt.Stdlib` to `0.9.45`. Packages built
from this source specify a minimum instead. That does not guarantee binary
compatibility between 0.9.x releases.

## Runtime

Reference the runtime from NuGet.org in your `.ktproj` to use the
`kotlinx.atomicfu` API.

```xml
<ItemGroup>
  <PackageReference Include="DotKtX.AtomicFU" Version="[0.9.25]" />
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
`0.9.25+0.33.0`. NuGet uses `0.9.25` for restore.

## Opt in to the compiler plugin

`DotKtX.AtomicFU.Compiler` rewrites eligible atomic operations in the project
being compiled. It uses the AtomicFU front-end checks from Kotlin 2.5.0 and
adapts the JVM and Native IR transformations to CLR fields and array elements.

The plugin has its own release version. In `0.1.0+0.33.0-kotlin-2.5.0`,
`0.1.0` is the version NuGet restores. The build metadata identifies
kotlinx-atomicfu `0.33.0` and Kotlin `2.5.0`, whose IR APIs the plugin uses.
Keep the runtime reference and add the compiler package directly
to each `.ktproj` where you want lowering. For a local build, run
`bash scripts/pack.sh` and add `artifacts/packages/` as a NuGet source.

```xml
<ItemGroup>
  <PackageReference Include="DotKtX.AtomicFU" Version="[0.9.25]" />
  <PackageReference Include="DotKtX.AtomicFU.Compiler"
                    Version="[0.1.0]" PrivateAssets="all" />
</ItemGroup>
```

The build loads the plugin JAR into `kotc` only for a direct reference.
`PrivateAssets="all"` keeps the compiler package out of downstream dependencies.
For example, if only DotKtX.Coroutines references the plugin, applications
use its optimized DLL without enabling AtomicFU diagnostics or lowering
in their own code. Adding the plugin to an application cannot rewrite a
prebuilt library. To disable the plugin, remove the compiler reference from
the project that uses it and rebuild.

### CLR lowering

In the counter above, the plugin stores `count` as an `int64` field.
`next()` uses `Interlocked.Add`. The `updateAndGet` call in `add` reads
the current value and retries `Interlocked.CompareExchange` on contention.

| Kotlin type | CLR storage | Read and `lazySet` | Atomic updates |
|---|---|---|---|
| `AtomicInt` | `int32` | `Volatile.Read/Write` | `Interlocked.Add`, `Exchange`, `CompareExchange` |
| `AtomicLong` | `int64` | `Volatile.Read/Write` | `Interlocked.Add`, `Exchange`, `CompareExchange` |
| `AtomicBoolean` | `int32` (0 or 1) | `Volatile.Read/Write` | `Interlocked.Exchange`, `CompareExchange` |
| `AtomicRef<T>` | `object` | `Volatile.Read<object>`, `Volatile.Write<object>` | `Interlocked.Exchange`, `CompareExchange` using reference identity |

Regular `value` assignments use `Interlocked.Exchange` so a subsequent load
cannot move ahead of the store. Only `lazySet` uses `Volatile.Write`.
The same rules apply to array elements and delegated properties. The plugin
checks array bounds before evaluating call arguments and takes the element
address after the arguments have finished, including any suspending calls.
For references the plugin generates module-local `@ClrIntrinsic` bindings
that DotKt replaces with CLR calls.

### Which properties can be lowered?

- Prefer a private or internal final `val` with a default getter, initialized
  by an AtomicFU factory at the declaration or in an `init` block. Keep
  atomics out of the public API, including `@PublishedApi` declarations.
  The plugin supports top-level properties, objects, properties of
  module-local classes and private fields in `companion { ... }` blocks.
  Files in the same compilation can share an internal atomic.
- Use the atomic directly, including `array[index].value`, `compareAndSet`
  and the inline helpers `loop`, `update`, `getAndUpdate` and `updateAndGet`.
  Delegation with `by atomic(...)` or a stable atomic backing property in
  the same owner also supports lowering.
- A user-defined extension on a non-null atomic receiver can be specialized
  when it is private or internal, inline, non-suspending and declared in the
  same compilation. Define it at the top level or in the class that owns the
  atomic. This also applies to inline extension accessors. The plugin checks
  nested calls for unsupported uses of the receiver.
- Keep trace arguments free of side effects. Lowering can remove standalone
  `TraceBase.invoke` and `append` calls, including argument evaluation.

### Diagnostics and limitations

The AtomicFU FIR checks run by default. They reject uses such as exposing
an atomic in a public API, assigning a wrapper to a local variable or
declaring a non-inline atomic extension. To migrate existing code, you can
disable these checks while keeping IR lowering enabled.

```xml
<PropertyGroup>
  <DotKtAtomicFuDiagnostics>false</DotKtAtomicFuDiagnostics>
</PropertyGroup>
```

For code accepted by the front end, the plugin checks all uses before
changing a field. If the wrapper or an array element escapes, or an
operation requires an unsupported extension, the entire field keeps its
runtime representation. Annotations on the property, getter or field also
prevent lowering. Reference atomics with a concrete primitive or value
class type retain their wrappers to preserve identity semantics.

When an unconstrained `T` in `AtomicRef<T>` is a CLR value type, converting
the loaded object to `T` and back can lose reference identity. Lowered
`update`, `getAndUpdate` and `updateAndGet` keep the original object for
the comparison. The runtime alone can still retry indefinitely in this
case. Use the primitive atomic types for numeric counters.

DotKt 0.9.44 has limitations for companion extensions on
[.NET 8](https://github.com/tmyt/dotkt/issues/2941) and
[delegated companion extension properties](https://github.com/tmyt/dotkt/issues/2942).
Access to internal atomics across [friend assemblies](https://github.com/tmyt/dotkt/issues/2943)
is unsupported. Keep those operations in the declaring module.

### Performance with and without lowering

Median throughput in millions of operations per second across eight workers.
Both configurations used the same runtime, Release builds, .NET 8.0.34 and
DotKt 0.9.44 on a Ryzen 9 5900X under WSL2 x64. Tiered compilation was off.
Each row compares the runtime alone with the compiler package enabled.

| Operation | Off | On | On / off |
|---|---:|---:|---:|
| `AtomicInt.incrementAndGet` | 63.82 | 74.97 | 1.17× |
| `AtomicLong.getAndAdd(1)` | 58.09 | 77.74 | 1.34× |
| `AtomicInt.update` | 15.60 | 37.13 | 2.38× |
| `AtomicIntArray[3].getAndIncrement` | 56.06 | 76.62 | 1.37× |
| `AtomicBoolean.getAndSet` | 9.43 | 71.24 | 7.56× |
| `AtomicRef.value` read | 384.57 | 4,745.03 | 12.34× |
| `AtomicRef.value` write | 9.79 | 64.51 | 6.59× |
| `AtomicRef` CAS toggle | 3.73 | 16.72 | 4.49× |
| `Channel(64)` transfer | 0.534 | 0.889 | 1.67× |
| `StateFlow<Int>.value` read | 65.19 | 77.22 | 1.18× |
| `StateFlow<Int>` CAS increment | 1.518 | 1.445 | 0.95× |

The atomic workloads share one location and use 16 samples per mode.
The last three rows use 32 samples per mode and the same caller with two
builds of DotKtX.Coroutines (`7383978`). A transfer includes a send and a
receive. CAS rates count successful updates, including time spent retrying.
For the StateFlow CAS workload, median process-wide allocation per successful
update was 207 bytes with the plugin off and 247 bytes with it on. Results
depend on scheduling and contention.

## Build and test

Use .NET SDK 10 or later, the .NET 10 runtime for DotKt, the .NET 8 runtime
for the test executables and JDK 21 or later. NuGet.org supplies DotKt 0.9.45.

```bash
bash scripts/build.sh
bash scripts/verify.sh
bash scripts/pack.sh
```

`verify.sh` checks atomics, locks, parking and a separate Kotlin consumer.
`pack.sh` writes both NuGet packages to `artifacts/packages/`.

- `bash scripts/verify-compiler.sh` checks package activation, diagnostics,
  runtime fallback and generated IL. It requires `ilspycmd` and `timeout`.
- `bash scripts/verify-coroutines.sh` builds a temporary copy of
  `../dotktx.coroutines`. Set `COROUTINES_ROOT` to use another checkout.
- `python3 scripts/verify-compatibility.py --help` lists options for running
  upstream fixtures against Kotlin 2.5.0 and kotlinx-atomicfu 0.33.0.
