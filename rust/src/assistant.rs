//! GLUform mobile assistant. Only typed operations can reach the CAD engine.
//! The UI resolves numbered targets from local picks. Provider text is never executable.
use super::{Bridge, Session, Value, json, scene_of, with};
use super::cad_tools;
use std::sync::{Arc, Mutex};
use std::sync::atomic::{AtomicU64, Ordering};
use solidcraft_engine::doc::progress::{self, Progress};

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

// Numeric shortcuts used for common edits. The command catalog handles full tools.
fn command(step: &Value, targets: &[Value]) -> Checked<(&'static str, Value)> {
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
    let id = step["target"].as_u64().filter(|n| (1..=32).contains(n)).ok_or(BAD)?;
    let pick = targets.get(id as usize - 1).ok_or(BAD)?;
    let name = pick["body"].as_str().filter(|n| !n.is_empty() && n.len() <= 1024).ok_or(BAD)?;
    let kind = pick["kind"].as_str().ok_or(BAD)?;
    if !matches!(kind, "body" | "face" | "edge") {
        return Err(BAD.into());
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

fn picks<'a>(session: &Session, input: &'a Value) -> Checked<&'a Vec<Value>> {
    check_design(session, input)?;
    let targets = input["targets"].as_array().filter(|a| a.len() <= 32).ok_or(BAD)?;
    if !targets.is_empty() {
        let world = session.world_state().map_err(|e| e.to_string())?;
        for target in targets {
            let name = target["body"].as_str().ok_or(BAD)?;
            if !session.body_visible(name) || world.bodies.iter().filter(|b| b.name == name).count() != 1 {
                return Err(STALE.into());
            }
        }
    }
    Ok(targets)
}

// A draft is replayed from the stamped design on every turn. There is no second
// live document or global draft handle to leak across a cancellation or file change.
// Return only references and numerical facts about picked or newly created bodies.
fn observations(source: &Session, copy: &Session, targets: &[Value], replies: &[Value], options: &Value)
    -> Checked<Value>
{
    let share = options["geometry"].as_bool().ok_or(BAD)?;
    let mut data = json!({"step_count":replies.len(), "sketch_open":copy.active_sketch.is_some()});
    let mut sketches = Vec::new();
    let mut refs = Vec::new();
    let initial = source.world_state().map_err(|e| e.to_string())?;
    let world = copy.world_state().map_err(|e| e.to_string())?;
    let present = |name: &str| world.bodies.iter().any(|b| b.name == name) && copy.body_visible(name);
    for (i, reply) in replies.iter().enumerate() {
        let n = i + 1;
        if reply["sketch"].is_number() {
            sketches.push(format!("@step.{n}.sketch"));
        }
        let Some(made) = reply["created_bodies"].as_array() else { continue; };
        for (j, body) in made.iter().enumerate() {
            let Some(name) = body.as_str() else { continue; };
            if present(name) && !initial.bodies.iter().any(|b| b.name == name) {
                refs.push((format!("@step.{n}.created_bodies.{j}"), name));
            }
        }
    }
    for (i, target) in targets.iter().enumerate() {
        let name = target["body"].as_str().ok_or(BAD)?;
        if present(name) { refs.push((format!("@{}.body",i+1), name)); }
    }
    // A query is evaluated on the current scratch geometry, never on the corresponding
    // old body in the live model. No free-form name is accepted from the provider.
    if let Some(query) = options.get("query") {
        if !share { return Err(BAD.into()); }
        let key = query["ref"].as_str().ok_or(BAD)?;
        let kind = query["kind"].as_str().ok_or(BAD)?;
        let offset = query["offset"].as_u64().filter(|n| *n <= 1_000_000).ok_or(BAD)?;
        let (_,name) = refs.iter().find(|(id,_)| id == key).ok_or(BAD)?;
        return cad_tools::geometry(copy,name,kind,offset as usize);
    }
    let mut bodies = Vec::new();
    for (i,(id, name)) in refs.iter().take(64).enumerate() {
        if progress::cancelled() { return Err("CAD check stopped.".into()); }
        let mut item = json!({"ref":id});
        if share && i < 6 && copy.active_sketch.is_none() {
            if let Ok(numbers) = cad_tools::geometry(copy,name,"measure",0) {
                item["measurement"] = numbers;
            }
        }
        bodies.push(item);
    }
    data["bodies"] = json!(bodies);
    data["sketch_refs"] = json!(sketches);
    Ok(data)
}

fn evaluate(source: &Session, input: &Value, stage: Option<&Value>) -> Checked<(Session,Value)> {
    exact(input, &["uid", "revision", "targets", "steps"])?;
    let targets = picks(source, input)?;
    let steps = input["steps"].as_array().filter(|a| (1..=cad_tools::LIMIT).contains(&a.len())).ok_or(BAD)?;
    if input.to_string().len() > 262144 { return Err(BAD.into()); }
    let mut copy = source.scratch();
    let original_check = source.command_check();
    copy.set_command_check(Some(Arc::new(move |id, params, session| {
        if let Some(prior) = &original_check { prior(id,params,session)?; }
        if matches!(id, "inspect.measure" | "model.faces" | "model.edges") { return Ok(()); }
        cad_tools::guard(id,params)
    })));
    let mut replies = Vec::new();
    let mut affected = std::collections::BTreeSet::new();
    let mut removed = std::collections::BTreeSet::new();
    let before = source.world_state().map_err(|e| e.to_string())?.bodies.len();
    for (i, step) in steps.iter().enumerate() {
        if progress::cancelled() { return Err("CAD check stopped.".into()); }
        let ordinal = i+1;
        let (id, args) = match step["op"].as_str() {
            Some("cad") => cad_tools::plan_step(step, targets, &replies),
            Some("bore") => cad_tools::bore(&copy, step, targets),
            _ => command(step, targets),
        }.map_err(|e| format!("Step {ordinal}: {e}"))?;
        let reply = copy.execute(id,&args).map_err(|e| format!("Step {ordinal} ({id}): {e}"))?;
        if reply["errors"].as_u64().unwrap_or(0) != 0 || reply["rolled_back"] == true {
            return Err(format!("Step {ordinal} ({id}) could not be evaluated."));
        }
        if copy.active_sketch.is_none() && copy.model.results.iter().any(|r| r.error.is_some()
            && !source.model.result(r.id).is_some_and(|before| before.error.is_some())) {
            return Err(format!("Step {ordinal} ({id}) could not regenerate the design."));
        }
        for key in ["changed_bodies", "created_bodies", "removed_bodies"] {
            for v in reply[key].as_array().into_iter().flatten().filter_map(Value::as_str) {
                if key == "removed_bodies" { removed.insert(v.to_owned()); }
                else { affected.insert(v.to_owned()); }
            }
        }
        // A long plan has one undo point. Keep the open sketch's own history
        // until sketch.finish has grouped it, then drop intermediate snapshots.
        if copy.active_sketch.is_none() { copy.undo.truncate(1); }
        replies.push(reply);
    }
    if copy.active_sketch.is_some() {
        if let Some(options) = stage {
            let facts = observations(source,&copy,targets,&replies,options)?;
            return Ok((copy, json!({"steps":steps.len(),"before":before,"after":before,"draft":facts})));
        }
        return Err("End the sketch with sketch.finish.".into());
    }
    if Arc::ptr_eq(&source.doc, &copy.doc) || copy.undo.is_empty() {
        return Err("The proposal made no undoable design change.".into());
    }
    let after = copy.world_state().map_err(|e| e.to_string())?.bodies.len();
    // Open/finish sketch can regroup native undo entries. Always restore the original
    // document (including visibility and pending moves), independent of intermediate history.
    copy.undo.clear();
    copy.undo.push(solidcraft_engine::Snapshot {
        label: LABEL.into(), doc:source.doc.clone(), active_sketch:source.active_sketch,
        pending_moves:source.pending_moves.clone(), visibility:source.visibility.clone(),
    });
    copy.redo.clear();
    copy.unprime();
    let mut summary = json!({"steps":steps.len(),"before":before,"after":after,
        "affected":affected.iter().take(12).collect::<Vec<_>>(),"removed":removed.iter().take(12).collect::<Vec<_>>(),
        "removed_count":removed.len()});
    if let Some(options) = stage {
        summary["draft"] = observations(source,&copy,targets,&replies,options)?;
    }
    Ok((copy, summary))
}

// Capture only the session's copy-on-write state under the live bridge lock.
// Replay, exact measurements, booleans and tessellation all happen after release.
fn capture(plan: &Value) -> Checked<Session> {
    with(|b| {
        check_design(&b.session,plan)?;
        Ok(b.session.scratch())
    })
}

struct Prepared {
    ticket: u64,
    uid: u64,
    revision: u64,
    session: Session,
    summary: Value,
}

static READY: Mutex<Option<Prepared>> = Mutex::new(None);
static RUNNING: Mutex<Option<(u64,Arc<Progress>)>> = Mutex::new(None);
static CANCELLED_THROUGH: AtomicU64 = AtomicU64::new(0);

fn commit(b: &mut Bridge, prepared: Prepared) -> Checked<Value> {
    let live = &mut b.session;
    if live.uid != prepared.uid || live.revision != prepared.revision || live.active_sketch.is_some()
        || !prepared.session.undo.first().is_some_and(|u| Arc::ptr_eq(&u.doc,&live.doc)) {
        return Err(STALE.into());
    }
    live.accept_computed(prepared.session);
    Ok(prepared.summary)
}

fn prepare(ticket: u64, plan: &Value) -> Checked<Prepared> {
    let source = capture(plan)?;
    let (session,summary) = evaluate(&source,plan,None)?;
    Ok(Prepared {ticket,uid:source.uid,revision:source.revision,session,summary})
}

pub(crate) fn run(cmd: &str, input: &Value) -> Checked<Value> {
    match cmd {
        "assistant.catalog" => Ok(cad_tools::catalog()),
        "assistant.geometry" => {
            let source = capture(input)?;
            let selected = picks(&source, input)?;
            let index = input["target"].as_u64().and_then(|n| n.checked_sub(1)).ok_or(BAD)?;
            let name = selected.get(index as usize).and_then(|t| t["body"].as_str()).ok_or(BAD)?;
            let kind = input["kind"].as_str().ok_or(BAD)?;
            let offset = input["offset"].as_u64().filter(|n| *n <= 1_000_000).ok_or(BAD)?;
            cad_tools::geometry(&source,name,kind,offset as usize)
        }
        "assistant.stage" => {
            let plan = &input["plan"];
            let source = capture(plan)?;
            let (_,summary) = evaluate(&source,plan,Some(input))?;
            if input.get("query").is_some() { Ok(summary["draft"].clone()) } else { Ok(summary) }
        }
        "assistant.undo" => with(|b| {
            exact(input, &["uid","revision"])?;
            check_design(&b.session,input)?;
            if !b.session.undo.last().is_some_and(|step| step.label == LABEL) {
                return Err(STALE.into());
            }
            b.session.execute("edit.undo",&json!({})).map_err(|e| e.to_string())
        }),
        "assistant.check" => Ok(evaluate(&capture(input)?,input,None)?.1),
        // Desktop bridge tests and direct command clients use the same stamp check.
        "assistant.apply" => {
            let result = prepare(0,input)?;
            with(|b| commit(b,result))
        }
        // Only Android's explicitly approved operation can have a prepared ticket.
        "assistant.commit" => {
            exact(input,&["ticket"])?;
            let ticket = input["ticket"].as_u64().ok_or(BAD)?;
            let prepared = {
                let mut slot = READY.lock().unwrap_or_else(|e| e.into_inner());
                if !slot.as_ref().is_some_and(|p| p.ticket==ticket) { return Err(STALE.into()); }
                slot.take().ok_or(STALE)?
            };
            if ticket <= CANCELLED_THROUGH.load(Ordering::Acquire) { return Err(STALE.into()); }
            with(|b| commit(b,prepared))
        }
        _ => Err(BAD.into())
    }
}

pub fn preview(payload: &str) -> Checked<Vec<u8>> {
    let input:Value = serde_json::from_str(payload).map_err(|_| BAD)?;
    let source = capture(&input)?;
    let mut staged = Bridge { session: evaluate(&source, &input,None)?.0, pick: Vec::new() };
    Ok(scene_of(&mut staged))
}

/// Cancel the job's own progress token. Never interrupt the live document or a
/// recovery write. The watermark closes the race with a worker just starting up.
pub fn cancel(ticket: u64) {
    CANCELLED_THROUGH.fetch_max(ticket, Ordering::AcqRel);
    if let Some((id,token)) = RUNNING.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
        if *id==ticket { token.cancel(); }
    }
    let mut slot = READY.lock().unwrap_or_else(|e| e.into_inner());
    if slot.as_ref().is_some_and(|p| p.ticket==ticket) { *slot=None; }
}

struct Running(u64);
impl Drop for Running {
    fn drop(&mut self) {
        let mut slot = RUNNING.lock().unwrap_or_else(|e| e.into_inner());
        if slot.as_ref().is_some_and(|(id,_)| *id==self.0) { *slot=None; }
    }
}

fn watched<T>(ticket: u64, work: impl FnOnce()->Checked<T>) -> Checked<T> {
    let token = Arc::new(Progress::default());
    {
        let mut slot = RUNNING.lock().unwrap_or_else(|e| e.into_inner());
        if slot.is_some() || ticket <= CANCELLED_THROUGH.load(Ordering::Acquire) {
            return Err("CAD worker busy or stopped.".into());
        }
        *slot=Some((ticket,token.clone()));
    }
    let _active = Running(ticket);
    let result = progress::watch(token.clone(),work);
    if token.is_cancelled() { return Err("CAD check stopped.".into()); }
    result
}

pub fn work(ticket:u64, cmd:&str, payload:&str) -> Checked<Vec<u8>> {
    watched(ticket,|| {
        if cmd=="assistant.preview" { return preview(payload); }
        let plan:Value=serde_json::from_str(payload).map_err(|_|BAD)?;
        let result = match cmd {
            // Only the local worker constructs this outer envelope. It is not
            // registered with execute(), the tool catalog or the stage schema.
            "assistant.checkpoint" => {
                exact(&plan, &["stage","destination"])?;
                let stage = &plan["stage"];
                exact(stage, &["plan","geometry"])?;
                let dest = plan["destination"].as_str().ok_or(BAD)?;
                let input = &stage["plan"];
                let source = capture(input)?;
                let (mut checked,mut result) = evaluate(&source,input,Some(stage))?;
                if progress::cancelled() { return Err("CAD check stopped.".into()); }
                // Save the already checked scratch model without redoing expensive
                // operations. Never mark the working document saved. Only the host
                // can supply the private staging path. An open sketch stays in RAM.
                if checked.active_sketch.is_none() {
                    checked.set_command_check(source.command_check());
                    let saved = std::panic::catch_unwind(std::panic::AssertUnwindSafe(||
                        checked.execute("file.save_as",&json!({"path":dest,"overwrite":true})).is_ok()
                    )).unwrap_or(false);
                    result["copy_saved"] = json!(saved);
                }
                result
            }
            "assistant.prepare" => {
                let ready=prepare(ticket,&plan)?;
                let mut slot=READY.lock().unwrap_or_else(|e|e.into_inner());
                if ticket <= CANCELLED_THROUGH.load(Ordering::Acquire) { return Err(STALE.into()); }
                *slot=Some(ready);
                json!({"ticket":ticket})
            }
            "assistant.check" | "assistant.stage" | "assistant.geometry" => run(cmd,&plan)?,
            _ => return Err(BAD.into()),
        };
        Ok(json!({"ok":true,"result":result}).to_string().into_bytes())
    })
}
