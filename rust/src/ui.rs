//! Screen composition and action routing. The host maps these nodes to native
//! Android views. Only available content width (after window insets) matters.
use crate::{config, profiles};
use serde_json::{json, Value as V};
use base64::{engine::general_purpose::STANDARD, Engine};
use awgtun::x25519::{PublicKey, StaticSecret};

fn text(value: &str, style: &str) -> V {
    json!({"type":"text", "text":value, "style":style})
}
fn button(title: &str, action: &str, name: &str, style: &str) -> V {
    json!({"type":"button", "text":title, "action":action, "name":name, "style":style})
}
fn group(kind: &str, children: Vec<V>) -> V {
    json!({"type":kind,"children":children})
}
fn flex(mut node: V, weight: usize) -> V {
    node["weight"] = json!(weight);
    node
}
fn caption(label: &str, value: &str) -> V {
    group("field", vec![text(label,"label"), text(value,"value")])
}

fn details(name: &str, busy: bool) -> Result<V, String> {
    let source = zeroize::Zeroizing::new(profiles::read(name)?);
    let cfg = config::parse(&source)?;
    let mut fields = vec![
        text(name, "title"),
        caption("Адрес", &cfg.addresses.iter().map(ToString::to_string).collect::<Vec<_>>().join(", ")),
        caption("Публичный ключ", &STANDARD.encode(PublicKey::from(&StaticSecret::from(cfg.private_key)).as_bytes())),
        caption("MTU", &cfg.mtu.to_string())
    ];
    if !cfg.dns.is_empty() { fields.push(caption("DNS", &cfg.dns.join(", "))); }
    if !cfg.included.is_empty() { fields.push(caption("Только приложения", &cfg.included.join(", "))); }
    if !cfg.excluded.is_empty() { fields.push(caption("Исключены", &cfg.excluded.join(", "))); }
    for peer in &cfg.peers {
        fields.push(caption("Сервер", &peer.endpoint));
        fields.push(caption("Маршруты", &peer.allowed.iter().map(ToString::to_string).collect::<Vec<_>>().join(", ")));
    }
    if busy {
        fields.push(text("Для изменения профиля отключите туннель.", "note"));
        fields.push(button("Отключить","toggle",name,"secondary"));
    } else {
        fields.push(button("Подключить","toggle",name,"primary"));
        fields.push(button("Изменить","edit",name,"secondary"));
        fields.push(button("Удалить","confirm-delete",name,"danger"));
    }
    let mut scroll = group("scroll", vec![group("card",fields)]);
    scroll["details"] = json!(true);
    Ok(scroll)
}

fn panes(width: u64, selected: bool) -> (bool, bool) {
    (!selected || width >= 840, selected)
}

fn screen(request: &V) -> Result<V, String> {
    let names = profiles::list()?;
    let current = arg(request,"active");
    let pending = arg(request,"pending");
    let selected = arg(request,"selected");
    let has_details = names.iter().any(|n| n == selected);
    let (show_list, show_detail) = panes(request["width"].as_u64().unwrap_or(0), has_details);
    let mut header = vec![];
    if has_details { header.push(button("Назад","back","","plain")); }
    header.push(flex(text(if has_details && !show_list { "Профиль" } else { "AmneziaWG" }, "heading"),1));
    header.push(button("Меню","menu","","plain"));
    let mut columns = vec![];
    if show_list {
        let mut list = vec![];
        if names.is_empty() {
            list.push(group("card",vec![
                text("Добавьте первый туннель", "title"),
                text("Выберите файл .conf, перенесите профили из ZIP или отсканируйте QR-код.", "note"),
                button("Импорт из файла или ZIP","file","","secondary"),
                button("Сканировать QR-код","scan","","plain")
            ]));
        } else {
            list.push(text("ТУННЕЛИ","label"));
            for name in &names {
                let on = current == name;
                let starting = pending == name;
                let status = if on { "Туннель включён" } else if starting { "Подключение…" } else { "Отключено" };
                let mut labels = vec![text(name,"name"),text(status,if on || starting {"positive"} else {"note"})];
                if on { labels.push(text(arg(request,"traffic"),"traffic")); }
                let mut row = group("row",vec![
                    flex(group("column",labels),1),
                    json!({"type":"switch","action":"toggle","name":name,"checked":on||starting})
                ]);
                row["action"] = json!("select");
                row["name"] = json!(name);
                row["selected"] = json!(name == selected);
                list.push(row);
            }
        }
        columns.push(flex(group("column",vec![
            flex(group("scroll",vec![group("column",list)]),1),
            button("Добавить туннель","add","","primary"),
        ]), 2));
    }
    if show_detail {
        columns.push(flex(details(selected, current == selected || pending == selected)?,3));
    }
    Ok(json!({"type":"screen","selected":if has_details {selected} else {""},
        "children":[group("bar",header),flex(group("horizontal",columns),1)]}))
}

fn arg<'a>(request: &'a V, key: &str) -> &'a str {
    request[key].as_str().unwrap_or("")
}

fn menu(title: &str, items: &[(&str,&str)]) -> V {
    json!({"type":"menu", "title":title, "items":items})
}

pub fn dispatch(r: &V, data: &[u8]) -> Result<V,String> {
    let op = arg(r,"op");
    let restore = r["restore"].as_bool().unwrap_or(false);
    let name = arg(r,"name");
    let active = arg(r,"active");
    let pending = arg(r,"pending");
    let busy = !name.is_empty() && (name == active || name == pending);
    let refresh = json!({"type":"refresh"});
    if busy && matches!(op,"delete"|"edit"|"reveal"|"save") {
        return Err("Сначала отключите туннель.".into());
    }
    Ok(match op {
        "init" => { profiles::init(arg(r,"dir"))?; refresh }
        "screen" => screen(r)?,
        "select" => json!({"type":"select","name":name}),
        "back" => json!({"type":"select","name":""}),
        "add" => menu("Добавить туннель",&[
            ("Импорт из файла или ZIP","file"),("Сканировать QR-код","scan"),
            ("QR-код из изображения","image"),("Создать вручную","new")]),
        "menu" => menu("AmneziaWG Rust",&[
            ("Добавить туннель","add"),("Добавить плитку быстрых настроек","add-tile"),
            ("Проверить обновления","check-update"),("Экспорт туннелей в ZIP","confirm-export"),
            (if restore {"Отключить восстановление VPN при перезагрузке"} else {"Восстанавливать VPN после перезагрузки"},"restore"),
            ("О приложении","about")]),
        "restore" if !restore => json!({"type":"confirm","action":"enable-restore","title":"Восстанавливать VPN?",
            "text":"Если туннель был включён, приложение попробует запустить его после перезагрузки и разблокировки телефона."}),
        "restore" | "enable-restore" => json!({"type":"restore","enabled":op=="enable-restore",
            "text":if op=="enable-restore" {"Восстановление включено."} else {"Восстановление отключено."}}),
        "toggle" if busy => json!({"type":"stop"}),
        "toggle" if !active.is_empty() || !pending.is_empty() => json!({"type":"confirm","name":name,
            "action":"connect","title":"Переключить туннель?",
            "text":format!("Текущий туннель отключится перед запуском «{name}».")}),
        "connect"|"toggle" => {
            config::parse(&profiles::read(name)?)?;
            json!({"type":"connect","name":name})
        }
        "confirm-delete" => json!({"type":"confirm","name":name,"action":"delete",
            "title":"Удалить профиль?","text":format!("Профиль «{name}» будет удалён с этого устройства.")}),
        "delete" => { profiles::delete(name)?; refresh }
        "edit" => json!({"type":"auth","action":"reveal","name":name}),
        "reveal" => json!({"type":"editor","name":name,"text":profiles::read(name)?}),
        "new" => {
            let private = StaticSecret::random();
            let key = STANDARD.encode(private.to_bytes());
            json!({"type":"editor","name":"","text":format!("[Interface]\nPrivateKey = {key}\nAddress = \n# DNS = \n\n[Peer]\nPublicKey = \nEndpoint = \nAllowedIPs = 0.0.0.0/0, ::/0\nPersistentKeepalive = 25\n")})
        }
        "qr" => {
            let text = arg(r,"text");
            config::parse(text)?;
            json!({"type":"editor","name":"","text":text})
        }
        "save" => {
            let new = arg(r,"new").trim();
            profiles::save(name,new,arg(r,"text"))?;
            json!({"type":"select","name":""})
        }
        "import" => {
            let n = profiles::import(name,data)?;
            json!({"type":"refresh","message":format!("Добавлено профилей — {n}")})
        }
        "confirm-export" => json!({"type":"confirm","action":"auth-export","title":"Экспортировать все профили?",
            "text":"ZIP содержит закрытые ключи без пароля. Сохраните его в надёжном месте и удалите после переноса."}),
        "auth-export" => json!({"type":"auth","action":"export"}),
        "export"|"file"|"image"|"scan"|"about"|"add-tile"|"check-update" => json!({"type":op}),
        _ => return Err("Неизвестное действие.".into())
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn fold_and_resize() {
        for w in [320, 599, 600, 839, 840, 1024, 1418] {
            assert_eq!(panes(w,false),(true,false));
            assert_eq!(panes(w,true),(w>=840,true));
        }
    }
    #[test]
    fn menu_routes_tile_and_update() {
        let menu = dispatch(&json!({"op":"menu"}),&[]).unwrap();
        for op in ["add-tile","check-update"] {
            assert!(menu["items"].as_array().unwrap().iter().any(|i| i[1] == op));
            assert_eq!(dispatch(&json!({"op":op}),&[]).unwrap()["type"],op);
        }
    }
    #[test]
    fn active_profile_is_protected() {
        for op in ["edit","delete","save"] {
            assert!(dispatch(&json!({"op":op,"active":"a","name":"a"}), &[]).is_err());
        }
        assert_eq!(dispatch(&json!({"op":"toggle","pending":"a","name":"a"}),&[]).unwrap()["type"], "stop");
    }
}
