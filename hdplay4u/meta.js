function handleMeta(req) {
  var parsed = hd4uParseId(req.id, req.type);
  if (!parsed.id) return {};

  if (parsed.mediaType === "tv") {
    var info = hd4uGetJson(HD4U_ORIGIN + "/series/" + encodeURIComponent(parsed.id) + "?info=1", HD4U_HEADERS);
    if (!Array.isArray(info) || info.length < 15) return {};
    var title = String(info[2] || "Unknown").trim();
    var overview = String(info[4] || "").trim();
    var yearStr = String(info[6] || info[5] || "").slice(0, 4);
    var year = parseInt(yearStr, 10) || 0;
    var scoreVal = typeof info[8] === "number" && info[8] > 0 ? (info[8] / 10).toFixed(1) : "";
    var tags = Array.isArray(info[9]) ? info[9].map(function(g) { return String(g); }) : [];
    var poster = hd4uImg(info[12], false);
    var bg = hd4uImg(info[13], true) || poster;
    var actors = [];
    if (Array.isArray(info[14])) {
      for (var i = 0; i < info[14].length; i++) {
        actors.push({ name: String(info[14][i]), role: "Cast", img: "" });
      }
    }
    return {
      basic: {
        Id: "tv::" + parsed.id,
        Title: title,
        Type: "tv",
        Img: poster,
        Bg: bg,
        Year: year,
        Score: scoreVal,
        Duration: 0,
        Status: String(info[5] || ""),
        Plot: overview,
        Tags: tags
      },
      actors: actors,
      recommend: []
    };
  }

  // Movie meta from /watch/<imdb> window.__PA_PLAY__
  var res = hd4uGetText(HD4U_ORIGIN + "/watch/" + encodeURIComponent(parsed.id), HD4U_HEADERS);
  if (res.status < 200 || res.status >= 300 || !res.body) return {};
  var pa = hd4uParsePaPlay(res.body);
  if (!pa) return {};
  var mv = pa.movie || {};
  var it = pa.item || {};
  var mTitle = String(mv.title || it.title || "Unknown").trim();
  var posterUrl = String(mv.poster_url || it.poster || "");
  var bgUrl = String(mv.cover_url || it.cover || posterUrl);
  var relDate = String(mv.release_date || it.release_date || "");
  var mYear = parseInt(relDate.slice(0, 4), 10) || 0;
  var mScore = typeof it.vote_average === "number" && it.vote_average > 0 ? it.vote_average.toFixed(1) : "";
  var mDur = typeof mv.runtime_minutes === "number" ? mv.runtime_minutes : (typeof it.runtime_minutes === "number" ? it.runtime_minutes : 0);
  var mTags = Array.isArray(it.categories) ? it.categories.map(function(c) { return String(c); }) : [];
  var mActors = [];
  if (Array.isArray(it.cast)) {
    for (var c = 0; c < it.cast.length && c < 16; c++) {
      var a = it.cast[c];
      if (typeof a === "string") mActors.push({ name: a, role: "Cast", img: "" });
      else if (a && a.name) mActors.push({ name: String(a.name), role: String(a.character || ""), img: hd4uImg(a.profile_path, false) });
    }
  }
  return {
    basic: {
      Id: "movie::" + parsed.id,
      Title: mTitle,
      Type: "movie",
      Img: posterUrl,
      Bg: bgUrl,
      Year: mYear,
      Score: mScore,
      Duration: mDur,
      Status: it.age_rating ? String(it.age_rating) : "",
      Plot: String(mv.overview || it.overview || ""),
      Tags: mTags
    },
    actors: mActors,
    recommend: []
  };
}
