//! JNI boundary for Android's VpnService. Startup and shutdown share a serial executor.
//! The UI may query counters concurrently. Never block it on a worker shutdown.
use crate::{config, engine, profiles};
use jni::{
    objects::{JClass, JObject, JString, JValue},
    sys::{jlong, jstring},
    JNIEnv,
};
use serde_json::json;
use std::{
    collections::BTreeSet,
    os::fd::{FromRawFd, OwnedFd},
    ptr,
    sync::{Mutex, MutexGuard},
};

static TUNNEL: Mutex<Option<engine::Running>> = Mutex::new(None);

fn tunnel() -> MutexGuard<'static, Option<engine::Running>> {
    TUNNEL.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

// Only Android network settings are sent to the Java side. Take the host portion
// for interface addresses but the canonical network prefix for each route.
fn plan(cfg: &config::Config) -> String {
    let addresses: Vec<_> = cfg
        .addresses
        .iter()
        .map(|ip| (ip.addr().to_string(), ip.prefix_len()))
        .collect();
    let routes: BTreeSet<_> = cfg
        .peers
        .iter()
        .flat_map(|peer| &peer.allowed)
        .map(|ip| (ip.network().to_string(), ip.prefix_len()))
        .collect();
    json!({
        "addresses": addresses,
        "routes": routes,
        "mtu": cfg.mtu,
        "dns": cfg.dns,
        "search": cfg.search,
        "included": cfg.included,
        "excluded": cfg.excluded,
    })
    .to_string()
}

fn start(
    env: &mut JNIEnv,
    service: &JObject,
    name: &JString,
    ticket: jlong,
) -> Result<(), &'static str> {
    let profile_error = "Не удалось прочитать профиль VPN.";
    let android_error = "Android не смог создать VPN. Проверьте разрешение, адреса и список приложений.";
    let name: String = env.get_string(name).map_err(|_| profile_error)?.into();
    let source = zeroize::Zeroizing::new(profiles::read(&name).map_err(|_| profile_error)?);
    let cfg = config::parse(&source).map_err(|_| "Проверьте настройки профиля VPN.")?;
    drop(source);
    if cfg.addresses.is_empty() || cfg.peers.iter().all(|peer| peer.allowed.is_empty()) {
        return Err("В профиле нужны адрес интерфейса и маршруты AllowedIPs.");
    }
    let settings = env.new_string(plan(&cfg)).map_err(|_| android_error)?;
    let prepared = engine::prepare(cfg, |fd| {
        env.call_method(service, "protect", "(I)Z", &[JValue::Int(fd)])
            .and_then(|v| v.z())
            .unwrap_or(false)
    })
    .map_err(|_| "Не удалось открыть соединение. Проверьте сеть, адрес сервера и порт.")?;
    let fd = env
        .call_method(
            service,
            "establishTun",
            "(Ljava/lang/String;J)I",
            &[JValue::Object(settings.as_ref()), JValue::Long(ticket)],
        )
        .and_then(|value| value.i())
        .map_err(|_| android_error)?;
    if fd < 0 {
        return Err(android_error);
    }
    // SAFETY: establishTun transferred the detached FD on success. From here
    // on exactly one owner closes it, including all failed startup paths.
    let tun = unsafe { OwnedFd::from_raw_fd(fd) };
    let running = prepared.start(tun).map_err(|_| "Не удалось запустить туннель VPN.")?;
    *tunnel() = Some(running);
    Ok(())
}

#[no_mangle]
pub extern "system" fn Java_org_amnezia_awg_rust_AwgService_startNative(
    mut env: JNIEnv,
    service: JObject,
    name: JString,
    ticket: jlong,
) -> jstring {
    match start(&mut env, &service, &name, ticket) {
        Ok(()) => ptr::null_mut(),
        Err(message) => {
            let _ = env.exception_clear();
            env.new_string(message).map_or(ptr::null_mut(), |s| s.into_raw())
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_amnezia_awg_rust_AwgService_stopNative(
    _env: JNIEnv,
    _class: JClass,
) {
    let previous = tunnel().take();
    drop(previous);
}

fn traffic(bytes: u64) -> String {
    let mut value = bytes as f64;
    for unit in ["Б", "КБ", "МБ", "ГБ", "ТБ"] {
        if value < 1024.0 || unit == "ТБ" {
            return if unit == "Б" {
                format!("{bytes} Б")
            } else {
                format!("{value:.1} {unit}").replace('.', ",")
            };
        }
        value /= 1024.0;
    }
    unreachable!()
}

#[no_mangle]
pub extern "system" fn Java_org_amnezia_awg_rust_AwgService_stats(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let Some((rx, tx, true, handshaken)) = tunnel().as_ref().map(|t| t.stats()) else {
        return ptr::null_mut();
    };
    let message = if handshaken {
        format!("Принято {} · Отправлено {}", traffic(rx), traffic(tx))
    } else {
        "Ожидание ответа сервера…".to_owned()
    };
    env.new_string(message).map_or(ptr::null_mut(), |s| s.into_raw())
}

#[cfg(test)]
mod tests {
    use super::{plan, traffic};
    use crate::config::{Config, Peer};
    use serde_json::{json, Value};

    #[test]
    fn android_gets_interface_hosts_and_routes_but_no_peer_or_keys() {
        let cfg = Config {
            private_key: [1; 32],
            addresses: vec!["10.7.0.7/24".parse().unwrap(), "fd00::7/64".parse().unwrap()],
            peers: vec![Peer {
                public_key: [2; 32],
                preshared_key: Some([3; 32]),
                endpoint: "example.invalid:5000".into(),
                allowed: vec![
                    "192.168.1.4/24".parse().unwrap(),
                    "::/0".parse().unwrap(),
                    "192.168.1.0/24".parse().unwrap(),
                ],
                ..Peer::default()
            }],
            mtu: 1370,
            dns: vec!["10.7.0.1".into()],
            search: vec!["lan".into()],
            included: vec!["example.app".into()],
            ..Config::default()
        };
        let actual: Value = serde_json::from_str(&plan(&cfg)).unwrap();
        assert_eq!(actual, json!({
            "addresses": [["10.7.0.7", 24], ["fd00::7", 64]],
            "routes": [["192.168.1.0", 24], ["::", 0]],
            "mtu": 1370,
            "dns": ["10.7.0.1"],
            "search": ["lan"],
            "included": ["example.app"],
            "excluded": []
        }));
    }

    #[test]
    fn counters_use_binary_thresholds_and_russian_decimals() {
        assert_eq!(traffic(0), "0 Б");
        assert_eq!(traffic(1023), "1023 Б");
        assert_eq!(traffic(1536), "1,5 КБ");
        assert_eq!(traffic(2 << 20), "2,0 МБ");
    }
}
