use crate::{pairing_fields, profiles};
use std::collections::BTreeMap;
use std::io;
use std::process::Command;

#[derive(Clone, Debug, Default)]
pub struct DiscoveredDevice {
    pub nearby_ip: Option<String>,
    pub identity: String,
    pub model: String,
    pub usb: String,
    pub wireless: String,
    pub legacy: String,
    pub transports: Vec<String>,
    pub saved_name: Option<String>,
}

fn adb(args: &[&str]) -> io::Result<String> {
    let output = Command::new("timeout")
        .arg("6")
        .arg(crate::adb_path())
        .args(args)
        .output()?;
    if !output.status.success() {
        return Err(io::Error::other(
            String::from_utf8_lossy(&output.stderr).trim().to_string(),
        ));
    }
    Ok(String::from_utf8_lossy(&output.stdout).trim().to_string())
}

fn mdns_address(line: &str) -> Option<String> {
    let (_, tail) = line.split_once("._tcp")?;
    let address = tail.split_whitespace().next()?;
    address.parse::<std::net::SocketAddr>().ok()?;
    Some(address.to_string())
}

// Only use a connect advertisement for the exact authorized service.
// Similar serial numbers and temporary pairing ports can coexist on the LAN.
fn wireless_address(services: &str, transport: &str) -> Option<String> {
    let name = transport.split("._adb-").next()?;
    services.lines().find_map(|line| {
        let (instance, _) = line.split_once("_adb-tls-connect._tcp")?;
        if instance.trim().trim_end_matches('.') != name {
            return None;
        }
        mdns_address(line)
    })
}

fn property(transport: &str, key: &str) -> String {
    adb(&["-s", transport, "shell", "getprop", key]).unwrap_or_default()
}

fn include_nearby(devices: &mut Vec<DiscoveredDevice>, services: &str) {
    for ip in pairing_fields::nearby(services) {
        let host = ip.to_string();
        let wireless = pairing_fields::unique_port(services, &host, "_adb-tls-connect")
            .map(|port| std::net::SocketAddr::new(ip, port).to_string())
            .unwrap_or_default();
        let legacy = if pairing_fields::unique_port(services, &host, "_adb").is_some()
            && pairing_fields::mdns_ports(services, &host, "_adb-tls-connect").is_empty()
            && pairing_fields::mdns_ports(services, &host, "_adb-tls-pairing").is_empty()
        {
            std::net::SocketAddr::new(ip, 5555).to_string()
        } else {
            String::new()
        };
        if devices.iter().any(|d| (!wireless.is_empty() && d.wireless == wireless)
            || (!legacy.is_empty() && d.legacy == legacy)) {
            continue;
        }
        // An advertisement provides an address, never proof of device identity.
        devices.push(DiscoveredDevice {
            nearby_ip: Some(host),
            wireless,
            legacy,
            ..Default::default()
        });
    }
}

fn authorized_list(list: io::Result<String>, services: &str) -> io::Result<String> {
    match list {
        Err(_) if !pairing_fields::nearby(services).is_empty() => Ok(String::new()),
        other => other,
    }
}

pub fn scan() -> io::Result<Vec<DiscoveredDevice>> {
    let store = profiles::with_store(|store| Ok(store.clone()))?;
    let listed = adb(&["devices", "-l"]);
    let mdns = pairing_fields::services().unwrap_or_default();
    let peers = pairing_fields::vpn_peers();
    let listed = if peers.is_empty() {
        authorized_list(listed, &mdns)?
    } else {
        listed.unwrap_or_default()
    };
    let mut devices: BTreeMap<String, DiscoveredDevice> = BTreeMap::new();

    for line in listed.lines().skip(1) {
        let parts: Vec<&str> = line.split_whitespace().collect();
        if parts.len() < 2 || parts[1] != "device" {
            continue;
        }
        let transport = parts[0];
        let is_usb = parts.iter().any(|part| part.starts_with("usb:"));
        let address = if transport.parse::<std::net::SocketAddr>().is_ok() {
            Some(transport.to_string())
        } else {
            wireless_address(&mdns, transport)
        };

        let mut identity = property(transport, "ro.serialno");
        if identity.is_empty() {
            identity = property(transport, "ro.boot.serialno");
        }
        if identity.is_empty() && is_usb {
            identity = transport.to_string();
        }
        if identity.is_empty() {
            identity = format!("unresolved:{transport}");
        }

        let model = property(transport, "ro.product.model");
        let device = devices
            .entry(identity.clone())
            .or_insert_with(|| DiscoveredDevice {
                identity,
                model,
                ..Default::default()
            });

        device.transports.push(transport.to_string());
        if is_usb {
            device.usb = transport.to_string();
        }
        if let Some(address) = address {
            if address
                .parse::<std::net::SocketAddr>()
                .is_ok_and(|addr| addr.port() == 5555)
            {
                device.legacy = address;
            } else {
                device.wireless = address;
            }
        }
    }

    let mut devices: Vec<_> = devices.into_values().collect();
    include_nearby(&mut devices, &mdns);
    for (ip, name) in peers {
        let host = ip.to_string();
        if devices.iter().any(|d| {
            d.nearby_ip.as_ref() == Some(&host)
                || [&d.wireless, &d.legacy].iter().any(|addr| {
                    addr.parse::<std::net::SocketAddr>().is_ok_and(|a| a.ip() == ip)
                })
        }) {
            continue;
        }
        devices.push(DiscoveredDevice {
            nearby_ip: Some(host),
            model: name,
            ..Default::default()
        });
    }
    for device in &mut devices {
        device.saved_name = store
            .devices
            .iter()
            .find(|saved| {
                let usb = saved.settings.get("USB").map(String::as_str).unwrap_or("");
                if !usb.is_empty() && (usb == device.identity || usb == device.usb) {
                    return true;
                }
                [
                    "WIFI",
                    "WIRELESS_ADDR",
                    "LEGACY_ADDR",
                    "LAST_CONNECT",
                    "LAST_WIFI",
                ]
                .iter()
                .filter_map(|key| saved.settings.get(*key))
                .filter(|address| !address.is_empty())
                .any(|address| {
                    address == &device.wireless
                        || address == &device.legacy
                        || device.transports.contains(address)
                })
            })
            .map(|saved| saved.name.clone());
    }

    Ok(devices)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn failed_adb_list_only_blocks_discovery_without_advertisements() {
        let failed = || Err(io::Error::other("ADB unavailable"));
        assert!(authorized_list(failed(), "").is_err());
        assert_eq!(authorized_list(failed(), "_adb-tls-connect._tcp 192.168.8.235:42002").unwrap(), "");
    }

    #[test]
    fn nearby_before_authorization() {
        let mut devices = Vec::new();
        let services = "a _adb-tls-pairing._tcp 192.168.8.235:37001\n\
                        a _adb-tls-connect._tcp 192.168.8.235:42002\n\
                        b _adb-tls-pairing._tcp 192.168.8.236:37003";
        include_nearby(&mut devices, services);
        assert_eq!(devices.len(), 2);
        assert_eq!(devices[0].nearby_ip.as_deref(), Some("192.168.8.235"));
        assert_eq!(devices[0].wireless, "192.168.8.235:42002");
        assert!(devices[1].wireless.is_empty());
    }

    #[test]
    fn legacy_never_overrides_wireless_debugging() {
        let mut devices = Vec::new();
        include_nearby(&mut devices, "a _adb._tcp 192.0.2.1:5555\nb _adb._tcp 192.0.2.2:5555\nb _adb-tls-pairing._tcp 192.0.2.2:39000");
        assert_eq!(devices[0].legacy, "192.0.2.1:5555");
        assert!(devices[1].legacy.is_empty());
    }

    #[test]
    fn authorized_endpoint_is_not_duplicated() {
        let mut devices = vec![DiscoveredDevice {
            wireless: "192.168.8.235:42002".into(),
            ..Default::default()
        }];
        include_nearby(&mut devices, "a _adb-tls-connect._tcp 192.168.8.235:42002");
        assert_eq!(devices.len(), 1);
        assert!(devices[0].nearby_ip.is_none());
    }

    #[test]
    fn discovery_ignores_prefixes_and_pairing_ports() {
        let services = "adb-12 _adb-tls-connect._tcp 192.0.2.10:41000\nadb-1 _adb-tls-pairing._tcp 192.0.2.11:41001\nadb-1 _adb-tls-connect._tcp 192.0.2.11:41002";
        assert_eq!(
            wireless_address(services, "adb-1._adb-tls-connect._tcp").as_deref(),
            Some("192.0.2.11:41002")
        );
        assert_eq!(wireless_address(services, "adb"), None);
    }

    #[test]
    fn parses_compact_mdns_line() {
        assert_eq!(
            mdns_address("adb-example-sample_adb-tls-connect._tcp192.0.2.17:40123"),
            Some("192.0.2.17:40123".into())
        );
    }

    #[test]
    fn parses_spaced_mdns_line() {
        assert_eq!(
            mdns_address("adb-example _adb-tls-connect._tcp 192.0.2.17:40123"),
            Some("192.0.2.17:40123".into())
        );
    }
}
