<p align="center"><img src="logo.jpeg" alt="IPTV Player" width="260"></p>

# IPTV Lecteur

Lecteur IPTV rapide pour **Android, Android TV et Windows**, écrit avec **Rust + Tauri 2** (interface en JavaScript, sans framework).

> ⚠️ **Cette application ne fournit aucun contenu.** Elle sert uniquement à lire des abonnements ou des playlists dont tu disposes légalement.

## Fonctionnalités

- **Connexion** : Xtream Codes (serveur + identifiant + mot de passe) ou playlist M3U (lien ou fichier). Plusieurs profils.
- **Chaînes, films, séries** avec listes virtualisées (fluide même avec des dizaines de milliers d'éléments), recherche globale, tri, favoris.
- **Lecteur** : HLS et MPEG-TS, vitesse, format d'image, pistes audio, sous-titres (fichier .srt / .vtt avec décalage), minuteur de veille, reprise de lecture, reconnexion automatique, saisie du numéro de chaîne, épisode suivant automatique.
- **Guide TV** (XMLTV) : grille horaire, recherche de programmes, rappels, enregistrements programmés, replay (catch-up Xtream).
- **Téléchargements** de films et d'épisodes, enregistrement de chaînes en direct, nombre de téléchargements simultanés réglable.
- **Organisation** : catégories épinglées / masquées / verrouillées, groupes personnalisés, chaînes récentes, appui long (ou OK maintenu à la télécommande).
- **Contrôle parental** : code PIN, catégories verrouillées, masquage des catégories adultes.
- **Catalogue** : fréquence de mise à jour réglable (manuelle à 7 jours), mise à jour en arrière-plan.
- **Descriptions manquantes** : secours automatique par Cinemeta (sans clé) ou par TMDB si tu renseignes ta propre clé API (en français).
- **Sauvegarde / restauration** des profils, réglages, favoris et groupes.
- **Android TV** : navigation à la télécommande (D-pad), interface adaptée, une seule application pour téléphone et TV.

## Télécharger

Les fichiers prêts à l'emploi sont dans les [Releases](../../releases) :

- `IPTV-Lecteur.apk` : Android (arm64 + armv7), téléphone et Android TV.
- `IPTV-Lecteur.exe` : Windows 10/11 (nécessite le composant *WebView2*, déjà présent sur Windows 11).

## Compiler soi-même

Prérequis : Node.js, Rust (stable), et pour Android le JDK 17, le SDK/NDK Android.

```bash
npm install
npm run tauri dev            # version bureau en développement
npx tauri build --no-bundle  # exécutable Windows
npx tauri android build --apk --target aarch64 armv7
```

Pour signer l'APK, crée un fichier `src-tauri/gen/android/keystore.properties` et ta propre clé (`*.keystore`). Ces fichiers sont ignorés par git : **ne les publie jamais**.

## Limites connues

- Les rappels et enregistrements programmés ne fonctionnent que lorsque l'application est ouverte (pas de service Android en arrière-plan).
- Les profils, y compris les mots de passe, sont stockés en clair dans les données locales de l'application.
- Certains fournisseurs bloquent les adresses (erreur 403) selon le pays ou le réseau.

## Crédits

Ce produit utilise l'API TMDB mais n'est ni approuvé ni certifié par TMDB. Les métadonnées de secours proviennent aussi de Cinemeta.
