import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import java.util.Properties

// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
}

// One version for all apps, from gradle.properties - they are thin shells over the
// same library, so a change to it changes all of them
val appVersionName = providers.gradleProperty("appVersionName").get()
val appVersionCode = providers.gradleProperty("appVersionCode").get().toInt()

// Release builds of all apps are signed with the key described in keystore.properties,
// which is not in git (see README). Without it, release builds stay unsigned.
val keystore = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}

subprojects {
    val module = name
    pluginManager.withPlugin("com.android.application") {
        extensions.configure<ApplicationExtension> {
            defaultConfig {
                versionName = appVersionName
                versionCode = appVersionCode
            }
            keystore?.let { properties ->
                val release = signingConfigs.create("release") {
                    storeFile = rootProject.file(properties.getProperty("storeFile"))
                    storePassword = properties.getProperty("storePassword")
                    keyAlias = properties.getProperty("keyAlias")
                    keyPassword = properties.getProperty("keyPassword")
                }
                buildTypes.getByName("release").signingConfig = release
            }
        }

        // The version goes into the file name, so that it is clear what a file holds
        // and, next to what Android's app info shows, what a device has installed
        extensions.configure<ApplicationAndroidComponentsExtension> {
            onVariants { variant ->
                variant.outputs.forEach { output ->
                    output.outputFileName.set("$module-$appVersionName-${variant.name}.apk")
                }
            }
        }
    }
}
