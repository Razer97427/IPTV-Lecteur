use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};

/// Profil de connexion (Xtream Codes ou playlist M3U).
#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct Profile {
    #[serde(default)]
    pub id: String,
    pub name: String,
    /// "xtream" | "m3u"
    pub kind: String,
    #[serde(default)]
    pub server: String,
    #[serde(default)]
    pub username: String,
    #[serde(default)]
    pub password: String,
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub user_agent: String,
}

#[derive(Serialize, Deserialize, Clone, Debug)]
#[serde(default)]
pub struct Settings {
    /// Format des flux live Xtream : "m3u8" ou "ts"
    pub live_format: String,
    pub user_agent: String,
    pub accept_invalid_certs: bool,
    pub hide_adult: bool,
    pub auto_connect: bool,
    pub last_profile: String,
    /// Clé API TMDB (secours pour descriptions / affiches). Vide = désactivé.
    pub tmdb_key: String,
    /// Clé API TVDB v4 (secours, après TMDB). Vide = désactivé.
    pub tvdb_key: String,
    /// Fréquence de mise à jour du catalogue en heures (0 = manuelle uniquement).
    pub refresh_hours: u32,
    /// Onglet affiché après la connexion.
    pub start_tab: String,
    /// Téléchargements simultanés (1 à 4).
    pub max_downloads: u32,
    /// Enchaîner automatiquement l'épisode suivant.
    pub auto_next: bool,
    /// Reconnexion automatique quand un flux coupe.
    pub auto_reconnect: bool,
    /// Empreinte du code PIN parental (vide = pas de code).
    pub pin_hash: String,
    /// Cache les catégories verrouillées tant que le code n'a pas été saisi.
    pub hide_locked: bool,
    /// Adresse XMLTV personnalisée (guide des programmes). Vide = celle du fournisseur Xtream.
    pub xmltv_url: String,
    /// Ton guide (adresse XMLTV des réglages) prioritaire sur celui du fournisseur. Faux : le fournisseur d'abord, ton guide comble les trous.
    pub epg_home_first: bool,
    /// Chercher une nouvelle version de l'app au lancement (une fois par jour).
    pub check_updates: bool,
    /// Aperçu vidéo (muet) de la chaîne sélectionnée dans le panneau de droite, sur grand écran / TV.
    pub live_preview: bool,
    /// Mémoire tampon de lecture : "low" (~3 s), "normal" (~12 s), "high" (~25 s), "max" (~45 s).
    pub buffer_mode: String,
    /// Moteur HLS : "auto" (recommandé : hls.js + bascule HLS natif si audio Dolby E-AC-3), "native", "hlsjs".
    pub hls_engine: String,
    /// Lecteur vidéo (Android) : "auto" (navigateur puis lecteur Android si son/flux non pris en charge), "android", "webview".
    pub player_backend: String,
    /// Cache mémoire local des segments dans le proxy (en Mo : 0, 32, 64, 128, 256).
    pub proxy_cache_mb: u32,
    /// Pré-chargement anticipé des segments HLS et mémorisation de la redirection Edge.
    pub hls_prefetch: bool,
    /// Nombre d'essais de reconnexion automatique (0 = continu / infini).
    pub reconnect_retries: u32,
    /// Délai sans avancement avant détection de flux figé, en secondes (10 à 60).
    pub stall_timeout_sec: u32,
    /// Basculer automatiquement HLS <-> MPEG-TS en secours quand le flux échoue.
    pub auto_fallback_format: bool,
    /// Afficher en direct la réserve de tampon et le moteur actif dans le lecteur.
    pub show_stream_stats: bool,
    /// Où stocker les téléchargements : "local" (appareil), "smb" ou "nfs" (partage réseau).
    pub dl_store: String,
    pub dl_host: String,
    /// SMB : nom du partage. NFS : chemin exporté.
    pub dl_share: String,
    pub dl_dir: String,
    pub dl_user: String,
    pub dl_pass: String,
}

impl Settings {
    /// Stockage réseau configuré (None = disque de l'appareil).
    pub fn remote(&self) -> Option<crate::storage::RemoteCfg> {
        let c = crate::storage::RemoteCfg {
            kind: self.dl_store.clone(),
            host: self.dl_host.clone(),
            share: self.dl_share.clone(),
            dir: self.dl_dir.clone(),
            user: self.dl_user.clone(),
            pass: self.dl_pass.clone(),
        };
        if c.ok() { Some(c) } else { None }
    }
}

impl Default for Settings {
    fn default() -> Self {
        Settings {
            live_format: "m3u8".into(),
            user_agent: "VLC/3.0.20 LibVLC/3.0.20".into(),
            accept_invalid_certs: false,
            hide_adult: true,
            auto_connect: true,
            last_profile: String::new(),
            tmdb_key: String::new(),
            tvdb_key: String::new(),
            refresh_hours: 6,
            start_tab: "home".into(),
            max_downloads: 2,
            auto_next: true,
            auto_reconnect: true,
            pin_hash: String::new(),
            hide_locked: false,
            xmltv_url: String::new(),
            epg_home_first: false,
            check_updates: true,
            live_preview: true,
            buffer_mode: "normal".into(),
            hls_engine: "auto".into(),
            player_backend: "auto".into(),
            proxy_cache_mb: 64,
            hls_prefetch: true,
            reconnect_retries: 8,
            stall_timeout_sec: 15,
            auto_fallback_format: true,
            show_stream_stats: false,
            dl_store: "local".into(),
            dl_host: String::new(),
            dl_share: String::new(),
            dl_dir: "IPTV Lecteur".into(),
            dl_user: String::new(),
            dl_pass: String::new(),
        }
    }
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct Category {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub count: usize,
}

/// Élément de catalogue : chaîne, film ou série.
#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct Item {
    pub id: String,
    #[serde(default)]
    pub kind: String,
    pub name: String,
    #[serde(default)]
    pub logo: String,
    #[serde(default)]
    pub cat: String,
    #[serde(default)]
    pub rating: String,
    #[serde(default)]
    pub year: String,
    #[serde(default)]
    pub ext: String,
    /// URL directe (playlists M3U)
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub epg: String,
    #[serde(default)]
    pub added: i64,
    #[serde(default)]
    pub num: i64,
    /// Jours de rattrapage (replay) proposés par le fournisseur pour cette chaîne (0 = aucun).
    #[serde(default)]
    pub archive: u32,
    /// Épisode (playlist M3U) : id de la série à laquelle il appartient, saison et numéro.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub parent: String,
    #[serde(default, skip_serializing_if = "is_zero")]
    pub season: u32,
    #[serde(default, skip_serializing_if = "is_zero")]
    pub episode: u32,
    #[serde(skip)]
    pub lname: String,
}

fn is_zero(n: &u32) -> bool {
    *n == 0
}

impl Item {
    /// Clé de la chaîne dans le guide : son identifiant XMLTV en minuscules, ou « ~id » quand le catalogue n'en donne pas
    /// (la chaîne ne peut alors être rapprochée du guide que par son nom).
    pub fn epg_key(&self) -> String {
        if self.epg.trim().is_empty() {
            format!("~{}", self.id)
        } else {
            self.epg.trim().to_lowercase()
        }
    }
}

#[derive(Serialize, Deserialize, Default)]
pub struct Catalog {
    pub live_cats: Vec<Category>,
    pub vod_cats: Vec<Category>,
    pub series_cats: Vec<Category>,
    pub live: Vec<Item>,
    pub vod: Vec<Item>,
    pub series: Vec<Item>,
    /// Épisodes des séries d'une playlist M3U (la liste `series` ne contient que les séries elles-mêmes).
    #[serde(default)]
    pub episodes: Vec<Item>,
    pub fetched_at: i64,
    /// Adresse du guide XMLTV annoncée par la playlist M3U (`url-tvg`), s'il y en a une.
    #[serde(default)]
    pub epg_url: String,
}

pub fn is_adult(name: &str) -> bool {
    let n = name.to_lowercase();
    ["adult", "xxx", "porn", "+18", "18+", "erotic", "érotique", "sexe", "sex ", "hentai"]
        .iter()
        .any(|k| n.contains(k))
}

impl Catalog {
    /// Calcule les champs dérivés (kind, nom minuscule, compteurs par catégorie).
    pub fn prepare(&mut self) {
        fn fill(items: &mut [Item], cats: &mut [Category], kind: &str) {
            let mut counts: HashMap<&str, usize> = HashMap::new();
            for it in items.iter_mut() {
                it.kind = kind.to_string();
                it.lname = it.name.to_lowercase();
            }
            for it in items.iter() {
                *counts.entry(it.cat.as_str()).or_default() += 1;
            }
            for c in cats.iter_mut() {
                c.count = counts.get(c.id.as_str()).copied().unwrap_or(0);
            }
        }
        fill(&mut self.live, &mut self.live_cats, "live");
        fill(&mut self.vod, &mut self.vod_cats, "vod");
        fill(&mut self.series, &mut self.series_cats, "series");
        for e in self.episodes.iter_mut() {
            e.kind = "episode".into();
        }
        // masque les catégories vides
        self.live_cats.retain(|c| c.count > 0);
        self.vod_cats.retain(|c| c.count > 0);
        self.series_cats.retain(|c| c.count > 0);
    }

    pub fn items(&self, kind: &str) -> &[Item] {
        match kind {
            "live" => &self.live,
            "vod" => &self.vod,
            _ => &self.series,
        }
    }

    pub fn cats(&self, kind: &str) -> &[Category] {
        match kind {
            "live" => &self.live_cats,
            "vod" => &self.vod_cats,
            _ => &self.series_cats,
        }
    }
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct Hist {
    pub kind: String,
    pub id: String,
    pub title: String,
    #[serde(default)]
    pub logo: String,
    #[serde(default)]
    pub ext: String,
    #[serde(default)]
    pub pos: f64,
    #[serde(default)]
    pub dur: f64,
    #[serde(default)]
    pub updated: i64,
    /// pour un épisode : série parente
    #[serde(default)]
    pub series_id: String,
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct Group {
    pub id: String,
    pub name: String,
    /// éléments "kind:id"
    #[serde(default)]
    pub items: Vec<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct Reminder {
    pub id: String,
    pub chan_id: String,
    #[serde(default)]
    pub chan_name: String,
    #[serde(default)]
    pub logo: String,
    pub title: String,
    pub start: i64,
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct Schedule {
    pub id: String,
    pub chan_id: String,
    #[serde(default)]
    pub chan_name: String,
    #[serde(default)]
    pub logo: String,
    pub title: String,
    pub start: i64,
    pub end: i64,
    /// pending | recording | done | missed | error
    #[serde(default)]
    pub state: String,
    #[serde(default)]
    pub rec_id: String,
}

#[derive(Serialize, Deserialize, Clone, Default)]
#[serde(default)]
pub struct UserData {
    pub favorites: HashSet<String>,
    pub history: HashMap<String, Hist>,
    /// catégories masquées / épinglées / verrouillées : "kind:catId"
    pub hidden_cats: HashSet<String>,
    pub pinned_cats: HashSet<String>,
    pub locked_cats: HashSet<String>,
    /// éléments masqués : "kind:id"
    pub hidden_items: HashSet<String>,
    pub groups: Vec<Group>,
    /// chaînes récemment regardées (id), la plus récente en premier
    pub recents: Vec<String>,
    pub reminders: Vec<Reminder>,
    pub schedules: Vec<Schedule>,
}

pub fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}
