// Use an integer for version numbers
version = 2

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Avple.png"
    description = "18+ only. Avple (avple.tv, Cloudflare check): Chinese studio productions (麻豆傳媒, 果凍傳媒, 皇家華人, 精東影業, 天美傳媒 and more) and Japanese AV, in full length. The site's 國產自拍, 探花 and FC2PPV videos are left out"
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
    // Provided by the CloudStream app at runtime; needed here for async() and Mutex.
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
