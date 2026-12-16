//! Recherche de mise à jour : compare la version installée à la dernière release publiée sur GitHub.
//! Rien n'est envoyé à part la requête (sans identifiant ni donnée de l'utilisateur) ; l'installation reste manuelle.

use serde::Serialize;
use std::time::Duration;

const LATEST: &str = "https://api.github.com/repos/Razer97427/IPTV-Lecteur/releases/latest";

#[derive(Serialize, Clone, Debug, Default, PartialEq)]
pub struct UpdateInfo {
    pub current: String,
    pub latest: String,
    pub available: bool,
    /// Notes de la release (Markdown simple).
    pub notes: String,
    /// Page de la release.
    pub page_url: String,
    /// Fichier à télécharger pour cet appareil (APK sur Android, exécutable sur Windows) ; vide si aucun.
    pub asset_url: String,
    pub asset_size: u64,
}

/// « v0.1.8 » ou « 0.1.8 » → [0, 1, 8] ; `None` si ce n'est pas un numéro de version.
fn parse_version(s: &str) -> Option<Vec<u64>> {
    let s = s.trim().trim_start_matches(['v', 'V']);
    let core = s.split(['-', '+']).next()?;
    let v: Option<Vec<u64>> = core.split('.').map(|p| p.parse().ok()).collect();
    v.filter(|v| !v.is_empty())
}

/// `latest` est-elle strictement plus récente que `current` ?
pub fn is_newer(latest: &str, current: &str) -> bool {
    let (Some(mut a), Some(mut b)) = (parse_version(latest), parse_version(current)) else { return false };
    let n = a.len().max(b.len());
    a.resize(n, 0);
    b.resize(n, 0);
    a > b
}

/// Extension du fichier qui convient à cet appareil.
fn wanted_ext() -> Option<&'static str> {
    if cfg!(target_os = "android") {
        Some(".apk")
    } else if cfg!(windows) {
        Some(".exe")
    } else if cfg!(target_os = "macos") {
        Some(".dmg")
    } else {
        None
    }
}

/// Extrait ce qui nous intéresse de la réponse de l'API GitHub.
pub fn from_release(current: &str, rel: &serde_json::Value, ext: Option<&str>) -> UpdateInfo {
    let latest = rel["tag_name"].as_str().unwrap_or("").trim_start_matches(['v', 'V']).to_string();
    let mut info = UpdateInfo {
        current: current.to_string(),
        available: is_newer(&latest, current),
        latest,
        notes: rel["body"].as_str().unwrap_or("").trim().to_string(),
        page_url: rel["html_url"].as_str().unwrap_or("").to_string(),
        ..Default::default()
    };
    if let (Some(ext), Some(assets)) = (ext, rel["assets"].as_array()) {
        if let Some(a) = assets.iter().find(|a| a["name"].as_str().map(|n| n.to_lowercase().ends_with(ext)).unwrap_or(false)) {
            info.asset_url = a["browser_download_url"].as_str().unwrap_or("").to_string();
            info.asset_size = a["size"].as_u64().unwrap_or(0);
        }
    }
    // on n'ouvre que des adresses GitHub (jamais une adresse arbitraire venue de la réponse)
    let ok = |u: &str| u.starts_with("https://github.com/Razer97427/IPTV-Lecteur/");
    if !ok(&info.page_url) {
        info.page_url.clear();
    }
    if !ok(&info.asset_url) {
        info.asset_url.clear();
        info.asset_size = 0;
    }
    info
}

pub async fn check(current: &str) -> Result<UpdateInfo, String> {
    let http = reqwest::Client::builder()
        .user_agent(format!("IPTV-Lecteur/{current}"))
        .timeout(Duration::from_secs(15))
        .build()
        .map_err(|e| e.to_string())?;
    let resp = http
        .get(LATEST)
        .header("Accept", "application/vnd.github+json")
        .send()
        .await
        .map_err(|e| format!("Recherche impossible : {}", crate::xtream::friendly(&e)))?;
    if !resp.status().is_success() {
        return Err(format!("GitHub a répondu {}", resp.status()));
    }
    let rel: serde_json::Value = resp.json().await.map_err(|e| format!("Réponse illisible : {e}"))?;
    Ok(from_release(current, &rel, wanted_ext()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn comparaison_des_versions() {
        assert!(is_newer("0.1.9", "0.1.8"));
        assert!(is_newer("v0.2.0", "0.1.9"));
        assert!(is_newer("0.1.10", "0.1.9"), "comparaison numérique, pas alphabétique");
        assert!(is_newer("1.0", "0.9.9"));
        assert!(!is_newer("0.1.8", "0.1.8"));
        assert!(!is_newer("0.1.7", "0.1.8"));
        assert!(!is_newer("0.1.8.0", "0.1.8"));
        assert!(!is_newer("n'importe quoi", "0.1.8"));
        assert!(!is_newer("", "0.1.8"));
    }

    #[test]
    fn lecture_d_une_release() {
        let rel = serde_json::json!({
            "tag_name": "v0.1.9",
            "html_url": "https://github.com/Razer97427/IPTV-Lecteur/releases/tag/v0.1.9",
            "body": "**Nouveautés**\n- truc",
            "assets": [
                {"name": "IPTV-Lecteur.exe", "size": 8000000, "browser_download_url": "https://github.com/Razer97427/IPTV-Lecteur/releases/download/v0.1.9/IPTV-Lecteur.exe"},
                {"name": "IPTV-Lecteur.apk", "size": 15000000, "browser_download_url": "https://github.com/Razer97427/IPTV-Lecteur/releases/download/v0.1.9/IPTV-Lecteur.apk"}
            ]
        });
        let a = from_release("0.1.8", &rel, Some(".apk"));
        assert!(a.available);
        assert_eq!((a.latest.as_str(), a.asset_size), ("0.1.9", 15000000));
        assert!(a.asset_url.ends_with("IPTV-Lecteur.apk"));
        assert!(from_release("0.1.8", &rel, Some(".exe")).asset_url.ends_with(".exe"));
        // aucun fichier pour cette plateforme : on garde la page de la release
        let c = from_release("0.1.8", &rel, None);
        assert!(c.asset_url.is_empty() && !c.page_url.is_empty());
        // déjà à jour
        assert!(!from_release("0.1.9", &rel, Some(".apk")).available);
    }

    #[test]
    fn adresses_etrangeres_refusees() {
        let rel = serde_json::json!({
            "tag_name": "v9.9.9",
            "html_url": "https://evil.example/x",
            "assets": [{"name": "a.apk", "size": 1, "browser_download_url": "https://evil.example/a.apk"}]
        });
        let a = from_release("0.1.8", &rel, Some(".apk"));
        assert!(a.available && a.page_url.is_empty() && a.asset_url.is_empty() && a.asset_size == 0);
    }
}
