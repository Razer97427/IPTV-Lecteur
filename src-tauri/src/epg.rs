//! Guide des programmes : téléchargement et lecture d'un fichier XMLTV, calculs de dates (sans dépendance chrono).

use quick_xml::{events::Event, Reader};
use serde::{Deserialize, Serialize};
use std::{collections::HashMap, io::Read, time::Duration};

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct Prog {
    pub start: i64,
    pub end: i64,
    pub title: String,
    pub desc: String,
}

/// État d'une source de guide (chargée ou en erreur).
#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct SourceInfo {
    pub label: String,
    pub ok: bool,
    pub channels: usize,
    pub programmes: usize,
    pub error: String,
}

#[derive(Default)]
pub struct EpgStore {
    pub profile_id: String,
    pub fetched_at: i64,
    /// clé = `Item::epg_key()` de la chaîne du catalogue (identifiant XMLTV en minuscules, ou « ~id » sans identifiant)
    pub by_chan: HashMap<String, Vec<Prog>>,
    pub programmes: usize,
    pub sources: Vec<SourceInfo>,
    /// nombre de chaînes live du catalogue (pour mesurer la couverture)
    pub total_live: usize,
}

#[derive(Serialize, Default, Clone)]
pub struct EpgStatus {
    pub loaded: bool,
    pub fetched_at: i64,
    /// chaînes du catalogue qui ont au moins un programme
    pub channels: usize,
    pub programmes: usize,
    pub total_live: usize,
    pub sources: Vec<SourceInfo>,
}

impl EpgStore {
    pub fn status(&self) -> EpgStatus {
        EpgStatus {
            loaded: true,
            fetched_at: self.fetched_at,
            channels: self.by_chan.len(),
            programmes: self.programmes,
            total_live: self.total_live,
            sources: self.sources.clone(),
        }
    }
}

// ---------------------------------------------------------------- dates

/// Jours depuis 1970-01-01 pour une date civile (algorithme de H. Hinnant).
pub fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146097 + doe - 719468
}

pub fn civil_from_days(z: i64) -> (i64, i64, i64) {
    let z = z + 719468;
    let era = if z >= 0 { z } else { z - 146096 } / 146097;
    let doe = z - era * 146097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    (if m <= 2 { y + 1 } else { y }, m, d)
}

fn num(s: &str) -> Option<i64> {
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse().ok()
}

/// « 2024-05-01 14:03:10 » (heure locale du serveur) → secondes depuis 1970 comme si c'était de l'UTC.
pub fn parse_local_datetime(s: &str) -> Option<i64> {
    let s = s.trim();
    let (d, t) = s.split_once(' ')?;
    let mut dp = d.split('-');
    let mut tp = t.split(':');
    let (y, mo, da) = (num(dp.next()?)?, num(dp.next()?)?, num(dp.next()?)?);
    let (h, mi, se) = (num(tp.next()?)?, num(tp.next()?)?, num(tp.next().unwrap_or("0"))?);
    Some(days_from_civil(y, mo, da) * 86400 + h * 3600 + mi * 60 + se)
}

/// « 20240501140310 +0200 » → secondes UTC.
pub fn parse_xmltv_time(s: &str) -> Option<i64> {
    let s = s.trim();
    let (dt, tz) = match s.split_once(' ') {
        Some((a, b)) => (a, b.trim()),
        None => (s, ""),
    };
    if dt.len() < 12 {
        return None;
    }
    let y = num(dt.get(0..4)?)?;
    let mo = num(dt.get(4..6)?)?;
    let d = num(dt.get(6..8)?)?;
    let h = num(dt.get(8..10)?)?;
    let mi = num(dt.get(10..12)?)?;
    let se = dt.get(12..14).and_then(num).unwrap_or(0);
    let mut t = days_from_civil(y, mo, d) * 86400 + h * 3600 + mi * 60 + se;
    if tz.len() >= 5 && (tz.starts_with('+') || tz.starts_with('-')) {
        let sign = if tz.starts_with('-') { -1 } else { 1 };
        let oh = num(&tz[1..3]).unwrap_or(0);
        let om = num(&tz[3..5]).unwrap_or(0);
        t -= sign * (oh * 3600 + om * 60);
    }
    Some(t)
}

/// Format attendu par les URL de rattrapage Xtream : AAAA-MM-JJ:HH-MM (heure locale du serveur).
pub fn fmt_timeshift(utc_secs: i64, server_offset: i64) -> String {
    let t = utc_secs + server_offset;
    let days = t.div_euclid(86400);
    let rem = t.rem_euclid(86400);
    let (y, m, d) = civil_from_days(days);
    format!("{y:04}-{m:02}-{d:02}:{:02}-{:02}", rem / 3600, (rem % 3600) / 60)
}

// ---------------------------------------------------------------- téléchargement

pub async fn fetch(http: &reqwest::Client, url: &str) -> Result<Vec<u8>, String> {
    let resp = http
        .get(url)
        .timeout(Duration::from_secs(240))
        .send()
        .await
        .map_err(|e| format!("Guide injoignable : {}", crate::xtream::friendly(&e)))?;
    if !resp.status().is_success() {
        return Err(format!("Le serveur du guide a répondu {}", resp.status()));
    }
    let bytes = resp.bytes().await.map_err(|e| format!("Guide interrompu : {}", crate::xtream::friendly(&e)))?;
    if bytes.len() > 2 && bytes[0] == 0x1f && bytes[1] == 0x8b {
        let mut out = Vec::new();
        flate2::read::GzDecoder::new(&bytes[..])
            .read_to_end(&mut out)
            .map_err(|e| format!("Guide compressé illisible : {e}"))?;
        return Ok(out);
    }
    Ok(bytes.to_vec())
}

// ---------------------------------------------------------------- copie sur disque

/// Contenu du fichier de cache : le guide déjà lu, pour ne pas le retélécharger à chaque lancement.
#[derive(Serialize, Deserialize)]
struct Cached {
    v: u32,
    /// empreinte des adresses de guide + taille du catalogue : change quand on modifie les réglages ou le catalogue
    sig: u64,
    profile_id: String,
    fetched_at: i64,
    programmes: usize,
    total_live: usize,
    sources: Vec<SourceInfo>,
    by_chan: HashMap<String, Vec<Prog>>,
}

const CACHE_VERSION: u32 = 1;

/// Empreinte stable (FNV-1a) : on ne stocke jamais les adresses elles-mêmes (elles contiennent des identifiants).
pub fn signature(parts: &[&str], live_count: usize) -> u64 {
    let mut h: u64 = 0xcbf29ce484222325;
    let mut feed = |b: &[u8]| {
        for &x in b {
            h ^= x as u64;
            h = h.wrapping_mul(0x100000001b3);
        }
        h ^= 0xff;
        h = h.wrapping_mul(0x100000001b3);
    };
    for p in parts {
        feed(p.as_bytes());
    }
    feed(&live_count.to_le_bytes());
    h
}

impl EpgStore {
    /// Écrit le guide (JSON compressé) ; erreur ignorable : ce n'est qu'un cache.
    pub fn save_cache(&self, path: &std::path::Path, sig: u64) -> Result<(), String> {
        use std::io::Write;
        let c = Cached {
            v: CACHE_VERSION,
            sig,
            profile_id: self.profile_id.clone(),
            fetched_at: self.fetched_at,
            programmes: self.programmes,
            total_live: self.total_live,
            sources: self.sources.clone(),
            by_chan: self.by_chan.clone(),
        };
        let json = serde_json::to_vec(&c).map_err(|e| e.to_string())?;
        let tmp = path.with_extension("tmp");
        let f = std::fs::File::create(&tmp).map_err(|e| e.to_string())?;
        let mut z = flate2::write::GzEncoder::new(f, flate2::Compression::fast());
        z.write_all(&json).map_err(|e| e.to_string())?;
        z.finish().map_err(|e| e.to_string())?;
        std::fs::rename(&tmp, path).map_err(|e| e.to_string())
    }

    /// Relit la copie du disque ; `None` si elle manque, est illisible ou ne correspond plus (profil, réglages, catalogue).
    pub fn load_cache(path: &std::path::Path, profile_id: &str, sig: u64) -> Option<EpgStore> {
        let f = std::fs::File::open(path).ok()?;
        let c: Cached = serde_json::from_reader(std::io::BufReader::new(flate2::read::GzDecoder::new(f))).ok()?;
        if c.v != CACHE_VERSION || c.sig != sig || c.profile_id != profile_id {
            return None;
        }
        Some(EpgStore {
            profile_id: c.profile_id,
            fetched_at: c.fetched_at,
            by_chan: c.by_chan,
            programmes: c.programmes,
            sources: c.sources,
            total_live: c.total_live,
        })
    }
}

// ---------------------------------------------------------------- lecture XMLTV

#[derive(PartialEq, Clone, Copy)]
enum Tag {
    None,
    Title,
    Desc,
    Name,
}

fn truncate(s: &str, max: usize) -> String {
    let t = s.trim();
    if t.chars().count() <= max {
        t.to_string()
    } else {
        let mut o: String = t.chars().take(max).collect();
        o.push('…');
        o
    }
}

const COUNTRY_PREFIX: &[&str] = &[
    "fr", "be", "ch", "ca", "uk", "us", "de", "es", "it", "pt", "nl", "re", "ar", "tr", "ma", "dz", "tn", "sn", "ci", "cm", "pl", "ro", "ru", "gr",
    "vip", "vod", "tv",
];
const NOISE_WORDS: &[&str] = &[
    "hd", "fhd", "uhd", "sd", "4k", "8k", "hevc", "h265", "h264", "x264", "x265", "multi", "vf", "vo", "vostfr", "fr", "the", "la", "le", "les", "l", "de",
    "du", "des", "d",
];

/// Nom de chaîne comparable : minuscules, sans accents, sans préfixe de pays (« FR: »), sans mentions de qualité
/// (HD, 4K…), sans articles, sans espaces ni ponctuation. « FR: Réunion La 1ère HD » et « REUNION 1ERE » donnent la même clé.
pub fn norm_name(s: &str) -> String {
    let mut t = String::new();
    for c in s.chars() {
        for lc in c.to_lowercase() {
            match lc {
                'à' | 'â' | 'ä' | 'á' | 'ã' | 'å' => t.push('a'),
                'ç' => t.push('c'),
                'é' | 'è' | 'ê' | 'ë' => t.push('e'),
                'î' | 'ï' | 'í' | 'ì' => t.push('i'),
                'ô' | 'ö' | 'ó' | 'ò' | 'õ' => t.push('o'),
                'ù' | 'û' | 'ü' | 'ú' => t.push('u'),
                'ÿ' | 'ý' => t.push('y'),
                'ñ' => t.push('n'),
                'œ' => t.push_str("oe"),
                '+' => t.push_str(" plus "),
                x => t.push(x),
            }
        }
    }
    // retire (…) […] {…}
    let mut out = String::new();
    let mut close: Option<char> = None;
    for c in t.chars() {
        match close {
            Some(cl) => {
                if c == cl {
                    close = None;
                    out.push(' ');
                }
            }
            None => match c {
                '(' => close = Some(')'),
                '[' => close = Some(']'),
                '{' => close = Some('}'),
                _ => out.push(c),
            },
        }
    }
    let mut t = out;
    // « |FR| Titre » → dernier morceau non vide
    if t.contains('|') {
        if let Some(last) = t.split('|').map(|x| x.trim()).filter(|x| !x.is_empty()).last() {
            t = last.to_string();
        }
    }
    // préfixe de pays « fr: » / « fr - »
    for sep in [":", " - "] {
        if let Some((pre, rest)) = t.split_once(sep) {
            let p = pre.trim();
            if (2..=4).contains(&p.chars().count()) && COUNTRY_PREFIX.contains(&p) && !rest.trim().is_empty() {
                t = rest.to_string();
                break;
            }
        }
    }
    t.split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty() && !NOISE_WORDS.contains(w))
        .collect::<Vec<_>>()
        .concat()
}

/// Lit un fichier XMLTV.
/// - `needed` : clé de chaîne du catalogue (minuscules) → secondes de passé à garder (rattrapage).
/// - `by_name` : nom normalisé (`norm_name`) → clés du catalogue ; sert aux chaînes dont l'identifiant XMLTV ne correspond pas :
///   elles sont rapprochées par leur nom (`display-name`). Une clé déjà présente telle quelle dans le fichier n'est jamais rapprochée par nom.
pub fn parse(bytes: &[u8], needed: &HashMap<String, i64>, by_name: &HashMap<String, Vec<String>>, now: i64, future_secs: i64) -> EpgStore {
    let mut store = EpgStore { fetched_at: now, ..Default::default() };
    let mut reader = Reader::from_reader(bytes);
    reader.config_mut().trim_text(true);
    let mut buf = Vec::new();

    // chaînes déclarées dans le fichier (ordre conservé) : identifiant + noms
    let mut chans: Vec<(String, Vec<String>)> = Vec::new();
    let mut seen: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut chan_cur: Option<usize> = None;
    // identifiant XMLTV → index dans `targets` (clés du catalogue qui reçoivent ses programmes)
    let mut idx: HashMap<String, usize> = HashMap::new();
    let mut targets: Vec<Vec<String>> = Vec::new();
    let mut resolved = false;

    let mut cur: Option<(usize, i64, i64)> = None; // cibles, début, fin
    let mut tag = Tag::None;
    let mut title = String::new();
    let mut desc = String::new();
    let mut dname = String::new();

    loop {
        match reader.read_event_into(&mut buf) {
            Ok(Event::Eof) => break,
            Ok(Event::Empty(e)) if e.name().as_ref() == b"channel" => {
                for a in e.attributes().flatten() {
                    if a.key.as_ref() == b"id" {
                        let id = a.unescape_value().map(|c| c.into_owned()).unwrap_or_default().to_lowercase();
                        if seen.insert(id.clone()) {
                            chans.push((id, Vec::new()));
                        }
                    }
                }
            }
            Ok(Event::Start(e)) => match e.name().as_ref() {
                b"channel" => {
                    chan_cur = None;
                    for a in e.attributes().flatten() {
                        if a.key.as_ref() == b"id" {
                            let id = a.unescape_value().map(|c| c.into_owned()).unwrap_or_default().to_lowercase();
                            if seen.insert(id.clone()) {
                                chans.push((id, Vec::new()));
                                chan_cur = Some(chans.len() - 1);
                            }
                        }
                    }
                }
                b"display-name" if chan_cur.is_some() => {
                    dname.clear();
                    tag = Tag::Name;
                }
                b"programme" => {
                    if !resolved {
                        resolved = true;
                        resolve_targets(&chans, &seen, needed, by_name, &mut idx, &mut targets);
                    }
                    let (mut ch, mut st, mut en) = (String::new(), None, None);
                    for a in e.attributes().flatten() {
                        let v = a.unescape_value().map(|c| c.into_owned()).unwrap_or_default();
                        match a.key.as_ref() {
                            b"channel" => ch = v.to_lowercase(),
                            b"start" => st = parse_xmltv_time(&v),
                            b"stop" => en = parse_xmltv_time(&v),
                            _ => {}
                        }
                    }
                    cur = None;
                    if let (Some(s), Some(e2), Some(&ti)) = (st, en, idx.get(&ch)) {
                        let past = targets[ti].iter().filter_map(|k| needed.get(k)).max().copied().unwrap_or(0);
                        if e2 > now - past && s < now + future_secs && e2 > s {
                            cur = Some((ti, s, e2));
                        }
                    }
                    title.clear();
                    desc.clear();
                }
                b"title" if cur.is_some() && title.is_empty() => tag = Tag::Title,
                b"desc" if cur.is_some() && desc.is_empty() => tag = Tag::Desc,
                _ => tag = Tag::None,
            },
            Ok(Event::Text(t)) => {
                if tag != Tag::None {
                    let s = t.unescape().map(|c| c.into_owned()).unwrap_or_default();
                    match tag {
                        Tag::Title => title.push_str(&s),
                        Tag::Desc => desc.push_str(&s),
                        Tag::Name => dname.push_str(&s),
                        Tag::None => {}
                    }
                }
            }
            Ok(Event::CData(c)) => {
                if tag != Tag::None {
                    let s = String::from_utf8_lossy(&c.into_inner()).into_owned();
                    match tag {
                        Tag::Title => title.push_str(&s),
                        Tag::Desc => desc.push_str(&s),
                        Tag::Name => dname.push_str(&s),
                        Tag::None => {}
                    }
                }
            }
            Ok(Event::End(e)) => match e.name().as_ref() {
                b"display-name" => {
                    if let (Some(ci), true) = (chan_cur, tag == Tag::Name) {
                        let n = dname.trim();
                        if !n.is_empty() {
                            chans[ci].1.push(n.to_string());
                        }
                    }
                    tag = Tag::None;
                }
                b"channel" => chan_cur = None,
                b"title" | b"desc" => tag = Tag::None,
                b"programme" => {
                    if let Some((ti, s, e2)) = cur.take() {
                        let (t, d) = (truncate(&title, 140), truncate(&desc, 260));
                        for k in &targets[ti] {
                            let past = needed.get(k).copied().unwrap_or(0);
                            if e2 > now - past {
                                store.by_chan.entry(k.clone()).or_default().push(Prog { start: s, end: e2, title: t.clone(), desc: d.clone() });
                                store.programmes += 1;
                            }
                        }
                    }
                    tag = Tag::None;
                }
                _ => {}
            },
            Err(_) => break, // fichier tronqué : on garde ce qu'on a lu
            _ => {}
        }
        buf.clear();
    }
    for v in store.by_chan.values_mut() {
        v.sort_by_key(|p| p.start);
        v.dedup_by_key(|p| p.start);
    }
    store.programmes = store.by_chan.values().map(|v| v.len()).sum();
    store
}

/// Pour chaque chaîne du fichier : quelles clés du catalogue reçoivent ses programmes.
/// 1) l'identifiant identique à une clé du catalogue ; 2) sinon le nom (`display-name`) normalisé, pour les clés
/// absentes du fichier. Une clé n'est rapprochée par nom qu'avec la première chaîne du fichier qui lui correspond.
fn resolve_targets(
    chans: &[(String, Vec<String>)],
    seen: &std::collections::HashSet<String>,
    needed: &HashMap<String, i64>,
    by_name: &HashMap<String, Vec<String>>,
    idx: &mut HashMap<String, usize>,
    targets: &mut Vec<Vec<String>>,
) {
    let mut claimed: std::collections::HashSet<&str> = std::collections::HashSet::new();
    for (id, names) in chans {
        let mut list: Vec<String> = Vec::new();
        if needed.contains_key(id) {
            list.push(id.clone());
        }
        for n in names {
            let nn = norm_name(n);
            if nn.is_empty() {
                continue;
            }
            if let Some(keys) = by_name.get(&nn) {
                for k in keys {
                    if !seen.contains(k) && !claimed.contains(k.as_str()) && !list.contains(k) {
                        claimed.insert(k.as_str());
                        list.push(k.clone());
                    }
                }
            }
        }
        if !list.is_empty() {
            targets.push(list);
            idx.insert(id.clone(), targets.len() - 1);
        }
    }
    // programmes d'une chaîne jamais déclarée dans le fichier : rapprochement direct par identifiant seulement
    for k in needed.keys() {
        if !seen.contains(k) && !k.starts_with('~') && !idx.contains_key(k) {
            targets.push(vec![k.clone()]);
            idx.insert(k.clone(), targets.len() - 1);
        }
    }
}

/// Fusionne plusieurs sources, la première est prioritaire : les programmes des suivantes ne comblent que les trous
/// (un programme qui chevauche un programme déjà présent est ignoré : pas de doublon).
pub fn merge(stores: Vec<EpgStore>) -> EpgStore {
    let mut out = EpgStore::default();
    for s in stores {
        out.fetched_at = out.fetched_at.max(s.fetched_at);
        for (k, progs) in s.by_chan {
            match out.by_chan.get_mut(&k) {
                None => {
                    out.by_chan.insert(k, progs);
                }
                Some(base) => {
                    let mut add: Vec<Prog> = Vec::new();
                    for p in progs {
                        let clash = base.iter().chain(add.iter()).any(|q| p.start < q.end && q.start < p.end);
                        if !clash {
                            add.push(p);
                        }
                    }
                    if !add.is_empty() {
                        base.extend(add);
                        base.sort_by_key(|p| p.start);
                    }
                }
            }
        }
    }
    out.programmes = out.by_chan.values().map(|v| v.len()).sum();
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dates() {
        assert_eq!(parse_xmltv_time("20240101120000 +0100"), Some(1704106800));
        assert_eq!(parse_xmltv_time("20240101120000 +0000"), Some(1704110400));
        assert_eq!(parse_local_datetime("2024-01-01 12:00:00"), Some(1704110400));
        assert_eq!(fmt_timeshift(1704110400, 3600), "2024-01-01:13-00");
        assert_eq!(fmt_timeshift(1704110400, -18000), "2024-01-01:07-00");
    }

    #[test]
    fn xmltv() {
        let xml = r#"<?xml version="1.0"?><tv>
          <channel id="A.fr"><display-name>A</display-name></channel>
          <programme start="20240101120000 +0000" stop="20240101130000 +0000" channel="A.fr"><title lang="fr">Le Journal &amp; co</title><desc>Infos du jour</desc></programme>
          <programme start="20240101130000 +0000" stop="20240101140000 +0000" channel="B.fr"><title>Ignoré</title></programme>
        </tv>"#;
        let mut needed = HashMap::new();
        needed.insert("a.fr".to_string(), 86400 * 365 * 100);
        let s = parse(xml.as_bytes(), &needed, &HashMap::new(), 1704110400, 86400);
        let p = &s.by_chan["a.fr"][0];
        assert_eq!(p.title, "Le Journal & co");
        assert_eq!(p.desc, "Infos du jour");
        assert_eq!(p.end - p.start, 3600);
        assert_eq!(s.programmes, 1);
    }

    #[test]
    fn noms_normalises() {
        assert_eq!(norm_name("FR: Réunion La 1ère HD"), "reunion1ere");
        assert_eq!(norm_name("REUNION 1ERE"), "reunion1ere");
        assert_eq!(norm_name("|FR| TF1 FHD [MULTI]"), "tf1");
        assert_eq!(norm_name("TF1 HD"), norm_name("tf1"));
        assert_eq!(norm_name("Canal+ Sport"), "canalplussport");
        assert_eq!(norm_name("Canal Plus Sport"), "canalplussport");
        assert_eq!(norm_name("TV5 Monde"), "tv5monde");
        assert_ne!(norm_name("TF1"), norm_name("TF1 Séries Films"));
        assert_ne!(norm_name("TF1"), norm_name("TF1 +1"));
        assert_eq!(norm_name("France 2 - HD"), "france2");
        assert_eq!(norm_name("   "), "");
    }

    #[test]
    fn rapprochement_par_nom_et_par_id() {
        // le fichier connaît « REUNION1ERE.re » (nom « Réunion La 1ère ») et « TF1.re » ; le catalogue a un id fournisseur différent
        let xml = r#"<tv>
          <channel id="REUNION1ERE.re"><display-name>Réunion La 1ère</display-name></channel>
          <channel id="TF1.re"><display-name>TF1</display-name></channel>
          <channel id="Z.fr"><display-name>Zéro</display-name></channel>
          <programme start="20240101120000 +0000" stop="20240101130000 +0000" channel="REUNION1ERE.re"><title>Journal</title></programme>
          <programme start="20240101120000 +0000" stop="20240101130000 +0000" channel="TF1.re"><title>JT</title></programme>
          <programme start="20240101120000 +0000" stop="20240101130000 +0000" channel="Z.fr"><title>Zéro prog</title></programme>
        </tv>"#;
        let past = 86400 * 365 * 100;
        let mut needed = HashMap::new();
        needed.insert("~12".to_string(), past); // « FR: REUNION 1ERE HD » sans identifiant
        needed.insert("reunion1ere.fr".to_string(), past); // id fournisseur différent de celui du fichier
        needed.insert("z.fr".to_string(), past); // identifiant identique
        let mut by_name: HashMap<String, Vec<String>> = HashMap::new();
        by_name.entry(norm_name("FR: REUNION 1ERE HD")).or_default().push("~12".into());
        by_name.entry(norm_name("Réunion La 1ère")).or_default().push("reunion1ere.fr".into());
        by_name.entry(norm_name("Zéro")).or_default().push("z.fr".into());
        let s = parse(xml.as_bytes(), &needed, &by_name, 1704110400, 86400);
        // une chaîne du fichier alimente toutes les chaînes du catalogue de même nom (« TF1 HD » et « TF1 FHD »)
        assert_eq!(s.by_chan["~12"][0].title, "Journal");
        assert_eq!(s.by_chan["reunion1ere.fr"][0].title, "Journal");
        assert_eq!(s.by_chan["z.fr"][0].title, "Zéro prog");
        assert!(!s.by_chan.contains_key("tf1.re"), "chaîne absente du catalogue : ignorée");
        assert_eq!(s.programmes, 3);
    }

    #[test]
    fn fusion_priorite_et_trous() {
        let p = |a: i64, b: i64, t: &str| Prog { start: a, end: b, title: t.into(), desc: String::new() };
        let mut a = EpgStore::default();
        a.by_chan.insert("x".into(), vec![p(0, 100, "A1"), p(100, 200, "A2")]);
        let mut b = EpgStore::default();
        b.by_chan.insert("x".into(), vec![p(50, 150, "B-chevauche"), p(200, 300, "B-comble")]);
        b.by_chan.insert("y".into(), vec![p(0, 10, "Y")]);
        let m = merge(vec![a, b]);
        let titles: Vec<&str> = m.by_chan["x"].iter().map(|p| p.title.as_str()).collect();
        assert_eq!(titles, ["A1", "A2", "B-comble"]);
        assert_eq!(m.by_chan["y"].len(), 1);
        assert_eq!(m.programmes, 4);
    }

    /// Fournisseur (identifiants du catalogue) + guide maison (autres identifiants, mêmes noms) : fusion complète.
    #[test]
    fn deux_sources_fusionnees() {
        let provider = r#"<tv>
          <channel id="tf1.fr"><display-name>TF1</display-name></channel>
          <programme start="20240101120000 +0000" stop="20240101130000 +0000" channel="tf1.fr"><title>JT Fournisseur</title></programme>
        </tv>"#;
        let home = r#"<tv>
          <channel id="TF1.re"><display-name>TF1 HD</display-name></channel>
          <channel id="REUNION1ERE.re"><display-name>Réunion La 1ère</display-name></channel>
          <programme start="20240101120000 +0000" stop="20240101123000 +0000" channel="TF1.re"><title>Doublon ignoré</title></programme>
          <programme start="20240101130000 +0000" stop="20240101140000 +0000" channel="TF1.re"><title>Suite maison</title></programme>
          <programme start="20240101120000 +0000" stop="20240101130000 +0000" channel="REUNION1ERE.re"><title>Journal Réunion</title></programme>
        </tv>"#;
        let past = 86400 * 365 * 100;
        // catalogue : « TF1 » (id fournisseur tf1.fr) et « FR: REUNION 1ERE » sans identifiant
        let mut needed = HashMap::new();
        needed.insert("tf1.fr".to_string(), past);
        needed.insert("~9".to_string(), past);
        let mut by_name: HashMap<String, Vec<String>> = HashMap::new();
        by_name.entry(norm_name("TF1")).or_default().push("tf1.fr".into());
        by_name.entry(norm_name("FR: REUNION 1ERE")).or_default().push("~9".into());
        let now = 1704110400;
        let a = parse(provider.as_bytes(), &needed, &by_name, now, 86400);
        let b = parse(home.as_bytes(), &needed, &by_name, now, 86400);
        let m = merge(vec![a, b]);
        let tf1: Vec<&str> = m.by_chan["tf1.fr"].iter().map(|p| p.title.as_str()).collect();
        assert_eq!(tf1, ["JT Fournisseur", "Suite maison"], "le fournisseur prime, le guide maison comble la suite");
        assert_eq!(m.by_chan["~9"][0].title, "Journal Réunion", "chaîne sans identifiant retrouvée par son nom");
        assert_eq!(m.programmes, 3);
    }

    /// Vitesse sur un gros fichier : `cargo test gros_fichier -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn gros_fichier() {
        let mut xml = String::from("<tv>");
        for c in 0..3000 {
            xml.push_str(&format!("<channel id=\"c{c}.xx\"><display-name>Chaine {c} HD</display-name></channel>"));
        }
        for c in 0..3000 {
            for p in 0..60 {
                let h0 = p * 40 / 60;
                xml.push_str(&format!(
                    "<programme start=\"202401{:02}{:02}0000 +0000\" stop=\"202401{:02}{:02}0000 +0000\" channel=\"c{c}.xx\"><title>Programme {p}</title><desc>Description du programme numero {p} de la chaine {c}</desc></programme>",
                    1 + h0 / 24, h0 % 24, 1 + (h0 + 1) / 24, (h0 + 1) % 24
                ));
            }
        }
        xml.push_str("</tv>");
        let mut needed = HashMap::new();
        let mut by_name: HashMap<String, Vec<String>> = HashMap::new();
        for c in 0..3000 {
            needed.insert(format!("~{c}"), 86400 * 365 * 100); // aucun identifiant commun : tout passe par le nom
            by_name.entry(norm_name(&format!("FR: Chaine {c}"))).or_default().push(format!("~{c}"));
        }
        let t0 = std::time::Instant::now();
        let s = parse(xml.as_bytes(), &needed, &by_name, 1704110400, 86400 * 400);
        println!("{} Mo, {} chaînes, {} programmes en {:?}", xml.len() / 1_000_000, s.by_chan.len(), s.programmes, t0.elapsed());
        assert_eq!(s.by_chan.len(), 3000);
    }

    #[test]
    fn copie_disque_aller_retour() {
        let dir = std::env::temp_dir().join(format!("iptv-epg-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("epg_p1.gz");
        let mut s = EpgStore { profile_id: "p1".into(), fetched_at: 1234, programmes: 1, total_live: 7, ..Default::default() };
        s.by_chan.insert("tf1.fr".into(), vec![Prog { start: 10, end: 20, title: "Journal é".into(), desc: "d".into() }]);
        s.sources.push(SourceInfo { label: "Fournisseur".into(), ok: true, channels: 1, programmes: 1, error: String::new() });
        let sig = signature(&["http://a/xmltv.php?username=u&password=p"], 7);
        s.save_cache(&path, sig).unwrap();
        let r = EpgStore::load_cache(&path, "p1", sig).expect("relu");
        assert_eq!((r.fetched_at, r.programmes, r.total_live), (1234, 1, 7));
        assert_eq!(r.by_chan["tf1.fr"][0].title, "Journal é");
        assert_eq!(r.sources[0].label, "Fournisseur");
        // autre profil, autres adresses ou catalogue différent : la copie est refusée
        assert!(EpgStore::load_cache(&path, "p2", sig).is_none());
        assert!(EpgStore::load_cache(&path, "p1", signature(&["http://b/xmltv.php"], 7)).is_none());
        assert!(EpgStore::load_cache(&path, "p1", signature(&["http://a/xmltv.php?username=u&password=p"], 8)).is_none());
        // fichier abîmé : pas de plantage
        std::fs::write(&path, b"pas du gzip").unwrap();
        assert!(EpgStore::load_cache(&path, "p1", sig).is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
