version = 1

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/Ikanbot.png"
    description = "爱看机器人 ikanbot：电影、剧集、动漫、综艺和纪录片，每部多条线路，自动去除插播广告 / Chinese movies, dramas, anime, variety shows and documentaries, many lines per title, with spliced-in ads removed"
    authors = listOf("cloudstream-asian")
    status = 3
    tvTypes = listOf("Movie", "TvSeries", "Anime", "AsianDrama", "Documentary")
    language = "zh"
}

dependencies {
    // Provided by the CloudStream app at runtime; needed here for async().
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")
}
