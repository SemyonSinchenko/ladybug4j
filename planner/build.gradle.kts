plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
}

dependencies {
    api(project(":common"))
    implementation(project(":parser"))
    api(project(":binder"))
    implementation(project(":catalog"))
    implementation(project(":function"))
}
