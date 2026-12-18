// Use an integer for version numbers
version = 8

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Idlix.png"
    description = "IDLIX (idlixku.com): films, series, anime and Korean, Chinese, Japanese and Thai dramas with Indonesian subtitles, with rows for each and a Networks category (Netflix, HBO, Disney+, tvN, iQIYI and 27 more). To play, IDLIX's own page opens (in CloudStream a window of its own, in StreamLah and SkyStream their own browser) for its countdown and robot check, then the film plays with Indonesian subtitles. Up to 720p"
    authors = listOf("cloudstream-asian")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("Movie", "TvSeries", "AsianDrama", "Anime")

    language = "id"
}
