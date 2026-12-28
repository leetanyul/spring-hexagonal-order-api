pluginManagement {
  repositories { mavenCentral() }
  resolutionStrategy {
    eachPlugin {
      if (requested.id.id == "com.diffplug.spotless") {
        useModule("com.diffplug.spotless:spotless-plugin-gradle:${requested.version}")
      }
    }
  }
}

rootProject.name = "spring-hexagonal-order-api"
