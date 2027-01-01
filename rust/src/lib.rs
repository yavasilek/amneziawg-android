//! AmneziaWG for Android. Java owns only the Android framework entry points.
mod config;
mod engine;
mod profiles;
mod ui;
mod vpn;

use jni::{
    objects::{JByteArray, JClass, JString},
    sys::{jbyteArray, jstring},
    JNIEnv,
};
use serde_json::{json, Value};
use zeroize::Zeroizing;

fn handle(env: &mut JNIEnv, input: &JString, bytes: &JByteArray) -> Result<Value,String> {
    let err = "Не удалось прочитать запрос.";
    let input: String = env.get_string(input).map_err(|_| err)?.into();
    let request = serde_json::from_str(&input).map_err(|_| err)?;
    let data = if bytes.is_null() { Vec::new() } else {
        if env.get_array_length(bytes).map_err(|_| err)? as usize > profiles::MAX_BYTES {
            return Err("Файл больше 8 МиБ.".into());
        }
        env.convert_byte_array(bytes).map_err(|_| err)?
    };
    ui::dispatch(&request, &Zeroizing::new(data))
}

#[no_mangle]
pub extern "system" fn Java_org_amnezia_awg_rust_MainActivity_dispatch(
    mut env: JNIEnv, _: JClass, request: JString, data: JByteArray
) -> jstring {
    let reply = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| handle(&mut env, &request, &data)))
        .unwrap_or_else(|_| Err("Не удалось обработать профиль.".into()))
        .unwrap_or_else(|error| json!({"type":"error","text":error}));
    env.new_string(reply.to_string()).map_or(std::ptr::null_mut(), |s| s.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_org_amnezia_awg_rust_MainActivity_exportZip(
    env: JNIEnv, _: JClass
) -> jbyteArray {
    profiles::export().ok().and_then(|data| env.byte_array_from_slice(&Zeroizing::new(data)).ok())
        .map_or(std::ptr::null_mut(), |a| a.into_raw())
}
