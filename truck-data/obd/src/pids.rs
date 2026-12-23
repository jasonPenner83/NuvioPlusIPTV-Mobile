//! Standard OBD-II mode 01 PIDs (SAE J1979) and how to turn their bytes into values.

pub struct Pid {
    pub pid: u8,
    pub name: &'static str,
    pub unit: &'static str,
    pub decode: fn(&[u8]) -> Option<f64>,
}

fn a(d: &[u8]) -> Option<f64> {
    d.first().map(|&x| x as f64)
}
fn ab(d: &[u8]) -> Option<f64> {
    Some(((*d.first()? as u32) << 8 | *d.get(1)? as u32) as f64)
}
fn pct_a(d: &[u8]) -> Option<f64> {
    Some(a(d)? * 100.0 / 255.0)
}
fn temp_a(d: &[u8]) -> Option<f64> {
    Some(a(d)? - 40.0)
}
fn trim_a(d: &[u8]) -> Option<f64> {
    Some(a(d)? / 1.28 - 100.0)
}
fn cat_temp(d: &[u8]) -> Option<f64> {
    Some(ab(d)? / 10.0 - 40.0)
}
fn lambda_ab(d: &[u8]) -> Option<f64> {
    Some(ab(d)? * 2.0 / 65536.0)
}
fn o2_volts(d: &[u8]) -> Option<f64> {
    Some(a(d)? / 200.0)
}

macro_rules! p {
    ($pid:expr, $name:expr, $unit:expr, $f:expr) => {
        Pid { pid: $pid, name: $name, unit: $unit, decode: $f }
    };
}

pub static PIDS: &[Pid] = &[
    p!(0x04, "engine_load", "%", pct_a),
    p!(0x05, "coolant_temp", "°C", temp_a),
    p!(0x06, "short_fuel_trim_b1", "%", trim_a),
    p!(0x07, "long_fuel_trim_b1", "%", trim_a),
    p!(0x08, "short_fuel_trim_b2", "%", trim_a),
    p!(0x09, "long_fuel_trim_b2", "%", trim_a),
    p!(0x0A, "fuel_pressure", "kPa", |d| Some(a(d)? * 3.0)),
    p!(0x0B, "intake_pressure", "kPa", a),
    p!(0x0C, "rpm", "rpm", |d| Some(ab(d)? / 4.0)),
    p!(0x0D, "speed", "km/h", a),
    p!(0x0E, "timing_advance", "°", |d| Some(a(d)? / 2.0 - 64.0)),
    p!(0x0F, "intake_air_temp", "°C", temp_a),
    p!(0x10, "maf", "g/s", |d| Some(ab(d)? / 100.0)),
    p!(0x11, "throttle", "%", pct_a),
    p!(0x14, "o2_b1s1", "V", o2_volts),
    p!(0x15, "o2_b1s2", "V", o2_volts),
    p!(0x16, "o2_b1s3", "V", o2_volts),
    p!(0x17, "o2_b1s4", "V", o2_volts),
    p!(0x18, "o2_b2s1", "V", o2_volts),
    p!(0x19, "o2_b2s2", "V", o2_volts),
    p!(0x1A, "o2_b2s3", "V", o2_volts),
    p!(0x1B, "o2_b2s4", "V", o2_volts),
    p!(0x1F, "run_time", "s", ab),
    p!(0x21, "distance_with_mil", "km", ab),
    p!(0x22, "fuel_rail_pressure_rel", "kPa", |d| Some(ab(d)? * 0.079)),
    p!(0x23, "fuel_rail_pressure", "kPa", |d| Some(ab(d)? * 10.0)),
    p!(0x24, "o2_s1_lambda", "λ", lambda_ab),
    p!(0x25, "o2_s2_lambda", "λ", lambda_ab),
    p!(0x26, "o2_s3_lambda", "λ", lambda_ab),
    p!(0x27, "o2_s4_lambda", "λ", lambda_ab),
    p!(0x28, "o2_s5_lambda", "λ", lambda_ab),
    p!(0x29, "o2_s6_lambda", "λ", lambda_ab),
    p!(0x2A, "o2_s7_lambda", "λ", lambda_ab),
    p!(0x2B, "o2_s8_lambda", "λ", lambda_ab),
    p!(0x2C, "commanded_egr", "%", pct_a),
    p!(0x2D, "egr_error", "%", trim_a),
    p!(0x2E, "evap_purge", "%", pct_a),
    p!(0x2F, "fuel_level", "%", pct_a),
    p!(0x30, "warmups_since_clear", "", a),
    p!(0x31, "distance_since_clear", "km", ab),
    p!(0x32, "evap_vapor_pressure", "Pa", |d| Some(((ab(d)? as u16) as i16) as f64 / 4.0)),
    p!(0x33, "barometric_pressure", "kPa", a),
    p!(0x34, "o2_s1_lambda_c", "λ", lambda_ab),
    p!(0x35, "o2_s2_lambda_c", "λ", lambda_ab),
    p!(0x36, "o2_s3_lambda_c", "λ", lambda_ab),
    p!(0x37, "o2_s4_lambda_c", "λ", lambda_ab),
    p!(0x38, "o2_s5_lambda_c", "λ", lambda_ab),
    p!(0x39, "o2_s6_lambda_c", "λ", lambda_ab),
    p!(0x3A, "o2_s7_lambda_c", "λ", lambda_ab),
    p!(0x3B, "o2_s8_lambda_c", "λ", lambda_ab),
    p!(0x3C, "catalyst_temp_b1s1", "°C", cat_temp),
    p!(0x3D, "catalyst_temp_b2s1", "°C", cat_temp),
    p!(0x3E, "catalyst_temp_b1s2", "°C", cat_temp),
    p!(0x3F, "catalyst_temp_b2s2", "°C", cat_temp),
    p!(0x42, "module_voltage", "V", |d| Some(ab(d)? / 1000.0)),
    p!(0x43, "absolute_load", "%", |d| Some(ab(d)? * 100.0 / 255.0)),
    p!(0x44, "commanded_lambda", "λ", lambda_ab),
    p!(0x45, "relative_throttle", "%", pct_a),
    p!(0x46, "ambient_temp", "°C", temp_a),
    p!(0x47, "throttle_b", "%", pct_a),
    p!(0x48, "throttle_c", "%", pct_a),
    p!(0x49, "accel_pedal_d", "%", pct_a),
    p!(0x4A, "accel_pedal_e", "%", pct_a),
    p!(0x4B, "accel_pedal_f", "%", pct_a),
    p!(0x4C, "commanded_throttle", "%", pct_a),
    p!(0x4D, "time_with_mil", "min", ab),
    p!(0x4E, "time_since_clear", "min", ab),
    p!(0x51, "fuel_type", "", a),
    p!(0x52, "ethanol", "%", pct_a),
    p!(0x5A, "relative_pedal", "%", pct_a),
    p!(0x5B, "hybrid_battery", "%", pct_a),
    p!(0x5C, "oil_temp", "°C", temp_a),
    p!(0x5E, "fuel_rate", "L/h", |d| Some(ab(d)? / 20.0)),
    p!(0x61, "demanded_torque", "%", |d| Some(a(d)? - 125.0)),
    p!(0x62, "actual_torque", "%", |d| Some(a(d)? - 125.0)),
    p!(0x63, "reference_torque", "Nm", ab),
    p!(0xA6, "odometer", "km", |d| {
        let v = (*d.first()? as u64) << 24 | (*d.get(1)? as u64) << 16 | (*d.get(2)? as u64) << 8 | *d.get(3)? as u64;
        Some(v as f64 / 10.0)
    }),
];

/// PIDs that are bitmaps of supported PIDs, or handled on their own.
pub fn is_meta(pid: u8) -> bool {
    pid % 0x20 == 0 || pid == 0x01 || pid == 0x02 || pid == 0x03 || pid == 0x13 || pid == 0x1C || pid == 0x1D || pid == 0x1E || pid == 0x41
}

pub fn lookup(pid: u8) -> Option<&'static Pid> {
    PIDS.iter().find(|p| p.pid == pid)
}

/// Decodes a 2-byte DTC (e.g. 0x01 0x33 -> "P0133").
pub fn dtc_name(hi: u8, lo: u8) -> String {
    let letter = ['P', 'C', 'B', 'U'][(hi >> 6) as usize];
    format!("{letter}{}{:X}{:02X}", (hi >> 4) & 0x3, hi & 0xF, lo)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes() {
        assert_eq!((lookup(0x0C).unwrap().decode)(&[0x1A, 0xF8]), Some(1726.0));
        assert_eq!((lookup(0x05).unwrap().decode)(&[0x7B]), Some(83.0));
        assert_eq!((lookup(0x42).unwrap().decode)(&[0x37, 0x6E]), Some(14.19));
        assert_eq!(dtc_name(0x01, 0x33), "P0133");
        assert_eq!(dtc_name(0xC1, 0x00), "U0100");
        assert_eq!(dtc_name(0x44, 0x20), "C0420");
    }
}
