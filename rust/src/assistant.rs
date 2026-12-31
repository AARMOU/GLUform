//! GLUform mobile assistant. Only typed operations can reach the CAD engine.
//! The UI resolves numbered targets from local picks. Provider text is never executable.
use super::{Bridge, Session, Value, json, scene_of, with};
use std::collections::HashSet;
use std::sync::Arc;

const LABEL: &str = "GLUform assistant";
const BAD: &str = "Invalid assistant operation";
const STALE: &str = "Design changed. Request a fresh proposal.";
type Checked<T> = Result<T, String>;

fn check_design(session: &Session, input: &Value) -> Checked<()> {
    if input["uid"].as_u64() != Some(session.uid)
        || input["revision"].as_u64() != Some(session.revision)
        || session.active_sketch.is_some()
    {
        return Err(STALE.into());
    }
    Ok(())
}

fn number(v: &Value, key: &str, positive: bool) -> Checked<f64> {
    v[key].as_f64()
        .filter(|n| n.is_finite() && n.abs() <= 100_000.0 && (!positive || *n > 0.0))
        .ok_or_else(|| BAD.into())
}

fn exact(v: &Value, keys: &[&str]) -> Checked<()> {
    if v.as_object().is_some_and(|obj| {
        obj.len() == keys.len() && keys.iter().all(|key| obj.contains_key(*key))
    }) {
        Ok(())
    } else {
        Err(BAD.into())
    }
}

// All dimensions are in mm. Do not accept expressions, raw command IDs or file paths.
fn command(step: &Value, targets: &[Value], used: &mut HashSet<String>) -> Checked<(&'static str, Value)> {
    let op = step["op"].as_str().ok_or(BAD)?;
    let xyz = || -> Checked<[f64; 3]> {
        Ok([number(step, "x", false)?, number(step, "y", false)?, number(step, "z", false)?])
    };
    match op {
        "box" => {
            exact(step, &["op", "length", "width", "height", "x", "y", "z"])?;
            return Ok(("solid.box", json!({
                "length": number(step, "length", true)?, "width": number(step, "width", true)?,
                "height": number(step, "height", true)?, "center": xyz()?, "operation":"new"
            })));
        }
        "cylinder" => {
            exact(step, &["op", "diameter", "height", "x", "y", "z"])?;
            return Ok(("solid.cylinder", json!({
                "diameter": number(step, "diameter", true)?, "height": number(step, "height", true)?,
                "axis":"Z", "base": xyz()?, "operation":"new"
            })));
        }
        "sphere" => {
            exact(step, &["op", "diameter", "x", "y", "z"])?;
            return Ok(("solid.sphere", json!({
                "diameter":number(step, "diameter", true)?, "center":xyz()?, "operation":"new"
            })));
        }
        _ => {}
    }
    let id = step["target"].as_u64().filter(|n| (1..=8).contains(n)).ok_or(BAD)?;
    let pick = targets.get(id as usize - 1).ok_or(BAD)?;
    let name = pick["body"].as_str().filter(|n| !n.is_empty() && n.len() <= 1024).ok_or(BAD)?;
    let kind = pick["kind"].as_str().ok_or(BAD)?;
    if !matches!(kind, "body" | "face" | "edge") || !used.insert(name.to_owned()) {
        return Err("Select each body only once per proposal.".into());
    }
    let point = || -> Checked<&Value> {
        let p = &pick["point"];
        if p.as_array().is_some_and(|a| a.len() == 3 && a.iter().all(|v| v.as_f64().is_some_and(f64::is_finite))) {
            Ok(p)
        } else {
            Err(BAD.into())
        }
    };
    match op {
        "pull_face" if kind == "face" => {
            exact(step, &["op", "target", "distance"])?;
            let distance = number(step, "distance", false)?;
            if distance == 0.0 { return Err(BAD.into()); }
            Ok(("solid.press_pull", json!({"face":point()?, "body":name, "distance":distance})))
        }
        "fillet_edge" if kind == "edge" => {
            exact(step, &["op", "target", "radius"])?;
            Ok(("solid.fillet", json!({"edges":[point()?], "body":name, "radius":number(step, "radius", true)?})))
        }
        "chamfer_edge" if kind == "edge" => {
            exact(step, &["op", "target", "distance"])?;
            Ok(("solid.chamfer", json!({"edges":[point()?], "body":name, "distance":number(step, "distance", true)?})))
        }
        "move_body" | "copy_body" => {
            exact(step, &["op", "target", "x", "y", "z"])?;
            let v = xyz()?;
            if v == [0.0; 3] { return Err(BAD.into()); }
            Ok(("solid.move", json!({"bodies":[name], "translate":v, "copy":op=="copy_body"})))
        }
        "scale_body" => {
            exact(step, &["op", "target", "factor"])?;
            let factor = number(step, "factor", true)?;
            if factor == 1.0 || factor > 100.0 { return Err(BAD.into()); }
            Ok(("solid.scale", json!({"bodies":[name], "factor":factor})))
        }
        _ => Err(BAD.into()),
    }
}

fn evaluate(source: &Session, input: &Value) -> Checked<Session> {
    check_design(source, input)?;
    exact(input, &["uid", "revision", "targets", "steps"])?;
    let targets = input["targets"].as_array().filter(|a| a.len() <= 8).ok_or(BAD)?;
    let steps = input["steps"].as_array().filter(|a| (1..=6).contains(&a.len())).ok_or(BAD)?;
    let mut used = HashSet::new();
    let commands = steps.iter().map(|step| command(step, targets, &mut used)).collect::<Checked<Vec<_>>>()?;
    if !used.is_empty() {
        let world = source.world_state().map_err(|e| e.to_string())?;
        for name in &used {
            if !source.body_visible(name) || world.bodies.iter().filter(|b| &b.name == name).count() != 1 {
                return Err(STALE.into());
            }
        }
    }
    let mut copy = source.scratch();
    for (i, (id, args)) in commands.iter().enumerate() {
        let old = copy.doc.clone();
        let reply = copy.execute(id, args).map_err(|e| format!("Step {}: {e}", i + 1))?;
        // A command may add an undoable feature that fails during model regeneration.
        // Do not accept a new error, even if the command returned success.
        if copy.model.results.iter().any(|r| r.error.is_some()
            && !source.model.result(r.id).is_some_and(|before| before.error.is_some()))
        {
            return Err(format!("Step {} could not regenerate the solid.", i + 1));
        }
        if Arc::ptr_eq(&old, &copy.doc) || copy.undo.len() != i + 1
            || reply["errors"].as_u64().unwrap_or(0) != 0
        {
            return Err(format!("Step {} could not be applied as an undoable edit.", i + 1));
        }
    }
    if !copy.undo.first().is_some_and(|u| Arc::ptr_eq(&u.doc, &source.doc)) {
        return Err(STALE.into());
    }
    copy.world_state().map_err(|e| e.to_string())?;
    copy.undo.truncate(1);
    copy.undo[0].label = LABEL.into();
    copy.unprime();
    Ok(copy)
}

pub(crate) fn run(b: &mut Bridge, cmd: &str, input: &Value) -> Checked<Value> {
    if cmd == "assistant.undo" {
        exact(input, &["uid", "revision"])?;
        check_design(&b.session, input)?;
        if !b.session.undo.last().is_some_and(|step| step.label == LABEL) {
            return Err(STALE.into());
        }
        return b.session.execute("edit.undo", &json!({})).map_err(|e| e.to_string());
    }
    if cmd != "assistant.apply" { return Err(BAD.into()); }
    let evaluated = evaluate(&b.session, input)?;
    b.session.accept_computed(evaluated);
    Ok(json!({"steps":input["steps"].as_array().map_or(0, Vec::len)}))
}

/// Preview meshes belong to an isolated bridge. Never replace the live ray-picking table.
pub fn preview(payload: &str) -> Checked<Vec<u8>> {
    let input = serde_json::from_str(payload).map_err(|_| BAD)?;
    with(|b| {
        let mut staged = Bridge { session: evaluate(&b.session, &input)?, pick: Vec::new() };
        Ok(scene_of(&mut staged))
    })
}
