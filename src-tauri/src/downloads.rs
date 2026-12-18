//! Gestionnaire de téléchargements et d'enregistrements (reprise, pause, progression).
use crate::models::now;
use crate::store;
use crate::storage::{self, RemoteCfg};
use futures_util::StreamExt;
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    path::PathBuf,
    sync::{
        atomic::{AtomicU8, AtomicUsize, Ordering},
        Arc, Mutex, OnceLock, RwLock,
    },
    time::{Duration, Instant},
};
use tauri::{AppHandle, Emitter};
use tokio::{io::AsyncWriteExt, sync::Semaphore};

const RUN: u8 = 0;
const PAUSE: u8 = 1;
const CANCEL: u8 = 2;

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct DlRec {
    pub id: String,
    pub title: String,
    pub url: String,
    /// movie | episode | live
    pub kind: String,
    #[serde(default)]
    pub logo: String,
    pub file: String,
    #[serde(default)]
    pub total: u64,
    #[serde(default)]
    pub done: u64,
    /// queued | downloading | paused | done | error | recording
    pub state: String,
    #[serde(default)]
    pub error: String,
    #[serde(default)]
    pub created: i64,
    #[serde(default)]
    pub record: bool,
    /// Fichier stocké sur le partage réseau (SMB / NFS) plutôt que sur l'appareil.
    #[serde(default)]
    pub remote: bool,
}

pub struct Manager {
    dir: PathBuf,
    index: PathBuf,
    recs: Mutex<HashMap<String, DlRec>>,
    ctl: Mutex<HashMap<String, Arc<AtomicU8>>>,
    client: Arc<RwLock<reqwest::Client>>,
    app: OnceLock<AppHandle>,
    slots: Arc<Semaphore>,
    limit: AtomicUsize,
    remote: RwLock<Option<RemoteCfg>>,
}

/// Destination d'un téléchargement : fichier local ou fichier ouvert sur le partage réseau.
enum Sink {
    None,
    Local(tokio::fs::File),
    Remote(storage::Writer),
}

impl Sink {
    async fn write(&mut self, data: &[u8]) -> Result<(), String> {
        match self {
            Sink::Local(f) => f.write_all(data).await.map_err(|e| e.to_string()),
            Sink::Remote(w) => w.write(data).await,
            Sink::None => Ok(()),
        }
    }

    async fn finish(self) -> Result<(), String> {
        match self {
            Sink::Local(mut f) => f.flush().await.map_err(|e| e.to_string()),
            Sink::Remote(w) => w.finish().await.map(|_| ()),
            Sink::None => Ok(()),
        }
    }
}

fn sanitize(s: &str) -> String {
    let cleaned: String = s
        .chars()
        .map(|c| if c.is_alphanumeric() || c == ' ' || c == '-' || c == '_' || c == '.' { c } else { ' ' })
        .collect();
    let t = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    t.chars().take(80).collect::<String>().trim().to_string()
}

impl Manager {
    pub fn new(data_dir: &std::path::Path, client: Arc<RwLock<reqwest::Client>>) -> Arc<Self> {
        let dir = data_dir.join("downloads");
        let _ = std::fs::create_dir_all(&dir);
        let index = data_dir.join("downloads.json");
        let mut recs: HashMap<String, DlRec> = store::load_json::<Vec<DlRec>>(&index)
            .into_iter()
            .map(|r| (r.id.clone(), r))
            .collect();
        // Au redémarrage, rien ne tourne : ce qui était en cours est en pause (les enregistrements sont finalisés).
        for r in recs.values_mut() {
            if matches!(r.state.as_str(), "queued" | "downloading" | "recording") {
                if r.record && r.remote {
                    r.state = "done".into();
                    r.total = r.done;
                    continue;
                }
                if r.record {
                    let part = dir.join(format!("{}.part", r.file));
                    if part.exists() && std::fs::rename(&part, dir.join(&r.file)).is_ok() {
                        r.state = "done".into();
                        r.total = r.done;
                        continue;
                    }
                }
                r.state = "paused".into();
            }
        }
        Arc::new(Manager {
            dir,
            index,
            recs: Mutex::new(recs),
            ctl: Mutex::new(HashMap::new()),
            client,
            app: OnceLock::new(),
            slots: Arc::new(Semaphore::new(2)),
            limit: AtomicUsize::new(2),
            remote: RwLock::new(None),
        })
    }

    /// Nombre de téléchargements simultanés (1 à 4). Les téléchargements en cours ne sont pas interrompus.
    pub fn set_limit(&self, n: usize) {
        let n = n.clamp(1, 4);
        let old = self.limit.swap(n, Ordering::SeqCst);
        if n > old {
            self.slots.add_permits(n - old);
        } else if n < old {
            let want = old - n;
            let got = self.slots.forget_permits(want);
            let rest = want - got;
            if rest > 0 {
                // les autres permis sont tenus par des téléchargements actifs : on les retire dès qu'ils se libèrent
                let s = self.slots.clone();
                tauri::async_runtime::spawn(async move {
                    for _ in 0..rest {
                        if let Ok(p) = s.clone().acquire_owned().await {
                            p.forget();
                        }
                    }
                });
            }
        }
    }

    /// Stockage réseau choisi dans les réglages (None = disque de l'appareil).
    pub fn set_remote(&self, cfg: Option<RemoteCfg>) {
        *self.remote.write().unwrap() = cfg.filter(|c| c.ok());
    }

    fn remote_cfg(&self) -> Option<RemoteCfg> {
        self.remote.read().unwrap().clone()
    }

    /// Fichier terminé sur le partage réseau : (réglage, nom du fichier).
    pub fn completed_remote(&self, id: &str) -> Option<(RemoteCfg, String)> {
        let g = self.recs.lock().unwrap();
        let r = g.get(id)?;
        if r.state == "done" && r.remote {
            return self.remote_cfg().map(|c| (c, r.file.clone()));
        }
        None
    }

    pub fn set_app(&self, app: AppHandle) {
        let _ = self.app.set(app);
    }

    fn persist(&self) {
        let list: Vec<DlRec> = self.recs.lock().unwrap().values().cloned().collect();
        let _ = store::save_json(&self.index, &list);
    }

    fn emit(&self, rec: &DlRec) {
        if let Some(app) = self.app.get() {
            let _ = app.emit("download", rec);
        }
    }

    fn update(&self, id: &str, f: impl FnOnce(&mut DlRec)) -> Option<DlRec> {
        let mut g = self.recs.lock().unwrap();
        let r = g.get_mut(id)?;
        f(r);
        Some(r.clone())
    }

    pub fn list(&self) -> Vec<DlRec> {
        let mut v: Vec<DlRec> = self.recs.lock().unwrap().values().cloned().collect();
        v.sort_by(|a, b| b.created.cmp(&a.created));
        v
    }

    pub fn completed_path(&self, id: &str) -> Option<PathBuf> {
        let g = self.recs.lock().unwrap();
        let r = g.get(id)?;
        if r.state == "done" && !r.remote {
            let p = self.dir.join(&r.file);
            if p.exists() {
                return Some(p);
            }
        }
        None
    }

    pub fn start(
        self: &Arc<Self>,
        title: String,
        url: String,
        kind: String,
        logo: String,
        ext: String,
        record: bool,
    ) -> DlRec {
        // Évite les doublons : même URL déjà présente et non terminée en erreur.
        {
            let g = self.recs.lock().unwrap();
            if let Some(r) = g.values().find(|r| r.url == url && !record && r.state != "error") {
                return r.clone();
            }
        }
        let id = uuid::Uuid::new_v4().simple().to_string();
        let ext = if ext.is_empty() { if record { "ts".to_string() } else { "mp4".to_string() } } else { ext };
        let stamp = if record { format!(" {}", chrono_stamp()) } else { String::new() };
        let file = format!("{}{} [{}].{}", sanitize(&title), stamp, &id[..6], ext);
        let rec = DlRec {
            id: id.clone(),
            title,
            url,
            kind,
            logo,
            file,
            state: "queued".into(),
            created: now(),
            record,
            remote: self.remote_cfg().is_some(),
            ..Default::default()
        };
        self.recs.lock().unwrap().insert(id.clone(), rec.clone());
        self.persist();
        self.emit(&rec);
        self.spawn_run(id);
        rec
    }

    fn spawn_run(self: &Arc<Self>, id: String) {
        let flag = Arc::new(AtomicU8::new(RUN));
        self.ctl.lock().unwrap().insert(id.clone(), flag.clone());
        let me = self.clone();
        tauri::async_runtime::spawn(async move {
            me.run(&id, flag).await;
            me.ctl.lock().unwrap().remove(&id);
        });
    }

    pub fn pause(&self, id: &str) {
        if let Some(f) = self.ctl.lock().unwrap().get(id) {
            f.store(PAUSE, Ordering::SeqCst);
        }
    }

    pub fn resume(self: &Arc<Self>, id: &str) {
        if self.ctl.lock().unwrap().contains_key(id) {
            return;
        }
        let ok = self
            .update(id, |r| {
                if matches!(r.state.as_str(), "paused" | "error") {
                    r.state = "queued".into();
                    r.error.clear();
                }
            })
            .map(|r| r.state == "queued")
            .unwrap_or(false);
        if ok {
            self.persist();
            self.spawn_run(id.to_string());
        }
    }

    pub fn remove(&self, id: &str) {
        let running = {
            let g = self.ctl.lock().unwrap();
            g.get(id).map(|f| f.store(CANCEL, Ordering::SeqCst)).is_some()
        };
        if running {
            return; // la tâche supprimera elle-même les fichiers
        }
        self.finish_remove(id);
    }

    fn finish_remove(&self, id: &str) {
        let rec = self.recs.lock().unwrap().remove(id);
        if let Some(r) = rec {
            if r.remote {
                if let Some(cfg) = self.remote_cfg() {
                    let name = r.file.clone();
                    tauri::async_runtime::spawn(async move {
                        if let Ok(mut c) = storage::Conn::open(&cfg).await {
                            let _ = c.remove(&name).await;
                        }
                    });
                }
            } else {
                let _ = std::fs::remove_file(self.dir.join(&r.file));
                let _ = std::fs::remove_file(self.dir.join(format!("{}.part", r.file)));
            }
            self.persist();
            if let Some(app) = self.app.get() {
                let _ = app.emit("download-removed", id.to_string());
            }
        }
    }

    async fn run(self: &Arc<Self>, id: &str, flag: Arc<AtomicU8>) {
        let Some(rec) = self.recs.lock().unwrap().get(id).cloned() else { return };

        // Les enregistrements live ne passent pas par la file d'attente.
        let _permit = if rec.record {
            None
        } else {
            let permit = loop {
                match tokio::time::timeout(Duration::from_millis(500), self.slots.acquire()).await {
                    Ok(Ok(p)) => break p,
                    _ => match flag.load(Ordering::SeqCst) {
                        CANCEL => {
                            self.finish_remove(id);
                            return;
                        }
                        PAUSE => {
                            self.set_state(id, "paused", "");
                            return;
                        }
                        _ => {}
                    },
                }
            };
            Some(permit)
        };

        let part = self.dir.join(format!("{}.part", rec.file));
        let final_path = self.dir.join(&rec.file);
        let remote_cfg = if rec.remote { self.remote_cfg() } else { None };
        if rec.remote && remote_cfg.is_none() {
            self.set_state(id, "error", "Stockage réseau non configuré (Réglages → Téléchargements)");
            return;
        }
        let client = self.client.read().unwrap().clone();

        // destination : disque local, ou fichier ouvert directement sur le partage réseau
        let mut offset;
        let mut sink = if let Some(cfg) = &remote_cfg {
            self.set_state(id, "queued", "");
            let w = async { storage::Conn::open(cfg).await?.writer(&rec.file, !rec.record).await };
            match w.await {
                Ok((w, size)) => {
                    offset = size;
                    Sink::Remote(w)
                }
                Err(e) => {
                    self.set_state(id, "error", &e);
                    return;
                }
            }
        } else {
            offset = tokio::fs::metadata(&part).await.map(|m| m.len()).unwrap_or(0);
            Sink::None
        };

        let mut req = client.get(&rec.url);
        if offset > 0 && !rec.record {
            req = req.header(reqwest::header::RANGE, format!("bytes={offset}-"));
        }
        self.set_state(id, if rec.record { "recording" } else { "downloading" }, "");
        let resp = match req.send().await {
            Ok(r) if r.status().is_success() => r,
            Ok(r) => {
                self.set_state(id, "error", &format!("Le serveur a répondu {}", r.status()));
                return;
            }
            Err(e) => {
                self.set_state(id, "error", &crate::xtream::friendly(&e));
                return;
            }
        };
        let resumed = resp.status().as_u16() == 206;
        if !resumed && offset > 0 {
            offset = 0; // le serveur ne gère pas la reprise : on repart de zéro
            if let (Some(cfg), Sink::Remote(_)) = (&remote_cfg, &sink) {
                match storage::Conn::open(cfg).await {
                    Ok(c) => match c.writer(&rec.file, false).await {
                        Ok((w, _)) => sink = Sink::Remote(w),
                        Err(e) => {
                            self.set_state(id, "error", &e);
                            return;
                        }
                    },
                    Err(e) => {
                        self.set_state(id, "error", &e);
                        return;
                    }
                }
            }
        }
        if remote_cfg.is_none() {
            offset = if resumed { offset } else { 0 };
            match tokio::fs::OpenOptions::new().create(true).write(true).append(resumed).truncate(!resumed).open(&part).await {
                Ok(f) => sink = Sink::Local(f),
                Err(e) => {
                    self.set_state(id, "error", &format!("Écriture impossible : {e}"));
                    return;
                }
            }
        }
        let total = resp.content_length().map(|l| l + offset).unwrap_or(0);
        self.update(id, |r| {
            r.total = total;
            r.done = offset;
        });

        let mut done = offset;
        let mut stream = resp.bytes_stream();
        let mut last_emit = Instant::now();
        loop {
            match flag.load(Ordering::SeqCst) {
                CANCEL => {
                    drop(sink);
                    self.finish_remove(id);
                    return;
                }
                PAUSE => {
                    let remote_done = matches!(sink, Sink::Remote(_));
                    if let Err(e) = sink.finish().await {
                        self.set_state(id, "error", &e);
                        return;
                    }
                    if rec.record {
                        if !remote_done {
                            let _ = tokio::fs::rename(&part, &final_path).await;
                        }
                        self.update(id, |r| {
                            r.state = "done".into();
                            r.total = done;
                            r.done = done;
                        });
                    } else {
                        self.update(id, |r| {
                            r.state = "paused".into();
                            r.done = done;
                        });
                    }
                    self.persist();
                    self.emit_current(id);
                    return;
                }
                _ => {}
            }
            match tokio::time::timeout(Duration::from_secs(30), stream.next()).await {
                Err(_) => {
                    let _ = sink.finish().await;
                    self.set_state(id, "error", "Connexion perdue (délai dépassé)");
                    return;
                }
                Ok(None) => break,
                Ok(Some(Err(e))) => {
                    let _ = sink.finish().await;
                    self.set_state(id, "error", &crate::xtream::friendly(&e));
                    return;
                }
                Ok(Some(Ok(chunk))) => {
                    if let Err(e) = sink.write(&chunk).await {
                        self.set_state(id, "error", &format!("Écriture impossible : {e}"));
                        return;
                    }
                    done += chunk.len() as u64;
                    if last_emit.elapsed() > Duration::from_millis(400) {
                        last_emit = Instant::now();
                        if let Some(r) = self.update(id, |r| r.done = done) {
                            self.emit(&r);
                        }
                    }
                }
            }
        }
        let remote_done = matches!(sink, Sink::Remote(_));
        if let Err(e) = sink.finish().await {
            self.set_state(id, "error", &format!("Écriture impossible : {e}"));
            return;
        }
        if !remote_done && tokio::fs::rename(&part, &final_path).await.is_err() {
            self.set_state(id, "error", "Impossible de finaliser le fichier");
            return;
        }
        self.update(id, |r| {
            r.state = "done".into();
            r.total = done;
            r.done = done;
        });
        self.persist();
        self.emit_current(id);
    }

    fn emit_current(&self, id: &str) {
        let rec = self.recs.lock().unwrap().get(id).cloned();
        if let Some(r) = rec {
            self.emit(&r);
        }
    }

    fn set_state(&self, id: &str, state: &str, error: &str) {
        if let Some(r) = self.update(id, |r| {
            r.state = state.to_string();
            r.error = error.to_string();
        }) {
            self.persist();
            self.emit(&r);
        }
    }
}

/// Horodatage lisible sans dépendance supplémentaire : AAAAMMJJ-HHMMSS (UTC).
fn chrono_stamp() -> String {
    let t = now();
    let days = t.div_euclid(86400);
    let secs = t.rem_euclid(86400);
    // algorithme civil_from_days (Howard Hinnant)
    let z = days + 719468;
    let era = z.div_euclid(146097);
    let doe = z.rem_euclid(146097);
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    format!("{y:04}{m:02}{d:02}-{:02}{:02}{:02}", secs / 3600, (secs % 3600) / 60, secs % 60)
}
