import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anichin"
    versionCode = 2
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "id"
        baseUrl = "https://anichin.moe"
    }
}

dependencies {
    implementation(project(":lib:okruextractor"))
    implementation(project(":lib:dailymotionextractor"))
    implementation(project(":lib:rumbleextractor"))
    implementation(project(":lib:streamtapeextractor"))
}
