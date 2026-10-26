plugins {
    id("ladybug4j.jvm")
}

dependencies {
    implementation(project(":common"))
    implementation(project(":binder"))
    implementation(project(":function"))
    implementation(project(":planner"))
}
