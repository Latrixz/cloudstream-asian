// Use an integer for version numbers
version = 3

cloudstream {
    iconUrl = "https://raw.githubusercontent.com/Latrixz/cloudstream-asian/code/branding/icons/StreamPlay.png"
    description = "StreamPlay CS: one TMDB catalogue (movies, TV, K-dramas, C-dramas and anime) that plays from all our TMDB sources at once: Cinejoy, ZXCStream, Rivestream, 321Movies, Movy, Rivo, frameXTV and Crackle. Adds two sources: StreamPlay CS and StreamPlay Anime CS. Its ⚙ settings turn sources on or off, test them, and set how long it waits and how many subtitles it keeps"
    authors = listOf("cloudstream-asian")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("Movie", "TvSeries", "AsianDrama", "Anime", "AnimeMovie")

    language = "en"
}

// StreamPlay plays through our TMDB sources' own link code, compiled in from their folders
// (minus their Plugin classes, so only StreamPlay's plugin registers). A fix in one of those
// sources reaches StreamPlay with its next build. Keep in sync with Members.kt.
val members = listOf("Cinejoy", "Zxcstream", "Rivestream", "Movies321", "Movy", "Rivo", "Framextv", "Crackle")
val memberSrc = layout.buildDirectory.dir("generated/members")

val syncMembers = tasks.register<Sync>("syncMembers") {
    members.forEach { m ->
        from(rootProject.file("sources/$m/src/main/kotlin")) { exclude("**/*Plugin.kt") }
    }
    into(memberSrc)
}

extensions.getByName<com.android.build.gradle.BaseExtension>("android")
    .sourceSets.getByName("main").java.srcDir(memberSrc)

tasks.named("preBuild") { dependsOn(syncMembers) }
