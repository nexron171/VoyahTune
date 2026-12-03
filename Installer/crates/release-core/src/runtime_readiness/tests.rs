use super::*;

fn sample(native: u32, restore: u32) -> String {
    format!(
        r#"updaterHealth={{"ok":true,"pid":20}}
Result: Bundle[{{pid={native}, serviceReady=true, settingsReady=true}}]
{native}
{restore}"#
    )
}

#[test]
fn readiness_requires_a_live_native_service_and_responsive_restoremode() {
    let valid = sample(10, 11);
    assert_eq!(
        RunningProcesses::parse(&valid).unwrap(),
        RunningProcesses {
            native: 10,
            restore: 11,
            updater: 20,
        }
    );
    for invalid in [
        sample(0, 11),
        sample(10, 0),
        valid.replace("pid=10", "pid=99"),
        valid.replace("serviceReady=true", "serviceReady=false"),
        valid.replace("settingsReady=true", "settingsReady=false"),
        valid.replace("settingsReady=true", "error=provider died"),
        valid.replace("Result: Bundle", "Error: Bundle"),
    ] {
        assert!(RunningProcesses::parse(&invalid).is_err(), "{invalid}");
    }
}

#[test]
fn missing_or_restarted_ota_service_prevents_confirmation() {
    let valid = sample(10, 11);
    let (_, applications) = valid.split_once('\n').unwrap();
    assert!(RunningProcesses::parse(applications).is_err());
    let with_updater = |status| format!("updaterHealth={status}\n{applications}");
    for invalid in [
        "",
        "{}",
        r#"{"pid":20,"ok":false}"#,
        r#"{"pid":0,"ok":true}"#,
    ] {
        assert!(RunningProcesses::parse(&with_updater(invalid)).is_err());
    }
    let first = RunningProcesses::parse(&with_updater(r#"{"pid":20,"ok":true}"#)).unwrap();
    let restarted = RunningProcesses::parse(&with_updater(r#"{"pid":21,"ok":true}"#)).unwrap();
    let mut window = ProcessWindow::default();
    let start = Instant::now();
    assert!(!window.observe(first, start));
    assert!(!window.observe(restarted, start + Duration::from_secs(9)));
    assert!(!window.observe(restarted, start + Duration::from_secs(10)));
    assert!(window.observe(restarted, start + Duration::from_secs(19)));
}

#[test]
fn either_restart_or_a_failed_sample_requires_ten_new_seconds() {
    let start = Instant::now();
    for (native, restore) in [(12, 11), (10, 12)] {
        let mut window = ProcessWindow::default();
        let first = || RunningProcesses::parse(&sample(10, 11)).unwrap();
        let restarted = || RunningProcesses::parse(&sample(native, restore)).unwrap();
        assert!(!window.observe(first(), start));
        assert!(!window.observe(first(), start + Duration::from_secs(9)));
        assert!(window.observe(first(), start + Duration::from_secs(10)));
        assert!(!window.observe(restarted(), start + Duration::from_secs(11)));
        assert!(!window.observe(restarted(), start + Duration::from_secs(20)));
        window.reset();
        assert!(!window.observe(restarted(), start + Duration::from_secs(21)));
        assert!(window.observe(restarted(), start + Duration::from_secs(31)));
    }
}

#[test]
fn timeout_and_cancellation_never_confirm_readiness() {
    let timeout = wait_for_startup(Instant::now(), |_| panic!("expired"), |_| Ok(())).unwrap_err();
    assert_eq!(timeout.code, "READINESS_UNCONFIRMED");
    let cancelled = wait_for_startup(
        Instant::now() + STARTUP_TIMEOUT,
        |_| Err(Error::new("CANCELLED", "Остановлено")),
        |_| panic!("cancelled"),
    )
    .unwrap_err();
    assert_eq!(cancelled.code, "CANCELLED");
}

#[cfg(unix)]
#[test]
fn android_probe_starts_native_only_when_needed_and_observes_both_applications() {
    use std::process::Command;

    let probe = PROCESS_PROBE.replace("/data/local/bin/voyahtune-updater", "updater");
    let command = format!(
        r#"
updater() {{
    [ "$1" = --health ] || exit 1
    printf '%s\n' '{{"ok":true,"pid":20}}'
}}
content() {{
    [ "$*" = "call --uri content://ru.big.town.anative.ota --method health" ] || exit 1
    printf '%s\n' "Result: Bundle[{{serviceReady=$SERVICE, settingsReady=true, pid=10}}]"
}}
pidof() {{
    case "$*" in
        '-s ru.big.town.anative') echo 10 ;;
        '-s ru.big.town.restoremode') echo 11 ;;
        *) exit 1 ;;
    esac
}}
am() {{ echo "requested Native start"; }}
{probe}
"#
    );
    let run = |service: &str, request_start: bool| {
        let output = Command::new("/bin/sh")
            .args(["-c", &command])
            .env("SERVICE", service)
            .env(
                "request_native_start",
                if request_start { "1" } else { "0" },
            )
            .output()
            .unwrap();
        assert!(output.status.success());
        String::from_utf8(output.stdout).unwrap()
    };
    assert!(RunningProcesses::parse(&run("true", false)).is_ok());
    assert!(RunningProcesses::parse(&run("false", false)).is_err());
    assert!(run("true", true).is_empty());
    assert_eq!(run("false", true).trim(), "requested Native start");
}
