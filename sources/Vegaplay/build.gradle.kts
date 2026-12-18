// Use an integer for version numbers
version = 2

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Vegaplay.png"
    description = "VegaPlay (vegaplay.im, by VegaMovies): Bollywood, South Indian and Hollywood movies and web series, plus Korean and British shows, up to 1080p. Many have Hindi, Tamil, Telugu, Malayalam and Kannada audio to choose from in the player, with subtitles. Categories by genre, industry, platform (Netflix, Prime Video, JioHotstar, ZEE5…) and language"
    authors = listOf("cloudstream-asian")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("Movie", "TvSeries")

    language = "hi"
}

dependencies {
    // Provided by the CloudStream app at runtime; needed here for async().
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
