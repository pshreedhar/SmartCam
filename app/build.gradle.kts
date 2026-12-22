plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.example.smartcam"
    compileSdk = 35
    defaultConfig { applicationId = "com.example.smartcam"; minSdk = 29; targetSdk = 34; versionCode = 1; versionName = "1.0" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    val cx = "1.4.1"
    implementation("androidx.activity:activity-ktx:1.9.3")
    listOf("camera2", "lifecycle", "view", "extensions").forEach { implementation("androidx.camera:camera-$it:$cx") }
}
