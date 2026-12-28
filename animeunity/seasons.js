function fetchAllEpisodes(localId) {
  var all = [];
  var start = 1;
  var total = null;
  var guard = 0;

  while (guard < 25) {
    guard++;
    var json = httpGetJson(AU_BASE + "/api/anime/" + encodeURIComponent(localId) + "/episodes?start=" + start, AU_API_HEADERS);
    if (!json || !Array.isArray(json.episodes)) break;

    json.episodes.forEach(function(ep) {
      all.push(ep);
    });

    if (typeof json.total === "number") total = json.total;
    var tab = Number(json.tab_size || 120);
    if (!tab || tab < 1) tab = 120;
    start += tab;

    if (json.episodes.length === 0) break;
    if (total !== null && start > total) break;
  }
  return all;
}

function handleSeasons(req) {
  var path = String(req.id || "").trim();
  var mt = String(req.type || "tv");
  if (!path) return {};

  path = path.replace(/^https?:\/\/[^\/]+/i, "");
  if (path.charAt(0) !== "/") path = "/" + path;

  var localId = animeLocalId(path);
  if (!localId) return {};
  var slug = animeSlug(path);

  var rawEpisodes = fetchAllEpisodes(localId);
  var eps = [];

  rawEpisodes.forEach(function(ep, idx) {
    if (!ep || ep.id === undefined || ep.id === null) return;

    var epNo = parseFloat(ep.number);
    if (isNaN(epNo) || epNo <= 0) epNo = Number(ep.seq_number_start || (idx + 1));

    var hasSub = false;
    var hasDub = false;
    if (Array.isArray(ep.videos)) {
      ep.videos.forEach(function(v) {
        if (!v || v.is_hidden) return;
        if (v.language === "ita") hasDub = true;
        if (v.language === "jpn") hasSub = true;
      });
    }

    var tags = [];
    if (hasSub) tags.push("SUB");
    if (hasDub) tags.push("DUB");
    if (ep.is_filler) tags.push("Filler");

    eps.push({
      ep_no: epNo,
      id: [localId, slug, String(ep.id)].join("::"),
      title: "Episode " + epNo,
      img: "",
      plot: "",
      tags: tags,
      hasSub: hasSub || !hasDub,
      hasDub: hasDub,
      isFiller: !!ep.is_filler
    });
  });

  eps.sort(function(a, b) { return a.ep_no - b.ep_no; });

  if (mt === "movie" && eps.length === 1) {
    eps[0].title = "Full Movie";
  }

  var label = mt === "movie" && eps.length === 1 ? "Full Movie" : ("Episodes 1 - " + eps.length);
  return {
    seasons: [{
      season_no: "1",
      name: "Season 1",
      id: [{ name: label, id: path }]
    }],
    episodes: eps
  };
}