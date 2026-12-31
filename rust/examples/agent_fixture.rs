//! Offline integration test peer for the JVM assistant suite. Not linked into the app.
//! Only the harness can apply, undo, measure or save the synthetic test model.
use std::io::{self,BufRead,Write};
use serde_json::{Value,json};

fn handle(message: Value) -> Value {
    let args = &message["data"];
    let cmd = message["cmd"].as_str().unwrap();
    let result = match cmd {
        "state" => cadbridge::status(),
        "preview" => {
            let bytes = cadbridge::assistant::preview(&args.to_string()).unwrap();
            return json!({"size":bytes.len()});
        }
        "probe" => {
            let _ = cadbridge::scene();
            let y = args["y"].as_f64().unwrap();
            cadbridge::pick([0.0,y,80.0],[0.0,0.0,-1.0],0.01,0.0)
        }
        "demo" => {
            let path = std::env::var_os("GLUFORM_GUITAR_OUTPUT").unwrap();
            let path = std::path::PathBuf::from(path);
            let save: Value = serde_json::from_str(&cadbridge::execute("file.save_as",&json!({"path":path}).to_string())).unwrap();
            assert_eq!(save["ok"],true,"{save}");
            cadbridge::reset();
            cadbridge::execute("doc.open",&json!({"path":path}).to_string())
        }
        "assistant.catalog" | "assistant.check" | "assistant.stage" | "assistant.geometry"
        | "assistant.apply" | "assistant.undo" | "edit.redo" | "inspect.measure" =>
            cadbridge::execute(cmd,&args.to_string()),
        _ => panic!("unexpected test command")
    };
    serde_json::from_str(&result).unwrap()
}

fn main() {
    cadbridge::reset();
    for line in io::stdin().lock().lines() {
        let input: Value = serde_json::from_str(&line.unwrap()).unwrap();
        println!("RESULT {}",handle(input));
        io::stdout().flush().unwrap();
    }
}
