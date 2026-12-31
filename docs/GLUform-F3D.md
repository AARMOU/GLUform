# Fusion archive import for GLUform

This branch adds offline solid import to the existing unified Android debug build. The package is `com.gluform.app.diagnostics.assistant` and the launcher label is **GLUform Assistant Test**. It can coexist with previous field builds.

## Using it

- **File → Open** loads a single Fusion design as a new document. **File → Insert into design** places the imported solids in the current design.
- The mobile update starts a Fusion import in **Face** mode. Tap one face, choose **Press / Pull**, enter a signed distance in mm and confirm. To move the whole part, choose **Pick → Body**, tap the part and choose **Move / Copy**. Tap a body name in the browser to select it, or use **Rename** separately. The browser and large body fields support search.
- Work on a copy. Verify dimensions, orientation, component placement and body count before using any imported part. Direct edits such as press/pull operate on imported faces.
- Use **Save As** to create an independent `.sc` document. The importer reads the source archive without writing to it. Fusion export, editing the source timeline, joint behavior, external references and `.f3z` assemblies are outside this version.
- A failed manual Open can pause background autosave to protect the previous recovery snapshot. Save the current work to a separate `.sc` file and reopen that saved copy before continuing.

## What runs on the phone

The Android document picker copies the archive to private cache in 64 KiB chunks. Android and the native reader both cap a single archive at 256 MiB. The native reader checks file length and signature, rewinds, and passes the file directly to [cadmpeg 0.6.7](https://github.com/cadmpeg/cadmpeg/tree/v0.6.7/crates/cadmpeg-codec-f3d). This avoids holding a second full archive in the bridge. The codec still buffers the input in memory. GLUform validates the geometry and converts supported solids to a temporary STEP AP214 file on the phone. SolidCraft v0.40.0 imports it through its normal Open or Insert command. Saved designs contain their own import feature. Fusion import works offline. Optional AI chat contacts the chosen provider only when sending a message.

The strict decoder limits expansion, retained data, entity count and recursion. For archives over 32 MiB the phone first checks Android's low-memory signal. Those archives have budgets of 768 MiB for total expansion, 128 MiB per expansion and 768 MiB of retained data. The intermediate STEP write is capped at 256 MiB. None of these limits guarantees that a particular model fits available memory or storage. Large or complex designs can still fail. Verify dimensions, counts and placement if the UI reports import notices. Sketch-only or mesh-only archives without transferable solids are outside the scope of this reader.

## Regression checks

The source update includes an optional size test. From the repository root, run `python3 rust/tests/large_fusion.py "$GLUFORM_F3D_FIXTURES/generated_unit_cube.f3d"` to validate a temporary archive with 112 MiB of uncompressed padding. Pass `--cadhost /path/to/cadhost` to check the native Open path with a previously compiled host. Padding exercises archive volume. Real 100+ MB assemblies still require separate on-device checks for memory, usable picks, edits, recovery and save/reopen.

Run the Fusion workflow on this branch. For host testing, check out SolidCraft v0.40.0 at commit `d806707b8fc7d564a448cf607e9d45404c7462f0` as the sibling directory `../engine-src` of GLUform. Point `GLUFORM_F3D_FIXTURES` at the directory holding the four files pinned by the workflow. From GLUform's `rust` directory run

```sh
cargo test --locked --profile fusion-ci --test fusion -- --test-threads=1 --nocapture
```

The native tests share a single bridge session. They check a 10 mm cube, a 2 mm face edit, independent save and reopen, insertion, preservation of the previous model on rejected archives, temporary-file cleanup and two additional design samples. The workflow also runs the Android JVM suite and checks ARM64 packaging. These checks do not exercise an Android document provider, physical GPU or real device memory pressure.

The [fixtures and provenance](https://github.com/dutchman-cad/dutchman/blob/f8e20a576437103b8860fa8607ca60d946bf772b/crates/dutchman-core/tests/fixtures/README.md) include two synthetic cadmpeg fixtures and two CC0 designs. Tests fetch the exact public files and check SHA-256 values. No test designs are packaged with the app.
