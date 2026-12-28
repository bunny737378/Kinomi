function handleMeta(req) {
  var parsed = parseTmdbId(req.id, req.type);
  if (!parsed.id) return {};
  var path = parsed.mediaType + "/" + encodeURIComponent(parsed.id) + "?append_to_response=credits,recommendations";
  var detail = tmdbGet(path);
  if (!detail || !detail.id) return {};

  var title = String(detail.title || detail.name || detail.original_title || detail.original_name || "Unknown").trim();
  var poster = tmdbPoster(detail.poster_path);
  var bg = tmdbBackdrop(detail.backdrop_path) || poster;
  var year = extractYear(detail.release_date || detail.first_air_date);
  var score = (typeof detail.vote_average === "number" && detail.vote_average > 0)
    ? detail.vote_average.toFixed(1)
    : null;
  var duration = 0;
  if (typeof detail.runtime === "number" && detail.runtime > 0) duration = detail.runtime;
  else if (Array.isArray(detail.episode_run_time) && detail.episode_run_time.length > 0) duration = detail.episode_run_time[0] || 0;

  var tags = [];
  if (Array.isArray(detail.genres)) {
    detail.genres.forEach(function(g) {
      if (g && g.name) tags.push(String(g.name));
    });
  }

  var actors = [];
  var cast = (detail.credits && Array.isArray(detail.credits.cast)) ? detail.credits.cast : [];
  cast.slice(0, 16).forEach(function(a) {
    if (!a || !a.name) return;
    actors.push({
      name: String(a.name),
      role: a.character ? String(a.character) : "",
      img: a.profile_path ? tmdbPoster(a.profile_path) : ""
    });
  });

  var recs = [];
  var recList = (detail.recommendations && Array.isArray(detail.recommendations.results)) ? detail.recommendations.results : [];
  recList.slice(0, 18).forEach(function(r) {
    var card = toTmdbCard(r, parsed.mediaType, false);
    if (card) recs.push(card);
  });

  return {
    basic: {
      Id: parsed.mediaType + "::" + String(detail.id),
      Title: title,
      Type: parsed.mediaType,
      Img: poster,
      Bg: bg,
      Year: year || 0,
      Score: score || "",
      Duration: duration,
      Status: detail.status ? String(detail.status) : "",
      Plot: String(detail.overview || ""),
      Tags: tags
    },
    actors: actors,
    recommend: recs
  };
}
