import java.util.Properties
import java.io.File
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}
// Versão do app e do extrator do NewPipe (o GitHub Actions muda este arquivo sozinho).
val ver = Properties().apply { file("versao.properties").inputStream().use { load(it) } }

// Assinatura. No GitHub Actions vem das variáveis YTFAV_* (segredos do repositório).
// Em casa, vem de assinatura/keystore.properties ao lado da pasta do projeto. A chave nunca vai para o repositório.
val envKeystore: String? = System.getenv("YTFAV_KEYSTORE")?.takeIf { it.isNotBlank() }
val ksDir = rootProject.file("../assinatura").takeIf { File(it, "keystore.properties").exists() }
val ks = Properties().apply { ksDir?.let { d -> File(d, "keystore.properties").inputStream().use { load(it) } } }
val canSign = envKeystore != null || ksDir != null
android {
    namespace = "com.fotos.ytfav"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.fotos.ytfav"
        minSdk = 29
        targetSdk = 35
        versionCode = ver.getProperty("versionCode").toInt()
        versionName = ver.getProperty("versionName")
        buildConfigField("String", "NEWPIPE_EXTRACTOR", "\"${ver.getProperty("newpipeExtractor")}\"")
        // Repositório de onde o app baixa as próprias atualizações.
        buildConfigField("String", "UPDATE_REPO", "\"thewhitetuxedoguy/youtube-favoritos\"")
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    signingConfigs {
        if (canSign) create("rel") {
            if (envKeystore != null) {
                storeFile = file(envKeystore)
                storePassword = System.getenv("YTFAV_STORE_PASSWORD")
                keyAlias = System.getenv("YTFAV_KEY_ALIAS")
                keyPassword = System.getenv("YTFAV_KEY_PASSWORD")
            } else {
                storeFile = File(ksDir, ks.getProperty("storeFile"))
                storePassword = ks.getProperty("storePassword")
                keyAlias = ks.getProperty("keyAlias")
                keyPassword = ks.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release { isMinifyEnabled = false; if (canSign) signingConfig = signingConfigs.getByName("rel") }
    }
    packaging { jniLibs { useLegacyPackaging = true } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17
        // O extrator do NewPipe usa funções do Java que só existem no Android 13 ou mais novo.
        isCoreLibraryDesugaringEnabled = true
    }
    buildFeatures { compose = true; buildConfig = true }
    // Nos testes, as funções do Android (Log etc.) não fazem nada em vez de dar erro.
    testOptions { unitTests.isReturnDefaultValues = true }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
ksp { arg("room.generateKotlin", "true"); arg("room.schemaLocation", "$projectDir/schemas") }
dependencies {
    val bom = platform("androidx.compose:compose-bom:2025.10.01")
    implementation(bom)
    // A 2.2.0 pede compileSdk mais novo que o 36.
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.navigation:navigation-compose:2.9.5")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.0") // lives em andamento
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("androidx.media3:media3-session:1.8.0")
    implementation("androidx.room:room-runtime:2.7.2")
    implementation("androidx.room:room-ktx:2.7.2")
    ksp("androidx.room:room-compiler:2.7.2")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    // O Jackson já vem dentro da biblioteca do yt-dlp; aqui só para o código enxergar.
    compileOnly("com.fasterxml.jackson.core:jackson-databind:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Extrator do NewPipe: busca os links do vídeo sem Python. A versão fica em versao.properties.
    implementation("com.github.TeamNewPipe:NewPipeExtractor:${ver.getProperty("newpipeExtractor")}")
    implementation("com.google.guava:guava:33.4.8-android")
    implementation("androidx.concurrent:concurrent-futures-ktx:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
}
