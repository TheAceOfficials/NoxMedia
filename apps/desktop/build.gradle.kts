import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(libs.gson)
    implementation(libs.nanohttpd)
}

// Bundle the shared Python bridge (the same files the Android app ships
// via Chaquopy) as /bridge resources, so packaged desktop builds carry
// tg_bridge.py + media_parser.py instead of needing a source checkout.
tasks.processResources {
    from("../../app/src/main/python") {
        include("tg_bridge.py", "media_parser.py")
        into("bridge")
    }
}

compose.desktop {
    application {
        mainClass = "com.tgserver.streamer.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "NoxMedia"
            packageVersion = "1.5.0"
            description = "NoxMedia desktop media server (Windows, macOS, Linux)"
            vendor = "TheAceOfficials"

            linux {
                packageName = "noxmedia"
                debMaintainer = "TheAceOfficials"
                menuCategory = "Network"
                shortcut = true
                appCategory = "Network"
            }
            windows {
                shortcut = true
                menu = true
            }
            macOS {
                bundleID = "com.tgserver.streamer.desktop"
            }
        }
    }
}
