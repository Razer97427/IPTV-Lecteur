import { api } from "./api.js";

/** Secours TMDB : renvoie { plot, poster, backdrop, rating, year } ou null (pas de clé, rien trouvé, hors-ligne…). */
export async function tmdbFor(kind, item, year) {
  try {
    return (await api.getTmdb(kind, item.name, year || item.year)) || null;
  } catch {
    return null;
  }
}
