package com.dramadunyam

import com.csasian.shared.CsBackup
import com.csasian.shared.CsBrowse
import com.csasian.shared.CsCategories
import com.csasian.shared.csPoster
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder

/**
 * DramaDünyam (dramadunyam.com) gathers short dramas from the short-drama apps. Its pages sit behind a
 * Cloudflare check, but the site's own JSON API doesn't:
 *  - GET /api/config hands out the "watch ticket" cookie (dd_bilet) every other call needs; without it,
 *    or when it has gone stale (the device's address changed), the API answers 412 {"error":"bilet"}.
 *  - /api/series?type={key}&page=&limit=&lang=en: the site's lists (/api/types names them):
 *    yeni (new), populer, bugun (today), bu-ay (this month), dublaj (dubbed), tumu (all).
 *  - /api/search?q=&page=&lang=en, and /api/series/{id}?lang=en for one series (episodes are 1..total).
 *  - /play/{id}/{episode}: the episode's stream {type, url, altyazilar:[{dil, src}]}; 202/503 = busy, try
 *    again shortly; 402 = for the site's VIP members; 404/410 = the site doesn't have that episode.
 *  - /api/listeler: lists made by the site's viewers, most liked first; /api/liste/{id} has one's series (diziler).
 *  - /api/premium-kilit: the apps whose series are VIP after the first few episodes (18+ ones).
 * Every call says which language its titles are in (lang=en, lang=id, …): the site keeps a catalogue per
 * language, each with its own lists, genres and viewer lists. [Edition] holds one language's words.
 *
 * Title URLs are {mainUrl}/{lang}/series/{id}; episode data is {mainUrl}/play/{id}/{n}.
 */
/** One of the site's languages: its catalogue and the site's own words for it. */
class Edition(
    val code: String,
    val name: String,
    /** Home rows (label to the site's list key), in the site's words; lists empty in a language are left out. */
    val rows: List<Pair<String, String>>,
    val all: String,
    val dubbed: String,
    /** The viewers' lists, as a row; null where the site has none in this language. */
    val lists: String?,
    val genre: String,
    val genres: List<Pair<String, String>>,
    /** The apps with the most series in this language, most first. */
    val platforms: List<String>,
    val episode: (Int) -> String,
    val from: (String) -> String,
    val vipNote: (shown: Int, total: Int) -> String,
    val vipOnly: String,
    val missing: String,
) {
    companion object {
        val ENGLISH = Edition(
            "en", "DramaDünyam Shorts",
            listOf(
                "Newly Added" to "yeni", "Dubbed Series" to "dublaj", "Most Watched Today" to "bugun",
                "Most Watched This Month" to "bu-ay", "Popular Series" to "populer",
            ),
            all = "All Series", dubbed = "Dubbed Series", lists = "Lists", genre = "Genre",
            genres = listOf(
                "modern" to "Modern", "revenge" to "Revenge", "romance" to "Romance", "hidden-identity" to "Hidden Identity",
                "fantasy" to "Fantasy", "billionaire" to "Billionaire", "ceo" to "CEO", "betrayal" to "Betrayal",
                "rebirth" to "Rebirth", "love-after-marriage" to "Love After Marriage", "second-chance" to "Second Chance",
                "time-travel" to "Time Travel", "werewolf" to "Werewolf", "mafia" to "Mafia", "historical" to "Historical",
                "family" to "Family", "sweet-romance" to "Sweet Romance", "forbidden-love" to "Forbidden Love",
                "underdog-rise" to "Underdog Rise", "strong-heroine" to "Strong Heroine", "mystery" to "Mystery", "anime" to "Anime",
            ),
            // The apps on the site's Platforms page with 300+ English series (VIP-locked ones left out).
            platforms = listOf(
                "NetShort", "DramaWave", "PineDrama", "DramaBox", "ReelShort", "GoodShort", "iDrama", "ShortMax", "FreeReels",
                "VibeShort", "MeloShort", "ShortWave", "Storyreel", "HappyShort", "FlickReels", "StarDust", "LuminaReels",
                "MoboReels", "SnackShort", "AnyReel", "FlareFlow", "BlinkDrama", "ToonShort", "Reelife", "ShotShort", "SarosTV",
                "WinkNovel", "SixthShort", "BonusTV", "SerialPlus", "FlexTV", "ShortBox", "RapidTV", "KalosTV", "DramaShorts",
                "CubeTV", "MiniShort", "Vigloo", "DramaBite", "RadReels", "LoveShots", "Playlet", "flickshort", "StarShort", "Shortical",
            ),
            episode = { "Episode $it" },
            from = { "From $it." },
            vipNote = { shown, total -> "Only the first $shown of $total episodes are free on DramaDünyam; the rest are for its VIP members." },
            vipOnly = "This episode is for DramaDünyam's VIP members",
            missing = "DramaDünyam doesn't have this episode",
        )

        // The site's own Indonesian words: its list names (/api/types?lang=id), genres (/api/tags?lang=id) and
        // "daftar komunitas" (its viewer lists' page). Popular and This Month are empty in Indonesian.
        val INDONESIAN = Edition(
            "id", "DramaDünyam Indo",
            listOf("Baru Ditambahkan" to "yeni", "Serial Dubbing" to "dublaj", "Paling Banyak Ditonton Hari Ini" to "bugun"),
            all = "Semua Serial", dubbed = "Serial Dubbing", lists = "Daftar Komunitas", genre = "Genre",
            genres = listOf(
                "balas-dendam" to "Balas Dendam", "romantis" to "Romantis", "keluarga" to "Keluarga", "fantasi" to "Fantasi",
                "drama" to "Drama", "aksi" to "Aksi", "ceo" to "CEO", "miliarder" to "Miliarder",
                "identitas-tersembunyi" to "Identitas Tersembunyi", "pengkhianatan" to "Pengkhianatan",
                "pahlawan-wanita-kuat" to "Pahlawan Wanita Kuat", "cinta-setelah-menikah" to "Cinta Setelah Menikah",
                "cinta-segitiga" to "Cinta Segitiga", "reinkarnasi" to "Reinkarnasi", "terlahir-kembali" to "Terlahir Kembali",
                "mafia" to "Mafia", "misteri" to "Misteri", "miskin-jadi-kaya" to "Miskin Jadi Kaya",
                "kesempatan-kedua" to "Kesempatan Kedua", "kekuatan-super" to "Kekuatan Super", "kehidupan-kota" to "Kehidupan Kota",
            ),
            // The apps with 150+ Indonesian series (VIP-locked ones left out).
            platforms = listOf(
                "DramaWave", "NetShort", "PineDrama", "FreeReels", "ReelShort", "LuminaReels", "FlickReels", "Reelife", "DramaBox",
                "GoodShort", "iDrama", "SnackShort", "MoboReels", "StarDust", "ShortMax", "FlexTV", "ToonShort", "ShotShort",
                "SerialPlus", "SarosTV", "Vigloo", "MeloShort", "ReelBuzz", "FlareFlow", "RadReels", "HappyShort", "CubeTV",
                "My Drama", "Luzicine", "DramaBite", "Storyreel", "VibeShort", "BonusTV", "RapidTV", "MicroDrama", "DramaRush",
                "Playlet", "Relala",
            ),
            episode = { "Episode $it" },
            from = { "Dari $it." },
            vipNote = { shown, total -> "Hanya $shown dari $total episode yang gratis di DramaDünyam; sisanya untuk anggota VIP." },
            vipOnly = "Episode ini khusus anggota VIP DramaDünyam",
            missing = "DramaDünyam tidak punya episode ini",
        )

        val SPANISH = Edition(
            "es", "DramaDünyam Español",
            listOf("Añadidas recientemente" to "yeni", "Series dobladas" to "dublaj", "Lo más visto hoy" to "bugun", "Más vistas este mes" to "bu-ay", "Series populares" to "populer"),
            all = "Todas las series", dubbed = "Series dobladas", lists = "Listas", genre = "Género",
            genres = listOf("fantasia" to "Fantasía", "superacion" to "Superación", "romantico" to "Romántico", "traicion" to "Traición", "situacion-invertida" to "Situación Invertida", "contraataque" to "Contraataque", "moderno" to "Moderno", "venganza" to "Venganza", "redencion" to "Redención", "accion" to "Acción", "familias-de-elite" to "Familias De Élite", "triangulo-amoroso" to "Triángulo Amoroso", "arrepentimiento-tardio" to "Arrepentimiento Tardío", "ceo" to "CEO", "identidad-oculta" to "Identidad Oculta", "castigo-del-karma" to "Castigo Del Karma", "secreto" to "Secreto", "bebe" to "Bebé", "reencarnacion" to "Reencarnación", "heroina-fuerte" to "Heroína Fuerte"),
            platforms = listOf("NetShort", "PineDrama", "DramaWave", "FreeReels", "ReelShort", "DramaBox", "iDrama", "GoodShort", "FlickReels", "ShortMax", "MoboReels", "LuminaReels", "Storyreel", "StarDust", "MeloShort", "VibeShort", "FlexTV", "DramaShorts", "SarosTV", "ShortWave", "BlinkDrama", "FlareFlow", "Vigloo", "ShotShort", "HappyShort", "RapidTV", "MicroDrama", "Playlet", "TallFlix", "CubeTV", "StarShort", "SerialPlus", "MoreShort", "RadReels", "BonusTV", "DramaBite", "ReelPine", "Melolo", "ShortBox", "SixthShort"),
            episode = { "Episodio $it" },
            from = { "De $it." },
            vipNote = { shown, total -> "Solo los primeros $shown de $total episodios son gratis en DramaDünyam; el resto es para sus miembros VIP." },
            vipOnly = "Este episodio es para los miembros VIP de DramaDünyam",
            missing = "DramaDünyam no tiene este episodio",
        )

        val PORTUGUESE = Edition(
            "pt", "DramaDünyam Português",
            listOf("Adicionadas recentemente" to "yeni", "Séries dubladas" to "dublaj", "Mais assistidas hoje" to "bugun", "Mais assistidas este mês" to "bu-ay", "Séries populares" to "populer"),
            all = "Todas as séries", dubbed = "Séries dubladas", lists = "Listas", genre = "Gênero",
            genres = listOf("familia" to "Família", "ascensao" to "Ascensão", "vinganca" to "Vingança", "moderno" to "Moderno", "acao" to "Ação", "bilionario" to "Bilionário", "traicao" to "Traição", "contra-ataque" to "Contra Ataque", "inversao-de-papeis" to "Inversão De Papéis", "lacos-de-familia" to "Laços De Família", "redencao" to "Redenção", "familias-de-elite" to "Famílias De Elite", "ceo" to "CEO", "satisfatorio" to "Satisfatório", "desequilibrio-de-poder" to "Desequilíbrio De Poder", "romance" to "Romance", "heroina-forte" to "Heroína Forte", "missoes-do-sistema" to "Missões Do Sistema", "dublado" to "Dublado", "justica-instantanea" to "Justiça Instantânea"),
            platforms = listOf("NetShort", "PineDrama", "FreeReels", "DramaWave", "ReelShort", "iDrama", "GoodShort", "LuminaReels", "FlickReels", "MoboReels", "DramaBox", "StarDust", "FlexTV", "ShortMax", "DramaShorts", "Storyreel", "VibeShort", "MeloShort", "Reelife", "SarosTV", "ShotShort", "FlareFlow", "StarShort", "ShortWave", "Vigloo", "CubeTV", "KalosTV", "SerialPlus", "RapidTV", "MoreShort", "TallFlix", "HappyShort", "Melolo", "BonusTV", "Playlet", "ShortBox", "RadReels", "DramaBite", "BlinkDrama", "ToonShort"),
            episode = { "Episódio $it" },
            from = { "De $it." },
            vipNote = { shown, total -> "Apenas os primeiros $shown de $total episódios são gratuitos no DramaDünyam; o resto é para membros VIP." },
            vipOnly = "Este episódio é para membros VIP do DramaDünyam",
            missing = "O DramaDünyam não tem este episódio",
        )

        val THAI = Edition(
            "th", "DramaDünyam ไทย",
            listOf("เพิ่มใหม่ล่าสุด" to "yeni", "ซีรีส์พากย์ไทย" to "dublaj", "ดูมากที่สุดวันนี้" to "bugun"),
            all = "ซีรีส์ทั้งหมด", dubbed = "ซีรีส์พากย์ไทย", lists = "รายการ", genre = "ประเภท",
            genres = listOf("แก้แค้น" to "แก้แค้น", "แฟนตาซี" to "แฟนตาซี", "โรแมนติก" to "โรแมนติก", "พลิกชีวิต" to "พลิกชีวิต", "เอาคืนสะใจ" to "เอาคืนสะใจ", "การกลับมา" to "การกลับมา", "ร่วมสมัย" to "ร่วมสมัย", "นางเอกที่แข็งแกร่ง" to "นางเอกที่แข็งแกร่ง", "การแก้แค้น" to "การแก้แค้น", "กล้าหาญ" to "กล้าหาญ", "มืดมน" to "มืดมน", "เมือง" to "เมือง", "ทรงพลัง" to "ทรงพลัง", "ceo" to "ซีอีโอ", "ผู้ใหญ่" to "ผู้ใหญ่", "ลึกลับ" to "ลึกลับ", "การปลอมตัว" to "การปลอมตัว", "การทรยศ" to "การทรยศ", "ชาย" to "ชาย", "จริงจัง" to "จริงจัง"),
            platforms = listOf("DramaWave", "PineDrama", "NetShort", "FreeReels", "ReelShort", "FlickReels", "iDrama", "DramaBox", "GoodShort", "MoboReels", "LuminaReels", "FlexTV", "StarDust", "ShortMax", "FlareFlow", "Vigloo", "CubeTV", "MoreShort", "HappyShort", "RapidTV", "MeloShort", "BonusTV", "MicroDrama", "Reelife", "SarosTV", "ShortWave", "ReelPine", "DramaRush", "Playlet", "RadReels", "VibeShort", "StarShort", "ShotShort"),
            episode = { "ตอนที่ $it" },
            from = { "จาก $it" },
            vipNote = { shown, total -> "ดูฟรีได้ $shown ตอนแรกจาก $total ตอนใน DramaDünyam ตอนที่เหลือสำหรับสมาชิก VIP" },
            vipOnly = "ตอนนี้สำหรับสมาชิก VIP ของ DramaDünyam",
            missing = "DramaDünyam ไม่มีตอนนี้",
        )

        val JAPANESE = Edition(
            "ja", "DramaDünyam 日本語",
            listOf("新着" to "yeni", "吹き替えドラマ" to "dublaj", "今日よく見られている作品" to "bugun"),
            all = "すべてのドラマ", dubbed = "吹き替えドラマ", lists = null, genre = "ジャンル",
            genres = listOf("revenge" to "復讐", "romance" to "恋愛", "fantasy" to "ファンタジー", "drama" to "ヒューマンドラマ", "現代の" to "現代の", "強いヒロイン" to "強いヒロイン", "ceo" to "社長", "逆襲" to "逆襲", "勇敢な" to "勇敢な", "裏切り" to "裏切り", "暗い" to "暗い", "力強い" to "力強い", "ロマンチック" to "ロマンチック", "urban" to "都会", "ざまぁ系" to "ざまぁ系", "family" to "家族", "逆転" to "逆転", "隠された身元" to "隠された身元", "魔法の世界" to "魔法の世界", "貴族" to "貴族"),
            platforms = listOf("NetShort", "PineDrama", "DramaWave", "ReelShort", "FlickReels", "GoodShort", "FreeReels", "LuminaReels", "MoboReels", "iDrama", "DramaBox", "StarDust", "FlexTV", "ShortMax", "SerialPlus", "SarosTV", "Vigloo", "ShotShort", "MeloShort", "FlareFlow", "flickshort", "MicroDrama", "Playlet", "CubeTV", "RapidTV", "Reelife", "DramaBite", "ToonShort", "VibeShort", "ShortWave", "MoreShort", "BonusTV", "HappyShort", "ReelPine", "TallFlix", "RadReels", "DramaShorts", "Storyreel", "My Drama", "StarShort"),
            episode = { "第${it}話" },
            from = { "$it より。" },
            vipNote = { shown, total -> "DramaDünyam で無料なのは全${total}話のうち最初の${shown}話までです。残りはVIP会員向けです。" },
            vipOnly = "このエピソードはDramaDünyamのVIP会員向けです",
            missing = "DramaDünyamにこのエピソードはありません",
        )

        val FRENCH = Edition(
            "fr", "DramaDünyam Français",
            listOf("Ajouts récents" to "yeni", "Séries en VF" to "dublaj", "Les plus vues aujourd’hui" to "bugun", "Séries populaires" to "populer"),
            all = "Toutes les séries", dubbed = "Séries en VF", lists = "Listes", genre = "Genre",
            genres = listOf("vengeance" to "Vengeance", "romance" to "Romance", "mariage" to "Mariage", "revanche" to "Revanche", "moderne" to "Moderne", "contre-attaque" to "Contre-attaque", "seconde-vie" to "Seconde Vie", "fantastique" to "Fantastique", "identite-cachee" to "Identité Cachée", "pdg" to "PDG", "retournement-de-situation" to "Retournement De Situation", "trahison" to "Trahison", "milliardaire" to "Milliardaire", "identite-secrete" to "Identité Secrète", "famille" to "Famille", "renaissance" to "Renaissance", "drame" to "Drame", "inverser-le-jeu" to "Inverser Le Jeu", "loup-garou" to "Loup-garou", "defouloir-televise" to "Défouloir Télévisé"),
            platforms = listOf("NetShort", "PineDrama", "ReelShort", "DramaBox", "FreeReels", "MoboReels", "FlickReels", "iDrama", "GoodShort", "ToonShort", "StarDust", "DramaShorts", "FlexTV", "ShotShort", "MeloShort", "Playlet", "ShortMax", "Vigloo", "VibeShort", "SarosTV", "FlareFlow", "ShortWave", "MoreShort", "CubeTV", "DramaBite", "ReelPine", "Storyreel", "MicroDrama", "BlinkDrama", "StarShort", "My Drama", "DramaWave", "TallFlix", "RadReels"),
            episode = { "Épisode $it" },
            from = { "De $it." },
            vipNote = { shown, total -> "Seuls les $shown premiers épisodes sur $total sont gratuits sur DramaDünyam ; la suite est réservée à ses membres VIP." },
            vipOnly = "Cet épisode est réservé aux membres VIP de DramaDünyam",
            missing = "DramaDünyam n’a pas cet épisode",
        )

        val ARABIC = Edition(
            "ar", "DramaDünyam العربية",
            listOf("أضيف حديثًا" to "yeni", "مسلسلات مدبلجة" to "dublaj", "الأكثر مشاهدة اليوم" to "bugun", "مسلسلات رائجة" to "populer"),
            all = "كل المسلسلات", dubbed = "مسلسلات مدبلجة", lists = "القوائم", genre = "النوع",
            genres = listOf("family" to "عائلي", "revenge" to "انتقام", "romance" to "رومانسي", "فضح-الأشرار" to "فضح الأشرار", "urban" to "حياة المدينة", "قلب-الموازين" to "قلب الموازين", "الانتقام" to "الانتقام", "fantasy" to "فانتازيا", "billionaire" to "ملياردير", "العودة" to "العودة", "هوية-مخفية" to "هوية مخفية", "رومانسية-حضرية" to "رومانسية حضرية", "هجوم-مضاد" to "هجوم مضاد", "مسلية" to "مسلية", "التلاعب-بالهوية" to "التلاعب بالهوية", "marriage" to "زواج", "الرومانسيه" to "الرومانسية", "عودة-الأقوياء" to "عودة الأقوياء", "عودة-قوية" to "عودة قوية"),
            platforms = listOf("NetShort", "PineDrama", "DramaWave", "ReelShort", "FreeReels", "MoboReels", "GoodShort", "DramaBox", "ShortMax", "FlexTV", "SarosTV", "Vigloo", "DramaBite", "HappyShort", "VibeShort", "FlickReels", "iDrama", "CubeTV", "MeloShort", "RapidTV", "MicroDrama", "Playlet", "ShortBox", "ReelPine", "FlareFlow", "RadReels", "ShortWave", "BlinkDrama", "Storyreel", "StarShort"),
            episode = { "الحلقة $it" },
            from = { "من $it." },
            vipNote = { shown, total -> "أول $shown من أصل $total حلقة فقط مجانية على DramaDünyam، والباقي لأعضاء VIP." },
            vipOnly = "هذه الحلقة لأعضاء VIP في DramaDünyam",
            missing = "لا تتوفر هذه الحلقة على DramaDünyam",
        )

        val GERMAN = Edition(
            "de", "DramaDünyam Deutsch",
            listOf("Neu hinzugefügt" to "yeni", "Synchronisierte Serien" to "dublaj", "Heute am meisten gesehen" to "bugun", "Diesen Monat am meisten gesehen" to "bu-ay", "Beliebte Serien" to "populer"),
            all = "Alle Serien", dubbed = "Synchronisierte Serien", lists = "Listen", genre = "Genre",
            genres = listOf("gegenangriff" to "Gegenangriff", "rache" to "Rache", "modern" to "Modern", "rachedrama" to "Rachedrama", "geheime-identitaet" to "Geheime Identität", "vom-niemand-zum-star" to "Vom Niemand Zum Star", "verwechselte-identitaeten" to "Verwechselte Identitäten", "machtgefaelle" to "Machtgefälle", "wiedergeburt" to "Wiedergeburt", "koeniglicher-hof" to "Königlicher Hof", "verborgene-identitaet" to "Verborgene Identität", "machtfantasie" to "Machtfantasie", "versoehnung" to "Versöhnung", "milliardaer" to "Milliardär", "romantik" to "Romantik", "ceo" to "CEO", "st-dtische-romantik" to "Städtische Romantik", "verrat" to "Verrat", "urban" to "Urban", "rueckkehr-des-helden" to "Rückkehr Des Helden"),
            platforms = listOf("NetShort", "PineDrama", "ReelShort", "FreeReels", "MoboReels", "DramaBox", "GoodShort", "FlexTV", "iDrama", "StarDust", "DramaShorts", "ShortMax", "SarosTV", "Storyreel", "FlareFlow", "FlickReels", "Playlet", "MeloShort", "MoreShort", "CubeTV", "ShotShort", "DramaBite", "VibeShort", "ReelPine", "DramaWave", "BiliTV", "ToonShort", "RadReels", "TallFlix", "MicroDrama", "ShortWave", "My Drama"),
            episode = { "Folge $it" },
            from = { "Von $it." },
            vipNote = { shown, total -> "Nur die ersten $shown von $total Folgen sind auf DramaDünyam kostenlos; der Rest ist für VIP-Mitglieder." },
            vipOnly = "Diese Folge ist für VIP-Mitglieder von DramaDünyam",
            missing = "DramaDünyam hat diese Folge nicht",
        )

        val VIETNAMESE = Edition(
            "vi", "DramaDünyam Tiếng Việt",
            listOf("Mới cập nhật" to "yeni", "Phim lồng tiếng" to "dublaj", "Xem nhiều nhất hôm nay" to "bugun"),
            all = "Tất cả phim", dubbed = "Phim lồng tiếng", lists = null, genre = "Thể loại",
            genres = listOf("kich-tinh" to "Kịch Tính", "hien-dai" to "Hiện Đại", "lang-man" to "Lãng Mạn", "ky-ao" to "Kỳ Ảo", "nu-anh-hung-manh-me" to "Nữ Anh Hùng Mạnh Mẽ", "bao-thu" to "Báo Thù", "tinh-than" to "Tình Thân", "tra-thu" to "Trả Thù", "phan-cong" to "Phản Công", "danh-tinh-an" to "Danh Tính Ẩn", "hanh-dong" to "Hành Động", "phan-boi" to "Phản Bội", "tam-ly-gia-dinh" to "Tâm Lý Gia Đình", "phieu-luu" to "Phiêu Lưu", "va-mat-xau-xa" to "Vả Mặt Xấu Xa", "the-gioi-phep-thuat" to "Thế Giới Phép Thuật", "tong-tai" to "Tổng Tài", "thanh-pho" to "Thành Phố", "nu-chinh-manh-me" to "Nữ Chính Mạnh Mẽ", "su-troi-day-cua-ke-yeu" to "Sự Trỗi Dậy Của Kẻ Yếu"),
            platforms = listOf("DramaWave", "PineDrama", "NetShort", "ReelShort", "FreeReels", "LuminaReels", "MoboReels", "FlexTV", "ShortMax", "StarDust", "DramaBox", "iDrama", "CubeTV", "VibeShort", "BonusTV", "HappyShort", "RadReels", "GoodShort", "SarosTV"),
            episode = { "Tập $it" },
            from = { "Từ $it." },
            vipNote = { shown, total -> "Chỉ $shown trên $total tập đầu tiên được xem miễn phí trên DramaDünyam; phần còn lại dành cho thành viên VIP." },
            vipOnly = "Tập này dành cho thành viên VIP của DramaDünyam",
            missing = "DramaDünyam không có tập này",
        )

        val KOREAN = Edition(
            "ko", "DramaDünyam 한국어",
            listOf("새로 추가된 작품" to "yeni", "더빙 드라마" to "dublaj", "오늘 가장 많이 본 작품" to "bugun", "인기 드라마" to "populer"),
            all = "전체 드라마", dubbed = "더빙 드라마", lists = "리스트", genre = "장르",
            genres = listOf("romance" to "로맨스", "revenge" to "복수", "fantasy" to "판타지", "현대의" to "현대의", "강한-여주인공" to "강한 여주인공", "용감한" to "용감한", "어두운" to "어두운", "강력한" to "강력한", "ceo" to "사장", "낭만적인" to "낭만적인", "마법의-세계" to "마법의 세계", "도시" to "도시", "family" to "가족", "숨겨진-신분" to "숨겨진 신분", "배신" to "배신", "rebirth" to "환생", "진지한" to "진지한", "남성" to "남성", "신비로운" to "신비로운", "독립적인" to "독립적인"),
            platforms = listOf("PineDrama", "DramaWave", "ReelShort", "NetShort", "FreeReels", "LuminaReels", "DramaBox", "FlexTV", "SarosTV", "Vigloo", "FlickReels", "ShortMax", "Playlet", "MeloShort", "SerialPlus", "MoreShort", "RapidTV", "CubeTV", "MicroDrama", "FlareFlow", "ShotShort", "BonusTV", "GoodShort", "iDrama", "ReelPine", "Reelife", "ToonShort", "HappyShort", "StarDust", "RadReels", "ShortWave", "DramaBite", "My Drama", "StarShort"),
            episode = { "${it}화" },
            from = { "출처: $it" },
            vipNote = { shown, total -> "DramaDünyam에서는 전체 ${total}화 중 처음 ${shown}화만 무료이며, 나머지는 VIP 회원 전용입니다." },
            vipOnly = "이 에피소드는 DramaDünyam VIP 회원 전용입니다",
            missing = "DramaDünyam에 이 에피소드가 없습니다",
        )

        val MALAY = Edition(
            "ms", "DramaDünyam Melayu",
            listOf("Baru Ditambah" to "yeni", "Siri Alih Suara" to "dublaj", "Paling Banyak Ditonton Hari Ini" to "bugun"),
            all = "Semua Siri", dubbed = "Siri Alih Suara", lists = null, genre = "Genre",
            genres = listOf("balas-dendam" to "Balas Dendam", "keluarga" to "Keluarga", "fantasi" to "Fantasi", "ikatan-kekeluargaan" to "Ikatan Kekeluargaan", "miskin-jadi-kaya" to "Miskin Jadi Kaya", "kelainan-identiti" to "Kelainan Identiti", "kehidupan-bandar" to "Kehidupan Bandar", "masyarakat-kelas-atas" to "Masyarakat Kelas Atas", "romantik" to "Romantik", "kehidupan-luar-bandar" to "Kehidupan Luar Bandar", "kisah-cinta-yang-rumit" to "Kisah Cinta Yang Rumit", "dendam" to "Dendam", "ketidakseimbangan-kuasa" to "Ketidakseimbangan Kuasa", "serangan-balas" to "Serangan Balas", "aksi" to "Aksi", "pengembaraan" to "Pengembaraan", "tersilap-identiti" to "Tersilap Identiti", "kebetulan" to "Kebetulan", "peluang-kedua" to "Peluang Kedua", "cinta-tiga-segi" to "Cinta Tiga Segi"),
            platforms = listOf("PineDrama", "NetShort", "FreeReels", "MoboReels", "Playlet", "DramaBox", "CubeTV", "DramaBite", "ShortWave"),
            episode = { "Episod $it" },
            from = { "Daripada $it." },
            vipNote = { shown, total -> "Hanya $shown daripada $total episod pertama percuma di DramaDünyam; selebihnya untuk ahli VIP." },
            vipOnly = "Episod ini untuk ahli VIP DramaDünyam",
            missing = "DramaDünyam tiada episod ini",
        )

        val RUSSIAN = Edition(
            "ru", "DramaDünyam Русский",
            listOf("Новинки" to "yeni", "Сериалы с озвучкой" to "dublaj", "Топ просмотров сегодня" to "bugun", "Популярные сериалы" to "populer"),
            all = "Все сериалы", dubbed = "Сериалы с озвучкой", lists = "Списки", genre = "Жанр",
            genres = listOf("romantika" to "Романтика", "sovremennyy" to "Современный", "mest" to "Месть", "silnaya-geroinya" to "Сильная Героиня", "fentezi" to "Фэнтези", "khrabryy" to "Храбрый", "mogushchestvennyy" to "Могущественный", "romantichnyy" to "Романтичный", "temnyy" to "Темный", "gorod" to "Город", "skrytaya-lichnost" to "Скрытая Личность", "sereznyy" to "Серьезный", "predatelstvo" to "Предательство", "volshebnyy-mir" to "Волшебный Мир", "ambitsioznyy" to "Амбициозный", "nezavisimyy" to "Независимый", "muzhskoy" to "Мужской", "zagadochnyy" to "Загадочный", "voodushevlyayushchiy" to "Воодушевляющий", "vdokhnovlyayushchiy" to "Вдохновляющий"),
            platforms = listOf("DramaWave", "ReelShort", "MoboReels", "FreeReels", "iDrama", "PineDrama", "VibeShort", "StarDust", "RadReels", "BlinkDrama", "ShortMax", "Storyreel"),
            episode = { "Серия $it" },
            from = { "Из $it." },
            vipNote = { shown, total -> "Бесплатны только первые $shown из $total серий на DramaDünyam; остальные — для VIP-участников." },
            vipOnly = "Эта серия только для VIP-участников DramaDünyam",
            missing = "На DramaDünyam нет этой серии",
        )

        val FILIPINO = Edition(
            "fil", "DramaDünyam Filipino",
            listOf("Bagong Dagdag" to "yeni", "Mga Seryeng Naka-dub" to "dublaj", "Pinakapinanood Ngayong Araw" to "bugun"),
            all = "Lahat ng Serye", dubbed = "Mga Seryeng Naka-dub", lists = null, genre = "Genre",
            genres = listOf("paghihiganti" to "Paghihiganti", "ang-pagbabalik" to "Ang Pagbabalik", "lihim-na-pagkatao" to "Lihim Na Pagkatao", "muling-pagsilang" to "Muling Pagsilang", "tadhana" to "Tadhana", "pagsalag" to "Pagsalag", "group-treat" to "Group Treat", "romansa" to "Romansa", "hidden-self" to "Hidden Self", "nakasentro-sa-babae" to "Nakasentro Sa Babae", "enemy-lovers" to "Enemy Lovers", "ceo" to "CEO", "friend-lovers" to "Friend Lovers", "tamis" to "Tamis", "makabagong-lungsod" to "Makabagong Lungsod", "pagganti" to "Pagganti", "nagkukunwaring-identidad" to "Nagkukunwaring Identidad", "away-ng-pamilya" to "Away Ng Pamilya", "married-love" to "Married Love", "pagmamahalan-ng-pamilya" to "Pagmamahalan Ng Pamilya"),
            platforms = listOf("FreeReels", "MoboReels", "DramaBox", "Playlet"),
            episode = { "Episode $it" },
            from = { "Mula sa $it." },
            vipNote = { shown, total -> "Ang unang $shown sa $total episode lang ang libre sa DramaDünyam; ang iba ay para sa mga VIP member." },
            vipOnly = "Para sa mga VIP member ng DramaDünyam ang episode na ito",
            missing = "Wala ang episode na ito sa DramaDünyam",
        )

        val HINDI = Edition(
            "hi", "DramaDünyam हिन्दी",
            listOf("नई जोड़ी गई" to "yeni", "डब सीरीज़" to "dublaj", "आज सबसे ज़्यादा देखी गई" to "bugun"),
            all = "सभी सीरीज़", dubbed = "डब सीरीज़", lists = null, genre = "शैली",
            genres = listOf("बदला" to "बदला", "निकम्मा-से-बादशाह" to "निकम्मा से बादशाह", "फकीर-से-रईस" to "फकीर से रईस", "अपमान-और-बदला" to "अपमान और बदला", "आइडेंटिटी-ट्विस्ट" to "आइडेंटिटी ट्विस्ट", "शहरी-रोमांस" to "शहरी रोमांस", "मसालेदार-ड्रामा" to "मसालेदार ड्रामा", "सेकंड-चांस" to "सेकंड चांस", "वापस-आओ" to "वापस आओ", "तकदीर-का-खेल" to "तकदीर का खेल", "पुनर्जन्म" to "पुनर्जन्म", "छिपी-हुई-पहचान" to "छिपी हुई पहचान", "सभी-का-लाड़ला" to "सभी का लाड़ला", "छुपी-पहचान" to "छुपी पहचान", "ट्विस्ट" to "ट्विस्ट", "ताकतवर-की-वापसी" to "ताकतवर की वापसी", "पछतावा" to "पछतावा", "फ़ैंटसी-कल्पना" to "फ़ैंटसी कल्पना", "कल्पनाशील-रोमांस" to "कल्पनाशील रोमांस", "महिला-सशक्तिकरण" to "महिला सशक्तिकरण"),
            platforms = listOf("NetShort", "FreeReels", "MoboReels", "DramaBox"),
            episode = { "एपिसोड $it" },
            from = { "$it से।" },
            vipNote = { shown, total -> "DramaDünyam पर कुल $total में से सिर्फ़ पहले $shown एपिसोड मुफ़्त हैं; बाकी VIP सदस्यों के लिए हैं।" },
            vipOnly = "यह एपिसोड DramaDünyam के VIP सदस्यों के लिए है",
            missing = "DramaDünyam पर यह एपिसोड नहीं है",
        )
    }
}

abstract class DramadunyamBase(private val ed: Edition) : MainAPI() {
    override var mainUrl = "https://dramadunyam.com"
    override var name = ed.name
    override var lang = ed.code
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.AsianDrama)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val mapper = ObjectMapper()

    // The site's most used genres (its tags), by its own names.
    private val genreFilter = CsCategories.Filter(GENRE, ed.genre, ed.genres.map { (slug, label) -> CsCategories.Option(slug, label) })

    /**
     * Category browsing (shared/CsBrowse.kt), as the site's own Platforms and Genres pages: every series,
     * the dubbed ones, then one section per app (most series first; the VIP-locked apps stay out), each with
     * the site's main genres as a filter and a search within it. The site lists newest first; it has no
     * other real sort.
     */
    private val browse = CsBrowse(
        this, name,
        listOf(
            CsBrowse.Section(ALL, ed.all, english = "All Series", glyph = "🎬", filters = listOf(genreFilter)),
            CsBrowse.Section(DUBBED_SECTION, ed.dubbed, english = "Dubbed Series", glyph = "🎙️", filters = listOf(genreFilter)),
        ) + ed.platforms.map { CsBrowse.Section(it, it, english = it, glyph = "📱", filters = listOf(genreFilter)) },
    ) { id, filters, query, page ->
        val q = buildString {
            append("/api/series?page=").append(page).append("&limit=").append(CATEGORY_PAGE).append("&lang=").append(ed.code)
            when (id) {
                ALL -> append("&sort=yeni")
                DUBBED_SECTION -> append("&type=dublaj")
                else -> append("&sort=yeni&platform=").append(URLEncoder.encode(id, "UTF-8"))
            }
            filters[GENRE]?.let { append("&tag=").append(URLEncoder.encode(it, "UTF-8")) }
            query.trim().takeIf { it.isNotEmpty() }?.let { append("&q=").append(URLEncoder.encode(it, "UTF-8")) }
        }
        val o = json(q)
        cards(o.get("data")) to (page < (o.get("pages")?.asInt(1) ?: 1))
    }

    // The site's own names for its lists. On CloudStream the Categories row comes first. Last, the lists made
    // by the site's viewers, most liked first: each one a row of its own.
    override val mainPage = browse.mainPage(ed.rows.map { (label, key) -> MainPageData(label, key) } + listOfNotNull(ed.lists?.let { MainPageData(it, LISTS) }))

    // Categories SkyStream Dev shows itself (shared/CsCategories.kt); the engine finds these by name.
    fun csCategories(): String = browse.categoriesJson()

    fun csCategoryPage(categoryId: String, filtersJson: String, query: String, page: Int): SearchResponseList =
        browse.categoryPage(categoryId, filtersJson, query, page)

    // ---------------------------------------------------------------- the ticket

    private val lock = Mutex()
    private var ticket: String? = null
    private var locked: Set<String>? = null
    private var free = 3

    private suspend fun ticket(renew: Boolean = false): String? = lock.withLock {
        if (!renew) ticket?.let { return@withLock it }
        val res = app.get("$mainUrl/api/config", headers = mapOf("User-Agent" to userAgent))
        ticket = res.cookies["dd_bilet"] ?: Regex("""dd_bilet=([^;]+)""").find(res.headers.values("Set-Cookie").joinToString("\n"))?.groupValues?.get(1)
        ticket
    }

    // No Referer: since 2026-12-13 the site answers /play with 403 {"error":"kaynak"} when the Referer is its bare home page.
    private fun headers(t: String?, extra: Map<String, String> = emptyMap()) =
        mapOf("User-Agent" to userAgent, "Accept" to "application/json") +
            (if (t != null) mapOf("Cookie" to "dd_bilet=$t") else emptyMap()) + extra

    /** [path]'s answer and its status, getting a fresh ticket once if the site says it is missing or stale. */
    private suspend fun ask(path: String, extra: Map<String, String> = emptyMap()): Pair<Int, JsonNode?> {
        var t = ticket()
        repeat(2) { attempt ->
            val res = app.get(mainUrl + path, headers = headers(t, extra), timeout = 30L)
            val body = res.text
            if (res.code == 412 && attempt == 0) { t = ticket(renew = true); return@repeat }
            return res.code to runCatching { mapper.readTree(body) }.getOrNull()
        }
        return 412 to null
    }

    private suspend fun json(path: String): JsonNode =
        ask(path).second ?: throw ErrorLoadingException("DramaDünyam didn't answer")

    /** The apps whose series are VIP on the site after the first few episodes. */
    private suspend fun lockedApps(): Set<String> {
        locked?.let { return it }
        val o = runCatching { json("/api/premium-kilit") }.getOrNull()
        free = o?.get("ucretsiz")?.asInt(3) ?: 3
        return (o?.get("platformlar")?.mapNotNull { key(it.asText()).ifBlank { null } }?.toSet() ?: emptySet()).also { locked = it }
    }

    private suspend fun isLocked(item: JsonNode) = item.text("platform")?.let { key(it) in lockedApps() } == true

    /** "My Muse" and "mymuse" are the same app to the site. */
    private fun key(app: String) = app.lowercase().filter { it.isLetterOrDigit() }

    // ---------------------------------------------------------------- lists

    // SkyStream never asks for page 2; there a row with more pages ends with a "More ›" card.
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        browse.rowPage(request) ?: com.csasian.shared.CsMore.wrap(this, request, page, mainPageOwn(page, request))

    private suspend fun mainPageOwn(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == LISTS) return communityLists(page)
        val o = json("/api/series?type=${request.data}&page=$page&limit=48&lang=${ed.code}")
        val items = cards(o.get("data"))
        val pages = o.get("pages")?.asInt(1) ?: 1
        return newHomePageResponse(HomePageList(request.name, items), page < pages)
    }

    /** The most liked viewer lists (/api/listeler, already in that order), each with its series. */
    private suspend fun communityLists(page: Int): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList<HomePageList>(), false)
        val lists = json("/api/listeler?lang=${ed.code}").get("listeler")
            ?.filter { (it.get("dizi_sayisi")?.asInt(0) ?: 0) >= 5 }?.take(LIST_ROWS) ?: emptyList()
        val rows = coroutineScope {
            lists.map { l ->
                async {
                    val name = l.text("ad") ?: return@async null
                    val items = runCatching { cards(json("/api/liste/${l.text("id")}?lang=${ed.code}").get("diziler")) }.getOrNull()
                    if (items.isNullOrEmpty()) null else HomePageList(name, items)
                }
            }.awaitAll().filterNotNull()
        }
        return newHomePageResponse(rows, false)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = searchPage(query, 1).first

    /**
     * The site answers 48 results a page and says how many pages there are. Apps that ask for search results only
     * once get the first [ONCE_PAGES] pages; CloudStream asks page by page as the list is scrolled.
     */
    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val first = async { searchPage(query, 1) }
        val rest = (2..ONCE_PAGES).map { n -> async { runCatching { searchPage(query, n).first }.getOrDefault(emptyList()) } }
        val (items, more) = first.await()
        (items + if (more) rest.awaitAll().flatten() else { rest.forEach { it.cancel() }; emptyList() }).distinctBy { it.url }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val (items, more) = searchPage(query, page)
        return newSearchResponseList(items, more)
    }

    /** Page [page] of the site's search and whether it has another. */
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val q = query.trim().ifEmpty { return emptyList<SearchResponse>() to false }
        val res = json("/api/search?q=${URLEncoder.encode(q, "UTF-8")}&page=$page&lang=${ed.code}")
        val pages = res.get("pages")?.asInt() ?: 1
        return cards(res.get("data")) to (page < pages)
    }

    // Series that are mostly VIP on the site (only their first few episodes play) are left out of lists.
    private suspend fun cards(list: JsonNode?): List<SearchResponse> =
        list?.filter { !isLocked(it) }?.mapNotNull { card(it) } ?: emptyList()

    private fun card(i: JsonNode): SearchResponse? {
        val id = i.text("id") ?: return null
        val title = cleanTitle(i.text("title") ?: return null)
        return newTvSeriesSearchResponse(title, "$mainUrl/${ed.code}/series/$id", typeOf(title)) {
            posterUrl = csPoster(cover(i, "480"))
            posterHeaders = posterHeaders()
        }
    }

    // ---------------------------------------------------------------- a series

    override suspend fun load(url: String): LoadResponse {
        browse.load(url)?.let { return it }
        val id = url.trimEnd('/').substringAfterLast('/').substringBefore('?')
        val d = json("/api/series/${URLEncoder.encode(id, "UTF-8")}?lang=${ed.code}")
        if (d.text("id") == null) throw ErrorLoadingException("Series not found")
        val title = cleanTitle(d.text("title") ?: "")
        val total = listOf("available_episodes", "episodes_in_db", "total_episodes").mapNotNull { d.get(it)?.asInt(0)?.takeIf { n -> n > 0 } }.firstOrNull() ?: 0
        val vip = isLocked(d)
        val shown = if (vip) minOf(total, free) else total
        val sid = d.text("id")!!
        val episodes = (1..shown).map { n ->
            newEpisode("$mainUrl/play/$sid/$n") {
                name = ed.episode(n)
                episode = n
            }
        }
        val app = d.text("platform")
        val tags = (listOfNotNull(app, d.text("genre")) + (d.get("tags")?.mapNotNull { it.text("name") } ?: emptyList())).distinct()
        return newTvSeriesLoadResponse(title, url, typeOf(title), episodes) {
            posterUrl = csPoster(cover(d, "720"))
            posterHeaders = posterHeaders()
            plot = listOfNotNull(
                d.text("description"),
                app?.let { ed.from(it) },
                if (vip && total > shown) ed.vipNote(shown, total) else null,
            ).joinToString("\n\n").ifBlank { null }
            this.tags = tags
            recommendations = d.get("similar")?.filter { !isLocked(it) }?.mapNotNull { card(it) }
        }
    }

    // ---------------------------------------------------------------- playing

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        browse.reopen(data)
        return loadLinksOwn(data, subtitleCallback, callback)
    }

    private suspend fun loadLinksOwn(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = CsBackup.loadLinks(this, data, subtitleCallback, callback) { callback ->
        val path = data.removePrefix(mainUrl)
        var answer: Pair<Int, JsonNode?> = 0 to null
        // Busy (202 / 503 "try again"): the site is fetching the episode from its app; it says when to come back.
        for (attempt in 0 until 4) {
            answer = ask(path, mapOf("X-DD-Native-MP4" to "1"))
            val retry = answer.first == 202 || (answer.first == 503 && answer.second?.get("retryable")?.asBoolean(false) == true)
            if (!retry) break
            delay(((answer.second?.get("retry_after")?.asInt(2) ?: 2).coerceIn(1, 4)) * 1000L)
        }
        val (code, o) = answer
        when (code) {
            402 -> throw ErrorLoadingException(ed.vipOnly)
            404, 410 -> throw ErrorLoadingException(ed.missing)
        }
        val link = o?.text("url") ?: return@loadLinks false
        o.get("altyazilar")?.forEach { s ->
            val src = s.text("src") ?: return@forEach
            subtitleCallback(newSubtitleFile(language(s.text("dil")), src))
        }
        val hls = o.text("type") == "hls" || link.contains(".m3u8")
        callback(
            newExtractorLink(name, name, link, if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                referer = "$mainUrl/"
                headers = mapOf("User-Agent" to userAgent)
            },
        )
        true
    }

    // ---------------------------------------------------------------- bits

    private fun JsonNode.text(k: String): String? = get(k)?.takeIf { !it.isNull }?.asText()?.trim()?.ifEmpty { null }

    /**
     * A cover's address. Most are on dramaflix.net; some are the site's own paths: "/covers/k/dfx-{hash}-{size}.webp"
     * is dramaflix.net's picture again (used from there), "/covers/native-….webp" only the site has, and the
     * placeholder means none. The site's own pictures sit behind Cloudflare, which turns away a bare
     * "Mozilla/5.0" user agent, so posters always go with a full one (see posterHeaders).
     */
    private fun cover(i: JsonNode, size: String): String? {
        val c = i.get("cover_variants")?.text(size) ?: i.text("cover") ?: return null
        if ("placeholder" in c) return null
        DFX.find(c)?.let { return "https://dramaflix.net/dfl-media/img/covers/${it.groupValues[1]}/${it.groupValues[2]}.webp" }
        return if (c.startsWith("/")) mainUrl + c else c
    }

    private fun posterHeaders() = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")

    /** "Married to the Billionaire in Disguise(Dubbed)" → "… Disguise (Dubbed)"; "…(Sulih Suara)" likewise. */
    private fun cleanTitle(t: String) = t.replace(GLUED_MARK, "$1 ($2)").trim()

    private fun typeOf(title: String) = if (DUBBED.containsMatchIn(title)) TvType.AsianDrama else TvType.TvSeries

    private fun language(code: String?) = when (code?.lowercase()?.substringBefore('-')) {
        null, "", "en" -> "English"
        "tr" -> "Turkish"
        "es" -> "Spanish"
        "pt" -> "Portuguese"
        "de" -> "German"
        "fr" -> "French"
        "id", "in" -> "Indonesian"
        "th" -> "Thai"
        "vi" -> "Vietnamese"
        "ar" -> "Arabic"
        "ko" -> "Korean"
        "ja" -> "Japanese"
        "zh" -> "Chinese"
        else -> code
    }

    companion object {
        /** Search pages fetched at once for apps that ask for search results only once (48 titles each). */
        private const val ONCE_PAGES = 4
        private const val LISTS = "lists"
        private const val ALL = "all"
        private const val DUBBED_SECTION = "dubbed"
        private const val GENRE = "genre"
        private const val CATEGORY_PAGE = 48
        private val DFX = Regex("""/covers/(?:k/)?dfx-([0-9a-f]+)-(\d+)\.webp""")

        private const val LIST_ROWS = 8
        /** How the site marks a dubbed title, in each language. */
        private val DUBBED = Regex(
            """\[ENG DUB]|[(（](Dubbed|Dublajlı|Sulih Suara|Doblado|Dublado|พากย์[^)）]*|吹き?替え?版?|Doublé|مدبلج|بالعربية|Synchro[^)）]*|Deutsch Synchronisiert|Phiên bản lồng tiếng|Lồng tiếng|더빙[^)）]*|Alih [Ss]uara|Дубляж|डब्ड|डबिंग)[)）]""",
            RegexOption.IGNORE_CASE,
        )
        /** "…Disguise(Dubbed)" → "…Disguise (Dubbed)": the site often leaves out the space. */
        private val GLUED_MARK = Regex("""(\S)([(（][^()（）]{2,30}[)）])\s*$""")
    }
}
