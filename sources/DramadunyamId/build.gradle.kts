// Use an integer for version numbers
version = 2

// The source itself is shared by every DramaDünyam language (sources/_dramadunyam-common).
extensions.getByName<com.android.build.gradle.BaseExtension>("android")
    .sourceSets.getByName("main").java.srcDir("../_dramadunyam-common")

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Dramadunyam.png"
    description = "Short drama site · DramaDünyam Indo: DramaDünyam's short dramas from DramaWave, NetShort, ReelShort, DramaBox and many more apps, in Indonesian, with Indonesian subtitles or dubbing (Sulih Suara). Categories by app with a genre filter and the site's viewer lists, in the site's own Indonesian words"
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

    language = "id"
}
