//! Exercises the public JNI command path, including the live session after an error.
use cadbridge::{execute, reset, with};
use serde_json::{Value, json};
use std::path::{Path, PathBuf};
use std::fs;

// All tests in this binary exercise the same live bridge and history.
static LIVE: std::sync::Mutex<()> = std::sync::Mutex::new(());

fn run(cmd: &str, args: Value) -> Value {
    serde_json::from_str(&execute(cmd, &args.to_string())).unwrap()
}
fn ok(cmd: &str, args: Value) -> Value {
    let v = run(cmd, args);
    assert_eq!(v["ok"], true, "{cmd}: {v}");
    v["result"].clone()
}
fn fixture(dir: &Path, stem: &str) -> PathBuf { dir.join(format!("{stem}.f3d")) }
fn bounds() -> Vec<(String, [f64;3], [f64;3])> {
    with(|b| {
        b.session.world_state().unwrap().bodies.iter().map(|body| {
            let mut lo = [f64::INFINITY;3];
            let mut hi = [f64::NEG_INFINITY;3];
            let mesh = body.mesh();
            assert!(!mesh.triangles.is_empty());
            for p in &mesh.positions {
                for (i,v) in [p.x,p.y,p.z].into_iter().enumerate() {
                    assert!(v.is_finite());
                    lo[i] = lo[i].min(v); hi[i] = hi[i].max(v);
                }
            }
            (body.name.clone(), lo, hi)
        }).collect()
    })
}
fn sizes() -> Vec<[f64;3]> {
    bounds().into_iter().map(|(_,lo,hi)| std::array::from_fn(|i| hi[i]-lo[i])).collect()
}
fn no_leaks(dir: &Path) {
    for entry in fs::read_dir(dir).unwrap() {
        let path = entry.unwrap().path();
        assert!(!path.is_dir() && path.extension().and_then(|s| s.to_str()) != Some("step"), "staging leak: {path:?}");
    }
}
#[test]
fn archive_to_editable_solid_and_saved_design() {
    let _guard = LIVE.lock().unwrap_or_else(|e| e.into_inner());
    // The CI workflow materializes four fixed, checksum-verified public test archives.
    let fixtures = PathBuf::from(std::env::var_os("GLUFORM_F3D_FIXTURES").expect("point GLUFORM_F3D_FIXTURES at the test fixtures"));
    let work = tempfile::tempdir().unwrap();
    let dir = work.path();
    let part = dir.join("test part.F3D");
    let bytes = fs::read(fixture(&fixtures,"generated_unit_cube")).unwrap();
    fs::write(&part,&bytes).unwrap();
    reset();
    let imported=ok("doc.open",json!({"path":part}));
    println!("Fusion cube open: {imported}");
    assert_eq!(imported["fusion_import"],true);
    assert_eq!(imported["component_name"], "Fusion");
    let initial=sizes();
    assert_eq!(initial.len(),1);
    assert!(initial[0].iter().all(|v|(v-10.0).abs()<0.001), "expected 10 mm cube, got {initial:?}");
    no_leaks(dir);
    for (name,bad) in [
        ("truncated.f3d",bytes[..33].to_vec()),
        ("metadata.f3d",fs::read(fixture(&fixtures,"container_metadata_only")).unwrap()),
        ("garbage.f3d",b"bad".to_vec()),
        ("unavailable.f3z",bytes.clone())
    ] {
        let path=dir.join(name);
        fs::write(&path,bad).unwrap();
        for cmd in ["doc.open","file.insert_step"] {
            assert_eq!(run(cmd,json!({"path":path}))["ok"],false,"{cmd} accepted {name}");
            assert_eq!(sizes(),initial,"failed {cmd} touched previous document");
        }
        no_leaks(dir);
    }
    assert_eq!(run("file.save_as",json!({"path":part,"overwrite":true}))["ok"],false);
    assert_eq!(fs::read(&part).unwrap(),bytes);
    let (body,lo,hi)=bounds().remove(0);
    let face=[(lo[0]+hi[0])/2.0,(lo[1]+hi[1])/2.0,hi[2]];
    // Press/pull on a real face distinguishes editable solids from a preview mesh.
    ok("solid.press_pull",json!({"body":body,"face":face,"distance":2.0}));
    let edited=sizes();
    assert_eq!(edited.len(),1);
    assert!((edited[0][2]-12.).abs()<0.001,"expected 12 mm after direct edit: {edited:?}");
    let save=dir.join("edited.sc");
    ok("file.save_as",json!({"path":save,"overwrite":true}));
    assert_eq!(fs::read(&part).unwrap(),bytes);
    fs::rename(&part,dir.join("hidden.source")).unwrap();
    reset();
    ok("doc.open",json!({"path":save}));
    assert_eq!(sizes(),edited);
    println!("PASS: 10 mm cube -> 12 mm edited solid -> reopen independent .sc");
    fs::write(&part,&bytes).unwrap();
    ok("file.insert_step",json!({"path":part}));
    assert_eq!(sizes().len(),2);
    no_leaks(dir);
    assert_eq!(fs::read(&part).unwrap(),bytes);
    println!("PASS: insert, invalid archives, source protection, temporary cleanup");
}
#[test]
fn read_real_fusion_solids() {
    let _guard = LIVE.lock().unwrap_or_else(|e| e.into_inner());
    let fixtures = PathBuf::from(std::env::var_os("GLUFORM_F3D_FIXTURES").unwrap());
    let work=tempfile::tempdir().unwrap();
    for stem in ["joint_revolute_angle_offset_limits","extrude_two_sided_signs"] {
        let path=fixture(work.path(),stem);
        fs::copy(fixture(&fixtures,stem),&path).unwrap();
        reset();
        let result=run("doc.open",json!({"path":path}));
        println!("{stem} -> {result}, bounds (mm): {:?}",sizes());
        assert_eq!(result["ok"],true);
        assert!(!sizes().is_empty());
        let actual = sizes();
        if stem=="joint_revolute_angle_offset_limits" {
            assert_eq!(actual.len(),2);
            for expected in [[10.0,10.0,10.0],[40.0,30.0,10.0]] {
                assert!(actual.iter().any(|size| (0..3).all(|i| (size[i]-expected[i]).abs()<0.001)));
            }
        } else {
            assert_eq!(actual.len(),7);
            let mut heights: Vec<_> = actual.iter().map(|s| s[2]).collect();
            heights.sort_by(f64::total_cmp);
            for (height,expected) in heights.iter().zip([15.,15.,15.,15.,20.,25.,25.]) {
                assert!((*height-expected).abs()<0.001);
            }
        }
        no_leaks(work.path());
    }
}

fn stamp() -> Value {
    let status: Value = serde_json::from_str(&cadbridge::status()).unwrap();
    json!({"uid":status["uid"], "revision":status["revision"]})
}

#[test]
fn assistant_preview_and_one_undo_per_message() {
    let _guard = LIVE.lock().unwrap_or_else(|e| e.into_inner());
    reset();
    let baseline = stamp();
    let mut plan = baseline.clone();
    plan["targets"] = json!([]);
    plan["steps"] = json!([
        {"op":"box","length":10,"width":10,"height":10,"x":0,"y":0,"z":0},
        {"op":"box","length":4,"width":8,"height":6,"x":30,"y":0,"z":0}
    ]);
    let bytes = cadbridge::assistant::preview(&plan.to_string()).unwrap();
    assert_eq!(u32::from_le_bytes(bytes[4..8].try_into().unwrap()), 2);
    assert_eq!(baseline, stamp());
    assert!(sizes().is_empty());
    for bad in [json!({"op":"doc.open","path":"fake.sc"}), json!({"op":"sphere","diameter":-1,"x":0,"y":0,"z":0})] {
        let mut invalid = plan.clone();
        invalid["steps"][1] = bad;
        assert_eq!(run("assistant.apply", invalid)["ok"], false);
        assert_eq!(baseline, stamp());
        assert!(sizes().is_empty());
    }
    ok("assistant.apply", plan.clone());
    assert_eq!(sizes().len(), 2);
    assert_eq!(with(|b| b.session.undo.len()), 1);
    assert_eq!(run("assistant.apply", plan.clone())["ok"], false);
    assert_eq!(run("assistant.undo", baseline)["ok"], false);
    assert_eq!(sizes().len(), 2);
    ok("assistant.undo", stamp());
    assert!(sizes().is_empty());
    ok("edit.redo", json!({}));
    assert_eq!(sizes().len(), 2);
    reset();
    plan["revision"] = stamp()["revision"].clone();
    assert_eq!(run("assistant.apply", plan)["ok"], false, "stale document identity");
    assert!(sizes().is_empty());
}

#[test]
fn assistant_pick_and_pull_imported_face() {
    let _guard = LIVE.lock().unwrap_or_else(|e| e.into_inner());
    let fixtures = PathBuf::from(std::env::var_os("GLUFORM_F3D_FIXTURES").unwrap());
    let work = tempfile::tempdir().unwrap();
    let original = fs::read(fixture(&fixtures, "generated_unit_cube")).unwrap();
    let part = fixture(work.path(), "cube");
    fs::write(&part, &original).unwrap();
    reset();
    ok("doc.open", json!({"path":part}));
    let baseline = stamp();
    let depth = with(|b| b.session.undo.len());
    let (body, lo, hi) = bounds().remove(0);
    let origin = [(lo[0]+hi[0])/2.0, (lo[1]+hi[1])/2.0, hi[2]+10.0];
    let ray = || -> Value {
        let hit = cadbridge::pick(origin, [0.0, 0.0, -1.0], 0.01, 0.0);
        serde_json::from_str::<Value>(&hit).unwrap()["face"].clone()
    };
    let _ = cadbridge::scene();
    let face = ray();
    assert_eq!(face["body"], body);
    let mut plan = baseline.clone();
    plan["targets"] = json!([{"kind":"face","body":body,"point":face["point"]}]);
    plan["steps"] = json!([{"op":"pull_face","target":1,"distance":2}]);
    let preview = cadbridge::assistant::preview(&plan.to_string()).unwrap();
    assert!(preview.len() > 12);
    assert_eq!(ray(), face, "preview replaced the live picking mesh");
    assert_eq!(stamp(), baseline);
    assert!((sizes()[0][2] - 10.0).abs() < 0.001);
    // The first step can run. The second references a point far away from the selected solid.
    let mut failed = plan.clone();
    failed["targets"][0]["point"] = json!([90000,90000,90000]);
    failed["steps"] = json!([
        {"op":"box","length":1,"width":2,"height":3,"x":30,"y":0,"z":0},
        {"op":"pull_face","target":1,"distance":2}
    ]);
    assert_eq!(run("assistant.apply", failed)["ok"], false);
    assert_eq!(stamp(), baseline);
    assert_eq!(sizes().len(), 1);
    assert_eq!(with(|b| b.session.undo.len()), depth);
    ok("assistant.apply", plan);
    assert!((sizes()[0][2] - 12.0).abs() < 0.001);
    ok("assistant.undo", stamp());
    assert!((sizes()[0][2] - 10.0).abs() < 0.001);
    assert_eq!(fs::read(&part).unwrap(), original);
}

fn plan(steps: Value, targets: Value) -> Value {
    let mut request = stamp();
    request["targets"] = targets;
    request["steps"] = steps;
    request
}

fn volume() -> f64 {
    ok("inspect.measure",json!({}))["total"]["volume_mm3"].as_f64().unwrap()
}

#[test]
fn assistant_bores_selected_cylinder_and_undo_restores_material() {
    let _guard = LIVE.lock().unwrap_or_else(|e| e.into_inner());
    reset();
    ok("solid.cylinder",json!({"diameter":5,"height":10,"base":[0,0,0],"axis":"Z","operation":"new"}));
    let name = bounds().remove(0).0;
    let targets = json!([{"kind":"body","body":name}]);
    let original = volume();
    for kind in ["faces","edges","measure"] {
        let mut query = stamp();
        query["targets"] = targets.clone();
        query["kind"] = json!(kind);
        query["offset"] = json!(0);
        query["target"] = json!(1);
        let data = ok("assistant.geometry",query);
        assert!(!data.to_string().contains(&name));
        if kind=="measure" { assert!(data["volume_mm3"].is_number()); }
        else { assert!(data["items"].as_array().is_some_and(|arr| !arr.is_empty())); }
    }
    let bore = plan(json!([{"op":"bore","axis":"Z","diameter":3,"target":1}]), targets.clone());
    let prior = stamp();
    ok("assistant.check",bore.clone());
    assert!(cadbridge::assistant::preview(&bore.to_string()).unwrap().len()>12);
    assert_eq!(stamp(),prior);
    assert_eq!(volume(),original);
    ok("assistant.apply",bore);
    assert_eq!(sizes().len(),1);
    let ring=volume();
    let expected = 40.0*std::f64::consts::PI;
    assert!((ring - expected).abs() < 0.15, "expected hollow cylinder, got {ring}");
    let _ = cadbridge::scene();
    let hits = |x| -> Value { serde_json::from_str(&cadbridge::pick([x,0.0,15.0],[0.0,0.0,-1.0],0.01,0.0)).unwrap() };
    assert!(hits(0.0)["face"].is_null());
    assert!(hits(2.0)["face"].is_object());
    ok("assistant.undo",stamp());
    assert!((volume()-original).abs()<0.001);
    let hole = plan(json!([{"op":"cad","command":"solid.hole","params":{"targets":["@1.body"],"position":[0,0,10],"diameter":3}}]),targets);
    ok("assistant.apply",hole);
    assert!((volume()-ring).abs()<0.001);
    println!("Verified 5 x 10 mm cylinder, axial 3 mm hole, open ray, wall, undo and native hole. Volume = {ring} mm3");
}

#[test]
fn assistant_multi_step_sketch_and_boolean() {
    let _guard = LIVE.lock().unwrap_or_else(|e| e.into_inner());
    reset();
    let turns = plan(json!([
        {"op":"cad","command":"sketch.create","params":{"plane":"XY"}},
        {"op":"cad","command":"sketch.rectangle.two_point","params":{"p0":[-10,-10],"p1":[10,10]}},
        {"op":"cad","command":"sketch.finish","params":{}},
        {"op":"cad","command":"solid.extrude","params":{"sketch":"@step.1.sketch","distance":8,"operation":"new"}},
        {"op":"cad","command":"solid.cylinder","params":{"diameter":4,"height":12,"base":[0,0,-2],"operation":"new"}},
        {"op":"cad","command":"solid.combine","params":{"target":"@step.4.created_bodies.0","tools":["@step.5.created_bodies.0"],"operation":"cut"}}
    ]),json!([]));
    let summary = ok("assistant.check",turns.clone());
    assert_eq!(summary["after"],1);
    assert!(sizes().is_empty());
    ok("assistant.apply",turns);
    assert_eq!(sizes().len(),1);
    assert!((volume()-(3200.-32.*std::f64::consts::PI)).abs()<0.15);
    assert_eq!(with(|b| b.session.undo.len()),1);
    ok("assistant.undo",stamp());
    assert!(sizes().is_empty());
    assert!(with(|b| b.session.active_sketch.is_none()));
}

#[test]
fn assistant_catalog_and_rejections() {
    let _guard = LIVE.lock().unwrap_or_else(|e| e.into_inner());
    reset();
    let listing=ok("assistant.catalog",json!({}));
    let ids=listing["ids"].as_array().unwrap();
    println!("Available assistant CAD commands = {}", ids.len());
    assert!(ids.len()>220);
    for id in ["solid.hole","solid.combine","solid.pattern.rectangular","solid.thread","solid.shell","sketch.finish","sketch.create","solid.move","surface.patch","sheet.flange","joint.create","parameters.add"] {
        assert!(ids.contains(&json!(id)), "missing {id}");
    }
    let prior=stamp();
    for (cmd,args) in [
        ("doc.open",json!({"path":"model.sc"})), ("file.export",json!({})),("assistant.apply",json!({})),
        ("engine.commands",json!({})), ("edit.undo",json!({})), ("script.run",json!({})),
        ("timeline.redefine",json!({"feature":1,"command":"file.insert_step","params":{}})),
        ("solid.box",json!({"length":2,"height":2,"width":2,"name":"@step.2.name"})),
        ("solid.move",json!({"bodies":["@5.body"],"translate":[1,0,0]})),
        ("sketch.create",json!({"plane":"XY"}))
    ] {
        let trial=plan(json!([
            {"op":"sphere","diameter":3,"x":0,"y":0,"z":0},
            {"op":"cad","command":cmd,"params":args}
        ]),json!([]));
        for c in ["assistant.check","assistant.apply"] {
            assert_eq!(run(c,trial.clone())["ok"],false,"unsafe or incomplete proposal: {cmd}");
            assert!(sizes().is_empty());
            assert_eq!(stamp(),prior);
        }
    }
}

#[test]
fn agent_draft_is_private_replayable_and_cannot_commit_open_sketches() {
    let _guard = LIVE.lock().unwrap_or_else(|e| e.into_inner());
    reset();
    let prior = stamp();
    let open = plan(json!([{"op":"cad","command":"sketch.create","params":{"plane":"XY"}}]),json!([]));
    let trial = ok("assistant.stage",json!({"plan":open,"geometry":false}));
    assert_eq!(trial["draft"]["sketch_open"],true);
    assert_eq!(run("assistant.apply",open)["ok"],false);
    assert_eq!(stamp(),prior);
    let initial = plan(json!([{"op":"box","length":3,"width":4,"height":5,"x":0,"y":0,"z":0}]),json!([]));
    let a = ok("assistant.stage",json!({"plan":initial,"geometry":false}));
    assert_eq!(a["draft"]["bodies"][0]["ref"],"@step.1.created_bodies.0");
    assert!(a["draft"]["bodies"][0].get("measurement").is_none());
    let mut query=json!({"plan":initial,"geometry":false,"query":{"kind":"measure","offset":0,"ref":"@step.1.created_bodies.0"}});
    assert_eq!(run("assistant.stage",query.clone())["ok"],false);
    query["geometry"]=json!(true);
    let size=ok("assistant.stage",query.clone());
    assert!((size["volume_mm3"].as_f64().unwrap()-60.0).abs() < 0.001);
    query["query"]["ref"]=json!("Body1");
    assert_eq!(run("assistant.stage",query.clone())["ok"],false);
    let mut forbidden=initial.clone();
    forbidden["steps"].as_array_mut().unwrap().push(json!({"op":"cad","command":"doc.open","params":{}}));
    assert_eq!(run("assistant.stage",json!({"plan":forbidden,"geometry":true}))["ok"],false);
    assert_eq!(stamp(),prior);
    assert!(sizes().is_empty());
    assert!(with(|b| b.session.undo.is_empty()));
    ok("assistant.apply",initial.clone());
    assert_eq!(run("assistant.stage",json!({"plan":initial,"geometry":true}))["ok"],false);
    assert_eq!(sizes().len(),1);
}

#[test]
fn recovery_writes_and_reopens_while_ai_is_blocked_and_draft_cancel_is_isolated() {
    use std::sync::{Arc,mpsc};
    use std::time::{Duration, Instant};
    use std::thread;
    let _guard = LIVE.lock().unwrap_or_else(|e| e.into_inner());
    reset();
    ok("solid.box", json!({"length":10,"width":20,"height":3,"operation":"new"}));
    let dir=tempfile::tempdir().unwrap();
    let file=dir.path().join("checkpoint.sc");
    let state=cadbridge::status();
    let req=plan(json!([{"op":"cylinder","diameter":3,"height":10,"x":40,"y":0,"z":0}]),json!([]));
    let (tx,rx)=mpsc::channel();
    // Wait inside the real trial's pre-command hook. A shared live lock would
    // prevent the save from completing until this bounded hold expires.
    with(|b| b.session.set_command_check(Some(Arc::new(move |id,_,_| {
        if id=="solid.cylinder" {
            tx.send(()).unwrap();
            let start=Instant::now();
            while !solidcraft_engine::doc::progress::cancelled() {
                if start.elapsed() > Duration::from_secs(15) { return Err("test deadline".into()); }
                thread::sleep(Duration::from_millis(3));
            }
            return Err("cancelled".into());
        }
        Ok(())
    }))));
    let payload=json!({"plan":req,"geometry":true}).to_string();
    let job=thread::spawn(move ||cadbridge::assistant::work(10,"assistant.stage",&payload));
    rx.recv_timeout(Duration::from_secs(8)).unwrap();
    let began=Instant::now();
    assert!(cadbridge::recovery_copy(file.to_str().unwrap()));
    assert_eq!(cadbridge::status(),state,"recovery changed live flags, revision or path");
    let mut reader=solidcraft_engine::Session::new(solidcraft_engine::doc::Document::default());
    reader.execute("doc.open",&json!({"path":file})).unwrap();
    let restored=reader.execute("inspect.measure",&json!({})).unwrap();
    assert!((restored["total"]["volume_mm3"].as_f64().unwrap()-600.0).abs()<0.001);
    assert!(!job.is_finished(),"recovery waited for the blocked trial");
    println!("Recovery saved and reopened while AI trial held, elapsed_ms={}",began.elapsed().as_millis());
    cadbridge::assistant::cancel(10);
    assert!(job.join().unwrap().is_err());
    with(|b|b.session.set_command_check(None));
    assert_eq!(cadbridge::status(),state);
    assert_eq!(sizes().len(),1);

    // A cancelled or stale approval cannot replace newer work. The next job can still run.
    cadbridge::assistant::work(11,"assistant.prepare",&req.to_string()).unwrap();
    cadbridge::assistant::cancel(11);
    assert_eq!(run("assistant.commit",json!({"ticket":11}))["ok"],false);
    cadbridge::assistant::work(12,"assistant.prepare",&req.to_string()).unwrap();
    assert_eq!(sizes().len(),1);
    ok("solid.box",json!({"length":4,"width":4,"height":4,"center":[100,0,0],"operation":"new"}));
    assert_eq!(run("assistant.commit",json!({"ticket":12}))["ok"],false);
    assert_eq!(sizes().len(),2);
    let mut fresh=req.clone();
    fresh["revision"]=stamp()["revision"].clone();
    let preview=cadbridge::assistant::work(13,"assistant.preview",&fresh.to_string()).unwrap();
    assert_eq!(u32::from_le_bytes(preview[4..8].try_into().unwrap()),3);
    cadbridge::assistant::work(14,"assistant.prepare",&fresh.to_string()).unwrap();
    assert_eq!(run("assistant.commit",json!({"ticket":13}))["ok"],false);
    ok("assistant.commit",json!({"ticket":14}));
    assert_eq!(sizes().len(),3);
    assert_eq!(run("assistant.commit",json!({"ticket":14}))["ok"],false);
    ok("assistant.undo",stamp());
    assert_eq!(sizes().len(),2);
}

#[test]
fn checked_draft_reopens_offline_without_applying_or_changing_autosave() {
    let _guard = LIVE.lock().unwrap_or_else(|e| e.into_inner());
    let dir = tempfile::tempdir().unwrap();
    cadbridge::reset();
    ok("solid.box",json!({"length":10,"width":10,"height":6,"operation":"new"}));
    let live = cadbridge::status();
    let path = dir.path().join("draft.sc");
    let payload = plan(json!([{"op":"box","length":3,"width":4,"height":5,"x":40,"y":0,"z":0}]),json!([]));
    let input = json!({"destination":path,"stage":{"plan":payload,"geometry":true}});
    // No public execute or proposed step may ask for a file write.
    assert_eq!(run("assistant.checkpoint",input.clone())["ok"],false);
    assert!(!path.exists());
    let run_copy = |id, data:&serde_json::Value| -> serde_json::Value {
        let bytes = cadbridge::assistant::work(id,"assistant.checkpoint",&data.to_string()).unwrap();
        serde_json::from_slice(&bytes).unwrap()
    };
    let result = run_copy(100,&input);
    assert_eq!(result["result"]["copy_saved"],true,"{result}");
    assert_eq!(result["result"]["draft"]["step_count"],1);
    assert!(!result["result"]["draft"].to_string().contains("draft.sc"));
    assert_eq!(cadbridge::status(),live);
    assert_eq!(sizes().len(),1);
    let mut other = solidcraft_engine::Session::new(solidcraft_engine::doc::Document::default());
    other.execute("doc.open",&json!({"path":path})).unwrap();
    let m = other.execute("inspect.measure",&json!({})).unwrap();
    assert!((m["total"]["volume_mm3"].as_f64().unwrap()-660.0).abs()<0.001);
    let original = std::fs::read(&path).unwrap();
    let mut invalid = input.clone();
    invalid["stage"]["plan"]["steps"][0]["op"] = json!("file.save_as");
    assert!(cadbridge::assistant::work(101,"assistant.checkpoint",&invalid.to_string()).is_err());
    let mut sketch = input.clone();
    sketch["stage"]["plan"]["steps"]=json!([{"op":"cad","command":"sketch.create","params":{"plane":"XY"}}]);
    let open=run_copy(102,&sketch);
    assert_eq!(open["result"]["draft"]["sketch_open"],true);
    assert!(open["result"]["copy_saved"].is_null());
    assert_eq!(std::fs::read(&path).unwrap(),original);
    assert_eq!(cadbridge::status(),live);
    let mut broken = input.clone();
    broken["destination"]=json!(path.join("missing.sc"));
    let failed=run_copy(103,&broken);
    assert_eq!(failed["result"]["copy_saved"],false);
    assert_eq!(failed["result"]["draft"]["step_count"],1);
    assert_eq!(cadbridge::status(),live);
    ok("assistant.apply",payload);
    assert_eq!(sizes().len(),2);
    ok("assistant.undo",stamp());
    assert_eq!(sizes().len(),1);
}
