// Use an integer for version numbers
version = 3

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Anizone.png"
    description = "AniZone (anizone.to): anime with many audio tracks in one stream (Japanese, English, Spanish, French, German, Arabic, Filipino and more: switch the audio track) and subtitles in dozens of languages"
    authors = listOf("cloudstream-asian")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("Anime", "AnimeMovie", "OVA")

    language = "en"
}
