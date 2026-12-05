// Use an integer for version numbers
version = 3

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Kickassanime.png"
    description = "KickAssAnime (kaa.lt): anime with English sub and dub (one stream, switch the audio track) and Chinese donghua, 360p to 1080p, with English subtitles"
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

dependencies {
    // Provided by the CloudStream app at runtime; needed here only to compile async().
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
