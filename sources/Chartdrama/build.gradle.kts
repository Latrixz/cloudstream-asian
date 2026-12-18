// Use an integer for version numbers
version = 10

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Chartdrama.png"
    description = "Short drama site · ChartDrama (chartdrama.com, also called FindDrama): vertical short dramas with 1–3 minute episodes from ReelShort, DramaBox, GoodShort, ShortMax and 40 more apps, in English"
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
