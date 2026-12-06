package com.dramadunyam

/** English: the site's main catalogue. The code is shared by every language (sources/_dramadunyam-common). */
class DramadunyamProvider : DramadunyamBase(Edition.ENGLISH)

/** The Indonesian catalogue: Indonesian subtitles or dubbing ("Sulih Suara"). */
class DramadunyamIndoProvider : DramadunyamBase(Edition.INDONESIAN)
