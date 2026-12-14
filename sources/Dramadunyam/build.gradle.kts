// Use an integer for version numbers
version = 9

// The source itself is shared by every DramaDünyam language (sources/_dramadunyam-common).
extensions.getByName<com.android.build.gradle.BaseExtension>("android")
    .sourceSets.getByName("main").java.srcDir("../_dramadunyam-common")

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Dramadunyam.png"
    description = "Short drama site · DramaDünyam (dramadunyam.com): short dramas from DramaWave, FreeReels, ReelShort, NetShort, GoodShort, FlickReels and 40 more apps, in English, with over 5,000 English-dubbed series. Categories by app with a genre filter, the site's most liked viewer lists, and English subtitles where the app has them. Adds two sources: DramaDünyam Shorts (English) and DramaDünyam Indo (Indonesian subtitles and dubbing)"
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
