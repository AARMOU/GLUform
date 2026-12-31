# Fusion archive import for GLUform

This branch adds offline solid import to the existing unified Android debug build. The package is `com.gluform.app.diagnostics.f3d` and the launcher label is **GLUform F3D Test**. It can coexist with previous field builds.

## Using it

- **File → Open** loads a single Fusion design as a new document. **File → Insert into design** places the imported solids in the current design.
- Work on a copy. Verify dimensions, orientation, component placement and body count before using any imported part. Direct edits such as press/pull operate on imported faces.
- Use **Save As** to create an independent `.sc` document. The importer reads the source archive without writing to it. Fusion export, editing the source timeline, joint behavior, external references and `.f3z` assemblies are outside this version.
- A failed manual Open can pause background autosave to protect the previous recovery snapshot. Save the current work to a separate `.sc` file and reopen that saved copy before continuing.

## What runs on the phone

The Android document picker stages bytes in private cache on the engine executor. Both the copy and the native reader enforce a 32 MiB input limit. The Rust bridge decodes B-rep geometry with [cadmpeg 0.6.7](https://github.com/cadmpeg/cadmpeg/tree/v0.6.7/crates/cadmpeg-codec-f3d), validates the intermediate model, and restates the supported solids as STEP AP214 inside the app. SolidCraft v0.40.0 imports this data through its normal Open or Insert command. The intermediate is temporary. A saved design contains its own import feature. No Fusion installation, external converter, remote service or network access is used at runtime.

The decoder uses strict mode with limits on expansion, retained data, entity count and recursion. The intermediate write is limited to 96 MiB. These limits do not cap peak process memory. Test small single-part files first. Partial data and format differences are possible. The UI reports the number of import notices. Sketch-only or mesh-only archives without transferable solids are outside the scope of this reader.

## Regression checks

Run the Fusion workflow on this branch. For host testing, check out SolidCraft v0.40.0 at commit `d806707b8fc7d564a448cf607e9d45404c7462f0` as the sibling directory `../engine-src` of GLUform. Point `GLUFORM_F3D_FIXTURES` at the directory holding the four files pinned by the workflow. From GLUform's `rust` directory run

```sh
cargo test --locked --profile fusion-ci --test fusion -- --test-threads=1 --nocapture
```

The native tests share a single bridge session. They check a 10 mm cube, a 2 mm face edit, independent save and reopen, insertion, preservation of the previous model on rejected archives, temporary-file cleanup and two additional design samples. The workflow also runs the Android JVM suite and checks ARM64 packaging. These checks do not exercise an Android document provider, physical GPU or real device memory pressure.

The [fixtures and provenance](https://github.com/dutchman-cad/dutchman/blob/f8e20a576437103b8860fa8607ca60d946bf772b/crates/dutchman-core/tests/fixtures/README.md) include two synthetic cadmpeg fixtures and two CC0 designs. Tests fetch the exact public files and check SHA-256 values. No test designs are packaged with the app.
