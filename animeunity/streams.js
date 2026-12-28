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