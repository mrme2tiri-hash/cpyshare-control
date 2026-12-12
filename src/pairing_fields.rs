use std::net::{IpAddr, SocketAddr};

pub fn address(ip: &str, port: &str) -> Result<String, &'static str> {
    let host = ip
        .trim()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .parse::<IpAddr>()
        .map_err(|_| "Enter a valid device IP address.")?;
    let port = port
        .trim()
        .parse::<u16>()
        .map_err(|_| "Enter a port from 1 to 65535.")?;
    if port == 0 {
        return Err("Enter a port from 1 to 65535.");
    }
    Ok(SocketAddr::new(host, port).to_string())
}

pub fn split(value: &str) -> Option<(String, String)> {
    let addr = value.trim().parse::<SocketAddr>().ok()?;
    if addr.port() == 0 {
        return None;
    }
    Some((addr.ip().to_string(), addr.port().to_string()))
}

pub fn mdns_ports(text: &str, ip: &str, service: &str) -> Vec<u16> {
    let Ok(host) = ip.trim().parse::<IpAddr>() else {
        return Vec::new();
    };
    let mut ports = Vec::new();
    for line in text.lines() {
        if !line.contains(service) {
            continue;
        }
        let Some((_, tail)) = line.split_once("._tcp") else {
            continue;
        };
        let Some(value) = tail.split_whitespace().next() else {
            continue;
        };
        let Ok(addr) = value.parse::<SocketAddr>() else {
            continue;
        };
        if addr.ip() == host && addr.port() != 0 && !ports.contains(&addr.port()) {
            ports.push(addr.port());
        }
    }
    ports.sort_unstable();
    ports
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn builds_ipv4_endpoint() {
        assert_eq!(
            address(" 192.0.2.2 ", " 34567 ").unwrap(),
            "192.0.2.2:34567"
        );
    }
    #[test]
    fn builds_ipv6_endpoint() {
        assert_eq!(
            address("2001:db8::1", "34567").unwrap(),
            "[2001:db8::1]:34567"
        );
    }
    #[test]
    fn rejects_invalid_ip_and_ports() {
        for (ip, port) in [
            ("bad", "5555"),
            ("127.0.0.1", "0"),
            ("127.0.0.1", "65536"),
            ("127.0.0.1", "-1"),
        ] {
            assert!(address(ip, port).is_err());
        }
    }
    #[test]
    fn discovery_keeps_ports_and_hosts_separate() {
        let text = "adb-a _adb-tls-pairing._tcp 192.0.2.2:40000\nadb-a_adb-tls-connect._tcp192.0.2.2:41000\nadb-b _adb-tls-connect._tcp 192.0.2.3:42000";
        assert_eq!(
            mdns_ports(text, "192.0.2.2", "_adb-tls-pairing"),
            vec![40000]
        );
        assert_eq!(
            mdns_ports(text, "192.0.2.2", "_adb-tls-connect"),
            vec![41000]
        );
    }
    #[test]
    fn discovery_preserves_ambiguity_instead_of_picking_last() {
        let text =
            "a _adb-tls-connect._tcp 192.0.2.2:41000\nb _adb-tls-connect._tcp 192.0.2.2:42000";
        assert_eq!(
            mdns_ports(text, "192.0.2.2", "_adb-tls-connect"),
            vec![41000, 42000]
        );
    }
}

#[derive(Debug)]
pub struct PortReport {
    pub pairing: Vec<u16>,
    pub modern: Option<u16>,
    pub modern_available: bool,
    pub legacy_available: bool,
    pub summary: String,
}

fn port_adb(args: &[&str]) -> Result<String, String> {
    let output = std::process::Command::new("/usr/bin/timeout")
        .args(["--kill-after=1s", "3s"])
        .arg(crate::adb_path())
        .args(args)
        .output()
        .map_err(|error| error.to_string())?;
    if !output.status.success() {
        return Err(format!("ADB query failed ({})", output.status));
    }
    Ok(String::from_utf8_lossy(&output.stdout).trim().to_string())
}

fn port_listed_state<'a>(text: &'a str, serial: &str) -> Option<&'a str> {
    text.lines().skip(1).find_map(|line| {
        let mut fields = line.split_whitespace();
        if fields.next()? == serial {
            fields.next()
        } else {
            None
        }
    })
}

fn port_status(ip: &str, port: u16, listed: &str) -> (bool, String) {
    let Ok(host) = ip.parse::<IpAddr>() else {
        return (false, "invalid IP".into());
    };
    let endpoint = SocketAddr::new(host, port);
    let serial = endpoint.to_string();
    let state = port_listed_state(listed, &serial);
    if state == Some("device")
        && port_adb(&["-s", &serial, "shell", "echo", "cpyshare-control-check"])
            .is_ok_and(|out| out.trim() == "cpyshare-control-check")
    {
        return (
            true,
            format!("{serial}: ADB connected; command check passed"),
        );
    }
    let reachable =
        std::net::TcpStream::connect_timeout(&endpoint, std::time::Duration::from_millis(700))
            .is_ok();
    let state = match state {
        Some("device") => "ADB entry exists, but command check failed",
        Some("offline") => "ADB offline",
        Some("unauthorized") => "ADB unauthorized",
        Some(_) => "ADB not ready",
        None => "not connected to ADB",
    };
    (
        reachable,
        format!(
            "{serial}: {}; {state}",
            if reachable {
                "TCP port reachable"
            } else {
                "TCP probe failed (closed, filtered or unreachable)"
            }
        ),
    )
}

pub fn discover(pair_ip: &str, connect_ip: &str, device_id: &str) -> Result<PortReport, String> {
    pair_ip
        .parse::<IpAddr>()
        .map_err(|_| "Enter a valid pairing IP".to_string())?;
    let host = connect_ip
        .parse::<IpAddr>()
        .map_err(|_| "Enter a valid connection IP".to_string())?;
    let device = crate::profiles::profile_by_id(device_id).map_err(|error| error.to_string())?;
    let listed_result = port_adb(&["devices"]);
    let listed = listed_result.as_deref().unwrap_or("");
    let mdns_result = port_adb(&["mdns", "services"]);
    let mdns = mdns_result.as_deref().unwrap_or("");
    let pairing = mdns_ports(mdns, pair_ip, "_adb-tls-pairing");
    let advertised = mdns_ports(mdns, connect_ip, "_adb-tls-connect");
    let mut notes = Vec::new();
    if listed_result.is_err() {
        notes.push("ADB list unavailable; TCP reachability is not authorization.".to_string());
    }
    if mdns_result.is_err() {
        notes.push("mDNS failed or timed out; other checks still run.".to_string());
    }
    let mut from_device = None;
    let expected_usb = device.settings.get("USB").filter(|value| !value.is_empty());
    for key in [
        "USB",
        "LAST_WIFI",
        "WIRELESS_ADDR",
        "WIFI",
        "LAST_CONNECT",
        "LEGACY_ADDR",
    ] {
        let Some(serial) = device.settings.get(key).filter(|value| !value.is_empty()) else {
            continue;
        };
        if port_listed_state(listed, serial) != Some("device") {
            continue;
        }
        if let Ok(endpoint) = serial.parse::<SocketAddr>() {
            if endpoint.ip() != host {
                continue;
            }
        }
        if let Some(expected) = expected_usb {
            if serial != expected {
                let mut identity = port_adb(&["-s", serial, "shell", "getprop", "ro.serialno"])
                    .unwrap_or_default();
                if identity.is_empty() {
                    identity = port_adb(&["-s", serial, "shell", "getprop", "ro.boot.serialno"])
                        .unwrap_or_default();
                }
                if identity.trim() != expected {
                    notes.push(format!(
                        "Skipped {serial}: saved USB identity could not be verified."
                    ));
                    continue;
                }
            }
        }
        let value = port_adb(&["-s", serial, "shell", "getprop", "service.adb.tls.port"])
            .unwrap_or_default();
        if let Ok(port) = value.trim().parse::<u16>() {
            if port != 0 && port != 5555 {
                from_device = Some(port);
                notes.push(format!("Wireless port {port} reported by {} via {serial}; confirm the entered IP belongs to this device.", device.name));
            }
        }
        break;
    }
    let saved = ["WIRELESS_ADDR", "LAST_CONNECT", "WIFI", "LAST_WIFI"]
        .iter()
        .filter_map(|key| device.settings.get(*key))
        .filter_map(|value| value.parse::<SocketAddr>().ok())
        .find(|value| value.ip() == host && value.port() != 0 && value.port() != 5555)
        .map(|value| value.port());
    let modern = if let Some(port) = from_device {
        Some(port)
    } else if let [port] = advertised.as_slice() {
        notes.push(format!("Wireless port {port} advertised on entered IP; advertisement alone does not verify device identity."));
        Some(*port)
    } else if advertised.len() > 1 {
        notes.push(format!(
            "Multiple wireless ports {advertised:?}; no port selected automatically."
        ));
        None
    } else {
        if let Some(port) = saved {
            notes.push(format!("No current wireless port discovered; checking saved port {port}, which may be stale."));
        }
        saved
    };
    let (legacy_available, legacy) = port_status(connect_ip, 5555, listed);
    notes.push(format!("Legacy — {legacy}"));
    let modern_available = if let Some(port) = modern {
        let (available, text) = port_status(connect_ip, port, listed);
        notes.push(format!("Wireless debugging — {text}"));
        available
    } else {
        notes.push(
            "Wireless debugging — port unknown. Enter it from Android if discovery is unavailable."
                .into(),
        );
        false
    };
    match pairing.as_slice() {
        [port] => notes.push(format!("Pairing port on {pair_ip}: {port}; review against Android's pairing dialog.")),
        [] => notes.push("Pairing port not advertised. Open Pair device with pairing code on Android, or enter it manually.".into()),
        _ => notes.push(format!("Multiple pairing ports {pairing:?}; enter the one shown on Android.")),
    }
    notes.push("Checks did not connect, pair, enable port 5555 or change saved settings.".into());
    eprintln!("Port-check details:\n{}", notes.join("\n"));
    let summary = compact_ports(
        pair_ip,
        &pairing,
        connect_ip,
        modern,
        modern_available,
        legacy_available,
    );
    Ok(PortReport {
        pairing,
        modern,
        modern_available,
        legacy_available,
        summary,
    })
}

#[cfg(test)]
mod port_status_tests {
    use super::*;
    #[test]
    fn states_are_exact_endpoint_matches() {
        let text = "List of devices attached\n192.0.2.2:5555\tdevice\n192.0.2.3:5555\toffline\n";
        assert_eq!(port_listed_state(text, "192.0.2.2:5555"), Some("device"));
        assert_eq!(port_listed_state(text, "192.0.2.3:5555"), Some("offline"));
        assert_eq!(port_listed_state(text, "192.0.2.2:555"), None);
    }
}

fn compact_ports(
    pair_ip: &str,
    pairing: &[u16],
    connect_ip: &str,
    modern: Option<u16>,
    modern_available: bool,
    legacy_available: bool,
) -> String {
    let mut lines = Vec::new();
    for port in pairing {
        if let Ok(endpoint) = address(pair_ip, &port.to_string()) {
            lines.push(format!("Pair: {endpoint}"));
        }
    }
    if modern_available {
        if let Some(port) = modern {
            if let Ok(endpoint) = address(connect_ip, &port.to_string()) {
                lines.push(format!("Wireless: {endpoint}"));
            }
        }
    }
    if legacy_available {
        if let Ok(endpoint) = address(connect_ip, "5555") {
            lines.push(format!("Legacy: {endpoint}"));
        }
    }
    if lines.is_empty() {
        "Nothing is available.".into()
    } else {
        lines.join("\n")
    }
}

#[cfg(test)]
mod compact_port_tests {
    use super::*;
    #[test]
    fn hides_stale_unavailable_wireless_port() {
        assert_eq!(
            compact_ports("192.0.2.2", &[], "192.0.2.2", Some(41000), false, true),
            "Legacy: 192.0.2.2:5555"
        );
    }
    #[test]
    fn reports_nothing_when_no_endpoint_available() {
        assert_eq!(
            compact_ports("192.0.2.2", &[], "192.0.2.2", Some(41000), false, false),
            "Nothing is available."
        );
    }
    #[test]
    fn keeps_pairing_and_connection_ports_separate() {
        assert_eq!(
            compact_ports("192.0.2.2", &[40000], "192.0.2.2", Some(41000), true, true),
            "Pair: 192.0.2.2:40000\nWireless: 192.0.2.2:41000\nLegacy: 192.0.2.2:5555"
        );
    }
}
