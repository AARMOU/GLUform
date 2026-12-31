//! Import local Fusion designs as SolidCraft base solids. No network or Autodesk runtime.
//! Only the .f3d source is read. The private intermediate lives through one synchronous
//! engine command, whose Import feature embeds the resulting STEP data in the new design.
use cadmpeg_codec_f3d::F3dCodec;
use cadmpeg_core::decode::{DecodeArena, DecodeContext, DecodeDepth, DecodeMode, DecodePolicy, ResourceLimits};
use cadmpeg_ir::codec::write::{EncodeInput, target::TargetRequest};
use cadmpeg_ir::validate::validate_neutral_for_decode;
use cadmpeg_ir::{Codec, DecodeOptions};
use cadmpeg_registry::{Format, build_encoder};
use serde_json::Value;
use std::fs::File;
use std::io::{self, Read, Write, Cursor};
use std::path::Path;
use tempfile::TempDir;

const MIB: u64 = 1024 * 1024;
const MAX_ARCHIVE: u64 = 32 * MIB;
const MAX_STEP: u64 = 96 * MIB;

struct Bounded<'a> { file: &'a mut File, remaining: u64 }
impl Write for Bounded<'_> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if bytes.len() as u64 > self.remaining {
            return Err(io::Error::other("Fusion model exceeds the mobile output limit"));
        }
        let written = self.file.write(bytes)?;
        self.remaining -= written as u64;
        Ok(written)
    }
    fn flush(&mut self) -> io::Result<()> { self.file.flush() }
}

pub(crate) struct Part {
    // Dropping this object unlinks the temporary file on error, panic or success.
    _stage: TempDir,
    pub notices: usize,
}

/// Only translate file inputs. Never let Save As store SolidCraft data in a Fusion file.
pub(crate) fn prepare(cmd: &str, parameters: &mut Value) -> Result<Option<Part>, String> {
    let Some(raw) = parameters.get("path").and_then(Value::as_str) else { return Ok(None) };
    let path = Path::new(raw);
    let ext = path.extension().and_then(|e| e.to_str()).unwrap_or("");
    if ext.eq_ignore_ascii_case("f3z") {
        return Err("Linked Fusion assemblies (.f3z) are not supported.".into());
    }
    if !ext.eq_ignore_ascii_case("f3d") { return Ok(None) }
    if !matches!(cmd, "doc.open" | "file.insert_step") {
        return Err("Fusion files are import-only. Save a new .sc design.".into());
    }
    let dir = path.parent().filter(|d| !d.as_os_str().is_empty()).unwrap_or_else(|| Path::new("."));
    let mut data = Vec::new();
    let file = File::open(path).map_err(|_| "Cannot read the Fusion archive")?;
    file.take(MAX_ARCHIVE + 1).read_to_end(&mut data).map_err(|_| "Cannot read the Fusion archive")?;
    if data.len() as u64 > MAX_ARCHIVE { return Err("Fusion archive is over 32 MiB.".into()); }
    if !data.starts_with(b"PK\x03\x04") { return Err("Invalid Fusion archive.".into()); }

    let policy = DecodePolicy {
        mode: DecodeMode::Strict,
        limits: ResourceLimits {
            max_input_bytes: MAX_ARCHIVE, max_decompressed_bytes_total: 192 * MIB,
            max_decompressed_bytes_per_expand: 96 * MIB, max_retained_bytes: 256 * MIB,
            max_entities: 2_000_000, max_recursion_depth: 96,
        },
    };
    let len = data.len() as u64;
    let decoded = F3dCodec.decode(&mut Cursor::new(data), &DecodeOptions { depth: DecodeDepth::Geometry, policy })
        .map_err(|_| "Cannot decode this Fusion design. Try a smaller, complete single-design archive.")?;
    let (model, report, fidelity) = decoded.into_parts();
    if !report.geometry_transferred() {
        return Err("This Fusion archive has no readable solid geometry.".into());
    }
    let arena = DecodeArena::new();
    let ctx = DecodeContext::for_loaded_input(&arena, &policy, len)
        .map_err(|_| "Fusion model exceeds mobile limits.")?;
    let validation = validate_neutral_for_decode(&ctx, &model, Vec::new())
        .map_err(|_| "Cannot validate the Fusion model.")?;
    ctx.finish_session().map_err(|_| "Fusion model exceeds mobile limits.")?;
    if !validation.is_ok() { return Err("Fusion model failed geometry validation.".into()) }

    let encoder = build_encoder(Format::Step);
    let plan = encoder.plan(EncodeInput::new(&model, Some(&fidelity)), TargetRequest::Explicit("ap214"))
        .map_err(|_| "Cannot transfer these Fusion solids.")?;
    let losses = &plan.report().losses;
    if losses.iter().any(|d| d.code.to_string() == "step/export.no-exportable-solids") {
        return Err("No solids to import. Mesh-only and sketch-only designs are unsupported.".into());
    }
    let notices = report.losses.len() + validation.findings.len() + losses.len();
    // A private directory isolates simultaneous preparations. Use a stable component
    // name inside it so the temporary random suffix never appears in the model tree.
    let stage = tempfile::Builder::new().prefix("glu-fusion-").tempdir_in(dir)
        .map_err(|_| "Cannot prepare a private Fusion import folder.")?;
    let step = stage.path().join("Fusion.step");
    {
        let mut file = File::create_new(&step).map_err(|_| "Cannot stage the Fusion import.")?;
        let mut out = Bounded { file: &mut file, remaining: MAX_STEP };
        plan.write_to(&mut out).map_err(|_| "Cannot write the Fusion geometry within mobile limits.")?;
        out.flush().map_err(|_| "Cannot finish the Fusion import.")?;
        if out.remaining == MAX_STEP { return Err("Fusion import returned no solids.".into()); }
    }
    parameters["path"] = Value::String(step.to_str().ok_or("Invalid private cache path")?.to_owned());
    Ok(Some(Part { _stage: stage, notices }))
}
