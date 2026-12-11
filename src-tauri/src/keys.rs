//! Clés API intégrées à l'application (facultatif).
//!
//! Colle TA clé entre les guillemets, puis recompile. Laisse vide pour ne rien intégrer :
//! l'app utilise alors Cinemeta (sans clé), ou la clé saisie par l'utilisateur dans Réglages.
//!
//! ⚠️ Une clé écrite ici est lisible par quiconque récupère l'application ou le dépôt GitHub.
//! Utilise uniquement une clé qui t'appartient (themoviedb.org → Paramètres → API).

/// Clé TMDB v3 (32 caractères hexadécimaux) ou jeton « Read Access Token » v4 (commence par « eyJ »).
/// Une clé saisie dans Réglages → Descriptions & affiches reste prioritaire sur celle-ci.
pub const TMDB_KEY: &str = "431a8708161bcd1f1fbe7536137e61ed";

/// Clé TVDB v4 (thetvdb.com → compte → API → « Create API key »). Une clé saisie dans Réglages reste prioritaire.
pub const TVDB_KEY: &str = "d00d9ecb-a9d0-4860-958a-74b14a041405";
