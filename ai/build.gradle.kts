// DraftWriter interface with Ollama, Gemini and Claude implementations, prompt rules, glossary (Sprint 7).
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:secrets"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.anthropic.java)

    testImplementation(libs.kotlinx.coroutines.test)
}
