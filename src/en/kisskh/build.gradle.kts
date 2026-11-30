import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "KissKh"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "14"

    source {
        lang = "en"
        baseUrl = "https://www.kisskhweb.org"
    }
}

dependencies {
    implementation(project(":lib:vidmolyextractor"))
    implementation(project(":lib:streamtapeextractor"))
}
