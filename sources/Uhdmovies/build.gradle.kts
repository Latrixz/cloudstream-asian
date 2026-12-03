// Use an integer for version numbers
version = 1

// File links (link gate → driveseed → direct files) are shared with the other sites of this family
// (sources/_mod-common).
extensions.getByName<com.android.build.gradle.BaseExtension>("android")
    .sourceSets.getByName("main").java.srcDir("../_mod-common")

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Uhdmovies.png"
    description = "UHDMovies (uhdmovies.ceo): movies and series in 1080p x264, 1080p 10-bit HEVC and 4K HDR / Dolby Vision, many in dual audio. Plays the site's driveseed files directly; plain 1080p first, 4K last"
    authors = listOf("cloudstream-asian")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("Movie", "TvSeries", "Anime")

    language = "en"
}

dependencies {
    // Provided by the CloudStream app at runtime; needed here only to compile async().
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
