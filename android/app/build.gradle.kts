plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val generatedAssets = layout.buildDirectory.dir("generated/tinyasrAssets")
val repositoryRoot = rootProject.projectDir.parentFile
val generateTinyasrAssets by tasks.registering(Copy::class) {
    from(repositoryRoot.resolve("web/index.html")) { into("web") }
    from(repositoryRoot.resolve("web")) {
        include("tinyasr.wasm", "tinyasr-relaxed.wasm")
        into("web")
    }
    from(repositoryRoot.resolve("models")) {
        include("fa.tzf.gz", "silero_vad.onnx.gz", "tinypar.tpar.gz")
        into("models")
    }
    into(generatedAssets)
}

android {
    namespace = "org.tinyasr.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.tinyasr.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets["main"].assets.srcDir(generatedAssets)
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

tasks.named("preBuild").configure {
    dependsOn(generateTinyasrAssets)
}

dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
}
