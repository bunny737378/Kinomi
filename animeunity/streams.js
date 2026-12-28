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

function parseWindowStreams(html) {
  var m = String(html || "").match(/window\.streams\s*=\s*(\[[^\]]*\]);/);
  if (!m) return [];
  try {
    var arr = JSON.parse(m[1]);
    return Array.isArray(arr) ? arr : [];
  } catch (e) {
    return [];
  }
}

function parseMasterParams(html) {
  var result = {};
  var pm = String(html || "").match(/window\.masterPlaylist\s*=\s*\{[\s\S]*?params\s*:\s*\{([\s\S]*?)\}/);
  if (!pm) return result;
  var re = /['"]?([A-Za-z_$][\w$]*)['"]?\s*:\s*(['"])(.*?)\2/g;
  var mm;
  while ((mm = re.exec(pm[1])) !== null) {
    if (mm[3]) result[mm[1]] = mm[3];
  }
  return result;
}

function appendMasterParams(baseUrl, params, embedUrl) {
  var url = String(baseUrl || "");
  for (var k in params) {
    if (params[k]) url += (url.indexOf("?") >= 0 ? "&" : "?") + encodeURIComponent(k) + "=" + encodeURIComponent(params[k]);
  }
  var fhdM = String(embedUrl || "").match(/[?&]canPlayFHD=([^&]*)/);
  if (fhdM && fhdM[1] !== "" && fhdM[1] !== "0") {
    url += (url.indexOf("?") >= 0 ? "&" : "?") + "h=1";
  }
  return url;
}

function extractDownloadUrl(html) {
  var m = String(html || "").match(/window\.downloadUrl\s*=\s*['"`]([^'"`]+)['"`]/);
  if (!m || !m[1]) return "";
  return String(m[1]).replace(/\\u0026/g, "&").replace(/&amp;/g, "&").replace(/\\\//g, "/");
}

function resolveVixcloudEmbed(embedUrl, isDub) {
  var out = [];
  var embedResp = httpGetText(embedUrl, {
    "User-Agent": USER_AGENT,
    "Referer": AU_BASE + "/"
  });
  if (embedResp.status < 200 || embedResp.status >= 300 || !embedResp.body) return out;

  var html = embedResp.body;
  var tag = isDub ? "Italian" : "Japanese";
  var audioTag = isDub ? "ITA" : "JPN";
  var audioLabel = isDub ? "Italian Dub" : "Japanese";

  var streams = parseWindowStreams(html);
  if (streams.length > 0) {
    var params = parseMasterParams(html);
    var serverCount = streams.length > 2 ? 2 : streams.length;
    for (var i = 0; i < serverCount; i++) {
      var entry = streams[i];
      if (!entry || !entry.url) continue;
      var playUrl = appendMasterParams(String(entry.url), params, embedUrl);
      var originM = playUrl.match(/^(https?:\/\/[^\/]+)/i);
      var hdrs = { "User-Agent": USER_AGENT, "Referer": embedUrl };
      if (originM) hdrs["Origin"] = originM[1];
      var srvName = entry.name ? String(entry.name) : ("Server" + (i + 1));
      out.push({
        nm: srvName + " [" + tag + "]",
        type: "hls",
        url: playUrl,
        headers: hdrs,
        qualities: parseQualities(playUrl, hdrs),
        audios: [audioLabel],
        audioTag: audioTag,
        subtitles: { embedded: [], external: [] }
      });
    }
  } else {
    var direct = extractDirectM3u8(html);
    if (direct) {
      var dOriginM = direct.match(/^(https?:\/\/[^\/]+)/i);
      var dHdrs = { "User-Agent": USER_AGENT, "Referer": embedUrl };
      if (dOriginM) dHdrs["Origin"] = dOriginM[1];
      out.push({
        nm: "VixCloud [" + tag + "]",
        type: "hls",
        url: direct,
        headers: dHdrs,
        qualities: parseQualities(direct, dHdrs),
        audios: [audioLabel],
        audioTag: audioTag,
        subtitles: { embedded: [], external: [] }
      });
    }
  }

  var downloadUrl = extractDownloadUrl(html);
  if (downloadUrl) {
    out.push({
      nm: "Download [" + tag + "]",
      type: "mp4",
      url: downloadUrl,
      headers: { "User-Agent": USER_AGENT, "Referer": AU_BASE + "/", "Origin": AU_BASE },
      qualities: ["1080p"],
      audios: [audioLabel],
      audioTag: audioTag,
      subtitles: { embedded: [], external: [] }
    });
  }

  return out;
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

  var isDub = String(desc.lang || "").toLowerCase() === "ita";
  var streams = resolveVixcloudEmbed(String(desc.embed), isDub);
  var out = [];
  streams.forEach(function(s) {
    if (s && s.url) emitLive(out, s);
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