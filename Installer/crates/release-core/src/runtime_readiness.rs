use crate::{Error, Result};
use serde::Deserialize;
use std::{
    thread,
    time::{Duration, Instant},
};

pub const RUNTIME_READINESS_SCHEMA: u32 = 1;
pub const STARTUP_TIMEOUT: Duration = Duration::from_secs(180);
pub const PROCESS_PROBE: &str =
    include_str!("../../../../Packaging/installer/common/installation-processes.sh");
const STABILITY_WINDOW: Duration = Duration::from_secs(10);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct RunningProcesses {
    native: u32,
    restore: u32,
    updater: Option<u32>,
}

#[derive(Deserialize)]
struct UpdaterHealth {
    ok: bool,
    pid: u32,
}

fn pending(message: impl Into<String>) -> Error {
    Error::new("HEALTH_PENDING", message)
}

impl RunningProcesses {
    fn parse(output: &str) -> Result<Self> {
        let mut lines = output.trim_end().lines();
        let restore = lines
            .next_back()
            .and_then(|line| line.parse().ok())
            .unwrap_or(0);
        let native = lines
            .next_back()
            .and_then(|line| line.parse().ok())
            .unwrap_or(0);
        let updater = lines.clone()
            .find_map(|line| line.strip_prefix("updaterHealth="))
            .map(|report| {
                serde_json::from_str::<UpdaterHealth>(report)
                    .ok()
                    .filter(|health| health.ok && health.pid > 0)
                    .map(|health| health.pid)
                    .ok_or_else(|| pending("Ожидаем ответа root-службы OTA"))
            })
            .transpose()?;
        let health = lines.find_map(|line| {
            line.trim()
                .strip_prefix("Result: Bundle[{")?
                .strip_suffix("}]")
        });
        let field = |key| {
            health?
                .split(", ")
                .filter_map(|entry| entry.split_once('='))
                .find_map(|(name, value)| (name == key).then_some(value))
        };

        if native == 0
            || field("serviceReady") != Some("true")
            || field("pid").and_then(|value| value.parse::<u32>().ok()) != Some(native)
        {
            return Err(pending("Ожидаем службу Native SetModesService"));
        }
        // Native gets settingsReady by calling the RestoreMode settings provider.
        if restore == 0 || field("settingsReady") != Some("true") || field("error").is_some() {
            return Err(pending("Ожидаем ответа RestoreMode"));
        }
        Ok(Self { native, restore, updater })
    }
}

#[derive(Default)]
struct ProcessWindow {
    observation: Option<(RunningProcesses, Instant)>,
}

impl ProcessWindow {
    fn observe(&mut self, processes: RunningProcesses, now: Instant) -> bool {
        if let Some((previous, since)) = &self.observation {
            if *previous == processes {
                return now.duration_since(*since) >= STABILITY_WINDOW;
            }
        }
        self.observation = Some((processes, now));
        false
    }

    fn reset(&mut self) {
        self.observation = None;
    }
}

pub fn wait_for_startup(
    deadline: Instant,
    mut sample: impl FnMut(Duration) -> Result<String>,
    mut progress: impl FnMut(&str) -> Result<()>,
) -> Result<()> {
    let mut window = ProcessWindow::default();
    let mut last_message = String::new();
    let mut last = pending("Ожидаем запуска Native и RestoreMode");
    while let Some(remaining) = deadline.checked_duration_since(Instant::now()) {
        // Both transports use whole seconds for command timeouts.
        if remaining.as_secs() == 0 {
            break;
        }
        let result = sample(remaining.min(Duration::from_secs(6)))
            .and_then(|output| RunningProcesses::parse(&output));
        match result {
            Ok(processes) => {
                let now = Instant::now();
                if now <= deadline && window.observe(processes, now) {
                    return Ok(());
                }
                last = pending(if processes.updater.is_some() {
                    "Наблюдаем 10 секунд за Native, RestoreMode и службой OTA"
                } else {
                    "Наблюдаем 10 секунд за процессами Native и RestoreMode"
                });
            }
            Err(error) if error.code == "CANCELLED" => return Err(error),
            Err(error) => {
                window.reset();
                last = error;
            }
        }
        if last_message != last.message {
            progress(&last.message)?;
            last_message.clone_from(&last.message);
        }
        thread::sleep(
            Duration::from_secs(1).min(deadline.saturating_duration_since(Instant::now())),
        );
    }
    Err(Error::new(
        "READINESS_UNCONFIRMED",
        format!("Готовность не подтверждена: {}", last.message),
    )
    .detail(last)
    .retry("Проверьте подключение и повторите проверку готовности."))
}

#[cfg(test)]
mod tests;
