plugins { id("com.android.application") }
android {
    namespace = "in.globewick.daynotes"
    compileSdk = 35
    defaultConfig {
        applicationId = "in.globewick.daynotes"
        minSdk = 29; targetSdk = 34; versionCode = 23; versionName = "0.22"
        ndk { abiFilters += "arm64-v8a" }
    }
    // The build people use is not debuggable, so files cannot be read over USB. Same key as before, so it installs over older versions.
    buildTypes { release { isDebuggable = false; isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") } }
    lint { checkReleaseBuilds = false }
    packaging { jniLibs { useLegacyPackaging = true } } // the summary program must exist as a real file
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies { implementation(files("libs/sherpa-onnx.aar")) }
