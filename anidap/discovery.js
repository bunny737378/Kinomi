function handleHome(req) {
  var cid = req.id || "trending";
  var pageNum = parseInt(req.page || "1", 10);
  if (isNaN(pageNum) || pageNum < 1) pageNum = 1;
  var limit = 30;
  var offset = (pageNum - 1) * limit;
  var isSpotlight = cid === "slug-trending" || cid === "spotlight";

  try {
    var filter = { statusIn: ["RELEASING", "FINISHED"], episodeCountMin: 1, isAdult: false };
    var sortField = "TRENDING";
    if (cid === "airing" || cid === "recents" || cid === "slug-recents") {
      filter = { statusIn: ["RELEASING"], episodeCountMin: 1, isAdult: false };
      sortField = "UPDATED_AT";
    } else if (cid === "popular" || cid === "top-airing" || cid === "slug-top-airing") {
      sortField = "POPULARITY";
    } else if (cid === "movies") {
      filter = { formatIn: ["MOVIE"], statusIn: ["FINISHED", "RELEASING"], episodeCountMin: 1, isAdult: false };
      sortField = "AVERAGE_SCORE";
    } else if (cid === "top-rated") {
      sortField = "AVERAGE_SCORE";
    } else if (cid === "completed") {
      filter = { statusIn: ["FINISHED"], episodeCountMin: 1, isAdult: false };
      sortField = "POPULARITY";
    } else if (cid === "newest") {
      filter = { statusIn: ["RELEASING", "FINISHED"], episodeCountMin: 1, isAdult: false };
      sortField = "UPDATED_AT";
    } else if (isSpotlight) {
      limit = 12;
      offset = (pageNum - 1) * limit;
      sortField = "TRENDING";
    }

    var query = [
      "query CatalogAnime($filter: AnimeCatalogFilterInput, $sort: [AnimeSortInput!], $limit: Int!, $offset: Int!) {",
      "  catalogAnime(filter: $filter, sort: $sort, limit: $limit, offset: $offset) {",
      "    totalCount",
      "    hasNextPage",
      "    items {",
      CARD_FIELDS,
      "    }",
      "  }",
      "}"
    ].join("\n");

    var data = gqlPost(query, {
      filter: filter,
      sort: [{ field: sortField, direction: "DESC" }],
      limit: limit,
      offset: offset
    });

    var block = data.catalogAnime || {};
    var items = Array.isArray(block.items) ? block.items : [];
    var out = [];
    items.forEach(function(node) {
      var card = toCardItem(node, isSpotlight);
      if (card) out.push(card);
    });

    return {
      data: out,
      hasNext: !!block.hasNextPage,
      nextpage: block.hasNextPage ? String(pageNum + 1) : ""
    };
  } catch (e) {
    return { data: [], hasNext: false, nextpage: "" };
  }
}

function handleSearch(req) {
  var mode = req.request_type || "allsearch";
  var sk = (req.searchKey || "").trim();
  var pageNum = parseInt(req.page || "1", 10);
  if (isNaN(pageNum) || pageNum < 1) pageNum = 1;
  if (!sk) return { data: [], hasNext: false, nextpage: "" };

  var limit = mode === "qsearch" ? 10 : 24;
  var offset = (pageNum - 1) * limit;

  try {
    var query = [
      "query SearchAnime($query: String!, $limit: Int!, $offset: Int!) {",
      "  searchAnime(query: $query, limit: $limit, offset: $offset, includeAdult: false) {",
      "    totalCount",
      "    hasNextPage",
      "    items {",
      CARD_FIELDS,
      "    }",
      "  }",
      "}"
    ].join("\n");

    var data = gqlPost(query, { query: sk, limit: limit, offset: offset });
    var block = data.searchAnime || {};
    var items = Array.isArray(block.items) ? block.items : [];

    if (mode === "qsearch") {
      var quickOut = [];
      items.forEach(function(node) {
        var card = toCardItem(node, false);
        if (card) quickOut.push(card);
      });
      return { data: quickOut, hasNext: false, nextpage: "" };
    }

    var out = [];
    items.forEach(function(node) {
      var card = toCardItem(node, false);
      if (card) out.push(card);
    });
    return {
      data: out,
      hasNext: !!block.hasNextPage,
      nextpage: block.hasNextPage ? String(pageNum + 1) : ""
    };
  } catch (e) {
    return { data: [], hasNext: false, nextpage: "" };
  }
}
