//! Reversible isolation of the inspected VoyahTweaks loader.
use crate::{
    adb::Adb,
    events::{EventCallback, Events},
    payload::Payload,
    recovery::{self, Operation},
    voyahtweaks, Error, Result,
};
use serde::Serialize;
use serde_json::json;
use std::{
    path::Path,
    thread,
    time::{Duration, Instant},
};

const SCRIPT: &str = include_str!("voyahtweaks_recovery.sh");
const CLEAN_STARTUP: &str = include_str!("../../../../Packaging/system/init.logcat.original.sh");
const SYSTEM_ACCESS: &str = include_str!("cunba_system_access.sh");
const STARTUP_BACKUP: &str = include_str!("startup_backup.sh");
const JOURNAL: &str = "/data/local/voyahtune-voyahtweaks-recovery";
const COMMAND_TIMEOUT: Duration = Duration::from_secs(35);
const BOOT_TIMEOUT: Duration = Duration::from_secs(180);
const OBSERVATION: Duration = Duration::from_secs(30);

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Outcome {
    pub report_path: String,
}

fn progress(adb: &Adb, message: &str) -> Result<()> {
    adb.events.emit(
        "voyahtweaks-progress",
        Some("voyahtweaks"),
        message,
        json!({}),
    )
}

fn execute(adb: &Adb, action: &str) -> Result<()> {
    // action is selected by the orchestrator, never supplied by the caller.
    adb.shell(
        &format!(
            "action={action}\n{}",
            SCRIPT
                .replace("__VOYAHTWEAKS_CLEAN_STARTUP__", CLEAN_STARTUP.trim_end())
                .replace("__VOYAHTWEAKS_SYSTEM_ACCESS__", SYSTEM_ACCESS.trim_end())
                .replace("__STARTUP_BACKUP__", STARTUP_BACKUP.trim_end())
        ),
        Duration::from_secs(90),
    )?;
    Ok(())
}

fn root(adb: &Adb) -> Result<()> {
    adb.run(&["root"], None, Duration::from_secs(15))?
        .checked("Не удалось запросить root")?;
    adb.run(&["wait-for-device"], None, COMMAND_TIMEOUT)?
        .checked("ГУ не вернулось по USB")?;
    if adb.shell("id -u", Duration::from_secs(10))? != "0" {
        return Err(Error::new(
            "VOYAHTWEAKS_ROOT_REQUIRED",
            "Для отключения VoyahTweaks нужен root",
        ));
    }
    Ok(())
}

fn verify(adb: &Adb, previous_boot: &str) -> Result<()> {
    observe_boot(adb, previous_boot)
}

fn observe_boot(adb: &Adb, previous_boot: &str) -> Result<()> {
    progress(adb, "Ожидаем новую загрузку Android")?;
    let deadline = Instant::now() + BOOT_TIMEOUT;
    let mut stable: Option<(String, Instant)> = None;
    while Instant::now() < deadline {
        let sample = (|| {
            root(adb)?;
            let identity = adb.shell(
                "set -e\n[ \"$(getprop sys.boot_completed)\" = 1 ]\nservice check activity | grep -q ': found'\nservice check package | grep -q ': found'\ncat /proc/sys/kernel/random/boot_id\nfor name in system_server com.qinggan.app.launcher; do\n pid=$(pidof \"$name\"); [ -n \"$pid\" ]; cat /proc/$pid/stat; done",
                Duration::from_secs(10),
            )?;
            if identity.lines().next() == Some(previous_boot) || identity.lines().count() != 3 {
                return Err(Error::new(
                    "VOYAHTWEAKS_BOOT_PENDING",
                    "Полная перезагрузка ещё не подтверждена",
                ));
            }
            let output = adb.shell(
                &format!("VOYAHTWEAKS_RECOVERY_VERIFY=1\n{}", voyahtweaks::PROBE),
                Duration::from_secs(20),
            )?;
            if output.trim() != "VOYAHTWEAKS_CLEAR" {
                return Err(Error::new(
                    "VOYAHTWEAKS_STILL_ACTIVE",
                    "После перезагрузки обнаружены компоненты VoyahTweaks",
                )
                .detail(output));
            }
            // /proc/stat includes counters; only PID and process start time identify a generation.
            let identity = identity
                .lines()
                .enumerate()
                .map(|(index, line)| {
                    if index == 0 {
                        return line.to_owned();
                    }
                    let (pid, rest) = line.split_once(' ').unwrap_or_default();
                    let fields = rest
                        .rsplit_once(')')
                        .map(|(_, tail)| tail)
                        .unwrap_or_default();
                    format!(
                        "{}:{}",
                        pid,
                        fields.split_whitespace().nth(19).unwrap_or_default()
                    )
                })
                .collect::<Vec<_>>()
                .join("\n");
            Ok(identity)
        })();
        match sample {
            Ok(identity) => {
                let (old, since) = stable.get_or_insert_with(|| (identity.clone(), Instant::now()));
                if *old != identity {
                    *old = identity;
                    *since = Instant::now();
                }
                if since.elapsed() >= OBSERVATION {
                    return Ok(());
                }
            }
            Err(error) if error.code == "VOYAHTWEAKS_STILL_ACTIVE" => return Err(error),
            Err(_) => stable = None,
        }
        thread::sleep(Duration::from_secs(3));
    }
    Err(Error::new(
        "VOYAHTWEAKS_VERIFY_TIMEOUT",
        "Не удалось подтвердить отсутствие VoyahTweaks и стабильную загрузку Android",
    ))
}

pub fn disable(
    adb_path: &Path,
    payload: &Payload,
    serial: &str,
    confirmed: bool,
    logs: &Path,
    callback: EventCallback,
) -> Result<Outcome> {
    let adb = Adb::new(adb_path, Events::quiet())?;
    disable_with_adb(adb, payload, serial, confirmed, logs, callback)
}

pub fn disable_with_adb(
    adb: Adb,
    payload: &Payload,
    serial: &str,
    confirmed: bool,
    logs: &Path,
    callback: EventCallback,
) -> Result<Outcome> {
    if !confirmed || payload.manifest.removal_only {
        return Err(Error::new(
            "VOYAHTWEAKS_CONSENT_REQUIRED",
            "Подтвердите отключение VoyahTweaks перед установкой VoyahTune",
        ));
    }
    payload.verify()?;
    let operation = Operation::create(serial, logs)?;
    let events = Events::new(
        operation.id.clone(),
        Some(&operation.dir.join("events.jsonl")),
        callback,
    )?;
    let mut adb = adb.with_device(serial)?;
    adb.events = events;
    let result: Result<()> = (|| {
        adb.require_single()?;
        root(&adb)?;
        let state = adb.shell(
            &format!("if [ -d {JOURNAL} ]; then cat {JOURNAL}/state; else echo absent; fi"),
            COMMAND_TIMEOUT,
        )?;
        if state != "absent" {
            // An interrupted operation must restore first; never overwrite its backups.
            if matches!(
                state.as_str(),
                "preparing" | "prepared" | "applying" | "reboot-pending" | "restoring"
            ) {
                progress(
                    &adb,
                    "Восстанавливаем изменения прерванного отключения VoyahTweaks",
                )?;
                execute(&adb, "rollback").map_err(|error| {
                    Error::new(
                        "VOYAHTWEAKS_ROLLBACK_REQUIRED",
                        "Не удалось восстановить VoyahTweaks. Установка заблокирована; восстановите USB-соединение и повторите восстановление.",
                    )
                    .detail(error)
                })?;
            }
            return Err(Error::new(
                "VOYAHTWEAKS_RECOVERY_EXISTS",
                "Сохранена предыдущая операция VoyahTweaks. Установка заблокирована до повторной диагностики.",
            )
            .detail(state));
        }
        match voyahtweaks::check(&adb, COMMAND_TIMEOUT) {
            Err(error) if error.code == "VOYAHTWEAKS_DETECTED" => {}
            Err(error) => return Err(error),
            Ok(()) => {
                return Err(Error::new(
                    "VOYAHTWEAKS_NOT_FOUND",
                    "VoyahTweaks не обнаружен. Выполните новую проверку автомобиля.",
                ))
            }
        }
        progress(
            &adb,
            "Сохраняем состояние VoyahTweaks и проверяем возможность обратимого отключения",
        )?;
        let result: Result<()> = (|| {
            execute(&adb, "prepare")?;
            let boot = adb.shell("cat /proc/sys/kernel/random/boot_id", COMMAND_TIMEOUT)?;
            progress(&adb, "Отключаем автозапуск и изолируем файлы VoyahTweaks")?;
            execute(&adb, "apply")?;
            progress(&adb, "Перезагружаем ГУ для выгрузки внедрённых агентов")?;
            adb.run(&["reboot"], None, Duration::from_secs(15))?
                .checked("Не удалось перезагрузить ГУ")?;
            verify(&adb, &boot)?;
            execute(&adb, "commit")?;
            Ok(())
        })();
        let result: Result<()> = match result {
            Ok(()) => Ok(()),
            Err(error) => {
                progress(
                    &adb,
                    "Отключение не подтверждено. Проверяем необходимость восстановления VoyahTweaks",
                )?;
                let rollback = (|| {
                    root(&adb)?;
                    let present = adb.shell(
                        &format!("[ -d {JOURNAL} ] && echo PRESENT || echo ABSENT"),
                        COMMAND_TIMEOUT,
                    )?;
                    if present == "PRESENT" {
                        execute(&adb, "rollback")?;
                        return Ok(true);
                    }
                    Ok::<_, Error>(false)
                })();
                Err(match rollback {
                    Ok(restored) => Error::new(
                        "VOYAHTWEAKS_DISABLE_FAILED",
                        if restored {
                            "Не удалось отключить VoyahTweaks. Исходные файлы и настройки восстановлены, установка не продолжена."
                        } else {
                            "Не удалось подготовить отключение VoyahTweaks. Файлы и настройки не изменялись, установка не продолжена."
                        },
                    )
                    .detail(error),
                    Err(rollback_error) => Error::new(
                        "VOYAHTWEAKS_ROLLBACK_REQUIRED",
                        "Не удалось завершить откат VoyahTweaks. Установка заблокирована; восстановите USB-соединение и повторите восстановление.",
                    )
                    .detail(format!("Отключение: {error}\nОткат: {rollback_error}")),
                })
            }
        };
        result
    })();
    let report = operation.dir.join("report.json");
    recovery::write_json(
        &report,
        &json!({"operation": "disable-voyahtweaks", "success": result.is_ok(), "error": result.as_ref().err(), "serial": serial}),
    )?;
    adb.events.emit(
        "voyahtweaks-finished",
        Some("voyahtweaks"),
        "Диагностика отключения VoyahTweaks завершена",
        json!({"reportPath": report.to_string_lossy(), "success": result.is_ok()}),
    )?;
    result?;
    Ok(Outcome {
        report_path: report.to_string_lossy().into_owned(),
    })
}
