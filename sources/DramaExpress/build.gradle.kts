// Use an integer for version numbers
version = 6

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/DramaExpress.png"
    description = "Short drama site · DramaExpress (dramaexpress.net): over 140,000 English short dramas from ShortTV, NetShort, MyDramaWave, BlinkDrama, DramaBox, GoodShort, ReelShort and 100+ more apps. Categories by genre and by app, up to 1080p, English subtitles where the app has them"
    authors = listOf("cloudstream-asian")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("TvSeries", "AsianDrama")

    language = "en"
}

dependencies {
    // Provided by the CloudStream app at runtime; needed here for async().
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
