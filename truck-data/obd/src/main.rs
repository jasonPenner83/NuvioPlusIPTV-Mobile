//! truck-obd: reads engine data and fault codes from a USB ELM327/STN adapter
//! (OBDLink EX) and publishes them to aa-proxy-rs on the websocket topic "obd".
//!
//! It runs on the aa-proxy-rs Pi. Every cycle it reads every standard OBD-II value the
//! engine computer supports, and every 30 s the check-engine light and the stored,
//! pending and permanent fault codes from all emissions modules. It only reads: it never
//! clears codes or sends anything else to the truck.
//!
//! Usage: truck-obd [--port /dev/ttyUSB0] [--baud 115200] [--api 127.0.0.1:80]
//!                  [--topic obd] [--interval-ms 1000] [--once]

mod elm;
mod pids;

use elm::Elm;
use serde_json::{json, Map, Value};
use std::collections::BTreeMap;
use std::io::{Read, Write};
use std::net::TcpStream;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const VERSION: &str = concat!("truck-obd ", env!("CARGO_PKG_VERSION"));
const DTC_EVERY: Duration = Duration::from_secs(30);
const RAW_EVERY: u32 = 10; // poll PIDs we can't decode only every 10th cycle

struct Args {
    port: Option<String>,
    baud: u32,
    api: String,
    topic: String,
    interval: Duration,
    once: bool,
}

fn parse_args() -> Args {
    let mut a = Args {
        port: None,
        baud: 115200,
        api: "127.0.0.1:80".into(),
        topic: "obd".into(),
        interval: Duration::from_millis(1000),
        once: false,
    };
    let mut it = std::env::args().skip(1);
    while let Some(k) = it.next() {
        match k.as_str() {
            "--port" => a.port = it.next(),
            "--baud" => a.baud = it.next().and_then(|v| v.parse().ok()).unwrap_or(115200),
            "--api" => a.api = it.next().unwrap_or(a.api),
            "--topic" => a.topic = it.next().unwrap_or(a.topic),
            "--interval-ms" => {
                a.interval = Duration::from_millis(it.next().and_then(|v| v.parse().ok()).unwrap_or(1000))
            }
            "--once" => a.once = true,
            "--version" | "-V" => {
                println!("{VERSION}");
                std::process::exit(0);
            }
            _ => {
                eprintln!("usage: truck-obd [--port DEV] [--baud N] [--api HOST:PORT] [--topic T] [--interval-ms N] [--once]");
                std::process::exit(2);
            }
        }
    }
    a
}

fn log(msg: &str) {
    let t = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    eprintln!("[{t}] {msg}");
}

fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

fn find_port() -> Option<String> {
    let mut found: Vec<String> = std::fs::read_dir("/dev")
        .ok()?
        .filter_map(|e| e.ok())
        .map(|e| e.file_name().to_string_lossy().to_string())
        .filter(|n| n.starts_with("ttyUSB") || n.starts_with("ttyACM"))
        .map(|n| format!("/dev/{n}"))
        .collect();
    found.sort();
    found.into_iter().next()
}

/// POST {"topic":..,"payload":"<json>"} to aa-proxy-rs /raw-topic-data.
fn publish(api: &str, topic: &str, payload: &Value) -> std::io::Result<()> {
    let body = json!({ "topic": topic, "payload": payload.to_string() }).to_string();
    let mut s = TcpStream::connect(api)?;
    s.set_read_timeout(Some(Duration::from_secs(2)))?;
    s.set_write_timeout(Some(Duration::from_secs(2)))?;
    let host = api.split(':').next().unwrap_or("localhost");
    write!(
        s,
        "POST /raw-topic-data HTTP/1.1\r\nHost: {host}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    )?;
    let mut resp = [0u8; 64];
    let n = s.read(&mut resp)?;
    let line = String::from_utf8_lossy(&resp[..n]);
    if !line.contains(" 200") {
        return Err(std::io::Error::other(format!("aa-proxy answered: {}", line.lines().next().unwrap_or(""))));
    }
    Ok(())
}

fn round(v: f64) -> f64 {
    if v.abs() >= 100.0 {
        (v * 10.0).round() / 10.0
    } else {
        (v * 100.0).round() / 100.0
    }
}

#[derive(Default)]
struct Dtcs {
    mil: Option<bool>,
    count: Option<u8>,
    stored: Vec<String>,
    pending: Vec<String>,
    permanent: Vec<String>,
    read_ms: u64,
}

impl Dtcs {
    fn to_json(&self) -> Value {
        json!({
            "mil": self.mil,
            "count": self.count,
            "stored": self.stored,
            "pending": self.pending,
            "permanent": self.permanent,
            "read_ms": self.read_ms,
        })
    }
}

/// One connected session with the adapter. Returns when the adapter goes away.
fn session(args: &Args, port: &str) -> std::io::Result<()> {
    let mut elm = Elm::open(port, args.baud)?;
    let info = elm.init()?;
    log(&format!("adapter on {port}: {} {}", info.elm, info.stn));

    let mut supported: Vec<u8> = Vec::new();
    let mut dtcs = Dtcs::default();
    let mut last_dtc: Option<Instant> = None;
    let mut cycle: u32 = 0;
    let mut values: BTreeMap<u8, (f64, Instant)> = BTreeMap::new();
    let mut raw: BTreeMap<u8, String> = BTreeMap::new();
    let mut state = String::new();

    loop {
        let started = Instant::now();
        let adapter_v = elm.battery_voltage();

        if supported.is_empty() {
            match elm.supported_pids() {
                Ok(list) if !list.is_empty() => {
                    log(&format!("engine computer answers; {} PIDs supported", list.len()));
                    supported = list;
                    last_dtc = None;
                }
                Ok(_) | Err(_) => {
                    if state != "no_response" {
                        log("no answer from the truck (ignition off?)");
                        state = "no_response".into();
                    }
                    let payload = json!({
                        "tool": VERSION, "ts_ms": now_ms(), "state": "no_response",
                        "adapter": format!("{} {}", info.elm, info.stn).trim(),
                        "adapter_voltage": adapter_v,
                    });
                    let _ = publish(&args.api, &args.topic, &payload);
                    if args.once {
                        println!("{payload}");
                        return Ok(());
                    }
                    std::thread::sleep(Duration::from_secs(5));
                    continue;
                }
            }
        }

        // Fault codes and the check-engine light, every 30 s.
        if last_dtc.is_none_or(|t| t.elapsed() >= DTC_EVERY) {
            last_dtc = Some(Instant::now());
            if let Ok(d) = elm.query_ecu(0x01, Some(0x01)) {
                if let Some(&a) = d.first() {
                    dtcs.mil = Some(a & 0x80 != 0);
                    dtcs.count = Some(a & 0x7F);
                }
            }
            dtcs.stored = elm.read_dtcs(0x03).unwrap_or_default();
            dtcs.pending = elm.read_dtcs(0x07).unwrap_or_default();
            dtcs.permanent = elm.read_dtcs(0x0A).unwrap_or_default();
            dtcs.read_ms = now_ms();
        }

        // Live values.
        let mut answered = 0;
        for &pid in &supported {
            if pids::is_meta(pid) {
                continue;
            }
            let known = pids::lookup(pid);
            if known.is_none() && cycle % RAW_EVERY != 0 {
                continue;
            }
            match elm.query_ecu(0x01, Some(pid)) {
                Ok(data) => {
                    answered += 1;
                    match known.and_then(|p| (p.decode)(&data)) {
                        Some(v) => {
                            values.insert(pid, (v, Instant::now()));
                        }
                        None => {
                            raw.insert(pid, data.iter().map(|b| format!("{b:02X}")).collect());
                        }
                    }
                }
                Err(e) if e.kind() == std::io::ErrorKind::BrokenPipe => return Err(e),
                Err(_) => {}
            }
        }

        if answered == 0 {
            // Truck went quiet: start over with discovery.
            supported.clear();
            continue;
        }
        if state != "live" {
            log("live");
            state = "live".into();
        }

        let mut vals = Map::new();
        for (pid, (v, at)) in &values {
            if at.elapsed() > Duration::from_secs(30) {
                continue;
            }
            if let Some(p) = pids::lookup(*pid) {
                vals.insert(p.name.into(), json!([round(*v), p.unit]));
            }
        }
        let mut raws = Map::new();
        for (pid, hex) in &raw {
            raws.insert(format!("{pid:02X}"), json!(hex));
        }
        let payload = json!({
            "tool": VERSION,
            "ts_ms": now_ms(),
            "state": "live",
            "adapter": format!("{} {}", info.elm, info.stn).trim(),
            "protocol": info.protocol,
            "adapter_voltage": adapter_v,
            "values": vals,
            "raw": raws,
            "dtc": dtcs.to_json(),
            "cycle_ms": started.elapsed().as_millis() as u64,
        });
        if let Err(e) = publish(&args.api, &args.topic, &payload) {
            log(&format!("publish failed: {e}"));
        }
        if args.once {
            println!("{payload}");
            return Ok(());
        }
        cycle = cycle.wrapping_add(1);
        if let Some(rest) = args.interval.checked_sub(started.elapsed()) {
            std::thread::sleep(rest);
        }
    }
}

fn main() {
    let args = parse_args();
    log(&format!("{VERSION} starting"));
    let mut waiting_logged = false;
    loop {
        let port = args.port.clone().or_else(find_port);
        match port {
            Some(p) if std::path::Path::new(&p).exists() => {
                waiting_logged = false;
                if let Err(e) = session(&args, &p) {
                    log(&format!("adapter error on {p}: {e}"));
                }
                if args.once {
                    return;
                }
            }
            _ => {
                if !waiting_logged {
                    log("waiting for the USB adapter (/dev/ttyUSB* or /dev/ttyACM*)");
                    waiting_logged = true;
                }
                if args.once {
                    std::process::exit(1);
                }
            }
        }
        std::thread::sleep(Duration::from_secs(5));
    }
}
