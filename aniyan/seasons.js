function handleSeasons(req) {
  var slug = String(req.id || "").trim();
  var mt = String(req.type || "tv");
  var rt = String(req.request_type || "season_info");
  if (!slug) return {};

  var data = httpGetJson(ANIYAN_BASE + "/data/anime?slug=" + encodeURIComponent(slug));
  if (!data || !Array.isArray(data.anime) || data.anime.length === 0) return {};

  var node = data.anime[0];
  var chapters = Array.isArray(node.chapters) ? node.chapters : [];
  var fallbackMal = node.mal_id ? String(node.mal_id) : "";
  var eps = [];

  chapters.forEach(function(ch, idx) {
    if (!ch) return;
    var epNo = Number(ch.chapter_number || (idx + 1));
    if (isNaN(epNo) || epNo <= 0) epNo = idx + 1;
    var cid = ch.id ? String(ch.id) : "";
    var sid = ch.s_id ? String(ch.s_id) : "";
    var malId = ch.mal_id ? String(ch.mal_id) : fallbackMal;
    var hasSub = Number(ch.is_sub || 0) > 0;
    var hasDub = Number(ch.is_dub || 0) > 0;
    var tags = [];
    if (hasSub) tags.push("SUB");
    if (hasDub) tags.push("DUB");
    if (Number(ch.is_filler || 0) === 1) tags.push("Filler");
    var epTitle = String(ch.title || ch.jp_title || ("Episode " + epNo)).trim();
    eps.push({
      ep_no: epNo,
      id: [slug, cid, sid, malId, String(epNo)].join("::"),
      title: mt === "movie" && chapters.length === 1 ? "Full Movie" : epTitle,
      img: "",
      plot: "",
      tags: tags,
      hasSub: hasSub || !hasDub,
      hasDub: hasDub,
      isFiller: Number(ch.is_filler || 0) === 1
    });
  });

  eps.sort(function(a, b) { return a.ep_no - b.ep_no; });
  if (rt === "season_ep_info") {
    return { episodes: eps };
  }
  var label = mt === "movie" ? "Full Movie" : ("Episodes 1 - " + eps.length);
  return {
    seasons: [{
      season_no: "1",
      name: "Season 1",
      id: [{ name: label, id: slug }]
    }],
    episodes: eps
  };
}
