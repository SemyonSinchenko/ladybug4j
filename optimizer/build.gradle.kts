plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
}

dependencies {
    implementation(project(":common"))
    api(project(":binder"))
    implementation(project(":function"))
    api(project(":planner"))
}
