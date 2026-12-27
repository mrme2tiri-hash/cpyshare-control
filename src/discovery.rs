use crate::profiles;
use std::collections::BTreeMap;
use std::io;
use std::process::Command;

#[derive(Clone, Debug, Default)]
pub struct DiscoveredDevice {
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

pub fn scan() -> io::Result<Vec<DiscoveredDevice>> {
    let store = profiles::with_store(|store| Ok(store.clone()))?;
    let listed = adb(&["devices", "-l"])?;
    let mdns = adb(&["mdns", "services"]).unwrap_or_default();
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

    for device in devices.values_mut() {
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

    Ok(devices.into_values().collect())
}

#[cfg(test)]
mod tests {
    use super::*;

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
