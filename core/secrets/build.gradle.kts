// DPAPI wrapper, secret registry, Secret types with masked toString, log redaction rules.
dependencies {
    implementation(project(":core:domain"))
    // Windows DPAPI (CryptProtectData) through JNA.
    implementation(libs.jna.platform)

    testImplementation(project(":testing"))
}
