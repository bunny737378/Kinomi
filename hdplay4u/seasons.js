function handleSeasons(req) {
  var parsed = hd4uParseId(req.id, req.type);
  if (!parsed.id || parsed.mediaType !== "tv") return [];

  var info = hd4uGetJson(HD4U_ORIGIN + "/series/" + encodeURIComponent(parsed.id) + "?info=1", HD4U_HEADERS);
  if (!Array.isArray(info) || !Array.isArray(info[19])) return [];

  var fallbackStill = hd4uImg(info[13] || info[12], true);
  var seasonsRaw = info[19];
  var out = [];
  for (var i = 0; i < seasonsRaw.length; i++) {
    var sr = seasonsRaw[i];
    if (!Array.isArray(sr)) continue;
    var sNum = parseInt(sr[0], 10);
    if (isNaN(sNum) || sNum < 1) sNum = i + 1;
    var sName = String(sr[1] || ("Season " + sNum));
    var epCount = parseInt(sr[5], 10) || 0;
    var epListRaw = Array.isArray(sr[7]) ? sr[7] : [];
    var episodes = [];

    if (epListRaw.length > 0) {
      for (var j = 0; j < epListRaw.length; j++) {
        var er = epListRaw[j];
        if (!Array.isArray(er)) continue;
        var eNum = parseInt(er[0], 10) || (j + 1);
        episodes.push({
          id: "tv::" + parsed.id + "::" + sNum + "::" + eNum,
          ep: eNum,
          name: String(er[1] || ("Episode " + eNum)),
          overview: String(er[2] || ""),
          runtime: parseInt(er[3], 10) || 0,
          img: er[4] ? hd4uImg(er[4], true) : fallbackStill
        });
      }
    } else {
      for (var k = 1; k <= epCount; k++) {
        episodes.push({
          id: "tv::" + parsed.id + "::" + sNum + "::" + k,
          ep: k,
          name: "Episode " + k,
          overview: "",
          runtime: 0,
          img: fallbackStill
        });
      }
    }

    if (episodes.length > 0) {
      out.push({
        season: sNum,
        name: sName,
        episodes: episodes
      });
    }
  }
  return out;
}
