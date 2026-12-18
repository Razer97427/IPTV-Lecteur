use crate::{
    downloads::{DlRec, Manager},
    epg, m3u,
    models::*,
    proxy, store, xtream,
};
use serde::{Deserialize, Serialize};
use std::{
    collections::{HashMap, HashSet},
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, AtomicI64, Ordering},
        Arc, Mutex, RwLock,
    },
    time::Duration,
};
use tauri::{AppHandle, Emitter, Manager as _, State};

pub struct Active {
    pub profile: Profile,
    pub catalog: Arc<Catalog>,
    pub user: UserData,
    pub account: Option<xtream::AccountInfo>,
}

pub struct AppState {
    pub dir: PathBuf,
    pub settings: Mutex<Settings>,
    pub http: Arc<RwLock<reqwest::Client>>,
    pub proxy_cfg: Arc<RwLock<proxy::ProxyConfig>>,
    pub profiles: Mutex<Vec<Profile>>,
    pub active: Mutex<Option<Active>>,
    pub dl: Arc<Manager>,
    pub port: u16,
    pub token: String,
    /// Fin du déverrouillage parental de la session (secondes Unix).
    pub unlocked_until: AtomicI64,
    pub epg: Mutex<Option<Arc<epg::EpgStore>>>,
    pub epg_busy: AtomicBool,
    /// Serveur de configuration à distance (écran « Configurer depuis un autre appareil »), s'il est ouvert.
    pub provision: Mutex<Option<crate::provision::Running>>,
}

const UA_FALLBACKS: &[&str] = &[
    "okhttp/4.12.0",
    "IPTVSmartersPro",
    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
    "Lavf/60.16.100",
    "TiviMate/5.1.6 (Android 13)",
];

type St<'a> = State<'a, AppState>;

fn client(st: &AppState) -> reqwest::Client {
    st.http.read().unwrap().clone()
}

fn active_profile(st: &AppState) -> Result<Profile, String> {
    st.active
        .lock()
        .unwrap()
        .as_ref()
        .map(|a| a.profile.clone())
        .ok_or_else(|| "Aucun profil connecté".to_string())
}

// ---------------------------------------------------------------- profils

#[tauri::command]
pub fn list_profiles(st: St) -> Vec<Profile> {
    st.profiles.lock().unwrap().clone()
}

#[tauri::command]
pub fn save_profile(st: St, mut profile: Profile) -> Result<Profile, String> {
    if profile.name.trim().is_empty() {
        return Err("Donne un nom au profil".into());
    }
    if profile.kind == "xtream" {
        if profile.server.trim().is_empty() || profile.username.trim().is_empty() {
            return Err("Serveur et identifiant sont obligatoires".into());
        }
        profile.server = xtream::normalize_server(&profile.server);
    } else if profile.url.trim().is_empty() {
        return Err("L'URL de la playlist est obligatoire".into());
    }
    if profile.id.is_empty() {
        profile.id = uuid::Uuid::new_v4().simple().to_string();
    }
    let mut g = st.profiles.lock().unwrap();
    match g.iter_mut().find(|p| p.id == profile.id) {
        Some(p) => *p = profile.clone(),
        None => g.push(profile.clone()),
    }
    store::save_json(&st.dir.join("profiles.json"), &*g)?;
    Ok(profile)
}

#[tauri::command]
pub fn delete_profile(st: St, id: String) -> Result<(), String> {
    let mut g = st.profiles.lock().unwrap();
    g.retain(|p| p.id != id);
    store::save_json(&st.dir.join("profiles.json"), &*g)?;
    for f in [format!("catalog_{id}.json"), format!("user_{id}.json"), format!("epg_{id}.gz")] {
        let _ = std::fs::remove_file(st.dir.join(f));
    }
    let mut a = st.active.lock().unwrap();
    if a.as_ref().map(|x| x.profile.id == id).unwrap_or(false) {
        *a = None;
    }
    Ok(())
}

#[derive(Serialize)]
pub struct ProvisionInfo {
    url: String,
    /// QR code (SVG) de l'adresse
    qr: String,
    /// autres adresses possibles si l'appareil a plusieurs cartes réseau
    others: Vec<String>,
    expires_in: u64,
}

/// Ouvre la page de configuration à distance sur le réseau local (jusqu'à `provision_stop` ou 10 minutes).
#[tauri::command]
pub async fn provision_start(app: AppHandle, st: St<'_>) -> Result<ProvisionInfo, String> {
    let ips = crate::provision::lan_ips();
    if ips.is_empty() {
        return Err("Aucun réseau local détecté : connecte cet appareil au Wi-Fi ou au réseau filaire.".into());
    }
    *st.provision.lock().unwrap() = None; // arrête une session précédente
    let token = uuid::Uuid::new_v4().simple().to_string();
    let (port, stop) = crate::provision::serve(app, token.clone()).await?;
    *st.provision.lock().unwrap() = Some(crate::provision::Running { token: token.clone(), _stop: stop });
    let urls: Vec<String> = ips.iter().map(|ip| format!("http://{ip}:{port}/{token}")).collect();
    Ok(ProvisionInfo { qr: crate::provision::qr_svg(&urls[0])?, url: urls[0].clone(), others: urls[1..].to_vec(), expires_in: crate::provision::LIFETIME_SECS })
}

#[tauri::command]
pub fn provision_stop(st: St) {
    *st.provision.lock().unwrap() = None;
}

/// Analyse une URL M3U "get.php?username=..&password=.." et en déduit un profil Xtream.
#[tauri::command]
pub fn parse_m3u_link(link: String) -> Option<Profile> {
    let u = url::Url::parse(link.trim()).ok()?;
    let mut user = String::new();
    let mut pass = String::new();
    for (k, v) in u.query_pairs() {
        match k.as_ref() {
            "username" => user = v.to_string(),
            "password" => pass = v.to_string(),
            _ => {}
        }
    }
    if user.is_empty() || pass.is_empty() {
        return None;
    }
    let mut origin = format!("{}://{}", u.scheme(), u.host_str()?);
    if let Some(p) = u.port() {
        origin.push_str(&format!(":{p}"));
    }
    Some(Profile {
        kind: "xtream".into(),
        server: origin,
        username: user,
        password: pass,
        ..Default::default()
    })
}

// ---------------------------------------------------------------- connexion

#[derive(Serialize)]
pub struct Counts {
    live: usize,
    vod: usize,
    series: usize,
}

#[derive(Serialize)]
pub struct ConnectInfo {
    profile: Profile,
    account: Option<xtream::AccountInfo>,
    counts: Counts,
    fetched_at: i64,
    offline: bool,
}

fn load_catalog(path: PathBuf) -> Option<Catalog> {
    let mut c: Catalog = store::load_json_opt(&path)?;
    c.prepare();
    Some(c)
}

#[tauri::command]
pub async fn connect(
    app: AppHandle,
    st: St<'_>,
    profile_id: String,
    refresh: bool,
) -> Result<ConnectInfo, String> {
    let profile = st
        .profiles
        .lock()
        .unwrap()
        .iter()
        .find(|p| p.id == profile_id)
        .cloned()
        .ok_or("Profil introuvable")?;
    let progress = |s: &str| {
        let _ = app.emit("connect-progress", s.to_string());
    };

    // User-Agent propre au profil
    if !profile.user_agent.trim().is_empty() {
        let mut s = st.settings.lock().unwrap().clone();
        s.user_agent = profile.user_agent.clone();
        *st.http.write().unwrap() = crate::build_client(&s);
    } else {
        let s = st.settings.lock().unwrap().clone();
        *st.http.write().unwrap() = crate::build_client(&s);
    }
    let mut http = client(&st);
    let mut profile = profile;

    let cache_path = st.dir.join(format!("catalog_{}.json", profile.id));
    progress("Lecture du cache…");
    let cache = {
        let p = cache_path.clone();
        tauri::async_runtime::spawn_blocking(move || load_catalog(p))
            .await
            .map_err(|e| e.to_string())?
    };

    // ancien cache d'une playlist M3U (une entrée par épisode) : on le retélécharge pour regrouper les séries
    let cache = cache.filter(|c| profile.kind == "xtream" || c.series.is_empty() || !c.episodes.is_empty());

    let mut account = None;
    let mut offline = false;
    if profile.kind == "xtream" {
        progress("Authentification…");
        let mut auth = xtream::authenticate(&http, &profile).await;
        // Accès refusé : certains panels n'acceptent que certains lecteurs, on essaie d'autres User-Agent.
        if matches!(&auth, Err(e) if xtream::is_denied(e)) {
            let base = st.settings.lock().unwrap().clone();
            for ua in UA_FALLBACKS {
                if *ua == profile.user_agent || *ua == base.user_agent {
                    continue;
                }
                progress(&format!("Accès refusé, essai avec « {ua} »…"));
                let mut s = base.clone();
                s.user_agent = ua.to_string();
                let c = crate::build_client(&s);
                if let Ok(a) = xtream::authenticate(&c, &profile).await {
                    *st.http.write().unwrap() = c.clone();
                    http = c;
                    profile.user_agent = ua.to_string();
                    {
                        let mut g = st.profiles.lock().unwrap();
                        if let Some(p) = g.iter_mut().find(|p| p.id == profile.id) {
                            p.user_agent = ua.to_string();
                        }
                        let _ = store::save_json(&st.dir.join("profiles.json"), &*g);
                    }
                    auth = Ok(a);
                    break;
                }
            }
        }
        match auth {
            Ok(a) => account = Some(a),
            Err(e) => {
                if cache.is_none() {
                    return Err(e);
                }
                offline = true;
            }
        }
    }

    let hours = st.settings.lock().unwrap().refresh_hours as i64;
    // 0 = mise à jour manuelle uniquement : le cache sert tant qu'on ne demande pas d'actualiser
    let fresh_cache = cache
        .as_ref()
        .map(|c| hours == 0 || now() - c.fetched_at < hours * 3600)
        .unwrap_or(false);
    let catalog: Catalog = if cache.is_some() && ((!refresh && fresh_cache) || offline) {
        cache.unwrap()
    } else {
        progress("Téléchargement du catalogue…");
        let fetched = if profile.kind == "xtream" {
            xtream::fetch_catalog(&http, &profile).await.map(|f| Catalog {
                live_cats: f.live_cats,
                vod_cats: f.vod_cats,
                series_cats: f.series_cats,
                live: f.live,
                vod: f.vod,
                series: f.series,
                episodes: Vec::new(),
                fetched_at: now(),
                epg_url: String::new(),
            })
        } else {
            fetch_m3u(&http, &profile).await
        };
        match fetched {
            Ok(mut c) => {
                progress("Indexation…");
                c.prepare();
                let path = cache_path.clone();
                // sauvegarde du cache hors du chemin critique
                let snapshot = serde_json::to_vec(&c).ok();
                tauri::async_runtime::spawn_blocking(move || {
                    if let Some(b) = snapshot {
                        let tmp = path.with_extension("tmp");
                        if std::fs::write(&tmp, b).is_ok() {
                            let _ = std::fs::rename(&tmp, &path);
                        }
                    }
                });
                c
            }
            Err(e) => match cache {
                Some(c) => {
                    offline = true;
                    c
                }
                None => return Err(e),
            },
        }
    };

    let user: UserData = store::load_json(&st.dir.join(format!("user_{}.json", profile.id)));
    let info = ConnectInfo {
        profile: profile.clone(),
        account: account.clone(),
        counts: Counts {
            live: catalog.live.len(),
            vod: catalog.vod.len(),
            series: catalog.series.len(),
        },
        fetched_at: catalog.fetched_at,
        offline,
    };
    *st.active.lock().unwrap() = Some(Active {
        profile: profile.clone(),
        catalog: Arc::new(catalog),
        user,
        account,
    });
    {
        let mut s = st.settings.lock().unwrap();
        s.last_profile = profile.id.clone();
        let _ = store::save_json(&st.dir.join("settings.json"), &*s);
    }
    Ok(info)
}

async fn fetch_m3u(http: &reqwest::Client, p: &Profile) -> Result<Catalog, String> {
    let resp = http
        .get(p.url.trim())
        .timeout(Duration::from_secs(180))
        .send()
        .await
        .map_err(|e| format!("Connexion impossible : {}", xtream::friendly(&e)))?;
    if !resp.status().is_success() {
        return Err(format!("Le serveur a répondu {}", resp.status()));
    }
    let bytes = resp.bytes().await.map_err(|e| format!("Lecture interrompue : {}", xtream::friendly(&e)))?;
    let parsed = tauri::async_runtime::spawn_blocking(move || m3u::parse(&String::from_utf8_lossy(&bytes)))
        .await
        .map_err(|e| e.to_string())?;
    if parsed.live.is_empty() && parsed.vod.is_empty() && parsed.series.is_empty() {
        return Err("Cette playlist est vide ou n'est pas un fichier M3U valide".into());
    }
    Ok(Catalog {
        live_cats: parsed.live_cats,
        vod_cats: parsed.vod_cats,
        series_cats: parsed.series_cats,
        live: parsed.live,
        vod: parsed.vod,
        series: parsed.series,
        episodes: parsed.episodes,
        fetched_at: now(),
        epg_url: parsed.epg_url,
    })
}

#[tauri::command]
pub fn get_account(st: St) -> Option<xtream::AccountInfo> {
    st.active.lock().unwrap().as_ref().and_then(|a| a.account.clone())
}

// ---------------------------------------------------------------- catalogue

// ---------------------------------------------------------------- contrôle parental

const UNLOCK_SECS: i64 = 30 * 60;

fn session_unlocked(st: &AppState) -> bool {
    st.unlocked_until.load(Ordering::SeqCst) > now()
}

fn hash_pin(pin: &str) -> String {
    use sha2::{Digest, Sha256};
    let mut h = Sha256::new();
    h.update(b"iptv-lecteur/pin/v1:");
    h.update(pin.as_bytes());
    h.finalize().iter().map(|b| format!("{b:02x}")).collect()
}

#[derive(Serialize)]
pub struct PinStatus {
    set: bool,
    unlocked: bool,
}

#[tauri::command]
pub fn pin_status(st: St) -> PinStatus {
    PinStatus { set: !st.settings.lock().unwrap().pin_hash.is_empty(), unlocked: session_unlocked(&st) }
}

/// Définit, change ou supprime le code PIN (new vide = suppression). `old` est exigé s'il existe déjà un code.
#[tauri::command]
pub fn set_pin(st: St, old: String, new: String) -> Result<(), String> {
    let mut s = st.settings.lock().unwrap();
    if !s.pin_hash.is_empty() && hash_pin(old.trim()) != s.pin_hash {
        return Err("Code actuel incorrect".into());
    }
    let new = new.trim();
    if new.is_empty() {
        s.pin_hash.clear();
    } else {
        if !(4..=8).contains(&new.len()) || !new.bytes().all(|b| b.is_ascii_digit()) {
            return Err("Le code doit contenir 4 à 8 chiffres".into());
        }
        s.pin_hash = hash_pin(new);
    }
    store::save_json(&st.dir.join("settings.json"), &*s)?;
    st.unlocked_until.store(0, Ordering::SeqCst);
    Ok(())
}

/// Vérifie le code ; s'il est bon, déverrouille les contenus protégés pendant 30 minutes.
#[tauri::command]
pub fn unlock(st: St, pin: String) -> Result<bool, String> {
    let set = st.settings.lock().unwrap().pin_hash.clone();
    if set.is_empty() {
        return Ok(true);
    }
    if hash_pin(pin.trim()) == set {
        st.unlocked_until.store(now() + UNLOCK_SECS, Ordering::SeqCst);
        Ok(true)
    } else {
        Ok(false)
    }
}

#[tauri::command]
pub fn lock_now(st: St) {
    st.unlocked_until.store(0, Ordering::SeqCst);
}

// ---------------------------------------------------------------- catalogue

/// "kind:xxx" → xxx, pour un type donné.
fn ids_of(set: &HashSet<String>, kind: &str) -> HashSet<String> {
    let pre = format!("{kind}:");
    set.iter().filter_map(|k| k.strip_prefix(pre.as_str()).map(|s| s.to_string())).collect()
}

fn snapshot(st: &AppState) -> Result<(Arc<Catalog>, UserData), String> {
    let g = st.active.lock().unwrap();
    let a = g.as_ref().ok_or("Aucun profil connecté")?;
    Ok((a.catalog.clone(), a.user.clone()))
}

/// Catégories invisibles pour un type : masquées, adultes cachées, verrouillées (tant que le code n'est pas saisi).
fn blocked_cats(st: &AppState, catalog: &Catalog, user: &UserData, settings: &Settings, kind: &str) -> HashSet<String> {
    let mut b = ids_of(&user.hidden_cats, kind);
    let adult = || catalog.cats(kind).iter().filter(|c| is_adult(&c.name)).map(|c| c.id.clone());
    if settings.hide_adult {
        b.extend(adult());
    }
    if !session_unlocked(st) {
        b.extend(ids_of(&user.locked_cats, kind));
        if !settings.pin_hash.is_empty() && !settings.hide_adult {
            b.extend(adult());
        }
    }
    b
}

#[derive(Serialize)]
pub struct CatOut {
    id: String,
    name: String,
    count: usize,
    pinned: bool,
    hidden: bool,
    locked: bool,
    auto_locked: bool,
}

/// `manage` = true : renvoie aussi les catégories masquées (écran de gestion).
#[tauri::command]
pub fn get_categories(st: St, kind: String, manage: Option<bool>) -> Result<Vec<CatOut>, String> {
    let (catalog, user) = snapshot(&st)?;
    let settings = st.settings.lock().unwrap().clone();
    let manage = manage.unwrap_or(false);
    let unlocked = session_unlocked(&st);
    let pin_set = !settings.pin_hash.is_empty();
    let hidden = ids_of(&user.hidden_cats, &kind);
    let locked = ids_of(&user.locked_cats, &kind);
    let pinned = ids_of(&user.pinned_cats, &kind);
    let mut out: Vec<CatOut> = catalog
        .cats(&kind)
        .iter()
        .filter_map(|c| {
            let adult = is_adult(&c.name);
            if settings.hide_adult && adult {
                return None;
            }
            let is_hidden = hidden.contains(&c.id);
            let manual = locked.contains(&c.id);
            let auto = adult && pin_set && !settings.hide_adult;
            if !manage {
                if is_hidden {
                    return None;
                }
                if settings.hide_locked && (manual || auto) && !unlocked {
                    return None;
                }
            }
            Some(CatOut {
                id: c.id.clone(),
                name: c.name.clone(),
                count: c.count,
                pinned: pinned.contains(&c.id),
                hidden: is_hidden,
                locked: manual || auto,
                auto_locked: auto && !manual,
            })
        })
        .collect();
    out.sort_by_key(|c| !c.pinned); // tri stable : les épinglées en premier
    Ok(out)
}

/// flag : "pin" | "hide" | "lock"
#[tauri::command]
pub fn set_cat_flag(st: St, kind: String, cat: String, flag: String, on: bool) -> Result<(), String> {
    if flag == "lock" {
        let pin_set = !st.settings.lock().unwrap().pin_hash.is_empty();
        if !pin_set {
            return Err("Définis d'abord un code PIN (Réglages → Contrôle parental)".into());
        }
        if !on && !session_unlocked(&st) {
            return Err("Saisis le code PIN pour retirer un verrou".into());
        }
    }
    {
        let mut g = st.active.lock().unwrap();
        let a = g.as_mut().ok_or("Aucun profil connecté")?;
        let key = format!("{kind}:{cat}");
        let set = match flag.as_str() {
            "pin" => &mut a.user.pinned_cats,
            "hide" => &mut a.user.hidden_cats,
            "lock" => &mut a.user.locked_cats,
            _ => return Err("Action inconnue".into()),
        };
        if on {
            set.insert(key);
        } else {
            set.remove(&key);
        }
    }
    save_user(&st);
    Ok(())
}

#[tauri::command]
pub fn set_item_hidden(st: St, kind: String, id: String, on: bool) -> Result<(), String> {
    {
        let mut g = st.active.lock().unwrap();
        let a = g.as_mut().ok_or("Aucun profil connecté")?;
        let key = format!("{kind}:{id}");
        if on {
            a.user.hidden_items.insert(key);
        } else {
            a.user.hidden_items.remove(&key);
        }
    }
    save_user(&st);
    Ok(())
}

#[derive(Serialize)]
pub struct HiddenEntry {
    kind: String,
    id: String,
    name: String,
    /// "cat" | "item"
    what: String,
}

#[tauri::command]
pub fn list_hidden(st: St) -> Result<Vec<HiddenEntry>, String> {
    let (catalog, user) = snapshot(&st)?;
    let mut out = Vec::new();
    for key in &user.hidden_cats {
        if let Some((k, id)) = key.split_once(':') {
            let name = catalog.cats(k).iter().find(|c| c.id == id).map(|c| c.name.clone()).unwrap_or_else(|| id.to_string());
            out.push(HiddenEntry { kind: k.into(), id: id.into(), name, what: "cat".into() });
        }
    }
    for key in &user.hidden_items {
        if let Some((k, id)) = key.split_once(':') {
            let name = find_item(&catalog, k, id).map(|i| i.name.clone()).unwrap_or_else(|| id.to_string());
            out.push(HiddenEntry { kind: k.into(), id: id.into(), name, what: "item".into() });
        }
    }
    out.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
    Ok(out)
}

#[derive(Serialize)]
pub struct ItemOut {
    #[serde(flatten)]
    item: Item,
    fav: bool,
}

#[derive(Serialize)]
pub struct Page {
    total: usize,
    items: Vec<ItemOut>,
}

struct Selection {
    catalog: Arc<Catalog>,
    kind: String,
    idx: Vec<usize>,
    favs: HashSet<String>,
}

impl Selection {
    fn page(&self, offset: usize, limit: usize) -> Page {
        let items = self.catalog.items(&self.kind);
        Page {
            total: self.idx.len(),
            items: self
                .idx
                .iter()
                .skip(offset)
                .take(limit.min(200))
                .map(|&i| {
                    let it = &items[i];
                    ItemOut { fav: self.favs.contains(&format!("{}:{}", it.kind, it.id)), item: it.clone() }
                })
                .collect(),
        }
    }
}

/// Applique catégorie, recherche, tri et toutes les règles de visibilité (masqué, verrouillé, adulte).
fn select(st: &AppState, kind: &str, cat: &str, query: &str, sort: Option<&str>) -> Result<Selection, String> {
    let (catalog, user) = snapshot(st)?;
    let settings = st.settings.lock().unwrap().clone();
    let blocked = blocked_cats(st, &catalog, &user, &settings, kind);
    let hidden_items = ids_of(&user.hidden_items, kind);
    let fav_ids = ids_of(&user.favorites, kind);
    let group_ids: HashSet<String> = match cat.strip_prefix("grp:") {
        Some(gid) => user
            .groups
            .iter()
            .find(|g| g.id == gid)
            .map(|g| ids_of(&g.items.iter().cloned().collect(), kind))
            .unwrap_or_default(),
        None => HashSet::new(),
    };
    let recent_pos: HashMap<&str, usize> = user.recents.iter().enumerate().map(|(i, id)| (id.as_str(), i)).collect();
    let q = query.trim().to_lowercase();
    let terms: Vec<&str> = q.split_whitespace().collect();
    let live_recent = kind == "live" && cat == "recent";
    let sort = sort.map(|s| s.to_string()).unwrap_or_else(|| if cat == "recent" && kind != "live" { "added".into() } else { "default".into() });

    let items = catalog.items(kind);
    let mut idx: Vec<usize> = items
        .iter()
        .enumerate()
        .filter(|(_, it)| {
            if blocked.contains(it.cat.as_str()) || hidden_items.contains(it.id.as_str()) {
                return false;
            }
            let in_cat = match cat {
                "all" => true,
                "recent" => !live_recent || recent_pos.contains_key(it.id.as_str()),
                "fav" => fav_ids.contains(it.id.as_str()),
                c if c.starts_with("grp:") => group_ids.contains(it.id.as_str()),
                c => it.cat == c,
            };
            in_cat && terms.iter().all(|t| it.lname.contains(t))
        })
        .map(|(i, _)| i)
        .collect();

    if live_recent {
        idx.sort_by_key(|&i| recent_pos.get(items[i].id.as_str()).copied().unwrap_or(usize::MAX));
    } else {
        match sort.as_str() {
            "added" => idx.sort_by(|&a, &b| items[b].added.cmp(&items[a].added)),
            "name" => idx.sort_by(|&a, &b| items[a].lname.cmp(&items[b].lname)),
            "rating" => idx.sort_by(|&a, &b| {
                let r = |i: usize| items[i].rating.parse::<f64>().unwrap_or(0.0);
                r(b).partial_cmp(&r(a)).unwrap_or(std::cmp::Ordering::Equal)
            }),
            _ => {}
        }
    }
    Ok(Selection { catalog, kind: kind.to_string(), idx, favs: user.favorites })
}

#[tauri::command]
pub fn get_items(
    st: St,
    kind: String,
    cat: Option<String>,
    query: Option<String>,
    sort: Option<String>,
    offset: usize,
    limit: usize,
) -> Result<Page, String> {
    let sel = select(&st, &kind, &cat.unwrap_or_else(|| "all".into()), &query.unwrap_or_default(), sort.as_deref())?;
    Ok(sel.page(offset, limit))
}

#[derive(Serialize)]
pub struct SearchOut {
    live: Page,
    vod: Page,
    series: Page,
}

/// Recherche dans les trois catalogues à la fois.
#[tauri::command]
pub fn search_all(st: St, query: String, limit: usize) -> Result<SearchOut, String> {
    let one = |k: &str| select(&st, k, "all", &query, None).map(|s| s.page(0, limit));
    Ok(SearchOut { live: one("live")?, vod: one("vod")?, series: one("series")? })
}

#[derive(Serialize)]
pub struct Located {
    item: ItemOut,
    /// position dans la liste complète des chaînes (pour continuer à zapper à partir de là)
    index: usize,
}

/// Saute à une chaîne par son numéro (touches 0-9 de la télécommande).
#[tauri::command]
pub fn locate_live(st: St, num: i64) -> Result<Option<Located>, String> {
    let sel = select(&st, "live", "all", "", None)?;
    let items = sel.catalog.items("live");
    let pos = sel.idx.iter().position(|&i| items[i].num == num);
    Ok(pos.map(|p| {
        let it = &items[sel.idx[p]];
        Located { item: ItemOut { fav: sel.favs.contains(&format!("live:{}", it.id)), item: it.clone() }, index: p }
    }))
}

#[tauri::command]
pub fn touch_recent(st: St, id: String) {
    if let Some(a) = st.active.lock().unwrap().as_mut() {
        a.user.recents.retain(|x| x != &id);
        a.user.recents.insert(0, id);
        a.user.recents.truncate(30);
    }
    save_user(&st);
}

// ---------------------------------------------------------------- groupes personnalisés

#[derive(Serialize)]
pub struct GroupOut {
    id: String,
    name: String,
    count: usize,
}

fn group_out(g: &Group, kind: Option<&str>) -> GroupOut {
    let pre = kind.map(|k| format!("{k}:"));
    GroupOut {
        id: g.id.clone(),
        name: g.name.clone(),
        count: g.items.iter().filter(|i| pre.as_ref().map(|p| i.starts_with(p.as_str())).unwrap_or(true)).count(),
    }
}

#[tauri::command]
pub fn list_groups(st: St, kind: Option<String>) -> Vec<GroupOut> {
    let g = st.active.lock().unwrap();
    let Some(a) = g.as_ref() else { return vec![] };
    a.user.groups.iter().map(|x| group_out(x, kind.as_deref())).collect()
}

#[tauri::command]
pub fn create_group(st: St, name: String) -> Result<GroupOut, String> {
    let name = name.trim().to_string();
    if name.is_empty() {
        return Err("Donne un nom au groupe".into());
    }
    let out = {
        let mut g = st.active.lock().unwrap();
        let a = g.as_mut().ok_or("Aucun profil connecté")?;
        let grp = Group { id: uuid::Uuid::new_v4().simple().to_string()[..8].to_string(), name, items: vec![] };
        a.user.groups.push(grp.clone());
        group_out(&grp, None)
    };
    save_user(&st);
    Ok(out)
}

#[tauri::command]
pub fn rename_group(st: St, id: String, name: String) -> Result<(), String> {
    {
        let mut g = st.active.lock().unwrap();
        let a = g.as_mut().ok_or("Aucun profil connecté")?;
        if let Some(x) = a.user.groups.iter_mut().find(|x| x.id == id) {
            x.name = name.trim().to_string();
        }
    }
    save_user(&st);
    Ok(())
}

#[tauri::command]
pub fn delete_group(st: St, id: String) {
    if let Some(a) = st.active.lock().unwrap().as_mut() {
        a.user.groups.retain(|x| x.id != id);
    }
    save_user(&st);
}

/// Ajoute l'élément au groupe, ou l'en retire s'il y est déjà. Renvoie true si l'élément est maintenant dans le groupe.
#[tauri::command]
pub fn toggle_in_group(st: St, id: String, kind: String, item_id: String) -> Result<bool, String> {
    let now_in = {
        let mut g = st.active.lock().unwrap();
        let a = g.as_mut().ok_or("Aucun profil connecté")?;
        let grp = a.user.groups.iter_mut().find(|x| x.id == id).ok_or("Groupe introuvable")?;
        let key = format!("{kind}:{item_id}");
        if let Some(p) = grp.items.iter().position(|x| x == &key) {
            grp.items.remove(p);
            false
        } else {
            grp.items.push(key);
            true
        }
    };
    save_user(&st);
    Ok(now_in)
}

/// Identifiants des groupes qui contiennent déjà l'élément.
#[tauri::command]
pub fn groups_of(st: St, kind: String, item_id: String) -> Vec<String> {
    let key = format!("{kind}:{item_id}");
    let g = st.active.lock().unwrap();
    g.as_ref()
        .map(|a| a.user.groups.iter().filter(|x| x.items.contains(&key)).map(|x| x.id.clone()).collect())
        .unwrap_or_default()
}


#[tauri::command]
pub async fn get_vod_info(st: St<'_>, id: String) -> Result<xtream::VodInfo, String> {
    let p = active_profile(&st)?;
    if p.kind != "xtream" {
        return Err("Détails indisponibles pour une playlist M3U".into());
    }
    xtream::vod_info(&client(&st), &p, &id).await
}

/// Secours TMDB (désactivé tant qu'aucune clé n'est saisie dans les réglages).
#[tauri::command]
pub async fn get_tmdb_info(st: St<'_>, kind: String, title: String, year: Option<String>, french_only: Option<bool>) -> Result<Option<crate::tmdb::TmdbInfo>, String> {
    // clé saisie dans les réglages, sinon celle intégrée dans keys.rs (vide = Cinemeta seul)
    let key = {
        let k = st.settings.lock().unwrap().tmdb_key.trim().to_string();
        if k.is_empty() { crate::keys::TMDB_KEY.trim().to_string() } else { k }
    };
    let tvdb = {
        let k = st.settings.lock().unwrap().tvdb_key.trim().to_string();
        if k.is_empty() { crate::keys::TVDB_KEY.trim().to_string() } else { k }
    };
    crate::tmdb::lookup(&key, &tvdb, &kind, &title, year.as_deref(), french_only.unwrap_or(false)).await
}

#[tauri::command]
pub async fn check_tvdb_key(key: String) -> Result<(), String> {
    crate::tmdb::check_tvdb(&key).await
}

#[tauri::command]
pub async fn check_tmdb_key(key: String) -> Result<(), String> {
    crate::tmdb::check_key(&key).await
}

#[tauri::command]
pub async fn get_series_info(st: St<'_>, id: String) -> Result<xtream::SeriesInfo, String> {
    let p = active_profile(&st)?;
    if p.kind != "xtream" {
        return m3u_series_info(&st, &id);
    }
    xtream::series_info(&client(&st), &p, &id).await
}

/// Fiche d'une série de playlist M3U : épisodes regroupés par saison, dans l'ordre.
fn m3u_series_info(st: &AppState, id: &str) -> Result<xtream::SeriesInfo, String> {
    let catalog = st.active.lock().unwrap().as_ref().map(|a| a.catalog.clone()).ok_or("Aucun profil connecté")?;
    series_info_from(&catalog, id)
}

fn series_info_from(catalog: &Catalog, id: &str) -> Result<xtream::SeriesInfo, String> {
    let show = find_item(catalog, "series", id).ok_or("Série introuvable dans la playlist")?;
    let mut eps: Vec<&Item> = catalog.episodes.iter().filter(|e| e.parent == id).collect();
    eps.sort_by_key(|e| (e.season, e.episode, e.num));
    let mut seasons: Vec<xtream::Season> = Vec::new();
    for e in eps {
        if seasons.last().map(|s| s.number != e.season as i64).unwrap_or(true) {
            seasons.push(xtream::Season { number: e.season as i64, episodes: Vec::new() });
        }
        let s = seasons.last_mut().unwrap();
        let num = if e.episode > 0 { e.episode as i64 } else { s.episodes.len() as i64 + 1 };
        // un épisode sans titre propre reprend le nom de la série : on évite de le répéter
        let title = if e.name.to_lowercase() == show.name.to_lowercase() { String::new() } else { e.name.clone() };
        s.episodes.push(xtream::Episode { id: e.id.clone(), num, title, ext: e.ext.clone(), image: e.logo.clone(), ..Default::default() });
    }
    Ok(xtream::SeriesInfo { name: show.name.clone(), cover: show.logo.clone(), seasons, ..Default::default() })
}

#[tauri::command]
pub async fn get_epg(st: St<'_>, id: String) -> Result<Vec<xtream::EpgEntry>, String> {
    let p = active_profile(&st)?;
    if p.kind != "xtream" {
        return Ok(vec![]);
    }
    xtream::short_epg(&client(&st), &p, &id).await
}

// ---------------------------------------------------------------- favoris & historique

fn save_user(st: &AppState) {
    let g = st.active.lock().unwrap();
    if let Some(a) = g.as_ref() {
        let _ = store::save_json(&st.dir.join(format!("user_{}.json", a.profile.id)), &a.user);
    }
}

#[tauri::command]
pub fn toggle_favorite(st: St, kind: String, id: String) -> Result<bool, String> {
    let key = format!("{kind}:{id}");
    let now_fav = {
        let mut g = st.active.lock().unwrap();
        let a = g.as_mut().ok_or("Aucun profil connecté")?;
        if !a.user.favorites.remove(&key) {
            a.user.favorites.insert(key);
            true
        } else {
            false
        }
    };
    save_user(&st);
    Ok(now_fav)
}

#[tauri::command]
#[allow(clippy::too_many_arguments)]
pub fn save_progress(
    st: St,
    kind: String,
    id: String,
    title: String,
    logo: String,
    ext: String,
    pos: f64,
    dur: f64,
    series_id: Option<String>,
) -> Result<(), String> {
    {
        let mut g = st.active.lock().unwrap();
        let a = g.as_mut().ok_or("Aucun profil connecté")?;
        let key = format!("{kind}:{id}");
        if dur > 0.0 && pos / dur > 0.95 {
            a.user.history.remove(&key); // terminé
        } else if pos > 5.0 {
            a.user.history.insert(
                key,
                Hist { kind, id, title, logo, ext, pos, dur, updated: now(), series_id: series_id.unwrap_or_default() },
            );
            if a.user.history.len() > 300 {
                let mut by_age: Vec<(String, i64)> =
                    a.user.history.iter().map(|(k, h)| (k.clone(), h.updated)).collect();
                by_age.sort_by_key(|x| x.1);
                for (k, _) in by_age.into_iter().take(50) {
                    a.user.history.remove(&k);
                }
            }
        }
    }
    save_user(&st);
    Ok(())
}

#[tauri::command]
pub fn get_progress(st: St, kind: String, id: String) -> f64 {
    st.active
        .lock()
        .unwrap()
        .as_ref()
        .and_then(|a| a.user.history.get(&format!("{kind}:{id}")).map(|h| h.pos))
        .unwrap_or(0.0)
}

#[tauri::command]
pub fn get_history(st: St, limit: usize) -> Vec<Hist> {
    let g = st.active.lock().unwrap();
    let Some(a) = g.as_ref() else { return vec![] };
    let mut v: Vec<Hist> = a.user.history.values().cloned().collect();
    v.sort_by(|a, b| b.updated.cmp(&a.updated));
    v.truncate(limit);
    v
}

#[tauri::command]
pub fn remove_history(st: St, kind: String, id: String) {
    if let Some(a) = st.active.lock().unwrap().as_mut() {
        a.user.history.remove(&format!("{kind}:{id}"));
    }
    save_user(&st);
}

// ---------------------------------------------------------------- lecture

fn find_item<'a>(cat: &'a Catalog, kind: &str, id: &str) -> Option<&'a Item> {
    cat.items(kind).iter().find(|i| i.id == id)
}

/// URL directe d'un flux (sans proxy). Retourne (url, extension).
fn direct_url(
    st: &AppState,
    kind: &str,
    id: &str,
    ext: &str,
    live_fmt: Option<&str>,
) -> Result<(String, String), String> {
    let (profile, catalog) = {
        let g = st.active.lock().unwrap();
        let a = g.as_ref().ok_or("Aucun profil connecté")?;
        (a.profile.clone(), a.catalog.clone())
    };
    if profile.kind == "xtream" {
        match kind {
            "live" => {
                let fmt = live_fmt
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| st.settings.lock().unwrap().live_format.clone());
                Ok((xtream::live_url(&profile, id, &fmt), fmt))
            }
            "vod" => {
                let e = if ext.is_empty() {
                    find_item(&catalog, "vod", id).map(|i| i.ext.clone()).unwrap_or_default()
                } else {
                    ext.to_string()
                };
                let e = if e.is_empty() { "mp4".to_string() } else { e };
                Ok((xtream::movie_url(&profile, id, &e), e))
            }
            "episode" => {
                let e = if ext.is_empty() { "mp4" } else { ext };
                Ok((xtream::episode_url(&profile, id, e), e.to_string()))
            }
            _ => Err("Type de média inconnu".into()),
        }
    } else {
        let it = if kind == "episode" {
            catalog.episodes.iter().find(|i| i.id == id)
        } else {
            find_item(&catalog, kind, id)
        }
        .ok_or("Élément introuvable dans la playlist")?;
        Ok((it.url.clone(), it.ext.clone()))
    }
}

#[derive(Serialize)]
pub struct StreamInfo {
    /// URL à donner au lecteur (passe par le proxy local)
    url: String,
    direct: String,
    /// hls | ts | file
    format: String,
}

async fn probe(http: &reqwest::Client, url: &str) -> (String, String) {
    let r = http
        .get(url)
        .header(reqwest::header::RANGE, "bytes=0-2047")
        .timeout(Duration::from_secs(12))
        .send()
        .await;
    let Ok(mut resp) = r else { return (url.to_string(), "ts".into()) };
    let final_url = resp.url().to_string();
    let ct = resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_lowercase();
    if ct.contains("mpegurl") {
        return (final_url, "hls".into());
    }
    let first = resp.chunk().await.ok().flatten().unwrap_or_default();
    let fmt = if first.starts_with(b"#EXTM3U") {
        "hls"
    } else if first.first() == Some(&0x47) {
        "ts"
    } else if ct.starts_with("video/mp4") || ct.contains("matroska") {
        "file"
    } else {
        "ts"
    };
    (final_url, fmt.into())
}

#[tauri::command]
pub async fn resolve_stream(
    st: St<'_>,
    kind: String,
    id: String,
    ext: Option<String>,
    format: Option<String>,
) -> Result<StreamInfo, String> {
    let (mut direct, e) = direct_url(&st, &kind, &id, ext.as_deref().unwrap_or(""), format.as_deref())?;
    if direct.is_empty() {
        return Err("Adresse du flux introuvable".into());
    }
    let ext_l = e.to_lowercase();
    let mut fmt = if ext_l == "m3u8" {
        "hls"
    } else if ext_l == "ts" && kind == "live" {
        "ts"
    } else if kind != "live" {
        "file"
    } else {
        ""
    }
    .to_string();
    if fmt.is_empty() {
        // flux live d'une playlist M3U sans extension explicite : on regarde ce qu'il contient
        let (u, f) = probe(&client(&st), &direct).await;
        direct = u;
        fmt = f;
    }
    Ok(StreamInfo {
        url: proxy::proxy_url(st.port, &st.token, &direct),
        direct,
        format: fmt,
    })
}

/// Diagnostic de santé et de stabilité d'un flux en direct ou VOD.
#[derive(Serialize, Default)]
pub struct StreamDiag {
    pub ok: bool,
    /// "ok" | "warn" | "bad"
    pub grade: String,
    pub format: String,
    pub latency_ms: u64,
    pub redirected: bool,
    pub segment_sec: f64,
    pub window_sec: f64,
    pub bitrate_mbps: f64,
    pub speed_mbps: f64,
    pub speed_ratio: f64,
    pub video_codec: String,
    pub audio_codec: String,
    pub dolby_audio: bool,
    pub connections: String,
    pub advice: Vec<String>,
}

fn parse_hls_durations(body: &str, base: &url::Url) -> (f64, f64, Option<String>, Option<String>) {
    let mut target_dur = 0.0f64;
    let mut sum_dur = 0.0f64;
    let mut count = 0usize;
    let mut last_seg = None;
    let mut variant = None;
    let has_extinf = body.contains("#EXTINF");

    for raw in body.lines() {
        let l = raw.trim();
        if l.is_empty() {
            continue;
        }
        if let Some(v) = l.strip_prefix("#EXT-X-TARGETDURATION:") {
            target_dur = v.trim().parse().unwrap_or(0.0);
        } else if let Some(v) = l.strip_prefix("#EXTINF:") {
            let num = v.split(',').next().unwrap_or("").trim();
            if let Ok(d) = num.parse::<f64>() {
                sum_dur += d;
                count += 1;
            }
        } else if !l.starts_with('#') {
            if let Ok(u) = base.join(l) {
                let s = u.to_string();
                if !has_extinf || s.split('?').next().unwrap_or(&s).to_ascii_lowercase().ends_with(".m3u8") {
                    if variant.is_none() {
                        variant = Some(s);
                    }
                } else {
                    last_seg = Some(s);
                }
            }
        }
    }
    let avg = if count > 0 { sum_dur / count as f64 } else { target_dur };
    (avg, sum_dur, last_seg, variant)
}

#[tauri::command]
pub async fn check_stream(
    st: St<'_>,
    kind: String,
    id: String,
    ext: Option<String>,
    format: Option<String>,
) -> Result<StreamDiag, String> {
    use futures_util::StreamExt;
    use std::time::Instant;

    let (direct, _) = direct_url(&st, &kind, &id, ext.as_deref().unwrap_or(""), format.as_deref())?;
    let profile = active_profile(&st)?;
    let cur_settings = st.settings.lock().unwrap().clone();
    let http = client(&st);

    let t0 = Instant::now();
    let resp = http
        .get(&direct)
        .timeout(Duration::from_secs(12))
        .send()
        .await
        .map_err(|e| format!("Serveur injoignable : {}", xtream::friendly(&e)))?;
    let latency_ms = t0.elapsed().as_millis() as u64;
    let status = resp.status();
    if !status.is_success() {
        return Err(format!("Le serveur a répondu HTTP {status}"));
    }

    let final_url = resp.url().clone();
    let redirected = final_url.as_str() != direct;
    let ct = resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_lowercase();
    let is_m3u8 = ct.contains("mpegurl") || final_url.path().to_lowercase().ends_with(".m3u8");

    let mut diag = StreamDiag {
        ok: true,
        grade: "ok".into(),
        latency_ms,
        redirected,
        ..Default::default()
    };

    if is_m3u8 {
        diag.format = "HLS (m3u8)".into();
        let mut playlist = resp.text().await.map_err(|e| format!("Playlist illisible : {e}"))?;
        let mut base = final_url;
        let (mut seg_sec, mut win_sec, mut seg_url, variant) = parse_hls_durations(&playlist, &base);

        // Si c'est une master playlist, ouvre la première variante
        if seg_url.is_none() {
            if let Some(var_url) = variant {
                if let Ok(r2) = http.get(&var_url).timeout(Duration::from_secs(10)).send().await {
                    if r2.status().is_success() {
                        base = r2.url().clone();
                        if let Ok(txt) = r2.text().await {
                            playlist = txt;
                            let p2 = parse_hls_durations(&playlist, &base);
                            seg_sec = p2.0;
                            win_sec = p2.1;
                            seg_url = p2.2;
                        }
                    }
                }
            }
        }
        diag.segment_sec = (seg_sec * 10.0).round() / 10.0;
        diag.window_sec = (win_sec * 10.0).round() / 10.0;

        if let Some(su) = seg_url {
            let ts0 = Instant::now();
            if let Ok(sr) = http.get(&su).timeout(Duration::from_secs(10)).send().await {
                if sr.status().is_success() {
                    let mut buf = Vec::with_capacity(1024 * 1024);
                    let mut body = sr.bytes_stream();
                    while let Some(Ok(chunk)) = body.next().await {
                        buf.extend_from_slice(&chunk);
                        if buf.len() >= 4 * 1024 * 1024 || ts0.elapsed() >= Duration::from_secs(6) {
                            break;
                        }
                    }
                    let dt = ts0.elapsed().as_secs_f64().max(0.05);
                    diag.speed_mbps = ((buf.len() as f64 * 8.0 / dt / 1_000_000.0) * 100.0).round() / 100.0;
                    if seg_sec > 0.5 && buf.len() < 4 * 1024 * 1024 {
                        diag.bitrate_mbps = ((buf.len() as f64 * 8.0 / seg_sec / 1_000_000.0) * 100.0).round() / 100.0;
                        if diag.bitrate_mbps > 0.05 {
                            diag.speed_ratio = ((diag.speed_mbps / diag.bitrate_mbps) * 10.0).round() / 10.0;
                        }
                    }
                    let (vc, ac, dolby) = crate::mediainfo::inspect_ts_codecs(&buf);
                    diag.video_codec = vc;
                    diag.audio_codec = ac;
                    diag.dolby_audio = dolby;
                }
            }
        }
    } else {
        diag.format = if kind == "live" { "MPEG-TS continu".into() } else { "Fichier direct".into() };
        let ts0 = Instant::now();
        let mut buf = Vec::with_capacity(1024 * 1024);
        let mut body = resp.bytes_stream();
        while let Some(Ok(chunk)) = body.next().await {
            buf.extend_from_slice(&chunk);
            if buf.len() >= 3 * 1024 * 1024 || ts0.elapsed() >= Duration::from_millis(2600) {
                break;
            }
        }
        let dt = ts0.elapsed().as_secs_f64().max(0.05);
        diag.speed_mbps = ((buf.len() as f64 * 8.0 / dt / 1_000_000.0) * 100.0).round() / 100.0;
        let (vc, ac, dolby) = crate::mediainfo::inspect_ts_codecs(&buf);
        diag.video_codec = vc;
        diag.audio_codec = ac;
        diag.dolby_audio = dolby;
    }

    // État des connexions du compte Xtream en temps réel
    if profile.kind == "xtream" {
        if let Ok(Ok(acc)) = tokio::time::timeout(Duration::from_secs(4), xtream::authenticate(&http, &profile)).await {
            let act: u32 = acc.active_connections.parse().unwrap_or(0);
            let max: u32 = acc.max_connections.parse().unwrap_or(0);
            if max > 0 {
                diag.connections = format!("{} / {}", acc.active_connections, acc.max_connections);
                if act > max {
                    diag.grade = "bad".into();
                    diag.advice.push(format!(
                        "Quota dépassé ({act}/{max} connexions actives) : un autre appareil utilise ton abonnement, le serveur va couper le flux."
                    ));
                } else if max == 1 {
                    diag.advice.push("Abonnement limité à 1 connexion simultanée : évite d'ouvrir le flux sur un autre appareil en même temps.".into());
                }
            }
        }
    }

    if diag.dolby_audio {
        diag.advice.push(format!(
            "Piste audio {} détectée : hls.js ne décode pas ce codec en M2TS. Utilise le moteur HLS « Automatique » / « Natif » (macOS) ou le format MPEG-TS pour avoir le son.",
            diag.audio_codec
        ));
    }
    if diag.segment_sec >= 8.0 {
        if cur_settings.buffer_mode == "low" {
            diag.grade = "warn".into();
            diag.advice.push(format!(
                "Ce flux découpe la vidéo en longs segments de {:.0} s : passe la mémoire tampon sur « Équilibré » ou « Élevé » pour éviter les coupures.",
                diag.segment_sec
            ));
        } else {
            diag.advice.push(format!(
                "Segments serveur de {:.0} s (réserve playlist {:.0} s) : le tampon « Équilibré » ou « Élevé » est adapté.",
                diag.segment_sec, diag.window_sec
            ));
        }
    }
    if diag.speed_ratio > 0.0 && diag.speed_ratio < 1.15 {
        diag.grade = if diag.speed_ratio < 0.95 { "bad".into() } else { "warn".into() };
        diag.advice.push(format!(
            "Débit de téléchargement juste ({:.1} Mb/s pour un flux à {:.1} Mb/s, marge ×{:.1}) : augmente la mémoire tampon sur « Élevé » ou « Maximum ».",
            diag.speed_mbps, diag.bitrate_mbps, diag.speed_ratio
        ));
    } else if diag.speed_ratio >= 1.5 {
        diag.advice.push(format!(
            "Débit réseau confortable ({:.1} Mb/s mesurés pour {:.1} Mb/s requis, marge ×{:.1}).",
            diag.speed_mbps, diag.bitrate_mbps, diag.speed_ratio
        ));
    }
    if latency_ms > 2500 {
        if diag.grade == "ok" {
            diag.grade = "warn".into();
        }
        diag.advice.push(format!(
            "Serveur lent à répondre ({latency_ms} ms) : garde le pré-chargement HLS et le cache mémoire activés."
        ));
    }
    if diag.advice.is_empty() {
        diag.advice.push("Flux réactif et paramètres optimaux.".into());
    }

    Ok(diag)
}

/// Lit le début d'un film ou d'un épisode pour y trouver les réglages d'encodage x264 / x265.
/// S'arrête dès que la signature est trouvée, au plus tard après 12 Mo ou 45 secondes.
#[tauri::command]
pub async fn probe_encoder(st: St<'_>, kind: String, id: String, ext: Option<String>) -> Result<crate::mediainfo::EncoderInfo, String> {
    use futures_util::StreamExt;
    const MAX: usize = 12 * 1024 * 1024;
    if kind != "vod" && kind != "episode" {
        return Err("Analyse possible pour les films et les épisodes uniquement".into());
    }
    let (url, _) = direct_url(&st, &kind, &id, ext.as_deref().unwrap_or(""), None)?;
    let http = client(&st);
    let work = async {
        let resp = http
            .get(&url)
            .header(reqwest::header::RANGE, format!("bytes=0-{}", MAX - 1))
            .send()
            .await
            .map_err(|e| format!("Serveur injoignable : {}", xtream::friendly(&e)))?;
        if !resp.status().is_success() {
            return Err(format!("Le serveur a répondu {}", resp.status()));
        }
        let mut buf: Vec<u8> = Vec::with_capacity(1024 * 1024);
        let mut body = resp.bytes_stream();
        let mut checked = 0usize;
        while let Some(chunk) = body.next().await {
            let chunk = chunk.map_err(|e| format!("Lecture interrompue : {}", xtream::friendly(&e)))?;
            buf.extend_from_slice(&chunk);
            // on cherche tous les ~256 Ko (la signature fait moins de 4 Ko : on garde un recouvrement)
            if buf.len() - checked >= 256 * 1024 || buf.len() >= MAX {
                if let Some(mut e) = crate::mediainfo::find_encoder(&buf) {
                    e.bytes_read = buf.len() as u64;
                    return Ok(e);
                }
                checked = buf.len().saturating_sub(8 * 1024);
            }
            if buf.len() >= MAX {
                break;
            }
        }
        let mut e = crate::mediainfo::find_encoder(&buf).unwrap_or_default();
        e.bytes_read = buf.len() as u64;
        Ok(e)
    };
    tokio::time::timeout(std::time::Duration::from_secs(45), work)
        .await
        .map_err(|_| "Le serveur est trop lent : analyse abandonnée après 45 secondes".to_string())?
}

// ---------------------------------------------------------------- téléchargements

#[tauri::command]
pub fn start_download(
    st: St,
    kind: String,
    id: String,
    ext: Option<String>,
    title: String,
    logo: Option<String>,
) -> Result<DlRec, String> {
    let record = kind == "live";
    let (url, e) = direct_url(&st, &kind, &id, ext.as_deref().unwrap_or(""), if record { Some("ts") } else { None })?;
    if url.is_empty() {
        return Err("Adresse du flux introuvable".into());
    }
    let ext_final = if record { "ts".to_string() } else { e };
    Ok(st.dl.start(title, url, kind, logo.unwrap_or_default(), ext_final, record))
}

/// Teste le stockage réseau saisi (connexion, dossier, écriture, relecture) sans l'enregistrer.
#[tauri::command]
pub async fn test_storage(settings: Settings) -> Result<String, String> {
    let cfg = settings
        .remote()
        .ok_or_else(|| "Renseigne le type, le serveur et le partage".to_string())?;
    crate::storage::Conn::test(&cfg).await
}

#[tauri::command]
pub fn list_downloads(st: St) -> Vec<DlRec> {
    st.dl.list()
}

#[tauri::command]
pub fn pause_download(st: St, id: String) {
    st.dl.pause(&id);
}

#[tauri::command]
pub fn resume_download(st: St, id: String) {
    st.dl.resume(&id);
}

#[tauri::command]
pub fn remove_download(st: St, id: String) {
    st.dl.remove(&id);
}

#[tauri::command]
pub fn download_play_url(st: St, id: String) -> Result<String, String> {
    st.dl
        .completed_path(&id)
        .map(|_| proxy::file_url(st.port, &st.token, &id))
        .ok_or_else(|| "Fichier introuvable".to_string())
}

// ---------------------------------------------------------------- réglages

#[tauri::command]
pub fn get_settings(st: St) -> Settings {
    st.settings.lock().unwrap().clone()
}

#[tauri::command]
pub fn set_settings(st: St, mut settings: Settings) -> Result<(), String> {
    let cur = st.settings.lock().unwrap().clone();
    // ces valeurs ne se modifient que par leurs commandes dédiées (une copie périmée de l'interface ne doit pas les écraser)
    settings.pin_hash = cur.pin_hash.clone();
    settings.last_profile = cur.last_profile.clone();
    if !cur.pin_hash.is_empty() && cur.hide_adult && !settings.hide_adult && !session_unlocked(&st) {
        return Err("Code PIN requis pour afficher les catégories adultes".into());
    }
    settings.max_downloads = settings.max_downloads.clamp(1, 4);
    settings.proxy_cache_mb = settings.proxy_cache_mb.min(512);
    settings.stall_timeout_sec = settings.stall_timeout_sec.clamp(8, 90);
    st.dl.set_limit(settings.max_downloads as usize);
    st.dl.set_remote(settings.remote());
    *st.proxy_cfg.write().unwrap() = proxy::ProxyConfig::from_settings(settings.proxy_cache_mb, settings.hls_prefetch);
    store::save_json(&st.dir.join("settings.json"), &settings)?;
    *st.http.write().unwrap() = crate::build_client(&settings);
    *st.settings.lock().unwrap() = settings;
    Ok(())
}

// ---------------------------------------------------------------- maintenance & sauvegarde

#[tauri::command]
pub fn clear_history(st: St) {
    if let Some(a) = st.active.lock().unwrap().as_mut() {
        a.user.history.clear();
        a.user.recents.clear();
    }
    save_user(&st);
}

#[tauri::command]
pub fn clear_catalog_cache(st: St) -> Result<(), String> {
    let id = active_profile(&st)?.id;
    let _ = std::fs::remove_file(st.dir.join(format!("catalog_{id}.json")));
    let _ = std::fs::remove_file(st.dir.join(format!("epg_{id}.gz")));
    *st.epg.lock().unwrap() = None;
    Ok(())
}

#[derive(Serialize, Deserialize)]
struct Backup {
    app: String,
    version: u32,
    created: i64,
    settings: Settings,
    profiles: Vec<Profile>,
    users: HashMap<String, UserData>,
}

/// Sauvegarde complète en JSON : profils (avec identifiants), réglages, favoris, groupes, historique…
#[tauri::command]
pub fn export_backup(st: St) -> Result<String, String> {
    let profiles = st.profiles.lock().unwrap().clone();
    let users = profiles
        .iter()
        .map(|p| (p.id.clone(), store::load_json::<UserData>(&st.dir.join(format!("user_{}.json", p.id)))))
        .collect();
    let mut settings = st.settings.lock().unwrap().clone();
    // l'état en mémoire du profil actif est plus récent que le fichier
    let b = Backup { app: "iptv-lecteur".into(), version: 1, created: now(), settings: { settings.last_profile.clear(); settings }, profiles, users };
    let mut b = b;
    if let Some(a) = st.active.lock().unwrap().as_ref() {
        b.users.insert(a.profile.id.clone(), a.user.clone());
    }
    serde_json::to_string_pretty(&b).map_err(|e| e.to_string())
}

#[tauri::command]
pub fn import_backup(st: St, data: String) -> Result<usize, String> {
    {
        let s = st.settings.lock().unwrap();
        if !s.pin_hash.is_empty() && !session_unlocked(&st) {
            return Err("Code PIN requis pour restaurer une sauvegarde".into());
        }
    }
    let b: Backup = serde_json::from_str(&data).map_err(|_| "Fichier de sauvegarde illisible".to_string())?;
    if b.app != "iptv-lecteur" {
        return Err("Ce fichier n'est pas une sauvegarde d'IPTV Lecteur".into());
    }
    let n = b.profiles.len();
    {
        let mut g = st.profiles.lock().unwrap();
        for p in b.profiles {
            match g.iter_mut().find(|x| x.id == p.id) {
                Some(x) => *x = p,
                None => g.push(p),
            }
        }
        store::save_json(&st.dir.join("profiles.json"), &*g)?;
    }
    for (id, u) in &b.users {
        if id.chars().all(|c| c.is_ascii_alphanumeric()) {
            store::save_json(&st.dir.join(format!("user_{id}.json")), u)?;
        }
    }
    let mut s = b.settings;
    s.last_profile = st.settings.lock().unwrap().last_profile.clone();
    s.max_downloads = s.max_downloads.clamp(1, 4);
    s.proxy_cache_mb = s.proxy_cache_mb.min(512);
    s.stall_timeout_sec = s.stall_timeout_sec.clamp(8, 90);
    st.dl.set_limit(s.max_downloads as usize);
    st.dl.set_remote(s.remote());
    *st.proxy_cfg.write().unwrap() = proxy::ProxyConfig::from_settings(s.proxy_cache_mb, s.hls_prefetch);
    store::save_json(&st.dir.join("settings.json"), &s)?;
    *st.http.write().unwrap() = crate::build_client(&s);
    *st.settings.lock().unwrap() = s;
    *st.active.lock().unwrap() = None; // on se reconnecte pour recharger les données restaurées
    *st.epg.lock().unwrap() = None;
    Ok(n)
}

// ---------------------------------------------------------------- guide des programmes (XMLTV)

/// Sources du guide, dans l'ordre de priorité. Elles sont toutes chargées puis fusionnées :
/// - ton guide (adresse XMLTV des réglages), s'il est renseigné ;
/// - le guide du fournisseur : `xmltv.php` d'un compte Xtream, ou pour une playlist M3U le lien `get.php?username=…&password=…`
///   (= compte Xtream), sinon l'adresse `url-tvg` annoncée par la playlist.
/// Par défaut le fournisseur passe d'abord et ton guide comble les trous ; l'option `epg_home_first` inverse l'ordre.
fn epg_sources(profile: &Profile, settings: &Settings, catalog: &Catalog) -> Result<Vec<(String, String)>, String> {
    let home = settings.xmltv_url.trim();
    let provider: Option<(String, String)> = if profile.kind == "xtream" {
        Some(("Fournisseur".into(), xmltv_from(&profile.server, &profile.username, &profile.password)?))
    } else if let Some(p) = parse_m3u_link(profile.url.clone()) {
        Some(("Fournisseur".into(), xmltv_from(&p.server, &p.username, &p.password)?))
    } else if catalog.epg_url.starts_with("http") {
        Some(("Guide de la playlist".into(), catalog.epg_url.clone()))
    } else {
        None
    };
    let mut list: Vec<(String, String)> = Vec::new();
    let home = (!home.is_empty()).then(|| ("Mon guide".to_string(), home.to_string()));
    if settings.epg_home_first {
        list.extend(home);
        list.extend(provider);
    } else {
        list.extend(provider);
        list.extend(home);
    }
    list.dedup_by(|b, a| a.1 == b.1); // même adresse deux fois : une seule
    if list.is_empty() {
        return Err("Aucune adresse de guide : cette playlist n'en annonce pas. Renseigne une URL XMLTV dans Réglages → Guide des programmes".into());
    }
    Ok(list)
}

fn xmltv_from(server: &str, user: &str, pass: &str) -> Result<String, String> {
    let base = xtream::normalize_server(server);
    let mut u = url::Url::parse(&format!("{base}/xmltv.php")).map_err(|e| format!("Adresse invalide : {e}"))?;
    u.query_pairs_mut().append_pair("username", user).append_pair("password", pass);
    Ok(u.to_string())
}

/// Cherche une version plus récente sur GitHub (aucune donnée de l'utilisateur n'est envoyée).
#[tauri::command]
pub async fn check_update(app: AppHandle) -> Result<crate::update::UpdateInfo, String> {
    crate::update::check(&app.package_info().version.to_string()).await
}

#[tauri::command]
pub fn epg_status(st: St) -> epg::EpgStatus {
    let id = st.active.lock().unwrap().as_ref().map(|a| a.profile.id.clone()).unwrap_or_default();
    match st.epg.lock().unwrap().as_ref() {
        Some(s) if s.profile_id == id => s.status(),
        _ => epg::EpgStatus::default(),
    }
}

#[tauri::command]
pub async fn load_epg(app: AppHandle, st: St<'_>, force: bool) -> Result<epg::EpgStatus, String> {
    let (profile, catalog) = {
        let g = st.active.lock().unwrap();
        let a = g.as_ref().ok_or("Aucun profil connecté")?;
        (a.profile.clone(), a.catalog.clone())
    };
    if !force {
        if let Some(s) = st.epg.lock().unwrap().as_ref() {
            if s.profile_id == profile.id && now() - s.fetched_at < EPG_TTL {
                return Ok(s.status());
            }
        }
    }
    if st.epg_busy.swap(true, Ordering::SeqCst) {
        return Err("Le guide est déjà en cours de chargement".into());
    }
    let res = load_epg_cached(&app, &st, &profile, &catalog, force).await;
    st.epg_busy.store(false, Ordering::SeqCst);
    res
}

/// Durée pendant laquelle le guide est réutilisé sans retéléchargement (mémoire ou copie du disque).
const EPG_TTL: i64 = 6 * 3600;
/// Une copie plus ancienne ne sert plus que si le téléchargement échoue (hors ligne, serveur en panne).
const EPG_STALE_MAX: i64 = 3 * 86400;

/// Copie du guide sur disque : la reprendre au lancement évite de le retélécharger à chaque fois.
async fn load_epg_cached(app: &AppHandle, st: &AppState, profile: &Profile, catalog: &Catalog, force: bool) -> Result<epg::EpgStatus, String> {
    let settings = st.settings.lock().unwrap().clone();
    let sig = epg_sources(profile, &settings, catalog)
        .ok()
        .map(|s| epg::signature(&s.iter().map(|(_, u)| u.as_str()).collect::<Vec<_>>(), catalog.live.len()));
    let path = st.dir.join(format!("epg_{}.gz", profile.id));
    let from_disk = match sig {
        Some(sig) => {
            let (p, id) = (path.clone(), profile.id.clone());
            tauri::async_runtime::spawn_blocking(move || epg::EpgStore::load_cache(&p, &id, sig))
                .await
                .ok()
                .flatten()
        }
        None => None,
    };
    if let Some(s) = from_disk {
        if !force && now() - s.fetched_at < EPG_TTL {
            let status = s.status();
            *st.epg.lock().unwrap() = Some(Arc::new(s));
            return Ok(status);
        }
        // copie trop vieille : on tente un téléchargement et on la garde en secours
        return match load_epg_inner(app, st, profile, catalog).await {
            Ok(status) => {
                save_epg_cache(st, &path, sig);
                Ok(status)
            }
            Err(e) if now() - s.fetched_at < EPG_STALE_MAX => {
                let _ = app.emit("epg-progress", format!("Guide hors ligne : copie enregistrée ({e})"));
                let status = s.status();
                *st.epg.lock().unwrap() = Some(Arc::new(s));
                Ok(status)
            }
            Err(e) => Err(e),
        };
    }
    let status = load_epg_inner(app, st, profile, catalog).await?;
    save_epg_cache(st, &path, sig);
    Ok(status)
}

/// Enregistre le guide qui vient d'être chargé (en arrière-plan : le fichier peut peser quelques Mo).
fn save_epg_cache(st: &AppState, path: &std::path::Path, sig: Option<u64>) {
    let (Some(sig), Some(store_)) = (sig, st.epg.lock().unwrap().clone()) else { return };
    let path = path.to_path_buf();
    tauri::async_runtime::spawn_blocking(move || {
        let _ = store_.save_cache(&path, sig);
    });
}

async fn load_epg_inner(app: &AppHandle, st: &AppState, profile: &Profile, catalog: &Catalog) -> Result<epg::EpgStatus, String> {
    let settings = st.settings.lock().unwrap().clone();
    let sources = epg_sources(profile, &settings, catalog)?;
    let _ = app.emit("epg-progress", format!("Téléchargement du guide ({} source{})…", sources.len(), if sources.len() > 1 { "s" } else { "" }));
    let http = client(st);
    // « Mon guide » est un site tiers, pas le serveur IPTV : l'option « certificats invalides » ne s'y applique pas.
    let strict = if settings.accept_invalid_certs {
        crate::build_client(&Settings { accept_invalid_certs: false, ..settings.clone() })
    } else {
        http.clone()
    };
    // toutes les sources en parallèle : une source en panne n'empêche pas les autres
    let fetched = futures_util::future::join_all(
        sources.iter().map(|(label, u)| epg::fetch(if label == "Mon guide" { &strict } else { &http }, u)),
    )
    .await;
    let _ = app.emit("epg-progress", "Lecture du guide…".to_string());

    // on ne garde que les chaînes du catalogue, et un passé limité sauf rattrapage ;
    // `by_name` rapproche par leur nom les chaînes dont l'identifiant ne correspond pas
    let mut needed: HashMap<String, i64> = HashMap::new();
    let mut by_name: HashMap<String, Vec<String>> = HashMap::new();
    for it in &catalog.live {
        let past = if it.archive > 0 { it.archive.min(7) as i64 * 86400 } else { 3 * 3600 };
        let key = it.epg_key();
        let e = needed.entry(key.clone()).or_insert(0);
        *e = (*e).max(past);
        let nn = epg::norm_name(&it.name);
        if !nn.is_empty() {
            let v = by_name.entry(nn).or_default();
            if !v.contains(&key) {
                v.push(key);
            }
        }
    }
    let (needed, by_name) = (Arc::new(needed), Arc::new(by_name));
    let t = now();
    let mut stores: Vec<epg::EpgStore> = Vec::new();
    let mut infos: Vec<epg::SourceInfo> = Vec::new();
    for ((label, _), res) in sources.iter().zip(fetched) {
        match res {
            Ok(bytes) => {
                let (n, b) = (needed.clone(), by_name.clone());
                let s = tauri::async_runtime::spawn_blocking(move || epg::parse(&bytes, &n, &b, t, 36 * 3600))
                    .await
                    .map_err(|e| e.to_string())?;
                infos.push(epg::SourceInfo { label: label.clone(), ok: true, channels: s.by_chan.len(), programmes: s.programmes, error: String::new() });
                stores.push(s);
            }
            Err(e) => infos.push(epg::SourceInfo { label: label.clone(), ok: false, channels: 0, programmes: 0, error: e }),
        }
    }
    if stores.is_empty() {
        return Err(infos.iter().map(|i| format!("{} : {}", i.label, i.error)).collect::<Vec<_>>().join(" · "));
    }
    let mut store_ = epg::merge(stores);
    store_.fetched_at = t;
    store_.profile_id = profile.id.clone();
    store_.sources = infos;
    store_.total_live = catalog.live.len();
    let status = store_.status();
    *st.epg.lock().unwrap() = Some(Arc::new(store_));
    Ok(status)
}

/// Programmes de plusieurs chaînes sur une fenêtre de temps (grille du guide).
#[tauri::command]
pub async fn get_guide(st: St<'_>, ids: Vec<String>, from: i64, to: i64) -> Result<HashMap<String, Vec<epg::Prog>>, String> {
    let (profile, catalog) = {
        let g = st.active.lock().unwrap();
        let a = g.as_ref().ok_or("Aucun profil connecté")?;
        (a.profile.clone(), a.catalog.clone())
    };
    let wanted: HashSet<&str> = ids.iter().map(|s| s.as_str()).collect();
    let epg_of: HashMap<&str, String> =
        catalog.live.iter().filter(|i| wanted.contains(i.id.as_str())).map(|i| (i.id.as_str(), i.epg_key())).collect();
    let store_ = st.epg.lock().unwrap().clone();
    let mut out: HashMap<String, Vec<epg::Prog>> = HashMap::new();
    let mut missing: Vec<String> = Vec::new();
    for id in &ids {
        let key = epg_of.get(id.as_str()).cloned().unwrap_or_default();
        let progs = store_.as_ref().filter(|s| s.profile_id == profile.id).and_then(|s| s.by_chan.get(&key));
        match progs {
            Some(v) => {
                out.insert(id.clone(), v.iter().filter(|p| p.end > from && p.start < to).cloned().collect());
            }
            None => missing.push(id.clone()),
        }
    }
    // pas de XMLTV pour ces chaînes : repli sur l'API courte du fournisseur (quelques programmes seulement)
    if !missing.is_empty() && profile.kind == "xtream" {
        use futures_util::{stream, StreamExt};
        let http = client(&st);
        let got: Vec<(String, Vec<epg::Prog>)> = stream::iter(missing)
            .map(|id| {
                let http = http.clone();
                let p = profile.clone();
                async move {
                    let v = xtream::short_epg(&http, &p, &id)
                        .await
                        .unwrap_or_default()
                        .into_iter()
                        .map(|e| epg::Prog { start: e.start, end: e.end, title: e.title, desc: e.description })
                        .filter(|p| p.end > from && p.start < to)
                        .collect();
                    (id, v)
                }
            })
            .buffer_unordered(6)
            .collect()
            .await;
        out.extend(got);
    }
    Ok(out)
}

#[derive(Serialize)]
pub struct EpgHit {
    chan_id: String,
    chan_name: String,
    logo: String,
    archive: u32,
    start: i64,
    end: i64,
    title: String,
    desc: String,
}

/// Recherche d'un programme par son titre dans tout le guide chargé.
#[tauri::command]
pub fn search_epg(st: St, query: String, limit: usize) -> Result<Vec<EpgHit>, String> {
    let q = query.trim().to_lowercase();
    if q.chars().count() < 2 {
        return Ok(vec![]);
    }
    let store_ = st.epg.lock().unwrap().clone().ok_or("Le guide n'est pas chargé")?;
    let sel = select(&st, "live", "all", "", None)?;
    let items = sel.catalog.items("live");
    let mut by_epg: HashMap<String, &Item> = HashMap::new();
    for &i in &sel.idx {
        let it = &items[i];
        by_epg.entry(it.epg_key()).or_insert(it);
    }
    let terms: Vec<&str> = q.split_whitespace().collect();
    let t = now();
    let mut hits: Vec<EpgHit> = Vec::new();
    for (chan, progs) in &store_.by_chan {
        let Some(it) = by_epg.get(chan) else { continue };
        for p in progs {
            let tl = p.title.to_lowercase();
            if terms.iter().all(|w| tl.contains(w)) {
                hits.push(EpgHit {
                    chan_id: it.id.clone(),
                    chan_name: it.name.clone(),
                    logo: it.logo.clone(),
                    archive: it.archive,
                    start: p.start,
                    end: p.end,
                    title: p.title.clone(),
                    desc: p.desc.clone(),
                });
            }
        }
    }
    // à venir / en cours d'abord, puis le passé
    hits.sort_by_key(|h| (h.end < t, h.start));
    hits.truncate(limit.clamp(1, 150));
    Ok(hits)
}

/// Lien de rattrapage (replay) d'un programme passé, Xtream uniquement.
#[tauri::command]
pub fn resolve_catchup(st: St, id: String, start: i64, end: i64) -> Result<StreamInfo, String> {
    let (profile, offset) = {
        let g = st.active.lock().unwrap();
        let a = g.as_ref().ok_or("Aucun profil connecté")?;
        (a.profile.clone(), a.account.as_ref().map(|x| x.server_offset).unwrap_or(0))
    };
    if profile.kind != "xtream" {
        return Err("Le rattrapage n'est disponible qu'avec un compte Xtream".into());
    }
    let minutes = ((end - start + 59) / 60).max(1);
    let direct = xtream::timeshift_url(&profile, &id, &epg::fmt_timeshift(start, offset), minutes);
    Ok(StreamInfo { url: proxy::proxy_url(st.port, &st.token, &direct), direct, format: "tsfile".into() })
}

// ---------------------------------------------------------------- rappels & enregistrements programmés

#[derive(Serialize)]
pub struct Planned {
    reminders: Vec<Reminder>,
    schedules: Vec<Schedule>,
}

#[tauri::command]
pub fn list_planned(st: St) -> Planned {
    let g = st.active.lock().unwrap();
    match g.as_ref() {
        Some(a) => Planned { reminders: a.user.reminders.clone(), schedules: a.user.schedules.clone() },
        None => Planned { reminders: vec![], schedules: vec![] },
    }
}

#[tauri::command]
pub fn add_reminder(st: St, chan_id: String, chan_name: String, logo: String, title: String, start: i64) -> Result<Reminder, String> {
    let r = {
        let mut g = st.active.lock().unwrap();
        let a = g.as_mut().ok_or("Aucun profil connecté")?;
        if let Some(x) = a.user.reminders.iter().find(|x| x.chan_id == chan_id && x.start == start) {
            return Ok(x.clone());
        }
        let r = Reminder { id: uuid::Uuid::new_v4().simple().to_string()[..8].to_string(), chan_id, chan_name, logo, title, start };
        a.user.reminders.push(r.clone());
        r
    };
    save_user(&st);
    Ok(r)
}

#[tauri::command]
pub fn remove_reminder(st: St, id: String) {
    if let Some(a) = st.active.lock().unwrap().as_mut() {
        a.user.reminders.retain(|x| x.id != id);
    }
    save_user(&st);
}

/// Programme un enregistrement. Une marge est ajoutée avant (30 s) et après (2 min) le programme.
#[tauri::command]
pub fn add_schedule(st: St, chan_id: String, chan_name: String, logo: String, title: String, start: i64, end: i64) -> Result<Schedule, String> {
    if end <= now() {
        return Err("Ce programme est déjà terminé".into());
    }
    let s = {
        let mut g = st.active.lock().unwrap();
        let a = g.as_mut().ok_or("Aucun profil connecté")?;
        if let Some(x) = a.user.schedules.iter().find(|x| x.chan_id == chan_id && x.start == start - 30 && x.state == "pending") {
            return Ok(x.clone());
        }
        let s = Schedule {
            id: uuid::Uuid::new_v4().simple().to_string()[..8].to_string(),
            chan_id,
            chan_name,
            logo,
            title,
            start: start - 30,
            end: end + 120,
            state: "pending".into(),
            rec_id: String::new(),
        };
        a.user.schedules.push(s.clone());
        s
    };
    save_user(&st);
    Ok(s)
}

/// Annule un enregistrement programmé (ou arrête celui qui est en cours), ou retire une entrée terminée de la liste.
#[tauri::command]
pub fn cancel_schedule(st: St, id: String) {
    let mut stop: Option<String> = None;
    if let Some(a) = st.active.lock().unwrap().as_mut() {
        if let Some(s) = a.user.schedules.iter().find(|x| x.id == id) {
            if s.state == "recording" && !s.rec_id.is_empty() {
                stop = Some(s.rec_id.clone());
            }
        }
        a.user.schedules.retain(|x| x.id != id);
    }
    if let Some(r) = stop {
        st.dl.pause(&r);
    }
    save_user(&st);
}

/// Appelée toutes les 10 s : déclenche les rappels, démarre et arrête les enregistrements programmés.
pub fn tick(app: &AppHandle) {
    let st = app.state::<AppState>();
    let t = now();
    let mut to_start: Vec<Schedule> = Vec::new();
    let mut to_stop: Vec<String> = Vec::new();
    let mut fired: Vec<Reminder> = Vec::new();
    let mut changed = false;
    {
        let mut g = st.active.lock().unwrap();
        let Some(a) = g.as_mut() else { return };
        let mut keep = Vec::new();
        for r in a.user.reminders.drain(..) {
            if t >= r.start - 60 {
                changed = true;
                if t <= r.start + 600 {
                    fired.push(r); // trop en retard (appli fermée) : on laisse tomber sans bruit
                }
            } else {
                keep.push(r);
            }
        }
        a.user.reminders = keep;
        for s in a.user.schedules.iter_mut() {
            match s.state.as_str() {
                "pending" if t >= s.start => {
                    if t >= s.end {
                        s.state = "missed".into();
                        changed = true;
                    } else {
                        to_start.push(s.clone());
                    }
                }
                "recording" if t >= s.end => {
                    to_stop.push(s.rec_id.clone());
                    s.state = "done".into();
                    changed = true;
                }
                _ => {}
            }
        }
    }
    let mut results: Vec<(String, Result<String, String>)> = Vec::new();
    for s in &to_start {
        let r = direct_url(&st, "live", &s.chan_id, "", Some("ts")).and_then(|(url, _)| {
            if url.is_empty() {
                Err("Adresse du flux introuvable".to_string())
            } else {
                let rec = st.dl.start(format!("{} — {}", s.chan_name, s.title), url, "live".into(), s.logo.clone(), "ts".into(), true);
                Ok(rec.id)
            }
        });
        results.push((s.id.clone(), r));
    }
    for rid in to_stop {
        if !rid.is_empty() {
            st.dl.pause(&rid);
        }
    }
    if !results.is_empty() {
        changed = true;
        if let Some(a) = st.active.lock().unwrap().as_mut() {
            for (sid, r) in results {
                if let Some(s) = a.user.schedules.iter_mut().find(|x| x.id == sid) {
                    match r {
                        Ok(rec) => {
                            s.state = "recording".into();
                            s.rec_id = rec;
                        }
                        Err(_) => s.state = "error".into(),
                    }
                }
            }
        }
    }
    if changed {
        save_user(&st);
        for r in &fired {
            let _ = app.emit("reminder", r);
        }
        let _ = app.emit("planned-changed", ());
    }
}

#[cfg(test)]
mod epg_url_tests {
    use super::*;

    fn m3u(url: &str) -> Profile {
        Profile { kind: "m3u".into(), url: url.into(), ..Default::default() }
    }
    fn urls(p: &Profile, s: &Settings, c: &Catalog) -> Vec<String> {
        epg_sources(p, s, c).unwrap().into_iter().map(|(_, u)| u).collect()
    }

    #[test]
    fn sources_du_guide() {
        let s = Settings::default();
        let vide = Catalog::default();
        // lien get.php = compte Xtream → xmltv.php avec les mêmes identifiants
        assert_eq!(
            urls(&m3u("http://srv.example:8080/get.php?username=u1&password=p1&type=m3u_plus"), &s, &vide),
            ["http://srv.example:8080/xmltv.php?username=u1&password=p1"]
        );
        // sinon : adresse annoncée par la playlist
        let c = Catalog { epg_url: "http://g.example/epg.xml".into(), ..Default::default() };
        assert_eq!(urls(&m3u("http://h/list.m3u"), &s, &c), ["http://g.example/epg.xml"]);
        // rien de connu : message clair
        assert!(epg_sources(&m3u("http://h/list.m3u"), &s, &vide).unwrap_err().contains("n'en annonce pas"));
        // ton guide seul quand la playlist n'en annonce pas
        let home = Settings { xmltv_url: " http://moi/guide.xml ".into(), ..Default::default() };
        assert_eq!(urls(&m3u("http://h/list.m3u"), &home, &vide), ["http://moi/guide.xml"]);
    }

    #[test]
    fn fournisseur_et_mon_guide_ensemble() {
        let xt = Profile { kind: "xtream".into(), server: "http://srv.example:80".into(), username: "u".into(), password: "p".into(), ..Default::default() };
        let c = Catalog::default();
        let mut s = Settings { xmltv_url: "http://moi/guide.xml".into(), ..Default::default() };
        // par défaut : fournisseur d'abord, ton guide comble les trous
        let l = epg_sources(&xt, &s, &c).unwrap();
        assert_eq!(l.iter().map(|(n, _)| n.as_str()).collect::<Vec<_>>(), ["Fournisseur", "Mon guide"]);
        assert!(l[0].1.contains("xmltv.php") && l[1].1 == "http://moi/guide.xml");
        // option : ton guide d'abord
        s.epg_home_first = true;
        let l = epg_sources(&xt, &s, &c).unwrap();
        assert_eq!(l.iter().map(|(n, _)| n.as_str()).collect::<Vec<_>>(), ["Mon guide", "Fournisseur"]);
        // sans guide à toi : le fournisseur seul
        assert_eq!(epg_sources(&xt, &Settings::default(), &c).unwrap().len(), 1);
    }
}

#[cfg(test)]
mod serie_m3u_tests {
    use super::*;

    #[test]
    fn fiche_serie_depuis_une_playlist() {
        let p = crate::m3u::parse("#EXTM3U\n#EXTINF:-1 group-title=\"S\",Absentia S02 E01\nhttp://h/series/1.mkv\n#EXTINF:-1 group-title=\"S\",Absentia S01 E02\nhttp://h/series/2.mkv\n#EXTINF:-1 group-title=\"S\",Absentia S01 E01\nhttp://h/series/3.mkv\n#EXTINF:-1 group-title=\"S\",Dark S01E01\nhttp://h/series/4.mkv\n");
        let mut c = Catalog { series: p.series, series_cats: p.series_cats, episodes: p.episodes, ..Default::default() };
        c.prepare();
        assert_eq!(c.series.len(), 2);
        assert_eq!(c.series_cats[0].count, 2, "la catégorie compte des séries, pas des épisodes");
        let absentia = c.series.iter().find(|s| s.name == "Absentia").unwrap().id.clone();
        let info = series_info_from(&c, &absentia).unwrap();
        assert_eq!(info.name, "Absentia");
        let nums: Vec<(i64, Vec<i64>)> = info.seasons.iter().map(|s| (s.number, s.episodes.iter().map(|e| e.num).collect())).collect();
        assert_eq!(nums, vec![(1, vec![1, 2]), (2, vec![1])], "saisons et épisodes triés");
        // l'épisode se retrouve par son id pour la lecture
        let ep = &info.seasons[0].episodes[0];
        assert!(c.episodes.iter().any(|e| e.id == ep.id && e.url.ends_with("3.mkv")));
    }
}
