#!/usr/bin/env python3
"""Keep the pinned installation guide in the @csasian Telegram group up to date.

Usage:
  telegram-guide.py post <plugins.json>   post the guide as a new message and pin it (prints the message id)
  telegram-guide.py edit <plugins.json>   edit the existing pinned guide (id in TELEGRAM_GUIDE_MESSAGE_ID)
  telegram-guide.py show <plugins.json>   just print the guide text

Env: TELEGRAM_BOT_TOKEN, TELEGRAM_CHAT (default @csasian), TELEGRAM_GUIDE_MESSAGE_ID (for edit).
The bot can only edit messages it posted itself, and pinning needs the "Pin messages" admin right.
"""
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

REPO = "https://github.com/Latrixz/cloudstream-asian"
REPO_JSON = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/main/repo.json"
SUPPORT = "https://buymeacoffee.com/latrixz"

# Friendly names as shown in CloudStream, and which section each source belongs in.
NAMES = {
    "Olevod": "Olevod", "Kubb": "Kubb", "Mvffm": "Movieffm", "Len": "Len", "Huavod": "Huavod", "Agoys": "Agoys", "Xgshort": "西瓜短剧 XGShort",
    "Ddys": "Ddys", "Duboku": "Duboku", "Xiaobao": "Xiaobao", "Kissasian": "Kissasian",
    "Crackle": "Crackle", "Flixvision": "FlixVision", "Framextv": "FrameXTV",
    "Rivestream": "Rivestream", "Rivo": "Rivo", "Movy": "Movy",
    "Huarw": "华人影院 Huarw", "Nbyy": "泥巴影院 Nbyy", "Haotv": "华视界 Haotv", "Suikan": "随便看 Suikan", "Aigua": "爱瓜TV Aigua", "Ikanbot": "爱看机器人 ikanbot",
    "OneTouchTV": "OneTouchTV Asia", "Kisskh": "Kisskh Asia", "Donghuastream": "Donghuastream CS",
    "AniKoto": "AniKoto CS", "AnimeSuge": "AnimeSuge CS", "Animenosub": "Animenosub CS", "Animepahe": "Animepahe CS", "FourKHDHub": "4KHDHub CS",
    "Trjvod": "唐人街 Trjvod", "Csxyy": "CN影院 Csxyy", "Qwfilm": "七味网 Qwfilm", "Kpkuang": "看片狂人 Kpkuang", "Nangua": "南瓜影视 Nangua", "Ncat": "网飞猫 Ncat", "Kkys": "可可影视 Kkys", "Netflixgc": "奈飞工厂 Netflixgc", "Kankanya": "看看鸭 Kankanya", "Gqc": "共青春影院 Gqc", "Darkvod": "黑夜影院 Darkvod", "Mujizy": "母鸡资源 Mujizy", "Cilixiong": "磁力熊 Cilixiong",
    "Movies321": "321Movies CS", "Cinejoy": "Cinejoy CS", "Dm233": "233动漫 Dm233",
    "StreamPlay": "StreamPlay CS (+ Anime)", "Moviesmod": "MoviesMod CS", "Uhdmovies": "UHDMovies CS", "Vegaplay": "VegaPlay", "Kickassanime": "KickAssAnime CS", "Anizone": "AniZone CS", "Onepace": "One Pace CS", "Zxcstream": "ZXCStream CS", "Reelfren": "ReelFren Shorts", "Chartdrama": "ChartDrama Shorts", "Dramadunyam": "DramaDünyam Shorts", "Idlix": "IDLIX", "DramaExpress": "DramaExpress Shorts", "Twitch": "Twitch", "Asiaflix": "Asiaflix", "DramadunyamEs": "DramaDünyam Español", "DramadunyamPt": "DramaDünyam Português", "DramadunyamTh": "DramaDünyam ไทย", "DramadunyamJa": "DramaDünyam 日本語", "DramadunyamFr": "DramaDünyam Français", "DramadunyamAr": "DramaDünyam العربية", "DramadunyamDe": "DramaDünyam Deutsch", "DramadunyamVi": "DramaDünyam Tiếng Việt", "DramadunyamKo": "DramaDünyam 한국어", "DramadunyamMs": "DramaDünyam Melayu", "DramadunyamRu": "DramaDünyam Русский", "DramadunyamFil": "DramaDünyam Filipino", "DramadunyamHi": "DramaDünyam हिन्दी", "DramadunyamId": "DramaDünyam Indo", "Dramatip": "DramaTip Shorts", "Dramafren": "DramaFren", "Microtv": "MicroTV Shorts", "Nartodrama": "Narto Drama Shorts", "Cdrama": "سي دراما CDrama", "Donghuaar": "عالم الدونغهوا Donghua Realm", "Donghuarabic": "دونغهوا عربي Donghuarabic", "Oploverz": "Oploverz", "Animexin": "AnimeXin", "Shahiidanime": "شاهد أنمي Shahiid Anime", "Animezid": "أنمي زد AnimeZid", "Nekoanime": "NekoAnime",
    "LiveTv": "直播 Live TV", "AsianHome": "CS Asian 首页",
}
ASIAN_DRAMA_EN = {"Kissasian", "OneTouchTV", "Kisskh"}
ANIME = {"AniKoto", "AnimeSuge", "Animenosub", "Animepahe", "Donghuastream", "Dm233", "Donghuaar", "Donghuarabic", "Oploverz", "Animexin", "Shahiidanime", "Animezid", "Nekoanime"}
SPECIAL = {"LiveTv", "AsianHome"}


def sections(plugins):
    zh, asian, en, other, anime = [], [], [], [], []
    for p in sorted(plugins, key=lambda p: p["internalName"].lower()):
        key = p["internalName"]
        if key in SPECIAL:
            continue
        name = NAMES.get(key, p.get("name") or key)
        if key in ANIME:
            anime.append(name)
        elif key in ASIAN_DRAMA_EN:
            asian.append(name)
        elif (p.get("language") or "").startswith("zh"):
            zh.append(name)
        elif (p.get("language") or "").startswith("en"):
            en.append(name)
        else:
            other.append(name)
    keys = {p["internalName"] for p in plugins}
    return zh, asian, en, other, anime, "LiveTv" in keys, "AsianHome" in keys


def guide(plugins):
    zh, asian, en, other, anime, live, home = sections(plugins)
    src = []
    if zh:
        src.append("🇨🇳 " + " · ".join(zh))
    if asian:
        src.append("🌏 " + " · ".join(asian) + " (Asian dramas, English subs)")
    if en:
        src.append("🇬🇧 " + " · ".join(en))
    if anime:
        src.append("🎌 " + " · ".join(anime) + " (anime & 国漫 donghua)")
    if other:
        src.append("🌐 " + " · ".join(other))
    if live:
        src.append("📺 直播 Live TV: free live channels (Asia, US, UK, Australia, India…)")
    if home:
        src.append("🏠 CS Asian 首页: build your own home screen from your sources")
    return "\n".join([
        "📌 CloudStream Asian: Installation Guide | 安装教程",
        REPO,
        "",
        "1️⃣ Install StreamLah | 安装 StreamLah",
        "Free, no ads: Android, Android TV, iPhone, Windows, Mac, Linux.",
        "Download: github.com/Latrixz/streamlah/releases/latest",
        "Step-by-step help for your device: t.me/CSAsianBot?start=install",
        "免费、无广告，支持安卓、安卓电视、iPhone、Windows、Mac、Linux。",
        "按设备查看安装步骤：t.me/CSAsianBot?start=install",
        "",
        "2️⃣ Add our sources | 添加片源",
        "Settings → Add extensions → type the short code: csasian",
        "设置 → 添加扩展 → 输入 csasian",
        "(If the code doesn't work, paste: " + REPO_JSON + ")",
        "",
        f"3️⃣ Install the sources | 安装片源 ({len(plugins)})",
        'Open "CloudStream Asian" → install the ones you want:',
        *src,
        '点开 "CloudStream Asian"，安装你想要的片源。',
        "",
        "4️⃣ Start watching | 开始观看",
        "Open Home: the sources' rows are there. Or search for a show.",
        "打开首页即可看到片源内容，或直接搜索影片。",
        "",
        "🔄 Updates are automatic. No need to reinstall.",
        "更新会自动推送，无需重装。",
        "",
        "☕ Support the project | 支持我们",
        SUPPORT,
        "",
        "❓ A source broken or want a new site? Ask in this chat or send /help.",
        "片源失效或想要新站点？在群里提问或发送 /help。",
    ])


def api(method, **params):
    token = os.environ["TELEGRAM_BOT_TOKEN"]
    data = urllib.parse.urlencode({k: (json.dumps(v) if isinstance(v, (dict, list, bool)) else v) for k, v in params.items()}).encode()
    try:
        with urllib.request.urlopen(f"https://api.telegram.org/bot{token}/{method}", data=data, timeout=30) as r:
            return json.load(r)
    except urllib.error.HTTPError as e:
        return json.load(e)


def main():
    mode, path = sys.argv[1], sys.argv[2]
    with open(path) as f:
        # Adult (NSFW) sources stay out of the guide; they're listed in the separate Triplex repo.
        plugins = [p for p in json.load(f) if "NSFW" not in (p.get("tvTypes") or [])]
    text = guide(plugins)
    chat = os.environ.get("TELEGRAM_CHAT", "@csasian")
    if mode == "show":
        print(text)
        return
    if mode == "post":
        r = api("sendMessage", chat_id=chat, text=text, link_preview_options={"url": REPO, "prefer_large_media": True})
        print("send:", r.get("ok"), r.get("description", ""))
        if r.get("ok"):
            mid = r["result"]["message_id"]
            print("GUIDE_MESSAGE_ID", mid)
            p = api("pinChatMessage", chat_id=chat, message_id=mid, disable_notification=True)
            print("pin:", p.get("ok"), p.get("description", ""))
        return
    if mode == "edit":
        mid = os.environ.get("TELEGRAM_GUIDE_MESSAGE_ID")
        if not mid:
            print("No TELEGRAM_GUIDE_MESSAGE_ID; skipping guide update.")
            return
        r = api("editMessageText", chat_id=chat, message_id=int(mid), text=text,
                link_preview_options={"url": REPO, "prefer_large_media": True})
        desc = r.get("description", "")
        if r.get("ok") or "not modified" in desc:
            print("guide:", "updated" if r.get("ok") else "already current")
        else:
            print("guide edit failed:", desc)


if __name__ == "__main__":
    main()
