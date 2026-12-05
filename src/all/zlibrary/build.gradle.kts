import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Z-Library"
    versionCode = 3
    contentWarning = ContentWarning.SAFE
    libVersion = "1.6"

    source {
        lang = "all"
        baseUrl {
            custom("https://z-library.ec")
        }
    }
}

dependencies {
    implementation(project(":lib:epub"))
}
