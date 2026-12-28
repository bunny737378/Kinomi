function parseEpisodesFromHtml(html) {
  var eps = [];
  var seen = {};
  var re = /<article[^>]*episodes[^>]*>[\s\S]*?<\/article>/gi;
  var m;
  while ((m = re.exec(html)) !== null) {
    var blk = m[0];
    var hrefM = blk.match(/href="([^"]*\/episode\/[^"]+)"/i);
    if (!hrefM) continue;
    var epPath = hrefM[1].replace(/^https?:\/\/[^\/]+/i, "").trim();
    if (!epPath || seen[epPath]) continue;
    seen[epPath] = true;

    var imgM = blk.match(/<img[^>]+(?:data-src|src)="([^"]+)"/i);
    var numM = epPath.match(/(\d+)x(\d+)/i);
    var epNo = numM ? Number(numM[2]) : (eps.length + 1);
    var titleM = blk.match(/<h[23][^>]*class="[^"]*entry-title[^"]*"[^>]*>([\s\S]*?)<\/h[23]>/i);
    var epTitle = titleM ? stripTags(titleM[1]) : ("Episode " + epNo);
    eps.push({
      ep_no: epNo,
      id: epPath,
      title: epTitle,
      img: imgM ? absUrl(imgM[1], TS_BASE) : "",
      plot: "",
      tags: ["SUB", "DUB"],
      hasSub: false,
      hasDub: false,
      isFiller: false
    });
  }

  if (eps.length === 0) {
    var lr = /href="([^"]*\/episode\/[^"]+)"/gi;
    var lm;
    while ((lm = lr.exec(html)) !== null) {
      var p = lm[1].replace(/^https?:\/\/[^\/]+/i, "").trim();
      if (!p || seen[p]) continue;
      seen[p] = true;
      var nm = p.match(/(\d+)x(\d+)/i);
      var en = nm ? Number(nm[2]) : (eps.length + 1);
      eps.push({
        ep_no: en,
        id: p,
        title: "Episode " + en,
        img: "",
        plot: "",
        tags: [],
        hasSub: false,
        hasDub: false,
        isFiller: false
      });
    }
  }

  eps.sort(function(a, b) { return a.ep_no - b.ep_no; });
  return eps;
}

function handleSeasons(req) {
  var path = String(req.id || "").trim();
  var mt = String(req.type || "tv");
  var rt = String(req.request_type || "season_info");
  if (!path) return {};

  if (rt === "season_ep_info") {
    var epUrl = absUrl(path, TS_BASE);
    var epResp = httpGetText(epUrl);
    return { episodes: parseEpisodesFromHtml(epResp.body) };
  }

  if (mt === "movie" || path.indexOf("/movies/") !== -1) {
    return {
      seasons: [{
        season_no: "1",
        name: "Full Movie",
        id: [{ name: "Full Movie", id: path }]
      }],
      episodes: [{
        ep_no: 1,
        id: path,
        title: "Full Movie",
        img: "",
        plot: "",
        tags: ["DUB"],
        hasSub: false,
        hasDub: false,
        isFiller: false
      }]
    };
  }

  var resp = httpGetText(absUrl(path, TS_BASE));
  if (resp.status < 200 || resp.status >= 300 || !resp.body) return {};
  var html = resp.body;

  var seasons = [];
  var seenSeason = {};
  var sRe = /data-season="(\d+)"[^>]*data-url="([^"]+)"/gi;
  var sm;
  while ((sm = sRe.exec(html)) !== null) {
    var sNo = sm[1];
    var sUrl = sm[2];
    if (seenSeason[sNo]) continue;
    seenSeason[sNo] = true;
    seasons.push({
      season_no: sNo,
      name: "Season " + sNo,
      id: [{ name: "Season " + sNo, id: sUrl }]
    });
  }

  var eps = parseEpisodesFromHtml(html);
  if (seasons.length === 0) {
    seasons.push({
      season_no: "1",
      name: "Season 1",
      id: [{ name: "Episodes 1 - " + (eps.length || 1), id: path }]
    });
  }
  return { seasons: seasons, episodes: eps };
}
