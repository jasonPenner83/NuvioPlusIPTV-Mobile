//! Minimal ELM327 / STN (OBDLink) session over a serial port.

use crate::pids;
use std::collections::BTreeMap;
use std::fs::{File, OpenOptions};
use std::io::{self, ErrorKind, Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::os::unix::io::AsRawFd;
use std::time::{Duration, Instant};

pub struct Info {
    pub elm: String,
    pub stn: String,
    pub protocol: String,
}

#[derive(PartialEq, Clone, Copy)]
enum Addressing {
    Unknown,
    EngineComputer, // physical 7E0 -> 7E8, headers off
    AllModules,     // functional 7DF, headers on
}

pub struct Elm {
    port: File,
    addressing: Addressing,
}

const ERRORS: &[&str] = &[
    "NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS INIT", "STOPPED", "ERROR",
    "BUFFER FULL", "RX ERROR", "FB ERROR", "DATA ERROR", "?",
];

fn baud_const(baud: u32) -> libc::speed_t {
    match baud {
        9600 => libc::B9600,
        19200 => libc::B19200,
        38400 => libc::B38400,
        57600 => libc::B57600,
        230400 => libc::B230400,
        460800 => libc::B460800,
        500000 => libc::B500000,
        921600 => libc::B921600,
        _ => libc::B115200,
    }
}

fn hex_bytes(s: &str) -> Option<Vec<u8>> {
    if s.len() % 2 != 0 || !s.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).ok()).collect()
}

impl Elm {
    pub fn open(path: &str, baud: u32) -> io::Result<Elm> {
        let port = OpenOptions::new()
            .read(true)
            .write(true)
            .custom_flags(libc::O_NOCTTY)
            .open(path)?;
        let fd = port.as_raw_fd();
        unsafe {
            let mut t: libc::termios = std::mem::zeroed();
            if libc::tcgetattr(fd, &mut t) != 0 {
                return Err(io::Error::last_os_error());
            }
            libc::cfmakeraw(&mut t);
            t.c_cflag |= libc::CLOCAL | libc::CREAD;
            t.c_cflag &= !libc::CRTSCTS;
            t.c_cc[libc::VMIN] = 0;
            t.c_cc[libc::VTIME] = 1; // reads return after 100 ms of silence
            libc::cfsetispeed(&mut t, baud_const(baud));
            libc::cfsetospeed(&mut t, baud_const(baud));
            if libc::tcsetattr(fd, libc::TCSANOW, &t) != 0 {
                return Err(io::Error::last_os_error());
            }
        }
        Ok(Elm { port, addressing: Addressing::Unknown })
    }

    /// Sends one command and returns the reply lines (without the prompt, echo or blanks).
    pub fn cmd(&mut self, cmd: &str, timeout: Duration) -> io::Result<Vec<String>> {
        unsafe {
            libc::tcflush(self.port.as_raw_fd(), libc::TCIFLUSH);
        }
        self.port.write_all(format!("{cmd}\r").as_bytes()).map_err(broken)?;
        let deadline = Instant::now() + timeout;
        let mut buf = Vec::new();
        let mut chunk = [0u8; 256];
        loop {
            let n = self.port.read(&mut chunk).map_err(broken)?;
            buf.extend_from_slice(&chunk[..n]);
            if buf.contains(&b'>') {
                break;
            }
            if Instant::now() > deadline {
                return Err(io::Error::new(ErrorKind::TimedOut, format!("no prompt after {cmd}")));
            }
        }
        let text = String::from_utf8_lossy(&buf).replace('>', "");
        Ok(text
            .split(['\r', '\n'])
            .map(|l| l.trim().to_string())
            .filter(|l| !l.is_empty() && l != cmd && !l.starts_with("SEARCHING"))
            .collect())
    }

    fn at(&mut self, cmd: &str) -> io::Result<String> {
        Ok(self.cmd(cmd, Duration::from_secs(2))?.join(" "))
    }

    pub fn init(&mut self) -> io::Result<Info> {
        // A stray partial command could be pending: wake the adapter up first.
        let _ = self.cmd("", Duration::from_millis(500));
        let elm = self.cmd("ATZ", Duration::from_secs(5))?.join(" ");
        for c in ["ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATSP6"] {
            self.at(c)?;
        }
        let stn = self.at("STI").unwrap_or_default();
        let stn = if stn.contains('?') { String::new() } else { stn };
        let protocol = self.at("ATDP").unwrap_or_default();
        self.addressing = Addressing::Unknown;
        Ok(Info { elm: elm.trim().to_string(), stn, protocol })
    }

    /// Voltage at the OBD port (works with the engine off).
    pub fn battery_voltage(&mut self) -> Option<f64> {
        let r = self.at("ATRV").ok()?;
        r.trim().trim_end_matches(['V', 'v']).parse().ok()
    }

    fn address(&mut self, a: Addressing) -> io::Result<()> {
        if self.addressing == a {
            return Ok(());
        }
        match a {
            Addressing::EngineComputer => {
                self.at("ATH0")?;
                self.at("ATSH7E0")?;
                self.at("ATCRA7E8")?;
            }
            Addressing::AllModules => {
                self.at("ATSH7DF")?;
                self.at("ATAR")?;
                self.at("ATH1")?;
            }
            Addressing::Unknown => {}
        }
        self.addressing = a;
        Ok(())
    }

    /// Asks the engine computer (7E0) for one value; returns the data bytes after "41 PID".
    pub fn query_ecu(&mut self, mode: u8, pid: Option<u8>) -> io::Result<Vec<u8>> {
        self.address(Addressing::EngineComputer)?;
        let req = match pid {
            Some(p) => format!("{mode:02X}{p:02X}1"), // trailing 1: expect one reply, answer faster
            None => format!("{mode:02X}1"),
        };
        let lines = self.cmd(&req, Duration::from_secs(2))?;
        let want = match pid {
            Some(p) => format!("{:02X}{p:02X}", mode + 0x40),
            None => format!("{:02X}", mode + 0x40),
        };
        for l in &lines {
            let l = l.replace(' ', "").to_uppercase();
            if let Some(rest) = l.strip_prefix(&want) {
                if let Some(b) = hex_bytes(rest) {
                    return Ok(b);
                }
            }
        }
        let joined = lines.join(" ");
        if ERRORS.iter().any(|e| joined.contains(e)) {
            return Err(io::Error::new(ErrorKind::NotFound, joined));
        }
        Err(io::Error::new(ErrorKind::InvalidData, format!("unexpected reply to {req}: {joined}")))
    }

    /// Reads the supported-PID bitmaps (0100, 0120, ...) of the engine computer.
    pub fn supported_pids(&mut self) -> io::Result<Vec<u8>> {
        let mut out = Vec::new();
        let mut base: u8 = 0x00;
        loop {
            let d = self.query_ecu(0x01, Some(base))?;
            if d.len() < 4 {
                break;
            }
            let mask = u32::from_be_bytes([d[0], d[1], d[2], d[3]]);
            for i in 0..32u8 {
                if mask & (1 << (31 - i)) != 0 {
                    out.push(base + i + 1);
                }
            }
            if mask & 1 == 0 || base >= 0xE0 {
                break;
            }
            base += 0x20;
        }
        Ok(out)
    }

    /// Mode 03 (stored), 07 (pending) or 0A (permanent) fault codes from every module that answers.
    pub fn read_dtcs(&mut self, mode: u8) -> io::Result<Vec<String>> {
        self.address(Addressing::AllModules)?;
        let lines = self.cmd(&format!("{mode:02X}"), Duration::from_secs(5))?;
        let msgs = reassemble(&lines);
        let mut codes = Vec::new();
        for (_ecu, msg) in msgs {
            codes.extend(parse_dtc_message(mode, &msg));
        }
        codes.sort();
        codes.dedup();
        Ok(codes)
    }
}

fn broken(e: io::Error) -> io::Error {
    // The adapter was unplugged or the port vanished.
    io::Error::new(ErrorKind::BrokenPipe, e)
}

/// Joins ISO-TP frames shown with headers on ("7E8 10 0A 43 ..", "7E8 21 ..") per CAN ID.
pub fn reassemble(lines: &[String]) -> BTreeMap<String, Vec<u8>> {
    let mut out: BTreeMap<String, Vec<u8>> = BTreeMap::new();
    let mut want: BTreeMap<String, usize> = BTreeMap::new();
    for l in lines {
        let l = l.replace(' ', "").to_uppercase();
        if l.len() < 5 {
            continue;
        }
        let (id, rest) = l.split_at(3);
        let Some(bytes) = hex_bytes(rest) else { continue };
        let Some(&pci) = bytes.first() else { continue };
        match pci >> 4 {
            0 => {
                let n = (pci & 0xF) as usize;
                let data = bytes.get(1..(1 + n).min(bytes.len())).unwrap_or(&[]).to_vec();
                out.insert(id.to_string(), data);
            }
            1 => {
                let n = (((pci & 0xF) as usize) << 8) | *bytes.get(1).unwrap_or(&0) as usize;
                want.insert(id.to_string(), n);
                out.insert(id.to_string(), bytes.get(2..).unwrap_or(&[]).to_vec());
            }
            2 => {
                if let Some(v) = out.get_mut(id) {
                    v.extend_from_slice(bytes.get(1..).unwrap_or(&[]));
                }
            }
            _ => {}
        }
    }
    for (id, n) in want {
        if let Some(v) = out.get_mut(&id) {
            v.truncate(n);
        }
    }
    out
}

/// [0x43, count, hi, lo, hi, lo, ...] -> ["P0420", ...]
pub fn parse_dtc_message(mode: u8, msg: &[u8]) -> Vec<String> {
    if msg.first() != Some(&(mode + 0x40)) {
        return Vec::new();
    }
    let body = msg.get(2..).unwrap_or(&[]);
    body.chunks(2)
        .filter(|c| c.len() == 2 && (c[0] != 0 || c[1] != 0))
        .map(|c| pids::dtc_name(c[0], c[1]))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn s(v: &[&str]) -> Vec<String> {
        v.iter().map(|x| x.to_string()).collect()
    }

    #[test]
    fn single_and_multi_frame_dtcs() {
        let lines = s(&["7E806430201330420", "7E9024300AAAAAAAA"]);
        let m = reassemble(&lines);
        assert_eq!(parse_dtc_message(3, &m["7E8"]), vec!["P0133", "P0420"]);
        assert!(parse_dtc_message(3, &m["7E9"]).is_empty());

        let lines = s(&["7E8100A430401330420", "7E8210171C100AAAA"]);
        let m = reassemble(&lines);
        assert_eq!(parse_dtc_message(3, &m["7E8"]), vec!["P0133", "P0420", "P0171", "U0100"]);
    }
}
