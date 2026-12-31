# Publishing to NuGet.org

In GitHub, restrict the `release` environment to the tag patterns `v*` and
`compiler-v*`. Set the Actions variable `NUGET_USER` to the publishing
account's NuGet.org profile name. Protect both tag patterns and use
environment approvals as appropriate.

On NuGet.org, configure the [Trusted Publishing policy][policy] for
`tmyt/dotktx.atomicfu`, workflow file `release.yml` and environment `release`.
Scope publishing to `DotKtX.AtomicFU` and `DotKtX.AtomicFU.Compiler`. For
the compiler's first release, allow creation of that package ID. Once
both IDs exist, restrict publishing to new versions. No stored API key
is needed.

## Select a package

The two packages have independent versions. Use an unpublished version
and push the matching tag on the release commit. Omit any `+` build metadata.

| Tag | Only package published | Version source |
|---|---|---|
| `v<version>` | `DotKtX.AtomicFU` | `AtomicFURuntimeVersion` in `Directory.Build.props` |
| `compiler-v<version>` | `DotKtX.AtomicFU.Compiler` | `src/DotKtX.AtomicFU.Compiler/DotKtX.AtomicFU.Compiler.nuspec` |

The compiler package uses `<plugin>+<atomicfu>-kotlin-<kotlin>`. The build
metadata records the upstream kotlinx-atomicfu version and the Kotlin
compiler version bundled with DotKt.Toolchain. For `0.1.0+0.33.0-kotlin-2.5.0`,
use `compiler-v0.1.0` and reference `[0.1.0]` in consumers.

NuGet ignores build metadata for package identity. Bump the plugin version
before the `+` for each release, even when only an upstream version changes.

Keep the README, compiler test fixtures and integration scripts in sync
with the nuspec. To dispatch manually, select a matching tag. A branch
dispatch cannot publish.

Pull requests verify the runtime and test both packages together, including
plugin activation, diagnostics and generated IL. They do not publish.
Runtime tags pack the verified Release build. Compiler tags restore the
runtime project to locate the pinned toolchain but build only the plugin.

## Release order and retries

Both packages use the pinned DotKt GitHub Release as their build input.
They can ship independently. After NuGet.org accepts the selected package,
the workflow attaches that same nupkg to the matching GitHub Release.

If the GitHub Release job fails, use **Re-run failed jobs** on the original
run to reuse its `unsigned-nupkgs` artifact without republishing to NuGet.org.

[policy]: https://learn.microsoft.com/en-us/nuget/nuget-org/trusted-publishing#github-actions-setup
