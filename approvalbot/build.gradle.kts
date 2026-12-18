// Approval bot over the Bot API with long polling: pairing, previews, buttons, alerts (Sprint 9).
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:secrets"))
    implementation(project(":core:logging"))
    implementation(libs.kotlinx.coroutines.core)
}
