// Find and join groups, one press at a time, with join limits (Sprint 12).
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":telegram"))
    implementation(libs.kotlinx.coroutines.core)
}
