# Contract fixture

This directory is not a published module. CI compiles it with
`scripts/module-build` against the current core SDK on every Android build, so
breaking changes to the public module SDK surface or the additive contract v1.1
fields fail the build before a module release. The JVM tests also cover the
legacy `ToolCallResult` constructors for already compiled DEX files.
