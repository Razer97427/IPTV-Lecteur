//! Infos techniques d'un film ou d'un épisode, affichées avant la lecture.
//!
//! - `from_ffprobe` : ce que les panels Xtream renvoient déjà (`info.video`, `info.audio`, `info.bitrate`, issus de ffprobe).
//! - `find_encoder` : la « signature » laissée par x264 / x265 au début de la vidéo (réglages d'encodage, comme
//!   la ligne « Encoding settings » de MediaInfo). Elle se lit dans les premiers octets du fichier.
use serde::Serialize;
use serde_json::Value;

#[derive(Serialize, Clone, Debug, Default, PartialEq)]
pub struct MediaTech {
    pub width: u32,
    pub height: u32,
    /// Nom ffprobe : h264, hevc, av1, mpeg4…
    pub vcodec: String,
    pub vprofile: String,
    pub fps: f64,
    pub bit_depth: u8,
    /// "HDR10", "HLG" ou vide.
    pub hdr: String,
    /// Débit de la piste vidéo en kb/s (0 = inconnu).
    pub vbitrate: u32,
    /// Débit total du fichier en kb/s (0 = inconnu).
    pub bitrate: u32,
    pub acodec: String,
    pub aprofile: String,
    pub channels: u32,
    pub layout: String,
    pub abitrate: u32,
    pub lang: String,
}

fn num(v: &Value, k: &str) -> Option<f64> {
    match v.get(k)? {
        Value::Number(n) => n.as_f64(),
        Value::String(s) => s.trim().parse().ok(),
        _ => None,
    }
}

fn text(v: &Value, k: &str) -> String {
    match v.get(k) {
        Some(Value::String(s)) => s.trim().to_string(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

/// Débit en kb/s : `bit_rate` (en b/s) ou les étiquettes Matroska `BPS` / `BPS-eng`.
fn stream_kbps(s: &Value) -> u32 {
    let tags = s.get("tags").cloned().unwrap_or_default();
    let bps = num(s, "bit_rate").or_else(|| num(&tags, "BPS")).or_else(|| num(&tags, "BPS-eng")).unwrap_or(0.0);
    (bps / 1000.0).round() as u32
}

/// "24000/1001" → 23.976
fn rate(s: &str) -> f64 {
    let mut it = s.split('/');
    let a: f64 = it.next().and_then(|x| x.trim().parse().ok()).unwrap_or(0.0);
    let b: f64 = it.next().and_then(|x| x.trim().parse().ok()).unwrap_or(1.0);
    if b > 0.0 && a > 0.0 { (a / b * 1000.0).round() / 1000.0 } else { 0.0 }
}

/// Un panel renvoie un objet, parfois un tableau d'objets, et `[]` quand rien n'a été analysé.
fn stream(info: &Value, k: &str) -> Option<Value> {
    match info.get(k)? {
        Value::Object(_) => Some(info[k].clone()),
        Value::Array(a) => a.iter().find(|x| x.is_object()).cloned(),
        _ => None,
    }
}

pub fn from_ffprobe(info: &Value) -> Option<MediaTech> {
    let video = stream(info, "video");
    let audio = stream(info, "audio");
    let total = num(info, "bitrate").unwrap_or(0.0).round() as u32; // déjà en kb/s
    if video.is_none() && audio.is_none() && total == 0 {
        return None;
    }
    let mut t = MediaTech { bitrate: total, ..Default::default() };
    if let Some(v) = video {
        t.width = num(&v, "width").unwrap_or(0.0) as u32;
        t.height = num(&v, "height").unwrap_or(0.0) as u32;
        t.vcodec = text(&v, "codec_name").to_lowercase();
        t.vprofile = text(&v, "profile");
        t.fps = rate(&text(&v, "avg_frame_rate"));
        if t.fps == 0.0 {
            t.fps = rate(&text(&v, "r_frame_rate"));
        }
        let pix = text(&v, "pix_fmt");
        t.bit_depth = match num(&v, "bits_per_raw_sample") {
            Some(b) if b > 0.0 => b as u8,
            _ if pix.contains("10") => 10,
            _ if pix.contains("12") => 12,
            _ if !pix.is_empty() => 8,
            _ => 0,
        };
        t.hdr = match text(&v, "color_transfer").as_str() {
            "smpte2084" => "HDR10".into(),
            "arib-std-b67" => "HLG".into(),
            _ => String::new(),
        };
        t.vbitrate = stream_kbps(&v);
    }
    if let Some(a) = audio {
        t.acodec = text(&a, "codec_name").to_lowercase();
        t.aprofile = text(&a, "profile");
        t.channels = num(&a, "channels").unwrap_or(0.0) as u32;
        t.layout = text(&a, "channel_layout");
        t.abitrate = stream_kbps(&a);
        let tags = a.get("tags").cloned().unwrap_or_default();
        let lang = text(&tags, "language").to_lowercase();
        t.lang = if lang == "und" { String::new() } else { lang };
    }
    Some(t)
}

// ------------------------------------------------------------------ signature de l'encodeur

#[derive(Serialize, Clone, Debug, Default, PartialEq)]
pub struct EncoderInfo {
    /// Signature trouvée ?
    pub found: bool,
    /// "x264" ou "x265".
    pub encoder: String,
    /// Ex. "core 164 r3095 baee400" ou "3.5+1".
    pub version: String,
    /// Réglages `clé=valeur`, dans l'ordre du fichier.
    pub options: Vec<(String, String)>,
    /// Octets lus pour trouver (ou ne pas trouver) la signature.
    pub bytes_read: u64,
}

const MARKERS: [&[u8]; 2] = [b"x264 - core", b"x265 (build"];

fn find(hay: &[u8], needle: &[u8]) -> Option<usize> {
    hay.windows(needle.len()).position(|w| w == needle)
}

/// Lit la chaîne ASCII à partir de `start`, jusqu'au premier octet non imprimable.
fn ascii_from(buf: &[u8], start: usize) -> String {
    let end = buf[start..].iter().position(|&b| !(0x20..0x7f).contains(&b)).map(|n| start + n).unwrap_or(buf.len());
    String::from_utf8_lossy(&buf[start..end]).into_owned()
}

fn parse_signature(s: &str) -> EncoderInfo {
    let encoder = if s.starts_with("x265") { "x265" } else { "x264" };
    let version = if encoder == "x264" {
        s.trim_start_matches("x264 - ").split(" - ").next().unwrap_or("").to_string()
    } else {
        // "x265 (build 199) - 3.5+1:[Linux][GCC 11.2.0][64 bit] 8bit+10bit - H.265/HEVC codec - …"
        s.split(" - ").nth(1).and_then(|v| v.split(':').next()).unwrap_or("").to_string()
    };
    let options = s
        .split_once("options: ")
        .map(|(_, o)| {
            o.split_whitespace()
                .filter_map(|kv| kv.split_once('='))
                .map(|(k, v)| (k.to_string(), v.to_string()))
                .collect()
        })
        .unwrap_or_default();
    EncoderInfo { found: true, encoder: encoder.into(), version, options, bytes_read: 0 }
}

/// Dans un flux MPEG-TS, la signature est coupée tous les 184 octets par les en-têtes des paquets :
/// on recolle les charges utiles de chaque piste avant de chercher.
fn ts_payloads(buf: &[u8]) -> Vec<Vec<u8>> {
    let start = (0..188.min(buf.len())).find(|&i| buf.get(i) == Some(&0x47) && buf.get(i + 188) == Some(&0x47) && buf.get(i + 376) == Some(&0x47));
    let Some(mut i) = start else { return vec![] };
    let mut by_pid: std::collections::HashMap<u16, Vec<u8>> = std::collections::HashMap::new();
    while i + 188 <= buf.len() && buf[i] == 0x47 {
        let p = &buf[i..i + 188];
        let pid = (((p[1] & 0x1f) as u16) << 8) | p[2] as u16;
        let afc = (p[3] >> 4) & 0x3;
        let mut off = 4usize;
        if afc == 2 || afc == 3 {
            off += 1 + p[4] as usize;
        }
        if (afc == 1 || afc == 3) && off < 188 {
            by_pid.entry(pid).or_default().extend_from_slice(&p[off..]);
        }
        i += 188;
    }
    by_pid.into_values().collect()
}

/// Cherche la signature x264 / x265 dans le début d'un fichier (MKV, MP4, TS…).
pub fn find_encoder(buf: &[u8]) -> Option<EncoderInfo> {
    let search = |b: &[u8]| MARKERS.iter().find_map(|m| find(b, m)).map(|at| parse_signature(&ascii_from(b, at)));
    // flux TS : on cherche d'abord dans les charges utiles recollées, sinon la signature serait tronquée
    let ts = ts_payloads(buf);
    if !ts.is_empty() {
        if let Some(e) = ts.iter().find_map(|b| search(b)) {
            return Some(e);
        }
    }
    search(buf)
}

#[cfg(test)]
mod tests {
    use super::*;

    const X264: &str = "x264 - core 164 r3095 baee400 - H.264/MPEG-4 AVC codec - Copyleft 2003-2022 - http://www.videolan.org/x264.html - options: cabac=1 ref=3 deblock=1:0:0 analyse=0x3:0x113 me=hex subme=7 psy=1 rc_lookahead=40 rc=crf crf=20.0";

    #[test]
    fn infos_ffprobe() {
        let info = serde_json::json!({
            "bitrate": 4512,
            "video": {"codec_name": "h264", "profile": "High", "width": 1920, "height": 1080, "avg_frame_rate": "24000/1001",
                      "pix_fmt": "yuv420p", "tags": {"BPS-eng": "3870000"}},
            "audio": {"codec_name": "eac3", "channels": 6, "channel_layout": "5.1(side)", "bit_rate": "640000", "tags": {"language": "fre"}}
        });
        let t = from_ffprobe(&info).unwrap();
        assert_eq!((t.width, t.height, t.vcodec.as_str(), t.bit_depth), (1920, 1080, "h264", 8));
        assert_eq!((t.fps, t.vbitrate, t.bitrate), (23.976, 3870, 4512));
        assert_eq!((t.acodec.as_str(), t.channels, t.abitrate, t.lang.as_str()), ("eac3", 6, 640, "fre"));
    }

    #[test]
    fn infos_absentes_ou_partielles() {
        assert_eq!(from_ffprobe(&serde_json::json!({"video": [], "audio": [], "bitrate": "0"})), None);
        assert_eq!(from_ffprobe(&serde_json::json!({})), None);
        // tableau d'objets, HDR 10 bits, langue « und » ignorée
        let t = from_ffprobe(&serde_json::json!({
            "video": [{"codec_name": "HEVC", "width": "3840", "height": "1600", "pix_fmt": "yuv420p10le", "color_transfer": "smpte2084"}],
            "audio": {"codec_name": "aac", "channels": 2, "tags": {"language": "und"}}
        }))
        .unwrap();
        assert_eq!((t.vcodec.as_str(), t.height, t.bit_depth, t.hdr.as_str(), t.lang.as_str()), ("hevc", 1600, 10, "HDR10", ""));
    }

    #[test]
    fn signature_x264_et_x265() {
        let mut buf = vec![0u8, 0, 1, 6, 5];
        buf.extend_from_slice(X264.as_bytes());
        buf.extend_from_slice(&[0, 0x80, 0xff]);
        let e = find_encoder(&buf).unwrap();
        assert_eq!((e.encoder.as_str(), e.version.as_str()), ("x264", "core 164 r3095 baee400"));
        let get = |k: &str| e.options.iter().find(|(a, _)| a == k).map(|(_, v)| v.as_str());
        assert_eq!((get("subme"), get("ref"), get("rc_lookahead"), get("crf")), (Some("7"), Some("3"), Some("40"), Some("20.0")));

        let x265 = b"..x265 (build 199) - 3.5+1:[Linux][GCC 11.2.0][64 bit] 8bit+10bit - H.265/HEVC codec - options: ctu=64 subme=3 ref=4\0";
        let e = find_encoder(x265).unwrap();
        assert_eq!((e.encoder.as_str(), e.version.as_str(), e.options.len()), ("x265", "3.5+1", 3));
        assert_eq!(find_encoder(b"rien du tout ici"), None);
    }

    /// Signature découpée dans des paquets MPEG-TS de 188 octets.
    #[test]
    fn signature_dans_un_flux_ts() {
        let data = X264.as_bytes();
        let mut ts = Vec::new();
        for (n, chunk) in data.chunks(184).enumerate() {
            // paquet audio intercalé pour gêner la recherche
            ts.extend_from_slice(&[0x47, 0x01, 0x01, 0x10]);
            ts.extend(std::iter::repeat(0xAA).take(184));
            let mut p = vec![0x47, 0x01, 0x00, 0x10 | (n as u8 & 0x0f)];
            p.extend_from_slice(chunk);
            p.resize(188, 0xff);
            ts.extend_from_slice(&p);
        }
        // lue telle quelle, la signature est coupée par l'en-tête du paquet suivant
        let brut = parse_signature(&ascii_from(&ts, find(&ts, b"x264 - core").unwrap()));
        assert!(!brut.options.iter().any(|(k, _)| k == "rc_lookahead"), "le test doit vraiment couper la chaîne");
        let e = find_encoder(&ts).unwrap();
        assert!(e.options.iter().any(|(k, v)| k == "rc_lookahead" && v == "40"));
    }
}
