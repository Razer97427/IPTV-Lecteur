//! Guide des programmes : téléchargement et lecture d'un fichier XMLTV, calculs de dates (sans dépendance chrono).

use quick_xml::{events::Event, Reader};
use serde::Serialize;
use std::{collections::HashMap, io::Read, time::Duration};

#[derive(Serialize, Clone, Debug, Default)]
pub struct Prog {
    pub start: i64,
    pub end: i64,
    pub title: String,
    pub desc: String,
}

#[derive(Default)]
pub struct EpgStore {
    pub profile_id: String,
    pub fetched_at: i64,
    /// clé = identifiant de chaîne XMLTV en minuscules
    pub by_chan: HashMap<String, Vec<Prog>>,
    pub programmes: usize,
}

#[derive(Serialize, Default, Clone)]
pub struct EpgStatus {
    pub loaded: bool,
    pub fetched_at: i64,
    pub channels: usize,
    pub programmes: usize,
}

impl EpgStore {
    pub fn status(&self) -> EpgStatus {
        EpgStatus { loaded: true, fetched_at: self.fetched_at, channels: self.by_chan.len(), programmes: self.programmes }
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

// ---------------------------------------------------------------- lecture XMLTV

#[derive(PartialEq, Clone, Copy)]
enum Tag {
    None,
    Title,
    Desc,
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

/// `needed` : identifiant de chaîne (minuscules) → combien de secondes de passé garder (rattrapage).
pub fn parse(bytes: &[u8], needed: &HashMap<String, i64>, now: i64, future_secs: i64) -> EpgStore {
    let mut store = EpgStore { fetched_at: now, ..Default::default() };
    let mut reader = Reader::from_reader(bytes);
    reader.config_mut().trim_text(true);
    let mut buf = Vec::new();

    let mut cur: Option<(String, i64, i64)> = None; // chaîne, début, fin
    let mut tag = Tag::None;
    let mut title = String::new();
    let mut desc = String::new();

    loop {
        match reader.read_event_into(&mut buf) {
            Ok(Event::Eof) => break,
            Ok(Event::Start(e)) => match e.name().as_ref() {
                b"programme" => {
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
                    if let (Some(s), Some(e2)) = (st, en) {
                        if let Some(past) = needed.get(&ch) {
                            if e2 > now - past && s < now + future_secs && e2 > s {
                                cur = Some((ch, s, e2));
                            }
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
                    if tag == Tag::Title {
                        title.push_str(&s);
                    } else {
                        desc.push_str(&s);
                    }
                }
            }
            Ok(Event::CData(c)) => {
                if tag != Tag::None {
                    let s = String::from_utf8_lossy(&c.into_inner()).into_owned();
                    if tag == Tag::Title {
                        title.push_str(&s);
                    } else {
                        desc.push_str(&s);
                    }
                }
            }
            Ok(Event::End(e)) => match e.name().as_ref() {
                b"title" | b"desc" => tag = Tag::None,
                b"programme" => {
                    if let Some((ch, s, e2)) = cur.take() {
                        store.by_chan.entry(ch).or_default().push(Prog {
                            start: s,
                            end: e2,
                            title: truncate(&title, 140),
                            desc: truncate(&desc, 260),
                        });
                        store.programmes += 1;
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
    store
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
        let s = parse(xml.as_bytes(), &needed, 1704110400, 86400);
        let p = &s.by_chan["a.fr"][0];
        assert_eq!(p.title, "Le Journal & co");
        assert_eq!(p.desc, "Infos du jour");
        assert_eq!(p.end - p.start, 3600);
        assert_eq!(s.programmes, 1);
    }
}
