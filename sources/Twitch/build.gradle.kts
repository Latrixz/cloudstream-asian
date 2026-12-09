// Use an integer for version numbers
version = 1

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Twitch.png"
    description = "Twitch (twitch.tv): live esports and gaming in English. Rows for Counter-Strike, Dota 2, VALORANT, League of Legends, Mobile Legends and PUBG Mobile, tournament channels (ESL, PGL, BLAST, Riot and more), search by game or channel, and past broadcasts of offline channels. Up to 1080p60, with Twitch's own ads"
    authors = listOf("cloudstream-asian")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("Live", "TvSeries")

    language = "en"
}

dependencies {
    // Provided by the CloudStream app at runtime; needed here for async().
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
