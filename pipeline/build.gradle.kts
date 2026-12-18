// Product catalog, product checks, post texts, images and ready posts (Sprints 5 to 8).
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:data"))
    implementation(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)

    testImplementation(project(":testing"))
    testImplementation(libs.kotlinx.coroutines.test)
}
