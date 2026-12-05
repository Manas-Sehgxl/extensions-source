import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Library Genesis"
    versionCode = 4
    contentWarning = ContentWarning.SAFE
    libVersion = "1.6"

    source {
        lang = "all"
        baseUrl {
            mirrors(
                "https://libgen.li",
                "https://libgen.gl",
                "https://libgen.vg",
                "https://libgen.bz",
            )
        }
    }
}

dependencies {
    implementation(project(":lib:epub"))
}
