// Use an integer for version numbers
version = 1

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Kokotv.png"
    description = "KokoTV (kokotv.me)：港剧、香港综艺、电影、粤语配音剧和短剧 · Hong Kong dramas, variety, movies and Cantonese-dubbed series with Chinese subtitles"
    authors = listOf("cloudstream-asian")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("AsianDrama", "Movie", "TvSeries")

    language = "zh"
}
