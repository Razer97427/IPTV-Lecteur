//! Configuration à distance : le temps d'un écran, l'appli publie une petite page web sur le réseau local.
//! Depuis un téléphone ou un PC du même Wi-Fi, on y saisit un profil Xtream / M3U qui arrive directement dans l'appli.
//!
//! Sécurité : l'adresse contient un jeton aléatoire (toute autre adresse répond 404), le serveur s'arrête quand l'écran
//! est fermé ou au bout de 10 minutes, il n'accepte que du JSON (pas de formulaire envoyé depuis un autre site) et ne sait
//! qu'ajouter un profil : il ne lit rien. Le réseau local n'est pas chiffré (HTTP) : à utiliser sur un réseau de confiance.
use crate::commands::{parse_m3u_link, AppState};
use crate::models::Profile;
use axum::{
    extract::{DefaultBodyLimit, Path, State},
    http::{header, StatusCode},
    response::{Html, IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use serde::{Deserialize, Serialize};
use std::{
    net::Ipv4Addr,
    sync::{
        atomic::{AtomicU32, Ordering},
        Arc,
    },
    time::Duration,
};
use tauri::{AppHandle, Emitter, Manager};
use tokio::sync::oneshot;

pub const LIFETIME_SECS: u64 = 600;
const MAX_ADDS: u32 = 30;

/// Serveur en cours : le laisser tomber (ou le remplacer) l'arrête.
pub struct Running {
    pub token: String,
    pub _stop: oneshot::Sender<()>,
}

#[derive(Deserialize, Default)]
#[serde(default)]
pub struct AddReq {
    pub name: String,
    pub kind: String,
    pub server: String,
    pub username: String,
    pub password: String,
    pub url: String,
    pub user_agent: String,
}

#[derive(Serialize)]
pub struct AddOut {
    pub ok: bool,
    pub name: String,
    pub updated: bool,
}

pub type OnAdd = Arc<dyn Fn(AddReq) -> Result<AddOut, String> + Send + Sync>;

#[derive(Clone)]
struct Ctx {
    token: String,
    on_add: OnAdd,
    adds: Arc<AtomicU32>,
}

pub fn router(token: String, on_add: OnAdd) -> Router {
    let ctx = Ctx { token, on_add, adds: Arc::new(AtomicU32::new(0)) };
    Router::new()
        .route("/{tok}", get(page))
        .route("/{tok}/add", post(add))
        .layer(DefaultBodyLimit::max(16 * 1024))
        .with_state(ctx)
}

async fn page(Path(tok): Path<String>, State(c): State<Ctx>) -> Response {
    if tok != c.token {
        return StatusCode::NOT_FOUND.into_response();
    }
    (
        [(header::CACHE_CONTROL, "no-store"), (header::X_FRAME_OPTIONS, "DENY"), (header::REFERRER_POLICY, "no-referrer")],
        Html(PAGE),
    )
        .into_response()
}

async fn add(Path(tok): Path<String>, State(c): State<Ctx>, Json(req): Json<AddReq>) -> Response {
    if tok != c.token {
        return StatusCode::NOT_FOUND.into_response();
    }
    if c.adds.fetch_add(1, Ordering::SeqCst) >= MAX_ADDS {
        return (StatusCode::TOO_MANY_REQUESTS, Json(serde_json::json!({ "ok": false, "error": "Trop d'envois pour cette session." }))).into_response();
    }
    match (c.on_add)(req) {
        Ok(o) => Json(o).into_response(),
        Err(e) => (StatusCode::BAD_REQUEST, Json(serde_json::json!({ "ok": false, "error": e }))).into_response(),
    }
}

fn clip(s: &str, n: usize) -> String {
    s.trim().chars().take(n).collect()
}

/// Valide et normalise un profil reçu. Un lien `get.php?username=…&password=…` devient un profil Xtream.
pub fn build_profile(r: AddReq) -> Result<Profile, String> {
    let mut p = Profile {
        name: clip(&r.name, 60),
        kind: if r.kind == "m3u" { "m3u".into() } else { "xtream".into() },
        server: clip(&r.server, 300),
        username: clip(&r.username, 200),
        password: r.password.chars().take(200).collect(),
        url: clip(&r.url, 2000),
        user_agent: clip(&r.user_agent, 300),
        ..Default::default()
    };
    if p.kind == "m3u" {
        if let Some(x) = parse_m3u_link(p.url.clone()) {
            p.kind = "xtream".into();
            p.server = x.server;
            p.username = x.username;
            p.password = x.password;
            p.url.clear();
        }
    }
    let http_url = |s: &str| url::Url::parse(s).ok().filter(|u| matches!(u.scheme(), "http" | "https") && u.host_str().is_some());
    if p.kind == "xtream" {
        if p.server.is_empty() || p.username.is_empty() {
            return Err("Serveur et identifiant sont obligatoires".into());
        }
        p.server = crate::xtream::normalize_server(&p.server);
        if http_url(&p.server).is_none() {
            return Err("L'adresse du serveur n'est pas valide (ex. http://serveur.exemple:8080)".into());
        }
    } else if http_url(&p.url).is_none() {
        return Err("L'adresse de la playlist doit commencer par http:// ou https://".into());
    }
    if p.name.is_empty() {
        p.name = if p.kind == "xtream" {
            http_url(&p.server).and_then(|u| u.host_str().map(|h| h.to_string())).unwrap_or_else(|| "Mon profil".into())
        } else {
            "Ma playlist".into()
        };
    }
    Ok(p)
}

/// Ajoute le profil, ou met à jour celui qui existe déjà pour le même serveur + identifiant (ou la même playlist).
pub fn merge(list: &mut Vec<Profile>, mut p: Profile) -> (Profile, bool) {
    let idx = list.iter().position(|q| {
        q.kind == p.kind
            && if p.kind == "xtream" { q.server.eq_ignore_ascii_case(&p.server) && q.username == p.username } else { q.url == p.url }
    });
    match idx {
        Some(i) => {
            p.id = list[i].id.clone();
            if p.user_agent.is_empty() {
                p.user_agent = list[i].user_agent.clone();
            }
            list[i] = p.clone();
            (p, true)
        }
        None => {
            p.id = uuid::Uuid::new_v4().simple().to_string();
            list.push(p.clone());
            (p, false)
        }
    }
}

fn handle_add(app: &AppHandle, req: AddReq) -> Result<AddOut, String> {
    let p = build_profile(req)?;
    let st = app.state::<AppState>();
    let (saved, updated) = {
        let mut g = st.profiles.lock().unwrap();
        let r = merge(&mut g, p);
        crate::store::save_json(&st.dir.join("profiles.json"), &*g)?;
        r
    };
    let _ = app.emit("profile-added", serde_json::json!({ "id": saved.id, "name": saved.name, "updated": updated }));
    Ok(AddOut { ok: true, name: saved.name, updated })
}

/// Démarre le serveur. Retourne (port, arrêt) : l'arrêt se fait en laissant tomber l'émetteur.
pub async fn serve(app: AppHandle, token: String) -> Result<(u16, oneshot::Sender<()>), String> {
    let listener = tokio::net::TcpListener::bind("0.0.0.0:0").await.map_err(|e| format!("Impossible d'ouvrir le port : {e}"))?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    let on_add: OnAdd = {
        let app = app.clone();
        Arc::new(move |req| handle_add(&app, req))
    };
    let (tx, rx) = oneshot::channel::<()>();
    let tok = token.clone();
    tauri::async_runtime::spawn(async move {
        let fin = async {
            tokio::select! {
                _ = rx => {},
                _ = tokio::time::sleep(Duration::from_secs(LIFETIME_SECS)) => {},
            }
        };
        let _ = axum::serve(listener, router(token, on_add)).with_graceful_shutdown(fin).await;
        // fin de session : on libère l'emplacement s'il est encore à nous
        {
            let st = app.state::<AppState>();
            let mut g = st.provision.lock().unwrap();
            if g.as_ref().map(|r| r.token == tok).unwrap_or(false) {
                *g = None;
            }
        }
        let _ = app.emit("provision-ended", ());
    });
    Ok((port, tx))
}

/// Adresses du réseau local (Wi-Fi / Ethernet), les plus probables d'abord ; ignore VPN et cartes virtuelles.
pub fn rank_lan(list: Vec<(String, Ipv4Addr)>) -> Vec<Ipv4Addr> {
    const VIRTUAL: &[&str] = &[
        "vethernet", "virtualbox", "vmware", "docker", "veth", "tun", "tap", "wg", "utun", "ppp", "wsl", "loopback", "vboxnet", "hyper-v",
        "tailscale", "zerotier", "br-", "bridge",
    ];
    let lan = |ip: &Ipv4Addr| ip.is_private() && !ip.is_loopback() && !ip.is_link_local();
    let real: Vec<Ipv4Addr> = list.iter().filter(|(n, ip)| lan(ip) && !VIRTUAL.iter().any(|v| n.to_lowercase().contains(v))).map(|(_, ip)| *ip).collect();
    let mut out = if real.is_empty() { list.iter().filter(|(_, ip)| lan(ip)).map(|(_, ip)| *ip).collect() } else { real };
    let score = |ip: &Ipv4Addr| match ip.octets()[0] {
        192 => 0,
        10 => 1,
        _ => 2,
    };
    out.sort_by_key(score);
    out.dedup();
    out
}

pub fn lan_ips() -> Vec<Ipv4Addr> {
    let list = if_addrs::get_if_addrs()
        .unwrap_or_default()
        .into_iter()
        .filter_map(|i| match i.ip() {
            std::net::IpAddr::V4(v4) => Some((i.name, v4)),
            _ => None,
        })
        .collect();
    rank_lan(list)
}

pub fn qr_svg(text: &str) -> Result<String, String> {
    let code = qrcode::QrCode::new(text.as_bytes()).map_err(|e| e.to_string())?;
    let svg = code.render::<qrcode::render::svg::Color>().min_dimensions(220, 220).quiet_zone(true).build();
    Ok(svg.find("<svg").map(|i| svg[i..].to_string()).unwrap_or(svg))
}

const PAGE: &str = r##"<!doctype html>
<html lang="fr"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>IPTV Lecteur · Ajouter un profil</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#0b0d17;color:#e9ecf8;font:16px/1.5 system-ui,Segoe UI,Roboto,sans-serif;display:flex;justify-content:center;padding:20px}
main{width:100%;max-width:460px}h1{font-size:22px;margin:8px 0 4px}p{color:#98a0bd;margin:0 0 16px;font-size:14px}
.seg{display:flex;background:#151929;border-radius:12px;padding:4px;margin-bottom:14px}.seg button{flex:1;border:0;background:none;color:#98a0bd;padding:10px;border-radius:9px;font:inherit;cursor:pointer}
.seg button.on{background:linear-gradient(135deg,#8b5cf6,#22d3ee);color:#fff;font-weight:600}
label{display:block;margin:12px 0 4px;font-size:13px;color:#98a0bd}input{width:100%;padding:13px;border-radius:10px;border:1px solid #262b45;background:#101426;color:#e9ecf8;font:inherit}
input:focus{outline:2px solid #8b5cf6;border-color:transparent}.go{margin-top:18px;width:100%;padding:14px;border:0;border-radius:12px;background:linear-gradient(135deg,#8b5cf6,#22d3ee);color:#fff;font:600 16px system-ui;cursor:pointer}
.go[disabled]{opacity:.6}.msg{margin-top:14px;padding:12px;border-radius:10px;font-size:14px}.ok{background:#12301f;color:#7ee2a8}.ko{background:#35151b;color:#ff9aa8}.hide{display:none}
small{display:block;margin-top:18px;color:#6b7391;font-size:12px}
</style></head><body><main>
<h1>Ajouter un profil</h1><p>Le profil sera envoyé directement à l'application IPTV Lecteur.</p>
<div class="seg"><button id="bx" class="on" type="button">Xtream Codes</button><button id="bm" type="button">Lien M3U</button></div>
<label>Nom du profil (facultatif)</label><input id="name" autocomplete="off" placeholder="Ex. Maison">
<div id="xt"><label>Serveur</label><input id="server" autocapitalize="off" autocorrect="off" spellcheck="false" inputmode="url" placeholder="http://serveur.exemple:8080">
<label>Identifiant</label><input id="user" autocapitalize="off" autocorrect="off" spellcheck="false" autocomplete="off">
<label>Mot de passe</label><input id="pass" type="password" autocapitalize="off" autocorrect="off" spellcheck="false" autocomplete="off"></div>
<div id="m3" class="hide"><label>Adresse de la playlist</label><input id="url" autocapitalize="off" autocorrect="off" spellcheck="false" inputmode="url" placeholder="https://…/playlist.m3u"></div>
<button class="go" id="go" type="button">Envoyer à l'appli</button>
<div id="msg" class="msg hide"></div>
<small>Cette page n'est accessible que sur ton réseau local, tant que l'écran « Configurer depuis un autre appareil » reste ouvert dans l'appli. Les données ne sont pas chiffrées sur le réseau : utilise un Wi-Fi de confiance.</small>
</main><script>
var kind="xtream",$=function(i){return document.getElementById(i)};
function setKind(k){kind=k;$("xt").classList.toggle("hide",k!=="xtream");$("m3").classList.toggle("hide",k!=="m3u");$("bx").className=k==="xtream"?"on":"";$("bm").className=k==="m3u"?"on":""}
$("bx").onclick=function(){setKind("xtream")};$("bm").onclick=function(){setKind("m3u")};
function show(t,ok){var m=$("msg");m.textContent=t;m.className="msg "+(ok?"ok":"ko")}
$("go").onclick=function(){
  var b=$("go");b.disabled=true;
  var body={name:$("name").value,kind:kind,server:$("server").value,username:$("user").value,password:$("pass").value,url:$("url").value};
  fetch(location.pathname.replace(/\/$/,"")+"/add",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(body)})
  .then(function(r){return r.json().then(function(j){return{r:r,j:j}})})
  .then(function(x){
    if(x.r.ok&&x.j.ok){show("« "+x.j.name+" » "+(x.j.updated?"mis à jour":"ajouté")+" dans l'appli. Tu peux fermer cette page.",true);["pass","url","server","user","name"].forEach(function(i){$(i).value=""})}
    else show(x.j.error||"Envoi refusé.",false)})
  .catch(function(){show("Impossible de joindre l'appli. Vérifie que l'écran est toujours ouvert et que les deux appareils sont sur le même réseau.",false)})
  .then(function(){b.disabled=false});
};
</script></body></html>"##;

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{body::Body, http::Request};
    use std::sync::Mutex;
    use tower::ServiceExt;

    fn req(kind: &str, server: &str, user: &str, pass: &str, url: &str) -> AddReq {
        AddReq { kind: kind.into(), server: server.into(), username: user.into(), password: pass.into(), url: url.into(), ..Default::default() }
    }

    #[test]
    fn profils_valides_et_normalises() {
        let p = build_profile(req("xtream", "srv.example:8080", "u", "p", "")).unwrap();
        assert!(p.server.starts_with("http") && p.server.contains("srv.example:8080"));
        assert_eq!(p.name, "srv.example", "nom déduit du serveur");
        // lien get.php collé en mode M3U → compte Xtream
        let p = build_profile(req("m3u", "", "", "", "http://h.example:80/get.php?username=a&password=b&type=m3u_plus")).unwrap();
        assert_eq!((p.kind.as_str(), p.username.as_str(), p.password.as_str()), ("xtream", "a", "b"));
        // playlist simple
        let p = build_profile(req("m3u", "", "", "", "https://h.example/list.m3u")).unwrap();
        assert_eq!((p.kind.as_str(), p.name.as_str()), ("m3u", "Ma playlist"));
        // refus
        assert!(build_profile(req("xtream", "", "u", "p", "")).is_err());
        assert!(build_profile(req("xtream", "srv", "", "p", "")).is_err());
        assert!(build_profile(req("m3u", "", "", "", "ftp://x/y.m3u")).is_err());
        assert!(build_profile(req("m3u", "", "", "", "javascript:alert(1)")).is_err());
    }

    #[test]
    fn meme_serveur_met_a_jour() {
        let mut list = vec![];
        let (a, up) = merge(&mut list, build_profile(req("xtream", "http://s.example:80", "u", "old", "")).unwrap());
        assert!(!up && list.len() == 1);
        let (b, up) = merge(&mut list, build_profile(req("xtream", "http://S.EXAMPLE:80", "u", "new", "")).unwrap());
        assert!(up && list.len() == 1 && a.id == b.id && list[0].password == "new");
        let (_, up) = merge(&mut list, build_profile(req("xtream", "http://s.example:80", "autre", "p", "")).unwrap());
        assert!(!up && list.len() == 2);
    }

    #[test]
    fn adresses_du_reseau_local() {
        let v = |a: u8, b: u8, c: u8, d: u8| Ipv4Addr::new(a, b, c, d);
        let r = rank_lan(vec![
            ("vEthernet (WSL)".into(), v(172, 28, 0, 1)),
            ("Ethernet".into(), v(10, 0, 0, 5)),
            ("Wi-Fi".into(), v(192, 168, 1, 20)),
            ("Loopback".into(), v(127, 0, 0, 1)),
            ("tun0".into(), v(10, 8, 0, 2)),
            ("Wi-Fi".into(), v(169, 254, 3, 3)),
            ("IP publique".into(), v(82, 1, 2, 3)),
        ]);
        assert_eq!(r, vec![v(192, 168, 1, 20), v(10, 0, 0, 5)]);
        // que des cartes « virtuelles » : on les garde plutôt que rien
        assert_eq!(rank_lan(vec![("vEthernet".into(), v(172, 20, 0, 1))]), vec![v(172, 20, 0, 1)]);
    }

    #[test]
    fn qr_genere() {
        let s = qr_svg("http://192.168.1.20:5555/abc").unwrap();
        assert!(s.starts_with("<svg") && s.contains("viewBox"));
    }

    /// Vraie connexion TCP (comme un téléphone du réseau) : page puis envoi d'un profil.
    #[tokio::test]
    async fn serveur_tcp_reel() {
        let on_add: OnAdd = Arc::new(|r| {
            let p = build_profile(r)?;
            Ok(AddOut { ok: true, name: p.name, updated: false })
        });
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move { axum::serve(listener, router("abc".into(), on_add)).await.unwrap() });
        let c = reqwest::Client::new();
        let page = c.get(format!("http://127.0.0.1:{port}/abc")).send().await.unwrap();
        assert_eq!(page.status(), 200);
        assert!(page.text().await.unwrap().contains("Envoyer à l'appli"));
        let r = c
            .post(format!("http://127.0.0.1:{port}/abc/add"))
            .json(&serde_json::json!({"name":"Salon","kind":"m3u","url":"https://h.example/l.m3u"}))
            .send()
            .await
            .unwrap();
        assert_eq!(r.status(), 200);
        assert_eq!(r.json::<serde_json::Value>().await.unwrap()["name"], "Salon");
        assert_eq!(c.get(format!("http://127.0.0.1:{port}/zzz")).send().await.unwrap().status(), 404);
    }

    #[tokio::test]
    async fn serveur_jeton_et_ajout() {
        let seen: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(vec![]));
        let s2 = seen.clone();
        let on_add: OnAdd = Arc::new(move |r| {
            let p = build_profile(r)?;
            s2.lock().unwrap().push(p.name.clone());
            Ok(AddOut { ok: true, name: p.name, updated: false })
        });
        let app = router("tok123".into(), on_add);
        let call = |method: &str, uri: &str, ct: Option<&str>, body: &str| {
            let mut b = Request::builder().method(method).uri(uri);
            if let Some(c) = ct {
                b = b.header("content-type", c);
            }
            app.clone().oneshot(b.body(Body::from(body.to_string())).unwrap())
        };
        let json = r#"{"name":"Test","kind":"xtream","server":"http://s.example","username":"u","password":"p"}"#;
        assert_eq!(call("GET", "/tok123", None, "").await.unwrap().status(), 200);
        assert_eq!(call("GET", "/mauvais", None, "").await.unwrap().status(), 404);
        assert_eq!(call("GET", "/", None, "").await.unwrap().status(), 404);
        assert_eq!(call("POST", "/mauvais/add", Some("application/json"), json).await.unwrap().status(), 404);
        // un formulaire venu d'un autre site n'est pas du JSON : refusé
        assert_eq!(call("POST", "/tok123/add", Some("application/x-www-form-urlencoded"), "name=x").await.unwrap().status(), 415);
        assert_eq!(call("POST", "/tok123/add", Some("application/json"), json).await.unwrap().status(), 200);
        assert_eq!(seen.lock().unwrap().as_slice(), ["Test"]);
        // profil invalide : 400 avec un message
        let bad = r#"{"kind":"m3u","url":"ftp://x"}"#;
        assert_eq!(call("POST", "/tok123/add", Some("application/json"), bad).await.unwrap().status(), 400);
        // corps trop gros
        let big = format!(r#"{{"name":"{}"}}"#, "a".repeat(20_000));
        assert_eq!(call("POST", "/tok123/add", Some("application/json"), &big).await.unwrap().status(), 413);
    }
}
