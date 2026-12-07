use installer_core::{
    adb::{Adb, Output, Transport},
    catalog::{Cache, HttpClient, HttpResponse},
    engine::Engine,
    events::{Event, EventCallback, Events},
    installation_log::{InstallationLog, Status as LogStatus},
    payload::Payload,
    plans::{Action, Dns, Plan, Request},
    recovery, session, Error, Result,
};
use jni::{
    errors::ThrowRuntimeExAndDefault,
    jni_mangle, jni_sig, jni_str,
    objects::{Global, JByteArray, JClass, JObject, JString, JValue},
    EnvUnowned, JavaVM,
};
use serde_json::{json, Value};
use std::{
    io::{self, Read},
    net::{Ipv4Addr, SocketAddr},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    time::{Duration, Instant},
};

static ACTIVE_JOB: Mutex<Option<Arc<AtomicBool>>> = Mutex::new(None);
static LAST_LOG: Mutex<Option<InstallationLog>> = Mutex::new(None);

struct Job(Arc<AtomicBool>);

impl Job {
    fn start() -> Result<Self> {
        let mut active = ACTIVE_JOB.lock().unwrap();
        if active.is_some() {
            return Err(Error::new("BUSY", "Дождитесь завершения текущей операции"));
        }
        let cancel = Arc::new(AtomicBool::new(false));
        *active = Some(cancel.clone());
        Ok(Self(cancel))
    }
}

struct AndroidHttpBody {
    vm: JavaVM,
    response: Global<JObject<'static>>,
}

impl Read for AndroidHttpBody {
    fn read(&mut self, output: &mut [u8]) -> io::Result<usize> {
        self.vm
            .attach_current_thread(|env| -> jni::errors::Result<Option<Vec<u8>>> {
                let result = env
                    .call_method(
                        &self.response,
                        jni_str!("read"),
                        jni_sig!("(I)[B"),
                        &[JValue::Int(output.len().min(i32::MAX as usize) as i32)],
                    )?
                    .l()?;
                if result.is_null() {
                    return Ok(None);
                }
                let array = env.cast_local::<JByteArray>(result)?;
                let bytes = env.convert_byte_array(&array)?;
                env.delete_local_ref(array);
                Ok(Some(bytes))
            })
            .map_err(io::Error::other)
            .and_then(|bytes| {
                let bytes = bytes.ok_or_else(|| io::Error::other("Соединение прервано"))?;
                if bytes.len() > output.len() {
                    return Err(io::Error::other("Данные ответа превышают размер буфера"));
                }
                output[..bytes.len()].copy_from_slice(&bytes);
                Ok(bytes.len())
            })
    }
}

impl Drop for AndroidHttpBody {
    fn drop(&mut self) {
        let _ = self.vm.attach_current_thread(|env| {
            env.call_method(&self.response, jni_str!("close"), jni_sig!(() -> void), &[])?;
            Ok::<_, jni::errors::Error>(())
        });
    }
}

impl HttpClient for AndroidHost {
    fn get(&self, url: &str, headers: &[(&str, &str)]) -> io::Result<HttpResponse> {
        let (descriptor, body) = self.vm.attach_current_thread(|env| {
            let address = env.new_string(url)?;
            let headers = env.new_string(json!(headers).to_string())?;
            let response = env.call_method(
                &self.callback, jni_str!("openHttp"),
                jni_sig!("(Ljava/lang/String;Ljava/lang/String;)Lru/voyahtune/installer/AndroidHttpResponse;"),
                &[JValue::Object(address.as_ref()), JValue::Object(headers.as_ref())],
            )?.l()?;
            let descriptor = env.call_method(&response, jni_str!("describe"), jni_sig!(() -> JString), &[])?.l()?;
            let descriptor = env.cast_local::<JString>(descriptor)?.try_to_string(env)?;
            let body = AndroidHttpBody { vm: env.get_java_vm()?, response: env.new_global_ref(response)? };
            Ok::<_, jni::errors::Error>((descriptor, body))
        }).map_err(io::Error::other)?;
        let descriptor: Value = serde_json::from_str(&descriptor)?;
        if let Some(error) = descriptor["error"].as_str() {
            return Err(io::Error::other(error));
        }
        Ok(HttpResponse {
            status: descriptor["status"].as_u64().unwrap_or_default() as u16,
            content_length: descriptor["length"].as_str().map(str::to_owned),
            content_encoding: descriptor["encoding"].as_str().map(str::to_owned),
            content_range: descriptor["range"].as_str().map(str::to_owned),
            body: Box::new(body),
        })
    }
}

impl Drop for Job {
    fn drop(&mut self) {
        *ACTIVE_JOB.lock().unwrap() = None;
    }
}

struct AndroidHost {
    vm: JavaVM,
    callback: Global<JObject<'static>>,
    cancel: Arc<AtomicBool>,
    log_plan_timings: bool,
}

fn bridge_error(error: impl std::fmt::Display) -> Error {
    Error::new("ANDROID_BRIDGE", "Не удалось выполнить операцию Android").detail(error)
}

impl AndroidHost {
    fn read_logcat(&self, serial: &str, command: &str) -> std::result::Result<String, String> {
        let response = self
            .vm
            .attach_current_thread(|env| {
                let serial = env.new_string(serial)?;
                let command = env.new_string(command)?;
                let response = env
                    .call_method(
                        &self.callback,
                        jni_str!("readLogcat"),
                        jni_sig!("(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"),
                        &[
                            JValue::Object(serial.as_ref()),
                            JValue::Object(command.as_ref()),
                        ],
                    )?
                    .l()?;
                env.cast_local::<JString>(response)?.try_to_string(env)
            })
            .map_err(|error| error.to_string())?;
        let response: Value = serde_json::from_str(&response).map_err(|error| error.to_string())?;
        response["output"]
            .as_str()
            .map(str::to_owned)
            .ok_or_else(|| {
                response["error"]
                    .as_str()
                    .unwrap_or("Logcat недоступен")
                    .to_owned()
            })
    }

    fn post_log(&self, url: &str, key: &str, body: &[u8]) -> std::result::Result<(), String> {
        let response = self
            .vm
            .attach_current_thread(|env| {
                let url = env.new_string(url)?;
                let key = env.new_string(key)?;
                let body = env.byte_array_from_slice(body)?;
                let response = env
                    .call_method(
                        &self.callback,
                        jni_str!("postLog"),
                        jni_sig!("(Ljava/lang/String;Ljava/lang/String;[B)Ljava/lang/String;"),
                        &[
                            JValue::Object(url.as_ref()),
                            JValue::Object(key.as_ref()),
                            JValue::Object(body.as_ref()),
                        ],
                    )?
                    .l()?;
                env.cast_local::<JString>(response)?.try_to_string(env)
            })
            .map_err(|error| error.to_string())?;
        if response.is_empty() {
            Ok(())
        } else {
            Err(response)
        }
    }

    fn send_event(&self, event: Value) {
        let _ = self.vm.attach_current_thread(|env| {
            let message = env.new_string(event.to_string())?;
            env.call_method(
                &self.callback,
                jni_str!("onCoreEvent"),
                jni_sig!((JString) -> void),
                &[JValue::Object(message.as_ref())],
            )?;
            Ok::<_, jni::errors::Error>(())
        });
    }

    fn time_plan_step<T>(&self, step: &str, work: impl FnOnce() -> T) -> T {
        let started = Instant::now();
        let result = work();
        self.send_event(json!({
            "kind": "plan-timing",
            "data": {"step": step, "durationMs": started.elapsed().as_millis()},
        }));
        result
    }

    fn call(&self, request: Value, input: Option<&[u8]>, timeout: Duration) -> Result<Value> {
        if self.cancel.load(Ordering::Acquire) {
            return Err(Error::new("CANCELLED", "Операция остановлена"));
        }

        let response = self
            .vm
            .attach_current_thread(|env| {
                let command = env.new_string(request.to_string())?;
                let data = input
                    .map(|bytes| env.byte_array_from_slice(bytes))
                    .transpose()?
                    .unwrap_or_default();
                let millis = i64::try_from(timeout.as_millis()).unwrap_or(i64::MAX);
                let output = env
                    .call_method(
                        &self.callback,
                        jni_str!("runAdb"),
                        jni_sig!("(Ljava/lang/String;[BJ)Ljava/lang/String;"),
                        &[
                            JValue::Object(command.as_ref()),
                            JValue::Object(data.as_ref()),
                            JValue::Long(millis),
                        ],
                    )?
                    .l()?;
                let output = env.cast_local::<JString>(output)?;
                output.try_to_string(env)
            })
            .map_err(bridge_error)?;
        if self.cancel.load(Ordering::Acquire) {
            return Err(Error::new("CANCELLED", "Операция остановлена"));
        }
        let output: Value = serde_json::from_str(&response)?;
        if let Some(message) = output["message"].as_str() {
            return Err(Error::new(
                output["error"].as_str().unwrap_or("ADB_IO"),
                message,
            ));
        }
        Ok(output)
    }
}

impl Transport for AndroidHost {
    fn run(
        &self,
        serial: Option<&str>,
        args: &[&str],
        input: Option<&[u8]>,
        timeout: Duration,
        retry_safe: bool,
    ) -> Result<Output> {
        let run = || {
            self.call(
                json!({"serial":serial,"args":args,"retrySafe":retry_safe}),
                input,
                timeout,
            )
        };
        let result = match (self.log_plan_timings, args.first()) {
            (true, Some(command)) => self.time_plan_step(&format!("adb {command}"), run),
            _ => run(),
        }?;
        Ok(Output {
            code: result["code"].as_i64().unwrap_or(-1) as i32,
            stdout: result["stdout"]
                .as_str()
                .unwrap_or_default()
                .replace('\r', ""),
            stderr: result["stderr"]
                .as_str()
                .unwrap_or_default()
                .replace('\r', ""),
        })
    }

    fn qnx_relay(&self, serial: &str) -> Result<(SocketAddr, String)> {
        let result = self.call(
            json!({"serial":serial,"args":["open-qnx"]}),
            None,
            Duration::from_secs(8),
        )?;
        let port = result["port"]
            .as_u64()
            .and_then(|port| u16::try_from(port).ok())
            .filter(|port| *port > 0)
            .ok_or_else(|| Error::new("QNX_TRANSPORT", "Не удалось открыть транспорт приборки"))?;
        let token = text(&result, "token")?.to_owned();
        Ok((SocketAddr::from((Ipv4Addr::LOCALHOST, port)), token))
    }
}

fn text<'a>(request: &'a Value, key: &str) -> Result<&'a str> {
    request[key]
        .as_str()
        .filter(|value| !value.is_empty())
        .ok_or_else(|| Error::new("INVALID_REQUEST", "Не заполнен параметр операции").detail(key))
}

fn selected_payload(payload: Payload) -> Result<Value> {
    Ok(json!({
        "version": payload.manifest.release_version,
        "digest": payload.identity()?,
        "path": payload.root,
    }))
}

fn selected_payload_path(request: &Value) -> Option<&Path> {
    request["payloadPath"]
        .as_str()
        .filter(|path| !path.is_empty())
        .map(Path::new)
}

fn install_payload_path(request: &Value) -> Result<&Path> {
    selected_payload_path(request)
        .ok_or_else(|| Error::new("PAYLOAD_REQUIRED", "Выберите релиз или локальный ZIP"))
}

fn payload_for(root: &Path, request: &Value, serial: &str, action: Action) -> Result<Payload> {
    if action == Action::Install {
        return Payload::open(install_payload_path(request)?);
    }
    let saved = recovery_root(root, serial);
    if let Ok(bytes) = std::fs::read(saved.join("current.json")) {
        if let Ok(digest) = serde_json::from_slice::<String>(&bytes) {
            if digest.len() == 64 && digest.bytes().all(|byte| byte.is_ascii_hexdigit()) {
                if let Ok(payload) = Payload::open(&saved.join(digest)) {
                    return Ok(payload);
                }
            }
        }
    }
    let path =
        selected_payload_path(request).or_else(|| request["removerPath"].as_str().map(Path::new));
    match path {
        Some(path) => Payload::open(path),
        None => builtin_remover(root),
    }
}

fn builtin_remover(root: &Path) -> Result<Payload> {
    let payload = root.join("builtin-remover");
    let common = payload.join("common");
    std::fs::create_dir_all(&common)?;
    std::fs::write(
        common.join("dns-helper.sh"),
        include_bytes!("../../../../Packaging/installer/common/dns-overlay-device.sh"),
    )?;
    std::fs::write(
        common.join("init.logcat.original.sh"),
        include_bytes!("../../../../Packaging/system/init.logcat.original.sh"),
    )?;
    Payload::open(&payload)
}

fn recovery_root(root: &Path, serial: &str) -> PathBuf {
    let key: String = serial
        .as_bytes()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect();
    root.join("recovery").join(key)
}

fn event_callback(host: Arc<AndroidHost>, log: Option<InstallationLog>) -> EventCallback {
    Arc::new(move |event: &Event| {
        if let Some(log) = &log {
            let _ = log.event(event);
        }
        if let Ok(value) = serde_json::to_value(event) {
            host.send_event(value);
        }
    })
}

fn perform(operation: &str, root: &Path, request: &Value, host: Arc<AndroidHost>) -> Result<Value> {
    let temp = root.join("tmp");
    std::fs::create_dir_all(&temp)?;
    let _ = tempfile::env::override_temp_dir(&temp);
    let cache = Cache {
        root: root.join("downloads"),
    };
    let adb = Adb::from_transport(host.clone(), Events::quiet());
    let on_progress =
        |progress| host.send_event(json!({"kind":"payload-progress","data":progress}));

    match operation {
        "upload-logs" => {
            let log =
                LAST_LOG.lock().unwrap().clone().ok_or_else(|| {
                    Error::new("LOG_NOT_FOUND", "Журнал текущей сессии недоступен")
                })?;
            let result = log.upload_snapshot()?.upload_using(
                |url, key, body| host.post_log(url, key, body),
                |progress| host.send_event(json!({"kind":"log-upload","data":progress})),
            )?;
            Ok(serde_json::to_value(result)?)
        }
        "catalog" => {
            let state = cache
                .state_with_http(host.as_ref(), request["refresh"].as_bool().unwrap_or(true))?;
            let mut display = serde_json::to_value(&state)?;
            if let Some(entries) = display["catalog"]["releases"].as_array_mut() {
                for (release, entry) in state.catalog.releases.iter().zip(entries) {
                    if let Err(error) = release.require_installer_version(&state.installer_version)
                    {
                        entry["incompatibility"] = json!(error.message);
                        entry["installerUpdates"] = json!(state
                            .catalog
                            .installer_updates(&release.requirements, "android"));
                    }
                }
            }
            Ok(display)
        }
        "settings" => Ok(serde_json::to_value(cache.catalog_settings()?)?),
        "set-address" => Ok(serde_json::to_value(
            cache.save_catalog_url(text(request, "address")?)?,
        )?),
        "devices" => Ok(serde_json::to_value(adb.devices()?)?),
        "download" => {
            let version = text(request, "version")?;
            let catalog = cache.state(false)?;
            let release = catalog
                .catalog
                .releases
                .iter()
                .find(|release| release.version == version)
                .ok_or_else(|| {
                    Error::new("RELEASE_NOT_FOUND", "Релиз отсутствует в текущем каталоге")
                })?;
            let mut selected = selected_payload(cache.download_with_http(
                host.as_ref(),
                release,
                request["refresh"].as_bool().unwrap_or(false),
                &host.cancel,
                &on_progress,
            )?)?;
            selected["catalogVersion"] = json!(release.version);
            Ok(selected)
        }
        "import" => selected_payload(cache.import(
            Path::new(text(request, "path")?),
            &host.cancel,
            &on_progress,
        )?),
        "select-cached" => selected_payload(Payload::open(Path::new(text(request, "path")?))?),
        "delete-cached" => {
            cache.remove(Path::new(text(request, "path")?))?;
            Ok(Value::Null)
        }
        "plan" => {
            let serial = text(request, "serial")?;
            let action: Action = serde_json::from_value(request["action"].clone())?;
            let payload = host.time_plan_step("load payload", || match action {
                // The shared planner verifies the payload before querying ADB.
                Action::Install => Payload::load(install_payload_path(request)?),
                Action::Remove => payload_for(root, request, serial, action),
            })?;
            let adb = adb.with_device(serial)?;
            let plan = host.time_plan_step("verify payload and build plan", || match action {
                Action::Install => session::install_plan_with_device_checks(&adb, &payload, Dns::Keep),
                Action::Remove => session::plan_with_adb(&adb, &payload, action, Dns::Keep),
            })?;
            let mut plan = serde_json::to_value(plan)?;
            if action == Action::Remove {
                plan["cunbaRestorationAvailable"] =
                    json!(installer_core::cunba_recovery::restoration_available(&adb)
                        .unwrap_or_default());
            }
            Ok(plan)
        }
        "disable-cunba" | "disable-voyahtweaks" => {
            let serial = text(request, "serial")?;
            let confirmed = request["confirmed"].as_bool().unwrap_or(false);
            let _retained = cache.retain_for_operation()?;
            let payload = payload_for(root, request, serial, Action::Install)?;
            let logs = root.join("operations");
            let callback = event_callback(host.clone(), None);
            if operation == "disable-cunba" {
                Ok(serde_json::to_value(
                    installer_core::cunba_recovery::disable_with_adb(
                        adb, &payload, serial, confirmed, &logs, callback,
                    )?,
                )?)
            } else {
                Ok(serde_json::to_value(
                    installer_core::voyahtweaks_recovery::disable_with_adb(
                        adb, &payload, serial, confirmed, &logs, callback,
                    )?,
                )?)
            }
        }
        "apply" | "verify" => {
            let mut plan: Plan = serde_json::from_value(request["plan"].clone())?;
            let choices: Request = serde_json::from_value(request["choices"].clone())?;
            if plan.request.serial != choices.serial
                || plan.request.action != choices.action
                || !choices.confirmed
            {
                return Err(Error::new(
                    "PLAN_CHANGED",
                    "Сначала подтвердите найденный автомобиль и план",
                ));
            }
            let serial = plan.request.serial.clone();
            let _retained = cache.retain_for_operation()?;
            let payload = payload_for(root, request, &serial, choices.action)?;
            let digest = payload.identity()?;
            if plan.payload_sha256 != digest {
                return Err(Error::new(
                    "PAYLOAD_CHANGED",
                    "Релиз изменился. Проверьте автомобиль заново",
                ));
            }
            plan.set_options(choices.options)?;
            plan.set_turn_sound_restore(choices.restore_turn_sound);
            plan.request = choices.clone();
            if operation == "apply" && choices.action == Action::Install {
                let saved = recovery_root(root, &serial);
                payload.save_removal(&saved.join(&digest))?;
                recovery::write_json(&saved.join("current.json"), &digest)?;
            }

            host.send_event(json!({"kind":"plan-confirmed","data":{"plan":plan}}));
            let release = json!({"version":payload.manifest.release_version,
                "infrastructure":payload.manifest.infrastructure,"payloadSha256":digest});
            let collector = host.clone();
            let delivery = host.clone();
            let journal = InstallationLog::begin_connected(
                &root.join("installation-sessions"),
                Some(release),
                &serial,
                move |serial, command| collector.read_logcat(serial, command),
                move |url, key, body| delivery.post_log(url, key, body),
            )?;
            let mut operation_report = None;
            let outcome = (|| {
                journal.metadata(
                    None,
                    Some(match choices.dns {
                        Dns::Keep => "keep",
                        Dns::On => "on",
                        Dns::Off => "off",
                    }),
                )?;
                journal.record("user_choice", "operation-confirmed", None, None,
                    json!({"action":choices.action,"options":choices.options,
                        "restoreTurnSound":choices.restore_turn_sound,"restoreCunba":request["restoreCunba"]}))?;
                let callback = event_callback(host.clone(), Some(journal.clone()));
                let mut engine = Engine::with_adb(
                    adb,
                    payload,
                    &serial,
                    &root.join("operations"),
                    callback,
                    host.cancel.clone(),
                )?;
                operation_report = Some(engine.operation.dir.join("report.json"));
                engine.restore_cunba = request["restoreCunba"].as_bool().unwrap_or(false);
                recovery::write_json(&engine.operation.dir.join("plan.json"), &plan)?;
                if operation == "verify" {
                    engine.verify_installed(choices)?;
                } else {
                    engine.run(choices)?;
                }
                Ok(json!({"reportPath":engine.operation.dir.join("report.json")}))
            })();
            let (status, reason) = match &outcome {
                Ok(_) => (LogStatus::Success, None),
                Err(error) => (LogStatus::Error, serde_json::to_value(error).ok()),
            };
            journal.finish(status, reason)?;
            let log_path = journal.directory().join("logs.jsonl");
            *LAST_LOG.lock().unwrap() = Some(journal);
            host.send_event(json!({"kind":"log-available","data":{
                "logPath":log_path,"reportPath":operation_report.filter(|path| path.is_file())
            }}));
            outcome
        }
        _ => Err(Error::new("INVALID_REQUEST", "Неизвестная операция")),
    }
}

#[jni_mangle("ru.voyahtune.installer.NativeInstaller")]
pub fn invoke<'caller>(
    mut unowned: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    root: JString<'caller>,
    operation: JString<'caller>,
    request: JString<'caller>,
    callback: JObject<'caller>,
) -> JString<'caller> {
    unowned
        .with_env(|env| {
            let operation = operation.try_to_string(env)?;
            let document = request.try_to_string(env)?;
            let result = if operation == "engineering-code" {
                (|| {
                    let request: Value = serde_json::from_str(&document)?;
                    let code =
                        installer_core::engineering_menu::calculate(request["date"].as_str())?;
                    Ok(serde_json::to_value(code)?)
                })()
            } else {
                let root = root.try_to_string(env)?;
                let vm = env.get_java_vm()?;
                let callback = env.new_global_ref(callback)?;
                (|| {
                    let job = Job::start()?;
                    let request = serde_json::from_str(&document)?;
                    let host = Arc::new(AndroidHost {
                        vm,
                        callback,
                        cancel: job.0.clone(),
                        log_plan_timings: operation == "plan",
                    });
                    perform(&operation, Path::new(&root), &request, host)
                })()
            };
            env.new_string(match result {
                Ok(value) => json!({"ok":true,"value":value}).to_string(),
                Err(error) => json!({"ok":false,"error":error}).to_string(),
            })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[jni_mangle("ru.voyahtune.installer.NativeInstaller")]
pub fn cancel(_unowned: EnvUnowned<'_>, _class: JClass<'_>) {
    if let Some(cancel) = ACTIVE_JOB.lock().unwrap().as_ref() {
        cancel.store(true, Ordering::Release);
    }
}
