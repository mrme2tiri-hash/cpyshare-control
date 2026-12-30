use std::collections::BTreeMap;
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

fn advertisements<'a>(text: &'a str, service: &'a str) -> impl Iterator<Item = SocketAddr> + 'a {
    let legacy = service == "_adb";
    let marker = format!("{service}._tcp");
    text.lines().filter_map(move |line| {
        let (_, tail) = line.rsplit_once(&marker)?;
        let addr = tail.trim_start_matches(".local").trim_start_matches('.').split_whitespace().next()?.parse::<SocketAddr>().ok()?;
        let ip = addr.ip();
        (addr.port() != 0 && (addr.port() == 5555) == legacy && !ip.is_loopback()
            && !ip.is_unspecified() && !ip.is_multicast()).then_some(addr)
    })
}

pub fn mdns_ports(text: &str, ip: &str, service: &str) -> Vec<u16> {
    let Ok(host) = ip.trim().trim_start_matches('[').trim_end_matches(']').parse::<IpAddr>() else {
        return Vec::new();
    };
    let mut ports: Vec<_> = advertisements(text, service)
        .filter(|addr| addr.ip() == host)
        .map(|addr| addr.port())
        .collect();
    ports.sort_unstable();
    ports.dedup();
    ports
}

pub fn nearby(text: &str) -> std::collections::BTreeSet<IpAddr> {
    advertisements(text, "_adb-tls-pairing")
        .chain(advertisements(text, "_adb-tls-connect"))
        .chain(advertisements(text, "_adb"))
        .map(|addr| addr.ip())
        .collect()
}

// avahi-browse -pr emits resolved services as
// =;interface;protocol;instance;type;domain;hostname;address;port;txt...
fn avahi_services(output: &str) -> String {
    let mut services = String::new();
    for line in output.lines() {
        let fields: Vec<_> = line.splitn(10, ';').collect();
        if fields.len() < 9 || fields[0] != "=" || fields[5] != "local"
            || !matches!(fields[4], "_adb-tls-pairing._tcp" | "_adb-tls-connect._tcp" | "_adb._tcp")
        {
            continue;
        }
        let Ok(ip) = fields[7].parse::<IpAddr>() else { continue };
        let Ok(port) = fields[8].parse::<u16>() else { continue };
        // Never associate an Avahi announcement with an authorized ADB serial.
        services.push_str(&format!("{} {}\n", fields[4], SocketAddr::new(ip, port)));
    }
    services
}

fn avahi() -> String {
    let Some(browser) = ["/usr/bin/avahi-browse", "/bin/avahi-browse"]
        .into_iter()
        .find(|path| std::path::Path::new(path).is_file())
    else {
        return String::new();
    };
    std::thread::scope(|scope| {
        let jobs = ["_adb-tls-connect._tcp", "_adb-tls-pairing._tcp", "_adb._tcp"].map(|kind| {
            scope.spawn(move || {
                let output = std::process::Command::new("/usr/bin/timeout")
                    .args(["--kill-after=1s", "3s", browser, "-prt", kind])
                    .output().ok()?;
                Some(avahi_services(&String::from_utf8_lossy(&output.stdout)))
            })
        });
        jobs.into_iter().filter_map(|job| job.join().ok().flatten()).collect()
    })
}

pub fn services() -> Result<String, String> {
    std::thread::scope(|scope| {
        let browse = scope.spawn(avahi);
        let mut adb = port_adb(&["mdns", "services"]);
        // A newly started ADB daemon can return before the first announcements.
        if adb.as_ref().is_ok_and(|text| nearby(text).is_empty()) {
            std::thread::sleep(std::time::Duration::from_millis(850));
            if let Ok(retry) = port_adb(&["mdns", "services"]) {
                adb = Ok(retry);
            }
        }
        let extra = browse.join().unwrap_or_default();
        if extra.is_empty() {
            adb
        } else {
            Ok(format!("{}\n{extra}", adb.unwrap_or_default()))
        }
    })
}

pub fn unique_port(text: &str, host: &str, service: &str) -> Option<u16> {
    match mdns_ports(text, host, service).as_slice() {
        [one] => Some(*one),
        _ => None,
    }
}

// Tailscale generally does not relay mDNS. Only use its local inventory.
pub fn vpn_peers() -> BTreeMap<IpAddr, String> {
    let output = std::process::Command::new("timeout")
        .args(["2", "tailscale", "status", "--json"])
        .output();
    match output {
        Ok(out) if out.status.success() => android_peers(&out.stdout),
        _ => BTreeMap::new(),
    }
}

fn android_peers(data: &[u8]) -> BTreeMap<IpAddr, String> {
    let mut peers = BTreeMap::new();
    let Ok(status) = serde_json::from_slice::<serde_json::Value>(data) else {
        return peers;
    };
    if status["BackendState"] != "Running" {
        return peers;
    }
    let Some(nodes) = status["Peer"].as_object() else {
        return peers;
    };
    for peer in nodes.values() {
        if peer["Online"] != true
            || !peer["OS"].as_str().is_some_and(|os| os.eq_ignore_ascii_case("android"))
        {
            continue;
        }
        let name: String = peer["HostName"].as_str().unwrap_or_default()
            .chars().filter(|ch| !ch.is_control()).take(48).collect();
        for address in peer["TailscaleIPs"].as_array().into_iter().flatten() {
            if let Some(IpAddr::V4(ip)) = address.as_str().and_then(|s| s.parse().ok())
                && matches!(ip.octets(), [100, 64..=127, _, _])
            {
                peers.insert(IpAddr::V4(ip), if name.is_empty() { "Android".into() } else { name.clone() });
            }
        }
    }
    peers
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_online_android_tailscale_peers_are_suggested() {
        let status = br#"{"BackendState":"Running","Peer":{
            "a":{"OS":"android","Online":true,"HostName":"Phone","TailscaleIPs":["100.111.2.3","fd7a::1","100.128.0.1"]},
            "b":{"OS":"Android","Online":false,"TailscaleIPs":["100.64.1.1"]},
            "c":{"OS":"linux","Online":true,"TailscaleIPs":["100.64.1.2"]}
        }}"#;
        assert_eq!(android_peers(status), BTreeMap::from([("100.111.2.3".parse().unwrap(), "Phone".to_owned())]));
        assert!(android_peers(b"").is_empty());
    }

    #[test]
    fn avahi_supplements_adb_without_mixing_ports() {
        let mut text = avahi_services("=;wifi;IPv4;phone;_adb-tls-connect._tcp;local;phone.local;192.168.8.235;41234;\n\
            =;wifi;IPv4;phone;_adb-tls-pairing._tcp;local;phone.local;192.168.8.235;39876;\n\
            =;wifi;IPv4;tv;_adb._tcp;local;tv.local;192.168.8.236;5555;\n\
            =;wifi;IPv4;other;_http._tcp;local;other.local;192.168.8.237;80;");
        text.push_str("adb-phone _adb-tls-connect._tcp.local. 192.168.8.235:41234");
        assert_eq!(nearby(&text).len(), 2);
        assert_eq!(unique_port(&text, "192.168.8.235", "_adb-tls-connect"), Some(41234));
        assert_eq!(unique_port(&text, "192.168.8.235", "_adb-tls-pairing"), Some(39876));
        assert_eq!(unique_port(&text, "192.168.8.236", "_adb"), Some(5555));
    }

    #[test]
    fn nearby_includes_only_usable_wireless_endpoints() {
        let text = "a _adb-tls-pairing._tcp. 192.0.2.3:33000\n\
            a _adb-tls-connect._tcp192.0.2.3:44000\n\
            b _adb-tls-connect._tcp 192.0.2.2:5555\n\
            c _adb-tls-connect._tcp [2001:db8::1]:40000\n\
            d _adb-tls-connect._tcp 127.0.0.1:43000";
        assert_eq!(nearby(text).len(), 2);
        assert_eq!(unique_port(text, "192.0.2.3", "_adb-tls-pairing"), Some(33000));
        assert_eq!(unique_port(text, "192.0.2.3", "_adb-tls-connect"), Some(44000));
        assert_eq!(unique_port(text, "192.0.2.2", "_adb-tls-connect"), None);
        assert_eq!(unique_port(text, "[2001:db8::1]", "_adb-tls-connect"), Some(40000));
    }

    #[test]
    fn ambiguous_or_expired_advertisements_do_not_autofill() {
        let text = "a _adb-tls-connect._tcp 192.0.2.2:41000\nb _adb-tls-connect._tcp 192.0.2.2:42000";
        assert_eq!(unique_port(text, "192.0.2.2", "_adb-tls-connect"), None);
        assert_eq!(unique_port("", "192.0.2.2", "_adb-tls-connect"), None);
    }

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
    let mdns_result = services();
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
        } else {
            // A USB transport's TLS port is meaningful only on its own addresses.
            let addresses = port_adb(&["-s", serial, "shell", "ip", "-o", "addr", "show"])
                .unwrap_or_default();
            if !addresses.split_whitespace().any(|field| {
                field.split_once('/').and_then(|(ip, _)| ip.parse::<IpAddr>().ok()) == Some(host)
            }) {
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
