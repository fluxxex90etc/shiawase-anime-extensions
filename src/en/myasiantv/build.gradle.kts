import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MyAsianTV"
    versionCode = 2
    contentWarning = ContentWarning.MIXED
    libVersion = "14"

    source {
        lang = "en"
        baseUrl = "https://myasiantv.vc"
    }
}
