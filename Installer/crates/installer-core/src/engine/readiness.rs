use super::*;
use release_core::runtime_readiness::{wait_for_startup, PROCESS_PROBE, STARTUP_TIMEOUT};

const STOP_APPS: &str = "am force-stop --user 0 ru.big.town.anative && am force-stop --user 0 ru.big.town.restoremode\n";
const SYSTEM_NATIVE: &str = release_core::native_package::VERIFY;

impl Engine {
    pub(super) fn finish_installation(&mut self) -> Result<()> {
        self.restart_loader = false;
        self.step(
            "reboot",
            "Перезагрузка ГУ и ожидание Android",
            |engine| {
                let previous_boot = engine.adb.read("cat /proc/sys/kernel/random/boot_id\n")?;
                if previous_boot.is_empty() {
                    return Err(engine.fail(
                        "Не удалось определить загрузку Android",
                        "Empty boot identity",
                    ));
                }
                engine.shell("sync\n")?;
                engine.maintenance_step(RuntimeStep::Reboot, |engine| {
                    engine
                        .raw(&["reboot"])?
                        .checked("ADB не принял перезагрузку ГУ")?;
                    Ok(())
                })?;
                engine.wait_boot_after(true, Some(&previous_boot))
            },
        )?;
        self.check_installed_runtime()
    }

    fn check_installed_runtime(&mut self) -> Result<()> {
        self.step(
            "verify",
            "Проверка Native, RestoreMode и службы OTA",
            |engine| engine.maintenance_step(RuntimeStep::Check, Self::verify_installation),
        )
    }

    fn verify_native_version(&self) -> Result<()> {
        let version = quote(&format!(
            "versionName={}",
            self.payload.manifest.release_version
        ));
        let script = format!(
            "{SYSTEM_NATIVE}\ndumpsys package ru.big.town.anative | awk -v expected={version} '$1 == expected {{ found=1 }} END {{ exit !found }}'\n"
        );
        self.adb.read(&script)?;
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
        self.verify_native_version()?;
        self.application_data("restore", NATIVE)?;
        let launch = self.start_runtime();
        if launch
            .as_ref()
            .is_err_and(|error| error.code != "ADB_COMMAND_FAILED")
        {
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
        let deadline = Instant::now() + STARTUP_TIMEOUT;
        let result = wait_for_startup(
            deadline,
            |timeout| {
                if self.cancel.load(Ordering::Relaxed) {
                    return Err(Error::new("CANCELLED", "Проверка остановлена"));
                }
                self.adb.read_with_timeout(PROCESS_PROBE, timeout)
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
        let result = self.check_installed_runtime();
        self.finish_report(result)
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    fn test_engine(directory: &Path) -> Engine {
        let adb = directory.join("adb");
        fs::write(
            &adb,
            r#"#!/bin/sh
set -eu
cd "${0%/*}"
[ "$1" != -s ] || shift 2
case "$1" in
    devices) printf 'List of devices attached\nCAR device\n' ;;
    root|wait-for-device) exit 0 ;;
    reboot)
        echo reboot >> activity
        touch rebooting
        [ ! -f lost-ack ] ;;
    shell)
        script=$(cat)
        case "$script" in
            *'sys.boot_completed'*'boot_id'*)
                if [ -f stale-boot ]; then
                    rm stale-boot
                elif [ -f rebooting ]; then
                    echo new > boot
                fi
                cat boot ;;
            'cat /proc/sys/kernel/random/boot_id') cat boot ;;
            *'versionName='*)
                pm() { echo package:/system/priv-app/Native/Native.apk; }
                dumpsys() {
                    printf '%s\n' 'flags=[ SYSTEM ]' 'privateFlags=[ PRIVILEGED ]'
                    printf 'versionName=%s\n' "$(cat version)"
                }
                eval "$script" ;;
            health=*)
                echo "health $(cat boot)" >> activity
                printf '%s\n' 'updaterHealth={"ok":true,"pid":12}' 'Result: Bundle[{serviceReady=true, settingsReady=true, pid=10}]' 10 11 ;;
        esac ;;
    *) exit 1 ;;
esac
"#,
        )
        .unwrap();
        fs::set_permissions(&adb, fs::Permissions::from_mode(0o755)).unwrap();
        fs::write(directory.join("version"), "4.9.0").unwrap();
        let payload = Payload {
            root: directory.canonicalize().unwrap(),
            manifest: serde_json::from_value(json!({
                "schema": 1, "infrastructure": "unified", "product": "VoyahTune",
                "releaseVersion": "4.9.0", "buildRevision": "test", "artifacts": []
            }))
            .unwrap(),
        };
        Engine::new(
            &adb,
            payload,
            "CAR",
            &directory.join("logs"),
            Arc::new(|_| {}),
            Arc::new(AtomicBool::new(false)),
        )
        .unwrap()
    }

    fn finish_after_copy(engine: &mut Engine) -> Result<()> {
        let mut maintenance = RuntimeMaintenance::new(RuntimeOperation::UsbInstall);
        for step in [
            RuntimeStep::Block,
            RuntimeStep::Stop,
            RuntimeStep::Copy,
            RuntimeStep::Cleanup,
        ] {
            maintenance.execute(step, || Ok::<_, Error>(()))?;
        }
        engine.runtime_maintenance = Some(maintenance);
        engine.finish_installation()
    }

    #[test]
    fn usb_install_verifies_only_after_the_new_boot() {
        let directory = tempfile::tempdir().unwrap();
        let mut engine = test_engine(directory.path());
        fs::write(directory.path().join("boot"), "old").unwrap();
        fs::write(directory.path().join("stale-boot"), "").unwrap();
        finish_after_copy(&mut engine).unwrap();

        let activity = fs::read_to_string(directory.path().join("activity")).unwrap();
        let mut events = activity.lines();
        assert_eq!(events.next(), Some("reboot"));
        assert_eq!(events.next(), Some("health new"));
        assert!(events.all(|event| event == "health new"));
        assert!(engine.readiness_confirmed);
    }

    #[test]
    fn usb_disconnect_during_reboot_does_not_request_a_recovery_reboot() {
        let directory = tempfile::tempdir().unwrap();
        let mut engine = test_engine(directory.path());
        fs::write(directory.path().join("boot"), "old").unwrap();
        fs::write(directory.path().join("lost-ack"), "").unwrap();

        assert!(finish_after_copy(&mut engine).is_err());
        assert_eq!(
            fs::read_to_string(directory.path().join("activity")).unwrap(),
            "reboot\n"
        );
        assert!(!engine.readiness_confirmed);
        assert!(!engine.runtime_maintenance.unwrap().reboot_required());
    }

    #[test]
    fn usb_install_rejects_a_stale_native_after_one_reboot() {
        let directory = tempfile::tempdir().unwrap();
        let mut engine = test_engine(directory.path());
        fs::write(directory.path().join("boot"), "old").unwrap();
        fs::write(directory.path().join("version"), "4.8.0").unwrap();
        assert!(finish_after_copy(&mut engine).is_err());
        assert_eq!(
            fs::read_to_string(directory.path().join("activity")).unwrap(),
            "reboot\n"
        );
        assert!(!engine.readiness_confirmed);
        assert!(!engine.runtime_maintenance.unwrap().reboot_required());
    }

    #[test]
    fn usb_retry_verifies_the_running_system_without_reboot() {
        let directory = tempfile::tempdir().unwrap();
        let mut engine = test_engine(directory.path());
        fs::write(directory.path().join("boot"), "new").unwrap();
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
        let activity = fs::read_to_string(directory.path().join("activity")).unwrap();
        assert!(activity.starts_with("health new\n"));
        assert!(activity.lines().all(|event| event == "health new"));
    }
}
