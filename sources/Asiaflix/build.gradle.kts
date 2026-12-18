// Use an integer for version numbers
version = 4

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Asiaflix.png"
    description = "Asiaflix (asiaflix.net): over 35,000 Asian dramas and films with English subtitles from Korea, China, Japan, Thailand, Taiwan, Hong Kong and the Philippines. Latest updates, trending shows, rows by country, and up to five video servers per episode"
    authors = listOf("cloudstream-asian")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("AsianDrama", "TvSeries", "Movie")

    language = "en"
}

dependencies {
    // Provided by the CloudStream app at runtime; needed here for async().
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
