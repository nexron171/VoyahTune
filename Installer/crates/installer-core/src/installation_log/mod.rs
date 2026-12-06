//! Durable installation sessions; device operations keep their independent operation IDs.
mod logcat;
mod spool;
mod transport;

use crate::{events::Event, recovery, Error, Result};
use chrono::Utc;
use fs2::FileExt;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    fs::{self, File, OpenOptions},
    io::{BufReader, Read, Write},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc, Condvar, Mutex,
    },
    thread::{self, JoinHandle},
};

pub fn write_javascript_exception(
    directory: &Path,
    session: Option<&InstallationLog>,
    entry: Value,
) -> Result<()> {
    fs::create_dir_all(directory)?;
    let mut line = serde_json::to_vec(&entry)?;
    line.push(b'\n');
    let mut file = OpenOptions::new()
        .create(true)
        .append(true)
        .open(directory.join("javascript-errors.jsonl"))?;
    file.write_all(&line)?;

    if let Some(session) = session {
        session.record("step", "javascript-exception", None, None, entry)?;
    }
    Ok(())
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum Status {
    InProgress,
    Success,
    Error,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionInfo {
    pub schema_version: u32,
    pub session_id: String,
    pub installer_version: String,
    pub started_at: String,
    pub updated_at: String,
    pub ended_at: Option<String>,
    pub status: Status,
    pub selected_release: Option<Value>,
    pub dns: String,
    pub device_serial: Option<String>,
    pub final_reason: Option<Value>,
    pub vehicle_check_errors: Vec<Value>,
    pub transport: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Record {
    pub session_id: String,
    pub sequence: u64,
    pub timestamp: String,
    pub kind: String,
    pub name: String,
    pub step_id: Option<String>,
    pub operation_id: Option<String>,
    pub data: Value,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Chunk {
    pub schema_version: u32,
    pub session_id: String,
    pub chunk_id: String,
    pub chunk_index: u64,
    pub created_at: String,
    pub final_chunk: bool,
    pub first_sequence: Option<u64>,
    pub last_sequence: Option<u64>,
    pub session: SessionInfo,
    pub logs: Vec<Record>,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct SpoolItem {
    journal_end_offset: u64,
    request: Chunk,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UploadProgress {
    pub uploaded_chunks: usize,
    pub total_chunks: usize,
    pub total_events: u64,
}

pub struct UploadSnapshot {
    directory: PathBuf,
    initial_session: SessionInfo,
    chunks: Vec<PathBuf>,
    progress: UploadProgress,
    request_lock: Arc<Mutex<()>>,
    _lock: File,
}

impl UploadSnapshot {
    pub fn upload(self, progress: impl FnMut(UploadProgress)) -> Result<UploadProgress> {
        transport::upload(self, progress)
    }

    pub fn upload_using(
        self,
        post: impl Fn(&str, &str, &[u8]) -> std::result::Result<(), String>,
        progress: impl FnMut(UploadProgress),
    ) -> Result<UploadProgress> {
        transport::upload_using(self, &post, progress)
    }
}

struct State {
    info: SessionInfo,
    journal: File,
    sequence: u64,
}

struct Shared {
    directory: PathBuf,
    state: Mutex<State>,
    packing: Mutex<spool::Cursor>,
    stopping: AtomicBool,
    wake: Condvar,
    pending_records: Mutex<u64>,
    finish_lock: Mutex<()>,
    sender: mpsc::Sender<transport::Message>,
    delivery: Mutex<Option<JoinHandle<()>>>,
    request_lock: Arc<Mutex<()>>,
    collector: Mutex<Option<JoinHandle<()>>>,
    packer: Mutex<Option<JoinHandle<()>>>,
    _lock: File,
}

#[derive(Clone)]
pub struct InstallationLog(Arc<Shared>);

impl InstallationLog {
    pub fn begin(root: &Path, adb_path: &Path, release: Option<Value>) -> Result<Self> {
        Self::begin_inner(root, Some(adb_path), None, release)
    }

    pub fn begin_local(root: &Path, release: Option<Value>) -> Result<Self> {
        Self::begin_inner(root, None, None, release)
    }

    pub fn begin_connected(
        root: &Path,
        release: Option<Value>,
        serial: &str,
        shell: impl Fn(&str, &str) -> std::result::Result<String, String> + Send + 'static,
        post: impl Fn(&str, &str, &[u8]) -> std::result::Result<(), String> + Send + Sync + 'static,
    ) -> Result<Self> {
        let session = Self::begin_inner(root, None, Some(Arc::new(post)), release)?;
        if let Err(error) = session.bind_device(serial) {
            let _ = session.finish(Status::Error, serde_json::to_value(&error).ok());
            return Err(error);
        }
        *session.0.collector.lock().unwrap() = Some(logcat::start_polling(
            Arc::downgrade(&session.0), serial.to_owned(), shell,
        ));
        Ok(session)
    }

    fn begin_inner(
        root: &Path,
        adb_path: Option<&Path>,
        post: Option<Arc<transport::BackgroundPost>>,
        release: Option<Value>,
    ) -> Result<Self> {
        fs::create_dir_all(root)?;
        let directory = tempfile::Builder::new()
            .prefix("installation-")
            .rand_bytes(24)
            .tempdir_in(root)?
            .keep();
        let id = directory
            .file_name()
            .unwrap()
            .to_string_lossy()
            .into_owned();
        let lock = OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(directory.join("session.lock"))?;
        lock.try_lock_exclusive()?;
        fs::create_dir(directory.join("outbox"))?;
        let now = Utc::now().to_rfc3339();
        let info = SessionInfo {
            schema_version: 1,
            session_id: id,
            installer_version: env!("CARGO_PKG_VERSION").into(),
            started_at: now.clone(),
            updated_at: now,
            ended_at: None,
            status: Status::InProgress,
            selected_release: release,
            dns: "keep".into(),
            device_serial: None,
            final_reason: None,
            vehicle_check_errors: Vec::new(),
            transport: "https".into(),
        };
        recovery::write_json(&directory.join("session.json"), &info)?;
        let journal = OpenOptions::new()
            .create(true)
            .append(true)
            .read(true)
            .open(directory.join("logs.jsonl"))?;
        recovery::write_json(&directory.join("session-request.json"), &info)?;
        let (sender, receiver) = mpsc::channel();
        let request_lock = Arc::new(Mutex::new(()));
        let delivery = if adb_path.is_some() || post.is_some() {
            transport::start(receiver, directory.clone(), info.clone(), request_lock.clone(), post)
        } else {
            None
        };
        let session = Self(Arc::new(Shared {
            directory,
            state: Mutex::new(State {
                info,
                journal,
                sequence: 0,
            }),
            packing: Mutex::new(spool::Cursor::default()),
            stopping: AtomicBool::new(false),
            wake: Condvar::new(),
            pending_records: Mutex::new(0),
            finish_lock: Mutex::new(()),
            sender,
            delivery: Mutex::new(delivery),
            request_lock,
            collector: Mutex::new(None),
            packer: Mutex::new(None),
            _lock: lock,
        }));
        session.record("step", "session-started", None, None, json!({}))?;
        let weak = Arc::downgrade(&session.0);
        *session.0.packer.lock().unwrap() = Some(thread::spawn(move || loop {
            let Some(shared) = weak.upgrade() else {
                break;
            };
            let guard = shared.pending_records.lock().unwrap();
            let mut pending = shared
                .wake
                .wait_while(guard, |count| {
                    *count < spool::MAX_CHUNK_RECORDS as u64
                        && !shared.stopping.load(Ordering::Acquire)
                })
                .unwrap();
            if shared.stopping.load(Ordering::Acquire) {
                break;
            }
            *pending %= spool::MAX_CHUNK_RECORDS as u64;
            drop(pending);
            if let Err(error) = InstallationLog(shared.clone()).cut() {
                eprintln!("Session chunk failed: {error}");
            }
            drop(shared);
        }));
        if let Some(adb_path) = adb_path {
            *session.0.collector.lock().unwrap() = Some(logcat::start(
                Arc::downgrade(&session.0), adb_path.to_owned(),
            ));
        }
        Ok(session)
    }

    pub fn info(&self) -> SessionInfo {
        self.0.state.lock().unwrap().info.clone()
    }
    pub fn directory(&self) -> PathBuf {
        self.0.directory.clone()
    }
    pub fn active(&self) -> bool {
        self.info().status == Status::InProgress
    }

    pub fn record(
        &self,
        kind: &str,
        name: &str,
        step: Option<&str>,
        operation: Option<&str>,
        data: Value,
    ) -> Result<()> {
        if !matches!(kind, "step" | "user_choice" | "logcat") {
            return Err(Error::new("LOG_KIND", "Неизвестный тип записи журнала"));
        }
        let mut state = self.0.state.lock().unwrap();
        if state.info.status != Status::InProgress {
            return Ok(());
        }
        let record = Record {
            session_id: state.info.session_id.clone(),
            sequence: state.sequence + 1,
            timestamp: Utc::now().to_rfc3339(),
            kind: kind.into(),
            name: name.into(),
            step_id: step.map(str::to_owned),
            operation_id: operation.map(str::to_owned),
            data,
        };
        let mut bytes = serde_json::to_vec(&record)?;
        bytes.push(b'\n');
        let previous_length = state.journal.metadata()?.len();
        if let Err(error) = state
            .journal
            .write_all(&bytes)
            .and_then(|_| state.journal.flush())
        {
            let _ = state.journal.set_len(previous_length);
            return Err(error.into());
        }
        state.sequence = record.sequence;
        if matches!(name, "plan-failed" | "devices-failed") {
            state
                .info
                .vehicle_check_errors
                .push(json!({"timestamp":record.timestamp,"step":name,"error":record.data}));
            recovery::write_json(&self.0.directory.join("session.json"), &state.info)?;
        }
        drop(state);
        let mut pending = self.0.pending_records.lock().unwrap();
        *pending += 1;
        if *pending >= spool::MAX_CHUNK_RECORDS as u64 {
            self.0.wake.notify_one();
        }
        Ok(())
    }

    pub fn event(&self, event: &Event) -> Result<()> {
        self.record("step", &event.kind, event.step_id.as_deref(), Some(&event.operation_id),
            json!({"message":event.message,"eventTimestamp":event.timestamp,"eventSequence":event.sequence,"details":event.data}))
    }

    pub fn metadata(&self, release: Option<Value>, dns: Option<&str>) -> Result<()> {
        let mut state = self.0.state.lock().unwrap();
        if state.info.status != Status::InProgress {
            return Ok(());
        }
        if let Some(release) = release {
            state.info.selected_release = if release.is_null()
                || release.get("cleared").and_then(Value::as_bool) == Some(true)
            {
                None
            } else if let (Some(Value::Object(mut existing)), Value::Object(update)) =
                (state.info.selected_release.clone(), &release)
            {
                if existing.get("version") == update.get("version") {
                    existing.extend(update.clone());
                    Some(Value::Object(existing))
                } else {
                    Some(release)
                }
            } else {
                Some(release)
            };
        }
        if let Some(dns) = dns {
            if !matches!(dns, "keep" | "on" | "off") {
                return Err(Error::new("LOG_DNS", "Неверный выбор DNS"));
            }
            state.info.dns = dns.into();
        }
        state.info.updated_at = Utc::now().to_rfc3339();
        recovery::write_json(&self.0.directory.join("session.json"), &state.info)
    }

    pub fn bind_device(&self, serial: &str) -> Result<()> {
        let mut state = self.0.state.lock().unwrap();
        if state.info.status != Status::InProgress {
            return Ok(());
        }
        if let Some(existing) = &state.info.device_serial {
            if existing != serial {
                return Err(Error::new(
                    "SESSION_DEVICE_CHANGED",
                    "Для другого автомобиля начните новую сессию установки",
                ));
            }
        } else {
            state.info.device_serial = Some(serial.into());
            state.info.updated_at = Utc::now().to_rfc3339();
            recovery::write_json(&self.0.directory.join("session.json"), &state.info)?;
        }
        Ok(())
    }

    fn cut(&self) -> Result<PathBuf> {
        self.cut_with(false, |path| self.queue_automatic(path))
    }

    fn queue_automatic(&self, path: &Path) {
        let _ = self
            .0
            .sender
            .send(transport::Message::Chunk(path.to_owned()));
    }

    pub fn upload_snapshot(&self) -> Result<UploadSnapshot> {
        let lock = OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(self.0.directory.join("delivery.lock"))?;
        lock.try_lock_exclusive().map_err(|error| {
            Error::new("LOG_UPLOAD_BUSY", "Выгрузка логов уже выполняется").detail(error)
        })?;
        let mut cursor = self.0.packing.lock().unwrap();
        let (info, end, sequence) = {
            let state = self.0.state.lock().unwrap();
            (
                state.info.clone(),
                state.journal.metadata()?.len(),
                state.sequence,
            )
        };
        // Freeze the packet list before networking; collection can continue independently.
        if cursor.offset < end {
            OpenOptions::new()
                .read(true)
                .write(true)
                .open(self.0.directory.join("logs.jsonl"))?
                .sync_data()?;
            spool::write_chunks(&self.0.directory, &info, &mut cursor, end, true, |path| {
                self.queue_automatic(path)
            })?;
        }
        let chunks: Vec<_> = (1..=cursor.index)
            .map(|index| {
                self.0
                    .directory
                    .join("outbox")
                    .join(format!("{index:012}.json"))
            })
            .collect();
        let initial_session = serde_json::from_reader(BufReader::new(File::open(
            self.0.directory.join("session-request.json"),
        )?))?;
        Ok(UploadSnapshot {
            directory: self.0.directory.clone(),
            initial_session,
            progress: UploadProgress {
                uploaded_chunks: 0,
                total_chunks: chunks.len(),
                total_events: sequence,
            },
            chunks,
            request_lock: self.0.request_lock.clone(),
            _lock: lock,
        })
    }

    fn cut_with(&self, flush: bool, notify: impl FnMut(&Path)) -> Result<PathBuf> {
        let mut cursor = self.0.packing.lock().unwrap();
        let (info, end) = {
            let mut state = self.0.state.lock().unwrap();
            state.info.updated_at = Utc::now().to_rfc3339();
            (state.info.clone(), state.journal.metadata()?.len())
        };
        // The snapshot ends at a complete record; appends continue while it is packed.
        OpenOptions::new()
            .read(true)
            .write(true)
            .open(self.0.directory.join("logs.jsonl"))?
            .sync_data()?;
        spool::write_chunks(&self.0.directory, &info, &mut cursor, end, flush, notify)
    }

    pub fn finish(&self, status: Status, reason: Option<Value>) -> Result<()> {
        let _finishing = self.0.finish_lock.lock().unwrap();
        if status == Status::InProgress {
            return Err(Error::new("SESSION_STATUS", "Нужен итоговый статус"));
        }
        if !self.active() {
            return Ok(());
        }
        let reason = if status == Status::Error {
            Some(reason.unwrap_or_else(
                || json!({"code":"SESSION_ERROR","message":"Установка завершилась ошибкой"}),
            ))
        } else {
            None
        };
        {
            let _pending = self.0.pending_records.lock().unwrap();
            self.0.stopping.store(true, Ordering::Release);
            self.0.wake.notify_all();
        }
        for worker in [&self.0.collector, &self.0.packer] {
            if let Some(handle) = worker.lock().unwrap().take() {
                let _ = handle.join();
            }
        }
        let result = self.finish_journal(status, reason);
        let _ = self.0.sender.send(transport::Message::Finish);
        if let Some(handle) = self.0.delivery.lock().unwrap().take() {
            let _ = handle.join();
        }
        result.map(|_| ())
    }

    fn finish_journal(&self, status: Status, reason: Option<Value>) -> Result<PathBuf> {
        self.record(
            "step",
            "session-finished",
            None,
            None,
            json!({"status":status,"finalReason":reason}),
        )?;
        {
            let mut state = self.0.state.lock().unwrap();
            state.info.status = status;
            state.info.final_reason = reason;
            let now = Utc::now().to_rfc3339();
            state.info.ended_at = Some(now.clone());
            state.info.updated_at = now;
            recovery::write_json(&self.0.directory.join("session.json"), &state.info)?;
        }
        self.cut()
    }

    pub fn export(&self, destination: &Path) -> Result<()> {
        let _packing = self.0.packing.lock().unwrap();
        let (info, end) = {
            let state = self.0.state.lock().unwrap();
            (state.info.clone(), state.journal.metadata()?.len())
        };
        fs::create_dir_all(destination)?;
        recovery::write_json(&destination.join("session.json"), &info)?;
        let mut journal = File::open(self.0.directory.join("logs.jsonl"))?.take(end);
        std::io::copy(
            &mut journal,
            &mut File::create(destination.join("logs.jsonl"))?,
        )?;
        for name in [
            "session-request.json",
            "session.ack",
            "delivery-attempts.jsonl",
            "javascript-errors.jsonl",
        ] {
            let source = self.0.directory.join(name);
            if source.is_file() {
                fs::copy(source, destination.join(name))?;
            }
        }
        fs::create_dir_all(destination.join("outbox"))?;
        for entry in fs::read_dir(self.0.directory.join("outbox"))? {
            let entry = entry?;
            fs::copy(
                entry.path(),
                destination.join("outbox").join(entry.file_name()),
            )?;
        }
        Ok(())
    }

    pub fn recover_interrupted(root: &Path) -> Result<()> {
        if !root.exists() {
            return Ok(());
        }
        for entry in fs::read_dir(root)? {
            let directory = entry?.path();
            let metadata = directory.join("session.json");
            if !metadata.is_file() {
                continue;
            }
            let lock = OpenOptions::new()
                .create(true)
                .truncate(false)
                .read(true)
                .write(true)
                .open(directory.join("session.lock"))?;
            if lock.try_lock_exclusive().is_err() {
                continue;
            }
            let mut info: SessionInfo =
                serde_json::from_reader(BufReader::new(File::open(&metadata)?))?;
            let was_active = info.status == Status::InProgress;
            let mut final_saved = false;
            let mut cursor = spool::Cursor::default();
            for item in fs::read_dir(directory.join("outbox"))? {
                let path = item?.path();
                if path.extension().is_some_and(|ext| ext == "json") {
                    let spool: SpoolItem =
                        serde_json::from_reader(BufReader::new(File::open(path)?))?;
                    if spool.request.final_chunk {
                        final_saved = true;
                    }
                    if spool.request.chunk_index > cursor.index {
                        cursor.index = spool.request.chunk_index;
                        cursor.offset = spool.journal_end_offset;
                    }
                }
            }
            if !was_active && final_saved {
                continue;
            }
            let reason = json!({"code":"SESSION_INTERRUPTED","message":"Установщик завершился до фиксации результата","displayTitle":"Сессия прервана"});
            if was_active {
                info.status = Status::Error;
                info.final_reason = Some(reason);
                let now = Utc::now().to_rfc3339();
                info.ended_at = Some(now.clone());
                info.updated_at = now;
            }
            spool::write_chunks(
                &directory,
                &info,
                &mut cursor,
                fs::metadata(directory.join("logs.jsonl"))?.len(),
                true,
                |_| {},
            )?;
            recovery::write_json(&metadata, &info)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    fn begin(root: &Path) -> InstallationLog {
        InstallationLog::begin(
            root,
            &root.join("missing-adb"),
            Some(json!({"version":"4.1.1-od"})),
        )
        .unwrap()
    }

    fn read_chunk(path: PathBuf) -> Chunk {
        serde_json::from_reader::<_, SpoolItem>(File::open(path).unwrap())
            .unwrap()
            .request
    }

    #[test]
    fn javascript_exceptions_are_available_locally_and_in_active_session_uploads() {
        let root = tempfile::tempdir().unwrap();
        let entry = json!({"message": "render error", "stack": "renderPlan@installer.js:42"});
        write_javascript_exception(root.path(), None, entry.clone()).unwrap();
        let filename = "javascript-errors.jsonl";
        let expected = format!("{entry}\n");
        assert_eq!(
            fs::read_to_string(root.path().join(filename)).unwrap(),
            expected
        );

        let session = begin(root.path());
        let directory = session.directory();
        write_javascript_exception(&directory, Some(&session), entry.clone()).unwrap();
        let chunk = read_chunk(session.cut_with(true, |_| {}).unwrap());
        assert!(chunk.logs.iter().any(|record| {
            record.name == "javascript-exception" && record.data == entry
        }));

        session.finish(Status::Success, None).unwrap();
        write_javascript_exception(&directory, Some(&session), entry).unwrap();
        let export = root.path().join("export");
        session.export(&export).unwrap();
        assert_eq!(
            fs::read_to_string(export.join(filename)).unwrap(),
            expected.repeat(2)
        );
    }

    #[test]
    fn starting_session_does_not_scan_previous_session_files() {
        let root = tempfile::tempdir().unwrap();
        let previous = root.path().join("previous-session");
        fs::create_dir(&previous).unwrap();
        fs::write(previous.join("session.json"), b"incomplete metadata").unwrap();

        let session = begin(root.path());
        assert!(session.active());
        session.finish(Status::Success, None).unwrap();
        assert_eq!(
            fs::read(previous.join("session.json")).unwrap(),
            b"incomplete metadata"
        );
    }

    #[test]
    fn chunks_are_disjoint_and_final_chunk_contains_exact_reason() {
        let root = tempfile::tempdir().unwrap();
        let session = begin(root.path());
        session
            .record(
                "user_choice",
                "dns-selected",
                Some("review"),
                None,
                json!({"dns":"on"}),
            )
            .unwrap();
        session.metadata(None, Some("on")).unwrap();
        let first = read_chunk(session.cut_with(true, |_| {}).unwrap());
        session
            .record(
                "step",
                "plan-failed",
                None,
                None,
                json!({"error":{"code":"CUNBA_DETECTED"}}),
            )
            .unwrap();
        let second = read_chunk(session.cut_with(true, |_| {}).unwrap());
        assert!(first.last_sequence.unwrap() < second.first_sequence.unwrap());
        assert_eq!(second.session.vehicle_check_errors.len(), 1);
        assert_eq!(second.session.status, Status::InProgress);
        assert_eq!(second.session.dns, "on");
        let reason = json!({"code":"CUNBA_DISABLE_FAILED","message":"Не удалось отключить Cunba","displayTitle":"Не удалось отключить Cunba"});
        session.finish(Status::Error, Some(reason.clone())).unwrap();
        let final_chunk = read_chunk(session.directory().join("outbox/000000000003.json"));
        assert!(final_chunk.final_chunk);
        assert_eq!(final_chunk.session.final_reason, Some(reason));
        assert_eq!(final_chunk.session.status, Status::Error);
        assert!(final_chunk.session.ended_at.is_some());
        session.finish(Status::Success, None).unwrap();
        assert_eq!(session.info().status, Status::Error);
        if let Ok(output) = std::env::var("INSTALLER_LOG_SCHEMA_EXAMPLES") {
            fs::create_dir_all(&output).unwrap();
            recovery::write_json(
                &Path::new(&output).join("session.json"),
                &final_chunk.session,
            )
            .unwrap();
            recovery::write_json(&Path::new(&output).join("chunk.json"), &final_chunk).unwrap();
        }
    }

    #[test]
    fn failed_chunk_is_attempted_once_and_kept_locally() {
        struct Failing {
            ids: Vec<String>,
        }
        impl transport::Transport for Failing {
            fn send(
                &mut self,
                chunk: &Chunk,
                timeout: Duration,
            ) -> std::result::Result<(), String> {
                assert_eq!(timeout, Duration::from_secs(10));
                self.ids.push(serde_json::to_string(chunk).unwrap());
                Err("network unavailable".into())
            }
        }
        let root = tempfile::tempdir().unwrap();
        let session = begin(root.path());
        let chunk = read_chunk(session.cut_with(true, |_| {}).unwrap());
        let mut sender = Failing { ids: vec![] };
        let mut attempts = vec![];
        assert!(!transport::deliver(&mut sender, &chunk, |attempt, _| {
            attempts.push(attempt)
        }));
        assert_eq!(attempts, vec![1]);
        assert!(sender.ids.iter().all(|id| id == &sender.ids[0]));
        session.finish(Status::Success, None).unwrap();
    }

    #[test]
    fn interrupted_session_is_recovered_without_touching_live_sessions() {
        let root = tempfile::tempdir().unwrap();
        let session = begin(root.path());
        session
            .record("logcat", "output", None, None, json!({"text":"last line"}))
            .unwrap();
        InstallationLog::recover_interrupted(root.path()).unwrap();
        assert_eq!(session.info().status, Status::InProgress);
        // Stop workers without writing a final status, emulating process termination.
        session.0.stopping.store(true, Ordering::Release);
        session.0.wake.notify_all();
        for worker in [&session.0.collector, &session.0.packer] {
            if let Some(handle) = worker.lock().unwrap().take() {
                handle.join().unwrap();
            }
        }
        let directory = session.directory();
        drop(session);
        InstallationLog::recover_interrupted(root.path()).unwrap();
        let final_chunk = read_chunk(directory.join("outbox/000000000002.json"));
        assert_eq!(final_chunk.session.status, Status::Error);
        assert_eq!(
            final_chunk.session.final_reason.unwrap()["code"],
            "SESSION_INTERRUPTED"
        );
        assert!(final_chunk.logs.iter().any(|log| log.kind == "logcat"));
        InstallationLog::recover_interrupted(root.path()).unwrap();
        assert!(!directory.join("outbox/000000000003.json").exists());
    }

    #[test]
    fn cannot_switch_devices_and_finished_session_does_not_accept_new_records() {
        let root = tempfile::tempdir().unwrap();
        let session = begin(root.path());
        session.bind_device("CAR-A").unwrap();
        assert!(session.bind_device("CAR-B").is_err());
        session
            .metadata(Some(json!({"cleared":true})), None)
            .unwrap();
        assert!(session.info().selected_release.is_none());
        session.finish(Status::Success, None).unwrap();
        let before = fs::metadata(session.directory().join("logs.jsonl"))
            .unwrap()
            .len();
        session
            .record("step", "late", None, None, json!({}))
            .unwrap();
        assert_eq!(
            before,
            fs::metadata(session.directory().join("logs.jsonl"))
                .unwrap()
                .len()
        );
    }

    #[test]
    fn hundred_events_trigger_packing_and_terminal_remainder_is_flushed() {
        let root = tempfile::tempdir().unwrap();
        let session = begin(root.path());
        for _ in 0..98 {
            session
                .record("step", "progress", None, None, json!({"text":"line"}))
                .unwrap();
        }
        session.cut().unwrap();
        assert_eq!(
            fs::read_dir(session.directory().join("outbox"))
                .unwrap()
                .count(),
            0
        );
        session
            .record("step", "progress", None, None, json!({"text":"line 100"}))
            .unwrap();
        let path = session.directory().join("outbox/000000000001.json");
        let deadline = std::time::Instant::now() + Duration::from_secs(3);
        while !path.exists() {
            assert!(std::time::Instant::now() < deadline);
            thread::sleep(Duration::from_millis(10));
        }
        let first = read_chunk(path);
        assert_eq!(first.logs.len(), 100);
        assert!(!first.final_chunk);
        session
            .record("user_choice", "continue", None, None, json!({}))
            .unwrap();
        session.finish(Status::Success, None).unwrap();
        let last = read_chunk(session.directory().join("outbox/000000000002.json"));
        assert_eq!(last.logs.len(), 2);
        assert!(last.final_chunk);
        assert_eq!(last.first_sequence, Some(101));
    }
}
