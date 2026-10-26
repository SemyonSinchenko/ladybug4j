plugins {
    `kotlin-dsl`
}

dependencyLocking {
    lockAllConfigurations()
}

gradlePlugin {
    plugins {
        create("ladybug4jLocking") {
            id = "ladybug4j.locking"
            implementationClass = "io.github.semyonsinchenko.buildlogic.DependencyLockingPlugin"
        }
        create("ladybug4jJvm") {
            id = "ladybug4j.jvm"
            implementationClass = "io.github.semyonsinchenko.buildlogic.LadybugJvmPlugin"
        }
        create("ladybug4jJmh") {
            id = "ladybug4j.jmh"
            implementationClass = "io.github.semyonsinchenko.buildlogic.JmhPlugin"
        }
        create("ladybug4jIncubatorVector") {
            id = "ladybug4j.incubator-vector"
            implementationClass = "io.github.semyonsinchenko.buildlogic.IncubatorVectorPlugin"
        }
    }
}
