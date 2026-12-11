//! Secours description / affiche / fond quand le fournisseur IPTV n'en envoie pas.
//! TMDB si l'utilisateur a saisi sa clé (Réglages, jamais écrite dans les erreurs ni les logs), sinon Cinemeta (sans clé).

use serde::Serialize;
use serde_json::Value;
use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

const API: &str = "https://api.themoviedb.org/3";
const IMG: &str = "https://image.tmdb.org/t/p";

#[derive(Serialize, Clone, Default, Debug)]
pub struct TmdbInfo {
    pub title: String,
    pub plot: String,
    pub poster: String,
    pub backdrop: String,
    pub rating: String,
    pub year: String,
}

fn http() -> &'static reqwest::Client {
    static C: OnceLock<reqwest::Client> = OnceLock::new();
    C.get_or_init(|| {
        reqwest::Client::builder()
            .user_agent("IPTV-Lecteur")
            .connect_timeout(Duration::from_secs(10))
            .timeout(Duration::from_secs(20))
            .build()
            .expect("client TMDB")
    })
}

fn cache() -> &'static Mutex<HashMap<String, Option<TmdbInfo>>> {
    static C: OnceLock<Mutex<HashMap<String, Option<TmdbInfo>>>> = OnceLock::new();
    C.get_or_init(|| Mutex::new(HashMap::new()))
}

/// GET TMDB. Clé v3 (32 car.) en paramètre, jeton v4 (long, "eyJ…") en en-tête Bearer.
async fn get(key: &str, path: &str, params: &[(&str, &str)]) -> Result<Value, String> {
    let mut req = http().get(format!("{API}{path}")).query(params);
    if key.len() > 40 {
        req = req.bearer_auth(key);
    } else {
        req = req.query(&[("api_key", key)]);
    }
    // `without_url` : l'URL contient la clé, on ne la laisse jamais sortir dans un message d'erreur.
    let resp = req.send().await.map_err(|e| format!("TMDB injoignable : {}", e.without_url()))?;
    let status = resp.status();
    if status.as_u16() == 401 {
        return Err("Clé TMDB invalide".into());
    }
    if !status.is_success() {
        return Err(format!("TMDB a répondu {}", status.as_u16()));
    }
    resp.json::<Value>().await.map_err(|e| format!("Réponse TMDB illisible : {}", e.without_url()))
}

/// Vérifie une clé (bouton « Tester » des réglages).
pub async fn check_key(key: &str) -> Result<(), String> {
    let key = key.trim();
    if key.is_empty() {
        return Err("Aucune clé saisie".into());
    }
    get(key, "/configuration", &[]).await.map(|_| ())
}

fn is_year(s: &str) -> bool {
    s.len() == 4 && s.chars().all(|c| c.is_ascii_digit()) && (s.starts_with("19") || s.starts_with("20"))
}

/// « FR - Le Film (2021) 4K MULTI » → ("Le Film", Some("2021")).
pub fn clean_title(name: &str) -> (String, Option<String>) {
    let mut year: Option<String> = None;
    // 1) retire (...) [...] {...} en notant l'année éventuelle
    let mut out = String::new();
    let mut depth_close: Option<char> = None;
    let mut inner = String::new();
    for c in name.chars() {
        match depth_close {
            Some(close) => {
                if c == close {
                    let t = inner.trim().to_string();
                    if year.is_none() && is_year(&t) {
                        year = Some(t);
                    }
                    inner.clear();
                    depth_close = None;
                    out.push(' ');
                } else {
                    inner.push(c);
                }
            }
            None => match c {
                '(' => depth_close = Some(')'),
                '[' => depth_close = Some(']'),
                '{' => depth_close = Some('}'),
                _ => out.push(c),
            },
        }
    }
    if depth_close.is_some() {
        out.push_str(&inner); // parenthèse jamais fermée : on garde le texte
    }
    // 2) « FR | Titre » ou « |FR| Titre » → dernier morceau non vide
    if out.contains('|') {
        if let Some(last) = out.split('|').map(|s| s.trim()).filter(|s| !s.is_empty()).last() {
            out = last.to_string();
        }
    }
    // 3) préfixe « FR - » / « VOD : » (2 à 4 caractères suivis d'un tiret ou deux-points entourés d'espaces)
    let t = out.trim();
    let mut title = t.to_string();
    if let Some(pos) = t.find(|c: char| c == '-' || c == ':') {
        let (pre, rest) = t.split_at(pos);
        let pre_t = pre.trim();
        let rest_t = rest[1..].to_string();
        if (2..=4).contains(&pre_t.chars().count())
            && pre_t.chars().all(|c| c.is_ascii_alphanumeric())
            && rest_t.starts_with(' ')
            && !rest_t.trim().is_empty()
        {
            title = rest_t.trim().to_string();
        }
    }
    // 4) retire les mentions de qualité/langue isolées et l'année finale
    const NOISE: &[&str] = &[
        "4k", "uhd", "hd", "fhd", "fullhd", "sd", "1080p", "720p", "2160p", "multi", "vostfr", "vf", "vff", "vfq", "vo",
        "truefrench", "french", "hdr", "hdr10", "bluray", "web-dl", "webrip", "hevc", "x264", "x265",
    ];
    let mut words: Vec<&str> = title.split_whitespace().collect();
    words.retain(|w| !NOISE.contains(&w.to_lowercase().as_str()));
    if let Some(last) = words.last() {
        if words.len() > 1 && is_year(last) {
            if year.is_none() {
                year = Some(last.to_string());
            }
            words.pop();
        }
    }
    let title = words.join(" ").trim_matches(|c: char| c == '-' || c == ':' || c.is_whitespace()).to_string();
    (title, year)
}

fn img(size: &str, path: &Value) -> String {
    match path.as_str() {
        Some(p) if !p.is_empty() => format!("{IMG}/{size}{p}"),
        _ => String::new(),
    }
}

fn to_info(kind_tv: bool, r: &Value, plot: String) -> TmdbInfo {
    let date = r.get(if kind_tv { "first_air_date" } else { "release_date" }).and_then(|d| d.as_str()).unwrap_or("");
    let rating = r.get("vote_average").and_then(|v| v.as_f64()).filter(|v| *v > 0.0).map(|v| format!("{v:.1}")).unwrap_or_default();
    TmdbInfo {
        title: r.get(if kind_tv { "name" } else { "title" }).and_then(|t| t.as_str()).unwrap_or("").to_string(),
        plot,
        poster: img("w500", &r["poster_path"]),
        backdrop: img("w1280", &r["backdrop_path"]),
        rating,
        year: date.chars().take(4).collect(),
    }
}

/// Cherche un film (`kind` = "vod") ou une série (`kind` = "series").
/// Clé TMDB renseignée → TMDB (en français) ; sinon, ou si TMDB ne trouve rien / échoue → Cinemeta (sans clé, surtout en anglais).
pub async fn lookup(key: &str, kind: &str, raw_title: &str, year_hint: Option<&str>) -> Result<Option<TmdbInfo>, String> {
    let key = key.trim();
    if !key.is_empty() {
        match lookup_tmdb(key, kind, raw_title, year_hint).await {
            Ok(Some(i)) => return Ok(Some(i)),
            Ok(None) | Err(_) => {} // on tente Cinemeta plutôt que de ne rien afficher
        }
    }
    lookup_cinemeta(kind, raw_title, year_hint).await
}

async fn lookup_tmdb(key: &str, kind: &str, raw_title: &str, year_hint: Option<&str>) -> Result<Option<TmdbInfo>, String> {
    let tv = kind == "series";
    let (title, year_in_name) = clean_title(raw_title);
    if title.is_empty() {
        return Ok(None);
    }
    let year = year_hint.filter(|y| is_year(y)).map(|s| s.to_string()).or(year_in_name);

    let ck = format!("tmdb|{kind}|{}|{}", title.to_lowercase(), year.clone().unwrap_or_default());
    if let Some(hit) = cache().lock().unwrap().get(&ck) {
        return Ok(hit.clone());
    }

    let (path, ykey) = if tv { ("/search/tv", "first_air_date_year") } else { ("/search/movie", "year") };
    let mut found: Option<Value> = None;
    // d'abord avec l'année (plus précis), puis sans
    let mut attempts: Vec<Option<String>> = Vec::new();
    if year.is_some() {
        attempts.push(year.clone());
    }
    attempts.push(None);
    for y in attempts {
        let mut params: Vec<(&str, &str)> = vec![("query", title.as_str()), ("language", "fr-FR"), ("include_adult", "false")];
        if let Some(y) = y.as_deref() {
            params.push((ykey, y));
        }
        let v = get(key, path, &params).await?;
        if let Some(first) = v["results"].as_array().and_then(|a| a.first()) {
            found = Some(first.clone());
            break;
        }
    }
    let Some(r) = found else {
        cache().lock().unwrap().insert(ck, None);
        return Ok(None);
    };

    let mut plot = r["overview"].as_str().unwrap_or("").trim().to_string();
    if plot.is_empty() {
        // pas de résumé en français : on prend la version anglaise plutôt que rien
        if let Some(id) = r["id"].as_i64() {
            let d = get(key, &format!("/{}/{id}", if tv { "tv" } else { "movie" }), &[("language", "en-US")]).await?;
            plot = d["overview"].as_str().unwrap_or("").trim().to_string();
        }
    }
    let info = to_info(tv, &r, plot);
    cache().lock().unwrap().insert(ck, Some(info.clone()));
    Ok(Some(info))
}

// ---------------------------------------------------------------- Cinemeta (secours sans clé)

const CINEMETA: &str = "https://v3-cinemeta.strem.io";

fn enc(s: &str) -> String {
    url::form_urlencoded::byte_serialize(s.as_bytes()).collect::<String>().replace('+', "%20")
}

async fn cine_get(path: &str) -> Result<Value, String> {
    let resp = http().get(format!("{CINEMETA}{path}")).send().await.map_err(|e| format!("Cinemeta injoignable : {}", e.without_url()))?;
    if !resp.status().is_success() {
        return Err(format!("Cinemeta a répondu {}", resp.status().as_u16()));
    }
    resp.json::<Value>().await.map_err(|e| format!("Réponse Cinemeta illisible : {}", e.without_url()))
}

/// Choisit dans les résultats : titre identique + année si connue, sinon année seule, sinon premier résultat.
fn pick_meta<'a>(metas: &'a [Value], title: &str, year: Option<&str>) -> Option<&'a Value> {
    let t = title.to_lowercase();
    let yr = |m: &Value| m["releaseInfo"].as_str().or(m["year"].as_str()).unwrap_or("").chars().take(4).collect::<String>();
    let same_name = |m: &&Value| m["name"].as_str().map(|n| n.to_lowercase() == t).unwrap_or(false);
    if let Some(y) = year {
        if let Some(m) = metas.iter().find(|m| same_name(m) && yr(m) == y) {
            return Some(m);
        }
        if let Some(m) = metas.iter().find(|m| yr(m) == y) {
            return Some(m);
        }
    }
    metas.iter().find(same_name).or_else(|| metas.first())
}

async fn lookup_cinemeta(kind: &str, raw_title: &str, year_hint: Option<&str>) -> Result<Option<TmdbInfo>, String> {
    let tv = kind == "series";
    let ty = if tv { "series" } else { "movie" };
    let (title, year_in_name) = clean_title(raw_title);
    if title.is_empty() {
        return Ok(None);
    }
    let year = year_hint.filter(|y| is_year(y)).map(|s| s.to_string()).or(year_in_name);
    let ck = format!("cine|{kind}|{}|{}", title.to_lowercase(), year.clone().unwrap_or_default());
    if let Some(hit) = cache().lock().unwrap().get(&ck) {
        return Ok(hit.clone());
    }

    let found = cine_get(&format!("/catalog/{ty}/top/search={}.json", enc(&title))).await?;
    let metas = found["metas"].as_array().cloned().unwrap_or_default();
    let Some(m) = pick_meta(&metas, &title, year.as_deref()) else {
        cache().lock().unwrap().insert(ck, None);
        return Ok(None);
    };
    let id = m["id"].as_str().unwrap_or("").to_string();
    // la recherche ne renvoie pas le résumé : on le demande à fiche complète
    let full = if id.is_empty() { Value::Null } else { cine_get(&format!("/meta/{ty}/{}.json", enc(&id))).await.map(|v| v["meta"].clone()).unwrap_or(Value::Null) };
    let pick = |k: &str| full[k].as_str().or(m[k].as_str()).unwrap_or("").to_string();
    let rating = full["imdbRating"].as_str().and_then(|r| r.parse::<f64>().ok()).filter(|v| *v > 0.0).map(|v| format!("{v:.1}")).unwrap_or_default();
    let info = TmdbInfo {
        title: pick("name"),
        plot: full["description"].as_str().unwrap_or("").trim().to_string(),
        poster: pick("poster"),
        backdrop: pick("background"),
        rating,
        year: full["year"].as_str().or(full["releaseInfo"].as_str()).or(m["releaseInfo"].as_str()).unwrap_or("").chars().take(4).collect(),
    };
    cache().lock().unwrap().insert(ck, Some(info.clone()));
    Ok(Some(info))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn titres_nettoyes() {
        assert_eq!(clean_title("FR - Le Film (2021) 4K MULTI"), ("Le Film".into(), Some("2021".into())));
        assert_eq!(clean_title("|FR| Avatar 2009"), ("Avatar".into(), Some("2009".into())));
        assert_eq!(clean_title("Ant-Man [HD]"), ("Ant-Man".into(), None));
        assert_eq!(clean_title("VOD : Mission Impossible - Fallout"), ("Mission Impossible - Fallout".into(), None));
        assert_eq!(clean_title("2012"), ("2012".into(), None));
    }

    /// Test réseau (lancé à la main : `cargo test cinemeta -- --ignored --nocapture`).
    #[tokio::test]
    #[ignore]
    async fn cinemeta_reel() {
        let i = lookup("", "vod", "FR - Inception (2010) 4K MULTI", None).await.unwrap().expect("trouvé");
        println!("{} | {} | {} | {}", i.title, i.year, i.rating, i.plot.chars().take(80).collect::<String>());
        assert_eq!(i.title, "Inception");
        assert!(!i.plot.is_empty() && !i.poster.is_empty());
        let s = lookup("", "series", "Breaking Bad", None).await.unwrap().expect("série trouvée");
        assert_eq!(s.title, "Breaking Bad");
        assert!(lookup("", "vod", "Zzzqqxx introuvable 987", None).await.unwrap().is_none());
        // une clé TMDB invalide ne doit pas empêcher le secours Cinemeta
        let k = lookup("cle-bidon", "vod", "Inception", Some("2010")).await.unwrap().expect("secours");
        assert_eq!(k.title, "Inception");
    }
}
