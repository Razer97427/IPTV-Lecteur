use crate::models::{Category, Item};
use std::collections::HashMap;

pub struct M3u {
    pub live_cats: Vec<Category>,
    pub vod_cats: Vec<Category>,
    pub series_cats: Vec<Category>,
    pub live: Vec<Item>,
    pub vod: Vec<Item>,
    pub series: Vec<Item>,
    /// Un élément par épisode ; `series` ne garde qu'une entrée par série.
    pub episodes: Vec<Item>,
    /// Guide XMLTV annoncé dans l'en-tête `#EXTM3U url-tvg="…"`.
    pub epg_url: String,
}

/// Extrait la valeur de `key="..."` d'une ligne #EXTINF.
fn attr(line: &str, key: &str) -> String {
    let needle = format!("{key}=\"");
    if let Some(i) = line.find(&needle) {
        let rest = &line[i + needle.len()..];
        if let Some(j) = rest.find('"') {
            return rest[..j].trim().to_string();
        }
    }
    String::new()
}

fn ext_of(url: &str) -> String {
    let path = url.split(['?', '#']).next().unwrap_or(url);
    path.rsplit('.')
        .next()
        .filter(|e| e.len() <= 5 && !e.contains('/'))
        .unwrap_or("")
        .to_lowercase()
}

/// Adresse du guide dans l'en-tête (`url-tvg`, `x-tvg-url` ou `tvg-url`). Plusieurs adresses séparées par des virgules : on prend la première.
fn header_epg(line: &str) -> String {
    for key in ["url-tvg", "x-tvg-url", "tvg-url"] {
        let v = attr(line, key);
        if let Some(first) = v.split(',').map(|s| s.trim()).find(|s| s.starts_with("http")) {
            return first.to_string();
        }
    }
    String::new()
}

fn is_sep(c: char) -> bool {
    c.is_whitespace() || matches!(c, '-' | '_' | ':' | '.' | '|' | '–' | '—' | ',')
}

/// Découpe « Absentia S01 E03 - Titre » en (série, saison, épisode, titre de l'épisode).
/// Reconnaît S01E03 / S1 E3 / S01.E03, 1x03 et « Saison 1 Épisode 3 ». Sans numéro : (nom complet, 1, 0, "").
pub fn parse_episode(name: &str) -> (String, u32, u32, String) {
    let ch: Vec<char> = name.chars().collect();
    let low: Vec<char> = name.to_lowercase().chars().collect();
    let n = ch.len().min(low.len());
    let digits = |from: usize, max: usize| -> (u32, usize) {
        let mut i = from;
        let mut v = 0u32;
        while i < n && i - from < max && low[i].is_ascii_digit() {
            v = v * 10 + low[i].to_digit(10).unwrap();
            i += 1;
        }
        (v, i)
    };
    let skip = |mut i: usize| {
        while i < n && is_sep(low[i]) {
            i += 1;
        }
        i
    };
    let word_at = |i: usize, w: &str| -> Option<usize> {
        let wc: Vec<char> = w.chars().collect();
        if i + wc.len() <= n && low[i..i + wc.len()] == wc[..] { Some(i + wc.len()) } else { None }
    };
    for i in 0..n {
        let boundary = i == 0 || !low[i - 1].is_alphanumeric();
        if !boundary {
            continue;
        }
        let mut found: Option<(u32, u32, usize)> = None; // saison, épisode, fin
        // S01E03 / S1 E3
        if low[i] == 's' {
            let (s, j) = digits(i + 1, 3);
            if j > i + 1 {
                let k = skip(j);
                if k < n && low[k] == 'e' {
                    let (e, m) = digits(k + 1, 4);
                    if m > k + 1 && (m >= n || !low[m].is_alphanumeric()) {
                        found = Some((s, e, m));
                    }
                }
            }
        }
        // 1x03
        if found.is_none() && low[i].is_ascii_digit() {
            let (s, j) = digits(i, 2);
            if j < n && low[j] == 'x' {
                let (e, m) = digits(j + 1, 4);
                if m > j + 1 && (m >= n || !low[m].is_alphanumeric()) {
                    found = Some((s, e, m));
                }
            }
        }
        // Saison 1 Épisode 3 (et variantes anglaises)
        if found.is_none() {
            for w in ["saison", "season"] {
                if let Some(j) = word_at(i, w) {
                    let k = skip(j);
                    let (s, m) = digits(k, 3);
                    if m > k {
                        let p = skip(m);
                        for ew in ["episode", "épisode", "ep", "e"] {
                            if let Some(q) = word_at(p, ew) {
                                let r = skip(q);
                                let (e, t) = digits(r, 4);
                                if t > r {
                                    found = Some((s, e, t));
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }
        if let Some((s, e, end)) = found {
            let trim = |v: &[char]| v.iter().collect::<String>().trim_matches(|c: char| is_sep(c)).to_string();
            let raw_show = trim(&ch[..i]);
            let (clean, _) = crate::tmdb::clean_title(&raw_show);
            let show = if clean.is_empty() { raw_show } else { clean };
            if show.is_empty() {
                continue;
            }
            return (show, s.max(1), e, trim(&ch[end..]));
        }
    }
    (name.trim().to_string(), 1, 0, String::new())
}

pub fn parse(text: &str) -> M3u {
    let mut out = M3u {
        live_cats: vec![],
        vod_cats: vec![],
        series_cats: vec![],
        live: vec![],
        vod: vec![],
        series: vec![],
        episodes: vec![],
        epg_url: String::new(),
    };
    let mut cat_seen: [HashMap<String, ()>; 3] = [HashMap::new(), HashMap::new(), HashMap::new()];
    // (catégorie, titre de la série en minuscules) → position dans `out.series`
    let mut shows: HashMap<(String, String), usize> = HashMap::new();

    let mut name = String::new();
    let mut logo = String::new();
    let mut group = String::new();
    let mut tvg = String::new();
    let mut pending = false;

    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() {
            continue;
        }
        if line.starts_with("#EXTM3U") {
            out.epg_url = header_epg(line);
        } else if let Some(rest) = line.strip_prefix("#EXTINF") {
            logo = attr(rest, "tvg-logo");
            group = attr(rest, "group-title");
            tvg = attr(rest, "tvg-id");
            name = rest.rsplit_once(',').map(|x| x.1.trim().to_string()).unwrap_or_default();
            if name.is_empty() {
                name = attr(rest, "tvg-name");
            }
            pending = true;
        } else if let Some(g) = line.strip_prefix("#EXTGRP:") {
            if group.is_empty() {
                group = g.trim().to_string();
            }
        } else if line.starts_with('#') {
            continue;
        } else if pending {
            pending = false;
            let url = line.to_string();
            let lower = url.to_lowercase();
            let (idx, kind) = if lower.contains("/movie/") {
                (1, "vod")
            } else if lower.contains("/series/") {
                (2, "series")
            } else {
                (0, "live")
            };
            let group_name = if group.is_empty() { "Sans catégorie".to_string() } else { group.clone() };
            if cat_seen[idx].insert(group_name.clone(), ()).is_none() {
                let c = Category { id: group_name.clone(), name: group_name.clone(), count: 0 };
                match idx {
                    0 => out.live_cats.push(c),
                    1 => out.vod_cats.push(c),
                    _ => out.series_cats.push(c),
                }
            }
            if idx == 2 {
                // série : on regroupe les épisodes sous une seule entrée
                let raw_name = std::mem::take(&mut name);
                let ep_logo = std::mem::take(&mut logo);
                let (show, season, episode, ep_title) = parse_episode(&raw_name);
                let key = (group_name.clone(), show.to_lowercase());
                let pos = match shows.get(&key) {
                    Some(&p) => p,
                    None => {
                        let p = out.series.len();
                        out.series.push(Item {
                            id: p.to_string(),
                            kind: "series".into(),
                            name: show.clone(),
                            logo: ep_logo.clone(),
                            cat: group_name.clone(),
                            num: p as i64,
                            ..Default::default()
                        });
                        shows.insert(key, p);
                        p
                    }
                };
                if out.series[pos].logo.is_empty() {
                    out.series[pos].logo = ep_logo.clone();
                }
                let n = out.episodes.len();
                out.episodes.push(Item {
                    id: format!("e{n}"),
                    kind: "episode".into(),
                    name: if ep_title.is_empty() { raw_name } else { ep_title },
                    logo: ep_logo,
                    cat: group_name,
                    ext: ext_of(&url),
                    url,
                    parent: pos.to_string(),
                    season,
                    episode,
                    num: n as i64,
                    ..Default::default()
                });
                tvg.clear();
                group.clear();
                continue;
            }
            let list = match idx {
                0 => &mut out.live,
                1 => &mut out.vod,
                _ => &mut out.series,
            };
            let n = list.len();
            list.push(Item {
                id: n.to_string(),
                kind: kind.into(),
                name: std::mem::take(&mut name),
                logo: std::mem::take(&mut logo),
                cat: group_name,
                ext: ext_of(&url),
                url,
                epg: std::mem::take(&mut tvg),
                num: n as i64,
                ..Default::default()
            });
            group.clear();
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_basic_playlist() {
        let t = "#EXTM3U\n#EXTINF:-1 tvg-id=\"a.fr\" tvg-logo=\"http://x/l.png\" group-title=\"News\",Chaîne A\nhttp://h/live/1.m3u8\n#EXTINF:-1 group-title=\"Films\",Film B\nhttp://h/movie/u/p/2.mkv\n";
        let m = parse(t);
        assert_eq!(m.live.len(), 1);
        assert_eq!(m.live[0].name, "Chaîne A");
        assert_eq!(m.live[0].logo, "http://x/l.png");
        assert_eq!(m.live[0].cat, "News");
        assert_eq!(m.vod.len(), 1);
        assert_eq!(m.vod[0].ext, "mkv");
        assert_eq!(m.epg_url, "");
    }

    #[test]
    fn episodes_regroupes_par_serie() {
        let t = "#EXTM3U\n\
#EXTINF:-1 tvg-logo=\"http://x/a.png\" group-title=\"Séries\",Absentia S01 E01\nhttp://h/series/u/p/1.mkv\n\
#EXTINF:-1 group-title=\"Séries\",Absentia S01 E02\nhttp://h/series/u/p/2.mkv\n\
#EXTINF:-1 group-title=\"Séries\",Absentia S02E01 - Retour\nhttp://h/series/u/p/3.mkv\n\
#EXTINF:-1 group-title=\"Séries\",Autre Série S01E01\nhttp://h/series/u/p/4.mkv\n";
        let m = parse(t);
        assert_eq!(m.series.len(), 2, "une entrée par série");
        assert_eq!(m.series[0].name, "Absentia");
        assert_eq!(m.series[0].logo, "http://x/a.png");
        assert_eq!(m.episodes.len(), 4);
        assert!(m.episodes.iter().filter(|e| e.parent == m.series[0].id).count() == 3);
        let e3 = &m.episodes[2];
        assert_eq!((e3.season, e3.episode, e3.name.as_str()), (2, 1, "Retour"));
    }

    #[test]
    fn noms_d_episodes() {
        assert_eq!(parse_episode("Absentia S01 E03"), ("Absentia".into(), 1, 3, "".into()));
        assert_eq!(parse_episode("FR - Absentia (2017) S1E10 - Le titre"), ("Absentia".into(), 1, 10, "Le titre".into()));
        assert_eq!(parse_episode("The Wire 3x07"), ("The Wire".into(), 3, 7, "".into()));
        assert_eq!(parse_episode("Dark - Saison 2 Épisode 5"), ("Dark".into(), 2, 5, "".into()));
        assert_eq!(parse_episode("|FR| Lupin S03.E02"), ("Lupin".into(), 3, 2, "".into()));
        // pas de numéro : une série d'un seul épisode portant son nom
        assert_eq!(parse_episode("Documentaire unique"), ("Documentaire unique".into(), 1, 0, "".into()));
        // « Es3 » ou « Season » dans un mot ne doivent pas déclencher
        assert_eq!(parse_episode("Assassin S02E04").0, "Assassin");
    }

    #[test]
    fn guide_dans_l_entete() {
        let m = parse("#EXTM3U url-tvg=\"http://g.example/epg.xml.gz, http://autre/x.xml\" x-tvg-url=\"http://ignore\"\n#EXTINF:-1,A\nhttp://h/1.m3u8\n");
        assert_eq!(m.epg_url, "http://g.example/epg.xml.gz");
        let m = parse("#EXTM3U x-tvg-url=\"https://g.example/e.xml\"\n#EXTINF:-1,A\nhttp://h/1.m3u8\n");
        assert_eq!(m.epg_url, "https://g.example/e.xml");
        assert_eq!(parse("#EXTM3U\n#EXTINF:-1,A\nhttp://h/1\n").epg_url, "");
    }
}
