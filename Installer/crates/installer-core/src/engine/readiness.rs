use super::*;
use release_core::runtime_readiness::{wait_for_startup, PROCESS_PROBE, STARTUP_TIMEOUT};

const STOP_APPS: &str = "am force-stop --user 0 ru.big.town.anative && am force-stop --user 0 ru.big.town.restoremode\n";
const SYSTEM_NATIVE: &str = release_core::native_package::VERIFY;

impl Engine {
    pub(super) fn finish_installation(&mut self) -> Result<()> {
        self.restart_loader = false;
        self.step("verify", "Проверка Native, RestoreMode и службы OTA", |engine| {
            engine.maintenance_step(RuntimeStep::Check, Self::verify_installation)
        })?;
        self.step("reboot", "Финальная перезагрузка ГУ", |engine| {
            engine.maintenance_step(RuntimeStep::Reboot, |engine| {
                engine.shell("sync\n")?;
                engine.adb.run(&["reboot"], None, Duration::from_secs(30))?
                    .checked("ADB не принял финальную перезагрузку")?;
                Ok(())
            })
        })
    }

    fn prepare_runtime_registration(&self) -> Result<()> {
        let version = quote(&format!("versionName={}", self.payload.manifest.release_version));
        let system_native = format!(
            "{SYSTEM_NATIVE}\ndumpsys package ru.big.town.anative | awk -v expected={version} '$1 == expected {{ found=1 }} END {{ exit !found }}'\n"
        );
        let is_registered = format!(
            "if (\n{system_native}\n) && [ -n \"$(getprop init.svc.voyahtune_updater)\" ]; then echo READY; fi\n"
        );
        if self.adb.read(&is_registered)? == "READY" {
            return Ok(());
        }

        self.adb.events.emit(
            "runtime-registration-reboot",
            self.adb.step.as_deref(),
            "Перезагружаем ГУ для регистрации системных компонентов",
            json!({}),
        )?;
        let boot_id_command = "cat /proc/sys/kernel/random/boot_id\n";
        let previous_boot = self.adb.read(boot_id_command)?;
        if previous_boot.is_empty() {
            return Err(self.fail("Не удалось определить загрузку Android", "Empty boot identity"));
        }
        self.shell("sync\n")?;
        self.raw(&["reboot"])?.checked("ADB не принял перезагрузку для регистрации компонентов")?;
        self.wait_boot_after(true, Some(&previous_boot))?;
        self.adb.read(&system_native)?;
        Ok(())
    }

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
                "pidof ru.big.town.restoremode; dumpsys activity services ru.big.town.anative; \
                 getprop init.svc.voyahtune_updater; /data/local/bin/voyahtune-updater --health",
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

    fn verify_installation(&mut self) -> Result<()> {
        self.prepare_runtime_registration()?;
        self.application_data("restore", NATIVE)?;
        let launch = self.start_runtime();
        if launch.as_ref().is_err_and(|error| error.code != "ADB_COMMAND_FAILED") {
            return launch;
        }
        if self.repair_native_data()? {
            self.start_runtime()?;
        } else {
            launch?;
        }
        self.verify_startup_and_cleanup()?;
        self.readiness_confirmed = true;
        Ok(())
    }

    fn start_runtime(&self) -> Result<()> {
        self.shell(STOP_APPS)?;
        self.shell("setprop ctl.start voyahtune_updater\n")?;
        self.shell(&format!("request_native_start=1\n{PROCESS_PROBE}"))?;
        Ok(())
    }

    fn verify_startup_and_cleanup(&self) -> Result<()> {
        let probe = format!("check_updater=1\n{PROCESS_PROBE}");
        let deadline = Instant::now() + STARTUP_TIMEOUT;
        let result = wait_for_startup(
            deadline,
            |timeout| {
                if self.cancel.load(Ordering::Relaxed) {
                    return Err(Error::new("CANCELLED", "Проверка остановлена"));
                }
                self.adb.read_with_timeout(&probe, timeout)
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
        self.root_sequence(true)?;
        self.runtime_maintenance = Some(RuntimeMaintenance::resume_usb_verification());
        let result = self.finish_installation();
        self.finish_report(result)
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    #[test]
    fn usb_retry_verifies_then_reboots_without_waiting_for_adb() {
        let directory = tempfile::tempdir().unwrap();
        let adb = directory.path().join("adb");
        fs::write(&adb, r#"#!/bin/sh
[ "$1" != -s ] || shift 2
printf '%s\n' "$1" >> "${0%/*}/commands"
case "$1" in
    devices) printf 'List of devices attached\nCAR device\n' ;;
    root|wait-for-device) exit 0 ;;
    reboot) exit 0 ;;
    shell)
        script=$(cat)
        case "$script" in
            *'then echo READY'*) echo READY ;;
            check_updater=*) printf '%s\n' 'updaterHealth={"ok":true,"pid":12}' 'Result: Bundle[{serviceReady=true, settingsReady=true, pid=10}]' 10 11 ;;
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
        let commands = fs::read_to_string(directory.path().join("commands")).unwrap();
        assert_eq!(commands.lines().last(), Some("reboot"));
    }
}
