use crate::models::{Category, Item, Profile};
use base64::{engine::general_purpose::STANDARD, Engine};
use percent_encoding::{utf8_percent_encode, NON_ALPHANUMERIC};
use reqwest::Client;
use serde::{de::IgnoredAny, Deserialize, Deserializer, Serialize};
use std::time::Duration;

/// Les panels Xtream renvoient des nombres, des chaînes ou null au hasard : on normalise en String.
fn flex<'de, D: Deserializer<'de>>(d: D) -> Result<String, D::Error> {
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum F {
        S(String),
        I(i64),
        U(u64),
        Fl(f64),
        B(bool),
        Other(IgnoredAny),
    }
    Ok(match F::deserialize(d)? {
        F::S(s) => s,
        F::I(i) => i.to_string(),
        F::U(u) => u.to_string(),
        F::Fl(f) => f.to_string(),
        F::B(b) => b.to_string(),
        F::Other(_) => String::new(),
    })
}

fn flex_i64(s: &str) -> i64 {
    s.trim().parse::<i64>().unwrap_or(0)
}

/// Normalise l'adresse du serveur : ajoute http://, retire /c, /player_api.php, /get.php…
pub fn normalize_server(input: &str) -> String {
    let mut s = input.trim().to_string();
    if !s.contains("://") {
        s = format!("http://{s}");
    }
    if let Ok(u) = url::Url::parse(&s) {
        let mut origin = format!("{}://{}", u.scheme(), u.host_str().unwrap_or(""));
        if let Some(p) = u.port() {
            origin.push_str(&format!(":{p}"));
        }
        let mut path = u.path().trim_end_matches('/').to_string();
        for suffix in ["/player_api.php", "/get.php", "/xmltv.php", "/panel_api.php", "/c"] {
            if let Some(stripped) = path.strip_suffix(suffix) {
                path = stripped.to_string();
            }
        }
        return format!("{origin}{path}");
    }
    s.trim_end_matches('/').to_string()
}

fn enc(s: &str) -> String {
    utf8_percent_encode(s, NON_ALPHANUMERIC).to_string()
}

pub fn live_url(p: &Profile, id: &str, fmt: &str) -> String {
    format!(
        "{}/live/{}/{}/{}.{}",
        normalize_server(&p.server),
        enc(&p.username),
        enc(&p.password),
        id,
        fmt
    )
}

pub fn movie_url(p: &Profile, id: &str, ext: &str) -> String {
    let ext = if ext.is_empty() { "mp4" } else { ext };
    format!(
        "{}/movie/{}/{}/{}.{}",
        normalize_server(&p.server),
        enc(&p.username),
        enc(&p.password),
        id,
        ext
    )
}

pub fn episode_url(p: &Profile, id: &str, ext: &str) -> String {
    let ext = if ext.is_empty() { "mp4" } else { ext };
    format!(
        "{}/series/{}/{}/{}.{}",
        normalize_server(&p.server),
        enc(&p.username),
        enc(&p.password),
        id,
        ext
    )
}

async fn api(
    http: &Client,
    p: &Profile,
    action: Option<&str>,
    extra: &[(&str, &str)],
) -> Result<Vec<u8>, String> {
    let base = normalize_server(&p.server);
    let mut u = url::Url::parse(&format!("{base}/player_api.php")).map_err(|e| format!("Adresse invalide : {e}"))?;
    {
        let mut q = u.query_pairs_mut();
        q.append_pair("username", &p.username);
        q.append_pair("password", &p.password);
        if let Some(a) = action {
            q.append_pair("action", a);
        }
        for (k, v) in extra {
            q.append_pair(k, v);
        }
    }
    let resp = http
        .get(u)
        .timeout(Duration::from_secs(90))
        .send()
        .await
        .map_err(|e| format!("Connexion impossible : {}", friendly(&e)))?;
    if !resp.status().is_success() {
        let s = resp.status();
        return Err(if matches!(s.as_u16(), 401 | 403 | 406 | 444 | 456) {
            format!("Accès refusé par le serveur ({s}) : le fournisseur bloque peut-être ce lecteur, cette adresse IP ou le compte")
        } else {
            format!("Le serveur a répondu {s}")
        });
    }
    resp.bytes().await.map(|b| b.to_vec()).map_err(|e| format!("Lecture interrompue : {}", friendly(&e)))
}

pub fn is_denied(e: &str) -> bool {
    e.starts_with("Accès refusé par le serveur")
}

pub fn friendly(e: &reqwest::Error) -> String {
    if e.is_timeout() {
        "délai dépassé".into()
    } else if e.is_connect() {
        // détail de la cause (réseau local refusé par macOS, connexion refusée, hôte inatteignable…)
        let mut cause = String::new();
        let mut src = std::error::Error::source(e);
        while let Some(x) = src {
            cause = x.to_string();
            src = x.source();
        }
        if cause.is_empty() { "serveur injoignable".into() } else { format!("serveur injoignable ({cause})") }
    } else {
        e.to_string()
    }
}

#[derive(Serialize, Default, Clone, Debug)]
pub struct AccountInfo {
    pub status: String,
    pub exp_date: String,
    pub is_trial: bool,
    pub max_connections: String,
    pub active_connections: String,
    pub username: String,
    /// Décalage (secondes) entre l'heure locale du serveur et l'heure UTC : sert au rattrapage (timeshift).
    pub server_offset: i64,
}

pub async fn authenticate(http: &Client, p: &Profile) -> Result<AccountInfo, String> {
    let bytes = api(http, p, None, &[]).await?;
    let v: serde_json::Value = serde_json::from_slice(&bytes)
        .map_err(|_| "Réponse inattendue du serveur (identifiants ou adresse incorrects ?)".to_string())?;
    let ui = v.get("user_info").ok_or("Identifiants refusés par le serveur")?;
    let s = |k: &str| match ui.get(k) {
        Some(serde_json::Value::String(s)) => s.clone(),
        Some(serde_json::Value::Number(n)) => n.to_string(),
        _ => String::new(),
    };
    if s("auth") == "0" {
        return Err("Identifiants refusés par le serveur".into());
    }
    let status = s("status");
    if !status.is_empty() && status.to_lowercase() != "active" {
        return Err(format!("Compte non actif ({status})"));
    }
    Ok(AccountInfo {
        status,
        exp_date: s("exp_date"),
        is_trial: s("is_trial") == "1",
        max_connections: s("max_connections"),
        active_connections: s("active_cons"),
        username: s("username"),
        server_offset: server_offset(&v),
    })
}

/// Décalage heure serveur / UTC, déduit de server_info.time_now (heure locale du serveur) et timestamp_now (UTC).
fn server_offset(v: &serde_json::Value) -> i64 {
    let si = match v.get("server_info") {
        Some(s) => s,
        None => return 0,
    };
    let get_s = |k: &str| match si.get(k) {
        Some(serde_json::Value::String(s)) => s.clone(),
        Some(serde_json::Value::Number(n)) => n.to_string(),
        _ => String::new(),
    };
    let ts: i64 = get_s("timestamp_now").parse().unwrap_or(0);
    let local = crate::epg::parse_local_datetime(&get_s("time_now"));
    match (ts, local) {
        (t, Some(l)) if t > 0 => {
            // arrondi au quart d'heure (les latences de l'API faussent de quelques secondes)
            let d = l - t;
            ((d as f64 / 900.0).round() as i64) * 900
        }
        _ => 0,
    }
}

#[derive(Deserialize)]
struct RawCat {
    #[serde(default, deserialize_with = "flex")]
    category_id: String,
    #[serde(default, deserialize_with = "flex")]
    category_name: String,
}

#[derive(Deserialize)]
struct RawLive {
    #[serde(default, deserialize_with = "flex")]
    stream_id: String,
    #[serde(default, deserialize_with = "flex")]
    name: String,
    #[serde(default, deserialize_with = "flex")]
    stream_icon: String,
    #[serde(default, deserialize_with = "flex")]
    category_id: String,
    #[serde(default, deserialize_with = "flex")]
    epg_channel_id: String,
    #[serde(default, deserialize_with = "flex")]
    num: String,
    #[serde(default, deserialize_with = "flex")]
    tv_archive: String,
    #[serde(default, deserialize_with = "flex")]
    tv_archive_duration: String,
}

#[derive(Deserialize)]
struct RawVod {
    #[serde(default, deserialize_with = "flex")]
    stream_id: String,
    #[serde(default, deserialize_with = "flex")]
    name: String,
    #[serde(default, deserialize_with = "flex")]
    stream_icon: String,
    #[serde(default, deserialize_with = "flex")]
    category_id: String,
    #[serde(default, deserialize_with = "flex")]
    rating: String,
    #[serde(default, deserialize_with = "flex")]
    container_extension: String,
    #[serde(default, deserialize_with = "flex")]
    added: String,
    #[serde(default, deserialize_with = "flex")]
    year: String,
}

#[derive(Deserialize)]
struct RawSeries {
    #[serde(default, deserialize_with = "flex")]
    series_id: String,
    #[serde(default, deserialize_with = "flex")]
    name: String,
    #[serde(default, deserialize_with = "flex")]
    cover: String,
    #[serde(default, deserialize_with = "flex")]
    category_id: String,
    #[serde(default, deserialize_with = "flex")]
    rating: String,
    #[serde(default, alias = "releaseDate", deserialize_with = "flex")]
    release_date: String,
    #[serde(default, deserialize_with = "flex")]
    last_modified: String,
}

fn parse_list<T: for<'de> Deserialize<'de>>(bytes: &[u8], what: &str) -> Result<Vec<T>, String> {
    // Certains panels répondent {} ou false quand la section est vide.
    match serde_json::from_slice::<Vec<T>>(bytes) {
        Ok(v) => Ok(v),
        Err(e) => {
            let head = String::from_utf8_lossy(&bytes[..bytes.len().min(40)]).to_string();
            if head.trim_start().starts_with('{') || head.trim() == "false" || head.trim() == "null" {
                Ok(Vec::new())
            } else {
                Err(format!("{what} : réponse illisible ({e})"))
            }
        }
    }
}

fn cats(raw: Vec<RawCat>) -> Vec<Category> {
    raw.into_iter()
        .map(|c| Category { id: c.category_id, name: c.category_name, count: 0 })
        .collect()
}

pub struct Fetched {
    pub live_cats: Vec<Category>,
    pub vod_cats: Vec<Category>,
    pub series_cats: Vec<Category>,
    pub live: Vec<Item>,
    pub vod: Vec<Item>,
    pub series: Vec<Item>,
}

async fn live_part(http: &Client, p: &Profile) -> Result<(Vec<Category>, Vec<Item>), String> {
    let (c, s) = tokio::join!(
        api(http, p, Some("get_live_categories"), &[]),
        api(http, p, Some("get_live_streams"), &[])
    );
    let cats_v = cats(parse_list::<RawCat>(&c?, "Catégories live")?);
    let items = parse_list::<RawLive>(&s?, "Chaînes")?
        .into_iter()
        .enumerate()
        .map(|(i, r)| Item {
            num: if r.num.is_empty() { i as i64 } else { flex_i64(&r.num) },
            id: r.stream_id,
            name: r.name,
            logo: r.stream_icon,
            cat: r.category_id,
            epg: r.epg_channel_id,
            archive: if r.tv_archive == "1" { (flex_i64(&r.tv_archive_duration).clamp(1, 30)) as u32 } else { 0 },
            ..Default::default()
        })
        .collect();
    Ok((cats_v, items))
}

async fn vod_part(http: &Client, p: &Profile) -> Result<(Vec<Category>, Vec<Item>), String> {
    let (c, s) = tokio::join!(
        api(http, p, Some("get_vod_categories"), &[]),
        api(http, p, Some("get_vod_streams"), &[])
    );
    let cats_v = cats(parse_list::<RawCat>(&c?, "Catégories films")?);
    let items = parse_list::<RawVod>(&s?, "Films")?
        .into_iter()
        .map(|r| Item {
            added: flex_i64(&r.added),
            id: r.stream_id,
            name: r.name,
            logo: r.stream_icon,
            cat: r.category_id,
            rating: r.rating,
            ext: r.container_extension,
            year: r.year,
            ..Default::default()
        })
        .collect();
    Ok((cats_v, items))
}

async fn series_part(http: &Client, p: &Profile) -> Result<(Vec<Category>, Vec<Item>), String> {
    let (c, s) = tokio::join!(
        api(http, p, Some("get_series_categories"), &[]),
        api(http, p, Some("get_series"), &[])
    );
    let cats_v = cats(parse_list::<RawCat>(&c?, "Catégories séries")?);
    let items = parse_list::<RawSeries>(&s?, "Séries")?
        .into_iter()
        .map(|r| Item {
            added: flex_i64(&r.last_modified),
            id: r.series_id,
            name: r.name,
            logo: r.cover,
            cat: r.category_id,
            rating: r.rating,
            year: r.release_date.chars().take(4).collect(),
            ..Default::default()
        })
        .collect();
    Ok((cats_v, items))
}

pub async fn fetch_catalog(http: &Client, p: &Profile) -> Result<Fetched, String> {
    // Une section vide ou refusée par le panel ne doit pas empêcher les autres de charger.
    let (l, v, s) = tokio::join!(live_part(http, p), vod_part(http, p), series_part(http, p));
    if l.is_err() && v.is_err() && s.is_err() {
        return Err(l.err().unwrap());
    }
    let (live_cats, live) = l.unwrap_or_default();
    let (vod_cats, vod) = v.unwrap_or_default();
    let (series_cats, series) = s.unwrap_or_default();
    Ok(Fetched { live_cats, vod_cats, series_cats, live, vod, series })
}

// ---------- Détails ----------

#[derive(Serialize, Default)]
pub struct VodInfo {
    pub name: String,
    pub plot: String,
    pub cast: String,
    pub director: String,
    pub genre: String,
    pub release: String,
    pub duration: String,
    pub rating: String,
    pub trailer: String,
    pub backdrop: String,
    pub cover: String,
    pub ext: String,
    /// Résolution, codecs, débit… (absent si le serveur ne les donne pas).
    pub tech: Option<crate::mediainfo::MediaTech>,
}

fn vs(v: &serde_json::Value, k: &str) -> String {
    match v.get(k) {
        Some(serde_json::Value::String(s)) => s.clone(),
        Some(serde_json::Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

/// Première valeur non vide parmi plusieurs noms de champs possibles (les panels ne sont pas d'accord).
fn pick(v: &serde_json::Value, keys: &[&str]) -> String {
    keys.iter().map(|k| vs(v, k).trim().to_string()).find(|s| !s.is_empty()).unwrap_or_default()
}

fn first_str(v: &serde_json::Value, k: &str) -> String {
    match v.get(k) {
        Some(serde_json::Value::Array(a)) => a
            .iter()
            .find_map(|x| x.as_str().map(|s| s.to_string()))
            .unwrap_or_default(),
        Some(serde_json::Value::String(s)) => s.clone(),
        _ => String::new(),
    }
}

pub fn timeshift_url(p: &Profile, id: &str, start_local: &str, minutes: i64) -> String {
    format!(
        "{}/timeshift/{}/{}/{}/{}/{}.ts",
        normalize_server(&p.server),
        enc(&p.username),
        enc(&p.password),
        minutes,
        start_local,
        id
    )
}

pub async fn vod_info(http: &Client, p: &Profile, id: &str) -> Result<VodInfo, String> {
    let bytes = api(http, p, Some("get_vod_info"), &[("vod_id", id)]).await?;
    let v: serde_json::Value = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
    let info = v.get("info").cloned().unwrap_or_default();
    let md = v.get("movie_data").cloned().unwrap_or_default();
    let plot_keys = ["plot", "description", "overview", "o_plot", "synopsis", "summary"];
    let release = {
        let r = vs(&info, "releasedate");
        if r.is_empty() { vs(&info, "release_date") } else { r }
    };
    Ok(VodInfo {
        name: vs(&info, "name"),
        plot: { let p = pick(&info, &plot_keys); if p.is_empty() { pick(&md, &plot_keys) } else { p } },
        cast: { let c = vs(&info, "cast"); if c.is_empty() { vs(&info, "actors") } else { c } },
        director: vs(&info, "director"),
        genre: vs(&info, "genre"),
        release,
        duration: vs(&info, "duration"),
        rating: vs(&info, "rating"),
        trailer: vs(&info, "youtube_trailer"),
        backdrop: first_str(&info, "backdrop_path"),
        cover: { let c = vs(&info, "movie_image"); if c.is_empty() { vs(&info, "cover_big") } else { c } },
        ext: vs(&md, "container_extension"),
        tech: crate::mediainfo::from_ffprobe(&info),
    })
}

#[derive(Serialize, Default)]
pub struct Episode {
    pub id: String,
    pub num: i64,
    pub title: String,
    pub ext: String,
    pub plot: String,
    pub image: String,
    pub duration: String,
    pub tech: Option<crate::mediainfo::MediaTech>,
}

#[derive(Serialize, Default)]
pub struct Season {
    pub number: i64,
    pub episodes: Vec<Episode>,
}

#[derive(Serialize, Default)]
pub struct SeriesInfo {
    pub name: String,
    pub plot: String,
    pub cast: String,
    pub director: String,
    pub genre: String,
    pub release: String,
    pub rating: String,
    pub cover: String,
    pub backdrop: String,
    pub seasons: Vec<Season>,
}

pub async fn series_info(http: &Client, p: &Profile, id: &str) -> Result<SeriesInfo, String> {
    let bytes = api(http, p, Some("get_series_info"), &[("series_id", id)]).await?;
    let v: serde_json::Value = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
    let info = v.get("info").cloned().unwrap_or_default();
    let mut seasons: Vec<Season> = Vec::new();

    let mut push_eps = |season_key: i64, arr: &Vec<serde_json::Value>| {
        let mut eps: Vec<Episode> = arr
            .iter()
            .map(|e| {
                let ei = e.get("info").cloned().unwrap_or_default();
                Episode {
                    id: vs(e, "id"),
                    num: vs(e, "episode_num").parse().unwrap_or(0),
                    title: vs(e, "title"),
                    ext: vs(e, "container_extension"),
                    plot: { let p = pick(&ei, &["plot", "description", "overview"]); if p.is_empty() { pick(e, &["plot", "description"]) } else { p } },
                    image: vs(&ei, "movie_image"),
                    duration: vs(&ei, "duration"),
                    tech: crate::mediainfo::from_ffprobe(&ei),
                }
            })
            .collect();
        eps.sort_by_key(|e| e.num);
        seasons.push(Season { number: season_key, episodes: eps });
    };
    match v.get("episodes") {
        Some(serde_json::Value::Object(map)) => {
            for (k, val) in map {
                if let Some(arr) = val.as_array() {
                    push_eps(k.parse().unwrap_or(0), arr);
                }
            }
        }
        Some(serde_json::Value::Array(all)) => {
            for (i, val) in all.iter().enumerate() {
                if let Some(arr) = val.as_array() {
                    push_eps(i as i64 + 1, arr);
                }
            }
        }
        _ => {}
    }
    seasons.sort_by_key(|s| s.number);

    Ok(SeriesInfo {
        name: vs(&info, "name"),
        plot: { let p = pick(&info, &["plot", "description", "overview", "synopsis", "summary"]); if p.is_empty() { pick(&v, &["plot", "description"]) } else { p } },
        cast: vs(&info, "cast"),
        director: vs(&info, "director"),
        genre: vs(&info, "genre"),
        release: { let r = vs(&info, "releaseDate"); if r.is_empty() { vs(&info, "release_date") } else { r } },
        rating: vs(&info, "rating"),
        cover: vs(&info, "cover"),
        backdrop: first_str(&info, "backdrop_path"),
        seasons,
    })
}

#[derive(Serialize)]
pub struct EpgEntry {
    pub title: String,
    pub description: String,
    pub start: i64,
    pub end: i64,
}

fn b64(s: &str) -> String {
    STANDARD
        .decode(s.trim())
        .ok()
        .and_then(|b| String::from_utf8(b).ok())
        .unwrap_or_else(|| s.to_string())
}

pub async fn short_epg(http: &Client, p: &Profile, stream_id: &str) -> Result<Vec<EpgEntry>, String> {
    let bytes = api(http, p, Some("get_short_epg"), &[("stream_id", stream_id), ("limit", "8")]).await?;
    let v: serde_json::Value = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
    let list = v.get("epg_listings").and_then(|x| x.as_array()).cloned().unwrap_or_default();
    Ok(list
        .iter()
        .map(|e| EpgEntry {
            title: b64(&vs(e, "title")),
            description: b64(&vs(e, "description")),
            start: vs(e, "start_timestamp").parse().unwrap_or(0),
            end: vs(e, "stop_timestamp").parse().unwrap_or(0),
        })
        .collect())
}
