# Kotlin consumer

`consumer.ktproj` references the AtomicFU runtime via `ProjectReference`.
The separate assembly uses atomic factories, inline helpers, property
reads and writes, array accessors and locks.

Run `bash scripts/verify.sh` from the repository root to compare the output
of `app.kt` with `expected.txt`.
