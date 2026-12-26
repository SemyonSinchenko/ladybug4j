plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
}

dependencies {
    api(project(":common"))
    api(project(":parser"))
    api(project(":catalog"))
    api(project(":function"))
}
