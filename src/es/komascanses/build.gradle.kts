import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Koma Scans ES"
    versionCode = 1
    contentWarning = ContentWarning.NSFW

    source {
        lang = "es"
        baseUrl = "https://komascans.com"
    }
}
