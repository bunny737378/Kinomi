function handleMeta(req) {
  var id = String(req.id || "").trim();
  if (!id) return {};

  var json = ee3GetJson(EE3_ORIGIN + "/movies/" + encodeURIComponent(id) + "/__data.json", true);
  var decoded = ee3DecodePageNode(json, 2);
  if (!decoded || !decoded.movie) return {};

  var movie = decoded.movie;
  var td = movie.tmdb_data || {};
  var title = String(td.title || movie.title || "Unknown").trim();
  var poster = ee3Poster(td.poster_path || movie.poster_path);
  var bg = ee3Backdrop(td.backdrop_path || movie.backdrop_path) || poster;
  var year = ee3Year(td.release_date || movie.release_date) || 0;
  var vote = typeof td.vote_average === "number" ? td.vote_average : 0;
  var score = vote > 0 ? vote.toFixed(1) : "";
  var duration = typeof td.runtime === "number" && td.runtime > 0 ? td.runtime : (typeof movie.runtime === "number" ? movie.runtime : 0);

  var tags = [];
  if (Array.isArray(td.genres)) {
    for (var g = 0; g < td.genres.length; g++) {
      if (td.genres[g] && td.genres[g].name) {
        tags.push(String(td.genres[g].name));
      }
    }
  }

  var actors = [];
  var creditsObj = null;
  if (decoded.credits && typeof decoded.credits === "object") {
    creditsObj = decoded.credits;
  } else if (movie.credits && typeof movie.credits === "string") {
    try { creditsObj = JSON.parse(movie.credits); } catch (e) {}
  }
  var castList = (creditsObj && Array.isArray(creditsObj.cast)) ? creditsObj.cast : (Array.isArray(decoded.credits) ? decoded.credits : []);
  var limit = castList.length < 16 ? castList.length : 16;
  for (var i = 0; i < limit; i++) {
    var a = castList[i];
    if (!a || !a.name) continue;
    actors.push({
      name: String(a.name),
      role: a.character ? String(a.character) : "",
      img: a.profile_path ? ee3Poster(a.profile_path) : ""
    });
  }

  var statusLabel = (decoded.status && decoded.status.state === "ready")
    ? ("Ready" + (decoded.status.quality ? (" • " + decoded.status.quality) : ""))
    : (td.status ? String(td.status) : "");

  return {
    basic: {
      Id: String(movie.id || id),
      Title: title,
      Type: "movie",
      Img: poster,
      Bg: bg,
      Year: year,
      Score: score,
      Duration: duration,
      Status: statusLabel,
      Plot: String(td.overview || ""),
      Tags: tags
    },
    actors: actors,
    recommend: []
  };
}
