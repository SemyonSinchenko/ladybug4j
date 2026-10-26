plugins {
    id("ladybug4j.jvm")
}

dependencies {
    implementation(project(":common"))
    implementation(project(":parser"))
    implementation(project(":binder"))
    implementation(project(":catalog"))
    implementation(project(":function"))
}
