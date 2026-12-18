mod commands;
mod downloads;
mod storage;
mod epg;
mod m3u;
mod mediainfo;
mod models;
mod provision;
mod proxy;
mod store;
mod keys;
mod tmdb;
mod update;
mod xtream;

use commands::AppState;
use models::{Profile, Settings};
use std::{
    sync::{
        atomic::{AtomicBool, AtomicI64},
        Arc, Mutex, RwLock,
    },
    time::Duration,
};
use tauri::Manager;

pub fn build_client(s: &Settings) -> reqwest::Client {
    reqwest::Client::builder()
        .user_agent(s.user_agent.clone())
        .danger_accept_invalid_certs(s.accept_invalid_certs)
        .connect_timeout(Duration::from_secs(15))
        .tcp_keepalive(Duration::from_secs(30))
        .pool_idle_timeout(Duration::from_secs(60))
        .build()
        .expect("client HTTP")
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_opener::init())
        .setup(|app| {
            let dir = app.path().app_data_dir()?;
            std::fs::create_dir_all(&dir)?;

            let settings: Settings = store::load_json_opt(&dir.join("settings.json")).unwrap_or_default();
            let profiles: Vec<Profile> = store::load_json(&dir.join("profiles.json"));
            let http = Arc::new(RwLock::new(build_client(&settings)));
            let dl = downloads::Manager::new(&dir, http.clone());
            dl.set_app(app.handle().clone());
            dl.set_limit(settings.max_downloads as usize);
            dl.set_remote(settings.remote());

            let proxy_cfg = Arc::new(RwLock::new(proxy::ProxyConfig::from_settings(
                settings.proxy_cache_mb,
                settings.hls_prefetch,
            )));
            let token = uuid::Uuid::new_v4().simple().to_string();
            let port = tauri::async_runtime::block_on(proxy::start(
                http.clone(),
                proxy_cfg.clone(),
                dl.clone(),
                token.clone(),
            ))?;

            app.manage(AppState {
                dir,
                settings: Mutex::new(settings),
                http,
                proxy_cfg,
                profiles: Mutex::new(profiles),
                active: Mutex::new(None),
                dl,
                port,
                token,
                unlocked_until: AtomicI64::new(0),
                epg: Mutex::new(None),
                epg_busy: AtomicBool::new(false),
                provision: Mutex::new(None),
            });

            // rappels et enregistrements programmés : vérifiés toutes les 10 secondes tant que l'appli tourne
            let handle = app.handle().clone();
            tauri::async_runtime::spawn(async move {
                loop {
                    tokio::time::sleep(Duration::from_secs(10)).await;
                    commands::tick(&handle);
                }
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            commands::check_update,
            commands::list_profiles,
            commands::save_profile,
            commands::delete_profile,
            commands::provision_start,
            commands::provision_stop,
            commands::parse_m3u_link,
            commands::connect,
            commands::get_account,
            commands::get_categories,
            commands::get_items,
            commands::search_all,
            commands::locate_live,
            commands::touch_recent,
            commands::set_cat_flag,
            commands::set_item_hidden,
            commands::list_hidden,
            commands::list_groups,
            commands::create_group,
            commands::rename_group,
            commands::delete_group,
            commands::toggle_in_group,
            commands::groups_of,
            commands::pin_status,
            commands::set_pin,
            commands::unlock,
            commands::lock_now,
            commands::clear_history,
            commands::clear_catalog_cache,
            commands::export_backup,
            commands::import_backup,
            commands::epg_status,
            commands::load_epg,
            commands::get_guide,
            commands::search_epg,
            commands::resolve_catchup,
            commands::list_planned,
            commands::add_reminder,
            commands::remove_reminder,
            commands::add_schedule,
            commands::cancel_schedule,
            commands::get_vod_info,
            commands::get_tmdb_info,
            commands::check_tmdb_key,
            commands::check_tvdb_key,
            commands::get_series_info,
            commands::get_epg,
            commands::toggle_favorite,
            commands::save_progress,
            commands::get_progress,
            commands::get_history,
            commands::remove_history,
            commands::resolve_stream,
            commands::check_stream,
            commands::probe_encoder,
            commands::start_download,
            commands::test_storage,
            commands::list_downloads,
            commands::pause_download,
            commands::resume_download,
            commands::remove_download,
            commands::download_play_url,
            commands::get_settings,
            commands::set_settings,
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
