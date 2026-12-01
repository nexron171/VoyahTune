use super::*;
use release_core::runtime_readiness::{wait_for_startup, PROCESS_PROBE, STARTUP_TIMEOUT};

impl Engine {
    fn readiness_progress(&self, message: &str, deadline: Instant) -> Result<()> {
        let remaining = deadline.saturating_duration_since(Instant::now());
        self.adb.events.emit(
            "readiness-progress",
            Some("verify"),
            message,
            json!({"deadlineUnixMs": chrono::Utc::now().timestamp_millis() + remaining.as_millis() as i64}),
        )
    }

    fn readiness_diagnostics(&self) {
        for (name, command) in [
            ("logcat.txt", "logcat -b main -b system -b crash -d -t 400"),
            (
                "native-data.txt",
                concat!(include_str!("native_data_probe.sh"), "\nprobe_native_data\n", "ls -ldZ /data/user/0/ru.big.town.anative /data/user_de/0/ru.big.town.anative; \
                 dumpsys package ru.big.town.anative; \
                 dumpsys activity exit-info ru.big.town.anative"),
            ),
            (
                "services.txt",
                "pidof ru.big.town.restoremode; \
                 dumpsys activity services ru.big.town.anative",
            ),
        ] {
            let output = self.adb.shell(command, Duration::from_secs(6));
            let text = match output {
                Ok(text) => text,
                Err(error) => error.to_string(),
            };
            let _ = fs::write(self.operation.dir.join(name), text);
        }
    }

    pub(super) fn verify_installation(&self) -> Result<()> {
        self.prepare_native_data()?;
        self.application_data("restore", NATIVE)?;
        self.verify_startup_and_cleanup()
    }

    fn verify_startup_and_cleanup(&self) -> Result<()> {
        self.ignore(&format!("request_native_start=1\n{PROCESS_PROBE}"));
        let deadline = Instant::now() + STARTUP_TIMEOUT;
        let result = wait_for_startup(
            deadline,
            |timeout| {
                if self.cancel.load(Ordering::Relaxed) {
                    return Err(Error::new("CANCELLED", "Проверка остановлена"));
                }
                self.adb.shell(PROCESS_PROBE, timeout)
            },
            |message| self.readiness_progress(message, deadline),
        );
        if let Err(error) = result {
            if error.code == "READINESS_UNCONFIRMED" {
                self.readiness_progress(
                    "Время проверки истекло. Собираем диагностический отчёт",
                    deadline,
                )?;
                self.readiness_diagnostics();
            }
            return Err(error);
        }
        for package in [NATIVE, RESTORE] {
            self.application_data("cleanup", package)?;
        }
        Ok(())
    }

    pub fn verify_installed(&mut self, request: Request) -> Result<()> {
        if !request.confirmed
            || request.action != Action::Install
            || request.serial != self.adb.serial.as_deref().unwrap_or("")
        {
            return Err(Error::new(
                "VERIFICATION_NOT_ALLOWED",
                "Нет подтверждённой установки",
            ));
        }
        self.adb.require_single()?;
        let result = self.step(
            "verify",
            "Проверка запуска Native и RestoreMode",
            |engine| {
                engine.root_sequence(true)?;
                engine.verify_startup_and_cleanup()
            },
        );
        self.finish_report(result)
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    #[test]
    fn usb_retry_records_success_with_only_native_and_restoremode_running() {
        let directory = tempfile::tempdir().unwrap();
        let adb = directory.path().join("adb");
        fs::write(&adb, r#"#!/bin/sh
[ "$1" != -s ] || shift 2
case "$1" in
    devices) printf 'List of devices attached\nCAR device\n' ;;
    root|wait-for-device) exit 0 ;;
    shell)
        content() { echo 'Result: Bundle[{serviceReady=true, settingsReady=true, pid=10}]'; }
        pidof() { case "$*" in '-s ru.big.town.anative') echo 10 ;; '-s ru.big.town.restoremode') echo 11 ;; *) return 1 ;; esac; }
        script=$(cat)
        case "$script" in
            *application_data_action=*cleanup*) exit 0 ;;
            *) eval "$script" ;;
        esac ;;
    *) exit 1 ;;
esac
"#).unwrap();
        fs::set_permissions(&adb, fs::Permissions::from_mode(0o755)).unwrap();
        let payload = Payload {
            root: directory.path().canonicalize().unwrap(),
            manifest: serde_json::from_value(json!({
                "schema": 1, "infrastructure": "unified", "product": "VoyahTune",
                "releaseVersion": "4.9.0", "buildRevision": "test", "artifacts": []
            }))
            .unwrap(),
        };
        let mut engine = Engine::new(
            &adb,
            payload,
            "CAR",
            &directory.path().join("logs"),
            Arc::new(|_| {}),
            Arc::new(AtomicBool::new(false)),
        )
        .unwrap();
        engine
            .verify_installed(Request {
                action: Action::Install,
                dns: Dns::Keep,
                restore_turn_sound: false,
                options: Default::default(),
                serial: "CAR".into(),
                inventory_token: String::new(),
                confirmed: true,
            })
            .unwrap();
        let report: serde_json::Value =
            serde_json::from_slice(&fs::read(engine.operation.dir.join("report.json")).unwrap())
                .unwrap();
        assert_eq!(report["success"], true);
        assert_eq!(report["readinessConfirmed"], true);
    }
}
