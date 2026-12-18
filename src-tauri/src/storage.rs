//! Stockage réseau des téléchargements : partage SMB (Windows / NAS / Livebox) ou export NFS.
//! Pas de montage système : l'app parle directement le protocole (fonctionne aussi sur Android / Android TV).
use nfs3_client::nfs3_types::nfs3::{self, filename3, nfs_fh3, Nfs3Option, Nfs3Result};
use nfs3_client::nfs3_types::rpc::{auth_unix, opaque_auth};
use nfs3_client::nfs3_types::xdr_codec::Opaque;
use nfs3_client::tokio::{TokioConnector, TokioIo};
use nfs3_client::Nfs3Connection;
use serde::{Deserialize, Serialize};
use smb::{
    Client, ClientConfig, CreateDisposition, CreateOptions, FileAccessMask, FileAttributes, FileCreateArgs, GetLen,
    ReadAt, Resource, UncPath, WriteAt,
};
use smb::resource::SetLen;
use std::{str::FromStr, time::Duration};
use tokio::net::TcpStream;

/// Réglage du stockage réseau (extrait des réglages de l'app).
#[derive(Serialize, Deserialize, Clone, Debug, Default, PartialEq)]
pub struct RemoteCfg {
    /// "smb" | "nfs"
    pub kind: String,
    pub host: String,
    /// SMB : nom du partage. NFS : chemin exporté (ex. /volume1/video).
    pub share: String,
    /// Sous-dossier dans le partage (facultatif).
    pub dir: String,
    /// SMB : identifiant (ex. DOMAINE\\nom). NFS : « uid » ou « uid:gid » (1000:1000 par défaut).
    pub user: String,
    pub pass: String,
}

impl RemoteCfg {
    pub fn ok(&self) -> bool {
        matches!(self.kind.as_str(), "smb" | "nfs") && !self.host.trim().is_empty() && !self.share.trim().is_empty()
    }
    pub fn label(&self) -> String {
        let d = self.dir.trim_matches(|c| c == '/' || c == '\\');
        let s = self.share.trim_matches(|c| c == '/' || c == '\\');
        if self.kind == "nfs" {
            format!("nfs://{}/{}{}{}", self.host.trim(), s, if d.is_empty() { "" } else { "/" }, d)
        } else {
            format!("smb://{}/{}{}{}", self.host.trim(), s, if d.is_empty() { "" } else { "/" }, d)
        }
    }
    fn parts(&self) -> Vec<String> {
        self.dir
            .split(|c| c == '/' || c == '\\')
            .map(|s| s.trim())
            .filter(|s| !s.is_empty() && *s != "." && *s != "..")
            .map(|s| s.to_string())
            .collect()
    }
}

fn clean_name(n: &str) -> String {
    n.replace(['/', '\\'], "_")
}

type NfsIo = Nfs3Connection<TokioIo<TcpStream>>;

enum Inner {
    Smb { client: Client, unc: UncPath, dir: Vec<String> },
    Nfs { conn: Box<NfsIo>, dir: nfs_fh3 },
}

/// Connexion ouverte vers le stockage (une par opération ou par téléchargement).
pub struct Conn {
    inner: Inner,
}

pub struct Writer {
    conn: Conn,
    target: Target,
    pos: u64,
    buf: Vec<u8>,
}

enum Target {
    Smb(smb::File),
    Nfs(nfs_fh3),
}

pub struct Reader {
    conn: Conn,
    target: Target,
}

const FLUSH_AT: usize = 1024 * 1024;
const NFS_BLOCK: usize = 32 * 1024;

fn nfs_err<T, E: std::fmt::Debug>(r: Nfs3Result<T, E>, what: &str) -> Result<T, String> {
    match r {
        Nfs3Result::Ok(v) => Ok(v),
        Nfs3Result::Err((code, _)) => Err(format!("NFS : {what} refusé ({code:?})")),
    }
}

impl Conn {
    pub async fn open(cfg: &RemoteCfg) -> Result<Conn, String> {
        if !cfg.ok() {
            return Err("Stockage réseau incomplet (serveur et partage requis)".into());
        }
        let work = async {
            if cfg.kind == "nfs" {
                Self::open_nfs(cfg).await
            } else {
                Self::open_smb(cfg).await
            }
        };
        tokio::time::timeout(Duration::from_secs(20), work)
            .await
            .map_err(|_| format!("{} ne répond pas (délai dépassé)", cfg.host.trim()))?
    }

    async fn open_smb(cfg: &RemoteCfg) -> Result<Conn, String> {
        let share = cfg.share.trim_matches(|c| c == '/' || c == '\\');
        // « serveur » ou « serveur:port »
        let (host, port) = match cfg.host.trim().rsplit_once(':') {
            Some((h, p)) if p.parse::<u16>().is_ok() && !h.contains(':') => (h.to_string(), p.parse::<u16>().ok()),
            _ => (cfg.host.trim().to_string(), None),
        };
        let unc = UncPath::from_str(&format!(r"\\{}\{}", host, share)).map_err(|e| format!("Adresse SMB invalide : {e}"))?;
        let user = if cfg.user.trim().is_empty() { "guest" } else { cfg.user.trim() };
        // négociation habituelle (SMB1 puis SMB2), puis SMB2 seul pour les serveurs qui n'acceptent pas la première
        let mut client = None;
        let mut last = String::new();
        for smb2_only in [false, true] {
            let mut ccfg = ClientConfig::default();
            ccfg.connection.port = port;
            ccfg.connection.smb2_only_negotiate = smb2_only;
            let c = Client::new(ccfg);
            match c.share_connect(&unc, user, cfg.pass.clone()).await {
                Ok(()) => {
                    client = Some(c);
                    break;
                }
                Err(e) => last = e.to_string(),
            }
        }
        let client = client.ok_or_else(|| format!("Connexion SMB impossible : {last}"))?;
        let dir = cfg.parts();
        let me = Conn { inner: Inner::Smb { client, unc, dir: dir.clone() } };
        // crée les sous-dossiers manquants
        if let Inner::Smb { client, unc, .. } = &me.inner {
            let mut cur = String::new();
            for d in &dir {
                if !cur.is_empty() {
                    cur.push('\\');
                }
                cur.push_str(d);
                let args = FileCreateArgs::make_open_existing(FileAccessMask::new().with_generic_read(true).with_generic_write(true))
                    .with_disposition(CreateDisposition::OpenIf)
                    .with_attributes(FileAttributes::new().with_directory(true))
                    .with_options(CreateOptions::new().with_directory_file(true));
                match client.create_file(&unc.clone().with_path(&cur), &args).await {
                    Ok(Resource::Directory(d)) => {
                        let _ = d.close().await;
                    }
                    Ok(_) => {}
                    Err(e) => return Err(format!("Dossier « {cur} » inaccessible : {e}")),
                }
            }
        }
        Ok(me)
    }

    async fn open_nfs(cfg: &RemoteCfg) -> Result<Conn, String> {
        let (uid, gid) = {
            let mut it = cfg.user.trim().split(':');
            let u = it.next().and_then(|s| s.trim().parse::<u32>().ok()).unwrap_or(1000);
            let g = it.next().and_then(|s| s.trim().parse::<u32>().ok()).unwrap_or(u);
            (u, g)
        };
        let cred = auth_unix::new(0x1a2b_3c4d, b"iptv-lecteur", uid, gid, vec![])
            .and_then(|a| opaque_auth::auth_unix(&a))
            .map_err(|e| format!("Identifiants NFS invalides : {e:?}"))?;
        let export = format!("/{}", cfg.share.trim().trim_start_matches('/'));
        // beaucoup de serveurs n'acceptent que les ports < 1024 : on essaie d'abord ainsi, puis sans
        let mut last = String::new();
        let mut conn = None;
        for privileged in [true, false] {
            let r = nfs3_client::Nfs3ConnectionBuilder::new(TokioConnector, cfg.host.trim(), &export)
                .connect_from_privileged_port(privileged)
                .credential(cred.clone())
                .mount()
                .await;
            match r {
                Ok(c) => {
                    conn = Some(c);
                    break;
                }
                Err(e) => last = format!("{e}"),
            }
        }
        let mut conn = conn.ok_or_else(|| format!("Connexion NFS impossible : {last} (le serveur doit autoriser ce client et, selon le cas, les ports non privilégiés)"))?;
        let mut dir = conn.root_nfs_fh3();
        for d in cfg.parts() {
            let name = || filename3(Opaque::owned(d.clone().into_bytes()));
            let found = conn
                .nfs3_client
                .lookup(&nfs3::LOOKUP3args { what: nfs3::diropargs3 { dir: dir.clone(), name: name() } })
                .await
                .map_err(|e| format!("NFS : {e}"))?;
            dir = match found {
                Nfs3Result::Ok(ok) => ok.object,
                Nfs3Result::Err(_) => {
                    let made = conn
                        .nfs3_client
                        .mkdir(&nfs3::MKDIR3args {
                            where_: nfs3::diropargs3 { dir: dir.clone(), name: name() },
                            attributes: nfs3::sattr3 { mode: Nfs3Option::Some(0o755), ..Default::default() },
                        })
                        .await
                        .map_err(|e| format!("NFS : {e}"))?;
                    let ok = nfs_err(made, &format!("création du dossier « {d} »"))?;
                    match ok.obj {
                        Nfs3Option::Some(fh) => fh,
                        Nfs3Option::None => return Err("NFS : dossier créé mais introuvable".into()),
                    }
                }
            };
        }
        Ok(Conn { inner: Inner::Nfs { conn: Box::new(conn), dir } })
    }

    fn smb_path(unc: &UncPath, dir: &[String], name: &str) -> UncPath {
        let mut p = dir.join("\\");
        if !p.is_empty() {
            p.push('\\');
        }
        p.push_str(&clean_name(name));
        unc.clone().with_path(&p)
    }

    /// Ouvre (ou crée) le fichier en écriture ; `resume` conserve ce qui est déjà écrit. Renvoie la taille déjà présente.
    pub async fn writer(mut self, name: &str, resume: bool) -> Result<(Writer, u64), String> {
        match &mut self.inner {
            Inner::Smb { client, unc, dir } => {
                let args = FileCreateArgs::make_open_existing(FileAccessMask::new().with_generic_read(true).with_generic_write(true))
                    .with_disposition(CreateDisposition::OpenIf)
                    .with_attributes(FileAttributes::new());
                let res = client.create_file(&Self::smb_path(unc, dir, name), &args).await.map_err(|e| format!("Création du fichier impossible : {e}"))?;
                let Resource::File(f) = res else { return Err("Le chemin n'est pas un fichier".into()) };
                let mut size = f.get_len().await.map_err(|e| format!("{e}"))?;
                if !resume && size > 0 {
                    f.set_len(0).await.map_err(|e| format!("{e}"))?;
                    size = 0;
                }
                Ok((Writer { conn: self, target: Target::Smb(f), pos: size, buf: Vec::new() }, size))
            }
            Inner::Nfs { conn, dir } => {
                let fname = || filename3(Opaque::owned(clean_name(name).into_bytes()));
                let found = conn
                    .nfs3_client
                    .lookup(&nfs3::LOOKUP3args { what: nfs3::diropargs3 { dir: dir.clone(), name: fname() } })
                    .await
                    .map_err(|e| format!("NFS : {e}"))?;
                let (fh, mut size) = match found {
                    Nfs3Result::Ok(ok) => {
                        let sz = match ok.obj_attributes {
                            Nfs3Option::Some(a) => a.size,
                            Nfs3Option::None => 0,
                        };
                        (ok.object, sz)
                    }
                    Nfs3Result::Err(_) => {
                        let made = conn
                            .nfs3_client
                            .create(&nfs3::CREATE3args {
                                where_: nfs3::diropargs3 { dir: dir.clone(), name: fname() },
                                how: nfs3::createhow3::UNCHECKED(nfs3::sattr3 { mode: Nfs3Option::Some(0o644), ..Default::default() }),
                            })
                            .await
                            .map_err(|e| format!("NFS : {e}"))?;
                        let ok = nfs_err(made, "création du fichier")?;
                        match ok.obj {
                            Nfs3Option::Some(fh) => (fh, 0),
                            Nfs3Option::None => return Err("NFS : fichier créé mais introuvable".into()),
                        }
                    }
                };
                if !resume && size > 0 {
                    let r = conn
                        .nfs3_client
                        .setattr(&nfs3::SETATTR3args {
                            object: fh.clone(),
                            new_attributes: nfs3::sattr3 { size: Nfs3Option::Some(0), ..Default::default() },
                            guard: Nfs3Option::None,
                        })
                        .await
                        .map_err(|e| format!("NFS : {e}"))?;
                    nfs_err(r, "remise à zéro du fichier")?;
                    size = 0;
                }
                Ok((Writer { conn: self, target: Target::Nfs(fh), pos: size, buf: Vec::new() }, size))
            }
        }
    }

    pub async fn reader(mut self, name: &str) -> Result<(Reader, u64), String> {
        match &mut self.inner {
            Inner::Smb { client, unc, dir } => {
                let args = FileCreateArgs::make_open_existing(FileAccessMask::new().with_generic_read(true));
                let res = client.create_file(&Self::smb_path(unc, dir, name), &args).await.map_err(|e| format!("Fichier introuvable : {e}"))?;
                let Resource::File(f) = res else { return Err("Le chemin n'est pas un fichier".into()) };
                let size = f.get_len().await.map_err(|e| format!("{e}"))?;
                Ok((Reader { conn: self, target: Target::Smb(f) }, size))
            }
            Inner::Nfs { conn, dir } => {
                let found = conn
                    .nfs3_client
                    .lookup(&nfs3::LOOKUP3args { what: nfs3::diropargs3 { dir: dir.clone(), name: filename3(Opaque::owned(clean_name(name).into_bytes())) } })
                    .await
                    .map_err(|e| format!("NFS : {e}"))?;
                let ok = nfs_err(found, "ouverture du fichier")?;
                let size = match ok.obj_attributes {
                    Nfs3Option::Some(a) => a.size,
                    Nfs3Option::None => 0,
                };
                Ok((Reader { conn: self, target: Target::Nfs(ok.object) }, size))
            }
        }
    }

    pub async fn remove(&mut self, name: &str) -> Result<(), String> {
        match &mut self.inner {
            Inner::Smb { client, unc, dir } => {
                let args = FileCreateArgs::make_open_existing(FileAccessMask::new().with_generic_read(true).with_delete(true));
                let res = client.create_file(&Self::smb_path(unc, dir, name), &args).await.map_err(|e| format!("{e}"))?;
                if let Resource::File(f) = res {
                    f.mark_for_deletion().await.map_err(|e| format!("{e}"))?;
                    let _ = f.close().await;
                }
                Ok(())
            }
            Inner::Nfs { conn, dir } => {
                let r = conn
                    .nfs3_client
                    .remove(&nfs3::REMOVE3args { object: nfs3::diropargs3 { dir: dir.clone(), name: filename3(Opaque::owned(clean_name(name).into_bytes())) } })
                    .await
                    .map_err(|e| format!("NFS : {e}"))?;
                nfs_err(r, "suppression")?;
                Ok(())
            }
        }
    }

    /// Essai complet : connexion, dossier, écriture, relecture, suppression d'un petit fichier.
    pub async fn test(cfg: &RemoteCfg) -> Result<String, String> {
        let conn = Conn::open(cfg).await?;
        let name = ".iptv-lecteur-test";
        let (mut w, _) = conn.writer(name, false).await?;
        w.write(b"IPTV Lecteur").await?;
        let mut conn = w.finish().await?;
        let (mut r, size) = Conn::open(cfg).await?.reader(name).await?;
        let back = r.read(0, 64).await?;
        if size != 12 || back != b"IPTV Lecteur" {
            let _ = conn.remove(name).await;
            return Err("Écriture réussie mais la relecture ne correspond pas".into());
        }
        conn.remove(name).await?;
        Ok(format!("Connexion réussie : lecture et écriture OK sur {}", cfg.label()))
    }
}

impl Writer {
    pub async fn write(&mut self, data: &[u8]) -> Result<(), String> {
        self.buf.extend_from_slice(data);
        if self.buf.len() >= FLUSH_AT {
            self.flush().await?;
        }
        Ok(())
    }

    pub async fn flush(&mut self) -> Result<(), String> {
        if self.buf.is_empty() {
            return Ok(());
        }
        let data = std::mem::take(&mut self.buf);
        match (&mut self.conn.inner, &self.target) {
            (Inner::Smb { .. }, Target::Smb(f)) => {
                let mut off = 0usize;
                while off < data.len() {
                    let n = f.write_at(&data[off..], self.pos + off as u64).await.map_err(|e| format!("Écriture SMB impossible : {e}"))?;
                    if n == 0 {
                        return Err("Écriture SMB interrompue".into());
                    }
                    off += n;
                }
            }
            (Inner::Nfs { conn, .. }, Target::Nfs(fh)) => {
                let mut off = 0usize;
                while off < data.len() {
                    let end = (off + NFS_BLOCK).min(data.len());
                    let r = conn
                        .nfs3_client
                        .write(&nfs3::WRITE3args {
                            file: fh.clone(),
                            offset: self.pos + off as u64,
                            count: (end - off) as u32,
                            stable: nfs3::stable_how::UNSTABLE,
                            data: Opaque::borrowed(&data[off..end]),
                        })
                        .await
                        .map_err(|e| format!("NFS : {e}"))?;
                    let ok = nfs_err(r, "écriture")?;
                    if ok.count == 0 {
                        return Err("Écriture NFS interrompue".into());
                    }
                    off += ok.count as usize;
                }
            }
            _ => return Err("Connexion incohérente".into()),
        }
        self.pos += data.len() as u64;
        Ok(())
    }

    /// Termine l'écriture et rend la connexion.
    pub async fn finish(mut self) -> Result<Conn, String> {
        self.flush().await?;
        match (&mut self.conn.inner, &self.target) {
            (Inner::Smb { .. }, Target::Smb(f)) => {
                let _ = f.flush().await;
                let _ = f.close().await;
            }
            (Inner::Nfs { conn, .. }, Target::Nfs(fh)) => {
                let _ = conn.nfs3_client.commit(&nfs3::COMMIT3args { file: fh.clone(), offset: 0, count: 0 }).await;
            }
            _ => {}
        }
        Ok(self.conn)
    }
}

impl Reader {
    pub async fn read(&mut self, off: u64, len: usize) -> Result<Vec<u8>, String> {
        match (&mut self.conn.inner, &self.target) {
            (Inner::Smb { .. }, Target::Smb(f)) => {
                let mut buf = vec![0u8; len];
                let n = f.read_at(&mut buf, off).await.map_err(|e| format!("Lecture SMB impossible : {e}"))?;
                buf.truncate(n);
                Ok(buf)
            }
            (Inner::Nfs { conn, .. }, Target::Nfs(fh)) => {
                let mut out = Vec::with_capacity(len);
                while out.len() < len {
                    let want = (len - out.len()).min(NFS_BLOCK) as u32;
                    let r = conn
                        .nfs3_client
                        .read(&nfs3::READ3args { file: fh.clone(), offset: off + out.len() as u64, count: want })
                        .await
                        .map_err(|e| format!("NFS : {e}"))?;
                    let ok = nfs_err(r, "lecture")?;
                    out.extend_from_slice(&ok.data);
                    if ok.eof || ok.count == 0 {
                        break;
                    }
                }
                Ok(out)
            }
            _ => Err("Connexion incohérente".into()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Test d'intégration manuel : IPTV_TEST_SMB="hôte[:port]|partage|utilisateur|mot de passe"
    #[tokio::test]
    async fn smb_roundtrip() {
        let Ok(v) = std::env::var("IPTV_TEST_SMB") else { return };
        let p: Vec<&str> = v.split('|').collect();
        let cfg = RemoteCfg { kind: "smb".into(), host: p[0].into(), share: p[1].into(), dir: "IPTV Lecteur/test".into(), user: p[2].into(), pass: p[3].into() };
        let r = Conn::test(&cfg).await;
        println!("{r:?}");
        assert!(r.is_ok(), "{r:?}");
        // gros fichier avec reprise
        let data: Vec<u8> = (0..3_500_000u32).map(|i| (i % 251) as u8).collect();
        let (mut w, _) = Conn::open(&cfg).await.unwrap().writer("big.bin", false).await.unwrap();
        w.write(&data[..2_000_000]).await.unwrap();
        w.finish().await.unwrap();
        let (mut w, size) = Conn::open(&cfg).await.unwrap().writer("big.bin", true).await.unwrap();
        assert_eq!(size, 2_000_000);
        w.write(&data[2_000_000..]).await.unwrap();
        w.finish().await.unwrap();
        let (mut r, size) = Conn::open(&cfg).await.unwrap().reader("big.bin").await.unwrap();
        assert_eq!(size, 3_500_000);
        let back = r.read(1_999_990, 20).await.unwrap();
        assert_eq!(back, data[1_999_990..2_000_010]);
        Conn::open(&cfg).await.unwrap().remove("big.bin").await.unwrap();
    }
}
