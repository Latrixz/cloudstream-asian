// Use an integer for version numbers
version = 2

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Cableav.png"
    description = "18+ only. CableAV (cableav.video): Chinese studio productions (国内片商), Japanese AV (AV大全: 日本有码, 日本无码, 中文字幕, 无码破解), OnlyFans and 网红直播, in full length. The site's 探花 and 自拍流出 sections are left out"
    authors = listOf("cloudstream-asian")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("NSFW")

    language = "zh"
}

dependencies {
    // Provided by the CloudStream app at runtime; needed here for async().
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
