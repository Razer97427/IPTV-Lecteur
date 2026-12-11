use crate::models::{Category, Item};
use std::collections::HashMap;

pub struct M3u {
    pub live_cats: Vec<Category>,
    pub vod_cats: Vec<Category>,
    pub series_cats: Vec<Category>,
    pub live: Vec<Item>,
    pub vod: Vec<Item>,
    pub series: Vec<Item>,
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

pub fn parse(text: &str) -> M3u {
    let mut out = M3u {
        live_cats: vec![],
        vod_cats: vec![],
        series_cats: vec![],
        live: vec![],
        vod: vec![],
        series: vec![],
        epg_url: String::new(),
    };
    let mut cat_seen: [HashMap<String, ()>; 3] = [HashMap::new(), HashMap::new(), HashMap::new()];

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
    fn guide_dans_l_entete() {
        let m = parse("#EXTM3U url-tvg=\"http://g.example/epg.xml.gz, http://autre/x.xml\" x-tvg-url=\"http://ignore\"\n#EXTINF:-1,A\nhttp://h/1.m3u8\n");
        assert_eq!(m.epg_url, "http://g.example/epg.xml.gz");
        let m = parse("#EXTM3U x-tvg-url=\"https://g.example/e.xml\"\n#EXTINF:-1,A\nhttp://h/1.m3u8\n");
        assert_eq!(m.epg_url, "https://g.example/e.xml");
        assert_eq!(parse("#EXTM3U\n#EXTINF:-1,A\nhttp://h/1\n").epg_url, "");
    }
}
