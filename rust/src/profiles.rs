//! Profile storage lives under Android's private no-backup directory.
//! Validate a whole batch before one atomic replacement. Never extract ZIP paths.
use crate::config;
use std::{
    collections::BTreeMap,
    fs::{self, OpenOptions},
    io::{Cursor, Read, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    sync::{Mutex, OnceLock},
};
use zeroize::Zeroizing;
use zip::{write::SimpleFileOptions, ZipArchive, ZipWriter};

pub const MAX_BYTES: usize = 8 * 1024 * 1024;
const MAX_COUNT: usize = 256;
const DISK: &str = "Не удалось открыть хранилище профилей.";
const SIZE: &str = "Слишком много данных. Лимит — 256 профилей и 8 МиБ.";
const BAD_ZIP: &str = "Проверьте ZIP. Нужен архив без пароля с файлами .conf.";
const NAME: &str = "Введите название до 80 знаков без / и \\.";
type Map = BTreeMap<String, String>;
static DIR: OnceLock<PathBuf> = OnceLock::new();
static WRITE: Mutex<()> = Mutex::new(());

pub fn init(dir: &str) -> Result<(), String> {
    let path = Path::new(dir);
    if !path.is_absolute() || !path.is_dir() || DIR.get_or_init(|| path.into()) != path {
        return Err(DISK.into());
    }
    Ok(())
}

fn load() -> Result<Map, String> {
    let file = DIR.get().ok_or(DISK)?.join("profiles.json");
    match fs::read(&file) {
        Ok(data) => serde_json::from_slice(&Zeroizing::new(data)).map_err(|_| DISK.to_owned()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Map::new()),
        Err(_) => Err(DISK.into()),
    }
}

fn update(f: impl FnOnce(&mut Map) -> Result<(), String>) -> Result<(), String> {
    let _guard = WRITE.lock().map_err(|_| DISK)?;
    let mut map = load()?;
    f(&mut map)?;
    if map.len() > MAX_COUNT || map.values().map(String::len).sum::<usize>() > MAX_BYTES {
        return Err(SIZE.into());
    }
    let dir = DIR.get().ok_or(DISK)?;
    let tmp = dir.join("profiles.new");
    let mut file = OpenOptions::new().write(true).create(true).truncate(true)
        .mode(0o600).open(&tmp).map_err(|_| DISK)?;
    let data = Zeroizing::new(serde_json::to_vec(&map).map_err(|_| DISK)?);
    file.write_all(&data).and_then(|_| file.sync_all())
        .and_then(|_| fs::rename(&tmp, dir.join("profiles.json"))).map_err(|_| DISK)?;
    Ok(())
}

pub fn read(name: &str) -> Result<String, String> {
    load()?.remove(name).ok_or_else(|| "Профиль не найден.".into())
}

pub fn list() -> Result<Vec<String>, String> {
    let mut names: Vec<_> = load()?.into_keys().collect();
    names.sort_by_cached_key(|n| n.to_lowercase());
    Ok(names)
}

fn valid(name: &str) -> bool {
    !name.is_empty() && name.chars().count() <= 80 && !name.starts_with('.')
        && name.trim() == name
        && !name.chars().any(|c| c.is_control() || matches!(c, '/' | '\\' | ':' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
}

fn unused(map: &Map, name: &str) -> String {
    let base = if valid(name) { name } else { "VPN" };
    if !map.contains_key(base) { return base.to_owned() }
    let short = base.chars().take(70).collect::<String>();
    let mut n = 2;
    while map.contains_key(&format!("{short} ({n})")) { n += 1; }
    format!("{short} ({n})")
}

pub fn save(old: &str, name: &str, conf: &str) -> Result<(), String> {
    if !valid(name) { return Err(NAME.into()) }
    config::parse(conf)?;
    update(|map| {
        if old != name && map.contains_key(name) {
            return Err("Такое имя уже есть. Выберите другое.".into());
        }
        if !old.is_empty() && map.remove(old).is_none() { return Err("Профиль не найден.".into()) }
        map.insert(name.into(), conf.into());
        Ok(())
    })
}

pub fn delete(name: &str) -> Result<(), String> {
    update(|map| {
        map.remove(name).ok_or("Профиль не найден.")?;
        Ok(())
    })
}

fn stem(path: &str) -> &str {
    let file = path.rsplit(['/', '\\']).next().unwrap_or("");
    file.rsplit_once('.').filter(|(_, ext)| ext.eq_ignore_ascii_case("conf"))
        .map_or(file, |(s, _)| s).trim()
}

fn unpack(filename: &str, data: &[u8]) -> Result<Vec<(String, String)>, String> {
    if data.len() > MAX_BYTES { return Err(SIZE.into()) }
    if !data.starts_with(b"PK") {
        let text = std::str::from_utf8(data).map_err(|_| "Нужен файл .conf или .zip.")?;
        config::parse(text)?;
        return Ok(vec![(stem(filename).into(), text.into())]);
    }
    let mut archive = ZipArchive::new(Cursor::new(data)).map_err(|_| BAD_ZIP)?;
    if archive.len() > MAX_COUNT * 2 { return Err(SIZE.into()) }
    let mut entries = Vec::new();
    let mut remaining = MAX_BYTES;
    for i in 0..archive.len() {
        let item = archive.by_index(i).map_err(|_| BAD_ZIP)?;
        if item.is_dir() || !item.name().to_ascii_lowercase().ends_with(".conf")
            || item.name().starts_with("__MACOSX/") { continue }
        if item.enclosed_name().is_none() { return Err(BAD_ZIP.into()) }
        let name = stem(item.name()).to_string();
        let mut conf = String::new();
        let limit = remaining.min(1_048_576);
        item.take(limit as u64 + 1).read_to_string(&mut conf).map_err(|_| BAD_ZIP)?;
        if conf.len() > limit || entries.len() >= MAX_COUNT { return Err(SIZE.into()) }
        remaining -= conf.len();
        config::parse(&conf).map_err(|e| format!("Файл №{} в архиве. {e}", i + 1))?;
        entries.push((name, conf));
    }
    if entries.is_empty() { return Err(BAD_ZIP.into()) }
    Ok(entries)
}

pub fn import(filename: &str, data: &[u8]) -> Result<usize, String> {
    let entries = unpack(filename, data)?;
    let count = entries.len();
    update(|map| {
        for (name, conf) in entries {
            map.insert(unused(map, &name), conf);
        }
        Ok(())
    })?;
    Ok(count)
}

fn pack(map: &Map) -> Result<Vec<u8>, String> {
    let mut archive = ZipWriter::new(Cursor::new(Vec::new()));
    for (name, conf) in map {
        archive.start_file(format!("{name}.conf"), SimpleFileOptions::default())
            .map_err(|_| DISK)?;
        archive.write_all(conf.as_bytes()).map_err(|_| DISK)?;
    }
    Ok(archive.finish().map_err(|_| DISK)?.into_inner())
}

pub fn export() -> Result<Vec<u8>, String> {
    let map = load()?;
    if map.is_empty() { return Err("Нет профилей для экспорта.".into()) }
    pack(&map)
}

#[cfg(test)]
mod tests {
    use super::*;
    const SAMPLE: &str = "[Interface]\nPrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=\nAddress = 10.1.0.2/32\n[Peer]\nPublicKey = AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=\nAllowedIPs=0.0.0.0/0\nEndpoint=192.0.2.1:51820";
    #[test]
    fn archive_round_trip_and_no_overwrite() {
        let map = Map::from([("Офис".to_owned(), SAMPLE.to_owned())]);
        assert_eq!(unpack("vpn.zip", &pack(&map).unwrap()).unwrap(), vec![("Офис".into(), SAMPLE.into())]);
        assert_eq!(unused(&map,"Офис"), "Офис (2)");
        assert!(!valid("../config"));
        assert!(!valid("a\\b"));
        assert!(unpack("bad.zip", b"PKbad").is_err());
    }

    #[test]
    fn batch_fails_before_partial_write() {
        let map = Map::from([("a".to_owned(), SAMPLE.to_owned()), ("b".into(), "bad".into())]);
        assert!(unpack("many.zip", &pack(&map).unwrap()).is_err());
    }
}
