// Miroir Google de Maven Central en premier : évite les « 429 Too Many Requests » de repo.maven.apache.org sur les serveurs GitHub.
pluginManagement { repositories { google(); maven("https://maven-central.storage-download.googleapis.com/maven2/"); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); maven("https://maven-central.storage-download.googleapis.com/maven2/"); mavenCentral() } }
rootProject.name = "ElmDash"
include(":core", ":mobile", ":wear")
