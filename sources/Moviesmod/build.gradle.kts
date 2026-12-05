// Use an integer for version numbers
version = 2

// File links (link gate → driveseed → direct files) are shared with the other sites of this family
// (sources/_mod-common).
extensions.getByName<com.android.build.gradle.BaseExtension>("android")
    .sourceSets.getByName("main").java.srcDir("../_mod-common")

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Moviesmod.png"
    description = "MoviesMod (moviesmod.free): Hollywood and world movies and web series, many in dual or multi audio (English, Hindi, Korean, Japanese…), in 480p, 720p and 1080p. Plays the site's driveseed files directly"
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

    language = "en"
}

dependencies {
    // Provided by the CloudStream app at runtime; needed here only to compile async().
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
