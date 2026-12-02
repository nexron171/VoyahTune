//! Release catalog, verified downloads and offline cache. No vehicle commands here.
mod download;
mod http;
mod settings;
use crate::{
    compatibility::INSTALLER_VERSION,
    payload::{self, Payload},
    recovery, Error, Result,
};
use fs2::FileExt;
use serde::Serialize;
pub use settings::CatalogSettings;
pub use http::{HttpClient, HttpResponse};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs::{self, File},
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::atomic::{AtomicBool, Ordering},
    time::Duration,
};

pub const CATALOG_URL: &str = match option_env!("VOYAH_DESKTOP_CATALOG_URL") {
    Some(url) => url,
    None => "https://voyahtune.ru/api/v1/releases",
};
const MAX_CATALOG: u64 = 4 * 1024 * 1024;
const MAX_ARCHIVE: u64 = 2 * 1024 * 1024 * 1024;
const MAX_EXTRACTED: u64 = 4 * 1024 * 1024 * 1024;
pub use release_core::catalog::{
    Archive, Catalog, InstallerDownload, Release, UpdateCatalog, UpdateRelease,
};
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CachedPayload {
    pub version: String,
    pub path: PathBuf,
    pub payload_sha256: String,
    pub deletable: bool,
}
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CatalogState {
    pub catalog: Catalog,
    pub catalog_url: String,
    pub cached: Vec<CachedPayload>,
    pub warning: Option<String>,
    pub installer_version: String,
}
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Progress {
    pub stage: String,
    pub bytes: u64,
    pub total: u64,
}
pub type ProgressCallback<'a> = &'a dyn Fn(Progress);
#[derive(Clone)]
pub struct Cache {
    pub root: PathBuf,
}
fn invalid(detail: impl ToString) -> Error {
    Error::new("CATALOG_INVALID", "Не удалось прочитать каталог релизов").detail(detail)
}
fn digest_valid(s: &str) -> bool {
    s.len() == 64
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
fn https_url(value: &str) -> Result<()> {
    let url = url::Url::parse(value).map_err(|e| invalid(e.to_string()))?;
    if url.scheme() != "https"
        || url.host_str().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return Err(invalid("Требуется HTTPS URL без учётных данных"));
    }
    Ok(())
}
fn network(e: impl ToString) -> Error {
    Error::new(
        "DOWNLOAD_FAILED",
        "Не удалось скачать файл. Проверьте подключение или откройте локальный ZIP.",
    )
    .detail(e)
    .retry("Повторите загрузку или выберите сохранённый релиз.")
}
fn cancelled(cancel: &AtomicBool) -> Result<()> {
    if cancel.load(Ordering::Relaxed) {
        Err(Error::new("CANCELLED", "Загрузка отменена"))
    } else {
        Ok(())
    }
}
fn agent(seconds: u64) -> ureq::Agent {
    ureq::Agent::config_builder()
        .https_only(true)
        .max_redirects(5)
        .timeout_global(Some(Duration::from_secs(seconds)))
        .timeout_connect(Some(Duration::from_secs(10)))
        .timeout_recv_response(Some(Duration::from_secs(30)))
        .tls_config(
            ureq::tls::TlsConfig::builder()
                .root_certs(ureq::tls::RootCerts::PlatformVerifier)
                .build(),
        )
        .build()
        .new_agent()
}
impl Cache {
    pub fn user() -> Result<Self> {
        let data = recovery::data_dir()?;
        Ok(Self {
            root: data.parent().unwrap().join("downloads"),
        })
    }
    fn lock(&self) -> Result<File> {
        self.lock_with(false)
    }
    /// Keep cached files available while another GUI instance may manage downloads.
    pub fn retain_for_operation(&self) -> Result<File> {
        self.lock_with(true)
    }
    fn lock_with(&self, shared: bool) -> Result<File> {
        fs::create_dir_all(&self.root)?;
        let file = fs::OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(self.root.join("cache.lock"))?;
        let locked = if shared {
            fs2::FileExt::try_lock_shared(&file)
        } else {
            file.try_lock_exclusive()
        };
        locked.map_err(|e| {
            Error::new("CACHE_BUSY", "Другой экземпляр установщика использует кэш").detail(e)
        })?;
        Ok(file)
    }
    pub fn state(&self, refresh: bool) -> Result<CatalogState> {
        self.state_with(|| self.fetch_catalog(), refresh)
    }

    pub fn state_with_http(&self, client: &dyn HttpClient, refresh: bool) -> Result<CatalogState> {
        self.state_with(|| fetch_catalog(client, &self.catalog_settings()?.catalog_url), refresh)
    }
    fn state_with(
        &self,
        fetch: impl FnOnce() -> Result<Catalog>,
        refresh: bool,
    ) -> Result<CatalogState> {
        let _lock = self.lock()?;
        let stored = self.catalog_path()?;
        let mut warning = None;
        let mut catalog = None;
        if refresh {
            match fetch() {
                Ok(value) => {
                    recovery::write_json(&stored, &value)?;
                    catalog = Some(value);
                }
                Err(e) => warning = Some(e.message + " " + &e.detail),
            }
        }
        if catalog.is_none() && stored.is_file() {
            let result: Result<Catalog> = (|| {
                let mut value: Catalog = serde_json::from_reader(File::open(&stored)?)?;
                // Public catalog formats are derived locally; validate the archive separately.
                for release in &mut value.releases {
                    if release.payload.manifest_schema == 4 {
                        release.payload.manifest_schema = payload::PAYLOAD_FORMAT;
                    }
                }
                value.validate()?;
                Ok(value)
            })();
            match result {
                Ok(value) => catalog = Some(value),
                Err(e) => warning = Some(e.to_string()),
            }
        }
        Ok(CatalogState {
            catalog_url: self.catalog_settings()?.catalog_url,
            catalog: catalog.unwrap_or_else(Catalog::empty),
            cached: self.list()?,
            warning,
            installer_version: INSTALLER_VERSION.into(),
        })
    }
    fn fetch_catalog(&self) -> Result<Catalog> {
        fetch_catalog(&agent(15), &self.catalog_settings()?.catalog_url)
    }
    pub fn list(&self) -> Result<Vec<CachedPayload>> {
        let folder = self.root.join("payloads");
        let mut list = vec![];
        if !folder.exists() {
            return Ok(list);
        }
        for entry in fs::read_dir(folder)? {
            let path = entry?.path();
            if path
                .file_name()
                .is_none_or(|n| !digest_valid(&n.to_string_lossy()))
            {
                continue;
            }
            if let Ok(p) = Payload::load(&path) {
                list.push(CachedPayload {
                    payload_sha256: p.identity()?,
                    version: p.manifest.release_version,
                    path,
                    deletable: true,
                });
            }
        }
        list.sort_by(|a, b| {
            semver::Version::parse(&b.version)
                .ok()
                .cmp(&semver::Version::parse(&a.version).ok())
        });
        Ok(list)
    }
    /// Only content-addressed entries owned by this cache may be removed.
    /// Imported source ZIPs, external folders and bundled recovery are untouched.
    pub fn remove(&self, path: &Path) -> Result<()> {
        let _lock = self.lock()?;
        self.remove_unlocked(path)
    }
    fn remove_unlocked(&self, path: &Path) -> Result<()> {
        let folder = self.root.join("payloads");
        let digest = path.file_name().and_then(|s| s.to_str()).unwrap_or("");
        if !digest_valid(digest) || path.parent() != Some(folder.as_path()) {
            return Err(Error::new(
                "CACHE_PATH",
                "Удалять можно только скачанные релизы из кэша",
            ));
        }
        let root = self.root.canonicalize()?;
        if (folder.exists() && folder.canonicalize()? != root.join("payloads"))
            || fs::symlink_metadata(path).is_ok_and(|metadata| metadata.file_type().is_symlink())
            || (path.exists() && path.canonicalize()? != root.join("payloads").join(digest))
        {
            return Err(Error::new("CACHE_PATH", "Небезопасный путь релиза в кэше"));
        }
        let receipts = self.root.join("receipts");
        if receipts.exists() {
            if receipts.canonicalize()? != root.join("receipts") {
                return Err(Error::new("CACHE_PATH", "Небезопасный путь квитанций кэша"));
            }
            match fs::remove_file(receipts.join(digest)) {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => return Err(e.into()),
            }
        }
        if path.exists() {
            fs::remove_dir_all(path)?;
        }
        let partials = self.root.join("partial");
        if partials.exists() {
            if partials.canonicalize()? != root.join("partial") {
                return Err(Error::new("CACHE_PATH", "Небезопасный путь архива в кэше"));
            }
            match fs::remove_file(partials.join(format!("{digest}.part"))) {
                Ok(()) => {}
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
                Err(error) => return Err(error.into()),
            }
        }
        Ok(())
    }
    pub fn download(
        &self,
        release: &Release,
        cancel: &AtomicBool,
        progress: ProgressCallback,
    ) -> Result<Payload> {
        self.download_with_refresh(release, false, cancel, progress)
    }
    pub fn download_with_refresh(
        &self,
        release: &Release,
        refresh: bool,
        cancel: &AtomicBool,
        progress: ProgressCallback,
    ) -> Result<Payload> {
        self.download_with_http(&agent(120), release, refresh, cancel, progress)
    }

    pub fn download_with_http(
        &self,
        client: &dyn HttpClient,
        release: &Release,
        refresh: bool,
        cancel: &AtomicBool,
        progress: ProgressCallback,
    ) -> Result<Payload> {
        cancelled(cancel)?;
        release.require_installer_version(INSTALLER_VERSION)?;
        payload::validate_schema(release.payload.manifest_schema)?;
        release.requirements.validate()?;
        https_url(&release.payload.url)?;
        if !digest_valid(&release.payload.sha256)
            || release.payload.size == 0
            || release.payload.size > MAX_ARCHIVE
        {
            return Err(invalid("Некорректный архив"));
        }
        let _lock = self.lock()?;
        let target = self.root.join("payloads").join(&release.payload.sha256);
        if refresh {
            self.remove_unlocked(&target)?;
        }
        let receipt = self.root.join("receipts").join(&release.payload.sha256);
        if let Ok(payload) = Payload::open(&target) {
            if fs::read_to_string(&receipt).ok().as_deref()
                == Some(&Payload::load(&target)?.identity()?)
            {
                cancelled(cancel)?;
                verify_release(&payload, release)?;
                return Ok(payload);
            }
        }
        let partials = self.root.join("partial");
        fs::create_dir_all(&partials)?;
        let archive = partials.join(format!("{}.part", release.payload.sha256));
        if let Err(error) = download::fetch(client, &release.payload, &archive, cancel, progress) {
            if error.code != "DOWNLOAD_HASH" {
                return Err(error);
            }
            // Hash failure removes the corrupt archive; retry once from the server.
            download::fetch(client, &release.payload, &archive, cancel, progress)?;
        }
        let payload = self.accept(&archive, Some(release), cancel, progress)?;
        fs::remove_file(archive)?;
        Ok(payload)
    }
    pub fn import(
        &self,
        path: &Path,
        cancel: &AtomicBool,
        progress: ProgressCallback,
    ) -> Result<Payload> {
        let _lock = self.lock()?;
        if path.metadata()?.len() > MAX_ARCHIVE {
            return Err(Error::new("ARCHIVE_SIZE", "Слишком большой архив"));
        }
        self.accept(path, None, cancel, progress)
    }
    fn accept(
        &self,
        archive: &Path,
        expected: Option<&Release>,
        cancel: &AtomicBool,
        progress: ProgressCallback,
    ) -> Result<Payload> {
        let digest = payload::sha256(archive)?;
        let folder = self.root.join("payloads");
        fs::create_dir_all(&folder)?;
        let stage = tempfile::Builder::new()
            .prefix(".staging-")
            .tempdir_in(&folder)?;
        extract(archive, stage.path(), cancel, progress)?;
        progress(Progress {
            stage: "verify".into(),
            bytes: 0,
            total: 0,
        });
        cancelled(cancel)?;
        if !stage.path().join("common/restore_mode.apk").is_file() {
            return Err(Error::new(
                "PAYLOAD_FORMAT",
                "Архив не подходит для GUI-установщика: отсутствует common/restore_mode.apk",
            )
            .detail("В каталоге должен быть указан installer payload ZIP, а не классический комплект со скриптами.")
            .retry("Обновите список после исправления архива на сервере и скачайте релиз заново."));
        }
        let payload = Payload::open(stage.path())?;
        if payload.manifest.removal_only {
            return Err(Error::new(
                "PAYLOAD_REQUIRED",
                "Это ресурсы удаления, а не установки",
            ));
        }
        if payload.manifest.schema != payload::PAYLOAD_FORMAT {
            return Err(Error::new(
                "PAYLOAD_SCHEMA",
                "Импорт ZIP требует новый единый payload. Старую папку можно открыть отдельно.",
            ));
        }
        if let Some(release) = expected {
            verify_release(&payload, release)?;
        }
        cancelled(cancel)?;
        let target = folder.join(digest);
        if target.exists() {
            if let Ok(p) = Payload::open(&target) {
                if Payload::load(&target)?.identity()? == payload.identity()? {
                    return Ok(p);
                }
            }
            // Keep corrupt data for diagnosis; never expose a partial replacement.
            fs::rename(
                &target,
                self.root
                    .join(format!("corrupt-{}", chrono::Utc::now().timestamp_millis())),
            )?;
        }
        fs::rename(stage.path(), &target)?;
        fs::create_dir_all(self.root.join("receipts"))?;
        fs::write(
            self.root.join("receipts").join(target.file_name().unwrap()),
            Payload::load(&target)?.identity()?,
        )?;
        progress(Progress {
            stage: "ready".into(),
            bytes: 0,
            total: 0,
        });
        Payload::load(&target)
    }
}
fn fetch_catalog(client: &dyn HttpClient, url: &str) -> Result<Catalog> {
    let response = client.get(url, &[("Cache-Control", "no-cache")]).map_err(network)?;
    if response.status != 200 {
        return Err(network(format!("HTTP {}", response.status)));
    }
    let mut bytes = Vec::new();
    response.body.take(MAX_CATALOG + 1).read_to_end(&mut bytes).map_err(network)?;
    if bytes.len() as u64 > MAX_CATALOG {
        return Err(invalid("Каталог превышает допустимый размер"));
    }
    let catalog: release_core::catalog::UpdateCatalog = serde_json::from_slice(&bytes)?;
    catalog.resolve()
}
fn verify_release(payload: &Payload, release: &Release) -> Result<()> {
    if payload.manifest.schema != release.payload.manifest_schema {
        return Err(Error::new(
            "CATALOG_MISMATCH",
            "Манифест архива не соответствует выбранному релизу",
        ));
    }
    // Requirements come from the verified manifest, not the discovery catalog.
    payload
        .manifest
        .requirements
        .as_ref()
        .ok_or_else(|| invalid("Нет требований релиза"))?
        .validate()?;
    Ok(())
}
fn transfer(
    reader: &mut impl Read,
    writer: &mut impl Write,
    limit: u64,
    cancel: &AtomicBool,
    progress: ProgressCallback,
    stage: &str,
) -> Result<u64> {
    let mut buffer = [0u8; 128 * 1024];
    let mut count = 0;
    let mut reported = 0;
    loop {
        cancelled(cancel)?;
        let n = reader.read(&mut buffer)?;
        if n == 0 {
            break;
        }
        count += n as u64;
        if count > limit {
            return Err(Error::new(
                "ARCHIVE_SIZE",
                "Превышен допустимый размер файла",
            ));
        }
        writer.write_all(&buffer[..n])?;
        if count - reported >= 1024 * 1024 {
            progress(Progress {
                stage: stage.into(),
                bytes: count,
                total: limit,
            });
            reported = count;
        }
    }
    writer.flush()?;
    Ok(count)
}
fn extract(
    source: &Path,
    target: &Path,
    cancel: &AtomicBool,
    progress: ProgressCallback,
) -> Result<()> {
    let mut archive =
        zip::ZipArchive::new(File::open(source)?).map_err(|e| invalid(e.to_string()))?;
    if archive.len() > 4096 {
        return Err(invalid("Слишком много файлов в архиве"));
    }
    let mut total = 0u64;
    let mut entries = BTreeSet::new();
    let mut paths = BTreeMap::new();
    let count = archive.len();
    for i in 0..count {
        cancelled(cancel)?;
        let mut entry = archive.by_index(i).map_err(|e| invalid(e.to_string()))?;
        let name = entry.name().trim_end_matches('/').to_owned();
        if !safe_path(&name) || !entries.insert(name.to_ascii_lowercase()) {
            return Err(invalid("Недопустимый или повторный путь в ZIP"));
        }
        let kind = entry.unix_mode().unwrap_or(0) & 0o170000;
        if kind != 0 && kind != 0o100000 && kind != 0o040000 {
            return Err(invalid("Ссылки и специальные файлы в ZIP запрещены"));
        }
        let mut partial = String::new();
        let parts: Vec<_> = name.split('/').collect();
        for (index, part) in parts.iter().enumerate() {
            if index > 0 {
                partial.push('/');
            }
            partial.push_str(part);
            let directory = index + 1 < parts.len() || entry.is_dir();
            let previous = paths.insert(partial.to_ascii_lowercase(), (partial.clone(), directory));
            if previous.is_some_and(|(old, dir)| old != partial || dir != directory) {
                return Err(invalid("Конфликт путей или регистра в ZIP"));
            }
        }
        total = total
            .checked_add(entry.size())
            .ok_or_else(|| invalid("Переполнение размера ZIP"))?;
        if total > MAX_EXTRACTED {
            return Err(invalid("Слишком большой распакованный релиз"));
        }
        let output = target.join(&name);
        if entry.is_dir() {
            fs::create_dir_all(output)?;
            continue;
        }
        fs::create_dir_all(output.parent().unwrap())?;
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(output)?;
        let size = entry.size();
        if transfer(&mut entry, &mut file, size, cancel, &|_| {}, "extract")? != size {
            return Err(invalid("Неполный файл ZIP"));
        }
        progress(Progress {
            stage: "extract".into(),
            bytes: (i + 1) as u64,
            total: count as u64,
        });
    }
    Ok(())
}
pub use release_core::paths::safe_path;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::compatibility::Requirements;
    fn public_catalog(c: &Catalog) -> String {
        serde_json::to_string(&UpdateCatalog {
            releases: c
                .releases
                .iter()
                .map(|r| UpdateRelease {
                    minimum_installer_version: r.minimum_installer_version.clone(),
                    minimum_ota_version: r.minimum_ota_version.clone(),
                    version: r.version.clone(),
                    url: r.payload.url.clone(),
                    size: r.payload.size,
                    sha256: r.payload.sha256.clone(),
                })
                .collect(),
        })
        .unwrap()
    }
    fn server(status: &str, body: &str) -> (String, std::thread::JoinHandle<()>) {
        use std::net::TcpListener;
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/catalog", listener.local_addr().unwrap());
        let response = format!(
            "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        let worker = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut buffer = [0; 2048];
            let _ = stream.read(&mut buffer);
            stream.write_all(response.as_bytes()).unwrap();
        });
        (url, worker)
    }
    #[test]
    fn network_catalog_refresh_and_invalid_response_preserve_offline_copy() {
        let dir = tempfile::tempdir().unwrap();
        let cache = Cache {
            root: dir.path().into(),
        };
        let client = ureq::Agent::config_builder()
            .https_only(false)
            .build()
            .new_agent();
        let mut a = Catalog::empty();
        a.releases.push(Release {
            minimum_installer_version: None,
            minimum_ota_version: None,
            version: "3.13.0".into(),
            published_at: "2026-09-27".into(),
            channel: "stable".into(),
            notes_url: "https://example.org/A".into(),
            requirements: Requirements::default(),
            payload: Archive {
                url: "https://example.org/A.zip".into(),
                size: 100,
                sha256: "a".repeat(64),
                manifest_schema: 4,
            },
        });
        let (url, worker) = server("200 OK", &public_catalog(&a));
        assert_eq!(
            cache
                .state_with(|| fetch_catalog(&client, &url), true)
                .unwrap()
                .catalog
                .releases[0]
                .version,
            "3.13.0"
        );
        worker.join().unwrap();
        for (status, body) in [
            ("200 OK", "bad JSON"),
            ("404 Not Found", "missing"),
            ("500 Error", "failed"),
        ] {
            let (url, worker) = server(status, body);
            let state = cache
                .state_with(|| fetch_catalog(&client, &url), true)
                .unwrap();
            assert_eq!(state.catalog.releases[0].version, "3.13.0");
            assert!(state.warning.is_some());
            worker.join().unwrap();
        }
        let offline = cache.state_with(|| Err(network("offline")), true).unwrap();
        assert_eq!(offline.catalog.releases[0].version, "3.13.0");
        assert!(offline.warning.is_some());
        let selected = a.releases[0].clone();
        let mut next = selected.clone();
        next.version = "4.1.0-beta-od".into();
        next.channel = "prerelease".into();
        next.minimum_installer_version = Some("1.7.0".into());
        next.minimum_ota_version = Some("4.1.0".into());
        next.payload.url = "https://example.org/B.zip".into();
        next.payload.sha256 = "b".repeat(64);
        a.releases.push(next);
        // Recreate the cache handle, as on the next GUI launch.
        let reopened = Cache {
            root: dir.path().into(),
        };
        let (url, worker) = server("200 OK", &public_catalog(&a));
        let refreshed = reopened
            .state_with(|| fetch_catalog(&client, &url), true)
            .unwrap();
        assert_eq!(refreshed.catalog.releases[0].version, "4.1.0-beta-od");
        assert!(refreshed
            .catalog
            .releases
            .iter()
            .any(|r| r.version == "4.1.0-beta-od"));
        assert_eq!(selected.version, "3.13.0");
        assert_eq!(selected.payload.sha256, "a".repeat(64));
        worker.join().unwrap();
        assert!(https_url("http://127.0.0.1/archive.zip").is_err());
    }

    #[test]
    fn cached_public_catalog_uses_current_format_when_offline() {
        let directory = tempfile::tempdir().unwrap();
        let cache = Cache {
            root: directory.path().into(),
        };
        let mut catalog = UpdateCatalog {
            releases: vec![UpdateRelease {
                version: "4.5.0".into(),
                url: "https://example.org/payload.zip".into(),
                size: 100,
                sha256: "a".repeat(64),
                minimum_installer_version: Some("1.9.0".into()),
                minimum_ota_version: Some("4.5.0".into()),
            }],
        }
        .resolve()
        .unwrap();
        catalog.releases[0].payload.manifest_schema = 4;
        recovery::write_json(&cache.catalog_path().unwrap(), &catalog).unwrap();

        let state = cache.state_with(|| Err(network("offline")), true).unwrap();
        assert!(state.warning.is_some());
        let release = &state.catalog.releases[0];
        payload::validate_schema(release.payload.manifest_schema).unwrap();
        assert_eq!(release.version, "4.5.0");
        assert_eq!(release.payload.sha256, "a".repeat(64));
        assert_eq!(release.minimum_installer_version.as_deref(), Some("1.9.0"));
        assert_eq!(release.minimum_ota_version.as_deref(), Some("4.5.0"));
    }
    #[test]
    fn remove_cache_preserves_sources_and_other_entries_and_respects_lock() {
        let tmp = tempfile::tempdir().unwrap();
        let cache = Cache {
            root: tmp.path().join("downloads"),
        };
        let digest = "a".repeat(64);
        let target = cache.root.join("payloads").join(&digest);
        let other = cache.root.join("payloads").join("b".repeat(64));
        fs::create_dir_all(&target).unwrap();
        fs::create_dir_all(&other).unwrap();
        fs::create_dir_all(cache.root.join("receipts")).unwrap();
        fs::write(target.join("apk"), "payload").unwrap();
        fs::write(cache.root.join("receipts").join(&digest), "receipt").unwrap();
        let source = tmp.path().join("source.zip");
        fs::write(&source, "original").unwrap();
        let lock = cache.lock().unwrap();
        assert_eq!(cache.remove(&target).unwrap_err().code, "CACHE_BUSY");
        fs2::FileExt::unlock(&lock).unwrap();
        drop(lock);
        let in_use = cache.retain_for_operation().unwrap();
        let another_reader = cache.retain_for_operation().unwrap();
        assert_eq!(cache.remove(&target).unwrap_err().code, "CACHE_BUSY");
        fs2::FileExt::unlock(&in_use).unwrap();
        fs2::FileExt::unlock(&another_reader).unwrap();
        assert_eq!(cache.remove(tmp.path()).unwrap_err().code, "CACHE_PATH");
        assert_eq!(
            cache
                .remove(&cache.root.join("payloads/../").join(&digest))
                .unwrap_err()
                .code,
            "CACHE_PATH"
        );
        cache.remove(&target).unwrap();
        assert!(!target.exists());
        assert!(!cache.root.join("receipts").join(&digest).exists());
        assert!(other.is_dir());
        assert_eq!(fs::read_to_string(source).unwrap(), "original");
    }
    #[cfg(unix)]
    #[test]
    fn remove_cache_rejects_links_outside_cache() {
        use std::os::unix::fs::symlink;
        let tmp = tempfile::tempdir().unwrap();
        let cache = Cache {
            root: tmp.path().join("downloads"),
        };
        let outside = tmp.path().join("outside");
        fs::create_dir_all(&outside).unwrap();
        fs::write(outside.join("keep"), "keep").unwrap();
        fs::create_dir_all(cache.root.join("payloads")).unwrap();
        let target = cache.root.join("payloads").join("a".repeat(64));
        symlink(&outside, &target).unwrap();
        assert_eq!(cache.remove(&target).unwrap_err().code, "CACHE_PATH");
        fs::remove_file(&target).unwrap();
        fs::remove_dir(cache.root.join("payloads")).unwrap();
        symlink(&outside, cache.root.join("payloads")).unwrap();
        fs::create_dir_all(outside.join("a".repeat(64))).unwrap();
        assert_eq!(cache.remove(&target).unwrap_err().code, "CACHE_PATH");
        assert!(outside.join("keep").exists());
    }
    #[test]
    fn remove_missing_payload_also_clears_download_and_receipt() {
        let directory = tempfile::tempdir().unwrap();
        let cache = Cache {
            root: directory.path().join("downloads"),
        };
        let digest = "a".repeat(64);
        fs::create_dir_all(cache.root.join("partial")).unwrap();
        fs::create_dir_all(cache.root.join("receipts")).unwrap();
        let archive = cache.root.join("partial").join(format!("{digest}.part"));
        fs::write(&archive, "broken archive").unwrap();
        fs::write(cache.root.join("receipts").join(&digest), "stale receipt").unwrap();
        let target = cache.root.join("payloads").join(&digest);
        cache.remove(&target).unwrap();
        cache.remove(&target).unwrap();
        assert!(!archive.exists());
        assert!(!cache.root.join("receipts").join(&digest).exists());
    }

    #[test]
    fn classic_archive_reports_payload_format_instead_of_local_io() {
        let directory = tempfile::tempdir().unwrap();
        let cache = Cache {
            root: directory.path().join("downloads"),
        };
        let archive = directory.path().join("classic.zip");
        let mut writer = zip::ZipWriter::new(File::create(&archive).unwrap());
        writer
            .start_file(
                "VoyahTune-4.2.0-od/install.sh",
                zip::write::SimpleFileOptions::default(),
            )
            .unwrap();
        writer.write_all(b"#!/bin/sh").unwrap();
        writer.finish().unwrap();
        let error = cache
            .import(&archive, &AtomicBool::new(false), &|_| {})
            .err()
            .unwrap();
        assert_eq!(error.code, "PAYLOAD_FORMAT");
        assert!(error.message.contains("common/restore_mode.apk"));
    }

    #[test]
    fn cancellation_and_writer_errors_do_not_succeed() {
        struct FullDisk;
        impl Write for FullDisk {
            fn write(&mut self, _: &[u8]) -> std::io::Result<usize> {
                Err(std::io::Error::other("disk full"))
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }
        assert!(transfer(
            &mut &b"bytes"[..],
            &mut FullDisk,
            10,
            &AtomicBool::new(false),
            &|_| {},
            "download"
        )
        .is_err());
    }
    #[test]
    fn archive_identity_and_manifest_requirements_are_checked() {
        let requirements = Requirements::default();
        let mut payload=Payload {root:PathBuf::new(),manifest:serde_json::from_value(serde_json::json!({
            "schema":4,"infrastructure":crate::infrastructure::Infrastructure::compiled(),"product":"VoyahTune","releaseVersion":"3.13.0","buildRevision":"fixture",
            "requirements":requirements,"artifacts":[]
        })).unwrap()};
        let release = Release {
            minimum_installer_version: None,
            minimum_ota_version: None,
            version: "3.13.0".into(),
            published_at: String::new(),
            channel: "stable".into(),
            notes_url: "https://example.org".into(),
            requirements,
            payload: Archive {
                url: "https://example.org/payload.zip".into(),
                size: 1,
                sha256: "a".repeat(64),
                manifest_schema: 4,
            },
        };
        assert!(verify_release(&payload, &release).is_ok());
        payload
            .manifest
            .requirements
            .as_mut()
            .unwrap()
            .min_installer_version = "99.0.0".into();
        assert_eq!(
            verify_release(&payload, &release).unwrap_err().code,
            "INSTALLER_UPDATE_REQUIRED"
        );
        payload.manifest.requirements = Some(release.requirements.clone());
        payload.manifest.release_version = "3.13.1".into();
        assert!(verify_release(&payload, &release).is_ok());
    }
    #[test]
    fn rejects_nonportable_archive_paths() {
        for name in [
            "../x", "/x", "C:/x", "x\\y", "x//y", "x/./y", "CON.txt", "a.", "a/../b", "",
        ] {
            assert!(!safe_path(name), "{name}");
        }
        assert!(safe_path("common/voyahtune.load.sh"));
    }
    #[test]
    fn transfer_limits_and_cancellation_are_enforced() {
        let mut output = vec![];
        let cancel = AtomicBool::new(false);
        assert!(transfer(&mut &b"1234"[..], &mut output, 3, &cancel, &|_| {}, "test").is_err());
        cancel.store(true, Ordering::Relaxed);
        assert_eq!(
            transfer(&mut &b"123"[..], &mut output, 3, &cancel, &|_| {}, "test")
                .unwrap_err()
                .code,
            "CANCELLED"
        );
    }
    #[test]
    fn future_release_remains_visible_and_semver_is_numeric() {
        let release = |version: &str| Release {
            minimum_installer_version: None,
            minimum_ota_version: None,
            version: version.into(),
            published_at: "2026-09-26".into(),
            channel: "stable".into(),
            notes_url: "https://example.org/notes".into(),
            payload: Archive {
                url: "https://example.org/file.zip".into(),
                size: 1,
                sha256: "a".repeat(64),
                manifest_schema: 4,
            },
            requirements: Requirements {
                min_installer_version: "99.0.0".into(),
                required_capabilities: vec![],
            },
        };
        let mut c = Catalog::empty();
        c.releases = vec![release("3.9.0"), release("3.13.0")];
        c.validate().unwrap();
        assert_eq!(c.releases[0].version, "3.13.0");
        assert!(c.releases[0].requirements.validate().is_err());
        c.releases.push(release("3.13.0"));
        assert!(c.validate().is_err());
    }
    #[test]
    fn archive_symlinks_and_case_collisions_do_not_extract() {
        for entries in [
            vec![("../escape", false)],
            vec![("A/file", false), ("a/other", false)],
            vec![("link", true)],
        ] {
            let tmp = tempfile::tempdir().unwrap();
            let path = tmp.path().join("test.zip");
            let mut writer = zip::ZipWriter::new(File::create(&path).unwrap());
            for (name, symlink) in entries {
                if symlink {
                    writer
                        .add_symlink(name, "/tmp", zip::write::SimpleFileOptions::default())
                        .unwrap();
                } else {
                    writer
                        .start_file(name, zip::write::SimpleFileOptions::default())
                        .unwrap();
                    writer.write_all(b"x").unwrap();
                }
            }
            writer.finish().unwrap();
            let dest = tmp.path().join("out");
            fs::create_dir(&dest).unwrap();
            assert!(extract(&path, &dest, &AtomicBool::new(false), &|_| {}).is_err());
        }
    }
    #[test]
    fn installer_minimum_is_checked_before_cache_or_network_access() {
        let directory = tempfile::tempdir().unwrap();
        let cache = Cache {
            root: directory.path().join("downloads"),
        };
        let release = UpdateRelease {
            version: "4.0.0-od".into(),
            url: "https://example.org/payload.zip".into(),
            size: 1,
            sha256: "a".repeat(64),
            minimum_installer_version: Some("99.0.0".into()),
            minimum_ota_version: Some("4.0.0".into()),
        }
        .into_release();
        let error = cache
            .download(&release, &AtomicBool::new(false), &|_| {
                panic!("download started")
            })
            .err()
            .unwrap();
        assert_eq!(error.code, "INSTALLER_UPDATE_REQUIRED");
        assert!(error.message.contains("99.0.0"));
        assert!(!cache.root.exists());
    }
}
