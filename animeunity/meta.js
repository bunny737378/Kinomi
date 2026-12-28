function isAnimeLike(obj) {
  if (!obj || typeof obj !== "object") return false;
  var t = obj.title || obj.title_it || obj.title_ja;
  return typeof t === "string" && !!t && !!(obj.images || obj.slug || obj.genres || obj.synopsis || obj.description || obj.year !== undefined);
}

function findAnimeInDataPage(html) {
  var m = String(html || "").match(/data-page="([^"]+)"/) || String(html || "").match(/data-page='([^']+)'/);
  if (!m) return null;

  var page = null;
  try {
    page = JSON.parse(decodeEntities(m[1]));
  } catch (e) {
    return null;
  }

  var props = page && page.props ? page.props : page;
  if (!props || typeof props !== "object") return null;

  var direct = [props.anime, props.animeData, props.anime_data, props.series, props.data && props.data.anime];
  for (var i = 0; i < direct.length; i++) {
    if (isAnimeLike(direct[i])) return direct[i];
  }

  var queue = [props];
  var guard = 0;
  while (queue.length > 0 && guard < 80) {
    guard++;
    var cur = queue.shift();
    if (!cur || typeof cur !== "object") continue;
    if (isAnimeLike(cur)) return cur;
    for (var k in cur) {
      var v = cur[k];
      if (v && typeof v === "object") queue.push(v);
    }
  }
  return null;
}

function handleMeta(req) {
  var path = String(req.id || "").trim();
  if (!path) return {};
  path = path.replace(/^https?:\/\/[^\/]+/i, "");
  if (path.charAt(0) !== "/") path = "/" + path;

  var resp = httpGetText(absUrl(path, AU_BASE));
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return {};
  var html = resp.body;
  var node = findAnimeInDataPage(html) || {};

  var h1M = html.match(/<h1[^>]*>([\s\S]*?)<\/h1>/i);
  var h1Title = h1M ? stripTags(h1M[1]) : "";

  var ogTitleM = html.match(/<meta[^>]+property="og:title"[^>]+content="([^"]+)"/i) || html.match(/<meta[^>]+content="([^"]+)"[^>]+property="og:title"/i);
  var ogTitle = ogTitleM ? decodeEntities(ogTitleM[1]).replace(/\s*-\s*AnimeUnity.*$/i, "").replace(/\s+Streaming SUB ITA.*$/i, "").trim() : "";

  var title = String(node.title || node.title_it || h1Title || ogTitle || path).trim();

  var ogImgM = html.match(/<meta[^>]+property="og:image"[^>]+content="([^"]+)"/i) || html.match(/<meta[^>]+content="([^"]+)"[^>]+property="og:image"/i);
  var ogImg = ogImgM ? absUrl(decodeEntities(ogImgM[1]), AU_BASE) : "";
  var poster = node.images && node.images.poster ? String(node.images.poster) : ogImg;
  var bg = node.images && (node.images.banner || node.images.cover) ? String(node.images.banner || node.images.cover) : (ogImg || poster);

  var descM = html.match(/<meta[^>]+name="description"[^>]+content="([^"]+)"/i) || html.match(/<meta[^>]+property="og:description"[^>]+content="([^"]+)"/i);
  var plot = stripTags(node.synopsis || node.description || node.plot || "");
  if (!plot && descM) plot = decodeEntities(descM[1]).trim();

  var tags = [];
  var genreList = Array.isArray(node.genres) ? node.genres : (Array.isArray(node.tags) ? node.tags : []);
  genreList.forEach(function(g) {
    var gt = "";
    if (typeof g === "string") gt = g;
    else if (g && typeof g === "object") gt = String(g.name || g.title || "");
    gt = gt.trim();
    if (gt && gt.length < 40 && tags.indexOf(gt) === -1) tags.push(gt);
  });
  if (tags.length === 0) {
    var gRe = /<a\b[^>]*href="[^"]*genre[^"]*"[^>]*>([\s\S]*?)<\/a>/gi;
    var gm;
    while ((gm = gRe.exec(html)) !== null) {
      var gt2 = stripTags(gm[1]);
      if (gt2 && gt2.length >= 2 && gt2.length < 30 && tags.indexOf(gt2) === -1) {
        tags.push(gt2);
        if (tags.length >= 10) break;
      }
    }
  }

  var yearVal = null;
  if (typeof node.year === "number" && node.year > 1900) {
    yearVal = node.year;
  } else {
    var yHref = html.match(/year_from=(\d{4})/);
    var yLabel = html.match(/Anno[\s\S]{0,300}?((?:19|20)\d{2})/i);
    if (yHref) yearVal = Number(yHref[1]);
    else if (yLabel) yearVal = Number(yLabel[1]);
  }

  var scoreVal = null;
  if (node.score !== undefined && node.score !== null) scoreVal = formatScore10(node.score);
  if (!scoreVal) {
    var sLabel = html.match(/Valutazione[\s\S]{0,250}?(\d{1,2})[.,](\d{1,2})/i);
    if (sLabel) scoreVal = formatScore10(sLabel[1] + "." + sLabel[2]);
  }

  var durationVal = null;
  if (typeof node.episode_runtime === "number") durationVal = node.episode_runtime;
  else if (typeof node.duration === "number") durationVal = node.duration;
  else {
    var dM = html.match(/Durata[\s\S]{0,200}?(\d{1,4})\s*min/i);
    if (dM) durationVal = Number(dM[1]);
  }

  var statusVal = null;
  var rawStatus = String(node.default_status || node.status || "").toLowerCase();
  if (rawStatus.indexOf("ongoing") !== -1 || rawStatus.indexOf("releasing") !== -1) statusVal = "Ongoing";
  else if (rawStatus.indexOf("completed") !== -1 || rawStatus.indexOf("finished") !== -1) statusVal = "Completed";
  else if (/In corso/i.test(html)) statusVal = "Ongoing";
  else if (/Completato/i.test(html)) statusVal = "Completed";

  var recommend = [];
  parseCards(html).forEach(function(c) {
    if (c.id !== path && recommend.length < 12) recommend.push(c);
  });

  return {
    basic: {
      Id: path,
      AnilistId: typeof node.anilistId === "number" ? node.anilistId : (typeof node.anilist_id === "number" ? node.anilist_id : null),
      Title: title,
      Type: isMovieType(node.type || "") ? "movie" : "tv",
      Img: poster,
      Bg: bg,
      Year: yearVal,
      Score: scoreVal,
      Duration: durationVal,
      Rating: null,
      Status: statusVal,
      Tags: tags,
      Plot: plot
    },
    actors: [],
    recommend: recommend
  };
}