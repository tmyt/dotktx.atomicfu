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
| `v<version>` | `DotKtX.AtomicFU` | `src/DotKtX.AtomicFU/DotKtX.AtomicFU.ktproj` |
| `compiler-v<version>` | `DotKtX.AtomicFU.Compiler` | `src/DotKtX.AtomicFU.Compiler/DotKtX.AtomicFU.Compiler.nuspec` |

For example, `compiler-v0.9.24-experimental.5` publishes only the plugin.
Keep its version in the README, compiler test fixtures and integration
scripts in sync with the nuspec. To dispatch manually, select a matching
tag. A branch dispatch cannot publish.

Pull requests build and test both packages without publishing. Tag builds
run the same checks and pass only the selected package to the publish job.
The shared action checks the package ID, version, source commit and remote
tag, then downloads and verifies the repository-signed package from NuGet.org.

## Release order and retries

Before tagging, confirm the pinned DotKt packages are on NuGet.org.
For a compiler release, also check that the matching AtomicFU runtime is
available. Applications reference the two packages separately.

If publication fails after NuGet.org accepts a package, wait for indexing
and use **Re-run failed jobs** on the original run. This reuses the original
`unsigned-nupkgs` artifact for verification.

[policy]: https://learn.microsoft.com/en-us/nuget/nuget-org/trusted-publishing#github-actions-setup
