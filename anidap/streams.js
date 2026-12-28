
function anidapVerifyPlaylist(url, streamType, headers) {
  if (!url) return false;
  if (streamType !== "hls") return true;
  try {
    var r = JSON.parse(Network.get(url, JSON.stringify(headers || EMBED_HEADERS)) || "{}");
    if (r.status >= 200 && r.status < 300 && String(r.body || "").indexOf("#EXTM3U") !== -1) {
      return true;
    }
    // Accept non-200 only if network layer returned 0 (transient timeout), reject explicit 4xx/5xx dead links
    if (r.status === 400 || r.status === 403 || r.status === 404 || r.status === 410 || r.status >= 500) {
      return false;
    }
  } catch (e) {}
  return true;
}

function normalizeProviderType(key) {
  if (key === "subProviders") return "sub";
  if (key === "dubProviders") return "dub";
  if (key === "hSubProviders" || key === "hsubProviders") return "h-sub";
  if (key === "rawProviders") return "raw";
  var base = String(key).replace(/Providers$/, "");
  return base.replace(/([a-z0-9])([A-Z])/g, "$1-$2").toLowerCase() || String(key).toLowerCase();
}

function resolveTokenUrl(rawUrl, providerId, kind) {
  if (!rawUrl) return "";
  if (rawUrl.indexOf("http://") === 0 || rawUrl.indexOf("https://") === 0) return rawUrl;
  var host = TOKEN_HOSTS[String(providerId || "").toLowerCase()];
  if (!host) return rawUrl;
  if (!/^v1\.[A-Za-z0-9_-]+\.[0-9a-f]{64}$/.test(rawUrl)) return "";
  return host + "/uwu/" + rawUrl + "/" + kind + ".txt";
}

function isThumbnailTrack(tr) {
  if (!tr) return true;
  var kind = String(tr.kind || "").trim();
  var label = String(tr.label || "").trim();
  var lang = String(tr.lang || tr.language || "").trim();
  var url = String(tr.vtt_url || tr.url || "").trim();
  if (/(?:storyboard|thumbnail|thumbs)/i.test(kind) || /(?:storyboard|thumbnail|thumbs)/i.test(label)) return true;
  if (url && /(?:thumbs|thumbnails|sprite|storyboard)(?:[._-][^\/]*)?\.vtt(?:$|[?#])/i.test(url)) return true;
  if (kind.toLowerCase() === "captions" && !label && !lang) return true;
  return false;
}

function inferStreamType(url, declaredType) {
  var t = String(declaredType || "").toLowerCase();
  var u = String(url || "").toLowerCase();
  if (t.indexOf("mpegurl") !== -1 || t === "hls" || u.indexOf(".m3u8") !== -1 || u.indexOf("/master.txt") !== -1 || u.indexOf("deeznuts.txt") !== -1) {
    return "m3u8";
  }
  if (t.indexOf("dash") !== -1 || u.indexOf(".mpd") !== -1) return "mpd";
  if (u.indexOf(".mkv") !== -1) return "mkv";
  if (t.indexOf("mp4") !== -1 || u.indexOf(".mp4") !== -1 || u.indexOf(".m4v") !== -1) return "mp4";
  return "m3u8";
}

function parsePlaylistQualities(url, streamType, headers) {
  var qualities = [];
  try {
    var respRaw = Network.get(url, JSON.stringify(headers));
    var resp = JSON.parse(respRaw || "{}");
    if (resp.status !== 200 || !resp.body) return qualities;
    var body = resp.body;
    if (streamType === "mpd") {
      var reps = body.match(/<Representation\b[^>]*>/gi) || [];
      reps.forEach(function(tag) {
        var hMatch = tag.match(/\bheight="(\d+)"/i);
        if (hMatch) {
          var q = hMatch[1] + "p";
          if (qualities.indexOf(q) === -1) qualities.push(q);
        }
      });
    } else if (body.indexOf("#EXTM3U") !== -1) {
      body.split(/\r?\n/).forEach(function(line) {
        if (line.indexOf("#EXT-X-STREAM-INF:") === 0) {
          var m = line.match(/RESOLUTION=\d+x(\d+)/i);
          if (m) {
            var q = m[1] + "p";
            if (qualities.indexOf(q) === -1) qualities.push(q);
          }
        }
      });
    }
    qualities.sort(function(a, b) { return parseInt(b, 10) - parseInt(a, 10); });
  } catch (e) {}
  return qualities;
}

function parseRequestId(rawId) {
  var parts = String(rawId || "").split("::");
  if (parts.length >= 2) {
    return {
      slug: parts[0],
      epNum: parts[1] || "1",
      anilistId: parts[2] ? parseInt(parts[2], 10) : null
    };
  }
  var lastDash = String(rawId || "").lastIndexOf("-");
  return {
    slug: lastDash > 0 ? rawId.slice(0, lastDash) : rawId,
    epNum: lastDash > 0 ? rawId.slice(lastDash + 1) : "1",
    anilistId: null
  };
}

function emitLive(out, obj) {
  out.push(obj);
  try {
    if (typeof StreamEmitter !== "undefined" && StreamEmitter && typeof StreamEmitter.emit === "function") {
      StreamEmitter.emit(JSON.stringify(obj));
    }
  } catch (e) {}
}

function handleStreamServers(req) {
  var parsed = parseRequestId(req.id || "");
  var slug = parsed.slug;
  var epNum = parsed.epNum;
  var anilistId = parsed.anilistId;
  if (!slug) return [];
  if (!anilistId) {
    try {
      var gql = gqlPost("query ($id: String!) { anime(id: $id) { anilistId } }", { id: slug });
      if (gql.anime && typeof gql.anime.anilistId === "number") anilistId = gql.anime.anilistId;
    } catch (e) {}
  }

  var descriptors = [];
  var categories = {};
  try {
    var srvUrl = CHAD_API + "/servers?id=" + encodeURIComponent(slug) + "&epNum=" + encodeURIComponent(epNum);
    var srvResp = JSON.parse(Network.get(srvUrl, JSON.stringify(EMBED_HEADERS)) || "{}");
    var rawServers = JSON.parse(srvResp.body || "{}");
    Object.keys(rawServers).forEach(function(key) {
      var val = rawServers[key];
      if (!Array.isArray(val)) return;
      var items = val.filter(function(item) { return item && typeof item === "object" && item.id; });
      if (items.length > 0 || key.slice(-9) === "Providers") {
        categories[normalizeProviderType(key)] = items;
      }
    });
  } catch (e) {}

  if (anilistId) {
    try {
      var anmxHeaders = {
        "User-Agent": USER_AGENT,
        "Referer": ANIEMBED_ORIGIN + "/e/" + anilistId + "/" + epNum
      };
      var anmxResp = JSON.parse(Network.get(ANIEMBED_ORIGIN + "/api/anmx/" + anilistId + "/" + encodeURIComponent(epNum), JSON.stringify(anmxHeaders)) || "{}");
      if (anmxResp.status === 200 && anmxResp.body) {
        var anmxJson = JSON.parse(anmxResp.body);
        var epObj = anmxJson.episode || {};
        var epId = epObj.episodeId;
        var layout = epObj.audioLayout;
        if (typeof epId === "number" && epId > 0 && (layout === "sub" || layout === "dub" || layout === "both")) {
          var anmxEntry = { id: "anmx", tip: "Vidcloud", episodeId: epId, audioLayout: layout };
          if (layout === "sub" || layout === "both") {
            categories.sub = (categories.sub || []).filter(function(p) { return p.id !== "anmx"; });
            categories.sub.push(anmxEntry);
          }
          if (layout === "dub" || layout === "both") {
            categories.dub = (categories.dub || []).filter(function(p) { return p.id !== "anmx"; });
            categories.dub.push(anmxEntry);
          }
        }
      }
    } catch (e) {}
  }

  Object.keys(categories).forEach(function(typ) {
    var list = categories[typ] || [];
    list.forEach(function(prov) {
      var pid = String(prov.id || "");
      if (!pid) return;
      descriptors.push({
        slug: slug,
        epNum: epNum,
        typ: typ,
        pid: pid,
        tip: prov.tip ? String(prov.tip).split(",")[0].trim() : "",
        episodeId: typeof prov.episodeId === "number" ? prov.episodeId : null
      });
    });
  });
  return descriptors;
}

function handleStreamResolve(req) {
  var desc = null;
  try {
    desc = typeof req.server === "string" ? JSON.parse(req.server) : req.server;
  } catch (e) { return []; }
  if (!desc || !desc.pid) return [];

  var slug = String(desc.slug || "");
  var epNum = String(desc.epNum || "1");
  var typ = String(desc.typ || "sub");
  var pid = String(desc.pid || "");
  var tip = desc.tip ? (" (" + String(desc.tip).trim() + ")") : "";
  var audioName = typ === "dub" ? "English Dub" : (typ === "h-sub" ? "Hard Sub" : (typ === "raw" ? "Japanese Raw" : "Japanese Sub"));
  var streamHeaders = {
    "Origin": ANIEMBED_ORIGIN,
    "Referer": ANIEMBED_REFERER,
    "User-Agent": USER_AGENT
  };
  var out = [];

  if (pid.toLowerCase() === "anmx" && typeof desc.episodeId === "number") {
    try {
      if (typeof CryptoBridge !== "undefined" && CryptoBridge.resolveAnmx) {
        var anmxArr = JSON.parse(CryptoBridge.resolveAnmx(desc.episodeId) || "[]");
        var entry = Array.isArray(anmxArr) && anmxArr.length > 0 ? anmxArr[0] : null;
        if (!entry) return out;
        var rawSrc = Array.isArray(entry.source) ? entry.source : (entry.source ? [entry.source] : []);
        var matched = rawSrc.map(function(s) {
          return typeof s === "string" ? { src: s, label: "auto", type: "hls" } : s;
        }).filter(function(s) { return s && s.src; });
        var hasLangTags = matched.some(function(s) {
          var lbl = String(s.label || "").toLowerCase();
          return lbl === "sub" || lbl === "dub" || lbl === "both";
        });
        var filtered = matched.filter(function(s) {
          var lbl = String(s.label || "").toLowerCase();
          return !lbl || (lbl !== "sub" && lbl !== "dub" && lbl !== "both") || lbl === typ || lbl === "both";
        });
        if (hasLangTags && filtered.length === 0) filtered = matched;
        var extSubs = [];
        (entry.tracks || []).forEach(function(tr) {
          if (isThumbnailTrack(tr)) return;
          var u = String(tr.vtt_url || tr.url || "").trim();
          if (u) extSubs.push({ label: String(tr.label || "English").trim(), lang: String(tr.lang || tr.language || "en").trim(), url: u });
        });
        filtered.forEach(function(s) {
          var st = inferStreamType(s.src, s.type);
          var qs = parsePlaylistQualities(s.src, st, streamHeaders);
          emitLive(out, {
            nm: "ANMX [" + typ.toUpperCase() + "]" + tip,
            type: st,
            url: s.src,
            headers: streamHeaders,
            qualities: qs.length > 0 ? qs : ["Auto"],
            audios: [audioName],
            audioTag: typ.toUpperCase(),
            subtitles: { embedded: [], external: extSubs }
          });
        });
      }
    } catch (e) {}
    return out;
  }

  var qsParams = "id=" + encodeURIComponent(slug) + "&epNum=" + encodeURIComponent(epNum) + "&type=" + encodeURIComponent(typ) + "&providerId=" + encodeURIComponent(pid);
  var payload = null;
  var hosts = [SOURCES_API, CHAD_API];
  for (var hi = 0; hi < hosts.length; hi++) {
    try {
      var sResp = JSON.parse(Network.get(hosts[hi] + "/sources?" + qsParams, JSON.stringify(EMBED_HEADERS)) || "{}");
      if (sResp.status === 200 && sResp.body) {
        payload = JSON.parse(sResp.body);
        break;
      }
      if (sResp.status && sResp.status < 500) break;
    } catch (e) {}
  }
  if (!payload || !Array.isArray(payload.sources) || payload.sources.length === 0) return out;
  var tracks = [];
  (payload.tracks || []).forEach(function(tr) {
    if (isThumbnailTrack(tr)) return;
    var resolvedSub = resolveTokenUrl(String(tr.url || "").trim(), pid, "asset");
    if (resolvedSub) {
      tracks.push({
        label: String(tr.label || tr.lang || "Subtitles").trim(),
        lang: String(tr.lang || "en").trim(),
        url: resolvedSub
      });
    }
  });
  payload.sources.forEach(function(src) {
    var rawUrl = String((src && src.url) || "").trim();
    if (!rawUrl) return;
    var resolvedUrl = resolveTokenUrl(rawUrl, pid, "master");
    if (!resolvedUrl) return;
    var st = inferStreamType(resolvedUrl, src.type);
    if (!anidapVerifyPlaylist(resolvedUrl, st, streamHeaders)) return;
    var qs = parsePlaylistQualities(resolvedUrl, st, streamHeaders);
    if (qs.length === 0 && src.quality) qs = [String(src.quality)];
    emitLive(out, {
      nm: pid.toUpperCase() + " [" + typ.toUpperCase() + "]" + tip,
      type: st,
      url: resolvedUrl,
      headers: streamHeaders,
      qualities: qs.length > 0 ? qs : ["Auto"],
      audios: [audioName],
      audioTag: typ.toUpperCase(),
      subtitles: { embedded: [], external: tracks }
    });
  });
  return out;
}

function handleStreams(req) {
  var list = handleStreamServers(req);
  var out = [];
  list.forEach(function(desc) {
    var res = handleStreamResolve({ server: desc });
    if (Array.isArray(res)) {
      res.forEach(function(s) { out.push(s); });
    }
  });
  return out;
}
