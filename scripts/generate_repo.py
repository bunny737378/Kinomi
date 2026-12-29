#!/usr/bin/env python3
import hashlib
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BASE_RAW = "https://raw.githubusercontent.com/bunny737378/Kinomi/provider"
REPO_URL = f"{BASE_RAW}/pro.json"

# STRICT RANKED ORDER (1 -> 8)
RANKED_PLUGINS = [
    {
        "id": "hdplay4u",
        "name": "HDPlay4u",
        "internalName": "HDPlay4u",
        "language": "hi",
        "tvTypes": ["Movie", "TvSeries"],
        "description": "Hindi, Bollywood, Hollywood, South Indian & Korean movies and multi-season series with parallel HD mirrors",
        "authors": ["Kinomi"],
    },
    {
        "id": "tmdb",
        "name": "TMDB",
        "internalName": "TMDB",
        "language": "en",
        "tvTypes": ["Movie", "TvSeries"],
        "description": "TMDB catalog with full multi-season series support and parallel HD stream servers",
        "authors": ["Kinomi"],
    },
    {
        "id": "ee3",
        "name": "EE3",
        "internalName": "EE3",
        "language": "en",
        "tvTypes": ["Movie"],
        "description": "Curated HD movie streaming with automatic account setup, movie preparation, and multi-language subtitles",
        "authors": ["Kinomi"],
    },
    {
        "id": "sonymx",
        "name": "SonyMx",
        "internalName": "SonyMx",
        "language": "hi",
        "tvTypes": ["Movie", "TvSeries"],
        "description": "Free non-DRM SonyLIV movies and TV shows with HLS/DASH streaming and subtitles (strictly filtered to free content only)",
        "authors": ["Kinomi"],
    },
    {
        "id": "anidap",
        "name": "AniDap",
        "internalName": "AniDap",
        "language": "en",
        "tvTypes": ["Anime", "AnimeMovie"],
        "description": "Fast AniList-powered anime streaming with genuine Sub/Dub episode separation and Vidcloud decryption",
        "authors": ["Kinomi"],
    },
    {
        "id": "aniyan",
        "name": "Aniyan",
        "internalName": "Aniyan",
        "language": "en",
        "tvTypes": ["Anime", "AnimeMovie"],
        "description": "Anime streaming with genuine Sub/Dub episode separation, filler tags, and multi-language subtitles",
        "authors": ["Kinomi"],
    },
    {
        "id": "toonstream",
        "name": "ToonStream",
        "internalName": "ToonStream",
        "language": "hi",
        "tvTypes": ["Movie", "TvSeries", "Anime", "Cartoon"],
        "description": "Hindi dubbed anime, cartoons, animated movies and multi-season series across parallel mirrors",
        "authors": ["Kinomi"],
    },
    {
        "id": "animeunity",
        "name": "AnimeUnity",
        "internalName": "AnimeUnity",
        "language": "it",
        "tvTypes": ["Anime", "AnimeMovie"],
        "description": "Italian Sub & Dub anime archive with paginated episodes and VixCloud HD streams",
        "authors": ["Kinomi"],
    },
]


def main():
    site_plugins = []
    for meta in RANKED_PLUGINS:
        pid = meta["id"]
        manifest_path = os.path.join(ROOT, "plugins", pid, "manifest.json")
        cs3_path = os.path.join(ROOT, "dist", f"{pid}.cs3")
        with open(manifest_path, "r", encoding="utf-8") as mf:
            manifest = json.load(mf)
        version = int(manifest.get("version", 1))
        if not os.path.isfile(cs3_path):
            raise FileNotFoundError(f"Missing compiled plugin: {cs3_path}")
        with open(cs3_path, "rb") as cf:
            data = cf.read()
        sha256_hex = hashlib.sha256(data).hexdigest()

        site_plugins.append({
            "url": f"{BASE_RAW}/dist/{pid}.cs3",
            "status": 1,
            "version": version,
            "apiVersion": 1,
            "name": meta["name"],
            "internalName": meta["internalName"],
            "authors": meta["authors"],
            "description": meta["description"],
            "repositoryUrl": REPO_URL,
            "tvTypes": meta["tvTypes"],
            "language": meta["language"],
            "iconUrl": f"{BASE_RAW}/icons/{pid}.png",
            "fileSize": len(data),
            "fileHash": f"sha256-{sha256_hex}",
        })

    plugins_json_path = os.path.join(ROOT, "plugins.json")
    with open(plugins_json_path, "w", encoding="utf-8") as pf:
        json.dump(site_plugins, pf, indent=2)
        pf.write("\n")

    repo_json_path = os.path.join(ROOT, "pro.json")
    repo_obj = {
        "name": "Kinomi Official",
        "description": "Official Ranked Kinomi CloudStream Providers",
        "manifestVersion": 1,
        "pluginLists": [f"{BASE_RAW}/plugins.json"],
    }
    with open(repo_json_path, "w", encoding="utf-8") as rf:
        json.dump(repo_obj, rf, indent=2)
        rf.write("\n")

    print(f"Generated {plugins_json_path} ({len(site_plugins)} ranked plugins) and {repo_json_path}")


if __name__ == "__main__":
    main()
