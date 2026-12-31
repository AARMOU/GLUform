//! Design tools shared by the assistant's catalog, trial, preview and commit.
//! New engine commands are opt-in. The catalog cannot grant execution privileges.
use super::{Session, Value, json};
use solidcraft_engine::{CommandSpec, command_specs, find_command};
use std::collections::HashSet;
use std::sync::OnceLock;

type Checked<T> = Result<T, String>;
const BAD: &str = "Unsupported CAD parameters";
const DENIED: &str = "This command is outside the assistant's design tools";
pub(super) const LIMIT: usize = 192;

fn permitted(spec: &CommandSpec) -> bool {
    static APPROVED: OnceLock<HashSet<&'static str>> = OnceLock::new();
    spec.planned.is_none()
        && (spec.undoable || matches!(spec.id, "sketch.edit" | "sketch.finish"))
        && APPROVED.get_or_init(|| include_str!("assistant_tools.txt").split_whitespace().collect()).contains(spec.id)
}

fn command(id: &str) -> Checked<&'static CommandSpec> {
    find_command(id).filter(|s| s.id == id && permitted(s)).ok_or_else(|| DENIED.into())
}

pub(super) fn catalog() -> Value {
    let ids: Vec<_> = command_specs().into_iter().filter(|s| permitted(s)).map(|s| s.id).collect();
    json!({"ids":ids, "limit":LIMIT})
}

fn validate_tree(value: &Value, depth: usize, remaining: &mut usize) -> Checked<()> {
    if depth > 14 || *remaining == 0 { return Err(BAD.into()); }
    *remaining -= 1;
    match value {
        Value::Object(obj) => {
            for (key, v) in obj {
                if key.is_empty() || key.len() > 128 || key.chars().any(char::is_control) {
                    return Err(BAD.into());
                }
                let k = key.to_ascii_lowercase();
                if matches!(k.as_str(), "url" | "uri" | "file" | "filename" | "filepath" | "directory" |
                    "folder" | "script" | "commands" | "execute" | "live" | "overwrite" | "external" |
                    "base64" | "bytes" | "payload" | "restore_marker" | "command_id")
                    || (k.ends_with("_path") && !v.is_array()) || k.ends_with("_file") || k.ends_with("_url") {
                    return Err(BAD.into());
                }
                // Geometric paths can be lists of sketch references or curve IDs.
                if k == "path" && !v.is_array() { return Err(BAD.into()); }
                if k == "command" { command(v.as_str().ok_or(BAD)?)?; }
                if matches!(k.as_str(), "count" | "count1" | "count2" | "instances" | "copies" | "turns" | "samples")
                    && !v.as_f64().is_some_and(|n| (0.0..=512.0).contains(&n)) { return Err(BAD.into()); }
                validate_tree(v, depth+1, remaining)?;
            }
            if obj.get("count1").and_then(Value::as_f64).unwrap_or(1.0)
                * obj.get("count2").and_then(Value::as_f64).unwrap_or(1.0) > 1024.0 {
                return Err(BAD.into());
            }
        }
        Value::Array(a) => {
            for v in a { validate_tree(v, depth+1, remaining)?; }
        }
        Value::String(s) => {
            if s.len() > 2048 || s.contains("://") || s.starts_with('/') || s.contains("../")
                || s.contains('\\') || s.chars().any(|c| c.is_control() && c != '\n')
                || s.chars().any(|c| matches!(c, '\u{202a}'..='\u{202e}'|'\u{2066}'..='\u{2069}')) {
                return Err(BAD.into());
            }
        }
        Value::Number(n) if !n.as_f64().is_some_and(|x| x.is_finite() && x.abs() <= 1.0e9) => return Err(BAD.into()),
        _ => {}
    }
    Ok(())
}

pub(super) fn guard(id: &str, params: &Value) -> Checked<()> {
    command(id)?;
    if !params.is_object() { return Err(BAD.into()); }
    let mut left = 8192;
    validate_tree(params, 0, &mut left)?;
    if id == "timeline.redefine" {
        let inner = params["command"].as_str().ok_or(BAD)?;
        if !inner.starts_with("solid.") && !inner.starts_with("surface.") && !inner.starts_with("construct.") {
            return Err(DENIED.into());
        }
    }
    Ok(())
}

fn nth<'a>(values: &'a [Value], s: Option<&str>) -> Checked<&'a Value> {
    let index = s.and_then(|s| s.parse::<usize>().ok()).and_then(|n| n.checked_sub(1)).ok_or(BAD)?;
    values.get(index).ok_or_else(|| "Reference needs a current pick or a previous step.".into())
}

// References are entire JSON values, never string substitution. A model cannot substitute a command.
fn resolve(token: &str, targets: &[Value], replies: &[Value]) -> Checked<Value> {
    let mut parts = token[1..].split('.');
    let first = parts.next().ok_or(BAD)?;
    let item = if first == "step" {
        let previous = nth(replies, parts.next())?;
        let field = parts.next().ok_or(BAD)?;
        if !matches!(field, "feature" | "sketch" | "created" | "created_bodies" | "changed_bodies" |
            "bodies" | "component" | "occurrence" | "joint" | "name" | "id" | "points" | "curves" | "parameter") {
            return Err(BAD.into());
        }
        let mut result = previous.get(field).ok_or(BAD)?;
        for key in parts {
            result = if let Some(a) = result.as_array() {
                a.get(key.parse::<usize>().map_err(|_| BAD)?).ok_or(BAD)?
            } else { result.get(key).ok_or(BAD)? };
        }
        result
    } else {
        let t = nth(targets, Some(first))?;
        let field = parts.next().ok_or(BAD)?;
        let ok = match field {
            "body" => t["body"].is_string(),
            "point" => matches!(t["kind"].as_str(), Some("face" | "edge" | "vertex")),
            "normal" => t["kind"] == "face",
            _ => false,
        };
        if !ok || parts.next().is_some() { return Err(BAD.into()); }
        t.get(field).ok_or(BAD)?
    };
    if item.is_null() || item.to_string().len() > 8192 { return Err(BAD.into()); }
    Ok(item.clone())
}

fn bind(val: &mut Value, targets: &[Value], replies: &[Value], remaining: &mut usize) -> Checked<()> {
    match val {
        Value::String(s) if s.starts_with('@') => {
            let replacement = resolve(s, targets, replies)?;
            *remaining = remaining.checked_sub(replacement.to_string().len()).ok_or(BAD)?;
            *val = replacement;
        }
        Value::Array(vs) => for v in vs { bind(v,targets,replies,remaining)?; },
        Value::Object(obj) => for v in obj.values_mut() { bind(v,targets,replies,remaining)?; },
        _ => {}
    }
    Ok(())
}

pub(super) fn plan_step(step: &Value, targets: &[Value], replies: &[Value]) -> Checked<(&'static str, Value)> {
    if step.as_object().map(|o| o.len()) != Some(3) || step["op"] != "cad" { return Err(BAD.into()); }
    let id = command(step["command"].as_str().ok_or(BAD)?)?.id;
    let mut args = step["params"].clone();
    guard(id,&args)?;
    let mut budget = 65536;
    bind(&mut args,targets,replies,&mut budget)?;
    guard(id,&args)?;
    Ok((id,args))
}

// Measure a single explicit reference. Expose numeric geometry, never names or file metadata.
fn numeric(val: &Value) -> Value {
    match val {
        Value::Array(a) => Value::Array(a.iter().map(numeric).collect()),
        Value::Object(m) => Value::Object(m.iter().filter_map(|(k,v)| {
            if v.is_string() || v.is_null() { None } else { Some((k.clone(), numeric(v))) }
        }).collect()),
        Value::String(_) => Value::Null,
        _ => val.clone()
    }
}

pub(super) fn geometry(source: &Session, body: &str, kind: &str, offset: usize) -> Checked<Value> {
    let mut s = source.scratch();
    if kind == "measure" {
        let result = s.execute("inspect.measure",&json!({"bodies":[body]})).map_err(|_| BAD)?;
        let b = result["bodies"].get(0).ok_or(BAD)?;
        let mut data = json!({});
        for key in ["closed","volume_mm3","area_mm2","center_of_mass","bbox","faces","edges","vertices","mass_g"] {
            if let Some(v) = b.get(key) { data[key] = numeric(v); }
        }
        return Ok(data);
    }
    let id = match kind { "faces"=>"model.faces", "edges"=>"model.edges", _=>return Err(BAD.into()) };
    let result = s.execute(id,&json!({"body":body})).map_err(|_| BAD)?;
    let entries = result[kind].as_array().ok_or(BAD)?;
    let mut list = vec![];
    for entry in entries.iter().skip(offset).take(24) {
        let mut data = json!({});
        for key in ["index","area","centroid","plane_normal","point","cylinder","radius","length","start","end","mid","midpoint","center","axis","exact"] {
            if let Some(v) = entry.get(key).filter(|v| !v.is_null()) { data[key] = numeric(v); }
        }
        list.push(data);
    }
    Ok(json!({"total":entries.len(),"offset":offset,"items":list}))
}

/// For a centered bore, derive the start plane and center from the body on the phone.
/// The body target is explicit, so neighboring components cannot be cut accidentally.
pub(super) fn bore(s: &Session, step: &Value, targets: &[Value]) -> Checked<(&'static str,Value)> {
    if step.as_object().map(|o| o.len()) != Some(4) { return Err(BAD.into()); }
    let index = step["target"].as_u64().and_then(|i| i.checked_sub(1)).ok_or(BAD)?;
    let body = targets.get(index as usize).and_then(|t| t["body"].as_str()).ok_or(BAD)?;
    let axis = match step["axis"].as_str() { Some("X")=>0, Some("Y")=>1, Some("Z")=>2, _=>return Err(BAD.into()) };
    let diameter = step["diameter"].as_f64().filter(|x| *x>0.0 && *x<=100_000.0).ok_or(BAD)?;
    let figures = geometry(s,body,"measure",0)?;
    let bounds = &figures["bbox"];
    let mut position = [0.0;3];
    let mut direction = [0.0;3];
    for i in 0..3 {
        let lo = bounds["min"][i].as_f64().ok_or(BAD)?;
        let hi = bounds["max"][i].as_f64().ok_or(BAD)?;
        position[i] = if i==axis { hi } else { (lo+hi)/2.0 };
    }
    direction[axis] = -1.0;
    Ok(("solid.hole",json!({"targets":[body],"position":position,"direction":direction,"diameter":diameter})))
}
