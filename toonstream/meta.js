function handleMeta(req) {
  var path = String(req.id || "").trim();
  if (!path) return {};
  if (path.charAt(0) !== "/" && path.indexOf("http") !== 0) path = "/" + path;
  var url = absUrl(path, TS_BASE);
  var resp = httpGetText(url);
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return {};
  var html = resp.body;

  var titleM = html.match(/<h1[^>]*class="[^"]*entry-title[^"]*"[^>]*>([\s\S]*?)<\/h1>/i)
    || html.match(/<meta[^>]+property="og:title"[^>]+content="([^"]+)"/i);
  var title = titleM ? stripTags(titleM[1]).replace(/\s*-\s*ToonStream.*$/i, "").replace(/\s*Series\s*$/i, "").trim() : path;

  var posterM = html.match(/<div[^>]*class="[^"]*post-thumbnail[^"]*"[^>]*>[\s\S]{0,300}<img[^>]+src="([^"]+)"/i)
    || html.match(/<meta[^>]+property="og:image"[^>]+content="([^"]+)"/i);
  var poster = posterM ? absUrl(posterM[1], TS_BASE) : "";

  var bgM = html.match(/<img[^>]+class="[^"]*TPostBg[^"]*"[^>]+src="([^"]+)"/i)
    || html.match(/https:\/\/image\.tmdb\.org\/t\/p\/w1280\/[^"'\s<>]+/i);
  var bg = bgM ? absUrl(bgM[1] || bgM[0], TS_BASE) : poster;

  var plotM = html.match(/<div[^>]*class="[^"]*description[^"]*"[^>]*>([\s\S]*?)<\/div>/i)
    || html.match(/<meta[^>]+name="description"[^>]+content="([^"]+)"/i);
  var plot = plotM ? stripTags(plotM[1]) : "";

  var scoreM = html.match(/TMDB<\/span>\s*([0-9.]+)/i);
  var scoreVal = null;
  if (scoreM) {
    var sn = parseFloat(scoreM[1]);
    if (!isNaN(sn) && sn > 0) scoreVal = sn.toFixed(1);
  }

  var yearM = html.match(/<span[^>]*class="[^"]*year[^"]*"[^>]*>(\d{4})<\/span>/i)
    || html.match(/\b(19\d{2}|20[0-3]\d)\b/);
  var yearVal = yearM ? Number(yearM[1]) : null;

  var tags = [];
  var gRe = /<a[^>]+href="[^"]*\/category\/[^"]+"[^>]*>([^<]+)<\/a>/gi;
  var gm;
  while ((gm = gRe.exec(html)) !== null) {
    var gt = stripTags(gm[1]);
    if (gt && gt.length < 30 && tags.indexOf(gt) === -1) {
      tags.push(gt);
      if (tags.length >= 10) break;
    }
  }

  var isMovie = path.indexOf("/movies/") !== -1;
  var recommend = [];
  var cards = parseArticles(html);
  cards.forEach(function(c) {
    if (c.id !== path && recommend.length < 12) {
      recommend.push(c);
    }
  });

  return {
    basic: {
      Id: path,
      Title: title,
      Type: isMovie ? "movie" : "tv",
      Img: poster,
      Bg: bg,
      Year: yearVal,
      Score: scoreVal,
      Duration: null,
      Rating: null,
      Status: null,
      Tags: tags,
      Plot: plot
    },
    actors: [],
    recommend: recommend
  };
}
