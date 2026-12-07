//! Application orchestration shared by the GUI and library integration tests.
use crate::{
    adb::Adb,
    events::Events,
    inventory::{self, InspectionScope},
    payload::Payload,
    plans::{self, Action, Dns, Plan},
    vehicle_options, Result,
};
use std::{path::Path, time::Duration};

pub fn plan(
    adb_path: &Path,
    payload: &Payload,
    serial: &str,
    action: Action,
    dns: Dns,
) -> Result<Plan> {
    plan_with_events(adb_path, payload, serial, action, dns, Events::quiet())
}

pub fn plan_with_events(
    adb_path: &Path,
    payload: &Payload,
    serial: &str,
    action: Action,
    dns: Dns,
    events: Events,
) -> Result<Plan> {
    let adb = Adb::new(adb_path, events)?.with_device(serial)?;
    plan_with_adb(&adb, payload, action, dns)
}

pub fn plan_with_adb(adb: &Adb, payload: &Payload, action: Action, dns: Dns) -> Result<Plan> {
    prepare_plan(adb, payload, action, dns, action.into())
}

pub fn install_plan_with_device_checks(adb: &Adb, payload: &Payload, dns: Dns) -> Result<Plan> {
    prepare_plan(adb, payload, Action::Install, dns, InspectionScope::Device)
}

fn prepare_plan(
    adb: &Adb,
    payload: &Payload,
    action: Action,
    dns: Dns,
    scope: InspectionScope,
) -> Result<Plan> {
    if action != Action::Remove && payload.manifest.removal_only {
        return Err(crate::Error::new(
            "PAYLOAD_REQUIRED",
            "Выберите релиз для установки",
        ));
    }
    payload.verify()?;
    adb.require_single()?;
    if action == Action::Remove {
        // Removal inspects protected recovery files before offering restore options.
        for args in [&["root"][..], &["wait-for-device"][..], &["root"][..]] {
            let _ = adb.run(args, None, Duration::from_secs(20));
        }
    }
    let mut plan = plans::plan(
        inventory::diagnose_with_scope(adb, payload, scope),
        payload,
        action,
        dns,
    )?;
    if action == Action::Install {
        match vehicle_options::available(adb) {
            Ok(available) => plan.oem_options_available = available,
            Err(error) => plan.warnings.push(format!(
                "Дополнительные настройки автомобиля недоступны: {}",
                error.message
            )),
        }
    }
    Ok(plan)
}
