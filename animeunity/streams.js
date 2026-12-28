function emitLive(out, obj) {
  out.push(obj);
  try {
    if (typeof StreamEmitter !== "undefined" && StreamEmitter && typeof StreamEmitter.emit === "function") {
      StreamEmitter.emit(JSON.stringify(obj));
    }
  } catch (e) {}
}

function parseQualities(m3u8Url, headers) {
  var qs = [];
  try {
    var resp = httpGetText(m3u8Url, headers);
    if (resp.status >= 200 && resp.status < 300 && resp.body.indexOf("#EXTM3U") !== -1) {
      var re = /RESOLUTION=\d+x(\d+)/gi;
      var m;
      while ((m = re.exec(resp.body)) !== null) {
        var q = m[1] + "p";
        if (qs.indexOf(q) === -1) qs.push(q);
      }
      qs.sort(function(a, b) { return parseInt(b, 10) - parseInt(a, 10); });
    }
  } catch (e) {}
  return qs.length > 0 ? qs : ["Auto"];
}

function extractEmbedUrl(html) {
  var text = String(html || "");
  var m = text.match(/data-page="([^"]+)"/) || text.match(/data-page='([^']+)'/);
  if (m) {
    var page = null;
    try {
      page = JSON.parse(decodeEntities(m[1]));
    } catch (e) {}
    if (page && page.props) {
      var props = page.props;
      var scopes = [props, props.data, props.video, props.episode];
      for (var i = 0; i < scopes.length; i++) {
        var s = scopes[i];
        if (s && typeof s === "object" && s.embedUrl) return String(s.embedUrl);
        if (s && typeof s === "object" && s.embed_url) return String(s.embed_url);
      }
    }
  }

  var im = text.match(/<iframe\b[^>]*src="([^"]*vixcloud[^"]*)"/i);
  if (im) return decodeEntities(im[1]);
  return "";
}

function extractDirectM3u8(text) {
  var m = String(text || "").replace(/\\\//g, "/").match(/https?:\/\/[^\s\"'<>]+\.m3u8[^\s\"'<>]*/i);
  return m ? m[0] : "";
}

function buildVixcloudPlaylistUrl(embedHtml, embedUrl) {
  var direct = extractDirectM3u8(embedHtml);
  if (direct) return direct;

  var sm = String(embedHtml || "").match(/window\.streams\s*=\s*(\[[^\]]*\]);/);
  if (!sm) return "";

  var streams = null;
  try {
    streams = JSON.parse(sm[1]);
  } catch (e) {
    return "";
  }

  var active = null;
  if (Array.isArray(streams)) {
    for (var i = 0; i < streams.length; i++) {
      if (streams[i] && streams[i].active) { active = streams[i]; break; }
    }
    if (!active && streams[0]) active = streams[0];
  }
  if (!active || !active.url) return "";

  var idx = String(embedHtml).indexOf("window.masterPlaylist");
  if (idx === -1) return "";
  var win = String(embedHtml).slice(idx, idx + 500);

  var tokenM = win.match(/'token':\s*'([^']+)'/);
  var expM = win.match(/'expires':\s*'([^']+)'/);
  if (!tokenM || !expM) return "";

  var baseUrl = String(active.url);
  var url = baseUrl + (baseUrl.indexOf("?") >= 0 ? "&" : "?") + "token=" + encodeURIComponent(tokenM[1]) + "&expires=" + encodeURIComponent(expM[1]);

  var asnM = win.match(/'asn':\s*'([^']*)'/);
  if (asnM && asnM[1]) url += "&asn=" + encodeURIComponent(asnM[1]);

  var fhdM = String(embedUrl || "").match(/[?&]canPlayFHD=([^&]*)/);
  if (fhdM && fhdM[1] !== "" && fhdM[1] !== "0") url += "&h=1";

  return url;
}

function resolveVixcloudEmbed(embedUrl) {
  var embedResp = httpGetText(embedUrl, {
    "User-Agent": USER_AGENT,
    "Referer": AU_BASE + "/"
  });
  if (embedResp.status < 200 || embedResp.status >= 300 || !embedResp.body) return null;

  var master = buildVixcloudPlaylistUrl(embedResp.body, embedUrl);
  if (!master) return null;

  var originM = master.match(/^(https?:\/\/[^\/]+)/i);
  var hdrs = {
    "User-Agent": USER_AGENT,
    "Referer": embedUrl
  };
  if (originM) hdrs["Origin"] = originM[1];

  return {
    url: master,
    headers: hdrs,
    qualities: parseQualities(master, hdrs)
  };
}

function handleStreamServers(req) {
  var rawId = String(req.id || "").trim();
  if (!rawId) return [];

  var parts = rawId.split("::");
  var animeId = parts[0] || "";
  var slug = parts[1] || "";
  var episodeId = parts[2] || "";
  if (!animeId || !episodeId) return [];

  var downloads = httpGetJson(AU_BASE + "/api/episodes/" + encodeURIComponent(episodeId) + "/downloads", AU_API_HEADERS);
  if (!Array.isArray(downloads)) return [];

  var descriptors = [];
  var seenLang = {};
  downloads.forEach(function(video) {
    if (!video || video.id === undefined || video.id === null) return;
    if (Array.isArray(video.renditions) && video.renditions.length === 0) return;

    var lang = String(video.language || "jpn").toLowerCase();
    if (seenLang[lang]) return;

    var watchPath = slug ? ("/anime/" + animeId + "-" + slug + "/" + video.id) : ("/anime/" + animeId + "/" + video.id);
    var pageResp = httpGetText(AU_BASE + watchPath);
    if (pageResp.status < 200 || pageResp.status >= 300 || !pageResp.body) return;

    var embedUrl = extractEmbedUrl(pageResp.body);
    if (!embedUrl) return;

    seenLang[lang] = true;
    descriptors.push({
      kind: "vixcloud",
      embed: embedUrl,
      lang: lang,
      videoId: String(video.id)
    });
  });

  return descriptors;
}

function handleStreamResolve(req) {
  var desc = null;
  try {
    desc = typeof req.server === "string" ? JSON.parse(req.server) : req.server;
  } catch (e) {
    return [];
  }
  if (!desc || !desc.embed || desc.kind !== "vixcloud") return [];

  var resolved = resolveVixcloudEmbed(String(desc.embed));
  if (!resolved || !resolved.url) return [];

  var isDub = String(desc.lang || "").toLowerCase() === "ita";
  var out = [];
  emitLive(out, {
    nm: isDub ? "VixCloud [ITA]" : "VixCloud [SUB-ITA]",
    type: "hls",
    url: resolved.url,
    headers: resolved.headers,
    qualities: resolved.qualities,
    audios: [isDub ? "Italian Dub" : "Japanese (Italian Subtitles)"],
    audioTag: isDub ? "ITA" : "SUB-ITA",
    subtitles: { embedded: [], external: [] }
  });
  return out;
}

function handleStreams(req) {
  var list = handleStreamServers(req);
  var out = [];
  var seen = {};
  list.forEach(function(desc) {
    var res = handleStreamResolve({ server: desc });
    if (Array.isArray(res)) {
      res.forEach(function(s) {
        if (s && s.url && !seen[s.url]) {
          seen[s.url] = true;
          out.push(s);
        }
      });
    }
  });
  return out;
}