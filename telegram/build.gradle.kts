// TDLib JNI wrapper: one client per account, sign-in states, send, search, join, metrics (Sprints 2, 3, 11).
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:secrets"))
    implementation(project(":core:logging"))
    implementation(libs.kotlinx.coroutines.core)
}
