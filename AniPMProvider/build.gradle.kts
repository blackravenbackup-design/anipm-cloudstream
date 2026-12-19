// Increase this number by 1 whenever you update the extension code
version = 3

cloudstream {
    // Description shown inside the CloudStream app
    description = "Watch Anime, Anime Movies, and OVAs from AniPM (anipm.pk)"
    authors = listOf("AniPM")

    /**
     * Status of the extension:
     * 0 = Down
     * 1 = Ok (Working)
     * 2 = Slow
     * 3 = Beta only
     */
    status = 1

    // Supported content types
    tvTypes = listOf(
        "Anime",
        "AnimeMovie",
        "OVA",
    )

    // Language of the extension
    language = "en"

    // Icon shown next to the extension in CloudStream
    iconUrl = "https://anipm.pk/favicon.ico"
}
