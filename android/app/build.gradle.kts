import com.android.build.api.variant.ApplicationAndroidComponentsExtension

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.midilab.jc303"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.midilab.jc303"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }

    buildTypes {
        debug {
            // the DSP is unusably slow unoptimised; keep debug builds fast
            externalNativeBuild { cmake { arguments += "-DCMAKE_BUILD_TYPE=Release" } }
        }
        release {
            isMinifyEnabled = false
            // no release keystore in this repo: sign with the debug key so the APK installs
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        prefab = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs.useLegacyPackaging = false
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("com.google.oboe:oboe:1.9.3")
}

/** Copies the desktop project's presets, overdrive models, GUI art and LCD font into the APK assets. */
abstract class CopyJc303Assets : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val repoSrc: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @TaskAction
    fun copy() {
        val src = repoSrc.get().asFile
        val gui = File(src, "gui/midilabv2/resources")
        fs.sync {
            into(outputDir)
            from(File(src, "presets/factory")) { into("presets/factory"); include("*.json") }
            from(File(src, "dsp/guitarml-byod/models/JC303")) { into("overdrive_models"); include("*.json") }
            from(gui) {
                into("gui")
                include(
                    "jc-303-gui-background.png", "jc-303-gui.png", "knob_large_silver.png", "jc303-mod-knob.png",
                    "switch.png", "sequencer-button1.png", "sequencer-button2.png", "sequencer_step_selector.png",
                )
            }
            from(gui) { into("fonts"); include("PressStart2PRegular.ttf") }
        }
    }
}

val copyJc303Assets = tasks.register<CopyJc303Assets>("copyJc303Assets") {
    repoSrc.set(rootProject.layout.projectDirectory.dir("../src"))
}

extensions.getByType(ApplicationAndroidComponentsExtension::class.java).onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(copyJc303Assets, CopyJc303Assets::outputDir)
}
