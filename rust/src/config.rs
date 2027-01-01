//! Android .conf import. Errors may be displayed directly, so never echo a line,
//! an arbitrary field name, or an underlying error containing key material.
use awgtun::amnezia::{Amnezia3Config, U32Range};
use base64::{engine::general_purpose::STANDARD, Engine};
use ipnet::IpNet;
use std::collections::HashSet;
use std::fmt::Write;
use std::net::{IpAddr, SocketAddr};

const DEFAULT_MTU: u16 = 1280;
const MAX_DATAGRAM: usize = 65_507;

// Deliberately no Debug or Serialize for either type.
#[derive(Default)]
pub struct Config {
    pub private_key: [u8; 32],
    pub listen_port: u16,
    pub peers: Vec<Peer>,
    pub awg: Amnezia3Config,
    pub addresses: Vec<IpNet>,
    pub dns: Vec<String>,
    pub search: Vec<String>,
    pub included: Vec<String>,
    pub excluded: Vec<String>,
    pub mtu: u16,
}

#[derive(Default)]
pub struct Peer {
    pub public_key: [u8; 32],
    pub preshared_key: Option<[u8; 32]>,
    pub endpoint: String,
    pub allowed: Vec<IpNet>,
    pub keepalive: Option<u16>,
    pub keepalive_range: Option<U32Range>,
}

type FieldResult<T> = Result<T, &'static str>;

fn key(value: &str) -> FieldResult<[u8; 32]> {
    let mut bytes = [0; 32];
    if value.len() != 44 || !matches!(STANDARD.decode_slice(value, &mut bytes), Ok(32)) {
        return Err("Нужен ключ длиной 32 байта в Base64");
    }
    Ok(bytes)
}

fn network(value: &str) -> FieldResult<IpNet> {
    if value.contains('/') {
        value.parse().map_err(|_| "Проверьте адрес и длину префикса")
    } else {
        value.parse::<IpAddr>().map(IpNet::from).map_err(|_| "Неверный IP-адрес")
    }
}

fn hostname(host: &str) -> bool {
    let host = host.strip_suffix('.').unwrap_or(host);
    host.len() <= 253
        && host.bytes().any(|c| c.is_ascii_alphabetic())
        && host.split('.').all(|part| {
            (1..=63).contains(&part.len())
                && !part.starts_with('-')
                && !part.ends_with('-')
                && part.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
        })
}

// Syntax only. DNS lookup belongs to the connection worker, never to import.
fn endpoint(value: &str) -> bool {
    if let Ok(addr) = value.parse::<SocketAddr>() {
        return addr.port() != 0 && !addr.ip().is_unspecified() && !addr.ip().is_multicast();
    }
    let Some((host, port)) = value.rsplit_once(':') else { return false };
    hostname(host) && port.bytes().all(|b| b.is_ascii_digit()) && port.parse::<u16>().is_ok_and(|p| p != 0)
}

fn interface(cfg: &mut Config, awg: &mut String, name: &str, value: &str) -> FieldResult<()> {
    let list = value.split(',').map(str::trim);
    match name {
        "privatekey" => cfg.private_key = key(value)?,
        "listenport" => cfg.listen_port = value.parse().map_err(|_| "Неверный ListenPort")?,
        "mtu" => {
            cfg.mtu = match value.parse::<u16>().map_err(|_| "Неверный MTU")? {
                0 => DEFAULT_MTU,
                n => n,
            };
        }
        "address" => {
            for item in list {
                let net = network(item)?;
                let ip = net.addr();
                if ip.is_loopback() || ip.is_multicast() || ip.is_unspecified() {
                    return Err("Неподходящий IP-адрес интерфейса");
                }
                cfg.addresses.push(net);
            }
        }
        "dns" => {
            for item in list {
                match item.parse::<IpAddr>() {
                    Ok(ip) if !ip.is_unspecified() && !ip.is_loopback() && !ip.is_multicast() => {
                        cfg.dns.push(ip.to_string());
                    }
                    Err(_) if hostname(item) => cfg.search.push(item.to_owned()),
                    _ => return Err("Проверьте DNS-сервер или домен поиска"),
                }
            }
        }
        "includedapplications" | "excludedapplications" => {
            let target = if name == "includedapplications" { &mut cfg.included } else { &mut cfg.excluded };
            for app in list {
                if app.is_empty() || !app.bytes().all(|c| c.is_ascii_alphanumeric() || matches!(c, b'.' | b'_')) {
                    return Err("Неверное имя пакета Android");
                }
                target.push(app.to_owned());
            }
        }
        // The AWG library accepts UAPI field names and hexadecimal keys.
        "headerprotectionkey" => {
            awg.push_str("header_protection_key=");
            for b in key(value)? {
                let _ = write!(awg, "{b:02x}");
            }
            awg.push('\n');
        }
        "randomtrailers" | "disablecookies" => {
            let param = if name == "randomtrailers" { "random_trailers" } else { "disable_cookies" };
            let bit = match value.to_ascii_lowercase().as_str() {
                "true" | "t" | "1" | "yes" | "on" => 1,
                "false" | "f" | "0" | "no" | "off" => 0,
                _ => return Err("Ожидается значение on или off"),
            };
            let _ = writeln!(awg, "{param}={bit}");
        }
        _ => {
            let param = match name {
                "jc" | "jmin" | "jmax" | "s1" | "s2" | "s3" | "s4"
                | "h1" | "h2" | "h3" | "h4" | "i1" | "i2" | "i3" | "i4" | "i5" => name,
                "contentpaddingaddition" => "content_padding_addition",
                "rekeyaftertime" => "rekey_after_time",
                "rekeytimeout" => "rekey_timeout",
                "rejectaftertime" => "reject_after_time",
                "keepalivetimeout" => "keepalive_timeout",
                "maxhandshakeattempts" => "max_handshake_attempts",
                _ => return Err("Неизвестный параметр в [Interface]"),
            };
            // CPS hexadecimal tags are byte-indexed, so only pass ASCII.
            if !value.is_ascii() {
                return Err("В параметре AmneziaWG недопустимые символы");
            }
            let _ = writeln!(awg, "{param}={value}");
        }
    }
    Ok(())
}

fn peer_field(peer: &mut Peer, name: &str, value: &str) -> FieldResult<()> {
    match name {
        "publickey" => peer.public_key = key(value)?,
        "presharedkey" => {
            let psk = key(value)?;
            peer.preshared_key = (psk != [0; 32]).then_some(psk);
        }
        "endpoint" if endpoint(value) => peer.endpoint = value.to_owned(),
        "endpoint" => return Err("Проверьте имя сервера и порт в Endpoint"),
        "allowedips" => {
            for item in value.split(',') {
                peer.allowed.push(network(item.trim())?.trunc());
            }
        }
        "persistentkeepalive" if value.eq_ignore_ascii_case("off") => {}
        "persistentkeepalive" => {
            let range = U32Range::parse(value).map_err(|_| "Неверный PersistentKeepalive")?;
            if range.hi > u16::MAX as u32 {
                return Err("Слишком большой PersistentKeepalive");
            }
            if range.lo != range.hi {
                peer.keepalive_range = Some(range);
            } else if range.lo != 0 {
                peer.keepalive = Some(range.lo as u16);
            }
        }
        _ => return Err("Неизвестный параметр в [Peer]"),
    }
    Ok(())
}

fn validate(cfg: &mut Config) -> FieldResult<()> {
    if cfg.private_key == [0; 32] || cfg.addresses.is_empty() {
        return Err("В [Interface] нужны PrivateKey и Address");
    }
    if !cfg.included.is_empty() && !cfg.excluded.is_empty() {
        return Err("Нельзя одновременно включать и исключать приложения");
    }
    if cfg.peers.is_empty() {
        return Err("Нет секции [Peer]");
    }
    let mut identities = HashSet::new();
    let mut routes = HashSet::new();
    for peer in &mut cfg.peers {
        if peer.public_key == [0; 32] || peer.endpoint.is_empty() || peer.allowed.is_empty() {
            return Err("В каждом [Peer] нужны PublicKey, Endpoint и AllowedIPs");
        }
        if !identities.insert(peer.public_key) {
            return Err("Повторяется PublicKey сервера");
        }
        peer.allowed.sort_unstable();
        peer.allowed.dedup();
        if peer.allowed.iter().any(|net| !routes.insert(*net)) {
            return Err("Одинаковая сеть AllowedIPs у нескольких серверов");
        }
    }
    let awg = &cfg.awg;
    // Bound the allocations a single untrusted QR code can trigger on the phone.
    let junk = &awg.junk;
    if junk.count > 256 || junk.max_size as usize > MAX_DATAGRAM
        || usize::from(junk.count) * usize::from(junk.max_size) > 1_048_576
        || awg.init_packets.active_chains().any(|c| c.encoded_len_for_init() > MAX_DATAGRAM)
    {
        return Err("Слишком большой объём дополнительных пакетов AmneziaWG");
    }
    let pad = &awg.paddings;
    if cfg.mtu < 68
        || usize::from(pad.s1) + 148 > MAX_DATAGRAM
        || usize::from(pad.s2) + 92 > MAX_DATAGRAM
        || usize::from(pad.s3) + 64 > MAX_DATAGRAM
        || usize::from(pad.s4) + usize::from(cfg.mtu) + 48 > MAX_DATAGRAM
        || awg.content_padding_addition.is_some_and(|r| r.hi > MAX_DATAGRAM as u32)
    {
        return Err("Проверьте MTU и размеры пакетов AmneziaWG");
    }
    Ok(())
}

pub fn parse(text: &str) -> Result<Config, String> {
    if text.len() > 1_048_576 || text.contains('\0') {
        return Err("Файл повреждён или больше 1 МиБ".into());
    }
    let mut cfg = Config { mtu: DEFAULT_MTU, ..Config::default() };
    let mut uapi = zeroize::Zeroizing::new(String::new());
    let mut names = HashSet::new();
    let mut started = false;
    for (index, raw) in text.trim_start_matches('\u{feff}').lines().enumerate() {
        let line = raw.split_once('#').map_or(raw, |(left, _)| left).trim();
        let error = |reason: &str| format!("Строка {}. {reason}", index + 1);
        if line.is_empty() || line.starts_with(';') {
            continue;
        }
        if !started {
            if !line.eq_ignore_ascii_case("[Interface]") {
                return Err(error("Ожидается [Interface]"));
            }
            started = true;
            continue;
        }
        if line.eq_ignore_ascii_case("[Peer]") {
            if cfg.peers.len() >= 256 {
                return Err(error("Слишком много серверов"));
            }
            cfg.peers.push(Peer::default());
            names.clear();
            continue;
        }
        let (name, value) = line.split_once('=').ok_or_else(|| error("Ожидается параметр со знаком ="))?;
        let name = name.trim().to_ascii_lowercase();
        let name = name.as_str();
        let value = value.trim();
        if value.is_empty() || value.contains('\r') {
            return Err(error("Пустое или повреждённое значение"));
        }
        let list = matches!(name, "address" | "dns" | "allowedips" | "includedapplications" | "excludedapplications");
        if !list && !names.insert(name.to_owned()) {
            return Err(error("Параметр указан повторно"));
        }
        if let Some(peer) = cfg.peers.last_mut() {
            peer_field(peer, name, value)
        } else {
            interface(&mut cfg, &mut uapi, name, value)
        }
        .map_err(error)?;
    }
    let _ = writeln!(&mut *uapi, "mtu={}", cfg.mtu);
    cfg.awg = Amnezia3Config::parse(&uapi).map_err(|_| "Проверьте параметры AmneziaWG в [Interface]")?;
    validate(&mut cfg)?;
    Ok(cfg)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn profile(extra: &str) -> String {
        format!(
            "[Interface]\nPrivateKey = {}\nAddress = 10.9.0.2/24, fd00::2\n{extra}\n\
             [Peer]\nPublicKey = {}\nEndpoint = vpn.example:51820\nAllowedIPs = 10.9.0.1/24, ::/0\n",
            STANDARD.encode([1u8; 32]),
            STANDARD.encode([2u8; 32])
        )
    }

    #[test]
    fn android_export_and_host_addresses() {
        let text = profile("DNS=1.1.1.1, corp.example\nDNS=fd00::1\nExcludedApplications=com.example.app");
        let cfg = parse(&format!("\u{feff}{}", text.replace('\n', "\r\n"))).unwrap();
        assert_eq!(cfg.addresses[0].to_string(), "10.9.0.2/24");
        assert_eq!(cfg.addresses[1].to_string(), "fd00::2/128");
        assert_eq!(cfg.peers[0].allowed[0].to_string(), "10.9.0.0/24");
        assert_eq!(cfg.dns, ["1.1.1.1", "fd00::1"]);
        assert_eq!(cfg.search, ["corp.example"]);
        assert_eq!(cfg.excluded, ["com.example.app"]);
        assert_eq!(cfg.mtu, 1280);
        assert_eq!(cfg.awg.mtu, u32::from(cfg.mtu));
    }

    #[test]
    fn translates_awg_three_configuration_and_keepalive_range() {
        let header = STANDARD.encode([4u8; 32]);
        let mut text = profile(&format!(
            "S1=12\nS2=13\nS3=14\nS4=15\nH1=100-200\nI1=<b 0x16><r 4>\n\
             HeaderProtectionKey={header}\nRekeyAfterTime=120-140\nContentPaddingAddition=0-24\n\
             RandomTrailers=yes\nDisableCookies=OFF\nJc=4\nJmin=15\nJmax=28\nMTU=1360"
        ));
        text.push_str("PersistentKeepalive=20-25 # seconds\n");
        let cfg = parse(&text).unwrap();
        assert_eq!(cfg.awg.header_protection_key, Some([4; 32]));
        assert!(cfg.awg.random_trailers && !cfg.awg.disable_cookies);
        assert_eq!(cfg.awg.headers.init.end, 200);
        assert_eq!(cfg.awg.timing_ranges.rekey_after_time.lo, 120);
        assert_eq!(cfg.awg.content_padding_addition.unwrap().hi, 24);
        assert_eq!(cfg.awg.mtu, 1360);
        assert_eq!(cfg.peers[0].keepalive_range.unwrap().hi, 25);
    }

    #[test]
    fn routes_may_nest_but_must_have_unambiguous_owners() {
        let second = format!(
            "[Peer]\nPublicKey={}\nEndpoint=[2001:db8::1]:443\nAllowedIPs=10.9.0.24/32\n",
            STANDARD.encode([3u8; 32])
        );
        let text = profile("") + &second;
        assert_eq!(parse(&text).unwrap().peers.len(), 2);
        assert!(parse(&text.replace("10.9.0.24/32", "10.9.0.0/24")).is_err());
        assert!(parse(&(text + &second)).is_err());
    }

    #[test]
    fn rejects_broken_or_excessive_imports_without_echoing_input() {
        for invalid in [
            "PrivateKey=secret", "HeaderProtectionKey=secret", "I1=<b 0xä01>",
            "S1=65535", "Jc=65535\nJmax=65535", "I1=<r 65535>", "H1=2",
            "IncludedApplications=com.example.a\nExcludedApplications=com.example.b",
            "PostUp=secret", "DNS=999.1.2.3",
        ] {
            let error = parse(&profile(invalid)).err().expect("must reject");
            assert!(!error.contains("secret"));
        }
        assert!(parse(&profile("").replace(":51820", ":0")).is_err());
        assert!(parse(&profile("").replace("10.9.0.2/24", "10.9.0.2/33")).is_err());
    }
}
