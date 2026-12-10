//! vehicle-data: an aa-proxy-rs WASM hook that publishes every sensor value the car
//! sends to Android Auto.
//!
//! Stock aa-proxy-rs only publishes speed, GPS and odometer. This hook decodes every
//! `SensorBatch` the head unit sends (gear, night mode, fuel, RPM, parking brake,
//! driving status, compass, accelerometer, doors, lights, ...) and keeps the latest
//! value of each. It never changes or drops a packet.
//!
//! Output on the aa-proxy-rs websocket (`ws://10.0.0.1/ws`):
//! * topic `vehicle`: the full merged state, at most twice a second, after a
//!   `{"type":"subscribe","topic":"vehicle"}`.
//! * send `{"type":"script_event","topic":"vehicle_snapshot","payload":""}` to get the
//!   current state straight away (answered on topic `vehicle_snapshot`).
//!
//! State JSON:
//! ```json
//! {"hook":"vehicle-data 0.1.0","batches":123,"sensor_channel":4,
//!  "requested":{"SPEED":0,"GEAR":0},           // what the phone asked the car for (min period ms)
//!  "errors":{"RPM":"2"},                        // SENSOR_MESSAGE_ERROR from the car
//!  "sensors":{"gear":{"gear":"PARK","gear_raw":101,"ts_ms":1765400000000,"count":4}, ...}}
//! ```
//! Field names and units are the Android Auto protocol's (`_e3` = x1000, etc.).

wit_bindgen::generate!({
    path: "wit",
    world: "packet-hook",
});

use aa::packet::host;
use aa::packet::types::ProxyType;
use std::cell::RefCell;
use std::collections::BTreeMap;
use std::fmt::Write;

const VERSION: &str = concat!("vehicle-data ", env!("CARGO_PKG_VERSION"));
const SENSOR_MESSAGE_REQUEST: u16 = 0x8001;
const SENSOR_MESSAGE_BATCH: u16 = 0x8003;
const SENSOR_MESSAGE_ERROR: u16 = 0x8004;
const PUBLISH_EVERY_MS: u64 = 500;
const TOPIC: &str = "vehicle";
const SNAPSHOT_TOPIC: &str = "vehicle_snapshot";

#[derive(Default)]
struct SensorState {
    json: String, // fields only, without braces
    ts_ms: u64,
    count: u64,
}

#[derive(Default)]
struct State {
    batches: u64,
    sensor_channel: Option<u8>,
    sensors: BTreeMap<&'static str, SensorState>,
    unknown: BTreeMap<u64, SensorState>,
    requested: BTreeMap<String, i64>,
    errors: BTreeMap<String, String>,
    last_publish_ms: u64,
    dirty: bool,
}

thread_local! {
    static STATE: RefCell<State> = RefCell::new(State::default());
}

fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

// ---------------------------------------------------------------------------
// Minimal protobuf wire-format reader
// ---------------------------------------------------------------------------

enum Val<'a> {
    Varint(u64),
    Fixed64(u64),
    Bytes(&'a [u8]),
    Fixed32(u32),
}

fn read_varint(buf: &[u8], pos: &mut usize) -> Option<u64> {
    let mut out: u64 = 0;
    let mut shift = 0;
    while *pos < buf.len() {
        let b = buf[*pos];
        *pos += 1;
        if shift < 64 {
            out |= ((b & 0x7f) as u64) << shift;
        }
        if b & 0x80 == 0 {
            return Some(out);
        }
        shift += 7;
    }
    None
}

/// Splits a message into (field number, value) pairs. Stops at the first malformed byte.
fn fields(buf: &[u8]) -> Vec<(u64, Val<'_>)> {
    let mut out = Vec::new();
    let mut pos = 0;
    while pos < buf.len() {
        let Some(key) = read_varint(buf, &mut pos) else { break };
        let num = key >> 3;
        let val = match key & 7 {
            0 => match read_varint(buf, &mut pos) {
                Some(v) => Val::Varint(v),
                None => break,
            },
            1 => {
                if pos + 8 > buf.len() {
                    break;
                }
                let v = u64::from_le_bytes(buf[pos..pos + 8].try_into().unwrap());
                pos += 8;
                Val::Fixed64(v)
            }
            2 => {
                let Some(len) = read_varint(buf, &mut pos) else { break };
                let len = len as usize;
                if pos + len > buf.len() {
                    break;
                }
                let v = &buf[pos..pos + len];
                pos += len;
                Val::Bytes(v)
            }
            5 => {
                if pos + 4 > buf.len() {
                    break;
                }
                let v = u32::from_le_bytes(buf[pos..pos + 4].try_into().unwrap());
                pos += 4;
                Val::Fixed32(v)
            }
            _ => break,
        };
        out.push((num, val));
    }
    out
}

// ---------------------------------------------------------------------------
// Schema (from aa-proxy-rs src/protos/protos.proto)
// ---------------------------------------------------------------------------

#[derive(Clone, Copy)]
enum Kind {
    Int,           // int32/int64 (signed, two's complement varint)
    UInt,          // uint32/uint64
    Bool,
    Gear,          // enum Gear
    HeadLight,     // enum HeadLightState
    Turn,          // enum TurnIndicatorState
    IntList,       // repeated int32 (packed or not)
    BoolList,      // repeated bool
    Hex,           // bytes
    Satellites,    // repeated GpsSatellite: count only
}

struct Msg {
    name: &'static str,
    fields: &'static [(u64, &'static str, Kind)],
}

use Kind::*;

/// SensorBatch field number -> message schema. Index = field number - 1.
static BATCH: &[Msg] = &[
    Msg { name: "location", fields: &[(1, "timestamp", UInt), (2, "latitude_e7", Int), (3, "longitude_e7", Int), (4, "accuracy_e3", UInt), (5, "altitude_e2", Int), (6, "speed_e3", Int), (7, "bearing_e6", Int)] },
    Msg { name: "compass", fields: &[(1, "bearing_e6", Int), (2, "pitch_e6", Int), (3, "roll_e6", Int)] },
    Msg { name: "speed", fields: &[(1, "speed_e3", Int), (2, "cruise_engaged", Bool), (4, "cruise_set_speed", Int)] },
    Msg { name: "rpm", fields: &[(1, "rpm_e3", Int)] },
    Msg { name: "odometer", fields: &[(1, "kms_e1", Int), (2, "trip_kms_e1", Int)] },
    Msg { name: "fuel", fields: &[(1, "fuel_level", Int), (2, "range", Int), (3, "low_fuel_warning", Bool)] },
    Msg { name: "parking_brake", fields: &[(1, "parking_brake", Bool)] },
    Msg { name: "gear", fields: &[(1, "gear", Gear)] },
    Msg { name: "diagnostics", fields: &[(1, "dtc", Hex)] },
    Msg { name: "night_mode", fields: &[(1, "night_mode", Bool)] },
    Msg { name: "environment", fields: &[(1, "temperature_e3", Int), (2, "pressure_e3", Int), (3, "rain", Int)] },
    Msg { name: "hvac", fields: &[(1, "target_temperature_e3", Int), (2, "current_temperature_e3", Int)] },
    Msg { name: "driving_status", fields: &[(1, "status", Int)] },
    Msg { name: "dead_reckoning", fields: &[(1, "steering_angle_e1", Int), (2, "wheel_speed_e3", IntList)] },
    Msg { name: "passenger", fields: &[(1, "passenger_present", Bool)] },
    Msg { name: "door", fields: &[(1, "hood_open", Bool), (2, "trunk_open", Bool), (3, "door_open", BoolList)] },
    Msg { name: "light", fields: &[(1, "head_light_state", HeadLight), (2, "turn_indicator_state", Turn), (3, "hazard_lights_on", Bool)] },
    Msg { name: "tire_pressure", fields: &[(1, "tire_pressures_e2", IntList)] },
    Msg { name: "accelerometer", fields: &[(1, "acceleration_x_e3", Int), (2, "acceleration_y_e3", Int), (3, "acceleration_z_e3", Int)] },
    Msg { name: "gyroscope", fields: &[(1, "rotation_speed_x_e3", Int), (2, "rotation_speed_y_e3", Int), (3, "rotation_speed_z_e3", Int)] },
    Msg { name: "gps_satellite", fields: &[(1, "number_in_use", Int), (2, "number_in_view", Int), (3, "satellites", Satellites)] },
    Msg { name: "toll_card", fields: &[(1, "is_card_present", Bool)] },
    Msg { name: "energy_model_control", fields: &[] },
];

static SENSOR_TYPES: &[&str] = &[
    "", "LOCATION", "COMPASS", "SPEED", "RPM", "ODOMETER", "FUEL", "PARKING_BRAKE", "GEAR",
    "OBDII_DIAGNOSTIC_CODE", "NIGHT_MODE", "ENVIRONMENT_DATA", "HVAC_DATA", "DRIVING_STATUS_DATA",
    "DEAD_RECKONING_DATA", "PASSENGER_DATA", "DOOR_DATA", "LIGHT_DATA", "TIRE_PRESSURE_DATA",
    "ACCELEROMETER_DATA", "GYROSCOPE_DATA", "GPS_SATELLITE_DATA", "TOLL_CARD",
    "VEHICLE_ENERGY_MODEL_DATA", "TRAILER_DATA",
];

fn sensor_type_name(v: u64) -> String {
    SENSOR_TYPES
        .get(v as usize)
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
        .unwrap_or_else(|| format!("TYPE_{v}"))
}

fn gear_name(v: i64) -> String {
    match v {
        0 => "NEUTRAL".into(),
        1..=10 => format!("{v}"),
        100 => "DRIVE".into(),
        101 => "PARK".into(),
        102 => "REVERSE".into(),
        _ => format!("UNKNOWN_{v}"),
    }
}

// ---------------------------------------------------------------------------
// JSON helpers
// ---------------------------------------------------------------------------

fn json_str(out: &mut String, s: &str) {
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            c if (c as u32) < 0x20 => {
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

fn as_int(v: &Val) -> Option<i64> {
    match v {
        Val::Varint(x) => Some(*x as i64), // int32 negatives are sign-extended to 64 bits
        Val::Fixed32(x) => Some(*x as i32 as i64),
        Val::Fixed64(x) => Some(*x as i64),
        Val::Bytes(_) => None,
    }
}

/// Decodes one sub-message into "key":value pairs (no surrounding braces).
fn decode_msg(schema: &Msg, buf: &[u8]) -> String {
    let mut lists: BTreeMap<u64, Vec<i64>> = BTreeMap::new();
    let mut singles: BTreeMap<u64, String> = BTreeMap::new();

    for (num, val) in fields(buf) {
        let kind = schema.fields.iter().find(|f| f.0 == num).map(|f| f.2);
        match (kind, &val) {
            (Some(IntList | BoolList), Val::Bytes(b)) => {
                // packed
                let mut p = 0;
                while p < b.len() {
                    match read_varint(b, &mut p) {
                        Some(x) => lists.entry(num).or_default().push(x as i64),
                        None => break,
                    }
                }
            }
            (Some(IntList | BoolList), v) => {
                if let Some(x) = as_int(v) {
                    lists.entry(num).or_default().push(x);
                }
            }
            (Some(Satellites), _) => {
                let n = lists.entry(num).or_default();
                if n.is_empty() {
                    n.push(0);
                }
                n[0] += 1;
            }
            (Some(Hex), Val::Bytes(b)) => {
                let mut s = String::from("\"");
                for byte in b.iter() {
                    let _ = write!(s, "{byte:02x}");
                }
                s.push('"');
                singles.insert(num, s);
            }
            (Some(k), v) => {
                let Some(x) = as_int(v) else { continue };
                let s = match k {
                    Bool => (if x != 0 { "true" } else { "false" }).to_string(),
                    UInt => (x as u64).to_string(),
                    Gear => {
                        let mut s = String::new();
                        json_str(&mut s, &gear_name(x));
                        let _ = write!(s, ",\"gear_raw\":{x}");
                        s
                    }
                    HeadLight => {
                        let n = match x { 1 => "OFF", 2 => "ON", 3 => "HIGH", _ => "UNKNOWN" };
                        format!("\"{n}\"")
                    }
                    Turn => {
                        let n = match x { 1 => "NONE", 2 => "LEFT", 3 => "RIGHT", _ => "UNKNOWN" };
                        format!("\"{n}\"")
                    }
                    _ => (x as i32 as i64).to_string(),
                };
                singles.insert(num, s);
            }
            (None, v) => {
                // field the schema doesn't know: keep it, raw
                let s = match v {
                    Val::Bytes(b) => format!("\"{} bytes\"", b.len()),
                    other => as_int(other).unwrap_or(0).to_string(),
                };
                singles.insert(num + 1000, s);
            }
        }
    }

    let mut out = String::new();
    let mut first = true;
    let mut sep = |out: &mut String| {
        if !first {
            out.push(',');
        }
        first = false;
    };
    for (num, name, kind) in schema.fields.iter() {
        if let Some(s) = singles.get(num) {
            sep(&mut out);
            let _ = write!(out, "\"{name}\":{s}");
        } else if let Some(l) = lists.get(num) {
            sep(&mut out);
            match kind {
                Satellites => {
                    let _ = write!(out, "\"satellites_count\":{}", l[0]);
                }
                BoolList => {
                    let items: Vec<&str> = l.iter().map(|x| if *x != 0 { "true" } else { "false" }).collect();
                    let _ = write!(out, "\"{name}\":[{}]", items.join(","));
                }
                _ => {
                    let items: Vec<String> = l.iter().map(|x| (*x as i32).to_string()).collect();
                    let _ = write!(out, "\"{name}\":[{}]", items.join(","));
                }
            }
        }
    }
    for (num, s) in singles.range(1000..) {
        sep(&mut out);
        let _ = write!(out, "\"field_{}\":{s}", num - 1000);
    }
    out
}

fn on_batch(state: &mut State, buf: &[u8]) {
    let now = now_ms();
    state.batches += 1;
    // keep only the last entry of each repeated sensor field in this batch
    let mut latest: BTreeMap<u64, &[u8]> = BTreeMap::new();
    for (num, val) in fields(buf) {
        if let Val::Bytes(b) = val {
            latest.insert(num, b);
        }
    }
    for (num, b) in latest {
        let entry = if let Some(schema) = BATCH.get((num as usize).wrapping_sub(1)) {
            let json = decode_msg(schema, b);
            let e = state.sensors.entry(schema.name).or_default();
            e.json = json;
            e
        } else {
            let e = state.unknown.entry(num).or_default();
            e.json = format!("\"bytes\":{}", b.len());
            e
        };
        entry.ts_ms = now;
        entry.count += 1;
    }
    state.dirty = true;
}

fn on_request(state: &mut State, buf: &[u8]) {
    let mut ty = None;
    let mut period = 0i64;
    for (num, val) in fields(buf) {
        match (num, as_int(&val)) {
            (1, Some(v)) => ty = Some(v as u64),
            (2, Some(v)) => period = v,
            _ => {}
        }
    }
    if let Some(t) = ty {
        state.requested.insert(sensor_type_name(t), period);
        state.dirty = true;
    }
}

fn on_error(state: &mut State, buf: &[u8]) {
    let mut ty = None;
    let mut err = 0i64;
    for (num, val) in fields(buf) {
        match (num, as_int(&val)) {
            (1, Some(v)) => ty = Some(v as u64),
            (2, Some(v)) => err = v,
            _ => {}
        }
    }
    if let Some(t) = ty {
        state.errors.insert(sensor_type_name(t), err.to_string());
        state.dirty = true;
    }
}

fn state_json(state: &State) -> String {
    let mut out = String::with_capacity(1024);
    let _ = write!(out, "{{\"hook\":\"{VERSION}\",\"now_ms\":{},\"batches\":{}", now_ms(), state.batches);
    match state.sensor_channel {
        Some(c) => {
            let _ = write!(out, ",\"sensor_channel\":{c}");
        }
        None => out.push_str(",\"sensor_channel\":null"),
    }
    out.push_str(",\"requested\":{");
    for (i, (k, v)) in state.requested.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        json_str(&mut out, k);
        let _ = write!(out, ":{v}");
    }
    out.push_str("},\"errors\":{");
    for (i, (k, v)) in state.errors.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        json_str(&mut out, k);
        out.push(':');
        json_str(&mut out, v);
    }
    out.push_str("},\"sensors\":{");
    let mut first = true;
    let all = state
        .sensors
        .iter()
        .map(|(k, v)| (k.to_string(), v))
        .chain(state.unknown.iter().map(|(k, v)| (format!("field_{k}"), v)));
    for (name, s) in all {
        if !first {
            out.push(',');
        }
        first = false;
        json_str(&mut out, &name);
        out.push_str(":{");
        out.push_str(&s.json);
        if !s.json.is_empty() {
            out.push(',');
        }
        let _ = write!(out, "\"ts_ms\":{},\"count\":{}}}", s.ts_ms, s.count);
    }
    out.push_str("}}");
    out
}

fn maybe_publish(state: &mut State) {
    if !state.dirty {
        return;
    }
    let now = now_ms();
    if now.saturating_sub(state.last_publish_ms) < PUBLISH_EVERY_MS {
        return;
    }
    state.last_publish_ms = now;
    state.dirty = false;
    let json = state_json(state);
    host::send_ws_event(TOPIC, &json);
}

struct Hook;

impl Guest for Hook {
    fn on_create() {
        host::info(&format!("{VERSION} loaded: publishing car sensors on ws topic '{TOPIC}'"));
    }

    fn on_destroy() {}

    fn custom_configs() -> Vec<CustomConfigSection> {
        Vec::new()
    }

    fn on_config_changed(_name: String, _value: String) {}

    fn modify_packet(ctx: ModifyContext, pkt: Packet, _cfg: ConfigView) -> Decision {
        // Fast path: anything that isn't the sensor channel on the head-unit side.
        let Some(ch) = ctx.sensor_channel else { return Decision::Forward };
        if pkt.channel != ch || !matches!(pkt.proxy_type, ProxyType::HeadUnit) || pkt.payload.len() < 2 {
            return Decision::Forward;
        }
        let body = &pkt.payload[2..];
        STATE.with(|s| {
            let mut state = s.borrow_mut();
            state.sensor_channel = Some(ch);
            match pkt.message_id {
                SENSOR_MESSAGE_BATCH => on_batch(&mut state, body),
                SENSOR_MESSAGE_REQUEST => on_request(&mut state, body),
                SENSOR_MESSAGE_ERROR => on_error(&mut state, body),
                _ => {}
            }
            maybe_publish(&mut state);
        });
        Decision::Forward
    }

    fn ws_script_handler(topic: String, _payload: String) -> String {
        // Only answer explicit snapshot requests. Returning anything for other topics
        // would make aa-proxy-rs re-broadcast it and loop.
        if topic == SNAPSHOT_TOPIC {
            STATE.with(|s| state_json(&s.borrow()))
        } else {
            String::new()
        }
    }
}

export!(Hook);
