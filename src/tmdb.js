import { api } from "./api.js";

/** Secours TMDB : renvoie { plot, poster, backdrop, rating, year } ou null (pas de clé, rien trouvé, hors-ligne…). */
export async function tmdbFor(kind, item, year, frenchOnly = false) {
  try {
    return (await api.getTmdb(kind, item.name, year || item.year, frenchOnly)) || null;
  } catch {
    return null;
  }
}
