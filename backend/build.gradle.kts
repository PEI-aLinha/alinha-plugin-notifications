// Subproject ":notifications" of the main repo's build (included automatically by
// its settings.gradle.kts). Does not build outside that checkout.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.kotlin.jpa)
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(platform(libs.spring.modulith.bom))

    implementation(project(":plugin-api"))
    implementation(project(":core"))
    // Only these plugins' `.events` (and organization's `.api` for the organization's name), for the e-mails their
    // events send (alinha#217). Neither depends on this plugin, so there is no cycle; ModularityTest holds it there.
    implementation(project(":organization"))
    implementation(project(":assessment"))

    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.data.jpa)
    implementation(libs.spring.modulith.starter.core)
    // Version from the Spring Boot BOM; not in the root catalogue so this plugin needs no root change.
    implementation("org.springframework.boot:spring-boot-starter-mail")

    testImplementation(libs.spring.boot.starter.test)
    // Endpoint tests: real core RBAC, tenant and audit beans behind MockMvc (NotificationsControllerIntegrationTest)
    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.boot.starter.security.oauth2.resource.server)
    testImplementation("org.awaitility:awaitility") // version from the Spring Boot BOM
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.spring.boot.starter.flyway) // real core + notifications migrations
    testRuntimeOnly(libs.flyway.postgresql)
    testRuntimeOnly(libs.postgresql)
}
