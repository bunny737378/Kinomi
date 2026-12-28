function extractMegaPlayOrigin(embedUrl) {
  var m = String(embedUrl || "").match(/^(https?:\/\/[^\/]+)/i);
  return m ? m[1] : "https://megaplay.buzz";
}

function buildSignedCdnUrl(fileUrl, audioType) {
  var url = String(fileUrl || "").trim();
  if (!url) return "";
  var typeParam = (audioType === "dub") ? "dub" : "sub";
  if (/\/master\.m3u8(?:\?|$)/i.test(url) && !/[?&]t=/.test(url)) {
    url += (url.indexOf("?") >= 0 ? "&" : "?") + "t=" + encodeURIComponent(typeParam);
  }
  var km = url.match(/\/([a-f0-9]{32})\/([a-f0-9]{32})\//i);
  if (km && typeof CryptoBridge !== "undefined" && CryptoBridge.hmacSha256B64Url && CryptoBridge.b64UrlEncodeStr) {
    try {
      var exp = Math.floor(Date.now() / 1000) + 90;
      var payload = String(exp) + "|" + km[1].toLowerCase() + "/" + km[2].toLowerCase();
      var p64 = CryptoBridge.b64UrlEncodeStr(payload);
      var sig64 = CryptoBridge.hmacSha256B64Url(MEGAPLAY_TOKEN_SECRET, payload);
      if (p64 && sig64) {
        var tok = p64 + "." + sig64;
        url += (url.indexOf("?") >= 0 ? "&" : "?") + "token=" + encodeURIComponent(tok);
      }
    } catch (e) {}
  }
  return url;
}

function emitLive(out, obj) {
  out.push(obj);
  try {
    if (typeof StreamEmitter !== "undefined" && StreamEmitter && typeof StreamEmitter.emit === "function") {
      StreamEmitter.emit(JSON.stringify(obj));
    }
  } catch (e) {}
}

function resolveMegaPlayEmbed(embedUrl, audioType) {
  var origin = extractMegaPlayOrigin(embedUrl);
  var pageHtml = httpGetText(embedUrl, {
    "User-Agent": USER_AGENT,
    "Referer": ANIYAN_BASE + "/"
  });
  if (!pageHtml) return null;
  var dm = pageHtml.match(/data-id="([^"]+)"/);
  if (!dm || !dm[1]) return null;
  var dataId = dm[1];
  var srcUrl = origin + "/stream/getSources?id=" + encodeURIComponent(dataId) + "&platform=OTHER&st=other";
  var payload = httpGetJson(srcUrl, {
    "User-Agent": USER_AGENT,
    "Referer": embedUrl,
    "X-Requested-With": "XMLHttpRequest",
    "Accept": "application/json, text/plain, */*"
  });
  if (!payload) return null;
  var rawFile = "";
  if (payload.sources && payload.sources.file) {
    rawFile = String(payload.sources.file);
  } else if (Array.isArray(payload.sources) && payload.sources[0] && payload.sources[0].file) {
    rawFile = String(payload.sources[0].file);
  } else if (payload.enc && typeof CryptoBridge !== "undefined" && CryptoBridge.decryptAesCbc) {
    var decStr = CryptoBridge.decryptAesCbc(String(payload.enc), MEGAPLAY_ENC_KEY, MEGAPLAY_ENC_IV);
    if (decStr) {
      try {
        var decObj = JSON.parse(decStr);
        if (decObj && typeof decObj.file === "string") rawFile = decObj.file;
      } catch (e) {}
    }
  }
  if (!rawFile) return null;
  var tracks = [];
  if (Array.isArray(payload.tracks)) {
    payload.tracks.forEach(function(tr) {
      if (!tr || String(tr.kind || "").toLowerCase() === "thumbnails") return;
      var u = String(tr.file || tr.url || "").trim();
      if (!u) return;
      tracks.push({
        label: String(tr.label || "English").trim(),
        lang: String(tr.label || "en").toLowerCase().slice(0, 2),
        url: u
      });
    });
  }
  return {
    url: buildSignedCdnUrl(rawFile, audioType),
    baseKey: rawFile.split("?")[0],
    headers: {
      "User-Agent": USER_AGENT,
      "Origin": origin,
      "Referer": origin + "/"
    },
    tracks: tracks
  };
}

function handleStreamServers(req) {
  var rawId = String(req.id || "").trim();
  if (!rawId) return [];
  var parts = rawId.split("::");
  var slug = parts[0] || "";
  var chapterId = parts[1] || "";
  var sId = parts[2] || "";
  var malId = parts[3] || "";
  var epNum = parts[4] || "1";
  var serverMap = {};
  if (chapterId) {
    var srvResp = httpGetJson(ANIYAN_BASE + "/data/servers?chapter=" + encodeURIComponent(chapterId), {
      "User-Agent": USER_AGENT,
      "Referer": ANIYAN_BASE + "/watch/" + slug,
      "Accept": "application/json"
    });
    if (srvResp && srvResp.servers && typeof srvResp.servers === "object") {
      serverMap = srvResp.servers;
    }
  }
  if (Object.keys(serverMap).length === 0 && malId) {
    var baseSub = "https://megaplay.buzz/stream/mal/" + encodeURIComponent(malId) + "/" + encodeURIComponent(epNum) + "/sub";
    var baseDub = "https://megaplay.buzz/stream/mal/" + encodeURIComponent(malId) + "/" + encodeURIComponent(epNum) + "/dub";
    serverMap = {
      sub: [{ name: "Vidstream-2", link: baseSub }],
      dub: [{ name: "Vidstream-2", link: baseDub }]
    };
  }
  var descriptors = [];
  var seenLinks = {};
  var buckets = ["sub", "dub", "hsub", "raw"];
  Object.keys(serverMap).forEach(function(k) {
    if (buckets.indexOf(k) === -1) buckets.push(k);
  });
  buckets.forEach(function(typ) {
    var list = serverMap[typ];
    if (!Array.isArray(list)) return;
    list.forEach(function(srv) {
      if (!srv || !srv.link) return;
      var link = String(srv.link).trim();
      var key = link + "::" + typ;
      if (seenLinks[key]) return;
      seenLinks[key] = true;
      descriptors.push({
        name: String(srv.name || "Server").trim(),
        link: link,
        typ: typ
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
  if (!desc || !desc.link) return [];
  var typ = String(desc.typ || "sub");
  var srvName = String(desc.name || "Server").trim();
  var audioLabel = typ === "dub" ? "English Dub" : (typ === "raw" ? "Japanese Raw" : "Japanese Sub");
  var resolved = resolveMegaPlayEmbed(String(desc.link).trim(), typ);
  if (!resolved || !resolved.url) return [];
  var out = [];
  emitLive(out, {
    nm: srvName + " [" + typ.toUpperCase() + "]",
    type: "hls",
    url: resolved.url,
    headers: resolved.headers,
    qualities: ["Auto"],
    audios: [audioLabel],
    audioTag: typ.toUpperCase(),
    subtitles: {
      embedded: [],
      external: resolved.tracks || []
    }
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
