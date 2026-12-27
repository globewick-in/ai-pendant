import java.util.Properties
plugins { id("com.android.application") }

// The release key comes from the environment or from keystore.properties (see keystore.properties.example). Neither is ever committed.
val keyFile = rootProject.file("keystore.properties")
val keyProps = Properties().apply { if (keyFile.exists()) keyFile.inputStream().use { load(it) } }
fun keySetting(env: String, prop: String) = listOf(System.getenv(env), keyProps.getProperty(prop)).firstOrNull { !it.isNullOrBlank() }
val keySettings = listOf("DAYNOTES_STORE_FILE" to "storeFile", "DAYNOTES_STORE_PASSWORD" to "storePassword", "DAYNOTES_KEY_ALIAS" to "keyAlias", "DAYNOTES_KEY_PASSWORD" to "keyPassword")
    .associate { (env, prop) -> prop to keySetting(env, prop) }
val hasReleaseKey = keySettings.values.all { it != null }
// Half a key is a mistake, and must not quietly become a build signed with the wrong one
if (!hasReleaseKey && keySettings.values.any { it != null }) throw GradleException("Release key: missing ${keySettings.filterValues { it == null }.keys.joinToString()}")
if (!hasReleaseKey) logger.warn("Day Notes: no release key set, signing with this computer's debug key. Do not give this build to other people.")

android {
    namespace = "in.globewick.daynotes"
    compileSdk = 35
    defaultConfig {
        applicationId = "in.globewick.daynotes"
        minSdk = 29; targetSdk = 34; versionCode = 23; versionName = "0.22"
        ndk { abiFilters += "arm64-v8a" }
    }
    if (hasReleaseKey) signingConfigs.create("release") {
        storeFile = rootProject.file(keySettings["storeFile"]!!); storePassword = keySettings["storePassword"]
        keyAlias = keySettings["keyAlias"]; keyPassword = keySettings["keyPassword"]
    }
    // The build people use is not debuggable, so files cannot be read over USB.
    // Both builds share one key, because install.sh puts them over each other to copy the models.
    val key = signingConfigs.getByName(if (hasReleaseKey) "release" else "debug")
    buildTypes { release { isDebuggable = false; isMinifyEnabled = false; signingConfig = key }; debug { signingConfig = key } }
    lint { checkReleaseBuilds = false }
    packaging { jniLibs { useLegacyPackaging = true } } // the summary program must exist as a real file
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies { implementation(files("libs/sherpa-onnx.aar")) }
