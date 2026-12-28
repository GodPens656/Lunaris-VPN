use crate::{
    engine::{Engine, Host, Log},
    Result,
};
use jni::{
    objects::{JObject, JString},
    sys::{jboolean, jstring},
    JNIEnv,
};
use serde_json::{json, Value};
use std::{path::PathBuf, sync::Arc};
use tokio::{runtime::Runtime, sync::OnceCell};

static ENGINE: OnceCell<Arc<Engine>> = OnceCell::const_new();

fn runtime() -> Result<&'static Runtime> {
    static RUNTIME: std::sync::OnceLock<Result<Runtime>> = std::sync::OnceLock::new();
    RUNTIME
        .get_or_init(|| Runtime::new().map_err(|_| "Не удалось запустить бэкенд.".into()))
        .as_ref()
        .map_err(Clone::clone)
}

#[cfg(windows)]
async fn engine(path: PathBuf, assets: PathBuf, log: Log, lite: bool) -> Result<Arc<Engine>> {
    let path = std::env::var_os("LUNARIS_DATA_DIR")
        .map(PathBuf::from)
        .unwrap_or(path);
    let assets = std::env::var_os("LUNARIS_ASSETS_DIR")
        .map(PathBuf::from)
        .unwrap_or(assets);
    let host: Arc<dyn Host> =
        Arc::new(crate::windows::WindowsHost::new(path.clone(), assets, log.clone()).await?);
    Engine::new_with_edition(path, host, log, lite).await
}

#[cfg(target_os = "android")]
fn android_host(env: &JNIEnv, bridge: JObject) -> Result<Arc<dyn Host>> {
    let vm = env.get_java_vm().map_err(|_| "Android JVM недоступна.")?;
    let bridge = env
        .new_global_ref(bridge)
        .map_err(|_| "Android VPN-служба недоступна.")?;
    let call = Arc::new(move |method: &str, args: Value| -> Result<Value> {
        let run = || -> jni::errors::Result<String> {
            let mut env = vm.attach_current_thread()?;
            env.with_local_frame(8, |env| {
                let result = (|| {
                    let method = env.new_string(method)?;
                    let args = env.new_string(args.to_string())?;
                    let output = env
                        .call_method(
                            bridge.as_obj(),
                            "call",
                            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                            &[(&method).into(), (&args).into()],
                        )?
                        .l()?;
                    let output = JString::from(output);
                    let text = env.get_string(&output)?;
                    Ok(text.into())
                })();
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_clear();
                }
                result
            })
        };
        let reply = run().map_err(|_| "Android VPN-служба недоступна.")?;
        let reply: Value = serde_json::from_str(&reply)
            .map_err(|_| "Android VPN-служба вернула некорректный ответ.")?;
        match reply["error"].as_str() {
            Some(error) => Err(error.into()),
            None => Ok(reply["ok"].clone()),
        }
    });
    Ok(Arc::new(crate::engine::AndroidHost { call }))
}

fn read(env: &mut JNIEnv, value: &JString) -> Result<String> {
    env.get_string(value)
        .map(Into::into)
        .map_err(|_| "Не удалось прочитать запрос приложения.".into())
}

fn reply(env: &JNIEnv, result: Result<Value>) -> jstring {
    let value = match result {
        Ok(value) => json!({"ok": value}),
        Err(error) => json!({"error": error}),
    };
    env.new_string(value.to_string())
        .map_or(std::ptr::null_mut(), JString::into_raw)
}

#[no_mangle]
pub extern "system" fn Java_dev_sever_client_NativeEngine_initializeEdition(
    mut env: JNIEnv,
    _object: JObject,
    data: JString,
    assets: JString,
    _bridge: JObject,
    lite: jboolean,
) -> jstring {
    let lite = lite != 0;
    let result = (|| {
        let data = PathBuf::from(read(&mut env, &data)?);
        let assets = PathBuf::from(read(&mut env, &assets)?);
        #[cfg(target_os = "android")]
        let host = android_host(&env, _bridge)?;
        let engine = runtime()?.block_on(ENGINE.get_or_try_init(|| async {
            let log: Log = Arc::new(std::sync::Mutex::new(Default::default()));
            #[cfg(windows)]
            return engine(data, assets, log, lite).await;
            #[cfg(target_os = "android")]
            {
                let _ = assets;
                Engine::new_with_edition(data, host, log, lite).await
            }
        }))?;
        Ok(runtime()?.block_on(engine.snapshot()))
    })();
    reply(&env, result)
}

#[no_mangle]
pub extern "system" fn Java_dev_sever_client_NativeEngine_dispatch(
    mut env: JNIEnv,
    _object: JObject,
    method: JString,
    args: JString,
) -> jstring {
    let result = (|| {
        let method = read(&mut env, &method)?;
        let args = serde_json::from_str(&read(&mut env, &args)?)
            .map_err(|_| "Некорректные параметры запроса приложения.")?;
        let engine = ENGINE.get().ok_or("Бэкенд ещё не запущен.")?;
        runtime()?.block_on(engine.dispatch(&method, args))
    })();
    reply(&env, result)
}

#[no_mangle]
pub extern "system" fn Java_dev_sever_client_NativeEngine_runBackgroundCommand(
    _env: JNIEnv,
    _object: JObject,
) -> jboolean {
    #[cfg(windows)]
    return (crate::windows::guardian_from_args() || crate::windows::import_from_args()).into();
    #[cfg(target_os = "android")]
    return 0;
}

#[cfg(windows)]
#[no_mangle]
pub extern "system" fn Java_dev_sever_client_NativeEngine_desktopDataDirectory(
    env: JNIEnv,
    _object: JObject,
) -> jstring {
    env.new_string(crate::windows::application_data_dir().to_string_lossy())
        .map_or(std::ptr::null_mut(), JString::into_raw)
}
