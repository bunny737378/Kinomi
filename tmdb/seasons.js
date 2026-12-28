function handleSeasons(req) {
  var parsed = parseTmdbId(req.id, req.type);
  if (!parsed.id) return { seasons: [], episodes: [] };

  if (parsed.mediaType === "movie") {
    var mv = tmdbGet("movie/" + encodeURIComponent(parsed.id));
    var title = (mv && (mv.title || mv.original_title)) ? String(mv.title || mv.original_title) : "Movie";
    return {
      seasons: [{ name: "Movie", season: 1 }],
      episodes: [{
        ep_no: 1,
        id: "movie::" + parsed.id + "::1::1",
        title: title,
        img: mv ? tmdbBackdrop(mv.backdrop_path || mv.poster_path) : "",
        plot: mv ? String(mv.overview || "") : "",
        hasSub: false,
        hasDub: false
      }]
    };
  }

  var tv = tmdbGet("tv/" + encodeURIComponent(parsed.id));
  var seasonsList = (tv && Array.isArray(tv.seasons)) ? tv.seasons : [];
  var realSeasons = seasonsList.filter(function(s) {
    return s && typeof s.season_number === "number" && s.season_number >= 1 && (s.episode_count || 0) > 0;
  });
  if (realSeasons.length === 0) realSeasons = [{ season_number: 1, name: "Season 1" }];

  var episodes = [];
  var counter = 1;
  // Load up to 4 seasons in order so long series stay fast & responsive
  realSeasons.slice(0, 4).forEach(function(sInfo) {
    var sNum = sInfo.season_number;
    var sJson = tmdbGet("tv/" + encodeURIComponent(parsed.id) + "/season/" + sNum);
    var eps = (sJson && Array.isArray(sJson.episodes)) ? sJson.episodes : [];
    eps.forEach(function(ep) {
      if (!ep) return;
      var eNum = typeof ep.episode_number === "number" ? ep.episode_number : counter;
      var prefix = realSeasons.length > 1 ? ("S" + (sNum < 10 ? "0" : "") + sNum + "E" + (eNum < 10 ? "0" : "") + eNum + " • ") : "";
      episodes.push({
        ep_no: counter,
        id: "tv::" + parsed.id + "::" + sNum + "::" + eNum,
        title: prefix + String(ep.name || ("Episode " + eNum)),
        img: ep.still_path ? tmdbPoster(ep.still_path) : (tv ? tmdbBackdrop(tv.backdrop_path) : ""),
        plot: String(ep.overview || ""),
        hasSub: false,
        hasDub: false
      });
      counter++;
    });
  });

  return {
    seasons: [{ name: realSeasons.length > 1 ? ("Seasons 1-" + Math.min(4, realSeasons.length)) : "Season 1", season: 1 }],
    episodes: episodes
  };
}
